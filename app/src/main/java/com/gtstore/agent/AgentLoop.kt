package com.gtstore.agent

/**
 * JS injetado no WebView. Gera um snapshot compacto da página (texto + até 35 elementos
 * úteis numerados) e executa click/type/scroll por número. Grava cada ação usando as
 * mesmas regras de selector/text/href/elementIndex do PkgLinkCaptureScreen via onAction.
 */
object BrowserScript {
    const val SOURCE = """
(function () {
  if (window.__pp) { return; }
  var MAX_EL = 35, MAX_TEXT = 900;
  var SEL = 'a[href],button,input:not([type=hidden]),select,textarea,[role=button],[role=link],[onclick]';
  var RECORDER_SEL = 'a, button, [role="button"], input[type="button"], input[type="submit"], [onclick]';

  function visible(el) {
    var r = el.getBoundingClientRect();
    var s = window.getComputedStyle(el);
    return r.width > 0 && r.height > 0 && s.visibility !== 'hidden' && s.display !== 'none';
  }
  function isNoiseElement(el) {
    var href = el.tagName === 'A' ? String(el.getAttribute('href') || '').toLowerCase() : '';
    if (!href) return false;
    if (href === '#' || href.indexOf('javascript:') === 0 || href.indexOf('mailto:') === 0) return true;
    return /facebook\.com|twitter\.com|x\.com\/|instagram\.com|youtube\.com|t\.me\/|discord\.gg|whatsapp\.com|#respond|wp-login/i.test(href);
  }
  function labelOf(el) {
    var img = el.querySelector ? el.querySelector('img') : null;
    var imgAlt = img ? (img.getAttribute('alt') || img.getAttribute('title') || '') : '';
    var t = el.getAttribute('aria-label') || el.innerText || el.value ||
            el.placeholder || el.title || el.alt || imgAlt || '';
    return String(t).replace(/\s+/g, ' ').trim().slice(0, 60);
  }
  function escapeCssId(id) {
    if (typeof CSS !== 'undefined' && CSS.escape) {
      return CSS.escape(id);
    }
    return String(id).replace(/([^a-zA-Z0-9_-])/g, '\\$1');
  }
  function buildRecorderSelector(el) {
    if (!el || el.nodeType !== 1) return '';
    if (el.id) return '#' + escapeCssId(el.id);
    var parts = [];
    var cur = el;
    while (cur && cur.nodeType === 1 && cur.tagName.toLowerCase() !== 'html') {
      var part = cur.tagName.toLowerCase();
      if (cur.id) {
        part = '#' + escapeCssId(cur.id);
        parts.unshift(part);
        break;
      }
      var parent = cur.parentElement;
      if (parent) {
        var children = parent.children;
        var sameTag = [];
        for (var j = 0; j < children.length; j++) {
          if (children[j].tagName === cur.tagName) sameTag.push(children[j]);
        }
        if (sameTag.length > 1) {
          var idx = sameTag.indexOf(cur) + 1;
          part += ':nth-of-type(' + idx + ')';
        }
      }
      parts.unshift(part);
      cur = parent;
    }
    return parts.join(' > ');
  }
  function recorderText(el) {
    var t = el.innerText || el.textContent || el.value ||
            el.getAttribute('aria-label') || el.getAttribute('title') || '';
    return String(t).trim().replace(/\s+/g, ' ').slice(0, 120);
  }
  function recorderIndex(el) {
    var allClickable = document.querySelectorAll(RECORDER_SEL);
    for (var i = 0; i < allClickable.length; i++) {
      if (allClickable[i] === el) return i;
    }
    return -1;
  }
  function sensitive(el) {
    var t = String(el.type || '').toLowerCase();
    var ac = String(el.getAttribute('autocomplete') || '').toLowerCase();
    var id = String((el.name || '') + ' ' + (el.id || ''));
    return t === 'password' || /^cc-|one-time-code/.test(ac) ||
           /card|cvv|cvc|senha|password|cpf|token|otp/i.test(id);
  }
  function snapshot(lastAction) {
    Array.prototype.forEach.call(document.querySelectorAll('[data-pp]'), function (e) {
      e.removeAttribute('data-pp');
    });
    var nodes = document.querySelectorAll(SEL), out = [], n = 0, i, el;
    for (i = 0; i < nodes.length && n < MAX_EL; i++) {
      el = nodes[i];
      if (!visible(el) || isNoiseElement(el)) { continue; }
      n++;
      el.setAttribute('data-pp', String(n));
      var rawHref = el.tagName === 'A' ? (el.getAttribute('href') || '') : '';
      out.push({
        ref: n,
        tag: el.tagName.toLowerCase(),
        type: el.type ? String(el.type) : undefined,
        label: labelOf(el),
        href: rawHref ? rawHref.slice(0, 100) : undefined,
        sensitive: sensitive(el),
        disabled: !!el.disabled
      });
    }
    var de = document.documentElement;
    return {
      url: location.href,
      title: document.title || '',
      text: String(document.body ? document.body.innerText : '')
              .replace(/\n{3,}/g, '\n\n').slice(0, MAX_TEXT),
      elements: out,
      scrollY: Math.round(window.scrollY),
      scrollMax: Math.max(0, de.scrollHeight - window.innerHeight),
      lastAction: lastAction || null
    };
  }
  function byRef(ref) {
    var el = document.querySelector('[data-pp="' + ref + '"]');
    if (!el) { throw new Error('elemento [' + ref + '] não existe; use read para atualizar a lista'); }
    return el;
  }
  function setValue(el, text) {
    var proto = el.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
    var setter = Object.getOwnPropertyDescriptor(proto, 'value');
    if (setter && setter.set) { setter.set.call(el, text); } else { el.value = text; }
    el.dispatchEvent(new Event('input', {bubbles: true}));
    el.dispatchEvent(new Event('change', {bubbles: true}));
  }
  function notifyAction(info) {
    try {
      if (window.AgentBridge && window.AgentBridge.onAction) {
        window.AgentBridge.onAction(JSON.stringify(info));
      }
    } catch (e) {}
  }
  function run(cmd) {
    if (cmd.op === 'click') {
      var c = byRef(cmd.ref);
      var target = (c.closest && c.closest(RECORDER_SEL)) ? c.closest(RECORDER_SEL) : c;
      var info = {
        pageUrl: location.href || '',
        selector: buildRecorderSelector(target),
        text: recorderText(target),
        href: target.href || target.getAttribute('href') || '',
        tag: (target.tagName || '').toLowerCase(),
        elementIndex: recorderIndex(target)
      };
      notifyAction(info);
      c.scrollIntoView({block: 'center'});
      c.click();
      return info;
    } else if (cmd.op === 'type') {
      var t = byRef(cmd.ref);
      var infoType = {
        pageUrl: location.href || '',
        selector: buildRecorderSelector(t),
        text: String(cmd.text).slice(0, 120),
        href: '',
        tag: (t.tagName || '').toLowerCase(),
        elementIndex: recorderIndex(t)
      };
      if (cmd.submit) {
        notifyAction(infoType);
      }
      t.focus();
      setValue(t, String(cmd.text));
      if (cmd.submit) {
        if (t.form && t.form.requestSubmit) { t.form.requestSubmit(); }
        else if (t.form) { t.form.submit(); }
        else { t.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', keyCode: 13, bubbles: true})); }
      }
      return infoType;
    } else if (cmd.op === 'scroll') {
      window.scrollBy(0, (cmd.direction === 'up' ? -1 : 1) * Math.round(window.innerHeight * 0.8));
    }
    return null;
  }
  window.__pp = function (id, cmd) {
    var posted = false;
    function post(p) {
      if (posted) { return; }
      posted = true;
      AgentBridge.post(JSON.stringify(Object.assign({id: id}, p)));
    }
    try {
      var actionInfo = run(cmd);
      var delay = (cmd.op === 'read') ? 0 : (cmd.expectsNav ? 900 : 450);
      setTimeout(function () {
        try { post({ok: true, data: snapshot(actionInfo)}); } catch (e) { post({ok: false, error: String(e.message || e)}); }
      }, delay);
    } catch (e) { post({ok: false, error: String(e.message || e)}); }
  };
})();
true;
"""
}
