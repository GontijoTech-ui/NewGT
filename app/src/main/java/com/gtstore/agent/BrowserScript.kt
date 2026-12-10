package com.gtstore.agent

/**
 * JS injetado no WebView. Gera um snapshot compacto da página (texto + até 60 elementos
 * numerados) e executa click/type/scroll por número. O resultado volta por
 * AgentBridge.post(json), que é a @JavascriptInterface do BrowserController.
 * ES5 de propósito (WebViews antigos).
 */
object BrowserScript {
    const val SOURCE = """
(function () {
  if (window.__pp) { return; }
  var MAX_EL = 60, MAX_TEXT = 2000;
  var SEL = 'a[href],button,input:not([type=hidden]),select,textarea,[role=button],[role=link],[onclick]';

  function visible(el) {
    var r = el.getBoundingClientRect();
    var s = window.getComputedStyle(el);
    return r.width > 0 && r.height > 0 && s.visibility !== 'hidden' && s.display !== 'none';
  }
  function labelOf(el) {
    var t = el.getAttribute('aria-label') || el.innerText || el.value ||
            el.placeholder || el.title || el.alt || '';
    return String(t).replace(/\s+/g, ' ').trim().slice(0, 60);
  }
  function cssPath(el) {
    if (!el || el.nodeType !== 1) return '';
    if (el.id) return '#' + el.id;
    var parts = [], cur = el, depth = 0;
    while (cur && cur.nodeType === 1 && depth < 5) {
      var tag = cur.tagName.toLowerCase();
      if (tag === 'html' || tag === 'body') {
        parts.unshift(tag);
        break;
      }
      var idx = 1, sib = cur.previousElementSibling;
      while (sib) {
        if (sib.tagName === cur.tagName) idx++;
        sib = sib.previousElementSibling;
      }
      parts.unshift(tag + ':nth-of-type(' + idx + ')');
      cur = cur.parentElement;
      depth++;
    }
    return parts.join(' > ');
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
      if (!visible(el)) { continue; }
      n++;
      el.setAttribute('data-pp', String(n));
      out.push({
        ref: n,
        tag: el.tagName.toLowerCase(),
        type: el.type ? String(el.type) : undefined,
        label: labelOf(el),
        href: el.tagName === 'A' ? el.getAttribute('href') || undefined : undefined,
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
  function run(cmd) {
    if (cmd.op === 'click') {
      var c = byRef(cmd.ref);
      var info = {
        pageUrl: location.href,
        selector: cssPath(c),
        text: labelOf(c),
        href: c.tagName === 'A' ? (c.href || c.getAttribute('href') || '') : '',
        tag: c.tagName.toLowerCase(),
        elementIndex: Number(cmd.ref)
      };
      c.scrollIntoView({block: 'center'});
      c.click();
      return info;
    } else if (cmd.op === 'type') {
      var t = byRef(cmd.ref); t.focus(); setValue(t, String(cmd.text));
      if (cmd.submit) {
        if (t.form && t.form.requestSubmit) { t.form.requestSubmit(); }
        else if (t.form) { t.form.submit(); }
        else { t.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', keyCode: 13, bubbles: true})); }
      }
      return {
        pageUrl: location.href,
        selector: cssPath(t),
        text: String(cmd.text).slice(0, 60),
        href: '',
        tag: t.tagName.toLowerCase(),
        elementIndex: Number(cmd.ref)
      };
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
