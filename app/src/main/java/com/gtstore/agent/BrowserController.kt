package com.gtstore.agent

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.gtstore.RecordedActionRecipe
import com.gtstore.RecordedWebStep
import com.gtstore.WebActionRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.net.URI

/**
 * Controla o WebView do agente com as mesmas regras web do PkgLinkCaptureScreen:
 * mesmo User-Agent, cookies de terceiros, permissões de CDN/anti-bot, captura de .pkg
 * e gravação consistente de RecordedWebStep / RecordedActionRecipe (inclusive quando
 * o clique dispara navegação imediata).
 */
class BrowserController(
    private val appContext: Context,
    private val askUser: suspend (message: String, positiveLabel: String) -> Boolean
) : AgentBrowser {

    private class Pending(val id: Int, val result: CompletableDeferred<JSONObject>, val expectsNav: Boolean)

    private var webView: WebView? = null
    private var nextId = 1
    @Volatile private var pending: Pending? = null
    @Volatile private var pendingActionStep: JSONObject? = null
    @Volatile private var pendingNavStarted = false
    @Volatile private var openMode = false
    @Volatile private var lastBlocked: String? = null
    @Volatile private var lastCapturedPkgUrl: String? = null
    @Volatile var savedRecipesInRun: Int = 0
        private set
    @Volatile var lastSavedSourceUrl: String? = null
        private set
    @Volatile private var lastSuperpsxSourceCandidate: String? = null
    private var pinnedSite: String? = null
    private var actions = 0
    private var last: PageSnapshot? = null
    private val recordedSteps = mutableListOf<RecordedWebStep>()
    private val visitedHosts = mutableListOf<String>()

    @SuppressLint("SetJavaScriptEnabled")
    fun attach(wv: WebView) {
        webView = wv
        val defaultUa = wv.settings.userAgentString
        wv.settings.apply {
            userAgentString = defaultUa
                .replace("; wv", "")
                .replace("Version/4.0 ", "")

            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadsImagesAutomatically = true
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = true
            allowContentAccess = true
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            setGeolocationEnabled(false)
        }
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(wv, true)

        wv.addJavascriptInterface(Bridge(), "AgentBridge")

        wv.setDownloadListener { url, _, _, _, _ ->
            handleCapturedPkgNavigation(url)
        }

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val urlString = request.url.toString()

                if (urlString.contains("filekeeper.net", ignoreCase = true)) {
                    trackHostAndNextHost(urlString)
                    return false
                }

                val cleanPath = urlString.substringBefore("?")
                if (cleanPath.endsWith(".pkg", ignoreCase = true)) {
                    handleCapturedPkgNavigation(urlString)
                    return true
                }

                if (!allowNavigation(urlString)) {
                    return true
                }

                trackHostAndNextHost(urlString)
                return false
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                val isNotIntermediate = !url.contains("filekeeper.net", ignoreCase = true)
                val isPkg = url.substringBefore("?").endsWith(".pkg", ignoreCase = true)
                if (isNotIntermediate && !isPkg && !allowNavigation(url)) {
                    pendingNavStarted = false
                    view.stopLoading()
                    val fallback = last?.url.orEmpty()
                    if (fallback.isNotBlank() && view.url != fallback) {
                        view.loadUrl(fallback)
                    }
                    return
                }
                if (!isPkg) {
                    pendingNavStarted = true
                    updateSuperpsxSourceCandidate(url)
                }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (!url.isNullOrBlank()) {
                    val isPkg = url.substringBefore("?").endsWith(".pkg", ignoreCase = true)
                    if (!isPkg && allowNavigation(url)) {
                        updateSuperpsxSourceCandidate(url)
                        WebActionRecorder.extractHost(url)?.let { h ->
                            if (!visitedHosts.contains(h)) visitedHosts.add(h)
                        }
                    }
                }
                view.evaluateJavascript(
                    "(function(){try{window.dispatchEvent(new Event('resize'));window.dispatchEvent(new Event('scroll'));}catch(e){}})();",
                    null
                )
                val p = pending ?: run {
                    pendingNavStarted = false
                    return
                }
                if (p.expectsNav) {
                    pendingNavStarted = false
                    val cmd = JSONObject().put("op", "read").put("expectsNav", false)
                    runScript("window.__pp(${p.id}, $cmd);")
                }
            }
        }
    }

    fun detach() {
        pending?.result?.cancel()
        pending = null
        pendingActionStep = null
        pendingNavStarted = false
        webView = null
    }

    private inner class Bridge {
        @JavascriptInterface
        fun onAction(json: String) {
            pendingActionStep = try { JSONObject(json) } catch (_: Exception) { null }
        }

        @JavascriptInterface
        fun post(json: String) {
            val o = try { JSONObject(json) } catch (_: Exception) { return }
            val p = pending ?: return
            if (o.optInt("id", -1) == p.id) {
                pending = null
                pendingNavStarted = false
                p.result.complete(o)
            }
        }
    }

    private fun runScript(call: String) {
        webView?.evaluateJavascript(BrowserScript.SOURCE + "\n" + call + "\ntrue;", null)
    }

    private fun isCommonCdnOrAntiBot(host: String): Boolean {
        val h = host.lowercase()
        return h.contains("filekeeper") ||
            h.contains("dlproxy") ||
            h.contains("akirabox") ||
            h.contains("mocha") ||
            h.contains("matchaup") ||
            h.contains("cloudflare") ||
            h.contains("challenges.cloudflare") ||
            h.contains("hcaptcha")
    }

    private fun updateSuperpsxSourceCandidate(urlString: String) {
        val trimmed = urlString.trim()
        if (trimmed.isBlank()) return
        val host = WebActionRecorder.extractHost(trimmed)?.lowercase() ?: return
        if (!host.endsWith("superpsx.com")) return
        val path = runCatching { URI(trimmed).path.orEmpty().lowercase() }.getOrDefault("")
        val query = runCatching { URI(trimmed).query.orEmpty() }.getOrDefault("")
        if (path.startsWith("/category/") || query.contains("s=")) return
        if (path.isNotBlank() && path != "/") {
            lastSuperpsxSourceCandidate = trimmed
        }
    }

    private fun trackHostAndNextHost(urlString: String) {
        val newHost = WebActionRecorder.extractHost(urlString) ?: return
        if (!visitedHosts.contains(newHost)) visitedHosts.add(newHost)
        val lastIdx = recordedSteps.lastIndex
        if (lastIdx >= 0) {
            val prev = recordedSteps[lastIdx]
            val prevHost = WebActionRecorder.extractHost(prev.pageUrl)
            if (prevHost != null && prevHost != newHost && prev.expectedNextHost.isBlank()) {
                recordedSteps[lastIdx] = prev.copy(expectedNextHost = newHost)
            }
        }
    }

    private fun handleCapturedPkgNavigation(urlString: String) {
        if (!urlString.startsWith("http://", ignoreCase = true) &&
            !urlString.startsWith("https://", ignoreCase = true)
        ) {
            return
        }
        lastCapturedPkgUrl = urlString
        trackHostAndNextHost(urlString)
        val p = pending
        if (p != null && p.expectsNav) {
            pendingNavStarted = false
            val cmd = JSONObject().put("op", "read").put("expectsNav", false)
            webView?.post { runScript("window.__pp(${p.id}, $cmd);") }
        }
    }

    private fun allowNavigation(raw: String): Boolean {
        if (raw == "about:blank") return true
        val u = BrowserPolicy.parseHttpsUrl(raw)
        if (u == null) {
            lastBlocked = raw
            return false
        }
        val host = u.host.lowercase()
        if (isCommonCdnOrAntiBot(host)) return true

        val pinned = pinnedSite
        if (openMode || pinned == null) return true
        val targetSite = BrowserPolicy.siteOf(host)
        if (targetSite == pinned) return true
        val allowedHosts = Allowlist.hosts().map { BrowserPolicy.siteOf(it) }.toSet()
        if (targetSite in allowedHosts) return true
        lastBlocked = u.host
        return false
    }

    override fun resetRun() {
        actions = 0
        lastBlocked = null
        lastCapturedPkgUrl = null
        pendingActionStep = null
        pendingNavStarted = false
        savedRecipesInRun = 0
        lastSavedSourceUrl = null
        lastSuperpsxSourceCandidate = null
        pinnedSite = null
        recordedSteps.clear()
        visitedHosts.clear()
    }

    override suspend fun execute(action: AgentAction): BrowserResult {
        if (webView == null) return BrowserResult.Error("O painel do navegador não está aberto.")
        if (actions >= BrowserPolicy.MAX_ACTIONS_PER_RUN) {
            return BrowserResult.Error("Limite de ${BrowserPolicy.MAX_ACTIONS_PER_RUN} ações atingido. Use finish com um resumo.")
        }
        actions++
        lastBlocked = null
        return try {
            when (action) {
                is AgentAction.Open -> open(action.url)
                is AgentAction.Back -> back()
                is AgentAction.Read -> page(callPage(JSONObject().put("op", "read").put("expectsNav", false), false))
                is AgentAction.Scroll -> page(
                    callPage(
                        JSONObject().put("op", "scroll")
                            .put("direction", if (action.down) "down" else "up")
                            .put("expectsNav", false),
                        false
                    )
                )
                is AgentAction.Click -> click(action)
                is AgentAction.Type -> type(action)
                is AgentAction.SaveRecipe -> saveRecipe(action)
                is AgentAction.Finish -> BrowserResult.Error("finish não é uma ação do navegador.")
            }
        } catch (e: TimeoutCancellationException) {
            BrowserResult.Error("Tempo esgotado esperando a página.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            BrowserResult.Error(e.message ?: "Erro no navegador.")
        }
    }

    private fun saveRecipe(action: AgentAction.SaveRecipe): BrowserResult {
        val origin = action.sourceUrl.trim()
            .ifBlank { lastSuperpsxSourceCandidate.orEmpty() }
            .ifBlank { last?.url.orEmpty() }
        if (origin.isBlank()) {
            return BrowserResult.Error("Nenhuma URL de origem informada para salvar a receita.")
        }
        if (recordedSteps.isEmpty()) {
            return BrowserResult.Error("Nenhum passo de clique/ação foi gravado antes de save_recipe.")
        }

        val originNormalized = origin.trim().removeSuffix("/")
        val originIndex = recordedSteps.indexOfLast {
            it.pageUrl.trim().removeSuffix("/") == originNormalized
        }
        val effectiveSteps = if (originIndex >= 0) {
            recordedSteps.subList(originIndex, recordedSteps.size).toList()
        } else {
            recordedSteps.toList()
        }

        val recipe = RecordedActionRecipe(
            sourceUrl = origin,
            steps = effectiveSteps,
            expectedPkgCount = 1,
            allowedHosts = visitedHosts.toList()
        )
        val saved = WebActionRecorder.saveRecipe(appContext, recipe)
        return if (saved) {
            savedRecipesInRun++
            lastSavedSourceUrl = origin
            updateSuperpsxSourceCandidate(origin)
            val currentUrl = last?.url ?: origin
            val currentText = last?.format() ?: "URL: $origin"
            BrowserResult.Page(currentText, currentUrl, "Receita salva com sucesso para origem: $origin")
        } else {
            BrowserResult.Error("Receita não salva: verifique se a origem \"$origin\" deriva de superpsx.com.")
        }
    }

    private fun page(s: PageSnapshot): BrowserResult {
        last = s
        updateSuperpsxSourceCandidate(s.url)
        val pkgNote = lastCapturedPkgUrl?.let { "PKG final detectado: $it." }
        val blockNote = lastBlocked?.let {
            "Navegação bloqueada para \"$it\" (fora do site atual/autorizado)."
        }
        val notice = listOfNotNull(pkgNote, blockNote).joinToString(" ").ifBlank { null }
        return BrowserResult.Page(s.format(), s.url, notice)
    }

    private suspend fun open(raw: String): BrowserResult {
        val u = BrowserPolicy.parseHttpsUrl(raw)
            ?: return BrowserResult.Error("Só são aceitas URLs https públicas (sem usuário/senha, sem rede local).")
        if (!Allowlist.isAllowed(u.toString()) && !isCommonCdnOrAntiBot(u.host)) {
            return BrowserResult.Error("URL não autorizada. Só abra sites que o usuário citou no pedido.")
        }
        openMode = true
        try {
            val p = newPending(expectsNav = true)
            onMain { webView?.loadUrl(u.toString()) }
            val snap = await(p, BrowserPolicy.LOAD_TIMEOUT_MS)
            pinnedSite = BrowserPolicy.siteOf(runCatching { URI(snap.url).host }.getOrNull() ?: u.host)
            WebActionRecorder.extractHost(snap.url)?.let { h ->
                if (!visitedHosts.contains(h)) visitedHosts.add(h)
            }
            return page(snap)
        } finally {
            openMode = false
        }
    }

    private suspend fun back(): BrowserResult {
        val wv = webView ?: return BrowserResult.Error("O painel do navegador não está aberto.")
        if (!withContext(Dispatchers.Main) { wv.canGoBack() }) return BrowserResult.Error("Não há página anterior.")
        val p = newPending(expectsNav = true)
        onMain { wv.goBack() }
        return page(await(p, BrowserPolicy.LOAD_TIMEOUT_MS))
    }

    private suspend fun click(a: AgentAction.Click): BrowserResult {
        val el = last?.elements?.firstOrNull { it.ref == a.ref }
            ?: return BrowserResult.Error("Elemento [${a.ref}] não existe. Use read para ver a lista atual.")
        if (BrowserPolicy.isRiskyElement(el)) {
            val ok = askUser("O agente quer clicar em \"${el.label}\" em ${last?.url}. Permitir?", "Permitir")
            if (!ok) return BrowserResult.Error("O usuário negou esta ação. Não tente de novo; pergunte o que ele prefere.")
        }
        pendingActionStep = null
        pendingNavStarted = false
        val cmd = JSONObject().put("op", "click").put("ref", a.ref).put("expectsNav", true)
        val snap = callPage(cmd, expectsNav = true)
        recordStepIfPresent(snap, el.href)
        return page(snap)
    }

    private suspend fun type(a: AgentAction.Type): BrowserResult {
        val snap = last
        val el = snap?.elements?.firstOrNull { it.ref == a.ref }
            ?: return BrowserResult.Error("Elemento [${a.ref}] não existe. Use read para ver a lista atual.")

        if (el.sensitive) {
            val ok = askUser("Preencha o campo \"${el.label}\" no painel e toque em Continuar.", "Continuar")
            if (!ok) return BrowserResult.Error("O usuário não preencheu o campo sensível.")
            lastBlocked = null
            val fresh = callPage(JSONObject().put("op", "read").put("expectsNav", false), false)
            last = fresh
            return BrowserResult.Page(fresh.format(), fresh.url, "O usuário preencheu o campo sensível. Continue.")
        }
        if (a.submit && snap != null && BrowserPolicy.pageHasSensitiveFields(snap)) {
            val ok = askUser("O agente quer enviar o formulário em ${snap.url}. Permitir?", "Permitir")
            if (!ok) return BrowserResult.Error("O usuário negou esta ação. Não tente de novo; pergunte o que ele prefere.")
        }
        pendingActionStep = null
        pendingNavStarted = false
        val cmd = JSONObject()
            .put("op", "type")
            .put("ref", a.ref)
            .put("text", a.text)
            .put("submit", a.submit)
            .put("expectsNav", a.submit)
        val resultSnap = callPage(cmd, expectsNav = a.submit)
        if (a.submit) {
            recordStepIfPresent(resultSnap, el.href)
        }
        return page(resultSnap)
    }

    private fun recordStepIfPresent(snap: PageSnapshot, fallbackHref: String?) {
        val stepObj = snap.rawLastAction ?: pendingActionStep ?: return
        pendingActionStep = null
        val selector = stepObj.optString("selector", "")
        if (selector.isBlank()) return
        val stepPageUrl = stepObj.optString("pageUrl", snap.url)
        val prevHost = WebActionRecorder.extractHost(stepPageUrl)
        val nextHost = WebActionRecorder.extractHost(snap.url)
        val expectedNext = if (prevHost != null && nextHost != null && prevHost != nextHost) {
            nextHost
        } else {
            ""
        }
        val step = RecordedWebStep(
            pageUrl = stepPageUrl,
            selector = selector,
            text = stepObj.optString("text", ""),
            href = stepObj.optString("href", fallbackHref.orEmpty()),
            tag = stepObj.optString("tag", ""),
            elementIndex = stepObj.optInt("elementIndex", -1),
            expectedNextHost = expectedNext
        )
        val lastStep = recordedSteps.lastOrNull()
        if (lastStep == null || lastStep.selector != step.selector || lastStep.pageUrl != step.pageUrl || lastStep.text != step.text) {
            recordedSteps.add(step)
        }
    }

    private fun newPending(expectsNav: Boolean): Pending {
        val p = Pending(nextId++, CompletableDeferred(), expectsNav)
        pending = p
        return p
    }

    private suspend fun callPage(cmd: JSONObject, expectsNav: Boolean): PageSnapshot {
        val p = newPending(expectsNav)
        onMain { runScript("window.__pp(${p.id}, $cmd);") }
        return await(p, BrowserPolicy.STEP_TIMEOUT_MS)
    }

    private suspend fun await(p: Pending, timeoutMs: Long): PageSnapshot {
        try {
            val o = withTimeout(timeoutMs) { p.result.await() }
            if (!o.optBoolean("ok")) throw IllegalStateException(o.optString("error", "Erro na página."))
            return PageSnapshot.fromJson(o.getJSONObject("data"))
        } finally {
            if (pending === p) {
                pending = null
                pendingNavStarted = false
            }
        }
    }

    private suspend fun onMain(block: () -> Unit) = withContext(Dispatchers.Main) { block() }
}
