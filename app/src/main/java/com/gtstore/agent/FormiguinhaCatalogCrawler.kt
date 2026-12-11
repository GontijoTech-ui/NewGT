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
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.gtstore.CatalogManager
import com.gtstore.RecordedActionRecipe
import com.gtstore.RecordedWebStep
import com.gtstore.WebActionRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

class FormiguinhaCatalogCrawler(
    private val appContext: Context,
    private val catalogManager: CatalogManager = CatalogManager(appContext),
    private val hostContainerProvider: () -> FrameLayout? = { null },
    private val onProgress: (FormiguinhaProgress) -> Unit = {},
    private val onLog: (String) -> Unit = {}
) {

    data class FormiguinhaProgress(
        val currentPageUrl: String = START_CATEGORY_URL,
        val pageNumber: Int = 1,
        val postIndexOnPage: Int = 0,
        val totalPostsOnPage: Int = 0,
        val currentGameTitle: String = "",
        val currentStageLabel: String = "",
        val processedGames: Int = 0,
        val capturedPkgs: Int = 0,
        val skippedItems: Int = 0,
        val failedItems: Int = 0
    )

    private enum class FileKind(val label: String, val priority: Int) {
        GAME("GAME BASE", 0),
        UPDATE("UPDATE", 1),
        DLC("DLC", 2);

        fun matchesCatalogType(type: String, category: String): Boolean {
            return when (this) {
                GAME -> type.equals("GAME", ignoreCase = true) || category.equals("gd", ignoreCase = true)
                UPDATE -> type.equals("UPDATE", ignoreCase = true) || category.equals("gp", ignoreCase = true)
                DLC -> type.equals("DLC", ignoreCase = true) || category.equals("ac", ignoreCase = true)
            }
        }
    }

    private enum class RegionRank(val weight: Int) {
        USA(0),
        EUR(1),
        OTHER(2)
    }

    private data class CategoryPost(
        val title: String,
        val postUrl: String
    )

    private data class HosterLink(
        val hostName: String,
        val url: String
    )

    private data class DownloadFileEntry(
        val name: String,
        val note: String,
        val kind: FileKind,
        val mochaUrl: String?,
        val akiraUrl: String?
    ) {
        fun preferredHosters(): List<HosterLink> = buildList {
            if (!mochaUrl.isNullOrBlank()) add(HosterLink("Mocha", mochaUrl))
            if (!akiraUrl.isNullOrBlank()) add(HosterLink("Akirabox", akiraUrl))
        }

        fun hasSupportedHoster(): Boolean = !mochaUrl.isNullOrBlank() || !akiraUrl.isNullOrBlank()
    }

    private data class VersionBlock(
        val title: String,
        val regionRank: RegionRank,
        val files: List<DownloadFileEntry>
    )

    private data class CapturedDownload(
        val directUrl: String,
        val fileName: String,
        val hostUsed: String
    )

    private data class MochaFolderEntry(
        val id: String,
        val path: String,
        val fileName: String,
        val fileSize: Long
    )

    private sealed class MochaPrecheck {
        data class SingleFile(
            val fileName: String,
            val isPkg: Boolean
        ) : MochaPrecheck()

        data class Folder(
            val folderName: String,
            val totalFiles: Int,
            val pkgEntries: List<MochaFolderEntry>,
            val skippedNonPkgCount: Int
        ) : MochaPrecheck()

        data class Unavailable(val reason: String) : MochaPrecheck()
    }

    private sealed class WebViewOutcome {
        data class Captured(val url: String, val contentDisposition: String?) : WebViewOutcome()
        data class NonPkg(val fileNameOrUrl: String) : WebViewOutcome()
        data class Unavailable(val reason: String) : WebViewOutcome()
    }

    private sealed class SingleCaptureAttempt {
        data class Success(val download: CapturedDownload) : SingleCaptureAttempt()
        data class NonPkgSkipped(val name: String) : SingleCaptureAttempt()
        object Failed : SingleCaptureAttempt()
    }

    private data class CrawlCheckpoint(
        val pageUrl: String,
        val pageNumber: Int,
        val postIndex: Int
    )

    companion object {
        const val START_CATEGORY_URL = "https://www.superpsx.com/category/ps4/"
        private const val PREFS_NAME = "GTSTORE_FORMIGUINHA_CRAWLER"
        private const val KEY_PAGE_URL = "checkpoint_page_url"
        private const val KEY_PAGE_NUMBER = "checkpoint_page_number"
        private const val KEY_POST_INDEX = "checkpoint_post_index"

        private const val HTTP_TIMEOUT_MS = 18_000
        private const val INITIAL_PRE_CLICK_DELAY_MS = 5_000L
        private const val CONSECUTIVE_CLICK_COUNT = 3
        private const val CONSECUTIVE_CLICK_INTERVAL_MS = 1_500L
        private const val POST_CLICKS_WAIT_MS = 22_000L
        private const val MAX_EXTRA_RECOVERY_CLICKS = 2
        private const val MAX_PAGES_GUARD = 500
        private const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        private val NON_PKG_EXTENSIONS = setOf(
            "rar", "zip", "7z", "tar", "gz", "bz2", "xz", "tgz", "tbz2",
            "iso", "img", "nrg", "mds", "cue", "ccd",
            "txt", "nfo", "pdf", "doc", "docx", "rtf", "md",
            "exe", "msi", "bat", "cmd", "sh", "apk", "ipa", "dmg",
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "svg",
            "mp3", "wav", "flac", "ogg", "mp4", "mkv", "avi", "mov",
            "html", "htm", "url", "lnk", "torrent", "sfv", "md5", "sha1", "par2",
            "z01", "z02", "r00", "r01", "r02", "part", "tmp"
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

        private val PROBE_FOLDER_READY_JS = """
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
                if (bodyText.includes('link unavailable') ||
                    bodyText.includes('share not found') ||
                    bodyText.includes('this folder is empty')) {
                    return 'UNAVAILABLE';
                }
                if (bodyText.includes('loading folder contents')) {
                    return 'LOADING';
                }
                const dlBtns = document.querySelectorAll('button[title="Download"]');
                if (dlBtns.length > 0) return 'READY';
                const folderToggles = document.querySelectorAll('button[type="button"]:not([title])');
                return folderToggles.length > 0 ? 'NEED_EXPAND' : 'WAITING';
            })();
        """.trimIndent()

        private val EXPAND_ALL_FOLDERS_JS = """
            (function() {
                let clicked = 0;
                const btns = Array.from(document.querySelectorAll('button[type="button"]:not([title])'));
                for (const b of btns) {
                    const span = b.querySelector('span');
                    if (!span) continue;
                    const inlineTransform = (span.style && span.style.transform) || '';
                    const comp = window.getComputedStyle(span).transform || 'none';
                    const isExpanded = inlineTransform.includes('90deg') ||
                        (comp !== 'none' && !comp.startsWith('matrix(1,'));
                    if (!isExpanded) {
                        try { b.click(); clicked++; } catch (e) {}
                    }
                }
                return String(clicked);
            })();
        """.trimIndent()

        private fun buildClickFolderEntryJs(fileName: String, occurrenceIndex: Int): String {
            val quotedName = JSONObject.quote(fileName.trim().lowercase())
            return """
                (function() {
                    const bodyText = ((document.body && document.body.innerText) || '').toLowerCase();
                    if (bodyText.includes('protected by cloudflare turnstile') ||
                        document.querySelector('iframe[src*="challenges.cloudflare.com"]')) {
                        return 'TURNSTILE_ALREADY_OPEN';
                    }
                    const targetName = $quotedName;
                    const targetOcc = $occurrenceIndex;
                    const downloadBtns = Array.from(document.querySelectorAll('button[title="Download"]'));
                    const matchedBtns = [];
                    for (const btn of downloadBtns) {
                        const row = btn.closest('div.flex.items-center') || btn.parentElement;
                        if (!row) continue;
                        const nameEl = row.querySelector('span.flex-1') || row.querySelector('span.truncate');
                        const rowName = ((nameEl && (nameEl.innerText || nameEl.textContent)) || '')
                            .replace(/\s+/g, ' ').trim().toLowerCase();
                        if (rowName === targetName) {
                            matchedBtns.push(btn);
                        }
                    }
                    const chosen = matchedBtns[targetOcc] || matchedBtns[0];
                    if (!chosen) return 'ENTRY_NOT_FOUND';
                    if (chosen.disabled) return 'ENTRY_DISABLED';
                    try { chosen.scrollIntoView({ block: 'center', inline: 'center' }); } catch (e) {}
                    try { chosen.focus(); } catch (e) {}
                    try {
                        const rect = chosen.getBoundingClientRect();
                        const cx = rect.left + rect.width / 2;
                        const cy = rect.top + rect.height / 2;
                        ['pointerdown', 'mousedown', 'mouseup', 'pointerup'].forEach(evt => {
                            chosen.dispatchEvent(new MouseEvent(evt, {
                                bubbles: true,
                                cancelable: true,
                                view: window,
                                clientX: cx,
                                clientY: cy
                            }));
                        });
                    } catch (e) {}
                    try {
                        chosen.click();
                        return 'CLICKED_FOLDER_ENTRY';
                    } catch (e) {}
                    return 'CLICK_ERR';
                })();
            """.trimIndent()
        }

        private val INSPECT_MOCHA_DOM_JS = """
            (function() {
                const txt = ((document.body && document.body.innerText) || '').replace(/\s+/g, ' ').trim();
                const hasTurnstile = !!document.querySelector('iframe[src*="challenges.cloudflare.com"]') ||
                    txt.toLowerCase().includes('protected by cloudflare turnstile');
                return JSON.stringify({
                    url: location.href,
                    ref: document.referrer || '',
                    vis: document.visibilityState,
                    hasTurnstile: hasTurnstile,
                    snippet: txt.slice(0, 260)
                });
            })();
        """.trimIndent()
    }

    private fun log(msg: String) {
        onLog(msg)
    }

    fun hasSavedCheckpoint(): Boolean {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val url = prefs.getString(KEY_PAGE_URL, null).orEmpty()
        val idx = prefs.getInt(KEY_POST_INDEX, 0)
        return url.isNotBlank() && (url != START_CATEGORY_URL || idx > 0)
    }

    fun getSavedCheckpointLabel(): String {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val pageNum = prefs.getInt(KEY_PAGE_NUMBER, 1)
        val idx = prefs.getInt(KEY_POST_INDEX, 0)
        return "Pág. $pageNum, jogo #${idx + 1}"
    }

    fun resetCheckpoint() {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().apply()
    }

    private fun saveCheckpoint(pageUrl: String, pageNumber: Int, postIndex: Int) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PAGE_URL, pageUrl)
            .putInt(KEY_PAGE_NUMBER, pageNumber)
            .putInt(KEY_POST_INDEX, postIndex)
            .apply()
    }

    private fun loadCheckpoint(restartFromBeginning: Boolean): CrawlCheckpoint {
        if (restartFromBeginning) {
            resetCheckpoint()
            return CrawlCheckpoint(START_CATEGORY_URL, 1, 0)
        }
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val url = prefs.getString(KEY_PAGE_URL, null)?.takeIf { it.startsWith("http") } ?: START_CATEGORY_URL
        val pageNum = prefs.getInt(KEY_PAGE_NUMBER, 1).coerceAtLeast(1)
        val idx = prefs.getInt(KEY_POST_INDEX, 0).coerceAtLeast(0)
        return CrawlCheckpoint(url, pageNum, idx)
    }

    suspend fun crawlAll(
        restartFromBeginning: Boolean = false,
        skipAlreadyCataloged: Boolean = true
    ): FormiguinhaProgress = withContext(Dispatchers.IO) {
        val start = loadCheckpoint(restartFromBeginning)
        var currentPageUrl: String? = start.pageUrl
        var pageNumber = start.pageNumber
        var startIndexOnFirstPage = start.postIndex
        var progress = FormiguinhaProgress(
            currentPageUrl = start.pageUrl,
            pageNumber = pageNumber,
            postIndexOnPage = startIndexOnFirstPage
        )
        onProgress(progress)
        log(
            if (restartFromBeginning) "Iniciando varredura Formiguinha do início: $START_CATEGORY_URL"
            else "Iniciando varredura Formiguinha em: ${start.pageUrl} (pág=$pageNumber, índice=$startIndexOnFirstPage)"
        )

        val visitedPages = HashSet<String>()
        var pagesGuard = 0

        while (!currentPageUrl.isNullOrBlank() && pagesGuard < MAX_PAGES_GUARD) {
            currentCoroutineContext().ensureActive()
            val pageUrl = currentPageUrl!!
            val normalizedPageUrl = pageUrl.trimEnd('/')
            if (!visitedPages.add(normalizedPageUrl)) {
                log("Paginação chegou em URL já visitada ($pageUrl). Encerrando.")
                break
            }
            pagesGuard++

            log("========== Página $pageNumber: $pageUrl ==========")
            val pageHtml = fetchHtmlWithRetry(pageUrl)
            if (pageHtml.isNullOrBlank()) {
                log("Falha ao carregar página de categoria $pageUrl. Encerrando para retomada posterior.")
                saveCheckpoint(pageUrl, pageNumber, startIndexOnFirstPage)
                break
            }

            val (posts, nextPageUrl) = parseCategoryPage(pageHtml, pageUrl)
            if (posts.isEmpty()) {
                log("Nenhum jogo encontrado na página $pageUrl. Fim da listagem.")
                break
            }

            log("Página $pageNumber: ${posts.size} post(s) encontrado(s). Próxima página: ${nextPageUrl ?: "(última)"}")

            val firstIdx = startIndexOnFirstPage.coerceIn(0, posts.size)
            startIndexOnFirstPage = 0

            for (idx in firstIdx until posts.size) {
                currentCoroutineContext().ensureActive()
                val post = posts[idx]
                saveCheckpoint(pageUrl, pageNumber, idx)
                progress = progress.copy(
                    currentPageUrl = pageUrl,
                    pageNumber = pageNumber,
                    postIndexOnPage = idx + 1,
                    totalPostsOnPage = posts.size,
                    currentGameTitle = post.title,
                    currentStageLabel = "Abrindo post..."
                )
                onProgress(progress)

                log("---- [${idx + 1}/${posts.size}] ${post.title} ----")
                progress = processGamePost(post, skipAlreadyCataloged, progress)
                progress = progress.copy(processedGames = progress.processedGames + 1)
                onProgress(progress)
                saveCheckpoint(pageUrl, pageNumber, idx + 1)
            }

            if (nextPageUrl.isNullOrBlank()) {
                log("Fim de todas as páginas de /category/ps4/. Limpando checkpoint.")
                resetCheckpoint()
                break
            }
            currentPageUrl = nextPageUrl
            pageNumber++
            saveCheckpoint(nextPageUrl, pageNumber, 0)
        }

        log(
            "Varredura finalizada | Jogos processados=${progress.processedGames} | " +
                "PKGs capturados=${progress.capturedPkgs} | Pulados=${progress.skippedItems} | Falhas=${progress.failedItems}"
        )
        progress
    }

    private suspend fun processGamePost(
        post: CategoryPost,
        skipAlreadyCataloged: Boolean,
        initialProgress: FormiguinhaProgress
    ): FormiguinhaProgress {
        var progress = initialProgress
        log("Abrindo post: ${post.postUrl}")
        val postHtml = fetchHtmlWithRetry(post.postUrl)
        if (postHtml.isNullOrBlank()) {
            log("Falha ao abrir post ${post.postUrl}. Pulando jogo.")
            return progress.copy(failedItems = progress.failedItems + 1)
        }

        val downloadPageUrl = extractDownloadPageUrl(postHtml, post.postUrl)
        if (downloadPageUrl.isNullOrBlank()) {
            log("Post sem link /dll- ou página de download (${post.title}). Pulando.")
            return progress
        }

        log("Inspecionando página de links: $downloadPageUrl")
        val dllHtml = fetchHtmlWithRetry(downloadPageUrl, referer = post.postUrl)
        if (dllHtml.isNullOrBlank()) {
            log("Falha ao carregar página de links $downloadPageUrl. Pulando.")
            return progress.copy(failedItems = progress.failedItems + 1)
        }

        val selectedVersion = pickSingleVersionWithMochaOrAkira(dllHtml)
        if (selectedVersion == null) {
            log("Nenhuma versão com links Mocha ou Akirabox em ${post.title}. Desistindo e indo para o próximo jogo.")
            return progress.copy(skippedItems = progress.skippedItems + 1)
        }

        log("Versão selecionada (única): ${selectedVersion.title} | Origem: $downloadPageUrl")
        val orderedFiles = selectedVersion.files
            .filter { it.hasSupportedHoster() }
            .sortedWith(compareBy<DownloadFileEntry> { it.kind.priority }.thenBy { it.name.lowercase() })

        if (orderedFiles.isEmpty()) {
            log("Nenhum arquivo elegível com Mocha/Akirabox na versão ${selectedVersion.title}. Pulando.")
            return progress.copy(skippedItems = progress.skippedItems + 1)
        }

        log(
            "Ordem de captura (${orderedFiles.size}): " +
                orderedFiles.joinToString(" -> ") { "${it.kind.label}: ${it.name}" }
        )

        var baseFailed = false
        for (file in orderedFiles) {
            currentCoroutineContext().ensureActive()
            if (file.kind != FileKind.GAME && baseFailed) {
                log("Base falhou nesta versão; pulando ${file.kind.label} (${file.name}).")
                progress = progress.copy(skippedItems = progress.skippedItems + 1)
                onProgress(progress)
                continue
            }

            progress = progress.copy(currentStageLabel = "${file.kind.label}: ${file.name}")
            onProgress(progress)
            log("Processando [${file.kind.label}] ${file.name}...")

            val mochaPrecheck = if (!file.mochaUrl.isNullOrBlank()) {
                inspectMochaShare(file.mochaUrl)
            } else {
                null
            }

            if (mochaPrecheck is MochaPrecheck.Folder) {
                log(
                    "[Mocha] Pasta detectada: '${mochaPrecheck.folderName}' " +
                        "(${mochaPrecheck.totalFiles} arquivo(s), ${mochaPrecheck.pkgEntries.size} PKG(s), " +
                        "${mochaPrecheck.skippedNonPkgCount} não-PKG ignorado(s))."
                )
                if (mochaPrecheck.skippedNonPkgCount > 0) {
                    progress = progress.copy(skippedItems = progress.skippedItems + mochaPrecheck.skippedNonPkgCount)
                    onProgress(progress)
                }

                if (mochaPrecheck.pkgEntries.isNotEmpty()) {
                    val mochaToken = extractMochaToken(file.mochaUrl.orEmpty()).orEmpty()
                    val pendingEntries = if (skipAlreadyCataloged) {
                        mochaPrecheck.pkgEntries.filter { entry ->
                            val already = isFolderEntryAlreadyCataloged(post.title, downloadPageUrl, mochaToken, entry)
                            if (already) {
                                log("Já catalogado na pasta: ${entry.fileName}. Pulando.")
                                progress = progress.copy(skippedItems = progress.skippedItems + 1)
                                onProgress(progress)
                            }
                            !already
                        }
                    } else {
                        mochaPrecheck.pkgEntries
                    }

                    if (pendingEntries.isEmpty()) {
                        log("Todos os PKGs da pasta '${mochaPrecheck.folderName}' já estão catalogados.")
                        continue
                    }

                    var folderCapturedAny = false
                    progress = resolveMochaFolderInWebView(
                        mochaUrl = file.mochaUrl!!,
                        originUrl = downloadPageUrl,
                        file = file,
                        allPkgEntries = mochaPrecheck.pkgEntries,
                        pendingEntries = pendingEntries,
                        initialProgress = progress
                    ) { entry, captured ->
                        val itemRef = if (mochaToken.isNotBlank()) "${mochaToken}#${entry.fileName}" else null
                        val savedRecipeOk = withContext(Dispatchers.IO) {
                            saveReplayRecipe(
                                originUrl = downloadPageUrl,
                                hosterUrl = file.mochaUrl,
                                hostName = "Mocha",
                                explicitMochaRef = itemRef,
                                buttonText = entry.fileName
                            )
                        }
                        val regResult = withContext(Dispatchers.IO) {
                            runCatching {
                                catalogManager.registerOrUpdateCaptured(
                                    sourceUrl = downloadPageUrl,
                                    directUrl = captured.directUrl,
                                    fileName = captured.fileName
                                )
                            }.getOrNull()
                        }
                        if (regResult?.success == true) {
                            folderCapturedAny = true
                            log(
                                "SUCESSO [${file.kind.label}] ${captured.fileName} " +
                                    "(receita=${if (savedRecipeOk) "OK" else "não salva"}): ${regResult.message}"
                            )
                            true
                        } else {
                            log(
                                "Falha ao registrar [${file.kind.label}] ${captured.fileName}: " +
                                    (regResult?.message ?: "erro desconhecido")
                            )
                            false
                        }
                    }
                    if (file.kind == FileKind.GAME && !folderCapturedAny) {
                        baseFailed = true
                    }
                    continue
                } else {
                    log("[Mocha] Pasta '${mochaPrecheck.folderName}' não possui nenhum .pkg. Ignorando.")
                    if (file.akiraUrl.isNullOrBlank()) {
                        if (file.kind == FileKind.GAME) baseFailed = true
                        continue
                    }
                }
            }

            if (skipAlreadyCataloged && isFileAlreadyCatalogedWithRecipe(post.title, downloadPageUrl, file)) {
                log("Já catalogado/com receita salva: ${file.name}. Pulando.")
                progress = progress.copy(skippedItems = progress.skippedItems + 1)
                onProgress(progress)
                continue
            }

            var captured: CapturedDownload? = null
            var skippedNonPkgAllHosters = false

            for (hoster in file.preferredHosters()) {
                currentCoroutineContext().ensureActive()
                if (hoster.hostName == "Mocha" && mochaPrecheck != null) {
                    when (mochaPrecheck) {
                        is MochaPrecheck.Unavailable -> {
                            log("[Mocha] Indisponível (${mochaPrecheck.reason}) para ${file.name}. Pulando Mocha.")
                            continue
                        }
                        is MochaPrecheck.SingleFile -> {
                            if (!mochaPrecheck.isPkg) {
                                log("[Mocha] Bypass rápido: '${mochaPrecheck.fileName}' não é .pkg. Ignorando.")
                                skippedNonPkgAllHosters = true
                                continue
                            }
                        }
                        is MochaPrecheck.Folder -> continue
                    }
                }

                log("Resolvendo ${hoster.hostName} (${hoster.url}) com origem=$downloadPageUrl...")
                when (val attempt = resolveHosterInWebView(hoster.hostName, hoster.url, downloadPageUrl)) {
                    is SingleCaptureAttempt.Success -> {
                        captured = attempt.download
                        skippedNonPkgAllHosters = false
                        break
                    }
                    is SingleCaptureAttempt.NonPkgSkipped -> {
                        log("[${hoster.hostName}] Bypass rápido (não é PKG): ${attempt.name}")
                        skippedNonPkgAllHosters = true
                    }
                    SingleCaptureAttempt.Failed -> Unit
                }
            }

            if (captured == null) {
                if (skippedNonPkgAllHosters) {
                    log("[${file.kind.label}] ${file.name} ignorado (arquivo não-PKG, ex.: .rar/.zip).")
                    progress = progress.copy(skippedItems = progress.skippedItems + 1)
                } else {
                    log("Não foi possível capturar .pkg para [${file.kind.label}] ${file.name}.")
                    progress = progress.copy(failedItems = progress.failedItems + 1)
                }
                onProgress(progress)
                if (file.kind == FileKind.GAME) baseFailed = true
                continue
            }

            val savedRecipeOk = withContext(Dispatchers.IO) {
                saveReplayRecipe(
                    originUrl = downloadPageUrl,
                    hosterUrl = file.mochaUrl ?: file.akiraUrl ?: captured.directUrl,
                    hostName = captured.hostUsed
                )
            }

            val regResult = withContext(Dispatchers.IO) {
                runCatching {
                    catalogManager.registerOrUpdateCaptured(
                        sourceUrl = downloadPageUrl,
                        directUrl = captured.directUrl,
                        fileName = captured.fileName
                    )
                }.getOrNull()
            }

            if (regResult?.success == true) {
                log(
                    "SUCESSO [${file.kind.label}] ${captured.fileName} " +
                        "(receita=${if (savedRecipeOk) "OK" else "não salva"}): ${regResult.message}"
                )
                progress = progress.copy(capturedPkgs = progress.capturedPkgs + 1)
            } else {
                log(
                    "Falha ao registrar [${file.kind.label}] ${captured.fileName}: " +
                        (regResult?.message ?: "erro desconhecido")
                )
                progress = progress.copy(failedItems = progress.failedItems + 1)
                if (file.kind == FileKind.GAME) baseFailed = true
            }
            onProgress(progress)
        }
        return progress
    }

    private fun parseCategoryPage(html: String, baseUrl: String): Pair<List<CategoryPost>, String?> {
        val doc = Jsoup.parse(html, baseUrl)
        val seenUrls = LinkedHashSet<String>()
        val posts = ArrayList<CategoryPost>()

        val articleLinks = doc.select(
            ".penci-wrapper-posts-content article h2.entry-title a[href], " +
                "article.item h2.entry-title a[href], " +
                "h2.entry-title a[href]"
        )
        for (a in articleLinks) {
            val href = a.absUrl("href").trim()
            val title = a.text().trim()
            if (href.isBlank() || title.isBlank()) continue
            if (!href.contains("superpsx.com", ignoreCase = true)) continue
            if (href.contains("/category/", ignoreCase = true) || href.contains("/tag/", ignoreCase = true)) continue
            if (seenUrls.add(href.trimEnd('/'))) {
                posts.add(CategoryPost(title = title, postUrl = href))
            }
        }

        val nextUrl = findNextPageUrl(doc, baseUrl)
        return posts to nextUrl
    }

    private fun findNextPageUrl(doc: org.jsoup.nodes.Document, currentPageUrl: String): String? {
        val explicitNext = doc.selectFirst(
            ".penci-pagination a.next[href], " +
                "a.next.page-numbers[href], " +
                ".nav-links a.next[href], " +
                "link[rel=next][href]"
        )?.absUrl("href")?.trim()
        if (!explicitNext.isNullOrBlank()) return explicitNext

        val iconNext = doc.select(".penci-pagination a[href]:has(i.fa-angle-right), .penci-pagination a[href]:has(.fa-angle-right)")
            .firstOrNull()?.absUrl("href")?.trim()
        if (!iconNext.isNullOrBlank()) return iconNext

        val currentPageNum = Regex("/page/(\\d+)").find(currentPageUrl)?.groupValues?.get(1)?.toIntOrNull() ?: 1
        val expectedNext = "/page/${currentPageNum + 1}/"
        return doc.select(".penci-pagination a[href], .pagination a[href]")
            .map { it.absUrl("href").trim() }
            .firstOrNull { it.contains(expectedNext) }
    }

    private fun extractDownloadPageUrl(postHtml: String, postUrl: String): String? {
        val doc = Jsoup.parse(postHtml, postUrl)
        val dllLink = doc.select("a[href]")
            .map { it to it.absUrl("href").trim() }
            .firstOrNull { (el, href) ->
                href.contains("superpsx.com/dll-", ignoreCase = true) ||
                    (href.contains("superpsx.com/", ignoreCase = true) &&
                        el.text().trim().equals("Download", ignoreCase = true) &&
                        href != postUrl)
            }?.second

        if (!dllLink.isNullOrBlank()) return dllLink
        if (doc.select(".spsx-ver, .spsx-file").isNotEmpty()) return postUrl
        return null
    }

    private fun pickSingleVersionWithMochaOrAkira(dllHtml: String): VersionBlock? {
        val doc = Jsoup.parse(dllHtml)
        val versionElements = doc.select(".spsx-ver")
        val candidates = ArrayList<VersionBlock>()

        if (versionElements.isNotEmpty()) {
            for (verEl in versionElements) {
                val verTitle = verEl.selectFirst(".spsx-ver-t")?.text()?.trim().orEmpty()
                    .ifBlank { verEl.selectFirst("h3, h4, strong")?.text()?.trim().orEmpty() }
                    .ifBlank { "Versão" }
                val files = parseFilesInContainer(verEl)
                if (files.any { it.hasSupportedHoster() }) {
                    candidates.add(VersionBlock(verTitle, classifyRegion(verTitle), files))
                }
            }
        } else {
            val files = parseFilesInContainer(doc.body())
            if (files.any { it.hasSupportedHoster() }) {
                candidates.add(VersionBlock("Versão Única", RegionRank.OTHER, files))
            }
        }

        if (candidates.isEmpty()) return null
        return candidates.minWithOrNull(compareBy<VersionBlock> { it.regionRank.weight })
    }

    private fun parseFilesInContainer(container: org.jsoup.nodes.Element): List<DownloadFileEntry> {
        val files = ArrayList<DownloadFileEntry>()
        val fileRows = container.select(".spsx-file")
        for (row in fileRows) {
            val name = row.selectFirst(".spsx-file-name")?.text()?.trim().orEmpty()
                .ifBlank { row.selectFirst("strong, b")?.text()?.trim().orEmpty() }
                .ifBlank { "Arquivo PS4" }
            val note = row.selectFirst(".spsx-file-note")?.text()?.trim().orEmpty()

            var mochaUrl: String? = null
            var akiraUrl: String? = null

            val hostAnchors = row.select(".spsx-file-hosts a[href], a[href]")
            for (a in hostAnchors) {
                val href = a.absUrl("href").trim().ifBlank { a.attr("href").trim() }
                if (!href.startsWith("http", ignoreCase = true)) continue
                val label = a.text().trim().lowercase()
                val lowerHref = href.lowercase()
                when {
                    mochaUrl == null && (lowerHref.contains("mocha.my") || label.contains("mocha")) ->
                        mochaUrl = href
                    akiraUrl == null && (lowerHref.contains("akirabox.") || label.contains("akira")) ->
                        akiraUrl = href
                }
            }

            if (mochaUrl != null || akiraUrl != null) {
                val kind = classifyFileKind(name, note)
                files.add(
                    DownloadFileEntry(
                        name = name,
                        note = note,
                        kind = kind,
                        mochaUrl = mochaUrl,
                        akiraUrl = akiraUrl
                    )
                )
            }
        }
        return files
    }

    private fun classifyRegion(versionTitle: String): RegionRank {
        val upper = versionTitle.uppercase()
        return when {
            Regex("\\bUSA\\b|\\bUS\\b|\\bNTSC-U\\b").containsMatchIn(upper) -> RegionRank.USA
            Regex("\\bEUR\\b|\\bEU\\b|\\bPAL\\b").containsMatchIn(upper) -> RegionRank.EUR
            else -> RegionRank.OTHER
        }
    }

    private fun classifyFileKind(name: String, note: String): FileKind {
        val combined = "$name $note".lowercase()
        return when {
            combined.contains("dlc") ||
                combined.contains("unlocker") ||
                combined.contains("addon") ||
                combined.contains("add-on") ||
                combined.contains("season pass") ||
                combined.contains("soundtrack") -> FileKind.DLC
            combined.contains("update") ||
                combined.contains("patch") ||
                combined.contains("fix") ||
                combined.contains("backport") -> FileKind.UPDATE
            else -> FileKind.GAME
        }
    }

    private fun isFileAlreadyCatalogedWithRecipe(
        postTitle: String,
        originUrl: String,
        file: DownloadFileEntry
    ): Boolean {
        val cleanOrigin = originUrl.trim().trimEnd('/')
        val recipes = runCatching { WebActionRecorder.getAllRecipes(appContext) }.getOrDefault(emptyList())
        val mochaRef = file.mochaUrl?.let { extractMochaToken(it) }
        val hasRecipe = recipes.any { r ->
            val sameOrigin = r.sourceUrl.trim().trimEnd('/').equals(cleanOrigin, ignoreCase = true)
            val sameMocha = !mochaRef.isNullOrBlank() &&
                r.mochaRef.trim().equals(mochaRef, ignoreCase = true)
            sameOrigin || sameMocha
        }
        if (!hasRecipe) return false

        val cleanTitle = postTitle.replace(Regex("\\bPS4\\b", RegexOption.IGNORE_CASE), "").trim()
        val items = runCatching { catalogManager.getAll() }.getOrDefault(emptyList())
        return items.any { item ->
            val sameSource = item.sourceUrl.trim().trimEnd('/').equals(cleanOrigin, ignoreCase = true)
            val sameTitle = cleanTitle.length >= 3 && item.title.contains(cleanTitle, ignoreCase = true)
            (sameSource || sameTitle) && file.kind.matchesCatalogType(item.type, item.category)
        }
    }

    private fun isFolderEntryAlreadyCataloged(
        postTitle: String,
        originUrl: String,
        mochaToken: String,
        entry: MochaFolderEntry
    ): Boolean {
        val cleanOrigin = originUrl.trim().trimEnd('/')
        val expectedFile = entry.fileName.trim()
        val expectedRef = if (mochaToken.isNotBlank()) "${mochaToken}#${expectedFile}" else ""

        val recipes = runCatching { WebActionRecorder.getAllRecipes(appContext) }.getOrDefault(emptyList())
        val hasRecipe = recipes.any { r ->
            val sameOrigin = r.sourceUrl.trim().trimEnd('/').equals(cleanOrigin, ignoreCase = true)
            val sameRef = expectedRef.isNotBlank() && r.mochaRef.trim().equals(expectedRef, ignoreCase = true)
            sameOrigin || sameRef
        }
        if (!hasRecipe) return false

        val cleanTitle = postTitle.replace(Regex("\\bPS4\\b", RegexOption.IGNORE_CASE), "").trim()
        val items = runCatching { catalogManager.getAll() }.getOrDefault(emptyList())
        return items.any { item ->
            val sameSource = item.sourceUrl.trim().trimEnd('/').equals(cleanOrigin, ignoreCase = true)
            val sameTitle = cleanTitle.length >= 3 && item.title.contains(cleanTitle, ignoreCase = true)
            val sameFileName = item.fileName.trim().equals(expectedFile, ignoreCase = true)
            (sameSource || sameTitle) && sameFileName
        }
    }

    private suspend fun inspectMochaShare(mochaUrl: String): MochaPrecheck? = withContext(Dispatchers.IO) {
        val token = extractMochaToken(mochaUrl) ?: return@withContext null
        runCatching {
            val conn = (URL("https://mocha.my/api/shares/$token").openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 8_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", BROWSER_USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
            val shareJson: JSONObject = try {
                val code = conn.responseCode
                if (code in 400..499) {
                    return@runCatching MochaPrecheck.Unavailable("HTTP $code")
                }
                if (code !in 200..299) return@runCatching null
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val root = JSONObject(body)
                root.optJSONObject("publicShare") ?: root.optJSONObject("share") ?: root
            } finally {
                conn.disconnect()
            }

            if (shareJson.optBoolean("dmcaLocked", false)) {
                return@runCatching MochaPrecheck.Unavailable("DMCA")
            }
            if (shareJson.optBoolean("passwordProtected", false)) {
                return@runCatching MochaPrecheck.Unavailable("protegido por senha")
            }
            if (shareJson.has("isActive") && !shareJson.optBoolean("isActive", true)) {
                return@runCatching MochaPrecheck.Unavailable("link inativo")
            }

            val isFolder = shareJson.optBoolean("isFolder", false)
            if (isFolder) {
                val folderName = shareJson.optString("folderName", "Pasta Mocha").trim().ifBlank { "Pasta Mocha" }
                val folderEntries = fetchMochaFolderEntries(token) ?: return@runCatching null
                val pkgEntries = folderEntries.filter { it.fileName.trim().lowercase().endsWith(".pkg") }
                return@runCatching MochaPrecheck.Folder(
                    folderName = folderName,
                    totalFiles = folderEntries.size,
                    pkgEntries = pkgEntries,
                    skippedNonPkgCount = (folderEntries.size - pkgEntries.size).coerceAtLeast(0)
                )
            }

            val status = shareJson.optString("status", "")
            if (status.equals("failed", ignoreCase = true)) {
                return@runCatching MochaPrecheck.Unavailable("status=failed")
            }

            val originalName = shareJson.optString("originalName", "").trim()
            val isPkg = originalName.isBlank() || !hasNonPkgExtension(originalName)
            MochaPrecheck.SingleFile(
                fileName = originalName,
                isPkg = isPkg
            )
        }.getOrNull()
    }

    private fun fetchMochaFolderEntries(token: String): List<MochaFolderEntry>? {
        return runCatching {
            val conn = (URL("https://mocha.my/api/shares/$token/folder").openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 10_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", BROWSER_USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
            try {
                if (conn.responseCode !in 200..299) return@runCatching null
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val root = JSONObject(body)
                val entriesArr = root.optJSONArray("entries") ?: JSONArray()
                buildList {
                    for (i in 0 until entriesArr.length()) {
                        val obj = entriesArr.optJSONObject(i) ?: continue
                        val id = obj.optString("id", "").trim()
                        val path = obj.optString("path", "").trim()
                        val fileName = obj.optString("fileName", "").trim()
                            .ifBlank { path.substringAfterLast('/').trim() }
                        val fileSize = obj.optLong("fileSize", 0L)
                        if (fileName.isNotBlank()) {
                            add(MochaFolderEntry(id = id, path = path, fileName = fileName, fileSize = fileSize))
                        }
                    }
                }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    private fun extractMochaToken(url: String): String? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        if (!(uri.host?.lowercase()?.contains("mocha") == true)) return null
        val segments = uri.pathSegments.filter { it.isNotBlank() }
        val shareIdx = segments.indexOfFirst { it.equals("share", ignoreCase = true) }
        return if (shareIdx >= 0 && shareIdx + 1 < segments.size) segments[shareIdx + 1] else segments.lastOrNull()
    }

    private suspend fun fetchHtmlWithRetry(url: String, referer: String? = null): String? {
        repeat(2) { attempt ->
            currentCoroutineContext().ensureActive()
            val html = fetchHtmlOnce(url, referer)
            if (!html.isNullOrBlank()) return html
            if (attempt == 0) delay(1_200L)
        }
        return null
    }

    private suspend fun fetchHtmlOnce(url: String, referer: String?): String? = withContext(Dispatchers.IO) {
        runCatching {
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
                if (conn.responseCode !in 200..399) return@runCatching null
                conn.inputStream.bufferedReader().use { it.readText() }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    private fun isDomainPermitted(url: String, originHost: String, targetHost: String): Boolean {
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull().orEmpty()
        if (host.isBlank()) return true
        val matchesOrigin = originHost.isNotBlank() && (host.contains(originHost) || originHost.contains(host))
        val matchesTarget = targetHost.isNotBlank() && (host.contains(targetHost) || targetHost.contains(host))
        val isAllowedCdn = host.contains("superpsx") ||
            host.contains("filekeeper") ||
            host.contains("dlproxy") ||
            host.contains("akirabox") ||
            host.contains("mocha") ||
            host.contains("matchaup") ||
            host.contains("zeppla") ||
            host.contains("cloudflare") ||
            host.contains("challenges.cloudflare") ||
            host.contains("hcaptcha")
        return matchesOrigin || matchesTarget || isAllowedCdn
    }

    private fun extractFilenameFromDisposition(contentDisposition: String?): String {
        val raw = contentDisposition.orEmpty()
        if (raw.isBlank()) return ""
        val match = Regex("filename\\*?=(?:UTF-8''|\"?)([^\";]+)", RegexOption.IGNORE_CASE).find(raw)
        return match?.groupValues?.get(1)?.trim()?.trim('"').orEmpty()
    }

    private fun hasNonPkgExtension(nameOrUrl: String?): Boolean {
        val raw = nameOrUrl?.trim().orEmpty()
        if (raw.isBlank()) return false
        val clean = raw.substringBefore('?').substringBefore('#').trim().lowercase()
        if (clean.endsWith(".pkg")) return false
        val lastSegment = clean.substringAfterLast('/')
        if (!lastSegment.contains('.')) return false
        val ext = lastSegment.substringAfterLast('.')
        return ext in NON_PKG_EXTENSIONS || Regex("^r\\d{2}$").matches(ext) || Regex("^z\\d{2}$").matches(ext)
    }

    private fun isNonPkgDownload(url: String, contentDisposition: String? = null): Boolean {
        val dispName = extractFilenameFromDisposition(contentDisposition)
        if (dispName.isNotBlank() && hasNonPkgExtension(dispName)) return true
        return hasNonPkgExtension(url)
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

    private suspend fun resolveDirectRedirectUrl(downloadUrl: String, referer: String): String {
        if (looksLikePkgUrl(downloadUrl)) return downloadUrl
        return withContext(Dispatchers.IO) {
            runCatching {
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
                            if (looksLikePkgUrl(next) || hasNonPkgExtension(next)) return@runCatching next
                        } else {
                            return@runCatching current
                        }
                    } finally {
                        conn.disconnect()
                    }
                }
                current
            }.getOrDefault(downloadUrl)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureHosterWebView(
        webView: WebView,
        hostContainer: FrameLayout?,
        webContext: Context
    ) {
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
    }

    private suspend fun resolveHosterInWebView(
        hostName: String,
        hostUrl: String,
        originUrl: String
    ): SingleCaptureAttempt = withContext(Dispatchers.Main) {
        val outcomeDeferred = CompletableDeferred<WebViewOutcome>()
        val pageLoading = AtomicBoolean(true)
        val hasOriginHopped = AtomicBoolean(false)
        val originHost = runCatching { Uri.parse(originUrl).host?.lowercase() }.getOrNull().orEmpty()
        val targetHost = runCatching { Uri.parse(hostUrl).host?.lowercase() }.getOrNull().orEmpty()
        val normalizedOrigin = originUrl.trim().trimEnd('/')
        var currentPageUrl = originUrl.ifBlank { hostUrl }

        val hostContainer = hostContainerProvider()
        val webContext = hostContainer?.context ?: appContext
        val webView = WebView(webContext)

        fun completeDownload(url: String, contentDisposition: String? = null) {
            if (outcomeDeferred.isCompleted) return
            val clean = url.trim()
            if (!clean.startsWith("http://", ignoreCase = true) &&
                !clean.startsWith("https://", ignoreCase = true)
            ) return
            if (clean.contains("probe=1", ignoreCase = true)) return

            if (isNonPkgDownload(clean, contentDisposition)) {
                val hint = extractFilenameFromDisposition(contentDisposition).ifBlank { clean }
                outcomeDeferred.complete(WebViewOutcome.NonPkg(hint))
                return
            }
            outcomeDeferred.complete(WebViewOutcome.Captured(clean, contentDisposition))
        }

        try {
            configureHosterWebView(webView, hostContainer, webContext)

            webView.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                    val msg = consoleMessage.message().orEmpty()
                    if (msg.contains("turnstile", true) && !msg.contains("report-only", true)) {
                        log("[$hostName][JS] $msg")
                    } else if (msg.contains("blocked", true) ||
                        msg.contains("refused", true) ||
                        msg.contains("verification failed", true)
                    ) {
                        log("[$hostName][JS] $msg")
                    }
                    return true
                }

                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean = false
            }

            webView.setDownloadListener { url, _, contentDisposition, mimeType, _ ->
                if (url.isNullOrBlank()) return@setDownloadListener
                log("[$hostName] DownloadListener disparado: $url")
                if (isNonPkgDownload(url, contentDisposition) ||
                    looksLikePkgUrl(url, contentDisposition) ||
                    url.contains("/download", ignoreCase = true) ||
                    mimeType.orEmpty().contains("octet-stream", ignoreCase = true)
                ) {
                    completeDownload(url, contentDisposition)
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

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val urlString = request?.url?.toString()?.trim().orEmpty()
                    if (urlString.isBlank()) return false
                    if (isNonPkgDownload(urlString)) {
                        completeDownload(urlString)
                        return true
                    }
                    if (looksLikePkgUrl(urlString)) {
                        completeDownload(urlString)
                        return true
                    }
                    if (request?.isForMainFrame == false) return false
                    if (urlString.contains("filekeeper.net", ignoreCase = true)) return false
                    if (!isDomainPermitted(urlString, originHost, targetHost)) {
                        log("[$hostName] Popup/anúncio bloqueado: $urlString")
                        return true
                    }
                    return false
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    pageLoading.set(true)
                    val safeUrl = url.orEmpty()
                    if (isNonPkgDownload(safeUrl) || looksLikePkgUrl(safeUrl)) {
                        completeDownload(safeUrl)
                        view?.stopLoading()
                        return
                    }
                    val isIntermediate = safeUrl.contains("filekeeper.net", ignoreCase = true)
                    if (safeUrl.isNotBlank() && !isIntermediate &&
                        !isDomainPermitted(safeUrl, originHost, targetHost)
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
                        isDomainPermitted(safeUrl, originHost, targetHost)
                    ) {
                        currentPageUrl = safeUrl
                    }
                    view?.evaluateJavascript(
                        "(function(){try{window.dispatchEvent(new Event('resize'));window.dispatchEvent(new Event('scroll'));}catch(e){}})();",
                        null
                    )
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame == true) {
                        pageLoading.set(false)
                    }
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
                !outcomeDeferred.isCompleted
            ) {
                delay(300L)
                waitLoadMs += 300L
            }

            var readyWaitMs = 0L
            var turnstileAlreadyOpen = false
            while (readyWaitMs < 12_000L && !outcomeDeferred.isCompleted) {
                val probe = evaluateJs(webView, PROBE_HOSTER_BUTTON_JS)
                if (probe == "READY") break
                if (probe == "TURNSTILE_OPEN") {
                    turnstileAlreadyOpen = true
                    break
                }
                if (probe == "UNAVAILABLE") {
                    outcomeDeferred.complete(WebViewOutcome.Unavailable("Link Unavailable / Share not found"))
                    break
                }
                delay(400L)
                readyWaitMs += 400L
            }

            if (!outcomeDeferred.isCompleted && !turnstileAlreadyOpen) {
                log("[$hostName] Aguardando ${INITIAL_PRE_CLICK_DELAY_MS / 1000}s antes de clicar...")
                val preWait = withTimeoutOrNull(INITIAL_PRE_CLICK_DELAY_MS) {
                    outcomeDeferred.await()
                }
                if (preWait == null) {
                    for (clickIndex in 1..CONSECUTIVE_CLICK_COUNT) {
                        if (outcomeDeferred.isCompleted) break
                        val clickResult = evaluateJs(webView, CLICK_HOSTER_BUTTON_JS)
                        log("[$hostName] Clique $clickIndex/$CONSECUTIVE_CLICK_COUNT: $clickResult")
                        if (clickResult == "TURNSTILE_ALREADY_OPEN") {
                            turnstileAlreadyOpen = true
                            break
                        }
                        if (clickIndex < CONSECUTIVE_CLICK_COUNT) {
                            val earlyHit = withTimeoutOrNull(CONSECUTIVE_CLICK_INTERVAL_MS) {
                                outcomeDeferred.await()
                            }
                            if (earlyHit != null) break
                        }
                    }
                }
            }

            val outcome = if (outcomeDeferred.isCompleted) {
                outcomeDeferred.await()
            } else {
                var elapsedAfterClicks = 0L
                var loggedModal = turnstileAlreadyOpen
                var recoveryClicksDone = 0
                while (elapsedAfterClicks < POST_CLICKS_WAIT_MS && !outcomeDeferred.isCompleted) {
                    delay(500L)
                    elapsedAfterClicks += 500L
                    if (elapsedAfterClicks % 2_500L == 0L) {
                        val probe = evaluateJs(webView, PROBE_HOSTER_BUTTON_JS)
                        when {
                            probe == "TURNSTILE_OPEN" -> {
                                if (!loggedModal) {
                                    loggedModal = true
                                    log("[$hostName] Turnstile aberto; aguardando liberação do download...")
                                }
                            }
                            probe == "TURNSTILE_ERR" -> {
                                val diag = evaluateJs(webView, INSPECT_MOCHA_DOM_JS)
                                log("[$hostName] Erro no Turnstile: $diag")
                                break
                            }
                            probe == "READY" && recoveryClicksDone < MAX_EXTRA_RECOVERY_CLICKS -> {
                                recoveryClicksDone++
                                val retryRes = evaluateJs(webView, CLICK_HOSTER_BUTTON_JS)
                                log("[$hostName] Clique extra ($recoveryClicksDone/$MAX_EXTRA_RECOVERY_CLICKS): $retryRes")
                            }
                        }
                    }
                }
                if (outcomeDeferred.isCompleted) outcomeDeferred.await() else null
            }

            when (outcome) {
                null -> {
                    val diag = evaluateJs(webView, INSPECT_MOCHA_DOM_JS)
                    log("Falha em $hostName: Tempo esgotado aguardando .pkg. Diag=$diag")
                    SingleCaptureAttempt.Failed
                }
                is WebViewOutcome.Unavailable -> {
                    log("[$hostName] Página retornou: ${outcome.reason}")
                    SingleCaptureAttempt.Failed
                }
                is WebViewOutcome.NonPkg -> {
                    SingleCaptureAttempt.NonPkgSkipped(outcome.fileNameOrUrl)
                }
                is WebViewOutcome.Captured -> {
                    runCatching { CookieManager.getInstance().flush() }
                    val resolvedUrl = resolveDirectRedirectUrl(outcome.url, currentPageUrl)
                    val dispName = extractFilenameFromDisposition(outcome.contentDisposition)
                    val guessed = URLUtil.guessFileName(resolvedUrl, outcome.contentDisposition, null).trim()
                    val finalName = dispName.takeIf { it.isNotBlank() }
                        ?: guessed.takeIf { it.isNotBlank() && it != "download.bin" }
                        ?: Uri.parse(resolvedUrl).lastPathSegment?.substringBefore('?')?.takeIf { it.isNotBlank() }
                        ?: "download.pkg"

                    if (hasNonPkgExtension(finalName) || hasNonPkgExtension(resolvedUrl)) {
                        SingleCaptureAttempt.NonPkgSkipped(finalName)
                    } else {
                        SingleCaptureAttempt.Success(
                            CapturedDownload(
                                directUrl = resolvedUrl,
                                fileName = finalName,
                                hostUsed = hostName
                            )
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Erro em $hostName: ${e.message ?: "falha no WebView"}")
            SingleCaptureAttempt.Failed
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

    private suspend fun resolveMochaFolderInWebView(
        mochaUrl: String,
        originUrl: String,
        file: DownloadFileEntry,
        allPkgEntries: List<MochaFolderEntry>,
        pendingEntries: List<MochaFolderEntry>,
        initialProgress: FormiguinhaProgress,
        onEntryCaptured: suspend (MochaFolderEntry, CapturedDownload) -> Boolean
    ): FormiguinhaProgress = withContext(Dispatchers.Main) {
        var progress = initialProgress
        var activeDeferred: CompletableDeferred<WebViewOutcome>? = null
        val pageLoading = AtomicBoolean(true)
        val hasOriginHopped = AtomicBoolean(false)
        val originHost = runCatching { Uri.parse(originUrl).host?.lowercase() }.getOrNull().orEmpty()
        val targetHost = runCatching { Uri.parse(mochaUrl).host?.lowercase() }.getOrNull().orEmpty()
        val normalizedOrigin = originUrl.trim().trimEnd('/')
        var currentPageUrl = originUrl.ifBlank { mochaUrl }

        val hostContainer = hostContainerProvider()
        val webContext = hostContainer?.context ?: appContext
        val webView = WebView(webContext)

        fun completeActive(url: String, contentDisposition: String? = null) {
            val def = activeDeferred ?: return
            if (def.isCompleted) return
            val clean = url.trim()
            if (!clean.startsWith("http://", ignoreCase = true) &&
                !clean.startsWith("https://", ignoreCase = true)
            ) return
            if (clean.contains("probe=1", ignoreCase = true)) return
            if (isNonPkgDownload(clean, contentDisposition)) {
                val hint = extractFilenameFromDisposition(contentDisposition).ifBlank { clean }
                def.complete(WebViewOutcome.NonPkg(hint))
                return
            }
            def.complete(WebViewOutcome.Captured(clean, contentDisposition))
        }

        try {
            configureHosterWebView(webView, hostContainer, webContext)

            webView.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                    val msg = consoleMessage.message().orEmpty()
                    if ((msg.contains("turnstile", true) && !msg.contains("report-only", true)) ||
                        msg.contains("blocked", true) ||
                        msg.contains("refused", true) ||
                        msg.contains("verification failed", true)
                    ) {
                        log("[Mocha-Pasta][JS] $msg")
                    }
                    return true
                }

                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean = false
            }

            webView.setDownloadListener { url, _, contentDisposition, mimeType, _ ->
                if (url.isNullOrBlank()) return@setDownloadListener
                if (isNonPkgDownload(url, contentDisposition) ||
                    looksLikePkgUrl(url, contentDisposition) ||
                    url.contains("/download", ignoreCase = true) ||
                    mimeType.orEmpty().contains("octet-stream", ignoreCase = true)
                ) {
                    completeActive(url, contentDisposition)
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
                        val safeHref = org.jsoup.nodes.Entities.escape(mochaUrl)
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

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val urlString = request?.url?.toString()?.trim().orEmpty()
                    if (urlString.isBlank()) return false
                    if (isNonPkgDownload(urlString) || looksLikePkgUrl(urlString)) {
                        completeActive(urlString)
                        return true
                    }
                    if (request?.isForMainFrame == false) return false
                    if (!isDomainPermitted(urlString, originHost, targetHost)) {
                        log("[Mocha-Pasta] Popup/anúncio bloqueado: $urlString")
                        return true
                    }
                    return false
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    pageLoading.set(true)
                    val safeUrl = url.orEmpty()
                    if (isNonPkgDownload(safeUrl) || looksLikePkgUrl(safeUrl)) {
                        completeActive(safeUrl)
                        view?.stopLoading()
                        return
                    }
                    if (safeUrl.isNotBlank() && !isDomainPermitted(safeUrl, originHost, targetHost)) {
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
                        isDomainPermitted(safeUrl, originHost, targetHost)
                    ) {
                        currentPageUrl = safeUrl
                    }
                    view?.evaluateJavascript(
                        "(function(){try{window.dispatchEvent(new Event('resize'));window.dispatchEvent(new Event('scroll'));}catch(e){}})();",
                        null
                    )
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame == true) {
                        pageLoading.set(false)
                    }
                }
            }

            log("[Mocha-Pasta] Abrindo pasta ($mochaUrl) com origem=$originUrl...")
            if (normalizedOrigin.startsWith("http")) {
                webView.loadUrl(originUrl)
            } else {
                hasOriginHopped.set(true)
                webView.loadUrl(mochaUrl)
            }

            var waitLoadMs = 0L
            while ((pageLoading.get() || !hasOriginHopped.get()) && waitLoadMs < 15_000L) {
                currentCoroutineContext().ensureActive()
                delay(300L)
                waitLoadMs += 300L
            }

            var readyWaitMs = 0L
            var folderAvailable = false
            while (readyWaitMs < 14_000L) {
                currentCoroutineContext().ensureActive()
                val probe = evaluateJs(webView, PROBE_FOLDER_READY_JS)
                if (probe == "READY" || probe == "NEED_EXPAND") {
                    folderAvailable = true
                    break
                }
                if (probe == "UNAVAILABLE") {
                    log("[Mocha-Pasta] Pasta indisponível ou vazia.")
                    return@withContext progress.copy(failedItems = progress.failedItems + 1)
                }
                delay(400L)
                readyWaitMs += 400L
            }

            if (!folderAvailable) {
                val diag = evaluateJs(webView, INSPECT_MOCHA_DOM_JS)
                log("[Mocha-Pasta] Conteúdo da pasta não carregou a tempo. Diag=$diag")
                return@withContext progress.copy(failedItems = progress.failedItems + 1)
            }

            // Expande eventuais subpastas fechadas (até 4 níveis)
            repeat(4) {
                val expandedNow = evaluateJs(webView, EXPAND_ALL_FOLDERS_JS).toIntOrNull() ?: 0
                if (expandedNow <= 0) return@repeat
                delay(350L)
            }

            // Pré-calcula ocorrência por fileName caso existam nomes repetidos em subpastas diferentes
            val sortedAll = allPkgEntries.sortedBy { it.path.lowercase() }
            val occurrenceById = HashMap<String, Int>()
            val countByName = HashMap<String, Int>()
            for (e in sortedAll) {
                val key = e.fileName.trim().lowercase()
                val occ = countByName.getOrDefault(key, 0)
                occurrenceById[e.id] = occ
                countByName[key] = occ + 1
            }

            for ((idx, entry) in pendingEntries.withIndex()) {
                currentCoroutineContext().ensureActive()
                progress = progress.copy(
                    currentStageLabel = "${file.kind.label} (${idx + 1}/${pendingEntries.size}): ${entry.fileName}"
                )
                onProgress(progress)
                log("[Mocha-Pasta] (${idx + 1}/${pendingEntries.size}) ${entry.fileName}...")

                val entryDeferred = CompletableDeferred<WebViewOutcome>()
                activeDeferred = entryDeferred
                val occIndex = occurrenceById[entry.id] ?: 0
                val clickScript = buildClickFolderEntryJs(entry.fileName, occIndex)

                if (idx == 0) {
                    log("[Mocha-Pasta] Aguardando ${INITIAL_PRE_CLICK_DELAY_MS / 1000}s antes do primeiro clique...")
                    delay(INITIAL_PRE_CLICK_DELAY_MS)
                    for (clickIdx in 1..CONSECUTIVE_CLICK_COUNT) {
                        if (entryDeferred.isCompleted) break
                        val res = evaluateJs(webView, clickScript)
                        log("[Mocha-Pasta] Clique $clickIdx/$CONSECUTIVE_CLICK_COUNT (${entry.fileName}): $res")
                        if (res == "TURNSTILE_ALREADY_OPEN" || res == "ENTRY_NOT_FOUND") break
                        if (clickIdx < CONSECUTIVE_CLICK_COUNT) {
                            val early = withTimeoutOrNull(CONSECUTIVE_CLICK_INTERVAL_MS) { entryDeferred.await() }
                            if (early != null) break
                        }
                    }
                } else {
                    delay(if (idx == 1) 800L else 400L)
                    val res = evaluateJs(webView, clickScript)
                    log("[Mocha-Pasta] Clique (${entry.fileName}): $res")
                }

                val outcome = if (entryDeferred.isCompleted) {
                    entryDeferred.await()
                } else {
                    var elapsed = 0L
                    var recovery = 0
                    var loggedModal = false
                    while (elapsed < POST_CLICKS_WAIT_MS && !entryDeferred.isCompleted) {
                        currentCoroutineContext().ensureActive()
                        delay(500L)
                        elapsed += 500L
                        if (elapsed % 2_500L == 0L) {
                            val probe = evaluateJs(webView, PROBE_FOLDER_READY_JS)
                            when {
                                probe == "TURNSTILE_OPEN" -> {
                                    if (!loggedModal) {
                                        loggedModal = true
                                        log("[Mocha-Pasta] Turnstile aberto para ${entry.fileName}...")
                                    }
                                }
                                probe == "TURNSTILE_ERR" -> {
                                    log("[Mocha-Pasta] Erro no Turnstile para ${entry.fileName}.")
                                    break
                                }
                                probe == "READY" && recovery < MAX_EXTRA_RECOVERY_CLICKS -> {
                                    recovery++
                                    val retryRes = evaluateJs(webView, clickScript)
                                    log("[Mocha-Pasta] Clique extra ($recovery/$MAX_EXTRA_RECOVERY_CLICKS): $retryRes")
                                }
                            }
                        }
                    }
                    if (entryDeferred.isCompleted) entryDeferred.await() else null
                }
                activeDeferred = null

                when (outcome) {
                    is WebViewOutcome.Captured -> {
                        runCatching { CookieManager.getInstance().flush() }
                        val resolvedUrl = resolveDirectRedirectUrl(outcome.url, currentPageUrl)
                        val dispName = extractFilenameFromDisposition(outcome.contentDisposition)
                        val finalName = dispName.takeIf { it.isNotBlank() }
                            ?: entry.fileName.takeIf { it.isNotBlank() }
                            ?: URLUtil.guessFileName(resolvedUrl, outcome.contentDisposition, null).trim()
                                .ifBlank { "download.pkg" }

                        if (hasNonPkgExtension(finalName) || hasNonPkgExtension(resolvedUrl)) {
                            log("[Mocha-Pasta] Ignorado (não é PKG): $finalName")
                            progress = progress.copy(skippedItems = progress.skippedItems + 1)
                        } else {
                            val ok = onEntryCaptured(
                                entry,
                                CapturedDownload(
                                    directUrl = resolvedUrl,
                                    fileName = finalName,
                                    hostUsed = "Mocha"
                                )
                            )
                            progress = if (ok) {
                                progress.copy(capturedPkgs = progress.capturedPkgs + 1)
                            } else {
                                progress.copy(failedItems = progress.failedItems + 1)
                            }
                        }
                    }
                    is WebViewOutcome.NonPkg -> {
                        log("[Mocha-Pasta] Ignorado (não é PKG): ${outcome.fileNameOrUrl}")
                        progress = progress.copy(skippedItems = progress.skippedItems + 1)
                    }
                    else -> {
                        log("[Mocha-Pasta] Timeout/falha em ${entry.fileName}; seguindo para o próximo.")
                        progress = progress.copy(failedItems = progress.failedItems + 1)
                    }
                }
                onProgress(progress)
                delay(400L)
            }
            progress
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Erro na pasta Mocha: ${e.message ?: "falha no WebView"}")
            progress
        } finally {
            activeDeferred = null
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

    private fun saveReplayRecipe(
        originUrl: String,
        hosterUrl: String,
        hostName: String,
        explicitMochaRef: String? = null,
        buttonText: String = "Download file"
    ): Boolean {
        val cleanOrigin = originUrl.trim()
        if (!WebActionRecorder.isSuperPsxOrigin(cleanOrigin)) return false
        val originHost = WebActionRecorder.extractHost(cleanOrigin).orEmpty()
        val hosterHost = WebActionRecorder.extractHost(hosterUrl).orEmpty()
        val hostLower = hostName.lowercase()
        val steps = listOf(
            RecordedWebStep(
                pageUrl = cleanOrigin,
                selector = "a[href*=\"$hostLower\"]",
                text = hostName,
                href = hosterUrl,
                tag = "a",
                elementIndex = -1,
                expectedNextHost = hosterHost
            ),
            RecordedWebStep(
                pageUrl = hosterUrl,
                selector = "button[title=\"Download\"], button, a",
                text = buttonText,
                href = "",
                tag = "button",
                elementIndex = -1,
                expectedNextHost = ""
            )
        )
        val mochaRef = explicitMochaRef?.takeIf { it.isNotBlank() } ?: extractMochaToken(hosterUrl)
        val recipe = RecordedActionRecipe(
            mochaRef = mochaRef.orEmpty(),
            sourceUrl = cleanOrigin,
            steps = steps,
            expectedPkgCount = 1,
            allowedHosts = listOfNotNull(
                originHost.takeIf { it.isNotBlank() },
                hosterHost.takeIf { it.isNotBlank() }
            )
        )
        return WebActionRecorder.saveRecipe(appContext, recipe, mochaRef)
    }
}
