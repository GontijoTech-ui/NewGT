package com.gtstore.agent

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Message
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.gtstore.CatalogManager
import com.gtstore.RecordedActionRecipe
import com.gtstore.RecordedWebStep
import com.gtstore.WebActionRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class HttpAgentBrowser(
    private val appContext: Context,
    private val catalogManager: CatalogManager,
    private val askUser: suspend (message: String, positiveLabel: String) -> Boolean
) : AgentBrowser {

    private data class HttpElement(
        val ref: Int,
        val tag: String,
        val type: String?,
        val label: String,
        val href: String?,
        val selector: String,
        val sensitive: Boolean,
        val disabled: Boolean,
        val formAction: String? = null,
        val inputName: String? = null
    )

    private data class HttpPageState(
        val url: String,
        val title: String,
        val fullText: String,
        val allElements: List<HttpElement>,
        val textOffset: Int = 0
    )

    private class Pending(
        val id: Int,
        val result: CompletableDeferred<JSONObject>,
        val expectsNav: Boolean
    )

    private val cookieManager: CookieManager by lazy {
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
        }
    }

    private val cleanUserAgent: String by lazy {
        runCatching {
            WebSettings.getDefaultUserAgent(appContext)
                .replace("; wv", "")
                .replace("Version/4.0 ", "")
        }.getOrDefault(
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        )
    }

    @Volatile var savedRecipesInRun: Int = 0
        private set
    @Volatile var lastSavedSourceUrl: String? = null
        private set

    private var actions = 0
    private var pinnedSite: String? = null
    private var openMode = false
    private var lastBlocked: String? = null
    private var lastCapturedPkgUrl: String? = null
    private var lastCapturedPkgFileName: String? = null
    private var lastRegisteredPkgUrl: String? = null
    private var lastSuperpsxSourceCandidate: String? = null

    private val recordedSteps = mutableListOf<RecordedWebStep>()
    private val visitedHosts = mutableListOf<String>()

    private var currentHttp: HttpPageState? = null
    private val httpHistory = mutableListOf<String>()

    private var tempWebView: WebView? = null
    private var nextId = 1
    @Volatile private var pending: Pending? = null
    @Volatile private var pendingNavStarted = false
    @Volatile private var pendingActionStep: JSONObject? = null
    private var lastWebSnap: PageSnapshot? = null

    override fun resetRun() {
        actions = 0
        openMode = false
        pinnedSite = null
        lastBlocked = null
        lastCapturedPkgUrl = null
        lastCapturedPkgFileName = null
        lastRegisteredPkgUrl = null
        lastSuperpsxSourceCandidate = null
        savedRecipesInRun = 0
        lastSavedSourceUrl = null
        recordedSteps.clear()
        visitedHosts.clear()
        currentHttp = null
        httpHistory.clear()
        lastWebSnap = null
        pendingActionStep = null
        pendingNavStarted = false
        pending?.result?.cancel()
        pending = null
        destroyTempWebViewAsync()
    }

    fun detach() {
        pending?.result?.cancel()
        pending = null
        pendingNavStarted = false
        pendingActionStep = null
        destroyTempWebViewAsync()
    }

    override suspend fun execute(action: AgentAction): BrowserResult {
        if (actions >= BrowserPolicy.MAX_ACTIONS_PER_RUN) {
            return BrowserResult.Error("Limite de ${BrowserPolicy.MAX_ACTIONS_PER_RUN} ações atingido. Use finish com um resumo.")
        }
        actions++
        lastBlocked = null

        return try {
            when (action) {
                is AgentAction.Open -> open(action.url)
                is AgentAction.Back -> back()
                is AgentAction.Read -> readCurrent()
                is AgentAction.Scroll -> scroll(action.down)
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
            BrowserResult.Error(e.message ?: "Erro ao acessar a página.")
        }
    }

    private suspend fun open(rawUrl: String): BrowserResult {
        val u = BrowserPolicy.parseHttpsUrl(rawUrl)
            ?: return BrowserResult.Error("Só são aceitas URLs https públicas (sem usuário/senha, sem rede local).")
        if (!Allowlist.isAllowed(u.toString()) && !isCommonCdnOrAntiBot(u.host)) {
            return BrowserResult.Error("URL não autorizada. Só abra sites que o usuário citou no pedido.")
        }

        openMode = true
        return try {
            if (isJsHosterHost(u.host)) {
                val referer = currentHttp?.url ?: lastSuperpsxSourceCandidate
                openInTempWebView(u.toString(), referer)
            } else {
                destroyTempWebView()
                val referer = currentHttp?.url
                fetchAndRenderHttp(u.toString(), referer, pushHistory = true)
            }
        } finally {
            openMode = false
        }
    }

    private suspend fun readCurrent(): BrowserResult {
        val wv = tempWebView
        if (wv != null) {
            val snap = callWebViewPage(JSONObject().put("op", "read").put("expectsNav", false), expectsNav = false)
            return pageFromWebSnap(snap)
        }
        val state = currentHttp ?: return BrowserResult.Error("Nenhuma página aberta no momento.")
        return pageFromHttpState(state)
    }

    private suspend fun scroll(down: Boolean): BrowserResult {
        val wv = tempWebView
        if (wv != null) {
            val snap = callWebViewPage(
                JSONObject()
                    .put("op", "scroll")
                    .put("direction", if (down) "down" else "up")
                    .put("expectsNav", false),
                expectsNav = false
            )
            return pageFromWebSnap(snap)
        }

        val state = currentHttp ?: return BrowserResult.Error("Nenhuma página aberta para rolar.")
        val maxOffset = (state.fullText.length - MAX_TEXT_CHARS).coerceAtLeast(0)
        val delta = if (down) SCROLL_STEP_CHARS else -SCROLL_STEP_CHARS
        val nextOffset = (state.textOffset + delta).coerceIn(0, maxOffset)
        val updated = state.copy(textOffset = nextOffset)
        currentHttp = updated
        return pageFromHttpState(updated)
    }

    private suspend fun back(): BrowserResult {
        val wv = tempWebView
        if (wv != null) {
            val canGoBack = withContext(Dispatchers.Main) { wv.canGoBack() }
            if (canGoBack) {
                val p = newPending(expectsNav = true)
                onMain { wv.goBack() }
                return pageFromWebSnap(awaitPending(p, BrowserPolicy.LOAD_TIMEOUT_MS))
            }
            destroyTempWebView()
            val prevHttp = currentHttp
            if (prevHttp != null) return pageFromHttpState(prevHttp)
        }

        if (httpHistory.size <= 1) {
            return BrowserResult.Error("Não há página anterior.")
        }
        httpHistory.removeAt(httpHistory.lastIndex)
        val prevUrl = httpHistory.last()
        return fetchAndRenderHttp(prevUrl, referer = null, pushHistory = false)
    }

    private suspend fun click(a: AgentAction.Click): BrowserResult {
        if (tempWebView != null) {
            val el = lastWebSnap?.elements?.firstOrNull { it.ref == a.ref }
                ?: return BrowserResult.Error(missingWebRefMessage(a.ref))
            if (BrowserPolicy.isRiskyElement(el)) {
                val ok = askUser("O agente quer clicar em \"${el.label}\" em ${lastWebSnap?.url}. Permitir?", "Permitir")
                if (!ok) return BrowserResult.Error("O usuário negou esta ação. Não tente de novo; pergunte o que ele prefere.")
            }
            pendingActionStep = null
            val isJsHosterBtn = isJsHosterHost(runCatching { URI(lastWebSnap?.url.orEmpty()).host.orEmpty() }.getOrDefault("")) &&
                (el.tag == "button" || el.label.contains("download", ignoreCase = true))
            var snap: PageSnapshot? = null
            val totalTries = if (isJsHosterBtn) 3 else 1
            for (tryIdx in 1..totalTries) {
                if (lastCapturedPkgUrl != null) break
                val cmd = JSONObject().put("op", "click").put("ref", a.ref).put("expectsNav", true)
                snap = callWebViewPage(cmd, expectsNav = true)
                recordWebStepIfPresent(snap, el.href)
                if (lastCapturedPkgUrl != null || !isJsHosterBtn) break
                if (tryIdx < totalTries) delay(1_500L)
            }
            return pageFromWebSnap(snap!!)
        }

        val state = currentHttp ?: return BrowserResult.Error("Nenhuma página aberta.")
        val el = state.allElements.firstOrNull { it.ref == a.ref }
            ?: return BrowserResult.Error(missingHttpRefMessage(a.ref, state.allElements))

        val pageEl = PageElement(
            ref = el.ref,
            tag = el.tag,
            type = el.type,
            label = el.label,
            href = el.href,
            sensitive = el.sensitive,
            disabled = el.disabled
        )
        if (BrowserPolicy.isRiskyElement(pageEl)) {
            val ok = askUser("O agente quer clicar em \"${el.label}\" em ${state.url}. Permitir?", "Permitir")
            if (!ok) return BrowserResult.Error("O usuário negou esta ação. Não tente de novo; pergunte o que ele prefere.")
        }

        val targetHref = el.href?.trim().orEmpty()
        if (targetHref.isBlank()) {
            return BrowserResult.Error("O elemento [${a.ref}] (${el.label}) não possui link navegável nesta página HTTP.")
        }

        val targetUri = BrowserPolicy.parseHttpsUrl(targetHref)
            ?: return BrowserResult.Error("Link inválido ou bloqueado pela política de segurança: $targetHref")

        if (!allowNavigation(targetHref)) {
            return BrowserResult.Error("Navegação bloqueada para \"${targetUri.host}\" (fora da allowlist).")
        }

        val prevHost = WebActionRecorder.extractHost(state.url)
        val nextHost = WebActionRecorder.extractHost(targetHref)
        val expectedNext = if (prevHost != null && nextHost != null && prevHost != nextHost) nextHost else ""
        addRecordedStep(
            RecordedWebStep(
                pageUrl = state.url,
                selector = el.selector,
                text = el.label.take(120),
                href = targetHref,
                tag = el.tag,
                elementIndex = (el.ref - 1).coerceAtLeast(0),
                expectedNextHost = expectedNext
            )
        )
        nextHost?.let { if (!visitedHosts.contains(it)) visitedHosts.add(it) }

        if (looksLikePkgUrl(targetHref)) {
            registerCapturedPkg(targetHref, null, null)
            return pageFromHttpState(state)
        }

        if (isJsHosterHost(targetUri.host)) {
            return openInTempWebView(targetHref, referer = state.url)
        }

        return fetchAndRenderHttp(targetHref, referer = state.url, pushHistory = true)
    }

    private suspend fun type(a: AgentAction.Type): BrowserResult {
        if (tempWebView != null) {
            val snap = lastWebSnap
            val el = snap?.elements?.firstOrNull { it.ref == a.ref }
                ?: return BrowserResult.Error(missingWebRefMessage(a.ref))
            if (el.sensitive) {
                val ok = askUser("Preencha o campo \"${el.label}\" no painel e toque em Continuar.", "Continuar")
                if (!ok) return BrowserResult.Error("O usuário não preencheu o campo sensível.")
                val fresh = callWebViewPage(JSONObject().put("op", "read").put("expectsNav", false), false)
                return pageFromWebSnap(fresh)
            }
            pendingActionStep = null
            val cmd = JSONObject()
                .put("op", "type")
                .put("ref", a.ref)
                .put("text", a.text)
                .put("submit", a.submit)
                .put("expectsNav", a.submit)
            val resultSnap = callWebViewPage(cmd, expectsNav = a.submit)
            if (a.submit) recordWebStepIfPresent(resultSnap, el.href)
            return pageFromWebSnap(resultSnap)
        }

        val state = currentHttp ?: return BrowserResult.Error("Nenhuma página aberta.")
        val el = state.allElements.firstOrNull { it.ref == a.ref }
            ?: return BrowserResult.Error(missingHttpRefMessage(a.ref, state.allElements))
        if (el.sensitive) {
            return BrowserResult.Error("Campo sensível não pode ser preenchido automaticamente em modo HTTP.")
        }
        val actionBase = el.formAction?.takeIf { it.isNotBlank() } ?: state.url
        val paramName = el.inputName?.takeIf { it.isNotBlank() } ?: "s"
        val encoded = URLEncoder.encode(a.text, "UTF-8")
        val sep = if (actionBase.contains("?")) "&" else "?"
        val targetUrl = "$actionBase$sep$paramName=$encoded"
        return fetchAndRenderHttp(targetUrl, referer = state.url, pushHistory = true)
    }

    private suspend fun fetchAndRenderHttp(
        rawUrl: String,
        referer: String?,
        pushHistory: Boolean
    ): BrowserResult = withContext(Dispatchers.IO) {
        var currentUrl = rawUrl
        var currentReferer = referer

        for (hop in 0 until MAX_REDIRECTS) {
            val uri = BrowserPolicy.parseHttpsUrl(currentUrl)
                ?: return@withContext BrowserResult.Error("URL bloqueada ou inválida: $currentUrl")

            if (!allowNavigation(currentUrl)) {
                return@withContext BrowserResult.Error("Navegação bloqueada para \"${uri.host}\".")
            }

            if (looksLikePkgUrl(currentUrl)) {
                registerCapturedPkg(currentUrl, null, null)
                val existing = currentHttp
                return@withContext if (existing != null) {
                    pageFromHttpState(existing)
                } else {
                    BrowserResult.Page(
                        text = "URL: $currentUrl\nTÍTULO: PKG detectado\nTEXTO:\nDownload direto detectado.\nELEMENTOS:\n(nenhum)\nROLAGEM: 0/0",
                        url = currentUrl,
                        notice = buildNotice(0),
                        scrollY = 0
                    )
                }
            }

            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = BrowserPolicy.LOAD_TIMEOUT_MS.toInt()
                readTimeout = BrowserPolicy.LOAD_TIMEOUT_MS.toInt()
                requestMethod = "GET"
                setRequestProperty("User-Agent", cleanUserAgent)
                setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                setRequestProperty("Accept-Language", "pt-BR,pt;q=0.9,en-US;q=0.8,en;q=0.7")
                setRequestProperty("Upgrade-Insecure-Requests", "1")
                if (!currentReferer.isNullOrBlank()) {
                    setRequestProperty("Referer", currentReferer)
                }
                cookieManager.getCookie(currentUrl)?.takeIf { it.isNotBlank() }?.let { cookie ->
                    setRequestProperty("Cookie", cookie)
                }
            }

            try {
                val code = conn.responseCode
                saveResponseCookies(currentUrl, conn)

                if (code in 300..399) {
                    val location = conn.getHeaderField("Location")?.trim().orEmpty()
                    if (location.isBlank()) {
                        return@withContext BrowserResult.Error("Redirecionamento vazio (HTTP $code).")
                    }
                    val resolved = URI(currentUrl).resolve(location).toString()
                    trackHostTransition(currentUrl, resolved)
                    currentReferer = currentUrl
                    currentUrl = resolved
                    continue
                }

                val contentDisposition = conn.getHeaderField("Content-Disposition")
                val contentType = conn.contentType.orEmpty()
                val looksPkgAttachment = looksLikePkgUrl(currentUrl) ||
                    contentDisposition?.contains(".pkg", ignoreCase = true) == true ||
                    (contentType.contains("octet-stream", ignoreCase = true) &&
                        URLUtil.guessFileName(currentUrl, contentDisposition, contentType).endsWith(".pkg", ignoreCase = true))

                if (looksPkgAttachment) {
                    registerCapturedPkg(currentUrl, contentDisposition, contentType)
                    val existing = currentHttp
                    return@withContext if (existing != null) {
                        pageFromHttpState(existing)
                    } else {
                        BrowserResult.Page(
                            text = "URL: $currentUrl\nTÍTULO: PKG\nTEXTO:\nPKG pronto.\nELEMENTOS:\n(nenhum)\nROLAGEM: 0/0",
                            url = currentUrl,
                            notice = buildNotice(0),
                            scrollY = 0
                        )
                    }
                }

                val bodyBytes = readStreamLimited(
                    if (code >= 400) conn.errorStream ?: conn.inputStream else conn.inputStream,
                    MAX_HTML_BYTES
                )
                val html = bodyBytes.toString(StandardCharsets.UTF_8)

                if (isAntiBotChallenge(code, conn, html)) {
                    return@withContext openInTempWebView(currentUrl, currentReferer)
                }

                if (code >= 400) {
                    return@withContext BrowserResult.Error("HTTP $code ao acessar $currentUrl")
                }

                val doc = Jsoup.parse(html, currentUrl)
                val state = parseDocumentToState(doc, currentUrl)
                pinnedSite = BrowserPolicy.siteOf(uri.host)
                WebActionRecorder.extractHost(currentUrl)?.let { h ->
                    if (!visitedHosts.contains(h)) visitedHosts.add(h)
                }
                updateSuperpsxCandidate(currentUrl)
                currentHttp = state
                if (pushHistory && httpHistory.lastOrNull() != currentUrl) {
                    httpHistory.add(currentUrl)
                }
                return@withContext pageFromHttpState(state)
            } finally {
                conn.disconnect()
            }
        }

        BrowserResult.Error("Muitos redirecionamentos ao acessar $rawUrl")
    }

    private fun parseDocumentToState(doc: Document, url: String): HttpPageState {
        val title = doc.title().trim()
        val elements = mutableListOf<HttpElement>()
        val seenHrefs = HashSet<String>()
        var refCounter = 1

        fun addElement(
            tag: String,
            type: String?,
            label: String,
            href: String?,
            selector: String,
            sensitive: Boolean = false,
            disabled: Boolean = false,
            formAction: String? = null,
            inputName: String? = null
        ) {
            if (elements.size >= MAX_HTTP_ELEMENTS) return
            val cleanLabel = label.replace(Regex("\\s+"), " ").trim().take(80)
            val cleanHref = href?.trim()?.takeIf { it.isNotBlank() }
            if (cleanHref != null) {
                if (isNoiseHref(cleanHref)) return
                if (!seenHrefs.add(cleanHref)) return
            }
            if (cleanLabel.isBlank() && cleanHref == null && tag != "input") return
            elements.add(
                HttpElement(
                    ref = refCounter++,
                    tag = tag,
                    type = type,
                    label = cleanLabel.ifBlank { cleanHref?.substringAfterLast('/') ?: tag },
                    href = cleanHref,
                    selector = selector,
                    sensitive = sensitive,
                    disabled = disabled,
                    formAction = formAction,
                    inputName = inputName
                )
            )
        }

        val spsxFiles = doc.select(".spsx-file")
        if (spsxFiles.isNotEmpty()) {
            for (fileBox in spsxFiles) {
                val fileName = fileBox.selectFirst(".spsx-file-name")?.text()?.trim().orEmpty()
                val fileNote = fileBox.selectFirst(".spsx-file-note")?.text()?.trim().orEmpty()
                val prefix = listOf(fileName, fileNote).filter { it.isNotBlank() }.joinToString(" ")
                for (a in fileBox.select(".spsx-file-hosts a[href], a[href]")) {
                    val absHref = a.absUrl("href").ifBlank { a.attr("href") }
                    val hostText = a.text().trim().ifBlank { a.attr("data-host") }
                    val label = if (prefix.isNotBlank()) "$prefix - $hostText" else hostText
                    addElement(
                        tag = "a",
                        type = null,
                        label = label,
                        href = absHref,
                        selector = buildCssSelector(a)
                    )
                }
            }
        }

        val searchLinks = doc.select(
            "article h2 a[href], article h3 a[href], .entry-title a[href], .penci-grid-item h2 a[href], .penci-wrapper-posts-content article a[href]"
        )
        for (a in searchLinks) {
            val absHref = a.absUrl("href").ifBlank { a.attr("href") }
            val label = linkLabel(a)
            if (label.isNotBlank()) {
                addElement("a", null, label, absHref, buildCssSelector(a))
            }
        }

        val mainRoot = doc.selectFirst("#spsx-v1-0, main, #main, .penci-wrapper-posts-content, .entry-content, .post-entry, article")
            ?: doc.body()
        if (mainRoot != null) {
            val cleanedRoot = mainRoot.clone().apply {
                select("aside, .sidebar, .share-box, .penci-post-share-box, .related-posts, .penci-related-posts").remove()
            }
            for (a in cleanedRoot.select("a[href]")) {
                val absHref = a.absUrl("href").ifBlank { a.attr("href") }
                addElement("a", null, linkLabel(a), absHref, buildCssSelector(a))
            }
            for (navA in doc.select(".penci-pagination a[href], .pagination a[href], .nav-links a[href]")) {
                val absHref = navA.absUrl("href").ifBlank { navA.attr("href") }
                addElement("a", null, "Página: ${linkLabel(navA)}", absHref, buildCssSelector(navA))
            }
            for (input in doc.select("input:not([type=hidden]), textarea")) {
                val typeAttr = input.attr("type").lowercase().ifBlank { "text" }
                val nameAttr = input.attr("name")
                val form = input.closest("form")
                val formAction = form?.absUrl("action")?.ifBlank { form.attr("action") }
                val label = input.attr("placeholder")
                    .ifBlank { input.attr("aria-label") }
                    .ifBlank { nameAttr }
                    .ifBlank { "campo $typeAttr" }
                val isSensitive = typeAttr == "password" ||
                    Regex("card|cvv|cvc|senha|password|cpf|token|otp", RegexOption.IGNORE_CASE)
                        .containsMatchIn("$nameAttr ${input.id()}")
                addElement(
                    tag = input.tagName().lowercase(),
                    type = typeAttr,
                    label = label,
                    href = null,
                    selector = buildCssSelector(input),
                    sensitive = isSensitive,
                    disabled = input.hasAttr("disabled"),
                    formAction = formAction,
                    inputName = nameAttr
                )
            }
        }

        val textDoc = (doc.selectFirst("#spsx-v1-0, main, #main, .penci-wrapper-posts-content, article") ?: doc.body())
            ?.clone()
            ?.apply {
                select("script, style, noscript, svg, aside, .sidebar, .share-box, .penci-post-share-box").remove()
            }

        val fullText = buildString {
            if (spsxFiles.isNotEmpty()) {
                for (fileBox in spsxFiles) {
                    val fName = fileBox.selectFirst(".spsx-file-name")?.text()?.trim().orEmpty()
                    val fNote = fileBox.selectFirst(".spsx-file-note")?.text()?.trim().orEmpty()
                    if (fName.isNotBlank() || fNote.isNotBlank()) {
                        appendLine("• $fName ${if (fNote.isNotBlank()) "($fNote)" else ""}".trim())
                    }
                }
                appendLine()
            }
            val rawText = textDoc?.text().orEmpty().replace(Regex("\\s{2,}"), " ").trim()
            append(rawText)
        }.trim()

        return HttpPageState(
            url = url,
            title = title,
            fullText = fullText,
            allElements = elements,
            textOffset = 0
        )
    }

    private fun pageFromHttpState(state: HttpPageState): BrowserResult.Page {
        val textSlice = if (state.fullText.length <= MAX_TEXT_CHARS) {
            state.fullText
        } else {
            val start = state.textOffset.coerceIn(0, (state.fullText.length - MAX_TEXT_CHARS).coerceAtLeast(0))
            state.fullText.substring(start, (start + MAX_TEXT_CHARS).coerceAtMost(state.fullText.length))
        }
        val scrollMax = (state.fullText.length - MAX_TEXT_CHARS).coerceAtLeast(0)
        val snap = PageSnapshot(
            url = state.url,
            title = state.title,
            text = textSlice,
            elements = state.allElements.map {
                PageElement(
                    ref = it.ref,
                    tag = it.tag,
                    type = it.type,
                    label = it.label,
                    href = it.href,
                    sensitive = it.sensitive,
                    disabled = it.disabled
                )
            },
            scrollY = state.textOffset,
            scrollMax = scrollMax
        )
        return BrowserResult.Page(
            text = snap.format(),
            url = state.url,
            notice = buildNotice(state.allElements.size),
            scrollY = state.textOffset
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun ensureTempWebView(): WebView = withContext(Dispatchers.Main) {
        tempWebView?.let { return@withContext it }

        val dm = appContext.resources.displayMetrics
        val viewWidth = dm.widthPixels.coerceAtLeast(1080)
        val viewHeight = dm.heightPixels.coerceAtLeast(1920)

        val wv = WebView(appContext).apply {
            settings.apply {
                userAgentString = cleanUserAgent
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
            measure(
                View.MeasureSpec.makeMeasureSpec(viewWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(viewHeight, View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, viewWidth, viewHeight)

            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(this, true)
            addJavascriptInterface(Bridge(), "AgentBridge")

            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean = true
                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean = false
            }

            setDownloadListener { url, _, contentDisposition, mimeType, _ ->
                handleCapturedPkgNavigation(url, contentDisposition, mimeType)
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val urlString = request.url.toString()
                    if (urlString.contains("filekeeper.net", ignoreCase = true)) {
                        trackHostAndNextHost(urlString)
                        return false
                    }
                    if (looksLikePkgUrl(urlString)) {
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
                    val isPkg = looksLikePkgUrl(url)
                    if (isNotIntermediate && !isPkg && !allowNavigation(url)) {
                        view.stopLoading()
                        val fallback = lastWebSnap?.url.orEmpty()
                        if (fallback.isNotBlank() && view.url != fallback) {
                            view.loadUrl(fallback)
                        }
                        return
                    }
                    val p = pending
                    if (p != null && p.expectsNav && !isPkg) {
                        pendingNavStarted = true
                    }
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    if (!url.isNullOrBlank()) {
                        val isPkg = looksLikePkgUrl(url)
                        if (!isPkg && allowNavigation(url)) {
                            WebActionRecorder.extractHost(url)?.let { h ->
                                if (!visitedHosts.contains(h)) visitedHosts.add(h)
                            }
                            updateSuperpsxCandidate(url)
                        }
                        cookieManager.flush()
                    }
                    view.evaluateJavascript(
                        "(function(){try{window.dispatchEvent(new Event('resize'));window.dispatchEvent(new Event('scroll'));}catch(e){}})();",
                        null
                    )
                    val p = pending ?: return
                    if (p.expectsNav) {
                        pendingNavStarted = false
                        val cmd = JSONObject()
                            .put("op", "read")
                            .put("expectsNav", false)
                            .put("fromNavFinish", true)
                        runScript("window.__pp(${p.id}, $cmd);")
                    }
                }
            }
        }
        tempWebView = wv
        wv
    }

    private suspend fun openInTempWebView(targetUrl: String, referer: String?): BrowserResult {
        val wv = ensureTempWebView()
        val p = newPending(expectsNav = true)
        val headers = if (!referer.isNullOrBlank()) mapOf("Referer" to referer) else emptyMap()
        onMain {
            if (headers.isNotEmpty()) wv.loadUrl(targetUrl, headers) else wv.loadUrl(targetUrl)
        }
        var snap = awaitPending(p, BrowserPolicy.LOAD_TIMEOUT_MS)

        val targetHost = runCatching { URI(targetUrl).host.orEmpty() }.getOrDefault("")
        if (isJsHosterHost(targetHost)) {
            if (snap.elements.isEmpty()) {
                repeat(8) {
                    if (lastCapturedPkgUrl != null) return@repeat
                    delay(450L)
                    snap = callWebViewPage(JSONObject().put("op", "read").put("expectsNav", false), expectsNav = false)
                    if (snap.elements.isNotEmpty() || lastCapturedPkgUrl != null) return@repeat
                }
            }
            // Espera 5 segundos para o Turnstile/scripts terminarem antes do agente clicar
            if (lastCapturedPkgUrl == null) {
                delay(5_000L)
                snap = callWebViewPage(JSONObject().put("op", "read").put("expectsNav", false), expectsNav = false)
            }
        }

        runCatching { URI(snap.url.ifBlank { targetUrl }).host }.getOrNull()?.let { h ->
            if (pinnedSite == null) pinnedSite = BrowserPolicy.siteOf(h)
        }
        WebActionRecorder.extractHost(snap.url)?.let { h ->
            if (!visitedHosts.contains(h)) visitedHosts.add(h)
        }
        return pageFromWebSnap(snap)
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
                val fromNav = o.optBoolean("fromNavFinish", false)
                if (pendingNavStarted && p.expectsNav && !fromNav) {
                    return
                }
                pending = null
                pendingNavStarted = false
                p.result.complete(o)
            }
        }
    }

    private fun runScript(call: String) {
        tempWebView?.evaluateJavascript(BrowserScript.SOURCE + "\n" + call + "\ntrue;", null)
    }

    private fun newPending(expectsNav: Boolean): Pending {
        pendingNavStarted = false
        val p = Pending(nextId++, CompletableDeferred(), expectsNav)
        pending = p
        return p
    }

    private suspend fun callWebViewPage(cmd: JSONObject, expectsNav: Boolean): PageSnapshot {
        val p = newPending(expectsNav)
        onMain { runScript("window.__pp(${p.id}, $cmd);") }
        val timeout = if (expectsNav) BrowserPolicy.LOAD_TIMEOUT_MS else BrowserPolicy.STEP_TIMEOUT_MS
        return awaitPending(p, timeout)
    }

    private suspend fun awaitPending(p: Pending, timeoutMs: Long): PageSnapshot {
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

    private fun pageFromWebSnap(s: PageSnapshot): BrowserResult {
        lastWebSnap = s
        updateSuperpsxCandidate(s.url)
        return BrowserResult.Page(
            text = s.format(),
            url = s.url,
            notice = buildNotice(s.elements.size),
            scrollY = s.scrollY
        )
    }

    private fun handleCapturedPkgNavigation(
        urlString: String,
        contentDisposition: String? = null,
        mimeType: String? = null
    ) {
        if (!urlString.startsWith("http://", ignoreCase = true) &&
            !urlString.startsWith("https://", ignoreCase = true)
        ) {
            return
        }
        registerCapturedPkg(urlString, contentDisposition, mimeType)
        val p = pending
        if (p != null && p.expectsNav) {
            pendingNavStarted = false
            val cmd = JSONObject()
                .put("op", "read")
                .put("expectsNav", false)
                .put("fromNavFinish", true)
            runScript("window.__pp(${p.id}, $cmd);")
        }
    }

    private suspend fun destroyTempWebView() {
        val wv = tempWebView ?: return
        tempWebView = null
        lastWebSnap = null
        withContext(Dispatchers.Main) {
            runCatching {
                wv.stopLoading()
                wv.destroy()
            }
        }
    }

    private fun destroyTempWebViewAsync() {
        val wv = tempWebView ?: return
        tempWebView = null
        lastWebSnap = null
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching {
                wv.stopLoading()
                wv.destroy()
            }
        }
    }

    private suspend fun saveRecipe(action: AgentAction.SaveRecipe): BrowserResult {
        val origin = action.sourceUrl.trim().ifBlank {
            lastSuperpsxSourceCandidate ?: currentHttp?.url ?: lastWebSnap?.url.orEmpty()
        }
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
        if (!saved) {
            return BrowserResult.Error("Receita não salva: verifique se a origem \"$origin\" deriva de superpsx.com.")
        }
        savedRecipesInRun++
        lastSavedSourceUrl = origin

        var catalogNote = ""
        val pkgUrl = lastCapturedPkgUrl
        if (!pkgUrl.isNullOrBlank() && pkgUrl != lastRegisteredPkgUrl) {
            val fileName = lastCapturedPkgFileName.orEmpty().ifBlank {
                URLUtil.guessFileName(pkgUrl, null, null).trim().ifBlank { "download.pkg" }
            }
            val opResult = withContext(Dispatchers.IO) {
                catalogManager.registerOrUpdateCaptured(
                    sourceUrl = origin,
                    directUrl = pkgUrl,
                    fileName = fileName
                )
            }
            if (opResult.success) {
                lastRegisteredPkgUrl = pkgUrl
                catalogNote = " | Catálogo: ${opResult.message}"
            } else {
                catalogNote = " | Aviso catálogo: ${opResult.message}"
            }
        }

        destroyTempWebView()

        val activeUrl = currentHttp?.url ?: lastWebSnap?.url ?: origin
        val activeText = lastWebSnap?.format()
            ?: currentHttp?.let { pageFromHttpState(it).text }
            ?: "URL: $origin"
        return BrowserResult.Page(
            text = activeText,
            url = activeUrl,
            notice = "Receita salva com sucesso para origem: $origin$catalogNote",
            scrollY = 0
        )
    }

    private fun recordWebStepIfPresent(snap: PageSnapshot, fallbackHref: String?) {
        val stepObj = snap.rawLastAction ?: pendingActionStep ?: return
        pendingActionStep = null
        val selector = stepObj.optString("selector", "")
        if (selector.isBlank()) return
        val stepPageUrl = stepObj.optString("pageUrl", snap.url)
        val prevHost = WebActionRecorder.extractHost(stepPageUrl)
        val nextHost = WebActionRecorder.extractHost(snap.url)
        val expectedNext = if (prevHost != null && nextHost != null && prevHost != nextHost) nextHost else ""
        addRecordedStep(
            RecordedWebStep(
                pageUrl = stepPageUrl,
                selector = selector,
                text = stepObj.optString("text", ""),
                href = stepObj.optString("href", fallbackHref.orEmpty()),
                tag = stepObj.optString("tag", ""),
                elementIndex = stepObj.optInt("elementIndex", -1),
                expectedNextHost = expectedNext
            )
        )
    }

    private fun addRecordedStep(step: RecordedWebStep) {
        val lastStep = recordedSteps.lastOrNull()
        if (lastStep == null || lastStep.selector != step.selector || lastStep.pageUrl != step.pageUrl || lastStep.text != step.text) {
            recordedSteps.add(step)
        }
    }

    private fun registerCapturedPkg(urlString: String, contentDisposition: String?, mimeType: String?) {
        lastCapturedPkgUrl = urlString
        lastCapturedPkgFileName = URLUtil.guessFileName(urlString, contentDisposition, mimeType)
            .trim()
            .ifBlank { "download.pkg" }
        WebActionRecorder.extractHost(urlString)?.let { h ->
            if (!visitedHosts.contains(h)) visitedHosts.add(h)
        }
    }

    private fun buildNotice(refsCount: Int): String? {
        val refsInfo = "[refs=$refsCount]"
        val pkgNote = lastCapturedPkgUrl?.let { pkgUrl ->
            val src = lastSuperpsxSourceCandidate
            if (!src.isNullOrBlank()) {
                "PKG final detectado: $pkgUrl. Chame save_recipe com source_url=\"$src\"."
            } else {
                "PKG final detectado: $pkgUrl. Chame save_recipe com a URL do jogo em superpsx.com."
            }
        }
        val blockNote = lastBlocked?.let {
            "Navegação bloqueada para \"$it\" (fora do site atual/autorizado)."
        }
        return listOfNotNull(refsInfo, pkgNote, blockNote).joinToString(" ").ifBlank { null }
    }

    private fun allowNavigation(raw: String): Boolean {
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

    private fun isJsHosterHost(host: String): Boolean {
        val h = host.lowercase()
        return h.contains("mocha.") ||
            h.contains("akirabox.") ||
            h.contains("matchaup.") ||
            h.contains("filekeeper.")
    }

    private fun looksLikePkgUrl(url: String): Boolean =
        url.substringBefore("?").endsWith(".pkg", ignoreCase = true)

    private fun isAntiBotChallenge(code: Int, conn: HttpURLConnection, html: String): Boolean {
        if (conn.getHeaderField("cf-mitigated")?.equals("challenge", ignoreCase = true) == true) return true
        if (code == 403 || code == 503 || code == 429) {
            if (html.contains("Just a moment", ignoreCase = true) ||
                html.contains("challenge-platform", ignoreCase = true) ||
                html.contains("_cf_chl_opt", ignoreCase = true) ||
                html.contains("cf-turnstile", ignoreCase = true)
            ) {
                return true
            }
        }
        return false
    }

    private fun saveResponseCookies(url: String, conn: HttpURLConnection) {
        for ((key, values) in conn.headerFields) {
            if (key != null && key.equals("Set-Cookie", ignoreCase = true)) {
                for (cookie in values) {
                    if (!cookie.isNullOrBlank()) {
                        cookieManager.setCookie(url, cookie)
                    }
                }
            }
        }
        cookieManager.flush()
    }

    private fun trackHostTransition(fromUrl: String, toUrl: String) {
        val fromHost = WebActionRecorder.extractHost(fromUrl)
        val toHost = WebActionRecorder.extractHost(toUrl) ?: return
        if (!visitedHosts.contains(toHost)) visitedHosts.add(toHost)
        val lastIdx = recordedSteps.lastIndex
        if (lastIdx >= 0 && fromHost != null && fromHost != toHost && recordedSteps[lastIdx].expectedNextHost.isBlank()) {
            recordedSteps[lastIdx] = recordedSteps[lastIdx].copy(expectedNextHost = toHost)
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

    private fun updateSuperpsxCandidate(url: String) {
        val host = WebActionRecorder.extractHost(url)?.lowercase().orEmpty()
        if (host.contains("superpsx.com") &&
            !url.contains("/category/", ignoreCase = true) &&
            !url.contains("?s=", ignoreCase = true)
        ) {
            lastSuperpsxSourceCandidate = url
        }
    }

    private fun isNoiseHref(href: String): Boolean {
        val low = href.lowercase()
        if (low == "#" || low.startsWith("javascript:") || low.startsWith("mailto:")) return true
        return Regex(
            "facebook\\.com|twitter\\.com|x\\.com/|instagram\\.com|youtube\\.com|t\\.me/|discord\\.gg|whatsapp\\.com|#respond|wp-login|subscription-plan",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(low)
    }

    private fun linkLabel(a: Element): String {
        val img = a.selectFirst("img")
        val raw = a.attr("aria-label")
            .ifBlank { a.text() }
            .ifBlank { a.attr("title") }
            .ifBlank { img?.attr("alt").orEmpty() }
            .ifBlank { img?.attr("title").orEmpty() }
            .replace(Regex("\\s+"), " ")
            .trim()
        if (raw.isNotBlank()) return raw.take(80)
        val seg = a.attr("href").substringBefore("?").trimEnd('/').substringAfterLast('/')
        return seg.take(80)
    }

    private fun buildCssSelector(el: Element): String {
        if (el.id().isNotBlank()) return "#${el.id()}"
        val href = el.attr("href").trim()
        if (el.tagName().equals("a", ignoreCase = true) && href.isNotBlank() && !href.contains("'")) {
            return "a[href='$href']"
        }
        return el.cssSelector()
    }

    private fun readStreamLimited(stream: java.io.InputStream?, maxBytes: Int): ByteArray {
        if (stream == null) return ByteArray(0)
        return stream.use { input ->
            val buffer = ByteArray(8192)
            val out = ByteArrayOutputStream()
            var total = 0
            while (total < maxBytes) {
                val read = input.read(buffer)
                if (read <= 0) break
                val toWrite = minOf(read, maxBytes - total)
                out.write(buffer, 0, toWrite)
                total += toWrite
            }
            out.toByteArray()
        }
    }

    private fun missingHttpRefMessage(ref: Int, available: List<HttpElement>): String {
        val valid = available.take(12)
            .joinToString(", ") { "[${it.ref}] ${it.label.take(24)}" }
            .ifBlank { "(nenhum)" }
        return "Elemento [$ref] não existe. Disponíveis agora: $valid. Escolha um desses [ref], use scroll/open ou chame finish."
    }

    private fun missingWebRefMessage(ref: Int): String {
        val valid = lastWebSnap?.elements
            ?.take(12)
            ?.joinToString(", ") { "[${it.ref}] ${it.label.take(24)}" }
            ?.ifBlank { "(nenhum)" }
            ?: "(nenhum)"
        return "Elemento [$ref] não existe. Disponíveis agora: $valid. Escolha um desses [ref], use scroll/open ou chame finish."
    }

    private suspend fun onMain(block: () -> Unit) = withContext(Dispatchers.Main) { block() }

    companion object {
        private const val MAX_REDIRECTS = 8
        private const val MAX_HTML_BYTES = 1_500_000
        private const val MAX_HTTP_ELEMENTS = 35
        private const val MAX_TEXT_CHARS = 1200
        private const val SCROLL_STEP_CHARS = 900
    }
}
