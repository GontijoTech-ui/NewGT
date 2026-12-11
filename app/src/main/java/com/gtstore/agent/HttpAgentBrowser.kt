package com.gtstore.agent

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Message
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.gtstore.AppLogger
import com.gtstore.CatalogManager
import com.gtstore.RecordedActionRecipe
import com.gtstore.RecordedWebStep
import com.gtstore.WebActionRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Navegador híbrido para busca sob demanda com IA (sem WebView visível):
 * - HttpURLConnection + Jsoup para sites HTML (ex.: superpsx.com), evitando travas CSS/JS.
 * - WebView oculto anexado à janela apenas para hosters JS/Cloudflare (Mocha / Akirabox).
 */
class HttpAgentBrowser(
    private val appContext: Context,
    private val catalogManager: CatalogManager = CatalogManager(appContext),
    private val hostContainerProvider: () -> FrameLayout? = { null },
    private val askUser: suspend (message: String, positiveLabel: String) -> Boolean
) : AgentBrowser {

    private data class IndexedElement(
        val element: PageElement,
        val actionUrl: String?,
        val formUrl: String?,
        val formMethod: String,
        val inputName: String?
    )

    private data class HistoryEntry(
        val url: String,
        val title: String,
        val text: String,
        val indexedElements: List<IndexedElement>,
        val scrollOffset: Int
    )

    @Volatile var savedRecipesInRun: Int = 0
        private set

    @Volatile var lastSavedSourceUrl: String? = null
        private set

    private var pinnedSite: String? = null
    private var actions = 0
    private var lastSnapshot: PageSnapshot? = null
    private val history = ArrayDeque<HistoryEntry>()
    private var currentEntry: HistoryEntry? = null
    private val recordedSteps = mutableListOf<RecordedWebStep>()
    private val visitedHosts = mutableListOf<String>()

    @Volatile private var lastCapturedPkgUrl: String? = null
    @Volatile private var lastCapturedPkgFileName: String? = null
    @Volatile private var lastRegisteredPkgUrl: String? = null
    @Volatile private var lastSuperpsxSourceCandidate: String? = null
    @Volatile private var lastHosterUrl: String? = null
    @Volatile private var lastRefererUrl: String? = null

    companion object {
        private const val HTTP_TIMEOUT_MS = 18_000
        private const val INITIAL_PRE_CLICK_DELAY_MS = 5_000L
        private const val CONSECUTIVE_CLICK_COUNT = 3
        private const val CONSECUTIVE_CLICK_INTERVAL_MS = 1_500L
        private const val POST_CLICKS_WAIT_MS = 22_000L
        private const val MAX_EXTRA_RECOVERY_CLICKS = 2
        private const val MAX_ELEMENTS_IN_SNAPSHOT = 60
        private const val MAX_TEXT_CHARS = 3200
        private const val PAGE_LINE_WINDOW = 22
        private const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        private val NON_PKG_EXTENSIONS = setOf(
            ".rar", ".zip", ".7z", ".tar", ".gz", ".bz2", ".xz",
            ".iso", ".bin", ".exe", ".apk", ".pdf", ".txt", ".nfo"
        )

        private val PROBE_HOSTER_BUTTON_JS = """
            (function() {
                const bodyText = ((document.body && document.body.innerText) || '').toLowerCase();
                const hasTurnstileModal =
                    bodyText.includes('protected by cloudflare turnstile') ||
                    !!document.querySelector('iframe[src*="challenges.cloudflare.com"]');
                if (hasTurnstileModal) {
                    if (bodyText.includes('verification failed') || bodyText.includes('verification error')) {
                        return 'TURNSTILE_ERR';
                    }
                    return 'TURNSTILE_OPEN';
                }
                if (bodyText.includes('link unavailable') || bodyText.includes('share not found')) {
                    return 'UNAVAILABLE';
                }
                function isVisible(el) {
                    if (!el) return false;
                    const style = window.getComputedStyle(el);
                    if (!style || style.display === 'none' || style.visibility === 'hidden' || style.opacity === '0') return false;
                    const r = el.getBoundingClientRect();
                    return r.width > 0 && r.height > 0;
                }
                const candidates = Array.from(document.querySelectorAll('a, button, [role="button"], input[type="button"], input[type="submit"]'))
                    .filter(isVisible);
                const exactBtn = candidates.find(el => {
                    const txt = (el.innerText || el.textContent || el.value || '').replace(/\s+/g, ' ').trim().toLowerCase();
                    return txt === 'download file' || txt === 'download' || txt === 'free download' || txt === 'start download' || txt === 'download now' || txt === 'baixar';
                });
                if (exactBtn) return 'READY';
                const looseBtn = candidates.find(el => {
                    const txt = (el.innerText || el.textContent || el.value || '').replace(/\s+/g, ' ').trim().toLowerCase();
                    const href = (el.getAttribute('href') || '').toLowerCase();
                    const title = (el.getAttribute('title') || '').toLowerCase();
                    if (title.includes('download manager') || title.includes('direct link')) return false;
                    return txt.includes('download') || txt.includes('baixar') || href.includes('.pkg') || href.includes('/download');
                });
                return looseBtn ? 'READY' : 'WAITING';
            })();
        """.trimIndent()

        private val CLICK_HOSTER_BUTTON_JS = """
            (function() {
                const bodyText = ((document.body && document.body.innerText) || '').toLowerCase();
                if (bodyText.includes('protected by cloudflare turnstile') ||
                    document.querySelector('iframe[src*="challenges.cloudflare.com"]')) {
                    return 'TURNSTILE_ALREADY_OPEN';
                }
                function isVisible(el) {
                    if (!el) return false;
                    const style = window.getComputedStyle(el);
                    if (!style || style.display === 'none' || style.visibility === 'hidden' || style.opacity === '0') return false;
                    const r = el.getBoundingClientRect();
                    return r.width > 0 && r.height > 0;
                }
                function fireClick(el, label) {
                    const target = (el.getAttribute('target') || '').toLowerCase();
                    if (target === '_blank' || target === '_new') {
                        try { el.removeAttribute('target'); } catch (e) {}
                    }
                    try { el.scrollIntoView({ block: 'center', inline: 'center' }); } catch (e) {}
                    try { el.focus(); } catch (e) {}
                    try {
                        const rect = el.getBoundingClientRect();
                        const cx = rect.left + rect.width / 2;
                        const cy = rect.top + rect.height / 2;
                        ['pointerdown', 'mousedown', 'mouseup', 'pointerup'].forEach(evt => {
                            el.dispatchEvent(new MouseEvent(evt, {
                                bubbles: true,
                                cancelable: true,
                                view: window,
                                clientX: cx,
                                clientY: cy
                            }));
                        });
                    } catch (e) {}
                    try {
                        el.click();
                        return 'CLICKED_' + label;
                    } catch (e) {}
                    try {
                        el.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true, view: window }));
                        return 'DISPATCHED_' + label;
                    } catch (e) {}
                    return 'CLICK_ERR';
                }
                const all = Array.from(document.querySelectorAll('a, button, [role="button"], input[type="button"], input[type="submit"], [onclick]'))
                    .filter(isVisible);
                const exactPriority = ['download file', 'start download', 'free download', 'download now', 'download', 'baixar'];
                for (const wanted of exactPriority) {
                    const match = all.find(el => {
                        const t = (el.innerText || el.textContent || el.value || '').replace(/\s+/g, ' ').trim().toLowerCase();
                        return t === wanted;
                    });
                    if (match) return fireClick(match, wanted);
                }
                const byHref = all.find(el => {
                    const h = (el.getAttribute('href') || '').toLowerCase();
                    return h.includes('.pkg') || h.includes('/download');
                });
                if (byHref) return fireClick(byHref, 'href');
                const byText = all.find(el => {
                    const t = (el.innerText || el.textContent || el.value || '').replace(/\s+/g, ' ').trim().toLowerCase();
                    const title = (el.getAttribute('title') || '').toLowerCase();
                    if (title.includes('download manager') || title.includes('direct link')) return false;
                    return t.includes('download') || t.includes('baixar') || t.includes('continue');
                });
                if (byText) return fireClick(byText, 'text');
                return 'NOT_FOUND';
            })();
        """.trimIndent()
    }

    override fun resetRun() {
        pinnedSite = null
        actions = 0
        lastSnapshot = null
        history.clear()
        currentEntry = null
        recordedSteps.clear()
        visitedHosts.clear()
        lastCapturedPkgUrl = null
        lastCapturedPkgFileName = null
        lastRegisteredPkgUrl = null
        lastSuperpsxSourceCandidate = null
        lastHosterUrl = null
        lastRefererUrl = null
        savedRecipesInRun = 0
        lastSavedSourceUrl = null
    }

    override suspend fun execute(action: AgentAction): BrowserResult = withContext(Dispatchers.IO) {
        if (action is AgentAction.SaveRecipe) {
            return@withContext executeSaveRecipe(action.sourceUrl)
        }
        if (action is AgentAction.Finish) {
            val currentUrl = currentEntry?.url.orEmpty()
            return@withContext BrowserResult.Page(action.summary, currentUrl, null, currentEntry?.scrollOffset ?: 0)
        }

        if (actions >= BrowserPolicy.MAX_ACTIONS_PER_RUN) {
            return@withContext BrowserResult.Error("Limite de ${BrowserPolicy.MAX_ACTIONS_PER_RUN} ações atingido.")
        }
        actions++

        when (action) {
            is AgentAction.Open -> handleOpen(action.url)
            is AgentAction.Read -> handleRead()
            is AgentAction.Click -> handleClick(action.ref)
            is AgentAction.Type -> handleType(action.ref, action.text, action.submit)
            is AgentAction.Scroll -> handleScroll(action.down)
            is AgentAction.Back -> handleBack()
            is AgentAction.SaveRecipe,
            is AgentAction.Finish -> BrowserResult.Error("Ação não suportada nesta etapa.")
        }
    }

    private suspend fun handleOpen(rawUrl: String): BrowserResult {
        val uri = BrowserPolicy.parseHttpsUrl(rawUrl)
            ?: return BrowserResult.Error("URL recusada: apenas https:// público.")
        val url = uri.toString()

        if (!Allowlist.isAllowed(url)) {
            val approved = withContext(Dispatchers.Main) {
                askUser("O agente quer abrir ${uri.host}, que não estava no pedido.", "Permitir site")
            }
            if (!approved) {
                return BrowserResult.Error("Usuário bloqueou ${uri.host}.")
            }
            Allowlist.allow(uri.host)
        }

        if (pinnedSite == null) pinnedSite = BrowserPolicy.siteOf(uri.host)
        return navigateTo(url, pushHistory = true)
    }

    private fun handleRead(): BrowserResult {
        val entry = currentEntry ?: return BrowserResult.Error("Nenhuma página aberta.")
        val snap = buildSnapshot(entry)
        lastSnapshot = snap
        return BrowserResult.Page(snap.format(), entry.url, buildCaptureNotice(), snap.scrollY)
    }

    private suspend fun handleClick(ref: Int): BrowserResult {
        val entry = currentEntry ?: return BrowserResult.Error("Nenhuma página aberta.")
        val target = entry.indexedElements.firstOrNull { it.element.ref == ref }
            ?: return BrowserResult.Error("Elemento [$ref] não encontrado.")

        if (BrowserPolicy.isRiskyElement(target.element)) {
            val label = target.element.label.ifBlank { "elemento #$ref" }
            val approved = withContext(Dispatchers.Main) {
                askUser("Clicar em \"$label\"?", "Continuar")
            }
            if (!approved) {
                return BrowserResult.Error("Usuário cancelou clique em \"$label\".")
            }
        }

        val actionUrl = target.actionUrl?.trim().orEmpty()
        if (actionUrl.isBlank()) {
            return BrowserResult.Error("Elemento [$ref] não possui URL navegável.")
        }

        recordStepForClick(entry.url, target.element, actionUrl)

        if (looksLikeNonPkgArchive(actionUrl)) {
            return BrowserResult.Error("Ignorado: link não é .pkg ($actionUrl).")
        }

        if (looksLikePkgUrl(actionUrl)) {
            val guessed = URLUtil.guessFileName(actionUrl, null, null).ifBlank { "download.pkg" }
            onPkgCaptured(actionUrl, guessed)
            val snap = buildSnapshot(entry)
            lastSnapshot = snap
            return BrowserResult.Page(snap.format(), entry.url, buildCaptureNotice(), snap.scrollY)
        }

        val targetUri = BrowserPolicy.parseHttpsUrl(actionUrl)
        if (targetUri != null && !Allowlist.isAllowed(actionUrl) && !isKnownDownloadHoster(actionUrl)) {
            val approved = withContext(Dispatchers.Main) {
                askUser("O link [$ref] aponta para ${targetUri.host}. Permitir?", "Permitir")
            }
            if (!approved) {
                return BrowserResult.Error("Domínio ${targetUri.host} bloqueado pelo usuário.")
            }
            Allowlist.allow(targetUri.host)
        }

        lastRefererUrl = entry.url
        return navigateTo(actionUrl, pushHistory = true)
    }

    private suspend fun handleType(ref: Int, text: String, submit: Boolean): BrowserResult {
        val entry = currentEntry ?: return BrowserResult.Error("Nenhuma página aberta.")
        val target = entry.indexedElements.firstOrNull { it.element.ref == ref }
            ?: return BrowserResult.Error("Campo [$ref] não encontrado.")

        if (target.element.sensitive || (lastSnapshot?.let { BrowserPolicy.pageHasSensitiveFields(it) } == true && submit)) {
            val approved = withContext(Dispatchers.Main) {
                askUser("Enviar dados no formulário da página?", "Confirmar envio")
            }
            if (!approved) {
                return BrowserResult.Error("Usuário cancelou envio.")
            }
        }

        val formAction = target.formUrl ?: entry.url
        val paramName = target.inputName?.takeIf { it.isNotBlank() } ?: "s"
        val encoded = URLEncoder.encode(text.trim(), "UTF-8")
        val separator = if (formAction.contains("?")) "&" else "?"
        val targetUrl = "$formAction$separator$paramName=$encoded"
        return navigateTo(targetUrl, pushHistory = true)
    }

    private fun handleScroll(down: Boolean): BrowserResult {
        val entry = currentEntry ?: return BrowserResult.Error("Nenhuma página aberta.")
        val lines = entry.text.lines()
        val maxOffset = (lines.size - PAGE_LINE_WINDOW).coerceAtLeast(0)
        val step = (PAGE_LINE_WINDOW * 0.75).toInt().coerceAtLeast(6)
        val nextOffset = if (down) {
            (entry.scrollOffset + step).coerceAtMost(maxOffset)
        } else {
            (entry.scrollOffset - step).coerceAtLeast(0)
        }
        val updated = entry.copy(scrollOffset = nextOffset)
        currentEntry = updated
        val snap = buildSnapshot(updated)
        lastSnapshot = snap
        return BrowserResult.Page(snap.format(), updated.url, buildCaptureNotice(), snap.scrollY)
    }

    private fun handleBack(): BrowserResult {
        val previous = if (history.isNotEmpty()) history.removeLast() else null
            ?: return BrowserResult.Error("Não há página anterior no histórico.")
        currentEntry = previous
        val snap = buildSnapshot(previous)
        lastSnapshot = snap
        return BrowserResult.Page(snap.format(), previous.url, buildCaptureNotice(), snap.scrollY)
    }

    private suspend fun navigateTo(url: String, pushHistory: Boolean): BrowserResult {
        if (looksLikeNonPkgArchive(url)) {
            return BrowserResult.Error("Ignorado: arquivo compactado ou não-PKG ($url).")
        }

        if (isKnownDownloadHoster(url)) {
            if (url.contains("mocha.my", ignoreCase = true) || url.contains("matchaup", ignoreCase = true)) {
                val mochaValid = isMochaShareValidPkg(url)
                if (mochaValid == false) {
                    AppLogger.log("[HttpAgentBrowser] Bypass imediato: share Mocha não é .pkg válido ($url)")
                    return BrowserResult.Error("Link Mocha ignorado (não é .pkg ou está indisponível): $url.")
                }
            }
            lastHosterUrl = url
            val originForHoster = lastSuperpsxSourceCandidate
                ?: lastRefererUrl
                ?: currentEntry?.url
                ?: ""
            val resolved = resolveWithTempWebView(url, originForHoster)
            return if (resolved != null) {
                onPkgCaptured(resolved.first, resolved.second)
                val entry = currentEntry ?: HistoryEntry(url, "Download", "PKG capturado.", emptyList(), 0)
                val snap = buildSnapshot(entry)
                lastSnapshot = snap
                BrowserResult.Page(snap.format(), entry.url, buildCaptureNotice(), snap.scrollY)
            } else {
                BrowserResult.Error("Nenhum .pkg válido capturado em $url.")
            }
        }

        val httpResult = fetchHttpPage(url, lastRefererUrl)
            ?: return BrowserResult.Error("Falha ao acessar $url via HTTP.")

        val finalUrl = httpResult.first
        val html = httpResult.second

        if (looksLikeNonPkgArchive(finalUrl)) {
            return BrowserResult.Error("Ignorado: arquivo não-PKG em $finalUrl.")
        }

        if (looksLikePkgUrl(finalUrl)) {
            val fileName = URLUtil.guessFileName(finalUrl, null, null).ifBlank { "download.pkg" }
            onPkgCaptured(finalUrl, fileName)
            val entry = currentEntry ?: HistoryEntry(finalUrl, "Download", "PKG capturado.", emptyList(), 0)
            val snap = buildSnapshot(entry)
            lastSnapshot = snap
            return BrowserResult.Page(snap.format(), entry.url, buildCaptureNotice(), snap.scrollY)
        }

        if (WebActionRecorder.isSuperPsxOrigin(finalUrl)) {
            lastSuperpsxSourceCandidate = finalUrl
        }
        WebActionRecorder.extractHost(finalUrl)?.let { h ->
            if (!visitedHosts.contains(h)) visitedHosts.add(h)
        }

        val parsed = parseHtmlToEntry(finalUrl, html)
        if (pushHistory && currentEntry != null) {
            history.addLast(currentEntry!!)
        }
        currentEntry = parsed
        val snap = buildSnapshot(parsed)
        lastSnapshot = snap
        return BrowserResult.Page(snap.format(), parsed.url, buildCaptureNotice(), snap.scrollY)
    }

    private suspend fun isMochaShareValidPkg(hostUrl: String): Boolean? = withContext(Dispatchers.IO) {
        val token = extractMochaToken(hostUrl) ?: return@withContext null
        try {
            val conn = (URL("https://mocha.my/api/shares/$token").openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 8_000
                readTimeout = 8_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", BROWSER_USER_AGENT)
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Referer", hostUrl)
            }
            val code = conn.responseCode
            val body = try {
                if (code in 200..299) conn.inputStream.bufferedReader().use { it.readText() } else ""
            } finally {
                conn.disconnect()
            }
            if (code !in 200..299 || body.isBlank()) {
                return@withContext if (code == 404 || code == 410) false else null
            }

            val json = JSONObject(body)
            val dmcaLocked = json.optBoolean("dmcaLocked", false)
            val passwordProtected = json.optBoolean("passwordProtected", false)
            val isActive = json.optBoolean("isActive", true)
            if (dmcaLocked || passwordProtected || !isActive) return@withContext false

            if (json.optBoolean("isFolder", false)) {
                val folderConn = (URL("https://mocha.my/api/shares/$token/folder").openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 8_000
                    readTimeout = 8_000
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", BROWSER_USER_AGENT)
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("Referer", hostUrl)
                }
                val fCode = folderConn.responseCode
                val fBody = try {
                    if (fCode in 200..299) folderConn.inputStream.bufferedReader().use { it.readText() } else ""
                } finally {
                    folderConn.disconnect()
                }
                if (fCode !in 200..299 || fBody.isBlank()) return@withContext null
                val entries = JSONObject(fBody).optJSONArray("entries") ?: return@withContext false
                for (i in 0 until entries.length()) {
                    val obj = entries.optJSONObject(i) ?: continue
                    val fn = obj.optString("fileName", "").trim().lowercase()
                    if (fn.endsWith(".pkg")) return@withContext true
                }
                return@withContext false
            }

            val fileName = json.optString("fileName", json.optString("name", "")).trim()
            if (fileName.isNotBlank()) {
                return@withContext fileName.lowercase().endsWith(".pkg")
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun fetchHttpPage(url: String, referer: String?): Pair<String, String>? =
        withContext(Dispatchers.IO) {
            try {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = HTTP_TIMEOUT_MS
                    readTimeout = HTTP_TIMEOUT_MS
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", BROWSER_USER_AGENT)
                    setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    setRequestProperty("Accept-Language", "en-US,en;q=0.9,pt-BR;q=0.8")
                    if (!referer.isNullOrBlank()) setRequestProperty("Referer", referer)
                    runCatching { CookieManager.getInstance().getCookie(url) }
                        .getOrNull()?.takeIf { it.isNotBlank() }
                        ?.let { setRequestProperty("Cookie", it) }
                }
                try {
                    if (conn.responseCode !in 200..399) return@withContext null
                    val finalUrl = conn.url?.toString() ?: url
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    finalUrl to body
                } finally {
                    conn.disconnect()
                }
            } catch (_: Exception) {
                null
            }
        }

    private fun parseHtmlToEntry(url: String, html: String): HistoryEntry {
        val doc = Jsoup.parse(html, url)
        val title = doc.title().trim().ifBlank { url }
        doc.select("script, style, noscript, svg, template").remove()

        val indexed = ArrayList<IndexedElement>()
        val seenKeys = HashSet<String>()
        var refCounter = 0

        fun addElement(
            tag: String,
            type: String?,
            label: String,
            href: String?,
            sensitive: Boolean,
            actionUrl: String?,
            formUrl: String? = null,
            formMethod: String = "get",
            inputName: String? = null
        ) {
            if (refCounter >= MAX_ELEMENTS_IN_SNAPSHOT) return
            val cleanLabel = label.replace(Regex("\\s+"), " ").trim().take(120)
            if (cleanLabel.isBlank() && href.isNullOrBlank() && tag != "input") return
            val dedupeKey = "$tag|${cleanLabel.lowercase()}|${href.orEmpty()}"
            if (!seenKeys.add(dedupeKey)) return

            indexed.add(
                IndexedElement(
                    element = PageElement(
                        ref = refCounter++,
                        tag = tag,
                        type = type,
                        label = cleanLabel.ifBlank { href.orEmpty().take(60) },
                        href = href,
                        sensitive = sensitive,
                        disabled = false
                    ),
                    actionUrl = actionUrl,
                    formUrl = formUrl,
                    formMethod = formMethod,
                    inputName = inputName
                )
            )
        }

        val verBlocks = doc.select(".spsx-ver")
        if (verBlocks.isNotEmpty()) {
            for (ver in verBlocks) {
                val verTitle = ver.selectFirst(".spsx-ver-t")?.text()?.trim().orEmpty()
                for (row in ver.select(".spsx-file")) {
                    val fileName = row.selectFirst(".spsx-file-name")?.text()?.trim().orEmpty()
                    val fileNote = row.selectFirst(".spsx-file-note")?.text()?.trim().orEmpty()
                    val prefix = listOf(verTitle, fileName, fileNote)
                        .filter { it.isNotBlank() }
                        .joinToString(" · ")
                    for (a in row.select("a[href]")) {
                        val absHref = a.absUrl("href").trim()
                        if (!absHref.startsWith("http", ignoreCase = true)) continue
                        val hostText = a.text().trim()
                        val combinedLabel = if (prefix.isNotBlank()) "$prefix [$hostText]" else hostText
                        addElement("a", null, combinedLabel, absHref, false, absHref)
                    }
                }
            }
        }

        val anchors: List<Element> = doc.select(
            "article h2.entry-title a[href], " +
                ".penci-wrapper-posts-content a[href], " +
                "main a[href], " +
                "article a[href], " +
                ".entry-content a[href], " +
                ".penci-pagination a[href], " +
                "a[href]"
        )
        for (a in anchors) {
            if (refCounter >= MAX_ELEMENTS_IN_SNAPSHOT) break
            val absHref = a.absUrl("href").trim()
            if (!absHref.startsWith("http", ignoreCase = true)) continue
            val lower = absHref.lowercase()
            if (lower.contains("/wp-login") || lower.contains("facebook.com/sharer") || lower.contains("twitter.com/intent")) {
                continue
            }
            val label = a.text().trim()
                .ifBlank { a.attr("title").trim() }
                .ifBlank { a.attr("aria-label").trim() }
            if (label.isBlank() && !lower.contains("dll-") && !lower.contains("mocha") && !lower.contains("akira")) {
                continue
            }
            addElement("a", null, label, absHref, false, absHref)
        }

        for (input in doc.select("input[name], textarea[name]")) {
            if (refCounter >= MAX_ELEMENTS_IN_SNAPSHOT) break
            val type = input.attr("type").trim().ifBlank { "text" }.lowercase()
            if (type in setOf("hidden", "submit", "button", "checkbox", "radio")) continue
            val form = input.closest("form")
            val formAction = form?.absUrl("action")?.takeIf { it.isNotBlank() } ?: url
            val formMethod = form?.attr("method")?.lowercase()?.ifBlank { "get" } ?: "get"
            val nameAttr = input.attr("name").trim()
            val placeholder = input.attr("placeholder").trim()
                .ifBlank { input.attr("aria-label").trim() }
                .ifBlank { nameAttr }
            val sensitive = type == "password" || nameAttr.contains("pass", true) || nameAttr.contains("card", true)
            addElement("input", type, placeholder, null, sensitive, formAction, formAction, formMethod, nameAttr)
        }

        val bodyText = doc.body()?.text()?.replace(Regex("\\s+"), " ")?.trim().orEmpty().take(MAX_TEXT_CHARS)
        val wrappedText = bodyText.chunked(95).joinToString("\n")
        return HistoryEntry(
            url = url,
            title = title,
            text = wrappedText,
            indexedElements = indexed,
            scrollOffset = 0
        )
    }

    private fun buildSnapshot(entry: HistoryEntry): PageSnapshot {
        val lines = entry.text.lines()
        val maxScroll = (lines.size - PAGE_LINE_WINDOW).coerceAtLeast(0)
        val offset = entry.scrollOffset.coerceIn(0, maxScroll)
        val visibleText = if (lines.isEmpty()) "(vazio)" else lines.drop(offset).take(PAGE_LINE_WINDOW).joinToString("\n")
        return PageSnapshot(
            url = entry.url,
            title = entry.title,
            text = visibleText,
            elements = entry.indexedElements.map { it.element },
            scrollY = offset,
            scrollMax = maxScroll,
            rawLastAction = null
        )
    }

    private fun recordStepForClick(pageUrl: String, element: PageElement, href: String) {
        val expectedNextHost = WebActionRecorder.extractHost(href).orEmpty()
        val step = RecordedWebStep(
            pageUrl = pageUrl,
            selector = if (element.label.isNotBlank()) "a, button" else "",
            text = element.label,
            href = href,
            tag = element.tag,
            elementIndex = element.ref,
            expectedNextHost = expectedNextHost
        )
        val last = recordedSteps.lastOrNull()
        if (last == null || last.pageUrl != step.pageUrl || last.href != step.href) {
            recordedSteps.add(step)
        }
    }

    private suspend fun onPkgCaptured(url: String, fileName: String) {
        lastCapturedPkgUrl = url
        lastCapturedPkgFileName = fileName
        AppLogger.log("[HttpAgentBrowser] PKG capturado: $fileName -> $url")
        val origin = lastSuperpsxSourceCandidate?.takeIf { WebActionRecorder.isSuperPsxOrigin(it) }
        if (!origin.isNullOrBlank()) {
            persistRecipeAndRegister(origin)
        }
    }

    private fun buildCaptureNotice(): String? {
        val url = lastCapturedPkgUrl ?: return null
        val name = lastCapturedPkgFileName ?: "download.pkg"
        return "CAPTURA DETECTADA: $name ($url). Agora chame save_recipe com a URL da página do jogo/download em superpsx.com."
    }

    private suspend fun executeSaveRecipe(sourceUrl: String): BrowserResult {
        val cleanSource = sourceUrl.trim().ifBlank { lastSuperpsxSourceCandidate.orEmpty() }
        if (!WebActionRecorder.isSuperPsxOrigin(cleanSource)) {
            return BrowserResult.Error(
                "Recusado: source_url de save_recipe precisa ser uma URL em superpsx.com (recebido: '$cleanSource')."
            )
        }
        if (lastCapturedPkgUrl.isNullOrBlank()) {
            return BrowserResult.Error("Ainda não foi detectado nenhum link .pkg para salvar receita.")
        }

        val ok = persistRecipeAndRegister(cleanSource)
        return if (ok) {
            BrowserResult.Page(
                text = "Receita e PKG salvos com sucesso para $cleanSource.",
                url = cleanSource,
                notice = "Receita salva!",
                scrollY = 0
            )
        } else {
            BrowserResult.Error("Falha ao persistir receita ou registrar PKG para $cleanSource.")
        }
    }

    private suspend fun persistRecipeAndRegister(sourceUrl: String): Boolean = withContext(Dispatchers.IO) {
        val cleanSource = sourceUrl.trim()
        val pkgUrl = lastCapturedPkgUrl?.trim().orEmpty()
        if (cleanSource.isBlank() || pkgUrl.isBlank()) return@withContext false

        val originIndex = recordedSteps.indexOfLast {
            it.pageUrl.trim().trimEnd('/').equals(cleanSource.trimEnd('/'), ignoreCase = true)
        }
        val effectiveSteps = if (originIndex >= 0) {
            recordedSteps.subList(originIndex, recordedSteps.size).toList()
        } else {
            listOf(
                RecordedWebStep(
                    pageUrl = cleanSource,
                    selector = "a",
                    text = "Mocha",
                    href = lastHosterUrl.orEmpty(),
                    tag = "a",
                    elementIndex = -1,
                    expectedNextHost = WebActionRecorder.extractHost(lastHosterUrl.orEmpty()).orEmpty()
                ),
                RecordedWebStep(
                    pageUrl = lastHosterUrl.orEmpty(),
                    selector = "button",
                    text = "Download file",
                    href = "",
                    tag = "button",
                    elementIndex = -1,
                    expectedNextHost = ""
                )
            )
        }

        val mochaRef = lastHosterUrl?.let { extractMochaToken(it) }
        val recipe = RecordedActionRecipe(
            mochaRef = mochaRef.orEmpty(),
            sourceUrl = cleanSource,
            steps = effectiveSteps,
            expectedPkgCount = 1,
            allowedHosts = visitedHosts.toList()
        )
        val saved = WebActionRecorder.saveRecipe(appContext, recipe, mochaRef)
        if (saved) {
            savedRecipesInRun++
            lastSavedSourceUrl = cleanSource
        }

        if (lastRegisteredPkgUrl != pkgUrl) {
            val fileName = lastCapturedPkgFileName?.ifBlank { "download.pkg" } ?: "download.pkg"
            val reg = runCatching { catalogManager.registerOrUpdateCaptured(cleanSource, pkgUrl, fileName) }.getOrNull()
            if (reg?.success == true) {
                lastRegisteredPkgUrl = pkgUrl
            }
        }
        saved
    }

    private fun isKnownDownloadHoster(url: String): Boolean {
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull().orEmpty()
        return host.contains("mocha.my") ||
            host.contains("matchaup") ||
            host.contains("akirabox.") ||
            host.contains("filekeeper.net")
    }

    private fun extractMochaToken(url: String): String? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        if (!(uri.host?.lowercase()?.contains("mocha") == true)) return null
        val segments = uri.pathSegments.filter { it.isNotBlank() }
        val idx = segments.indexOfFirst { it.equals("share", ignoreCase = true) }
        return if (idx >= 0 && idx + 1 < segments.size) segments[idx + 1] else segments.lastOrNull()
    }

    private fun looksLikePkgUrl(url: String, contentDisposition: String? = null): Boolean {
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            return false
        }
        val clean = url.substringBefore("?").lowercase()
        val lower = url.lowercase()
        val disp = contentDisposition.orEmpty().lowercase()
        return clean.endsWith(".pkg") ||
            lower.contains(".pkg?") ||
            lower.contains("%2epkg") ||
            disp.contains(".pkg")
    }

    private fun looksLikeNonPkgArchive(url: String, contentDisposition: String? = null): Boolean {
        val clean = url.substringBefore("?").substringBefore("#").lowercase()
        val lower = url.lowercase()
        val disp = contentDisposition.orEmpty().lowercase()
        return NON_PKG_EXTENSIONS.any { ext ->
            clean.endsWith(ext) ||
                lower.contains("$ext?") ||
                lower.contains("%2e${ext.removePrefix(".")}") ||
                disp.contains(ext)
        }
    }

    private fun isPermittedInTempWebView(url: String, originHost: String, targetHost: String): Boolean {
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull().orEmpty()
        if (host.isBlank()) return true
        return (originHost.isNotBlank() && (host.contains(originHost) || originHost.contains(host))) ||
            (targetHost.isNotBlank() && (host.contains(targetHost) || targetHost.contains(host))) ||
            host.contains("superpsx") ||
            host.contains("filekeeper") ||
            host.contains("dlproxy") ||
            host.contains("akirabox") ||
            host.contains("mocha") ||
            host.contains("matchaup") ||
            host.contains("zeppla") ||
            host.contains("cloudflare") ||
            host.contains("challenges.cloudflare") ||
            host.contains("hcaptcha")
    }

    private suspend fun resolveDirectRedirectUrl(downloadUrl: String, referer: String): String {
        if (looksLikePkgUrl(downloadUrl) || looksLikeNonPkgArchive(downloadUrl)) return downloadUrl
        return withContext(Dispatchers.IO) {
            try {
                var current = downloadUrl
                repeat(4) {
                    val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = false
                        connectTimeout = 8_000
                        readTimeout = 8_000
                        requestMethod = "GET"
                        setRequestProperty("User-Agent", BROWSER_USER_AGENT)
                        setRequestProperty("Range", "bytes=0-0")
                        setRequestProperty("Referer", referer)
                        runCatching { CookieManager.getInstance().getCookie(current) }
                            .getOrNull()?.takeIf { it.isNotBlank() }
                            ?.let { setRequestProperty("Cookie", it) }
                    }
                    try {
                        val code = conn.responseCode
                        val loc = conn.getHeaderField("Location")?.trim().orEmpty()
                        if (code in 300..399 && loc.isNotBlank()) {
                            val next = URL(URL(current), loc).toString()
                            current = next
                            if (looksLikePkgUrl(next) || looksLikeNonPkgArchive(next)) {
                                return@withContext next
                            }
                        } else {
                            return@withContext current
                        }
                    } finally {
                        conn.disconnect()
                    }
                }
                current
            } catch (_: Exception) {
                downloadUrl
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun resolveWithTempWebView(
        hostUrl: String,
        originUrl: String
    ): Pair<String, String>? = withContext(Dispatchers.Main) {
        val capturedDeferred = CompletableDeferred<Pair<String, String?>>()
        val pageLoading = AtomicBoolean(true)
        val hasOriginHopped = AtomicBoolean(false)
        val nonPkgAborted = AtomicBoolean(false)
        val originHost = runCatching { Uri.parse(originUrl).host?.lowercase() }.getOrNull().orEmpty()
        val targetHost = runCatching { Uri.parse(hostUrl).host?.lowercase() }.getOrNull().orEmpty()
        val normalizedOrigin = originUrl.trim().trimEnd('/')
        var currentPageUrl = originUrl.ifBlank { hostUrl }

        val hostContainer = hostContainerProvider()
        val webContext = hostContainer?.context ?: appContext
        val webView = WebView(webContext)

        fun completeCapture(url: String, contentDisposition: String? = null) {
            if (capturedDeferred.isCompleted) return
            if (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) {
                capturedDeferred.complete(url.trim() to contentDisposition)
            }
        }

        fun abortNonPkg() {
            nonPkgAborted.set(true)
            if (!capturedDeferred.isCompleted) {
                capturedDeferred.complete("" to null)
            }
        }

        try {
            if (hostContainer != null) {
                hostContainer.removeAllViews()
                hostContainer.addView(
                    webView,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )
            } else {
                val dm = webContext.resources.displayMetrics
                val viewWidth = dm.widthPixels.coerceAtLeast(1080)
                val viewHeight = dm.heightPixels.coerceAtLeast(1920)
                webView.measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(viewWidth, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(viewHeight, android.view.View.MeasureSpec.EXACTLY)
                )
                webView.layout(0, 0, viewWidth, viewHeight)
            }

            webView.isVerticalScrollBarEnabled = true
            webView.isHorizontalScrollBarEnabled = false
            webView.isFocusable = false
            webView.isFocusableInTouchMode = false

            val defaultUa = webView.settings.userAgentString
            webView.settings.apply {
                userAgentString = defaultUa
                    .replace("; wv", "")
                    .replace("Version/4.0 ", "")
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                loadsImagesAutomatically = true
                cacheMode = WebSettings.LOAD_DEFAULT
                allowContentAccess = true
                allowFileAccess = true
                useWideViewPort = true
                loadWithOverviewMode = true
                mediaPlaybackRequiresUserGesture = false
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            }

            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(webView, true)

            webView.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean = true
                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean = false
            }

            webView.setDownloadListener { url, _, contentDisposition, mimeType, _ ->
                if (url.isNullOrBlank()) return@setDownloadListener
                if (url.contains("probe=1", ignoreCase = true)) return@setDownloadListener
                if (looksLikeNonPkgArchive(url, contentDisposition)) {
                    abortNonPkg()
                    return@setDownloadListener
                }
                if (looksLikePkgUrl(url, contentDisposition) ||
                    url.contains("/download", ignoreCase = true) ||
                    mimeType.orEmpty().contains("octet-stream", ignoreCase = true)
                ) {
                    completeCapture(url, contentDisposition)
                }
            }

            webView.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val reqUrl = request?.url?.toString()?.trim().orEmpty()
                    if (request?.isForMainFrame == true &&
                        normalizedOrigin.startsWith("http") &&
                        !hasOriginHopped.get() &&
                        reqUrl.trimEnd('/').equals(normalizedOrigin, ignoreCase = true)
                    ) {
                        val safeHref = org.jsoup.nodes.Entities.escape(hostUrl)
                        val hopHtml = """
                            <!DOCTYPE html>
                            <html>
                            <head><meta name="referrer" content="no-referrer-when-downgrade"></head>
                            <body><a id="gt_hop" href="$safeHref">Download</a></body>
                            </html>
                        """.trimIndent()
                        return WebResourceResponse(
                            "text/html",
                            "UTF-8",
                            200,
                            "OK",
                            mapOf("Cache-Control" to "no-store"),
                            ByteArrayInputStream(hopHtml.toByteArray(Charsets.UTF_8))
                        )
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val urlString = request?.url?.toString()?.trim().orEmpty()
                    if (urlString.isBlank()) return false
                    if (urlString.contains("probe=1", ignoreCase = true)) return false
                    if (looksLikeNonPkgArchive(urlString)) {
                        abortNonPkg()
                        return true
                    }
                    if (looksLikePkgUrl(urlString)) {
                        completeCapture(urlString)
                        return true
                    }
                    if (request?.isForMainFrame == false) return false
                    if (urlString.contains("filekeeper.net", ignoreCase = true)) return false
                    return !isPermittedInTempWebView(urlString, originHost, targetHost)
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    pageLoading.set(true)
                    val safeUrl = url.orEmpty()
                    if (looksLikeNonPkgArchive(safeUrl)) {
                        abortNonPkg()
                        view?.stopLoading()
                        return
                    }
                    if (looksLikePkgUrl(safeUrl)) {
                        completeCapture(safeUrl)
                        view?.stopLoading()
                        return
                    }
                    val isIntermediate = safeUrl.contains("filekeeper.net", ignoreCase = true)
                    if (safeUrl.isNotBlank() && !isIntermediate &&
                        !isPermittedInTempWebView(safeUrl, originHost, targetHost)
                    ) {
                        view?.stopLoading()
                        if (currentPageUrl.isNotBlank() && view?.url != currentPageUrl) {
                            view?.loadUrl(currentPageUrl)
                        }
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    val safeUrl = url.orEmpty()
                    if (normalizedOrigin.startsWith("http") &&
                        !hasOriginHopped.get() &&
                        safeUrl.trimEnd('/').equals(normalizedOrigin, ignoreCase = true)
                    ) {
                        hasOriginHopped.set(true)
                        pageLoading.set(true)
                        view?.evaluateJavascript(
                            "(function(){ var a=document.getElementById('gt_hop'); if(a){ a.click(); } })();",
                            null
                        )
                        return
                    }

                    pageLoading.set(false)
                    if (safeUrl.isNotBlank() &&
                        !looksLikePkgUrl(safeUrl) &&
                        !looksLikeNonPkgArchive(safeUrl) &&
                        isPermittedInTempWebView(safeUrl, originHost, targetHost)
                    ) {
                        currentPageUrl = safeUrl
                    }
                    view?.evaluateJavascript(
                        "(function(){try{window.dispatchEvent(new Event('resize'));window.dispatchEvent(new Event('scroll'));}catch(e){}})();",
                        null
                    )
                }
            }

            if (normalizedOrigin.startsWith("http")) {
                webView.loadUrl(originUrl)
            } else {
                hasOriginHopped.set(true)
                webView.loadUrl(hostUrl)
            }

            var waitLoadMs = 0L
            while ((pageLoading.get() || !hasOriginHopped.get()) &&
                waitLoadMs < 15_000L &&
                !capturedDeferred.isCompleted
            ) {
                delay(300L)
                waitLoadMs += 300L
            }

            var readyWaitMs = 0L
            var turnstileAlreadyOpen = false
            while (readyWaitMs < 12_000L && !capturedDeferred.isCompleted) {
                val probe = evaluateJs(webView, PROBE_HOSTER_BUTTON_JS)
                if (probe == "READY") break
                if (probe == "TURNSTILE_OPEN") {
                    turnstileAlreadyOpen = true
                    break
                }
                if (probe == "UNAVAILABLE") return@withContext null
                delay(400L)
                readyWaitMs += 400L
            }

            if (!capturedDeferred.isCompleted && !turnstileAlreadyOpen) {
                val preWait = withTimeoutOrNull(INITIAL_PRE_CLICK_DELAY_MS) {
                    capturedDeferred.await()
                }
                if (preWait == null) {
                    for (clickIndex in 1..CONSECUTIVE_CLICK_COUNT) {
                        if (capturedDeferred.isCompleted) break
                        val clickResult = evaluateJs(webView, CLICK_HOSTER_BUTTON_JS)
                        if (clickResult == "TURNSTILE_ALREADY_OPEN") break
                        if (clickIndex < CONSECUTIVE_CLICK_COUNT) {
                            val earlyHit = withTimeoutOrNull(CONSECUTIVE_CLICK_INTERVAL_MS) {
                                capturedDeferred.await()
                            }
                            if (earlyHit != null) break
                        }
                    }
                }
            }

            val hit = if (capturedDeferred.isCompleted) {
                capturedDeferred.await()
            } else {
                var elapsedAfterClicks = 0L
                var recoveryClicksDone = 0
                while (elapsedAfterClicks < POST_CLICKS_WAIT_MS && !capturedDeferred.isCompleted) {
                    delay(500L)
                    elapsedAfterClicks += 500L
                    if (elapsedAfterClicks % 2_500L == 0L) {
                        val probe = evaluateJs(webView, PROBE_HOSTER_BUTTON_JS)
                        if (probe == "TURNSTILE_ERR") break
                        if (probe == "READY" && recoveryClicksDone < MAX_EXTRA_RECOVERY_CLICKS) {
                            recoveryClicksDone++
                            evaluateJs(webView, CLICK_HOSTER_BUTTON_JS)
                        }
                    }
                }
                if (capturedDeferred.isCompleted) capturedDeferred.await() else null
            } ?: return@withContext null

            if (nonPkgAborted.get() || hit.first.isBlank()) {
                return@withContext null
            }

            runCatching { CookieManager.getInstance().flush() }
            val resolvedUrl = resolveDirectRedirectUrl(hit.first, currentPageUrl)
            if (looksLikeNonPkgArchive(resolvedUrl, hit.second)) {
                return@withContext null
            }
            val guessed = URLUtil.guessFileName(resolvedUrl, hit.second, null).trim()
            val fileName = guessed.takeIf { it.isNotBlank() && it != "download.bin" }
                ?: Uri.parse(resolvedUrl).lastPathSegment?.substringBefore('?')?.takeIf { it.isNotBlank() }
                ?: "download.pkg"
            if (looksLikeNonPkgArchive(fileName)) {
                return@withContext null
            }
            resolvedUrl to fileName
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            withContext(NonCancellable) {
                runCatching {
                    webView.stopLoading()
                    (webView.parent as? FrameLayout)?.removeView(webView)
                    webView.destroy()
                }
            }
        }
    }

    private suspend fun evaluateJs(webView: WebView, script: String): String {
        val deferred = CompletableDeferred<String>()
        webView.evaluateJavascript(script) { value ->
            val unquoted = runCatching {
                if (value == null || value == "null") "" else JSONObject("{\"v\":$value}").optString("v", "")
            }.getOrElse { value?.trim('"').orEmpty() }
            deferred.complete(unquoted)
        }
        return withTimeoutOrNull(3_000L) { deferred.await() }.orEmpty()
    }
}
