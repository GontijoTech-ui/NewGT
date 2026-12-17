package com.gtstore.agent

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Message
import android.os.SystemClock
import android.view.MotionEvent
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
import com.gtstore.AdminSecurityStore
import com.gtstore.AgentPreferences
import com.gtstore.CatalogItem
import com.gtstore.CatalogManager
import com.gtstore.CatalogMetadataHelper
import com.gtstore.WorkerAdminClient
import com.gtstore.normalizeInputUrl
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
import java.text.Normalizer
import java.util.concurrent.atomic.AtomicBoolean

class FormiguinhaCatalogCrawler(
    private val appContext: Context,
    private val catalogManager: CatalogManager = CatalogManager(appContext),
    private val hostContainerProvider: () -> FrameLayout? = { null },
    private val onProgress: (FormiguinhaProgress) -> Unit = {},
    private val onLog: (String) -> Unit = {}
) {

    @Volatile
    private var mochaCooldownUntilMs: Long = 0L

    @Volatile
    private var mochaCooldownLoggedActive: Boolean = false

    @Volatile
    private var lastSuperPsxGoMochaMs: Long = 0L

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
        val failedItems: Int = 0,
        val inevitableFailures: Int = 0,
        val temporaryBlockFailures: Int = 0,
        val realFailures: Int = 0
    )

    private enum class FailureCategory(val logTag: String, val priority: Int) {
        INEVITABLE("FALHA-INEVITÁVEL", 0),
        TEMPORARY_BLOCK("BLOQUEIO-TEMP", 1),
        REAL("FALHA-REAL", 2)
    }

    private enum class FileKind(val label: String, val priority: Int) {
        GAME("GAME BASE", 0),
        UPDATE("UPDATE", 1),
        DLC("DLC", 2);

        fun matchesCatalogType(type: String, category: String): Boolean {
            val lowerCat = category.trim().lowercase()
            return when (this) {
                GAME -> type.equals("GAME", ignoreCase = true) || lowerCat.startsWith("gd")
                UPDATE -> type.equals("UPDATE", ignoreCase = true) || lowerCat.startsWith("gp")
                DLC -> type.equals("DLC", ignoreCase = true) || lowerCat.startsWith("ac")
            }
        }
    }

    private enum class RegionRank(val weight: Int) {
        PT_BR(0),
        USA(1),
        EUR(2),
        ASIA(3),
        JPN(4),
        OTHER(5)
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
        val akiraUrl: String?,
        val filekeeperUrl: String? = null,
        val vikingUrl: String? = null
    ) {
        fun preferredHosters(): List<HosterLink> = buildList {
            if (!filekeeperUrl.isNullOrBlank()) add(HosterLink("Filekeeper", filekeeperUrl))
            if (!akiraUrl.isNullOrBlank()) add(HosterLink("Akirabox", akiraUrl))
            if (!vikingUrl.isNullOrBlank()) add(HosterLink("VikingFile", vikingUrl))
            if (!mochaUrl.isNullOrBlank()) add(HosterLink("Mocha", mochaUrl))
        }

        fun hasSupportedHoster(): Boolean =
            !filekeeperUrl.isNullOrBlank() ||
                !akiraUrl.isNullOrBlank() ||
                !vikingUrl.isNullOrBlank() ||
                !mochaUrl.isNullOrBlank()
    }

    private data class VersionBlock(
        val title: String,
        val regionRank: RegionRank,
        val files: List<DownloadFileEntry>
    ) {
        val cusa: String
            get() = CatalogMetadataHelper.extractCusa(title)
        val regionTag: String
            get() = CatalogMetadataHelper.resolveRegion(versionLabel = title)
    }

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

    private sealed class MochaUrlResolution {
        data class Resolved(val url: String) : MochaUrlResolution()
        data class RateLimited(val reason: String) : MochaUrlResolution()
        data class Unavailable(val reason: String) : MochaUrlResolution()
        object Unresolved : MochaUrlResolution()
    }

    private sealed class MochaPrecheck {
        data class SingleFile(
            val fileName: String,
            val isPkg: Boolean,
            val resolvedUrl: String
        ) : MochaPrecheck()

        data class Folder(
            val folderName: String,
            val totalFiles: Int,
            val pkgEntries: List<MochaFolderEntry>,
            val skippedNonPkgCount: Int,
            val resolvedUrl: String
        ) : MochaPrecheck()

        data class RateLimited(val reason: String) : MochaPrecheck()

        data class Unavailable(val reason: String) : MochaPrecheck()
    }

    private data class AkiraFolderEntry(
        val id: String,
        val fileName: String,
        val isPkg: Boolean
    )

    private sealed class AkiraPrecheck {
        data class SingleFile(
            val fileName: String,
            val isPkg: Boolean
        ) : AkiraPrecheck()

        data class Folder(
            val folderName: String,
            val totalFiles: Int,
            val pkgEntries: List<AkiraFolderEntry>,
            val skippedNonPkgCount: Int
        ) : AkiraPrecheck()

        data class Unavailable(val reason: String) : AkiraPrecheck()
    }

    private sealed class WebViewOutcome {
        data class Captured(val url: String, val contentDisposition: String?) : WebViewOutcome()
        data class NonPkg(val fileNameOrUrl: String) : WebViewOutcome()
        data class Unavailable(val reason: String) : WebViewOutcome()
        data class RateLimited(val reason: String) : WebViewOutcome()
    }

    private sealed class SingleCaptureAttempt {
        data class Success(val download: CapturedDownload) : SingleCaptureAttempt()
        data class NonPkgSkipped(val name: String) : SingleCaptureAttempt()
        data class RateLimited(val reason: String) : SingleCaptureAttempt()
        data class Failed(
            val category: FailureCategory = FailureCategory.REAL,
            val reasonCode: String = "ERRO_CAPTURA",
            val detail: String = ""
        ) : SingleCaptureAttempt()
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
        private const val MOCHA_PRE_CLICK_DELAY_MS = 10_000L
        private const val MOCHA_FOLDER_SECOND_ITEM_DELAY_MS = 3_000L
        private const val MOCHA_FOLDER_NEXT_ITEM_DELAY_MS = 2_000L
        private const val CONSECUTIVE_CLICK_COUNT = 3
        private const val CONSECUTIVE_CLICK_INTERVAL_MS = 2_500L
        private const val POST_CLICKS_WAIT_MS = 22_000L
        private const val FOLDER_POST_CLICKS_WAIT_MS = 35_000L
        private const val MAX_EXTRA_RECOVERY_CLICKS = 2
        private const val AKIRA_WAIT_TIMEOUT_MS = 45_000L
        private const val MOCHA_RATE_LIMIT_COOLDOWN_MS = 60L * 60_000L
        private const val SUPERPSX_GO_MOCHA_MIN_INTERVAL_MS = 900L
        private const val MAX_PAGES_GUARD = 500

        private const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        private val NON_PKG_EXTENSIONS = setOf(
            "rar", "zip", "7z", "tar", "gz", "bz2", "xz", "tgz", "tbz2",
            "iso", "img", "nrg", "mds", "cue", "ccd", "pup",
            "txt", "nfo", "pdf", "doc", "docx", "rtf", "md",
            "exe", "msi", "bat", "cmd", "sh", "apk", "ipa", "dmg",
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "svg",
            "mp3", "wav", "flac", "ogg", "mp4", "mkv", "avi", "mov",
            "html", "htm", "url", "lnk", "torrent", "sfv", "md5", "sha1", "par2",
            "z01", "z02", "r00", "r01", "r02", "part", "tmp"
        )

        private val PROBE_HOSTER_BUTTON_JS = """
            (function() {
                if (document.body && document.body.getAttribute('data-gt-hop') === '1') return 'WAITING';
                const bodyText = ((document.body && document.body.innerText) || '').toLowerCase();
                if (bodyText.includes('slow down a little') ||
                    bodyText.includes('too many download links from your connection')) {
                    return 'RATE_LIMITED';
                }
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
                    .filter(el => el.id !== 'gt_hop' && isVisible(el));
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
                if (document.body && document.body.getAttribute('data-gt-hop') === '1') return 'HOP_PENDING';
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
                    .filter(el => el.id !== 'gt_hop' && isVisible(el));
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

        private val GET_HOSTER_BUTTON_TAP_COORDS_JS = """
            (function() {
                if (document.body && document.body.getAttribute('data-gt-hop') === '1') return '';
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
                function findTarget() {
                    const all = Array.from(document.querySelectorAll('a, button, [role="button"], input[type="button"], input[type="submit"], [onclick]'))
                        .filter(el => el.id !== 'gt_hop' && isVisible(el));
                    const exactPriority = ['download file', 'start download', 'free download', 'download now', 'download', 'baixar'];
                    for (const wanted of exactPriority) {
                        const match = all.find(el => {
                            const t = (el.innerText || el.textContent || el.value || '').replace(/\s+/g, ' ').trim().toLowerCase();
                            return t === wanted;
                        });
                        if (match) return [match, wanted];
                    }
                    const byHref = all.find(el => {
                        const h = (el.getAttribute('href') || '').toLowerCase();
                        return h.includes('.pkg') || h.includes('/download');
                    });
                    if (byHref) return [byHref, 'href'];
                    const byText = all.find(el => {
                        const t = (el.innerText || el.textContent || el.value || '').replace(/\s+/g, ' ').trim().toLowerCase();
                        const title = (el.getAttribute('title') || '').toLowerCase();
                        if (title.includes('download manager') || title.includes('direct link')) return false;
                        return t.includes('download') || t.includes('baixar') || t.includes('continue');
                    });
                    if (byText) return [byText, 'text'];
                    return null;
                }
                const found = findTarget();
                if (!found) return '';
                const el = found[0];
                const label = found[1];
                try { el.scrollIntoView({ block: 'center', inline: 'center' }); } catch (e) {}
                const r = el.getBoundingClientRect();
                if (r.width <= 4 || r.height <= 4) return '';
                const dpr = window.devicePixelRatio || 1;
                const x = Math.round((r.left + r.width * 0.5) * dpr);
                const y = Math.round((r.top + r.height * 0.5) * dpr);
                return label + '|' + x + ',' + y;
            })();
        """.trimIndent()

        private val PROBE_FOLDER_READY_JS = """
            (function() {
                if (document.body && document.body.getAttribute('data-gt-hop') === '1') return 'WAITING';
                const bodyText = ((document.body && document.body.innerText) || '').toLowerCase();
                if (bodyText.includes('slow down a little') ||
                    bodyText.includes('too many download links from your connection') ||
                    bodyText.includes('too many requests')) {
                    return 'RATE_LIMITED';
                }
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
                    bodyText.includes('share expired') ||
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

        private fun buildGetFolderEntryTapCoordsJs(fileName: String, occurrenceIndex: Int): String {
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
                    const r = chosen.getBoundingClientRect();
                    if (r.width <= 4 || r.height <= 4) return 'OFFSCREEN';
                    const dpr = window.devicePixelRatio || 1;
                    const x = Math.round((r.left + r.width * 0.5) * dpr);
                    const y = Math.round((r.top + r.height * 0.5) * dpr);
                    return 'TAP|' + x + ',' + y;
                })();
            """.trimIndent()
        }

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

        private val GET_MOCHA_TURNSTILE_TAP_COORDS_JS = """
            (function() {
                const dpr = window.devicePixelRatio || 1;
                const iframe = document.querySelector('iframe[src*="challenges.cloudflare.com"]');
                if (!iframe) return '';
                try { iframe.scrollIntoView({ block: 'center', inline: 'center' }); } catch (e) {}
                const r = iframe.getBoundingClientRect();
                if (r.width > 20 && r.height > 20) {
                    const x = Math.round((r.left + Math.min(34, r.width * 0.14)) * dpr);
                    const y = Math.round((r.top + r.height * 0.5) * dpr);
                    return x + ',' + y;
                }
                return '';
            })();
        """.trimIndent()

        private val PROBE_AKIRA_JS = """
            (function() {
                if (document.body && document.body.getAttribute('data-gt-hop') === '1') return 'WAITING';
                const bodyText = ((document.body && document.body.innerText) || '').replace(/\s+/g, ' ').trim();
                const lower = bodyText.toLowerCase();
                const titleLower = (document.title || '').toLowerCase();
                if (lower.includes('slow down a little') ||
                    lower.includes('too many download links from your connection')) {
                    return 'RATE_LIMITED';
                }
                if (lower.includes('this file is unavailable') ||
                    lower.includes('file was removed') ||
                    lower.includes('has been deleted') ||
                    lower.includes('file not found') ||
                    lower.includes('404 not found') ||
                    (titleLower === 'not found' || titleLower.includes('404') || titleLower.includes('file not found') || titleLower.includes('page not found') || titleLower.includes('not found - akira') || titleLower.includes('not found | akira'))) {
                    return 'UNAVAILABLE';
                }

                const box = document.getElementById('download-button');
                const dl = document.getElementById('download') || document.querySelector('a.download-button');
                if (box) {
                    try { box.scrollIntoView({ block: 'center', inline: 'center' }); } catch (e) {}
                } else if (dl) {
                    try { dl.scrollIntoView({ block: 'center', inline: 'center' }); } catch (e) {}
                }

                if (dl) {
                    const href = (dl.getAttribute('href') || '').trim();
                    const hrefLower = href.toLowerCase();
                    const ariaDisabled = (dl.getAttribute('aria-disabled') || '').toLowerCase();
                    const isReadyClass = dl.classList.contains('download-ready');
                    if (hrefLower.startsWith('http') &&
                        !hrefLower.includes('hyperdownloadmanager.com') &&
                        (isReadyClass || ariaDisabled !== 'true')) {
                        return 'READY_URL|' + href;
                    }
                }

                const alertEl = document.getElementById('download-alert');
                if (alertEl) {
                    const alertTxt = (alertEl.innerText || alertEl.textContent || '').replace(/\s+/g, ' ').trim();
                    if (alertTxt.length > 0) {
                        return 'ALERT|' + alertTxt.slice(0, 180);
                    }
                }

                const hasTurnstileIframe = !!document.querySelector('#download-button iframe[src*="challenges.cloudflare.com"], iframe[src*="challenges.cloudflare.com"]');
                if (dl) {
                    const dlTxt = (dl.innerText || dl.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                    const ariaDisabled = (dl.getAttribute('aria-disabled') || '').toLowerCase();
                    if (dlTxt.includes('generating link') || dlTxt.includes('preparing')) {
                        return 'COUNTDOWN';
                    }
                    if (hasTurnstileIframe) {
                        return 'NEED_VERIFY';
                    }
                    if (dlTxt.includes('tick the box') ||
                        dlTxt.includes('verify') ||
                        dlTxt.includes('captcha')) {
                        return 'NEED_VERIFY_NO_WIDGET';
                    }
                    if (ariaDisabled !== 'true' && (dlTxt === 'download' || dlTxt === 'download file')) {
                        return 'READY_CLICK';
                    }
                }

                if (hasTurnstileIframe) {
                    return 'NEED_VERIFY';
                }
                if (lower.includes('tick the box above first')) {
                    return 'NEED_VERIFY_NO_WIDGET';
                }
                if (lower.includes('generating link') || lower.includes('preparing')) {
                    return 'COUNTDOWN';
                }
                return 'WAITING';
            })();
        """.trimIndent()

        private val CLICK_AKIRA_DOWNLOAD_JS = """
            (function() {
                const dl = document.getElementById('download') || document.querySelector('a.download-ready, a.download-button');
                if (!dl) return 'NOT_FOUND';
                const href = (dl.getAttribute('href') || '').trim();
                if (href.toLowerCase().includes('hyperdownloadmanager.com')) return 'BLOCKED_BANNER';
                try { dl.removeAttribute('target'); } catch (e) {}
                try { dl.scrollIntoView({ block: 'center', inline: 'center' }); } catch (e) {}
                try {
                    const rect = dl.getBoundingClientRect();
                    const cx = rect.left + rect.width / 2;
                    const cy = rect.top + rect.height / 2;
                    ['pointerdown', 'mousedown', 'mouseup', 'pointerup'].forEach(evt => {
                        dl.dispatchEvent(new MouseEvent(evt, {
                            bubbles: true,
                            cancelable: true,
                            view: window,
                            clientX: cx,
                            clientY: cy
                        }));
                    });
                } catch (e) {}
                try {
                    dl.click();
                    return 'CLICKED_AKIRA';
                } catch (e) {}
                return 'CLICK_ERR';
            })();
        """.trimIndent()

        private val GET_AKIRA_TURNSTILE_TAP_COORDS_JS = """
            (function() {
                const dpr = window.devicePixelRatio || 1;
                const iframe = document.querySelector('#download-button iframe[src*="challenges.cloudflare.com"], iframe[src*="challenges.cloudflare.com"]');
                if (iframe) {
                    try { iframe.scrollIntoView({ block: 'center', inline: 'center' }); } catch (e) {}
                    const r = iframe.getBoundingClientRect();
                    if (r.width > 20 && r.height > 20) {
                        const x = Math.round((r.left + Math.min(34, r.width * 0.14)) * dpr);
                        const y = Math.round((r.top + r.height * 0.5) * dpr);
                        return x + ',' + y;
                    }
                }
                return '';
            })();
        """.trimIndent()

        private val INSPECT_AKIRA_DOM_JS = """
            (function() {
                const txt = ((document.body && document.body.innerText) || '').replace(/\s+/g, ' ').trim();
                const dl = document.getElementById('download') || document.querySelector('a.download-ready') || document.querySelector('a.download-button');
                const alertEl = document.getElementById('download-alert');
                return JSON.stringify({
                    url: location.href,
                    title: document.title || '',
                    hasTurnstile: !!document.querySelector('iframe[src*="challenges.cloudflare.com"]'),
                    dlClass: dl ? (dl.className || '') : '',
                    dlHref: dl ? (dl.getAttribute('href') || '') : '',
                    dlDisabled: dl ? (dl.getAttribute('aria-disabled') || '') : '',
                    dlText: dl ? (dl.innerText || dl.textContent || '').replace(/\s+/g, ' ').trim() : '',
                    alertText: alertEl ? (alertEl.innerText || alertEl.textContent || '').replace(/\s+/g, ' ').trim() : '',
                    snippet: txt.slice(0, 260)
                });
            })();
        """.trimIndent()

        private val PROBE_FILEKEEPER_JS = """
            (function() {
                if (document.body && document.body.getAttribute('data-gt-hop') === '1') return 'WAITING';
                const bodyText = ((document.body && document.body.innerText) || '').replace(/\s+/g, ' ').trim();
                const lower = bodyText.toLowerCase();
                const titleLower = (document.title || '').toLowerCase();
                if (lower.includes('file not found') ||
                    lower.includes('file was deleted') ||
                    lower.includes('has been deleted') ||
                    lower.includes('link unavailable') ||
                    lower.includes('file is unavailable') ||
                    titleLower.includes('404')) {
                    return 'UNAVAILABLE';
                }
                const cd = document.getElementById('download-countdown');
                if (cd && (cd.getAttribute('data-has-password') || '').toLowerCase() === 'true') {
                    return 'UNAVAILABLE';
                }
                const dlBtn = document.getElementById('download-button');
                if (dlBtn) {
                    const style = window.getComputedStyle(dlBtn);
                    const r = dlBtn.getBoundingClientRect();
                    if (style && style.display !== 'none' && style.visibility !== 'hidden' && r.width > 0 && r.height > 0) {
                        return 'READY';
                    }
                }
                const dlLink = document.getElementById('download-link');
                if (dlLink) {
                    const style = window.getComputedStyle(dlLink);
                    const r = dlLink.getBoundingClientRect();
                    if (style && style.display !== 'none' && style.visibility !== 'hidden' && r.width > 0 && r.height > 0) {
                        return 'READY';
                    }
                }
                if (document.querySelector('iframe[src*="challenges.cloudflare.com"]')) {
                    return 'NEED_VERIFY';
                }
                if (document.getElementById('countdown-number') || lower.includes('preparing your download')) {
                    return 'COUNTDOWN';
                }
                return 'WAITING';
            })();
        """.trimIndent()

        private val CLICK_FILEKEEPER_JS = """
            (function() {
                const el = document.getElementById('download-button') || document.getElementById('download-link');
                if (!el) return 'NOT_FOUND';
                try { el.scrollIntoView({ block: 'center', inline: 'center' }); } catch (e) {}
                try {
                    const r = el.getBoundingClientRect();
                    const cx = r.left + r.width / 2;
                    const cy = r.top + r.height / 2;
                    ['pointerdown', 'mousedown', 'mouseup', 'pointerup'].forEach(evt => {
                        el.dispatchEvent(new MouseEvent(evt, {
                            bubbles: true, cancelable: true, view: window, clientX: cx, clientY: cy
                        }));
                    });
                } catch (e) {}
                try {
                    el.click();
                    return 'CLICKED_FILEKEEPER';
                } catch (e) {}
                return 'CLICK_ERR';
            })();
        """.trimIndent()

        private val GET_VIKING_TURNSTILE_TAP_COORDS_JS = """
            (function() {
                const dpr = window.devicePixelRatio || 1;
                const el = document.querySelector('#captcha iframe[src*="challenges.cloudflare.com"]') ||
                    document.querySelector('iframe[src*="challenges.cloudflare.com"]') ||
                    document.getElementById('captcha');
                if (!el) return '';
                try { el.scrollIntoView({ block: 'center', inline: 'center' }); } catch (e) {}
                const r = el.getBoundingClientRect();
                if (r.width > 20 && r.height > 20) {
                    const x = Math.round((r.left + Math.min(34, r.width * 0.14)) * dpr);
                    const y = Math.round((r.top + r.height * 0.5) * dpr);
                    return x + ',' + y;
                }
                return '';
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
        skipAlreadyCataloged: Boolean = true,
        customStartUrl: String? = null
    ): FormiguinhaProgress = withContext(Dispatchers.IO) {
        mochaCooldownUntilMs = 0L
        mochaCooldownLoggedActive = false

        val normalizedCustomUrl = customStartUrl?.trim()?.takeIf { it.isNotBlank() }?.let { normalizeInputUrl(it) }
        val start = if (!normalizedCustomUrl.isNullOrBlank()) {
            val customPageNum = Regex("/page/(\\d+)").find(normalizedCustomUrl)?.groupValues?.get(1)?.toIntOrNull()?.coerceAtLeast(1) ?: 1
            CrawlCheckpoint(normalizedCustomUrl, customPageNum, 0)
        } else {
            loadCheckpoint(restartFromBeginning)
        }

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
            when {
                !normalizedCustomUrl.isNullOrBlank() ->
                    "Iniciando varredura Formiguinha pela URL manual: $normalizedCustomUrl (pág=$pageNumber)"
                restartFromBeginning ->
                    "Iniciando varredura Formiguinha do início: $START_CATEGORY_URL"
                else ->
                    "Iniciando varredura Formiguinha em: ${start.pageUrl} (pág=$pageNumber, índice=$startIndexOnFirstPage)"
            }
        )

        if (!normalizedCustomUrl.isNullOrBlank() && FilekeeperResolver.isFilekeeperUrl(normalizedCustomUrl)) {
            log("URL manual reconhecida como fonte Filekeeper direta: $normalizedCustomUrl")
            progress = processDirectFilekeeperUrl(normalizedCustomUrl, skipAlreadyCataloged, progress)
            logSummary(progress)
            return@withContext progress
        }

        if (!normalizedCustomUrl.isNullOrBlank() && VikingFileResolver.isVikingUrl(normalizedCustomUrl)) {
            log("URL manual reconhecida como fonte VikingFile direta: $normalizedCustomUrl")
            progress = processDirectVikingUrl(normalizedCustomUrl, skipAlreadyCataloged, progress)
            logSummary(progress)
            return@withContext progress
        }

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
                if (!normalizedCustomUrl.isNullOrBlank() && pagesGuard == 1) {
                    val directDoc = Jsoup.parse(pageHtml, pageUrl)
                    val looksLikeDirectPost = extractDownloadPageUrl(pageHtml, pageUrl) != null ||
                        directDoc.select(".spsx-ver, .spsx-file").isNotEmpty() ||
                        extractDirectPostHostEntries(pageHtml, pageUrl).isNotEmpty()
                    if (looksLikeDirectPost) {
                        val directTitle = directDoc.selectFirst("h1.entry-title, h1")?.text()?.trim().orEmpty()
                            .ifBlank { directDoc.title().trim() }
                            .ifBlank { pageUrl }
                        log("URL manual reconhecida como página direta de jogo/links: $directTitle")
                        progress = progress.copy(
                            currentPageUrl = pageUrl,
                            pageNumber = 1,
                            postIndexOnPage = 1,
                            totalPostsOnPage = 1,
                            currentGameTitle = directTitle,
                            currentStageLabel = "Abrindo post..."
                        )
                        onProgress(progress)
                        progress = processGamePost(CategoryPost(title = directTitle, postUrl = pageUrl), skipAlreadyCataloged, progress)
                        progress = progress.copy(processedGames = progress.processedGames + 1)
                        onProgress(progress)
                        break
                    }
                }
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

        logSummary(progress)
        progress
    }

    private fun logSummary(progress: FormiguinhaProgress) {
        log(
            "Varredura finalizada | Jogos processados=${progress.processedGames} | " +
                "PKGs capturados=${progress.capturedPkgs} | Pulados=${progress.skippedItems} | " +
                "Falhas=${progress.failedItems} (Reais=${progress.realFailures}, " +
                "Inevitáveis=${progress.inevitableFailures}, Bloqueios=${progress.temporaryBlockFailures})"
        )
    }

    private fun isSuperPsxUrl(url: String): Boolean {
        val host = runCatching { Uri.parse(url.trim()).host?.lowercase().orEmpty() }.getOrDefault("")
        return host == "superpsx.com" || host.endsWith(".superpsx.com")
    }

    private suspend fun isDirectPkgOnline(url: String): Boolean = withContext(Dispatchers.IO) {
        val clean = url.trim()
        if (!clean.startsWith("http://", ignoreCase = true) && !clean.startsWith("https://", ignoreCase = true)) {
            return@withContext false
        }
        val cookie = runCatching { CookieManager.getInstance().getCookie(clean) }.getOrNull()

        val getRangeResult = runCatching {
            val conn = (URL(clean).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 10_000
                readTimeout = 10_000
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=0-3")
                setRequestProperty("User-Agent", BROWSER_USER_AGENT)
                setRequestProperty("Accept", "*/*")
                if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
            }
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    return@runCatching if (code == 416 || code == 405 || code == 501) null else false
                }
                val cType = conn.contentType?.lowercase().orEmpty()
                if (cType.contains("text/html") || cType.contains("application/xhtml")) {
                    return@runCatching false
                }
                val cLen = conn.contentLengthLong
                if (code == 200 && cLen in 1L..1023L) {
                    return@runCatching false
                }
                val head = ByteArray(4)
                val read = conn.inputStream.use { input ->
                    var total = 0
                    while (total < 4) {
                        val n = input.read(head, total, 4 - total)
                        if (n <= 0) break
                        total += n
                    }
                    total
                }
                if (read < 4) return@runCatching false
                val isPkgMagic = head[0] == 0x7F.toByte() &&
                    head[1] == 'C'.code.toByte() &&
                    head[2] == 'N'.code.toByte() &&
                    head[3] == 'T'.code.toByte()
                isPkgMagic
            } finally {
                conn.disconnect()
            }
        }.getOrNull()

        if (getRangeResult != null) return@withContext getRangeResult

        runCatching {
            val conn = (URL(clean).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 10_000
                readTimeout = 10_000
                requestMethod = "HEAD"
                setRequestProperty("User-Agent", BROWSER_USER_AGENT)
                if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
            }
            try {
                val code = conn.responseCode
                val cType = conn.contentType?.lowercase().orEmpty()
                val cLen = conn.contentLengthLong
                code in 200..299 &&
                    !cType.contains("text/html") &&
                    !cType.contains("application/xhtml") &&
                    (cLen <= 0L || cLen > 1024L)
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(false)
    }

    private sealed class SingleUpdateOutcome {
        data class Registered(val download: CapturedDownload, val result: CatalogManager.OperationResult) : SingleUpdateOutcome()
        data class NonPkgSkipped(val name: String) : SingleUpdateOutcome()
        data class RateLimited(val reason: String) : SingleUpdateOutcome()
        data class Failed(
            val category: FailureCategory = FailureCategory.REAL,
            val reasonCode: String = "ERRO_CAPTURA",
            val detail: String = ""
        ) : SingleUpdateOutcome()
    }

    private fun stripPkgExt(name: String): String {
        return name.trim().removeSuffix(".pkg").removeSuffix(".PKG").trim()
    }

    private fun isItemCompatibleWithVersionBlock(item: CatalogItem, block: VersionBlock): Boolean {
        val itemCusa = item.resolvedCusa()
        val blockCusa = block.cusa
        if (itemCusa.isNotBlank() && blockCusa.isNotBlank()) {
            return itemCusa.equals(blockCusa, ignoreCase = true)
        }

        val itemRegion = item.resolvedRegion()
        val blockRegion = block.regionTag
        if (itemRegion != "OUTRO" && blockRegion != "OUTRO") {
            if (itemRegion.equals(blockRegion, ignoreCase = true)) return true
            if ((itemRegion == "PT-BR" && (blockRegion == "USA" || blockRegion == "EUR")) ||
                (blockRegion == "PT-BR" && (itemRegion == "USA" || itemRegion == "EUR"))
            ) {
                return true
            }
            return false
        }
        return true
    }

    private fun isCatalogTypeCompatibleForMatch(item: CatalogItem, candidateKind: FileKind): Boolean {
        if (candidateKind.matchesCatalogType(item.type, item.category)) return true
        if (candidateKind == FileKind.GAME && item.type.equals("OTHER", ignoreCase = true)) {
            val looksExtra = item.title.contains("[UPDATE", ignoreCase = true) ||
                item.title.contains("[DLC", ignoreCase = true)
            val catLower = item.category.trim().lowercase()
            if (!looksExtra && (catLower.isBlank() || catLower.startsWith("gd"))) {
                return true
            }
        }
        return false
    }

    private fun extractMatchKeywords(raw: String): Set<String> {
        val normalized = normalizeTextForLanguage(raw)
            .lowercase()
            .replace(Regex("cusa\\d{5}"), " ")
            .replace(Regex("\\[(?:update|patch|dlc|ps4|pkg|fix|backport)[^\\]]*]", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("[^a-z0-9]+"), " ")
        val stopWords = setOf(
            "the", "and", "for", "with", "ps4", "pkg", "dlc", "update", "patch",
            "usa", "eur", "eu", "us", "jpn", "asia", "pt", "br", "superpsx", "spsx",
            "com", "duplex", "cyb1k", "arczi", "opoisso893", "fxd", "fix", "all",
            "merged", "v1", "v01", "v00", "a0000", "v0100", "ed", "edition", "game"
        )
        return normalized.split(" ")
            .map { it.trim() }
            .filter { it.length >= 2 && it !in stopWords && !it.all { ch -> ch.isDigit() } }
            .toSet()
    }

    private fun scoreFolderCandidateMatch(item: CatalogItem, entryFileName: String): Int {
        val itemFile = item.fileName.trim()
        val candFile = entryFileName.trim()
        if (itemFile.isNotBlank() && candFile.isNotBlank()) {
            if (itemFile.equals(candFile, ignoreCase = true) ||
                stripPkgExt(itemFile).equals(stripPkgExt(candFile), ignoreCase = true)
            ) {
                return 10_000
            }
        }
        var score = 0
        val itemCusa = item.resolvedCusa()
        if (itemCusa.isNotBlank() && candFile.contains(itemCusa, ignoreCase = true)) {
            score += 20
        }
        val itemKw = extractMatchKeywords("${item.title} ${item.fileName}")
        val candKw = extractMatchKeywords(candFile)
        val overlap = itemKw.intersect(candKw).size
        score += overlap * 100
        return score
    }

    private fun matchesCatalogItem(
        item: CatalogItem,
        candidateName: String,
        candidateKind: FileKind,
        candidateCountSameKind: Int,
        allowUniqueKindVersionMismatch: Boolean = false
    ): Boolean {
        val itemFile = item.fileName.trim()
        val candFile = candidateName.trim()
        if (itemFile.isNotBlank() && candFile.isNotBlank()) {
            if (itemFile.equals(candFile, ignoreCase = true) ||
                stripPkgExt(itemFile).equals(stripPkgExt(candFile), ignoreCase = true)
            ) {
                return true
            }
        }
        if (!isCatalogTypeCompatibleForMatch(item, candidateKind)) {
            return false
        }

        val itemVariant = CatalogMetadataHelper.variantSignature(item.fileName, item.versionLabel, item.title)
        val candVariant = CatalogMetadataHelper.variantSignature(candFile)
        if (CatalogMetadataHelper.areVariantsConflicting(itemVariant, candVariant)) {
            return false
        }

        // Trava estrita de CUSA quando ambos informam CUSA no conteúdo/arquivo
        val itemCusa = item.resolvedCusa()
        val candCusa = CatalogMetadataHelper.extractCusa(candFile)
        if (itemCusa.isNotBlank() && candCusa.isNotBlank() && !itemCusa.equals(candCusa, ignoreCase = true)) {
            return false
        }

        val itemVer = extractNormalizedVersionTag("${item.version} ${item.fileName} ${item.title}")
        val candVer = extractNormalizedVersionTag(candFile)
        if (!itemVer.isNullOrBlank() && !candVer.isNullOrBlank()) {
            if (itemVer == candVer) return true
            return allowUniqueKindVersionMismatch && candidateCountSameKind <= 1
        }
        if (itemCusa.isNotBlank() && candFile.contains(itemCusa, ignoreCase = true)) {
            return true
        }
        return candidateCountSameKind <= 1
    }

    private fun findBestDirectMatchInBlock(
        blockItems: List<CatalogItem>,
        file: DownloadFileEntry,
        sameKindCount: Int,
        allFilesOfKind: List<DownloadFileEntry>
    ): CatalogItem? {
        val exactMatches = blockItems.filter { item ->
            matchesCatalogItem(
                item = item,
                candidateName = file.name,
                candidateKind = file.kind,
                candidateCountSameKind = sameKindCount,
                allowUniqueKindVersionMismatch = false
            )
        }
        if (exactMatches.isNotEmpty()) {
            return exactMatches.maxByOrNull { scoreFolderCandidateMatch(it, file.name) }
        }

        if (sameKindCount <= 1) {
            val relaxedMatches = blockItems.filter { item ->
                val anotherMatchesExact = allFilesOfKind.any { other ->
                    other !== file && matchesCatalogItem(
                        item = item,
                        candidateName = other.name,
                        candidateKind = other.kind,
                        candidateCountSameKind = sameKindCount,
                        allowUniqueKindVersionMismatch = false
                    )
                }
                !anotherMatchesExact && matchesCatalogItem(
                    item = item,
                    candidateName = file.name,
                    candidateKind = file.kind,
                    candidateCountSameKind = sameKindCount,
                    allowUniqueKindVersionMismatch = true
                )
            }
            if (relaxedMatches.isNotEmpty()) {
                return relaxedMatches.maxByOrNull { scoreFolderCandidateMatch(it, file.name) }
            }
        }
        return null
    }

    private suspend fun resolveAndRegisterSingleFile(
        file: DownloadFileEntry,
        downloadPageUrl: String,
        sourceUrlForCatalog: String,
        fallbackTitle: String,
        fallbackFileName: String,
        gameName: String,
        region: String,
        versionLabel: String,
        mochaCache: MutableMap<String, MochaPrecheck?>? = null,
        onSkipLanguage: ((String) -> Boolean)? = null
    ): SingleUpdateOutcome {
        var bestFailure: SingleUpdateOutcome.Failed? = null
        var mochaCooldownHit = false
        var nonPkgName: String? = null
        var skippedLangReason: String? = null

        suspend fun tryRegisterCaptured(hostName: String, dl: CapturedDownload): SingleUpdateOutcome? {
            val reg = withContext(Dispatchers.IO) {
                runCatching {
                    catalogManager.registerOrUpdateCaptured(
                        sourceUrl = sourceUrlForCatalog,
                        directUrl = dl.directUrl,
                        fileName = dl.fileName.ifBlank { fallbackFileName },
                        gameName = gameName,
                        region = region,
                        versionLabel = versionLabel
                    )
                }.getOrElse { err ->
                    CatalogManager.OperationResult(false, err.message ?: err.javaClass.simpleName)
                }
            }
            if (reg.success) {
                return SingleUpdateOutcome.Registered(dl, reg)
            }
            log("[$hostName] Link capturado falhou na leitura PKG/SFO (${reg.message}); tentando próximo servidor...")
            bestFailure = pickMoreActionableUpdateFailure(
                bestFailure,
                SingleUpdateOutcome.Failed(
                    FailureCategory.REAL,
                    "PKG_REDE_OU_SFO",
                    "[$hostName] ${reg.message}"
                )
            )
            return null
        }

        for (hoster in file.preferredHosters()) {
            currentCoroutineContext().ensureActive()
            when (hoster.hostName) {
                "Filekeeper" -> {
                    when (val fkCheck = FilekeeperResolver.inspectShare(hoster.url, downloadPageUrl)) {
                        is FilekeeperResolver.PrecheckResult.Unavailable -> {
                            val fail = classifyUnavailableFailure("Filekeeper", fkCheck.reason)
                            bestFailure = pickMoreActionableUpdateFailure(
                                bestFailure,
                                SingleUpdateOutcome.Failed(fail.category, fail.reasonCode, fail.detail)
                            )
                            continue
                        }
                        is FilekeeperResolver.PrecheckResult.SingleFile -> {
                            if (!fkCheck.isPkg) {
                                nonPkgName = nonPkgName ?: fkCheck.fileName
                                continue
                            }
                            if (onSkipLanguage?.invoke(fkCheck.fileName) == true) {
                                skippedLangReason = fkCheck.fileName
                                continue
                            }
                        }
                        is FilekeeperResolver.PrecheckResult.Folder -> continue
                        null -> Unit
                    }
                    when (val attempt = resolveFilekeeperLink(hoster.url, downloadPageUrl)) {
                        is SingleCaptureAttempt.Success -> {
                            tryRegisterCaptured("Filekeeper", attempt.download)?.let { return it }
                        }
                        is SingleCaptureAttempt.NonPkgSkipped -> {
                            nonPkgName = nonPkgName ?: attempt.name
                        }
                        is SingleCaptureAttempt.RateLimited -> {
                            bestFailure = pickMoreActionableUpdateFailure(
                                bestFailure,
                                SingleUpdateOutcome.Failed(FailureCategory.TEMPORARY_BLOCK, "RATE_LIMIT", "[Filekeeper] ${attempt.reason}")
                            )
                        }
                        is SingleCaptureAttempt.Failed -> {
                            bestFailure = pickMoreActionableUpdateFailure(
                                bestFailure,
                                SingleUpdateOutcome.Failed(attempt.category, attempt.reasonCode, attempt.detail)
                            )
                        }
                    }
                }
                "Akirabox" -> {
                    when (val akiraPre = inspectAkiraShare(hoster.url)) {
                        is AkiraPrecheck.Unavailable -> {
                            val fail = classifyUnavailableFailure("Akirabox", akiraPre.reason)
                            bestFailure = pickMoreActionableUpdateFailure(
                                bestFailure,
                                SingleUpdateOutcome.Failed(fail.category, fail.reasonCode, fail.detail)
                            )
                            continue
                        }
                        is AkiraPrecheck.SingleFile -> {
                            if (!akiraPre.isPkg) {
                                nonPkgName = nonPkgName ?: akiraPre.fileName
                                continue
                            }
                            if (onSkipLanguage?.invoke(akiraPre.fileName) == true) {
                                skippedLangReason = akiraPre.fileName
                                continue
                            }
                        }
                        is AkiraPrecheck.Folder -> continue
                        null -> Unit
                    }
                    when (val attempt = resolveAkiraInWebView(hoster.url, downloadPageUrl)) {
                        is SingleCaptureAttempt.Success -> {
                            tryRegisterCaptured("Akirabox", attempt.download)?.let { return it }
                        }
                        is SingleCaptureAttempt.NonPkgSkipped -> {
                            nonPkgName = nonPkgName ?: attempt.name
                        }
                        is SingleCaptureAttempt.RateLimited -> {
                            bestFailure = pickMoreActionableUpdateFailure(
                                bestFailure,
                                SingleUpdateOutcome.Failed(FailureCategory.TEMPORARY_BLOCK, "RATE_LIMIT", "[Akirabox] ${attempt.reason}")
                            )
                        }
                        is SingleCaptureAttempt.Failed -> {
                            bestFailure = pickMoreActionableUpdateFailure(
                                bestFailure,
                                SingleUpdateOutcome.Failed(attempt.category, attempt.reasonCode, attempt.detail)
                            )
                        }
                    }
                }
                "VikingFile" -> {
                    var precheckName: String? = null
                    when (val vkPre = VikingFileResolver.inspectFile(hoster.url)) {
                        is VikingFileResolver.PrecheckResult.Unavailable -> {
                            val fail = classifyUnavailableFailure("VikingFile", vkPre.reason)
                            bestFailure = pickMoreActionableUpdateFailure(
                                bestFailure,
                                SingleUpdateOutcome.Failed(fail.category, fail.reasonCode, fail.detail)
                            )
                            continue
                        }
                        is VikingFileResolver.PrecheckResult.SingleFile -> {
                            if (!vkPre.isPkg) {
                                nonPkgName = nonPkgName ?: vkPre.fileName
                                continue
                            }
                            if (onSkipLanguage?.invoke(vkPre.fileName) == true) {
                                skippedLangReason = vkPre.fileName
                                continue
                            }
                            precheckName = vkPre.fileName.takeIf { it.isNotBlank() }
                        }
                        null -> Unit
                    }
                    when (val attempt = resolveVikingInWebView(hoster.url, precheckName)) {
                        is SingleCaptureAttempt.Success -> {
                            tryRegisterCaptured("VikingFile", attempt.download)?.let { return it }
                        }
                        is SingleCaptureAttempt.NonPkgSkipped -> {
                            nonPkgName = nonPkgName ?: attempt.name
                        }
                        is SingleCaptureAttempt.RateLimited -> {
                            bestFailure = pickMoreActionableUpdateFailure(
                                bestFailure,
                                SingleUpdateOutcome.Failed(FailureCategory.TEMPORARY_BLOCK, "RATE_LIMIT", "[VikingFile] ${attempt.reason}")
                            )
                        }
                        is SingleCaptureAttempt.Failed -> {
                            bestFailure = pickMoreActionableUpdateFailure(
                                bestFailure,
                                SingleUpdateOutcome.Failed(attempt.category, attempt.reasonCode, attempt.detail)
                            )
                        }
                    }
                }
                "Mocha" -> {
                    if (checkMochaCooldownRemainingMinutes() > 0L) {
                        mochaCooldownHit = true
                        continue
                    }
                    val mochaPre = if (mochaCache != null && mochaCache.containsKey(hoster.url)) {
                        mochaCache[hoster.url]
                    } else {
                        inspectMochaShare(hoster.url, downloadPageUrl).also { mochaCache?.put(hoster.url, it) }
                    }
                    var targetMochaUrl = hoster.url
                    when (mochaPre) {
                        is MochaPrecheck.RateLimited -> {
                            bestFailure = pickMoreActionableUpdateFailure(
                                bestFailure,
                                SingleUpdateOutcome.Failed(FailureCategory.TEMPORARY_BLOCK, "RATE_LIMIT", "[Mocha] ${mochaPre.reason}")
                            )
                            continue
                        }
                        is MochaPrecheck.Unavailable -> {
                            val fail = classifyUnavailableFailure("Mocha", mochaPre.reason)
                            bestFailure = pickMoreActionableUpdateFailure(
                                bestFailure,
                                SingleUpdateOutcome.Failed(fail.category, fail.reasonCode, fail.detail)
                            )
                            continue
                        }
                        is MochaPrecheck.SingleFile -> {
                            if (!mochaPre.isPkg) {
                                nonPkgName = nonPkgName ?: mochaPre.fileName
                                continue
                            }
                            if (onSkipLanguage?.invoke(mochaPre.fileName) == true) {
                                skippedLangReason = mochaPre.fileName
                                continue
                            }
                            targetMochaUrl = mochaPre.resolvedUrl
                        }
                        is MochaPrecheck.Folder -> continue
                        null -> Unit
                    }
                    when (val attempt = resolveHosterInWebView("Mocha", targetMochaUrl, downloadPageUrl)) {
                        is SingleCaptureAttempt.Success -> {
                            tryRegisterCaptured("Mocha", attempt.download)?.let { return it }
                        }
                        is SingleCaptureAttempt.NonPkgSkipped -> {
                            nonPkgName = nonPkgName ?: attempt.name
                        }
                        is SingleCaptureAttempt.RateLimited -> {
                            activateMochaCooldown(attempt.reason)
                            mochaCooldownHit = true
                            bestFailure = pickMoreActionableUpdateFailure(
                                bestFailure,
                                SingleUpdateOutcome.Failed(FailureCategory.TEMPORARY_BLOCK, "RATE_LIMIT", "[Mocha] ${attempt.reason}")
                            )
                        }
                        is SingleCaptureAttempt.Failed -> {
                            bestFailure = pickMoreActionableUpdateFailure(
                                bestFailure,
                                SingleUpdateOutcome.Failed(attempt.category, attempt.reasonCode, attempt.detail)
                            )
                        }
                    }
                }
            }
        }
        if (bestFailure != null) return bestFailure!!
        if (skippedLangReason != null) {
            return SingleUpdateOutcome.NonPkgSkipped("LANG:$skippedLangReason")
        }
        if (nonPkgName != null) {
            return SingleUpdateOutcome.NonPkgSkipped(nonPkgName!!)
        }
        if (mochaCooldownHit) {
            return SingleUpdateOutcome.RateLimited("Mocha em cooldown para $fallbackTitle")
        }
        return SingleUpdateOutcome.Failed(
            FailureCategory.REAL,
            "ERRO_CAPTURA",
            "Nenhuma fonte retornou .pkg para $fallbackTitle"
        )
    }

    private fun pickMoreActionableUpdateFailure(
        current: SingleUpdateOutcome.Failed?,
        candidate: SingleUpdateOutcome.Failed
    ): SingleUpdateOutcome.Failed {
        if (current == null) return candidate
        return if (candidate.category.priority >= current.category.priority) candidate else current
    }

    suspend fun updateCatalogFromSuperPsx(forceAll: Boolean = false): FormiguinhaProgress = withContext(Dispatchers.IO) {
        mochaCooldownUntilMs = 0L
        mochaCooldownLoggedActive = false

        val allItems = catalogManager.getAll()
        val superPsxItems = allItems.filter { isSuperPsxUrl(it.sourceUrl) }
        var progress = FormiguinhaProgress(
            currentPageUrl = START_CATEGORY_URL,
            pageNumber = 1,
            totalPostsOnPage = superPsxItems.size
        )
        onProgress(progress)

        if (superPsxItems.isEmpty()) {
            val emptyMsg = "Nenhum item com origem superpsx.com no catálogo."
            log("[Atualizador] $emptyMsg")
            AgentPreferences.saveRun(appContext, emptyMsg)
            return@withContext progress
        }

        log(
            "[Atualizador] Iniciando verificação de ${superPsxItems.size} item(ns) SuperPSX " +
                "(modo=${if (forceAll) "FORÇAR TODOS" else "SOMENTE EXPIRADOS/OFFLINE"})..."
        )

        val pendingItems = if (forceAll) {
            superPsxItems
        } else {
            val expired = ArrayList<CatalogItem>()
            for ((idx, item) in superPsxItems.withIndex()) {
                currentCoroutineContext().ensureActive()
                progress = progress.copy(
                    postIndexOnPage = idx + 1,
                    totalPostsOnPage = superPsxItems.size,
                    currentGameTitle = item.title,
                    currentStageLabel = "Verificando link (${idx + 1}/${superPsxItems.size})..."
                )
                onProgress(progress)

                val online = isDirectPkgOnline(item.url)
                if (online) {
                    log("[Atualizador] Link online, mantendo: ${item.title}")
                    progress = progress.copy(skippedItems = progress.skippedItems + 1)
                    onProgress(progress)
                } else {
                    log("[Atualizador] Link offline/expirado detectado: ${item.title}")
                    expired.add(item)
                }
            }
            expired
        }

        if (pendingItems.isEmpty()) {
            val summary = "Todos os ${superPsxItems.size} links SuperPSX estão online."
            log("[Atualizador] $summary")
            AgentPreferences.saveRun(appContext, summary)
            return@withContext progress
        }

        val groupedByOrigin = pendingItems.groupBy { it.sourceUrl.trim().trimEnd('/') }
        log("[Atualizador] ${pendingItems.size} item(ns) para atualizar em ${groupedByOrigin.size} origem(ns) SuperPSX.")

        var originIdx = 0
        for ((_, groupItems) in groupedByOrigin) {
            currentCoroutineContext().ensureActive()
            originIdx++
            val originUrl = groupItems.first().sourceUrl.trim()

            progress = progress.copy(
                currentPageUrl = originUrl,
                pageNumber = originIdx,
                postIndexOnPage = originIdx,
                totalPostsOnPage = groupedByOrigin.size,
                currentGameTitle = groupItems.joinToString(", ") { it.title }.take(80),
                currentStageLabel = "Abrindo origem ($originIdx/${groupedByOrigin.size})..."
            )
            onProgress(progress)
            log("[Atualizador] ($originIdx/${groupedByOrigin.size}) Abrindo origem: $originUrl (${groupItems.size} item(ns))")

            var originHtml = fetchHtmlWithRetry(originUrl)
            if (originHtml.isNullOrBlank()) {
                originHtml = fetchRenderedHtmlInWebView(originUrl)
            }
            if (originHtml.isNullOrBlank()) {
                progress = recordFailure(
                    progress,
                    FailureCategory.REAL,
                    "REDE_POST",
                    "[Atualizador] Falha ao carregar origem $originUrl."
                )
                progress = progress.copy(processedGames = progress.processedGames + groupItems.size)
                onProgress(progress)
                continue
            }

            val originDoc = Jsoup.parse(originHtml, originUrl)
            val rawOriginHeading = originDoc.selectFirst("h1.entry-title, h1")?.text()?.trim().orEmpty()
                .let { CatalogMetadataHelper.cleanGameName(it) }
                .takeUnless { CatalogMetadataHelper.isGenericGameName(it) }
                .orEmpty()
            val originIsDllPage = originUrl.contains("/dll-", ignoreCase = true)
            fun resolveItemSafeGameName(item: CatalogItem?): String {
                val existingValid = item?.gameName?.trim().orEmpty()
                    .let { CatalogMetadataHelper.cleanGameName(it) }
                    .takeUnless { CatalogMetadataHelper.isGenericGameName(it) }
                    .orEmpty()
                if (existingValid.isNotBlank()) return existingValid
                if (!originIsDllPage && rawOriginHeading.isNotBlank()) return rawOriginHeading
                val fallbackResolved = item?.resolvedGameName().orEmpty()
                    .let { CatalogMetadataHelper.cleanGameName(it) }
                    .takeUnless { CatalogMetadataHelper.isGenericGameName(it) }
                    .orEmpty()
                return fallbackResolved.ifBlank { rawOriginHeading }
            }
            val originPageTitle = resolveItemSafeGameName(groupItems.firstOrNull())

            var extractedDownloadPageUrl = extractDownloadPageUrl(originHtml, originUrl)
            var directEntries = if (extractedDownloadPageUrl.isNullOrBlank()) {
                extractDirectPostHostEntries(originHtml, originUrl)
            } else {
                emptyList()
            }
            if (extractedDownloadPageUrl.isNullOrBlank() && directEntries.isEmpty()) {
                val renderedOrigin = fetchRenderedHtmlInWebView(originUrl)
                if (!renderedOrigin.isNullOrBlank()) {
                    originHtml = renderedOrigin
                    extractedDownloadPageUrl = extractDownloadPageUrl(originHtml, originUrl)
                    if (extractedDownloadPageUrl.isNullOrBlank()) {
                        directEntries = extractDirectPostHostEntries(originHtml, originUrl)
                    }
                }
            }
            val downloadPageUrl: String
            val versionBlocks: List<VersionBlock>

            if (!extractedDownloadPageUrl.isNullOrBlank()) {
                downloadPageUrl = extractedDownloadPageUrl
                var dllHtml = if (isSameSuperPsxUrl(downloadPageUrl, originUrl)) {
                    originHtml
                } else {
                    fetchHtmlWithRetry(downloadPageUrl, referer = originUrl)
                        ?: fetchRenderedHtmlInWebView(downloadPageUrl)
                }
                if (dllHtml.isNullOrBlank()) {
                    progress = recordFailure(
                        progress,
                        FailureCategory.REAL,
                        "REDE_PAGINA_LINKS",
                        "[Atualizador] Falha ao carregar página de links $downloadPageUrl."
                    )
                    progress = progress.copy(processedGames = progress.processedGames + groupItems.size)
                    onProgress(progress)
                    continue
                }
                var parsedBlocks = pickAllVersionsWithSupportedHosters(dllHtml)
                if (parsedBlocks.isEmpty() && !isSameSuperPsxUrl(downloadPageUrl, originUrl)) {
                    val renderedDll = fetchRenderedHtmlInWebView(downloadPageUrl)
                    if (!renderedDll.isNullOrBlank()) {
                        dllHtml = renderedDll
                        parsedBlocks = pickAllVersionsWithSupportedHosters(dllHtml)
                    }
                }
                versionBlocks = parsedBlocks.ifEmpty {
                    extractDirectPostHostEntries(originHtml, originUrl)
                        .takeIf { it.isNotEmpty() }
                        ?.let { listOf(VersionBlock("Post Direto", RegionRank.OTHER, it)) }
                        ?: emptyList()
                }
            } else {
                downloadPageUrl = originUrl
                versionBlocks = directEntries
                    .takeIf { it.isNotEmpty() }
                    ?.let { listOf(VersionBlock("Post Direto", RegionRank.OTHER, it)) }
                    ?: emptyList()
            }

            if (versionBlocks.isEmpty()) {
                progress = recordFailure(
                    progress,
                    FailureCategory.INEVITABLE,
                    "SEM_FONTE_SUPORTADA",
                    "[Atualizador] Nenhuma fonte suportada encontrada em $originUrl | ${summarizePostLinksForDiag(originHtml, originUrl)}."
                )
                progress = progress.copy(processedGames = progress.processedGames + groupItems.size)
                onProgress(progress)
                continue
            }

            val remainingItems = groupItems.toMutableList()
            val attemptedOrHandledIndices = HashSet<Int>()
            val mochaPrecheckCache = HashMap<String, MochaPrecheck?>()

            for (selectedVersion in versionBlocks) {
                if (remainingItems.isEmpty()) break
                currentCoroutineContext().ensureActive()

                val blockRemaining = remainingItems.filter { item ->
                    isItemCompatibleWithVersionBlock(item, selectedVersion)
                }.toMutableList()
                if (blockRemaining.isEmpty()) continue

                val blockRegion = selectedVersion.regionTag
                val blockTitle = selectedVersion.title
                val candidateFiles = selectedVersion.files.filter { it.hasSupportedHoster() }
                val kindCounts = candidateFiles.groupingBy { it.kind }.eachCount()

                for (file in candidateFiles) {
                    if (blockRemaining.isEmpty() || remainingItems.isEmpty()) break
                    currentCoroutineContext().ensureActive()

                    val sameKindCount = kindCounts[file.kind] ?: 1
                    val allFilesOfKind = candidateFiles.filter { it.kind == file.kind }
                    val directMatch = findBestDirectMatchInBlock(
                        blockItems = blockRemaining,
                        file = file,
                        sameKindCount = sameKindCount,
                        allFilesOfKind = allFilesOfKind
                    )

                    // Tenta resolver pastas primeiro quando Filekeeper/Akirabox/Mocha aponta para pasta
                    var handledFolder = false
                    for (hoster in file.preferredHosters()) {
                        if (blockRemaining.isEmpty() || remainingItems.isEmpty()) break
                        if (hoster.hostName == "Filekeeper") {
                            val fkCheck = FilekeeperResolver.inspectShare(hoster.url, downloadPageUrl)
                            if (fkCheck is FilekeeperResolver.PrecheckResult.Folder) {
                                handledFolder = true
                                val pendingEntries = fkCheck.pkgEntries.filter { entry ->
                                    val k = classifyFileKind(entry.fileName, "")
                                    blockRemaining.any { item -> matchesCatalogItem(item, entry.fileName, k, fkCheck.pkgEntries.size) }
                                }
                                for (entry in pendingEntries) {
                                    val k = classifyFileKind(entry.fileName, "")
                                    val matched = blockRemaining
                                        .filter { item -> matchesCatalogItem(item, entry.fileName, k, fkCheck.pkgEntries.size) }
                                        .maxByOrNull { scoreFolderCandidateMatch(it, entry.fileName) }
                                        ?: continue
                                    attemptedOrHandledIndices.add(matched.catalogIndex)
                                    progress = progress.copy(
                                        currentGameTitle = matched.title,
                                        currentStageLabel = "Atualizando via Filekeeper: ${entry.fileName}"
                                    )
                                    onProgress(progress)
                                    when (val attempt = resolveFilekeeperLink(entry.url, hoster.url)) {
                                        is SingleCaptureAttempt.Success -> {
                                            val reg = catalogManager.registerOrUpdateCaptured(
                                                sourceUrl = matched.sourceUrl,
                                                directUrl = attempt.download.directUrl,
                                                fileName = attempt.download.fileName.ifBlank { matched.fileName },
                                                gameName = resolveItemSafeGameName(matched),
                                                region = blockRegion,
                                                versionLabel = blockTitle
                                            )
                                            if (reg.success) {
                                                remainingItems.remove(matched)
                                                blockRemaining.remove(matched)
                                                progress = progress.copy(capturedPkgs = progress.capturedPkgs + 1)
                                                log("[Atualizador] ATUALIZADO ${matched.title}: ${reg.message}")
                                            } else {
                                                progress = recordFailure(progress, FailureCategory.REAL, "PKG_REDE_OU_SFO", "[Atualizador] Falha ao atualizar ${matched.title}: ${reg.message}")
                                            }
                                        }
                                        is SingleCaptureAttempt.NonPkgSkipped -> {
                                            log("[Atualizador] Ignorado (não é PKG): ${attempt.name}")
                                            remainingItems.remove(matched)
                                            blockRemaining.remove(matched)
                                            progress = progress.copy(skippedItems = progress.skippedItems + 1)
                                        }
                                        is SingleCaptureAttempt.RateLimited -> {
                                            progress = recordFailure(progress, FailureCategory.TEMPORARY_BLOCK, "RATE_LIMIT", "[Atualizador] Limite em ${matched.title}: ${attempt.reason}")
                                        }
                                        is SingleCaptureAttempt.Failed -> {
                                            progress = recordFailure(progress, attempt.category, attempt.reasonCode, attempt.detail)
                                        }
                                    }
                                    onProgress(progress)
                                }
                                if (pendingEntries.isNotEmpty()) break
                            }
                        } else if (hoster.hostName == "Akirabox") {
                            val akCheck = inspectAkiraShare(hoster.url)
                            if (akCheck is AkiraPrecheck.Folder) {
                                handledFolder = true
                                val pendingEntries = akCheck.pkgEntries.filter { entry ->
                                    val k = classifyFileKind(entry.fileName, "")
                                    blockRemaining.any { item -> matchesCatalogItem(item, entry.fileName, k, akCheck.pkgEntries.size) }
                                }
                                for (entry in pendingEntries) {
                                    val k = classifyFileKind(entry.fileName, "")
                                    val matched = blockRemaining
                                        .filter { item -> matchesCatalogItem(item, entry.fileName, k, akCheck.pkgEntries.size) }
                                        .maxByOrNull { scoreFolderCandidateMatch(it, entry.fileName) }
                                        ?: continue
                                    attemptedOrHandledIndices.add(matched.catalogIndex)
                                    progress = progress.copy(
                                        currentGameTitle = matched.title,
                                        currentStageLabel = "Atualizando via Akirabox: ${entry.fileName}"
                                    )
                                    onProgress(progress)
                                    val entryUrl = "https://akirabox.to/${entry.id}/file"
                                    when (val attempt = resolveAkiraInWebView(entryUrl, hoster.url)) {
                                        is SingleCaptureAttempt.Success -> {
                                            val reg = catalogManager.registerOrUpdateCaptured(
                                                sourceUrl = matched.sourceUrl,
                                                directUrl = attempt.download.directUrl,
                                                fileName = attempt.download.fileName.ifBlank { matched.fileName },
                                                gameName = resolveItemSafeGameName(matched),
                                                region = blockRegion,
                                                versionLabel = blockTitle
                                            )
                                            if (reg.success) {
                                                remainingItems.remove(matched)
                                                blockRemaining.remove(matched)
                                                progress = progress.copy(capturedPkgs = progress.capturedPkgs + 1)
                                                log("[Atualizador] ATUALIZADO ${matched.title}: ${reg.message}")
                                            } else {
                                                progress = recordFailure(progress, FailureCategory.REAL, "PKG_REDE_OU_SFO", "[Atualizador] Falha ao atualizar ${matched.title}: ${reg.message}")
                                            }
                                        }
                                        is SingleCaptureAttempt.NonPkgSkipped -> {
                                            log("[Atualizador] Ignorado (não é PKG): ${attempt.name}")
                                            remainingItems.remove(matched)
                                            blockRemaining.remove(matched)
                                            progress = progress.copy(skippedItems = progress.skippedItems + 1)
                                        }
                                        is SingleCaptureAttempt.RateLimited -> {
                                            progress = recordFailure(progress, FailureCategory.TEMPORARY_BLOCK, "RATE_LIMIT", "[Atualizador] Limite em ${matched.title}: ${attempt.reason}")
                                        }
                                        is SingleCaptureAttempt.Failed -> {
                                            progress = recordFailure(progress, attempt.category, attempt.reasonCode, attempt.detail)
                                        }
                                    }
                                    onProgress(progress)
                                }
                                if (pendingEntries.isNotEmpty()) break
                            }
                        } else if (hoster.hostName == "Mocha" && checkMochaCooldownRemainingMinutes() <= 0L) {
                            val mcCheck = if (mochaPrecheckCache.containsKey(hoster.url)) {
                                mochaPrecheckCache[hoster.url]
                            } else {
                                inspectMochaShare(hoster.url, downloadPageUrl).also { mochaPrecheckCache[hoster.url] = it }
                            }
                            if (mcCheck is MochaPrecheck.Folder) {
                                handledFolder = true
                                val pendingEntries = mcCheck.pkgEntries.filter { entry ->
                                    val k = classifyFileKind(entry.fileName, "")
                                    blockRemaining.any { item -> matchesCatalogItem(item, entry.fileName, k, mcCheck.pkgEntries.size) }
                                }
                                if (pendingEntries.isNotEmpty()) {
                                    progress = resolveMochaFolderInWebView(
                                        mochaUrl = mcCheck.resolvedUrl,
                                        originUrl = downloadPageUrl,
                                        file = file,
                                        allPkgEntries = mcCheck.pkgEntries,
                                        pendingEntries = pendingEntries,
                                        initialProgress = progress
                                    ) { entry, folderCaptured ->
                                        val k = classifyFileKind(entry.fileName, "")
                                        val matched = blockRemaining
                                            .filter { item -> matchesCatalogItem(item, entry.fileName, k, mcCheck.pkgEntries.size) }
                                            .maxByOrNull { scoreFolderCandidateMatch(it, entry.fileName) }
                                        if (matched != null) attemptedOrHandledIndices.add(matched.catalogIndex)
                                        val reg = withContext(Dispatchers.IO) {
                                            runCatching {
                                                catalogManager.registerOrUpdateCaptured(
                                                    sourceUrl = matched?.sourceUrl ?: originUrl,
                                                    directUrl = folderCaptured.directUrl,
                                                    fileName = folderCaptured.fileName.ifBlank { matched?.fileName.orEmpty() },
                                                    gameName = if (matched != null) resolveItemSafeGameName(matched) else originPageTitle,
                                                    region = blockRegion,
                                                    versionLabel = blockTitle
                                                )
                                            }.getOrElse { err ->
                                                log("[Atualizador] Erro ao registrar ${matched?.title ?: folderCaptured.fileName}: ${err.message ?: err.javaClass.simpleName}")
                                                null
                                            }
                                        }
                                        if (reg?.success == true) {
                                            if (matched != null) {
                                                remainingItems.remove(matched)
                                                blockRemaining.remove(matched)
                                            }
                                            log("[Atualizador] ATUALIZADO ${matched?.title ?: folderCaptured.fileName}: ${reg.message}")
                                            true
                                        } else {
                                            if (reg != null) {
                                                log("[Atualizador] Falha ao registrar ${matched?.title ?: folderCaptured.fileName}: ${reg.message}")
                                            }
                                            false
                                        }
                                    }
                                    break
                                }
                            }
                        }
                    }

                    if (handledFolder || directMatch == null) continue

                    attemptedOrHandledIndices.add(directMatch.catalogIndex)
                    progress = progress.copy(
                        currentGameTitle = directMatch.title,
                        currentStageLabel = "Atualizando ${file.kind.label}: ${directMatch.title}"
                    )
                    onProgress(progress)

                    when (
                        val outcome = resolveAndRegisterSingleFile(
                            file = file,
                            downloadPageUrl = downloadPageUrl,
                            sourceUrlForCatalog = directMatch.sourceUrl,
                            fallbackTitle = directMatch.title,
                            fallbackFileName = directMatch.fileName,
                            gameName = resolveItemSafeGameName(directMatch),
                            region = blockRegion,
                            versionLabel = blockTitle,
                            mochaCache = mochaPrecheckCache
                        )
                    ) {
                        is SingleUpdateOutcome.Registered -> {
                            remainingItems.remove(directMatch)
                            blockRemaining.remove(directMatch)
                            progress = progress.copy(capturedPkgs = progress.capturedPkgs + 1)
                            log("[Atualizador] ATUALIZADO ${directMatch.title}: ${outcome.result.message}")
                        }
                        is SingleUpdateOutcome.NonPkgSkipped -> {
                            log("[Atualizador] Ignorado (não é PKG): ${outcome.name}")
                            remainingItems.remove(directMatch)
                            blockRemaining.remove(directMatch)
                            progress = progress.copy(skippedItems = progress.skippedItems + 1)
                        }
                        is SingleUpdateOutcome.RateLimited -> {
                            progress = recordFailure(
                                progress,
                                FailureCategory.TEMPORARY_BLOCK,
                                "RATE_LIMIT",
                                "[Atualizador] Limite em ${directMatch.title}: ${outcome.reason}"
                            )
                        }
                        is SingleUpdateOutcome.Failed -> {
                            progress = recordFailure(
                                progress,
                                outcome.category,
                                outcome.reasonCode,
                                outcome.detail
                            )
                        }
                    }
                    onProgress(progress)
                }
            }

            val trulyUnmatched = remainingItems.filter { it.catalogIndex !in attemptedOrHandledIndices }
            if (trulyUnmatched.isNotEmpty()) {
                for (unmatched in trulyUnmatched) {
                    progress = recordFailure(
                        progress,
                        FailureCategory.REAL,
                        "ORIGEM_NAO_CORRESPONDIDA",
                        "[Atualizador] Não foi possível atualizar ${unmatched.title} " +
                            "(type=${unmatched.type}, cat=${unmatched.category}, id=${unmatched.contentId}, " +
                            "regiao=${unmatched.resolvedRegion()}, ver=${unmatched.version}) via $originUrl."
                    )
                }
                onProgress(progress)
            }
            progress = progress.copy(processedGames = progress.processedGames + groupItems.size)
            onProgress(progress)
        }

        if (progress.capturedPkgs > 0 && AdminSecurityStore.isWorkerConfigured(appContext)) {
            progress = progress.copy(currentStageLabel = "Sincronizando Worker Cloudflare...")
            onProgress(progress)
            log("[Atualizador] Publicando catálogo atualizado no Cloudflare Worker...")
            val syncRes = WorkerAdminClient.publishCatalogAndPurge(
                appContext,
                catalogManager.getAll(),
                catalogManager
            )
            log("[Atualizador] Worker: ${syncRes.message}")
        }

        val summary = "Atualização: ${progress.capturedPkgs} atualizado(s), ${progress.skippedItems} pulado(s), ${progress.failedItems} falha(s)"
        log("[Atualizador] Concluído | $summary")
        AgentPreferences.saveRun(appContext, summary)
        progress
    }

    private fun recordFailure(
        progress: FormiguinhaProgress,
        category: FailureCategory,
        reasonCode: String,
        detail: String
    ): FormiguinhaProgress {
        log("[${category.logTag} | $reasonCode] $detail")
        return when (category) {
            FailureCategory.INEVITABLE -> progress.copy(
                failedItems = progress.failedItems + 1,
                inevitableFailures = progress.inevitableFailures + 1
            )
            FailureCategory.TEMPORARY_BLOCK -> progress.copy(
                failedItems = progress.failedItems + 1,
                temporaryBlockFailures = progress.temporaryBlockFailures + 1
            )
            FailureCategory.REAL -> progress.copy(
                failedItems = progress.failedItems + 1,
                realFailures = progress.realFailures + 1
            )
        }
    }

    private fun pickMoreActionableFailure(
        current: SingleCaptureAttempt.Failed?,
        candidate: SingleCaptureAttempt.Failed
    ): SingleCaptureAttempt.Failed {
        if (current == null) return candidate
        return if (candidate.category.priority >= current.category.priority) candidate else current
    }

    private fun classifyUnavailableFailure(hostName: String, reason: String): SingleCaptureAttempt.Failed {
        val lower = reason.lowercase()
        return when {
            lower.contains("referer") -> SingleCaptureAttempt.Failed(
                FailureCategory.REAL,
                "REFERER_BLOQUEADO",
                "[$hostName] $reason"
            )
            lower.contains("captcha") ||
                lower.contains("turnstile") ||
                lower.contains("verify") ||
                lower.contains("tick the box") -> SingleCaptureAttempt.Failed(
                FailureCategory.TEMPORARY_BLOCK,
                "CAPTCHA_EXIGIDO",
                "[$hostName] $reason"
            )
            else -> SingleCaptureAttempt.Failed(
                FailureCategory.INEVITABLE,
                "LINK_MORTO",
                "[$hostName] $reason"
            )
        }
    }

    private fun classifyTimeoutFailureFromDiag(
        hostName: String,
        diagJson: String,
        turnstileOpened: Boolean = false
    ): SingleCaptureAttempt.Failed {
        val obj = runCatching { JSONObject(diagJson) }.getOrNull()
        val snippet = obj?.optString("snippet", "").orEmpty()
        val alertText = obj?.optString("alertText", "").orEmpty()
        val hasTurnstile = obj?.optBoolean("hasTurnstile", false) == true
        val combined = "$snippet $alertText $diagJson".lowercase()

        return when {
            combined.contains("slow down a little") ||
                combined.contains("too many download links") -> SingleCaptureAttempt.Failed(
                FailureCategory.TEMPORARY_BLOCK,
                "RATE_LIMIT",
                "[$hostName] Limite de requisições atingido."
            )
            combined.contains("isn’t available") ||
                combined.contains("isn't available") ||
                combined.contains("file not found") ||
                combined.contains("was deleted") ||
                combined.contains("has been deleted") ||
                combined.contains("has been removed") ||
                combined.contains("share not found") ||
                combined.contains("no files") ||
                combined.contains("404") ||
                combined.contains("410") -> SingleCaptureAttempt.Failed(
                FailureCategory.INEVITABLE,
                "LINK_MORTO",
                "[$hostName] Arquivo indisponível ou removido."
            )
            hostName.equals("Akirabox", ignoreCase = true) &&
                snippet.lowercase().contains("loading page") -> SingleCaptureAttempt.Failed(
                FailureCategory.REAL,
                "SPA_TRAVADO",
                "[$hostName] Página travada em 'Loading page…'."
            )
            hasTurnstile ||
                turnstileOpened ||
                combined.contains("tick the box above first") ||
                combined.contains("protected by cloudflare turnstile") -> SingleCaptureAttempt.Failed(
                FailureCategory.TEMPORARY_BLOCK,
                "CAPTCHA_EXIGIDO",
                "[$hostName] Verificação humana/Turnstile não liberada a tempo."
            )
            else -> SingleCaptureAttempt.Failed(
                FailureCategory.REAL,
                "INTERACAO_BOTAO",
                "[$hostName] Timeout aguardando disparo do .pkg após carregamento."
            )
        }
    }

    private suspend fun processGamePost(
        post: CategoryPost,
        skipAlreadyCataloged: Boolean,
        initialProgress: FormiguinhaProgress
    ): FormiguinhaProgress {
        var progress = initialProgress
        log("Abrindo post: ${post.postUrl}")
        var postHtml = fetchHtmlWithRetry(post.postUrl)
        if (postHtml.isNullOrBlank()) {
            postHtml = fetchRenderedHtmlInWebView(post.postUrl)
        }
        if (postHtml.isNullOrBlank()) {
            return recordFailure(
                progress,
                FailureCategory.REAL,
                "REDE_POST",
                "Falha ao abrir post ${post.postUrl}. Pulando jogo."
            )
        }

        var extractedDownloadPageUrl = extractDownloadPageUrl(postHtml, post.postUrl)
        var directEntries = if (extractedDownloadPageUrl.isNullOrBlank()) {
            extractDirectPostHostEntries(postHtml, post.postUrl)
        } else {
            emptyList()
        }
        if (extractedDownloadPageUrl.isNullOrBlank() && directEntries.isEmpty()) {
            val renderedPostHtml = fetchRenderedHtmlInWebView(post.postUrl)
            if (!renderedPostHtml.isNullOrBlank()) {
                postHtml = renderedPostHtml
                extractedDownloadPageUrl = extractDownloadPageUrl(postHtml, post.postUrl)
                if (extractedDownloadPageUrl.isNullOrBlank()) {
                    directEntries = extractDirectPostHostEntries(postHtml, post.postUrl)
                }
            }
        }
        val downloadPageUrl: String
        val allVersions: List<VersionBlock>

        if (!extractedDownloadPageUrl.isNullOrBlank()) {
            downloadPageUrl = extractedDownloadPageUrl
            log("Inspecionando página de links: $downloadPageUrl")
            var dllHtml = if (isSameSuperPsxUrl(downloadPageUrl, post.postUrl)) {
                postHtml
            } else {
                fetchHtmlWithRetry(downloadPageUrl, referer = post.postUrl)
                    ?: fetchRenderedHtmlInWebView(downloadPageUrl)
            }
            if (dllHtml.isNullOrBlank()) {
                return recordFailure(
                    progress,
                    FailureCategory.REAL,
                    "REDE_PAGINA_LINKS",
                    "Falha ao carregar página de links $downloadPageUrl. Pulando."
                )
            }

            var parsedVersions = pickAllVersionsWithSupportedHosters(dllHtml)
            if (parsedVersions.isEmpty() && !isSameSuperPsxUrl(downloadPageUrl, post.postUrl)) {
                val renderedDll = fetchRenderedHtmlInWebView(downloadPageUrl)
                if (!renderedDll.isNullOrBlank()) {
                    dllHtml = renderedDll
                    parsedVersions = pickAllVersionsWithSupportedHosters(dllHtml)
                }
            }
            allVersions = parsedVersions.ifEmpty {
                extractDirectPostHostEntries(postHtml, post.postUrl)
                    .takeIf { it.isNotEmpty() }
                    ?.let { listOf(VersionBlock("Post Direto", RegionRank.OTHER, it)) }
                    ?: emptyList()
            }
            if (allVersions.isEmpty()) {
                log("[FALHA-INEVITÁVEL | SEM_FONTE_SUPORTADA] Nenhuma versão com Filekeeper, Akirabox, VikingFile ou Mocha em ${post.title} | ${summarizePostLinksForDiag(dllHtml, downloadPageUrl)}. Pulando.")
                return progress.copy(skippedItems = progress.skippedItems + 1)
            }
        } else {
            if (directEntries.isEmpty()) {
                log("[INFO | SEM_FONTE_SUPORTADA] Post sem link /dll- ou servidor suportado (${post.title}) | ${summarizePostLinksForDiag(postHtml, post.postUrl)}. Pulando.")
                return progress.copy(skippedItems = progress.skippedItems + 1)
            }
            downloadPageUrl = post.postUrl
            allVersions = listOf(VersionBlock("Post Direto", RegionRank.OTHER, directEntries))
            log("Links diretos detectados no corpo do post (sem /dll-): ${post.title} | Origem: $downloadPageUrl")
        }

        val captureAllRegions = AgentPreferences.isCaptureAllRegions(appContext)
        val targetVersions = if (captureAllRegions) {
            allVersions
        } else {
            val (kept, skippedRegion) = allVersions.partition {
                it.regionRank != RegionRank.JPN && it.regionRank != RegionRank.ASIA
            }
            if (skippedRegion.isNotEmpty()) {
                log(
                    "Versões asiáticas/japonesas ignoradas por filtro regional: " +
                        skippedRegion.joinToString(", ") { it.title }
                )
                progress = progress.copy(skippedItems = progress.skippedItems + skippedRegion.size)
                onProgress(progress)
            }
            kept
        }

        if (targetVersions.isEmpty()) {
            log("Nenhuma versão elegível após filtro de região em ${post.title}. Pulando.")
            return progress
        }

        val postDoc = Jsoup.parse(postHtml, post.postUrl)
        val h1Candidate = postDoc.selectFirst("h1.entry-title, h1")?.text()?.trim().orEmpty()
        val cleanGameName = CatalogMetadataHelper.cleanGameName(post.title)
            .takeUnless { CatalogMetadataHelper.isGenericGameName(it) }
            ?: CatalogMetadataHelper.cleanGameName(h1Candidate)
                .takeUnless { CatalogMetadataHelper.isGenericGameName(it) }
            ?: ""
        log("Versões detectadas (${targetVersions.size}) para '${cleanGameName.ifBlank { post.title }}': ${targetVersions.joinToString(" | ") { "${it.regionTag}: ${it.title}" }}")
        val ptBrCapturedExtraKeys = HashSet<String>()

        for ((verIdx, selectedVersion) in targetVersions.withIndex()) {
            currentCoroutineContext().ensureActive()
            val versionRegion = selectedVersion.regionTag
            val versionCusa = selectedVersion.cusa
            val versionLabel = selectedVersion.title
            val versionLangScope = versionCusa.ifBlank { versionRegion }
            log("Versão (${verIdx + 1}/${targetVersions.size}) [$versionRegion]: $versionLabel | Origem: $downloadPageUrl")

            val supportedFiles = selectedVersion.files.filter { it.hasSupportedHoster() }
            val (skippedByLang, allowedFiles) = supportedFiles.partition {
                it.kind != FileKind.GAME && shouldSkipExtraByLanguage(it.name, it.note)
            }
            if (skippedByLang.isNotEmpty()) {
                log(
                    "Ignorados por filtro de idioma/região (preferência PT-BR/PT/EN-US): " +
                        skippedByLang.joinToString(", ") { it.name }
                )
                progress = progress.copy(skippedItems = progress.skippedItems + skippedByLang.size)
                onProgress(progress)
            }

            val orderedFiles = allowedFiles.sortedWith(
                compareBy<DownloadFileEntry> { it.kind.priority }
                    .thenBy { extraLanguagePreferenceWeight(it.name, it.note) }
                    .thenBy { it.name.lowercase() }
            )

            if (orderedFiles.isEmpty()) {
                log("Nenhum arquivo elegível com Filekeeper/Akirabox/VikingFile/Mocha na versão ${selectedVersion.title}. Pulando versão.")
                progress = progress.copy(skippedItems = progress.skippedItems + 1)
                onProgress(progress)
                continue
            }

            log(
                "Ordem de captura [$versionRegion] (${orderedFiles.size}): " +
                    orderedFiles.joinToString(" -> ") { "${it.kind.label}: ${it.name}" }
            )

            val baseAlreadyCatalogedForVersion = hasVersionBaseGameInCatalog(
                postTitle = post.title,
                originUrl = downloadPageUrl,
                versionCusa = versionCusa,
                versionRegion = versionRegion
            )
            if (orderedFiles.none { it.kind == FileKind.GAME } && !baseAlreadyCatalogedForVersion) {
                val hadUnsupportedGame = selectedVersion.files.any { it.kind == FileKind.GAME }
                val reason = if (hadUnsupportedGame) {
                    "Game Base sem servidor suportado na versão [$versionRegion] (${selectedVersion.title})"
                } else {
                    "Versão [$versionRegion] (${selectedVersion.title}) sem Game Base disponível nem catalogado"
                }
                log("$reason; pulando ${orderedFiles.size} Update/DLC(s) órfão(s).")
                progress = progress.copy(skippedItems = progress.skippedItems + orderedFiles.size)
                onProgress(progress)
                continue
            }

            val kindCounts = orderedFiles.groupingBy { it.kind }.eachCount()
            var baseFailed = false
            var baseSucceeded = baseAlreadyCatalogedForVersion

            for (file in orderedFiles) {
                currentCoroutineContext().ensureActive()

                if (file.kind != FileKind.GAME && baseFailed && !baseSucceeded) {
                    log("Base falhou na versão [$versionRegion] (${selectedVersion.title}); pulando ${file.kind.label} (${file.name}).")
                    progress = progress.copy(skippedItems = progress.skippedItems + 1)
                    onProgress(progress)
                    continue
                }

                if (shouldSkipEnUsAfterPtBr(file.kind, file.name, file.note, ptBrCapturedExtraKeys, versionLangScope)) {
                    log("Pulando [$versionRegion | ${file.kind.label}] ${file.name} (versão PT-BR equivalente já capturada/catalogada).")
                    progress = progress.copy(skippedItems = progress.skippedItems + 1)
                    onProgress(progress)
                    continue
                }

                val sameKindCount = kindCounts[file.kind] ?: 1
                if (skipAlreadyCataloged && isFileAlreadyCataloged(
                        postTitle = post.title,
                        originUrl = downloadPageUrl,
                        file = file,
                        sameKindCount = sameKindCount,
                        versionCusa = versionCusa,
                        versionRegion = versionRegion,
                        versionLabel = versionLabel,
                        allBlockFiles = orderedFiles
                    )
                ) {
                    log("Já catalogado [$versionRegion]: ${file.name}. Pulando.")
                    if (file.kind == FileKind.GAME) baseSucceeded = true
                    if (file.kind != FileKind.GAME && extraLanguagePreferenceWeight(file.name, file.note) == 0) {
                        ptBrCapturedExtraKeys.add("$versionLangScope:${file.kind.name}")
                    }
                    progress = progress.copy(skippedItems = progress.skippedItems + 1)
                    onProgress(progress)
                    continue
                }

                progress = progress.copy(currentStageLabel = "[$versionRegion] ${file.kind.label}: ${file.name}")
                onProgress(progress)
                log("Processando [$versionRegion | ${file.kind.label}] ${file.name}...")

                var registeredOutcome: SingleUpdateOutcome.Registered? = null
                var skippedNonPkgAllHosters = false
                var skippedLanguageAllHosters = false
                var mochaSkippedByCooldown = false
                var handledViaFolder = false
                var bestFailure: SingleCaptureAttempt.Failed? = null

                for (hoster in file.preferredHosters()) {
                    currentCoroutineContext().ensureActive()

                    if (hoster.hostName == "Filekeeper") {
                        when (val fkCheck = FilekeeperResolver.inspectShare(hoster.url, downloadPageUrl)) {
                            is FilekeeperResolver.PrecheckResult.Unavailable -> {
                                log("[Filekeeper] Indisponível (${fkCheck.reason}) para ${file.name}. Pulando Filekeeper.")
                                bestFailure = pickMoreActionableFailure(
                                    bestFailure,
                                    classifyUnavailableFailure("Filekeeper", fkCheck.reason)
                                )
                                continue
                            }
                            is FilekeeperResolver.PrecheckResult.SingleFile -> {
                                if (!fkCheck.isPkg) {
                                    log("[Filekeeper] Bypass rápido: '${fkCheck.fileName}' não é .pkg. Ignorando.")
                                    skippedNonPkgAllHosters = true
                                    continue
                                }
                                if (file.kind != FileKind.GAME && shouldSkipExtraByLanguage(fkCheck.fileName, "")) {
                                    log("[Filekeeper] Ignorado por filtro de idioma/região: '${fkCheck.fileName}'.")
                                    skippedLanguageAllHosters = true
                                    continue
                                }
                            }
                            is FilekeeperResolver.PrecheckResult.Folder -> {
                                log(
                                    "[Filekeeper] Pasta detectada: '${fkCheck.folderTitle}' " +
                                        "(${fkCheck.totalFiles} arquivo(s), ${fkCheck.pkgEntries.size} PKG(s), " +
                                        "${fkCheck.skippedNonPkgCount} não-PKG ignorado(s))."
                                )
                                if (fkCheck.skippedNonPkgCount > 0) {
                                    progress = progress.copy(skippedItems = progress.skippedItems + fkCheck.skippedNonPkgCount)
                                    onProgress(progress)
                                }

                                val (fkLangSkipped, fkAllowedPkgs) = fkCheck.pkgEntries.partition {
                                    shouldSkipFolderExtraByLanguage(file.kind, it.fileName)
                                }
                                if (fkLangSkipped.isNotEmpty()) {
                                    log("[Filekeeper-Pasta] ${fkLangSkipped.size} PKG(s) ignorado(s) por filtro de idioma/região.")
                                    progress = progress.copy(skippedItems = progress.skippedItems + fkLangSkipped.size)
                                    onProgress(progress)
                                }

                                val sortedPkgs = fkAllowedPkgs.sortedWith(
                                    compareBy<FilekeeperResolver.FolderFileEntry> {
                                        classifyFileKind(it.fileName, "").priority
                                    }.thenBy {
                                        extraLanguagePreferenceWeight(it.fileName, "")
                                    }.thenBy { it.fileName.lowercase() }
                                )
                                val pendingEntries = if (skipAlreadyCataloged) {
                                    sortedPkgs.filter { entry ->
                                        val already = isFilekeeperFolderEntryAlreadyCataloged(post.title, downloadPageUrl, entry, versionCusa)
                                        if (already) {
                                            val entryKind = classifyFileKind(entry.fileName, "")
                                            if (entryKind != FileKind.GAME && extraLanguagePreferenceWeight(entry.fileName, "") == 0) {
                                                ptBrCapturedExtraKeys.add("$versionLangScope:${entryKind.name}")
                                            }
                                            log("[Filekeeper-Pasta] Já catalogado: ${entry.fileName}. Pulando.")
                                            progress = progress.copy(skippedItems = progress.skippedItems + 1)
                                            onProgress(progress)
                                        }
                                        !already
                                    }
                                } else {
                                    sortedPkgs
                                }

                                if (sortedPkgs.isEmpty()) {
                                    if (fkLangSkipped.isNotEmpty()) {
                                        handledViaFolder = true
                                        break
                                    }
                                    log("[Filekeeper] Pasta '${fkCheck.folderTitle}' não possui nenhum .pkg. Ignorando.")
                                    bestFailure = pickMoreActionableFailure(
                                        bestFailure,
                                        SingleCaptureAttempt.Failed(
                                            FailureCategory.INEVITABLE,
                                            "NAO_PKG",
                                            "[Filekeeper] Pasta '${fkCheck.folderTitle}' sem arquivos .pkg."
                                        )
                                    )
                                    continue
                                }

                                handledViaFolder = true
                                val fkHasGameInSorted = sortedPkgs.any { classifyFileKind(it.fileName, "") == FileKind.GAME }
                                var fkFolderBaseOk = baseSucceeded ||
                                    hasVersionBaseGameInCatalog(post.title, downloadPageUrl, versionCusa, versionRegion) ||
                                    sortedPkgs.any { entry ->
                                        classifyFileKind(entry.fileName, "") == FileKind.GAME && entry !in pendingEntries
                                    }

                                if (!fkFolderBaseOk && !fkHasGameInSorted) {
                                    log("[Filekeeper-Pasta] Pasta '${fkCheck.folderTitle}' sem PKG de Game Base (ex.: base em .rar) e sem base catalogada; pulando ${pendingEntries.size} extra(s).")
                                    progress = progress.copy(skippedItems = progress.skippedItems + pendingEntries.size)
                                    onProgress(progress)
                                    if (file.kind == FileKind.GAME) baseFailed = true
                                    break
                                }

                                if (pendingEntries.isEmpty()) {
                                    log("Todos os PKGs da pasta Filekeeper '${fkCheck.folderTitle}' já estão catalogados.")
                                    if (file.kind == FileKind.GAME && fkFolderBaseOk) baseSucceeded = true
                                    break
                                }

                                for ((entryIdx, entry) in pendingEntries.withIndex()) {
                                    currentCoroutineContext().ensureActive()
                                    val entryKind = classifyFileKind(entry.fileName, "")
                                    if (entryKind != FileKind.GAME && !fkFolderBaseOk) {
                                        log("[Filekeeper-Pasta] Game Base da pasta falhou ou não foi capturado; abortando extras órfãos (${entry.fileName}).")
                                        val remainingSkip = pendingEntries.size - entryIdx
                                        if (remainingSkip > 0) {
                                            progress = progress.copy(skippedItems = progress.skippedItems + remainingSkip)
                                            onProgress(progress)
                                        }
                                        break
                                    }
                                    if (shouldSkipEnUsAfterPtBr(entryKind, entry.fileName, "", ptBrCapturedExtraKeys, versionLangScope)) {
                                        log("[Filekeeper-Pasta] Pulando ${entry.fileName} (versão PT-BR equivalente já capturada/catalogada).")
                                        progress = progress.copy(skippedItems = progress.skippedItems + 1)
                                        onProgress(progress)
                                        continue
                                    }
                                    progress = progress.copy(
                                        currentStageLabel = "Filekeeper (${entryIdx + 1}/${pendingEntries.size}): ${entry.fileName}"
                                    )
                                    onProgress(progress)
                                    log("[Filekeeper-Pasta] (${entryIdx + 1}/${pendingEntries.size}) Resolvendo ${entry.fileName}...")

                                    when (val attempt = resolveFilekeeperLink(entry.url, hoster.url)) {
                                        is SingleCaptureAttempt.Success -> {
                                            val entryDl = attempt.download
                                            val reg = withContext(Dispatchers.IO) {
                                                runCatching {
                                                    catalogManager.registerOrUpdateCaptured(
                                                        sourceUrl = downloadPageUrl,
                                                        directUrl = entryDl.directUrl,
                                                        fileName = entryDl.fileName.ifBlank { entry.fileName },
                                                        gameName = cleanGameName,
                                                        region = versionRegion,
                                                        versionLabel = versionLabel
                                                    )
                                                }.getOrNull()
                                            }
                                            if (reg?.success == true) {
                                                if (entryKind == FileKind.GAME || reg.item?.type.equals("GAME", ignoreCase = true)) {
                                                    fkFolderBaseOk = true
                                                }
                                                if (entryKind != FileKind.GAME &&
                                                    (extraLanguagePreferenceWeight(entry.fileName, "") == 0 ||
                                                        extraLanguagePreferenceWeight(entryDl.fileName, "") == 0)
                                                ) {
                                                    ptBrCapturedExtraKeys.add("$versionLangScope:${entryKind.name}")
                                                }
                                                progress = progress.copy(capturedPkgs = progress.capturedPkgs + 1)
                                                log("SUCESSO [$versionRegion | ${file.kind.label}] ${entryDl.fileName}: ${reg.message}")
                                            } else {
                                                progress = recordFailure(
                                                    progress,
                                                    FailureCategory.REAL,
                                                    "PKG_REDE_OU_SFO",
                                                    "Falha ao registrar [${file.kind.label}] ${entryDl.fileName}: " +
                                                        (reg?.message ?: "erro desconhecido")
                                                )
                                            }
                                        }
                                        is SingleCaptureAttempt.NonPkgSkipped -> {
                                            log("[Filekeeper-Pasta] Ignorado (não é PKG): ${attempt.name}")
                                            progress = progress.copy(skippedItems = progress.skippedItems + 1)
                                        }
                                        is SingleCaptureAttempt.RateLimited -> {
                                            progress = recordFailure(
                                                progress,
                                                FailureCategory.TEMPORARY_BLOCK,
                                                "RATE_LIMIT",
                                                "[Filekeeper-Pasta] Limite de taxa em ${entry.fileName}: ${attempt.reason}"
                                            )
                                        }
                                        is SingleCaptureAttempt.Failed -> {
                                            progress = recordFailure(
                                                progress,
                                                attempt.category,
                                                attempt.reasonCode,
                                                attempt.detail.ifBlank { "[Filekeeper-Pasta] Falha ao capturar ${entry.fileName}" }
                                            )
                                        }
                                    }
                                    onProgress(progress)
                                }

                                if (file.kind == FileKind.GAME) {
                                    if (fkFolderBaseOk) baseSucceeded = true else baseFailed = true
                                }
                                break
                            }
                            null -> Unit
                        }

                        log("Resolvendo Filekeeper (${hoster.url}) com origem=$downloadPageUrl...")
                        when (val attempt = resolveFilekeeperLink(hoster.url, downloadPageUrl)) {
                            is SingleCaptureAttempt.Success -> {
                                val reg = withContext(Dispatchers.IO) {
                                    runCatching {
                                        catalogManager.registerOrUpdateCaptured(
                                            sourceUrl = downloadPageUrl,
                                            directUrl = attempt.download.directUrl,
                                            fileName = attempt.download.fileName,
                                            gameName = cleanGameName,
                                            region = versionRegion,
                                            versionLabel = versionLabel
                                        )
                                    }.getOrNull()
                                }
                                if (reg?.success == true) {
                                    registeredOutcome = SingleUpdateOutcome.Registered(attempt.download, reg)
                                    skippedNonPkgAllHosters = false
                                    break
                                } else {
                                    val msg = reg?.message ?: "erro desconhecido"
                                    log("[Filekeeper] Falha na leitura PKG/SFO ($msg); tentando próximo servidor...")
                                    bestFailure = pickMoreActionableFailure(
                                        bestFailure,
                                        SingleCaptureAttempt.Failed(FailureCategory.REAL, "PKG_REDE_OU_SFO", "[Filekeeper] $msg")
                                    )
                                }
                            }
                            is SingleCaptureAttempt.NonPkgSkipped -> {
                                log("[Filekeeper] Bypass rápido (não é PKG): ${attempt.name}")
                                skippedNonPkgAllHosters = true
                            }
                            is SingleCaptureAttempt.RateLimited -> {
                                log("[Filekeeper] Limite de taxa detectado (${attempt.reason}).")
                                bestFailure = pickMoreActionableFailure(
                                    bestFailure,
                                    SingleCaptureAttempt.Failed(
                                        FailureCategory.TEMPORARY_BLOCK,
                                        "RATE_LIMIT",
                                        "[Filekeeper] ${attempt.reason}"
                                    )
                                )
                            }
                            is SingleCaptureAttempt.Failed -> {
                                bestFailure = pickMoreActionableFailure(bestFailure, attempt)
                            }
                        }
                    } else if (hoster.hostName == "Mocha") {
                        val cooldownMin = checkMochaCooldownRemainingMinutes()
                        if (cooldownMin > 0L) {
                            val rem = cooldownMin.coerceAtLeast(1L)
                            log("[Mocha] Pausa estratégica ativa (${rem}min restantes). Pulando Mocha para ${file.name}.")
                            mochaSkippedByCooldown = true
                            continue
                        }

                        val mochaPrecheck = inspectMochaShare(hoster.url, downloadPageUrl)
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
                                val (mochaLangSkipped, mochaAllowedEntries) = mochaPrecheck.pkgEntries.partition {
                                    shouldSkipFolderExtraByLanguage(file.kind, it.fileName)
                                }
                                if (mochaLangSkipped.isNotEmpty()) {
                                    log("[Mocha-Pasta] ${mochaLangSkipped.size} PKG(s) ignorado(s) por filtro de idioma/região.")
                                    progress = progress.copy(skippedItems = progress.skippedItems + mochaLangSkipped.size)
                                    onProgress(progress)
                                }
                                if (mochaAllowedEntries.isEmpty()) {
                                    handledViaFolder = true
                                    break
                                }
                                val sortedMochaEntries = mochaAllowedEntries.sortedWith(
                                    compareBy<MochaFolderEntry> {
                                        classifyFileKind(it.fileName, "").priority
                                    }.thenBy {
                                        extraLanguagePreferenceWeight(it.fileName, "")
                                    }.thenBy { it.fileName.lowercase() }
                                )
                                val pendingEntries = if (skipAlreadyCataloged) {
                                    sortedMochaEntries.filter { entry ->
                                        val already = isFolderEntryAlreadyCataloged(post.title, downloadPageUrl, entry, versionCusa)
                                        if (already) {
                                            val entryKind = classifyFileKind(entry.fileName, "")
                                            if (entryKind != FileKind.GAME && extraLanguagePreferenceWeight(entry.fileName, "") == 0) {
                                                ptBrCapturedExtraKeys.add("$versionLangScope:${entryKind.name}")
                                            }
                                            log("Já catalogado na pasta: ${entry.fileName}. Pulando.")
                                            progress = progress.copy(skippedItems = progress.skippedItems + 1)
                                            onProgress(progress)
                                        }
                                        !already
                                    }
                                } else {
                                    sortedMochaEntries
                                }

                                handledViaFolder = true
                                val mochaHasGameInSorted = sortedMochaEntries.any { classifyFileKind(it.fileName, "") == FileKind.GAME }
                                var mochaFolderBaseOk = baseSucceeded ||
                                    hasVersionBaseGameInCatalog(post.title, downloadPageUrl, versionCusa, versionRegion) ||
                                    sortedMochaEntries.any { entry ->
                                        classifyFileKind(entry.fileName, "") == FileKind.GAME && entry !in pendingEntries
                                    }

                                if (!mochaFolderBaseOk && !mochaHasGameInSorted) {
                                    log("[Mocha-Pasta] Pasta '${mochaPrecheck.folderName}' sem PKG de Game Base (ex.: base em .rar) e sem base catalogada; pulando ${pendingEntries.size} extra(s).")
                                    progress = progress.copy(skippedItems = progress.skippedItems + pendingEntries.size)
                                    onProgress(progress)
                                    if (file.kind == FileKind.GAME) baseFailed = true
                                    break
                                }

                                if (pendingEntries.isEmpty()) {
                                    log("Todos os PKGs da pasta '${mochaPrecheck.folderName}' já estão catalogados.")
                                    if (file.kind == FileKind.GAME && mochaFolderBaseOk) baseSucceeded = true
                                    break
                                }

                                progress = resolveMochaFolderInWebView(
                                    mochaUrl = mochaPrecheck.resolvedUrl,
                                    originUrl = downloadPageUrl,
                                    file = file,
                                    allPkgEntries = sortedMochaEntries,
                                    pendingEntries = pendingEntries,
                                    initialProgress = progress,
                                    shouldSkipEntry = { entry ->
                                        val entryKind = classifyFileKind(entry.fileName, "")
                                        (entryKind != FileKind.GAME && !mochaFolderBaseOk) ||
                                            shouldSkipEnUsAfterPtBr(
                                                kind = entryKind,
                                                name = entry.fileName,
                                                ptBrCapturedKeys = ptBrCapturedExtraKeys,
                                                scopeKey = versionLangScope
                                            )
                                    }
                                ) { entry, folderCaptured ->
                                    val regResult = withContext(Dispatchers.IO) {
                                        runCatching {
                                            catalogManager.registerOrUpdateCaptured(
                                                sourceUrl = downloadPageUrl,
                                                directUrl = folderCaptured.directUrl,
                                                fileName = folderCaptured.fileName,
                                                gameName = cleanGameName,
                                                region = versionRegion,
                                                versionLabel = versionLabel
                                            )
                                        }.getOrNull()
                                    }
                                    if (regResult?.success == true) {
                                        val entryKind = classifyFileKind(entry.fileName, "")
                                        if (entryKind == FileKind.GAME || regResult.item?.type.equals("GAME", ignoreCase = true)) {
                                            mochaFolderBaseOk = true
                                        }
                                        if (entryKind != FileKind.GAME &&
                                            (extraLanguagePreferenceWeight(entry.fileName, "") == 0 ||
                                                extraLanguagePreferenceWeight(folderCaptured.fileName, "") == 0)
                                        ) {
                                            ptBrCapturedExtraKeys.add("$versionLangScope:${entryKind.name}")
                                        }
                                        log("SUCESSO [$versionRegion | ${file.kind.label}] ${folderCaptured.fileName}: ${regResult.message}")
                                        true
                                    } else {
                                        log(
                                            "Falha ao registrar [${file.kind.label}] ${folderCaptured.fileName}: " +
                                                (regResult?.message ?: "erro desconhecido")
                                        )
                                        false
                                    }
                                }

                                if (file.kind == FileKind.GAME) {
                                    if (mochaFolderBaseOk) baseSucceeded = true else baseFailed = true
                                }
                                break
                            } else {
                                log("[Mocha] Pasta '${mochaPrecheck.folderName}' não possui nenhum .pkg. Ignorando.")
                                bestFailure = pickMoreActionableFailure(
                                    bestFailure,
                                    SingleCaptureAttempt.Failed(
                                        FailureCategory.INEVITABLE,
                                        "NAO_PKG",
                                        "[Mocha] Pasta '${mochaPrecheck.folderName}' sem arquivos .pkg."
                                    )
                                )
                                continue
                            }
                        } else if (mochaPrecheck != null) {
                            when (mochaPrecheck) {
                                is MochaPrecheck.RateLimited -> {
                                    log("[Mocha] Limite de taxa (${mochaPrecheck.reason}) para ${file.name}. Pulando Mocha.")
                                    bestFailure = pickMoreActionableFailure(
                                        bestFailure,
                                        SingleCaptureAttempt.Failed(
                                            FailureCategory.TEMPORARY_BLOCK,
                                            "RATE_LIMIT",
                                            "[Mocha] ${mochaPrecheck.reason}"
                                        )
                                    )
                                    continue
                                }
                                is MochaPrecheck.Unavailable -> {
                                    log("[Mocha] Indisponível (${mochaPrecheck.reason}) para ${file.name}. Pulando Mocha.")
                                    bestFailure = pickMoreActionableFailure(
                                        bestFailure,
                                        classifyUnavailableFailure("Mocha", mochaPrecheck.reason)
                                    )
                                    continue
                                }
                                is MochaPrecheck.SingleFile -> {
                                    if (!mochaPrecheck.isPkg) {
                                        log("[Mocha] Bypass rápido: '${mochaPrecheck.fileName}' não é .pkg. Ignorando.")
                                        skippedNonPkgAllHosters = true
                                        continue
                                    }
                                    if (file.kind != FileKind.GAME && shouldSkipExtraByLanguage(mochaPrecheck.fileName, "")) {
                                        log("[Mocha] Ignorado por filtro de idioma/região: '${mochaPrecheck.fileName}'.")
                                        skippedLanguageAllHosters = true
                                        continue
                                    }
                                }
                                is MochaPrecheck.Folder -> Unit
                            }
                        }

                        val targetMochaUrl = (mochaPrecheck as? MochaPrecheck.SingleFile)?.resolvedUrl ?: hoster.url
                        log("Resolvendo ${hoster.hostName} ($targetMochaUrl) com origem=$downloadPageUrl...")
                        when (val attempt = resolveHosterInWebView(hoster.hostName, targetMochaUrl, downloadPageUrl)) {
                            is SingleCaptureAttempt.Success -> {
                                val reg = withContext(Dispatchers.IO) {
                                    runCatching {
                                        catalogManager.registerOrUpdateCaptured(
                                            sourceUrl = downloadPageUrl,
                                            directUrl = attempt.download.directUrl,
                                            fileName = attempt.download.fileName,
                                            gameName = cleanGameName,
                                            region = versionRegion,
                                            versionLabel = versionLabel
                                        )
                                    }.getOrNull()
                                }
                                if (reg?.success == true) {
                                    registeredOutcome = SingleUpdateOutcome.Registered(attempt.download, reg)
                                    skippedNonPkgAllHosters = false
                                    break
                                } else {
                                    val msg = reg?.message ?: "erro desconhecido"
                                    log("[Mocha] Falha na leitura PKG/SFO ($msg); tentando próximo servidor...")
                                    bestFailure = pickMoreActionableFailure(
                                        bestFailure,
                                        SingleCaptureAttempt.Failed(FailureCategory.REAL, "PKG_REDE_OU_SFO", "[Mocha] $msg")
                                    )
                                }
                            }
                            is SingleCaptureAttempt.NonPkgSkipped -> {
                                log("[${hoster.hostName}] Bypass rápido (não é PKG): ${attempt.name}")
                                skippedNonPkgAllHosters = true
                            }
                            is SingleCaptureAttempt.RateLimited -> {
                                activateMochaCooldown(attempt.reason)
                                mochaSkippedByCooldown = true
                                bestFailure = pickMoreActionableFailure(
                                    bestFailure,
                                    SingleCaptureAttempt.Failed(
                                        FailureCategory.TEMPORARY_BLOCK,
                                        "RATE_LIMIT",
                                        "[Mocha] ${attempt.reason}"
                                    )
                                )
                            }
                            is SingleCaptureAttempt.Failed -> {
                                bestFailure = pickMoreActionableFailure(bestFailure, attempt)
                            }
                        }
                    } else if (hoster.hostName == "Akirabox") {
                        val akiraPrecheck = inspectAkiraShare(hoster.url)
                        when (akiraPrecheck) {
                            is AkiraPrecheck.Unavailable -> {
                                log("[Akirabox] Indisponível (${akiraPrecheck.reason}) para ${file.name}. Pulando Akirabox.")
                                bestFailure = pickMoreActionableFailure(
                                    bestFailure,
                                    classifyUnavailableFailure("Akirabox", akiraPrecheck.reason)
                                )
                                continue
                            }
                            is AkiraPrecheck.SingleFile -> {
                                if (!akiraPrecheck.isPkg) {
                                    log("[Akirabox] Bypass rápido: '${akiraPrecheck.fileName}' não é .pkg. Ignorando.")
                                    skippedNonPkgAllHosters = true
                                    continue
                                }
                            }
                            is AkiraPrecheck.Folder -> {
                                log(
                                    "[Akirabox] Pasta detectada: '${akiraPrecheck.folderName}' " +
                                        "(${akiraPrecheck.totalFiles} arquivo(s), ${akiraPrecheck.pkgEntries.size} PKG(s), " +
                                        "${akiraPrecheck.skippedNonPkgCount} não-PKG ignorado(s))."
                                )
                                if (akiraPrecheck.skippedNonPkgCount > 0) {
                                    progress = progress.copy(skippedItems = progress.skippedItems + akiraPrecheck.skippedNonPkgCount)
                                    onProgress(progress)
                                }
                                val (akiraLangSkipped, akiraAllowedEntries) = akiraPrecheck.pkgEntries.partition {
                                    shouldSkipFolderExtraByLanguage(file.kind, it.fileName)
                                }
                                if (akiraLangSkipped.isNotEmpty()) {
                                    log("[Akirabox-Pasta] ${akiraLangSkipped.size} PKG(s) ignorado(s) por filtro de idioma/região.")
                                    progress = progress.copy(skippedItems = progress.skippedItems + akiraLangSkipped.size)
                                    onProgress(progress)
                                }
                                if (akiraAllowedEntries.isEmpty()) {
                                    handledViaFolder = true
                                    break
                                }
                                val sortedAkiraEntries = akiraAllowedEntries.sortedWith(
                                    compareBy<AkiraFolderEntry> {
                                        classifyFileKind(it.fileName, "").priority
                                    }.thenBy {
                                        extraLanguagePreferenceWeight(it.fileName, "")
                                    }.thenBy { it.fileName.lowercase() }
                                )
                                val pendingEntries = if (skipAlreadyCataloged) {
                                    sortedAkiraEntries.filter { entry ->
                                        val already = isAkiraFolderEntryAlreadyCataloged(post.title, downloadPageUrl, entry, versionCusa)
                                        if (already) {
                                            val entryKind = classifyFileKind(entry.fileName, "")
                                            if (entryKind != FileKind.GAME && extraLanguagePreferenceWeight(entry.fileName, "") == 0) {
                                                ptBrCapturedExtraKeys.add("$versionLangScope:${entryKind.name}")
                                            }
                                            log("[Akirabox-Pasta] Já catalogado: ${entry.fileName}. Pulando.")
                                            progress = progress.copy(skippedItems = progress.skippedItems + 1)
                                            onProgress(progress)
                                        }
                                        !already
                                    }
                                } else {
                                    sortedAkiraEntries
                                }

                                handledViaFolder = true
                                val akiraHasGameInSorted = sortedAkiraEntries.any { classifyFileKind(it.fileName, "") == FileKind.GAME }
                                var akiraFolderBaseOk = baseSucceeded ||
                                    hasVersionBaseGameInCatalog(post.title, downloadPageUrl, versionCusa, versionRegion) ||
                                    sortedAkiraEntries.any { entry ->
                                        classifyFileKind(entry.fileName, "") == FileKind.GAME && entry !in pendingEntries
                                    }

                                if (!akiraFolderBaseOk && !akiraHasGameInSorted) {
                                    log("[Akirabox-Pasta] Pasta '${akiraPrecheck.folderName}' sem PKG de Game Base (ex.: base em .rar) e sem base catalogada; pulando ${pendingEntries.size} extra(s).")
                                    progress = progress.copy(skippedItems = progress.skippedItems + pendingEntries.size)
                                    onProgress(progress)
                                    if (file.kind == FileKind.GAME) baseFailed = true
                                    break
                                }

                                if (pendingEntries.isEmpty()) {
                                    log("Todos os PKGs da pasta Akirabox '${akiraPrecheck.folderName}' já estão catalogados.")
                                    if (file.kind == FileKind.GAME && akiraFolderBaseOk) baseSucceeded = true
                                    break
                                }

                                for ((entryIdx, entry) in pendingEntries.withIndex()) {
                                    currentCoroutineContext().ensureActive()
                                    val entryKind = classifyFileKind(entry.fileName, "")
                                    if (entryKind != FileKind.GAME && !akiraFolderBaseOk) {
                                        log("[Akirabox-Pasta] Game Base da pasta falhou ou não foi capturado; abortando extras órfãos (${entry.fileName}).")
                                        val remainingSkip = pendingEntries.size - entryIdx
                                        if (remainingSkip > 0) {
                                            progress = progress.copy(skippedItems = progress.skippedItems + remainingSkip)
                                            onProgress(progress)
                                        }
                                        break
                                    }
                                    if (shouldSkipEnUsAfterPtBr(entryKind, entry.fileName, "", ptBrCapturedExtraKeys, versionLangScope)) {
                                        log("[Akirabox-Pasta] Pulando ${entry.fileName} (versão PT-BR equivalente já capturada/catalogada).")
                                        progress = progress.copy(skippedItems = progress.skippedItems + 1)
                                        onProgress(progress)
                                        continue
                                    }
                                    val entryUrl = "https://akirabox.to/${entry.id}/file"
                                    progress = progress.copy(
                                        currentStageLabel = "Akirabox (${entryIdx + 1}/${pendingEntries.size}): ${entry.fileName}"
                                    )
                                    onProgress(progress)
                                    log("[Akirabox-Pasta] (${entryIdx + 1}/${pendingEntries.size}) Resolvendo ${entry.fileName} ($entryUrl)...")

                                    when (val attempt = resolveAkiraInWebView(entryUrl, hoster.url)) {
                                        is SingleCaptureAttempt.Success -> {
                                            val entryDl = attempt.download
                                            val reg = withContext(Dispatchers.IO) {
                                                runCatching {
                                                    catalogManager.registerOrUpdateCaptured(
                                                        sourceUrl = downloadPageUrl,
                                                        directUrl = entryDl.directUrl,
                                                        fileName = entryDl.fileName.ifBlank { entry.fileName },
                                                        gameName = cleanGameName,
                                                        region = versionRegion,
                                                        versionLabel = versionLabel
                                                    )
                                                }.getOrNull()
                                            }
                                            if (reg?.success == true) {
                                                if (entryKind == FileKind.GAME || reg.item?.type.equals("GAME", ignoreCase = true)) {
                                                    akiraFolderBaseOk = true
                                                }
                                                if (entryKind != FileKind.GAME &&
                                                    (extraLanguagePreferenceWeight(entry.fileName, "") == 0 ||
                                                        extraLanguagePreferenceWeight(entryDl.fileName, "") == 0)
                                                ) {
                                                    ptBrCapturedExtraKeys.add("$versionLangScope:${entryKind.name}")
                                                }
                                                progress = progress.copy(capturedPkgs = progress.capturedPkgs + 1)
                                                log("SUCESSO [$versionRegion | ${file.kind.label}] ${entryDl.fileName}: ${reg.message}")
                                            } else {
                                                progress = recordFailure(
                                                    progress,
                                                    FailureCategory.REAL,
                                                    "PKG_REDE_OU_SFO",
                                                    "Falha ao registrar [${file.kind.label}] ${entryDl.fileName}: " +
                                                        (reg?.message ?: "erro desconhecido")
                                                )
                                            }
                                        }
                                        is SingleCaptureAttempt.NonPkgSkipped -> {
                                            log("[Akirabox-Pasta] Ignorado (não é PKG): ${attempt.name}")
                                            progress = progress.copy(skippedItems = progress.skippedItems + 1)
                                        }
                                        is SingleCaptureAttempt.RateLimited -> {
                                            progress = recordFailure(
                                                progress,
                                                FailureCategory.TEMPORARY_BLOCK,
                                                "RATE_LIMIT",
                                                "[Akirabox-Pasta] Limite de taxa em ${entry.fileName}: ${attempt.reason}"
                                            )
                                        }
                                        is SingleCaptureAttempt.Failed -> {
                                            progress = recordFailure(
                                                progress,
                                                attempt.category,
                                                attempt.reasonCode,
                                                attempt.detail.ifBlank { "[Akirabox-Pasta] Falha ao capturar ${entry.fileName}" }
                                            )
                                        }
                                    }
                                    onProgress(progress)
                                }

                                if (file.kind == FileKind.GAME) {
                                    if (akiraFolderBaseOk) baseSucceeded = true else baseFailed = true
                                }
                                break
                            }
                            null -> Unit
                        }

                        log("Resolvendo Akirabox (${hoster.url}) com origem=$downloadPageUrl...")
                        when (val attempt = resolveAkiraInWebView(hoster.url, downloadPageUrl)) {
                            is SingleCaptureAttempt.Success -> {
                                val reg = withContext(Dispatchers.IO) {
                                    runCatching {
                                        catalogManager.registerOrUpdateCaptured(
                                            sourceUrl = downloadPageUrl,
                                            directUrl = attempt.download.directUrl,
                                            fileName = attempt.download.fileName,
                                            gameName = cleanGameName,
                                            region = versionRegion,
                                            versionLabel = versionLabel
                                        )
                                    }.getOrNull()
                                }
                                if (reg?.success == true) {
                                    registeredOutcome = SingleUpdateOutcome.Registered(attempt.download, reg)
                                    skippedNonPkgAllHosters = false
                                    break
                                } else {
                                    val msg = reg?.message ?: "erro desconhecido"
                                    log("[Akirabox] Falha na leitura PKG/SFO ($msg); tentando próximo servidor...")
                                    bestFailure = pickMoreActionableFailure(
                                        bestFailure,
                                        SingleCaptureAttempt.Failed(FailureCategory.REAL, "PKG_REDE_OU_SFO", "[Akirabox] $msg")
                                    )
                                }
                            }
                            is SingleCaptureAttempt.NonPkgSkipped -> {
                                log("[Akirabox] Bypass rápido (não é PKG): ${attempt.name}")
                                skippedNonPkgAllHosters = true
                            }
                            is SingleCaptureAttempt.RateLimited -> {
                                log("[Akirabox] Limite de taxa detectado (${attempt.reason}).")
                                bestFailure = pickMoreActionableFailure(
                                    bestFailure,
                                    SingleCaptureAttempt.Failed(
                                        FailureCategory.TEMPORARY_BLOCK,
                                        "RATE_LIMIT",
                                        "[Akirabox] ${attempt.reason}"
                                    )
                                )
                            }
                            is SingleCaptureAttempt.Failed -> {
                                bestFailure = pickMoreActionableFailure(bestFailure, attempt)
                            }
                        }
                    } else if (hoster.hostName == "VikingFile") {
                        val vkPrecheck = VikingFileResolver.inspectFile(hoster.url)
                        var precheckName: String? = null
                        when (vkPrecheck) {
                            is VikingFileResolver.PrecheckResult.Unavailable -> {
                                log("[VikingFile] Indisponível (${vkPrecheck.reason}) para ${file.name}. Pulando VikingFile.")
                                bestFailure = pickMoreActionableFailure(
                                    bestFailure,
                                    classifyUnavailableFailure("VikingFile", vkPrecheck.reason)
                                )
                                continue
                            }
                            is VikingFileResolver.PrecheckResult.SingleFile -> {
                                if (!vkPrecheck.isPkg) {
                                    log("[VikingFile] Bypass rápido: '${vkPrecheck.fileName}' não é .pkg. Ignorando.")
                                    skippedNonPkgAllHosters = true
                                    continue
                                }
                                if (file.kind != FileKind.GAME && shouldSkipExtraByLanguage(vkPrecheck.fileName, "")) {
                                    log("[VikingFile] Ignorado por filtro de idioma/região: '${vkPrecheck.fileName}'.")
                                    skippedLanguageAllHosters = true
                                    continue
                                }
                                precheckName = vkPrecheck.fileName.takeIf { it.isNotBlank() }
                            }
                            null -> Unit
                        }

                        log("Resolvendo VikingFile (${hoster.url})...")
                        when (val attempt = resolveVikingInWebView(hoster.url, precheckName)) {
                            is SingleCaptureAttempt.Success -> {
                                val reg = withContext(Dispatchers.IO) {
                                    runCatching {
                                        catalogManager.registerOrUpdateCaptured(
                                            sourceUrl = downloadPageUrl,
                                            directUrl = attempt.download.directUrl,
                                            fileName = attempt.download.fileName,
                                            gameName = cleanGameName,
                                            region = versionRegion,
                                            versionLabel = versionLabel
                                        )
                                    }.getOrNull()
                                }
                                if (reg?.success == true) {
                                    registeredOutcome = SingleUpdateOutcome.Registered(attempt.download, reg)
                                    skippedNonPkgAllHosters = false
                                    break
                                } else {
                                    val msg = reg?.message ?: "erro desconhecido"
                                    log("[VikingFile] Falha na leitura PKG/SFO ($msg); tentando próximo servidor...")
                                    bestFailure = pickMoreActionableFailure(
                                        bestFailure,
                                        SingleCaptureAttempt.Failed(FailureCategory.REAL, "PKG_REDE_OU_SFO", "[VikingFile] $msg")
                                    )
                                }
                            }
                            is SingleCaptureAttempt.NonPkgSkipped -> {
                                log("[VikingFile] Bypass rápido (não é PKG): ${attempt.name}")
                                skippedNonPkgAllHosters = true
                            }
                            is SingleCaptureAttempt.RateLimited -> {
                                log("[VikingFile] Limite de taxa detectado (${attempt.reason}).")
                                bestFailure = pickMoreActionableFailure(
                                    bestFailure,
                                    SingleCaptureAttempt.Failed(
                                        FailureCategory.TEMPORARY_BLOCK,
                                        "RATE_LIMIT",
                                        "[VikingFile] ${attempt.reason}"
                                    )
                                )
                            }
                            is SingleCaptureAttempt.Failed -> {
                                bestFailure = pickMoreActionableFailure(bestFailure, attempt)
                            }
                        }
                    }
                }

                if (handledViaFolder) {
                    continue
                }

                val successReg = registeredOutcome
                if (successReg == null) {
                    when {
                        skippedLanguageAllHosters -> {
                            log("[$versionRegion | ${file.kind.label}] ${file.name} ignorado (idioma/região fora da preferência PT-BR/PT/EN-US).")
                            progress = progress.copy(skippedItems = progress.skippedItems + 1)
                        }
                        skippedNonPkgAllHosters -> {
                            log("[FALHA-INEVITÁVEL | NAO_PKG] [$versionRegion | ${file.kind.label}] ${file.name} ignorado (arquivo não-PKG, ex.: .rar/.zip).")
                            progress = progress.copy(skippedItems = progress.skippedItems + 1)
                        }
                        mochaSkippedByCooldown && (bestFailure == null || bestFailure.category == FailureCategory.TEMPORARY_BLOCK) -> {
                            log("[BLOQUEIO-TEMP | MOCHA_COOLDOWN] [$versionRegion | ${file.kind.label}] ${file.name} pulado (Mocha em pausa de 60min e sem outra fonte disponível).")
                            progress = progress.copy(skippedItems = progress.skippedItems + 1)
                        }
                        else -> {
                            val finalFail = bestFailure ?: SingleCaptureAttempt.Failed(
                                FailureCategory.REAL,
                                "ERRO_CAPTURA",
                                "Nenhuma fonte retornou .pkg"
                            )
                            val detailSuffix = finalFail.detail.takeIf { it.isNotBlank() }?.let { " -> $it" }.orEmpty()
                            progress = recordFailure(
                                progress,
                                finalFail.category,
                                finalFail.reasonCode,
                                "Não foi possível capturar .pkg para [$versionRegion | ${file.kind.label}] ${file.name}$detailSuffix."
                            )
                        }
                    }
                    onProgress(progress)
                    if (file.kind == FileKind.GAME && !baseSucceeded) baseFailed = true
                    continue
                }

                log("SUCESSO [$versionRegion | ${file.kind.label}] ${successReg.download.fileName}: ${successReg.result.message}")
                if (file.kind == FileKind.GAME) baseSucceeded = true
                if (file.kind != FileKind.GAME &&
                    (extraLanguagePreferenceWeight(file.name, file.note) == 0 ||
                        extraLanguagePreferenceWeight(successReg.download.fileName, "") == 0)
                ) {
                    ptBrCapturedExtraKeys.add("$versionLangScope:${file.kind.name}")
                }
                progress = progress.copy(capturedPkgs = progress.capturedPkgs + 1)
                onProgress(progress)
            }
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
            if (a.closest("header, nav, footer, aside, #sidebar, .penci-sidebar-content, .penci-related-posts, .post-share-box, .spsx-hdr") != null) {
                continue
            }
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

    private fun preservePageQuery(nextUrl: String?, currentPageUrl: String): String? {
        val cleanNext = nextUrl?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val curQuery = runCatching { Uri.parse(currentPageUrl).encodedQuery }.getOrNull()?.takeIf { it.isNotBlank() }
        val nextHasQuery = runCatching { !Uri.parse(cleanNext).encodedQuery.isNullOrBlank() }.getOrDefault(cleanNext.contains("?"))
        return if (!curQuery.isNullOrBlank() && !nextHasQuery) {
            val base = cleanNext.substringBefore("#")
            val frag = if (cleanNext.contains("#")) "#" + cleanNext.substringAfter("#") else ""
            "$base?$curQuery$frag"
        } else {
            cleanNext
        }
    }

    private fun findNextPageUrl(doc: org.jsoup.nodes.Document, currentPageUrl: String): String? {
        val explicitNext = doc.selectFirst(
            ".penci-pagination a.next[href], " +
                "a.next.page-numbers[href], " +
                ".nav-links a.next[href]"
        )?.absUrl("href")?.trim()
        if (!explicitNext.isNullOrBlank()) return preservePageQuery(explicitNext, currentPageUrl)

        val iconNext = doc.select(".penci-pagination a[href]:has(i.fa-angle-right), .penci-pagination a[href]:has(.fa-angle-right)")
            .firstOrNull()?.absUrl("href")?.trim()
        if (!iconNext.isNullOrBlank()) return preservePageQuery(iconNext, currentPageUrl)

        val currentPageNum = Regex("/page/(\\d+)").find(currentPageUrl)?.groupValues?.get(1)?.toIntOrNull() ?: 1
        val expectedNext = "/page/${currentPageNum + 1}/"
        val numberedNext = doc.select(".penci-pagination a[href], .pagination a[href]")
            .map { it.absUrl("href").trim() }
            .firstOrNull { it.contains(expectedNext) }
        if (!numberedNext.isNullOrBlank()) return preservePageQuery(numberedNext, currentPageUrl)

        val headNext = doc.selectFirst("link[rel=next][href]")?.absUrl("href")?.trim()
        return preservePageQuery(headNext, currentPageUrl)
    }

    private fun isHosterRedirectOrShareUrl(url: String): Boolean {
        val lower = url.trim().lowercase()
        return lower.contains("/go/mocha") ||
            lower.contains("/go/akira") ||
            lower.contains("/go/filek") ||
            lower.contains("/go/viki") ||
            lower.contains("mocha.my") ||
            lower.contains("akirabox.") ||
            lower.contains("filekeeper.net") ||
            lower.contains("vikingfile.") ||
            lower.contains("vik1ngf1le.")
    }

    private fun isSameSuperPsxUrl(a: String, b: String): Boolean {
        fun canonical(u: String): String {
            val parsed = runCatching { Uri.parse(u.trim()) }.getOrNull()
                ?: return u.trim().trimEnd('/').lowercase()
            val host = parsed.host?.lowercase()?.removePrefix("www.").orEmpty()
            val path = parsed.path?.trimEnd('/').orEmpty().lowercase()
            val query = parsed.query?.let { "?$it" }.orEmpty()
            return "$host$path$query"
        }
        return canonical(a) == canonical(b)
    }

    private fun isExcludedLayoutChrome(el: org.jsoup.nodes.Element): Boolean {
        val chrome = el.closest(
            "header#header, header.site-header, header.penci-header-wrap, nav, footer, aside, #sidebar, " +
                ".penci-sidebar-content, .penci-related-posts, .post-share-box, .spsx-hdr, " +
                ".comments-area, #comments, .penci-pagination"
        )
        if (chrome != null) return true
        val headerEl = el.closest("header") ?: return false
        return headerEl.closest("article, .entry-content, .post-entry, .post-content, .spsx-ph") == null
    }

    private fun extractCandidateUrlFromElement(el: org.jsoup.nodes.Element, baseUrl: String): String {
        val href = el.absUrl("href").trim().ifBlank { el.attr("href").trim() }
        if (href.isNotBlank() && !href.startsWith("#") && !href.startsWith("javascript:", ignoreCase = true)) {
            return href
        }
        val dataAttr = listOf("data-url", "data-href", "data-link", "action")
            .firstNotNullOfOrNull { attr ->
                val raw = el.absUrl(attr).trim().ifBlank { el.attr(attr).trim() }
                raw.takeIf { it.isNotBlank() && !it.startsWith("#") && !it.startsWith("javascript:", ignoreCase = true) }
            }
        if (!dataAttr.isNullOrBlank()) {
            return if (dataAttr.startsWith("http", ignoreCase = true)) dataAttr
            else runCatching { URL(URL(baseUrl), dataAttr).toString() }.getOrDefault(dataAttr)
        }
        val onclick = el.attr("onclick").trim()
        if (onclick.isNotBlank()) {
            val absMatch = Regex("""['"](https?://[^'"]+)['"]""", RegexOption.IGNORE_CASE).find(onclick)
            if (absMatch != null) return absMatch.groupValues[1].trim()
            val relMatch = Regex("""['"](/[^'"]+)['"]""").find(onclick)
            if (relMatch != null) {
                return runCatching { URL(URL(baseUrl), relMatch.groupValues[1].trim()).toString() }
                    .getOrDefault(relMatch.groupValues[1].trim())
            }
        }
        return ""
    }

    private fun extractDownloadPageUrl(postHtml: String, postUrl: String): String? {
        val doc = Jsoup.parse(postHtml, postUrl)
        val prioritizedCandidates = doc.select(
            "a.spsx-cta[href], a.spsx-btn[href], a.spsx-host[href], " +
                ".spsx-ph a[href], .spsx-ph-act a[href], .spsx-dl a[href], " +
                ".entry-content a[href], article .post-entry a[href], .post-content a[href], main article a[href], " +
                "article button[data-url], article button[data-href], article [onclick], " +
                ".spsx-ph [data-url], .spsx-ph [data-href], .spsx-ph [onclick], " +
                ".entry-content [data-url], .entry-content [data-href], .entry-content form[action]"
        )
        val scopedElements = prioritizedCandidates.ifEmpty { doc.select("a[href]") }.distinct()

        val eligibleAnchors = scopedElements
            .filterNot { isExcludedLayoutChrome(it) }
            .mapNotNull { el ->
                val href = extractCandidateUrlFromElement(el, postUrl)
                if (href.isBlank() || isSameSuperPsxUrl(href, postUrl) || isHosterRedirectOrShareUrl(href)) {
                    return@mapNotNull null
                }
                val lower = href.lowercase()
                if (lower.contains("/category/") ||
                    lower.contains("/tag/") ||
                    lower.contains("/author/") ||
                    lower.contains("/page/") ||
                    lower.contains("?s=") ||
                    lower.contains("/wp-login") ||
                    lower.contains("/feed")
                ) {
                    return@mapNotNull null
                }
                val parsed = runCatching { Uri.parse(href) }.getOrNull() ?: return@mapNotNull null
                val host = parsed.host?.lowercase().orEmpty()
                val path = parsed.path?.trim('/').orEmpty()
                if (!host.contains("superpsx") || path.isBlank()) {
                    return@mapNotNull null
                }
                el to href
            }

        val explicitDllLink = eligibleAnchors.firstOrNull { (_, href) ->
            href.contains("superpsx.com/dll-", ignoreCase = true) ||
                href.contains("/dll-", ignoreCase = true)
        }?.second
        if (!explicitDllLink.isNullOrBlank()) return explicitDllLink

        val dlSlugRegex = Regex("""(?:^|/)(?:dll?-[^/]+|[^/]+-dll?)(?:/|$)""", RegexOption.IGNORE_CASE)
        val dlSlugLink = eligibleAnchors.firstOrNull { (_, href) ->
            val path = runCatching { Uri.parse(href).path.orEmpty() }.getOrDefault(href)
            dlSlugRegex.containsMatchIn(path)
        }?.second
        if (!dlSlugLink.isNullOrBlank()) return dlSlugLink

        val downloadTextRegex = Regex(
            """^(?:free\s+)?download(?:\s+(?:links?|now|pkg|fpkg|game|here))?$""",
            RegexOption.IGNORE_CASE
        )
        val downloadTextLink = eligibleAnchors.firstOrNull { (el, _) ->
            val txt = el.text().trim()
            val isSpsxCta = el.hasClass("spsx-cta") || el.hasClass("spsx-btn") ||
                el.closest(".spsx-ph-act, .spsx-dl") != null
            downloadTextRegex.matches(txt) ||
                (isSpsxCta && (txt.isBlank() || txt.contains("download", ignoreCase = true) || txt.contains("link", ignoreCase = true)))
        }?.second
        if (!downloadTextLink.isNullOrBlank()) return downloadTextLink

        val hasMainVersionBlocks = doc.select(".spsx-ver, .spsx-file").any { !isExcludedLayoutChrome(it) }
        if (hasMainVersionBlocks) return postUrl
        return null
    }

    private fun extractDirectPostHostEntries(postHtml: String, postUrl: String): List<DownloadFileEntry> {
        val doc = Jsoup.parse(postHtml, postUrl)
        val candidateAnchors = doc.select(
            "a.spsx-cta[href], a.spsx-btn[href], a.spsx-host[href], " +
                ".spsx-ph-act a[href], .entry-content a[href], article a[href], " +
                ".spsx-ph-act [data-url], .spsx-ph-act [data-href], .entry-content [data-url], .entry-content [data-href], " +
                ".entry-content [onclick], article [onclick]"
        )
        var mochaUrl: String? = null
        var akiraUrl: String? = null
        var filekeeperUrl: String? = null
        var vikingUrl: String? = null

        for (a in candidateAnchors) {
            if (isExcludedLayoutChrome(a)) {
                continue
            }
            val href = extractCandidateUrlFromElement(a, postUrl)
            if (!href.startsWith("http", ignoreCase = true)) continue
            val lowerHref = href.lowercase()
            if (lowerHref.contains("keeplinks.") || lowerHref.contains("filecrypt.")) continue

            when {
                filekeeperUrl == null && (lowerHref.contains("filekeeper.net") || lowerHref.contains("/go/filek")) ->
                    filekeeperUrl = href
                vikingUrl == null && (lowerHref.contains("vikingfile.") || lowerHref.contains("vik1ngf1le.") || lowerHref.contains("/go/viki")) ->
                    vikingUrl = href
                mochaUrl == null && (lowerHref.contains("mocha.my") || lowerHref.contains("/go/mocha")) ->
                    mochaUrl = href
                akiraUrl == null && (lowerHref.contains("akirabox.") || lowerHref.contains("/go/akira")) ->
                    akiraUrl = href
            }
        }

        if (filekeeperUrl == null && akiraUrl == null && vikingUrl == null && mochaUrl == null) {
            return emptyList()
        }

        return listOf(
            DownloadFileEntry(
                name = "Game",
                note = "Post Direto",
                kind = FileKind.GAME,
                mochaUrl = mochaUrl,
                akiraUrl = akiraUrl,
                filekeeperUrl = filekeeperUrl,
                vikingUrl = vikingUrl
            )
        )
    }

    private fun summarizePostLinksForDiag(postHtml: String, postUrl: String): String {
        return runCatching {
            val doc = Jsoup.parse(postHtml, postUrl)
            val title = doc.title().trim().take(48)
            val spsxCount = doc.select("[class*=spsx-]").size
            val sampleLinks = doc.select(
                ".spsx-ph a[href], .entry-content a[href], article .post-entry a[href], main article a[href]"
            )
                .filterNot { isExcludedLayoutChrome(it) }
                .mapNotNull { el ->
                    val href = extractCandidateUrlFromElement(el, postUrl)
                    if (href.isBlank() || isSameSuperPsxUrl(href, postUrl)) return@mapNotNull null
                    val lower = href.lowercase()
                    if (lower.contains("/category/") || lower.contains("/tag/") || lower.contains("/author/")) {
                        return@mapNotNull null
                    }
                    val txt = el.text().trim().take(18)
                    "$txt->$href".take(72)
                }
                .distinct()
                .take(4)
            "html=${postHtml.length}, title='$title', spsx=$spsxCount, links=${sampleLinks.joinToString(" | ")}"
        }.getOrDefault("html=${postHtml.length}")
    }

    private suspend fun fetchRenderedHtmlInWebView(targetUrl: String): String? {
        return withContext(Dispatchers.Main) {
            val pageSettled = AtomicBoolean(false)
            val pageFailed = AtomicBoolean(false)
            val hostContainer = hostContainerProvider()
            val webContext = hostContainer?.context ?: appContext
            val webView = WebView(webContext)
            try {
                configureHosterWebView(webView, hostContainer, webContext)
                webView.webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean = true
                }
                webView.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        val urlStr = request?.url?.toString()?.trim().orEmpty()
                        if (urlStr.isBlank() || request?.isForMainFrame == false) return false
                        val host = runCatching { Uri.parse(urlStr).host?.lowercase().orEmpty() }.getOrDefault("")
                        return !(host.contains("superpsx") || host.contains("cloudflare"))
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        pageSettled.set(true)
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        super.onReceivedError(view, request, error)
                        if (request?.isForMainFrame == true) {
                            pageFailed.set(true)
                        }
                    }
                }
                webView.loadUrl(targetUrl)

                var elapsed = 0L
                var settledSinceMs = -1L
                var bestHtml: String? = null
                while (elapsed < 8_000L && !pageFailed.get()) {
                    currentCoroutineContext().ensureActive()
                    delay(400L)
                    elapsed += 400L
                    if (pageSettled.get()) {
                        if (settledSinceMs < 0L) settledSinceMs = elapsed
                        val dom = evaluateJs(
                            webView,
                            "(function(){try{return document.documentElement?document.documentElement.outerHTML:'';}catch(e){return '';}})()"
                        )
                        if (dom.isNotBlank()) bestHtml = dom
                        val lowerDom = dom.lowercase()
                        val isChallenge = lowerDom.contains("just a moment") ||
                            lowerDom.contains("checking your browser") ||
                            lowerDom.contains("challenges.cloudflare.com")
                        val hasDownloadSignals = lowerDom.contains("/dll-") ||
                            lowerDom.contains("/dl-") ||
                            lowerDom.contains("spsx-ver") ||
                            lowerDom.contains("spsx-file") ||
                            lowerDom.contains("spsx-cta") ||
                            lowerDom.contains("vikingfile") ||
                            lowerDom.contains("filekeeper") ||
                            lowerDom.contains("akirabox") ||
                            lowerDom.contains("mocha.my")
                        if (!isChallenge && (hasDownloadSignals || elapsed - settledSinceMs >= 1_200L)) {
                            break
                        }
                    }
                }
                CookieManager.getInstance().flush()
                bestHtml?.takeIf { it.isNotBlank() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            } finally {
                withContext(NonCancellable) {
                    runCatching {
                        webView.stopLoading()
                        hostContainer?.removeView(webView)
                        webView.destroy()
                    }
                }
            }
        }
    }

    private fun pickAllVersionsWithSupportedHosters(dllHtml: String): List<VersionBlock> {
        val doc = Jsoup.parse(dllHtml)
        val versionElements = doc.select(".spsx-ver").filterNot { isExcludedLayoutChrome(it) }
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
            val mainContainer = doc.selectFirst(".entry-content, article .post-entry, .post-content, main article") ?: doc.body()
            val files = parseFilesInContainer(mainContainer)
            if (files.any { it.hasSupportedHoster() }) {
                candidates.add(VersionBlock("Versão Única", RegionRank.OTHER, files))
            }
        }

        return candidates.sortedBy { it.regionRank.weight }
    }

    private fun pickSingleVersionWithMochaOrAkira(dllHtml: String): VersionBlock? {
        return pickAllVersionsWithSupportedHosters(dllHtml).firstOrNull()
    }

    private fun parseFilesInContainer(container: org.jsoup.nodes.Element): List<DownloadFileEntry> {
        val files = ArrayList<DownloadFileEntry>()
        val fileRows = container.select(".spsx-file").filterNot { isExcludedLayoutChrome(it) }
        for (row in fileRows) {
            val name = row.selectFirst(".spsx-file-name")?.text()?.trim().orEmpty()
                .ifBlank { row.selectFirst("strong, b")?.text()?.trim().orEmpty() }
                .ifBlank { "Arquivo PS4" }
            val note = row.selectFirst(".spsx-file-note")?.text()?.trim().orEmpty()

            var mochaUrl: String? = null
            var akiraUrl: String? = null
            var filekeeperUrl: String? = null
            var vikingUrl: String? = null
            val hostAnchors = row.select(".spsx-file-hosts a[href], a[href]")
            for (a in hostAnchors) {
                val href = a.absUrl("href").trim().ifBlank { a.attr("href").trim() }
                if (!href.startsWith("http", ignoreCase = true)) continue
                val label = a.text().trim().lowercase()
                val lowerHref = href.lowercase()
                if (lowerHref.contains("keeplinks.") || lowerHref.contains("filecrypt.")) continue
                when {
                    filekeeperUrl == null && (lowerHref.contains("filekeeper.net") || lowerHref.contains("/go/filek") || label == "filek" || label.contains("filekeeper")) ->
                        filekeeperUrl = href
                    vikingUrl == null && (lowerHref.contains("vikingfile") || lowerHref.contains("vik1ngf1le") || lowerHref.contains("/go/viki")) ->
                        vikingUrl = href
                    mochaUrl == null && (lowerHref.contains("mocha.my") || lowerHref.contains("/go/mocha") || label.contains("mocha")) ->
                        mochaUrl = href
                    akiraUrl == null && (lowerHref.contains("akirabox.") || label.contains("akira")) ->
                        akiraUrl = href
                }
            }

            if (filekeeperUrl != null || akiraUrl != null || vikingUrl != null || mochaUrl != null) {
                val kind = classifyFileKind(name, note)
                files.add(
                    DownloadFileEntry(
                        name = name,
                        note = note,
                        kind = kind,
                        mochaUrl = mochaUrl,
                        akiraUrl = akiraUrl,
                        filekeeperUrl = filekeeperUrl,
                        vikingUrl = vikingUrl
                    )
                )
            }
        }
        return files
    }

    private fun classifyRegion(versionTitle: String): RegionRank {
        val upper = normalizeTextForLanguage(versionTitle).uppercase()
        return when {
            Regex("\\b(BRAZIL|BRAZILIAN|BRASIL|BRASILEIR[AO]|PORTUGUESE|PORTUGUES|PT-?BR|PT_?BR|PTBR)\\b").containsMatchIn(upper) ->
                RegionRank.PT_BR
            Regex("\\b(USA|US|NTSC-U|ENGLISH|INGLES)\\b").containsMatchIn(upper) ->
                RegionRank.USA
            Regex("\\b(EUR|EU|PAL)\\b").containsMatchIn(upper) ->
                RegionRank.EUR
            Regex("\\b(ASIA|ASI|HK|CHN|CHT|KOR|CN)\\b").containsMatchIn(upper) ->
                RegionRank.ASIA
            Regex("\\b(JPN|JP|JAPAN|NTSC-J)\\b").containsMatchIn(upper) ->
                RegionRank.JPN
            else -> RegionRank.OTHER
        }
    }

    private fun classifyFileKind(name: String, note: String): FileKind {
        val lowerName = name.trim().lowercase()
        if (lowerName == "game" ||
            Regex("^game\\s+v?\\d").containsMatchIn(lowerName) ||
            Regex("^(?:base\\s+game|game\\s*[+&])").containsMatchIn(lowerName)
        ) {
            return FileKind.GAME
        }
        val combined = "$name $note".lowercase()
        val hasExplicitUpdate = Regex("\\b(update|patch)\\b").containsMatchIn(lowerName) ||
            (Regex("\\b(update|patch)\\b").containsMatchIn(combined) &&
                !Regex("\\bno\\s+update\\b").containsMatchIn(combined))
        val hasDlcMarker = combined.contains("dlc") ||
            combined.contains("unlocker") ||
            combined.contains("addon") ||
            combined.contains("add-on") ||
            combined.contains("season pass") ||
            combined.contains("soundtrack")
        return when {
            hasExplicitUpdate && !lowerName.startsWith("dlc") -> FileKind.UPDATE
            hasDlcMarker -> FileKind.DLC
            combined.contains("update") ||
                combined.contains("patch") ||
                combined.contains("fix") ||
                combined.contains("backport") -> FileKind.UPDATE
            else -> FileKind.GAME
        }
    }

    private fun normalizeTextForLanguage(raw: String): String {
        val nfd = Normalizer.normalize(raw, Normalizer.Form.NFD)
        return Regex("\\p{InCombiningDiacriticalMarks}+").replace(nfd, "")
    }

    /**
     * Peso de preferência para Updates, Patches e DLCs com indicação de idioma/região:
     * 0 = Brasil / Português / PT-BR
     * 1 = Inglês / US / USA
     * 2 = Neutro / Multi / Sem especificação de idioma
     * 3 = Outro idioma/região (ex.: Spanish, French, Chinese, Japanese, Kurdish, etc.) -> ignorar
     */
    private fun extraLanguagePreferenceWeight(name: String, note: String = ""): Int {
        val rawNoAccents = normalizeTextForLanguage("$name $note")
        val lower = rawNoAccents.lowercase()

        val isPtBr = Regex(
            "\\b(brazil|brazilian|brasil|brasileir[ao]|portuguese|portugues|pt-?br|pt_?br|ptbr|pt-?pt|pt_?pt|ptpt|dublado|legendado)\\b"
        ).containsMatchIn(lower) ||
            Regex("[\\[(]\\s*(pt|br)\\s*[\\])]").containsMatchIn(lower) ||
            Regex("\\b(pt|br)\\s+(patch|pack|lang|language|sub|subs|dub|audio|text|traducao)\\b").containsMatchIn(lower)
        if (isPtBr) return 0

        val hasDisallowedForeign = Regex(
            "\\b(spanish|espanol|castellano|castilian|latam|french|francais|german|deutsch|italian|italiano|" +
                "chinese|mandarin|cantonese|taiwanese|taiwan|japanese|nihongo|korean|hangul|arabic|arabe|" +
                "russian|russo|kurdish|curdo|turkish|turco|polish|polones|ukrainian|ucraniano|" +
                "dutch|holandes|nederlands|swedish|norwegian|finnish|danish|czech|hungarian|greek|" +
                "hebrew|hindi|thai|vietnamese|indonesian|malay|romanian|bulgarian|persian|farsi|catalan|kurd)\\b"
        ).containsMatchIn(lower) ||
            Regex("\\b(jp|jpn|cn|chn|tw|twn|kr|kor|ru|rus|ar|ara|es|esp|fr|fre|fra|de|ger|deu|it|ita|pl|pol|tr|tur|nl|nld|latam)\\s+(patch|pack|lang|language|sub|subs|dub|audio|text|traducao)\\b")
                .containsMatchIn(lower)

        // Ignora "EngDub" / "EngSub" ao validar o idioma principal (ex.: "-EngDub-Chinese-" é patch chinês, não inglês)
        val strippedForPrimaryEn = lower.replace(Regex("\\b(eng[-_\\s]?dub|eng[-_\\s]?sub)\\b"), " ")
        val isPrimaryEnUs = Regex(
            "\\b(english|ingles|ntsc-?u|usa|en-?us|en_?us|enus)\\b"
        ).containsMatchIn(strippedForPrimaryEn) ||
            Regex("[\\[(]\\s*(us|usa|en|eng)\\s*[\\])]").containsMatchIn(strippedForPrimaryEn) ||
            Regex("\\b(us|eng|en)\\s+(patch|pack|lang|language|sub|subs|dub|audio|text|ver|version|dlc)\\b")
                .containsMatchIn(strippedForPrimaryEn) ||
            Regex("\\bUS\\b").containsMatchIn(rawNoAccents)

        if (isPrimaryEnUs) return 1
        if (hasDisallowedForeign) return 3
        if (Regex("\\b(eng|engdub|engsub)\\b").containsMatchIn(lower)) return 1
        return 2
    }

    private fun shouldSkipExtraByLanguage(name: String, note: String = ""): Boolean {
        return extraLanguagePreferenceWeight(name, note) >= 3
    }

    private fun isExplicitLanguageExtra(name: String, note: String = ""): Boolean {
        val combined = normalizeTextForLanguage("$name $note").lowercase()
        return Regex(
            "\\b(patch|traducao|translate|translation|dub|dubbed|dublado|sub|subs|subbed|legendado|voice|audio|lang|language|commentary|narration|narracao|english|ingles|brazil|brazilian|brasil|brasileir[ao]|portuguese|portugues|pt-?br|en-?us)\\b"
        ).containsMatchIn(combined)
    }

    private fun shouldSkipEnUsAfterPtBr(
        kind: FileKind,
        name: String,
        note: String = "",
        ptBrCapturedKeys: Set<String>,
        scopeKey: String
    ): Boolean {
        if (kind == FileKind.GAME) return false
        if (extraLanguagePreferenceWeight(name, note) != 1) return false
        val key = "$scopeKey:${kind.name}"
        if (key !in ptBrCapturedKeys) return false
        return kind == FileKind.UPDATE || isExplicitLanguageExtra(name, note)
    }

    private fun shouldSkipFolderExtraByLanguage(parentKind: FileKind, fileName: String): Boolean {
        if (fileName.isBlank()) return false
        val entryKind = classifyFileKind(fileName, "")
        val isExtra = parentKind != FileKind.GAME ||
            entryKind != FileKind.GAME ||
            Regex("[-_.\\s]engdub[-_.\\s]", RegexOption.IGNORE_CASE).containsMatchIn(fileName)
        return isExtra && shouldSkipExtraByLanguage(fileName, "")
    }

    private fun checkMochaCooldownRemainingMinutes(): Long {
        val until = mochaCooldownUntilMs
        if (until <= 0L) return 0L
        val remainingMs = until - System.currentTimeMillis()
        if (remainingMs <= 0L) {
            mochaCooldownUntilMs = 0L
            if (mochaCooldownLoggedActive) {
                mochaCooldownLoggedActive = false
                log("[Mocha] Pausa estratégica de 60min encerrada! Retomando capturas Mocha.")
            }
            return 0L
        }
        return ((remainingMs + 59_999L) / 60_000L).coerceAtLeast(1L)
    }

    private fun activateMochaCooldown(reason: String) {
        val alreadyActive = checkMochaCooldownRemainingMinutes() > 0L
        mochaCooldownUntilMs = System.currentTimeMillis() + MOCHA_RATE_LIMIT_COOLDOWN_MS
        mochaCooldownLoggedActive = true
        if (!alreadyActive) {
            log(
                "[Mocha] BLOQUEIO DE TAXA DETECTADO ($reason). " +
                    "Pausa estratégica de 60min ativada somente nesta execução: links Mocha serão pulados; " +
                    "jogos com Akirabox continuarão normalmente."
            )
        }
    }

    private fun extractNormalizedVersionTag(text: String): String? {
        val m = Regex("\\bv?(\\d{1,2})\\.(\\d{1,3})\\b", RegexOption.IGNORE_CASE).find(text) ?: return null
        val major = m.groupValues[1].toIntOrNull() ?: return null
        val minor = m.groupValues[2].toIntOrNull() ?: return null
        return "$major.$minor"
    }

    private fun isItemInVersionScope(
        item: CatalogItem,
        versionCusa: String,
        versionRegion: String
    ): Boolean {
        val itemCusa = item.resolvedCusa()
        if (versionCusa.isNotBlank() && itemCusa.isNotBlank()) {
            return itemCusa.equals(versionCusa, ignoreCase = true)
        }
        val itemReg = item.resolvedRegion()
        if (versionRegion.isNotBlank() && versionRegion != "OUTRO" && itemReg != "OUTRO") {
            if (itemReg.equals(versionRegion, ignoreCase = true)) return true
            if ((itemReg == "PT-BR" && (versionRegion == "USA" || versionRegion == "EUR")) ||
                (versionRegion == "PT-BR" && (itemReg == "USA" || itemReg == "EUR"))
            ) {
                return true
            }
            return false
        }
        return true
    }

    private fun extractPkgFilenameHint(file: DownloadFileEntry): String {
        for (hoster in file.preferredHosters()) {
            val rawUrl = hoster.url.trim()
            if (rawUrl.isBlank()) continue
            val lastSeg = runCatching {
                val path = Uri.parse(rawUrl).lastPathSegment
                    ?: rawUrl.substringBefore('?').substringBefore('#').substringAfterLast('/')
                Uri.decode(path)
            }.getOrDefault("").trim()
            if (lastSeg.endsWith(".pkg", ignoreCase = true) && lastSeg.length > 5) {
                return lastSeg
            }
        }
        return ""
    }

    private fun hasVersionBaseGameInCatalog(
        postTitle: String,
        originUrl: String,
        versionCusa: String,
        versionRegion: String
    ): Boolean {
        val cleanTitle = CatalogMetadataHelper.cleanGameName(postTitle)
        val targetTitleKey = CatalogMetadataHelper.normalizedGameKey(cleanTitle)
        val hasValidTitleKey = targetTitleKey.isNotBlank() && !CatalogMetadataHelper.isGenericGameName(cleanTitle)
        val items = runCatching { catalogManager.getAll() }.getOrDefault(emptyList())
        return items.any { item ->
            val isGame = FileKind.GAME.matchesCatalogType(item.type, item.category)
            if (!isGame) return@any false
            val sameSource = item.sourceUrl.isNotBlank() && isSameSuperPsxUrl(item.sourceUrl, originUrl)
            val sameTitle = hasValidTitleKey &&
                CatalogMetadataHelper.normalizedGameKey(item.resolvedGameName()) == targetTitleKey
            val sameScope = isItemInVersionScope(item, versionCusa, versionRegion)
            (sameSource || sameTitle) && sameScope
        }
    }

    private fun isFileAlreadyCataloged(
        postTitle: String,
        originUrl: String,
        file: DownloadFileEntry,
        sameKindCount: Int = 1,
        versionCusa: String = "",
        versionRegion: String = "",
        versionLabel: String = "",
        allBlockFiles: List<DownloadFileEntry> = emptyList()
    ): Boolean {
        val cleanTitle = CatalogMetadataHelper.cleanGameName(postTitle)
        val targetTitleKey = CatalogMetadataHelper.normalizedGameKey(cleanTitle)
        val hasValidTitleKey = targetTitleKey.isNotBlank() && !CatalogMetadataHelper.isGenericGameName(cleanTitle)
        val urlHint = extractPkgFilenameHint(file)
        val expectedVariant = CatalogMetadataHelper.variantSignature(
            file.name,
            file.note,
            versionLabel,
            urlHint
        )
        val expectedVer = extractNormalizedVersionTag("${file.name} ${file.note} $urlHint")

        val items = runCatching { catalogManager.getAll() }.getOrDefault(emptyList())
        val matchingItems = items.filter { item ->
            val sameSource = item.sourceUrl.isNotBlank() && isSameSuperPsxUrl(item.sourceUrl, originUrl)
            val sameTitle = hasValidTitleKey &&
                CatalogMetadataHelper.normalizedGameKey(item.resolvedGameName()) == targetTitleKey
            val sameScope = isItemInVersionScope(item, versionCusa, versionRegion)
            val sameKind = file.kind.matchesCatalogType(item.type, item.category)
            if (!((sameSource || sameTitle) && sameScope && sameKind)) {
                return@filter false
            }
            val itemVariant = CatalogMetadataHelper.variantSignature(item.fileName, item.versionLabel, item.title)
            !CatalogMetadataHelper.areVariantsConflicting(itemVariant, expectedVariant, strictFirmware = false)
        }
        if (matchingItems.isEmpty()) return false

        if (urlHint.isNotBlank()) {
            val exactMatch = matchingItems.any { item ->
                item.fileName.isNotBlank() &&
                    stripPkgExt(item.fileName).equals(stripPkgExt(urlHint), ignoreCase = true)
            }
            if (exactMatch) return true
            if (matchingItems.all { it.fileName.isNotBlank() }) return false
        }

        val matchingByVer = if (file.kind == FileKind.UPDATE && !expectedVer.isNullOrBlank()) {
            val filtered = matchingItems.filter { item ->
                val itemVer = extractNormalizedVersionTag("${item.version} ${item.fileName} ${item.title}")
                itemVer == expectedVer
            }
            if (filtered.isEmpty()) return false
            filtered
        } else {
            matchingItems
        }

        val sameGroupCount = if (allBlockFiles.isNotEmpty()) {
            allBlockFiles.count { candidate ->
                if (candidate.kind != file.kind) return@count false
                val candHint = extractPkgFilenameHint(candidate)
                val candVar = CatalogMetadataHelper.variantSignature(
                    candidate.name,
                    candidate.note,
                    versionLabel,
                    candHint
                )
                if (CatalogMetadataHelper.areVariantsConflicting(candVar, expectedVariant, strictFirmware = false)) {
                    return@count false
                }
                if (file.kind == FileKind.UPDATE && !expectedVer.isNullOrBlank()) {
                    val candVer = extractNormalizedVersionTag("${candidate.name} ${candidate.note} $candHint")
                    candVer == expectedVer
                } else {
                    true
                }
            }.coerceAtLeast(1)
        } else {
            sameKindCount.coerceAtLeast(1)
        }

        return matchingByVer.size >= sameGroupCount
    }

    private fun isAkiraFolderEntryAlreadyCataloged(
        postTitle: String,
        originUrl: String,
        entry: AkiraFolderEntry,
        versionCusa: String = ""
    ): Boolean {
        val expectedFile = entry.fileName.trim()
        val cleanTitle = CatalogMetadataHelper.cleanGameName(postTitle)
        val targetTitleKey = CatalogMetadataHelper.normalizedGameKey(cleanTitle)
        val hasValidTitleKey = targetTitleKey.isNotBlank() && !CatalogMetadataHelper.isGenericGameName(cleanTitle)
        val items = runCatching { catalogManager.getAll() }.getOrDefault(emptyList())
        return items.any { item ->
            val sameSource = item.sourceUrl.isNotBlank() && isSameSuperPsxUrl(item.sourceUrl, originUrl)
            val sameTitle = hasValidTitleKey &&
                CatalogMetadataHelper.normalizedGameKey(item.resolvedGameName()) == targetTitleKey
            val sameFileName = item.fileName.trim().equals(expectedFile, ignoreCase = true)
            val sameScope = versionCusa.isBlank() || item.resolvedCusa().isBlank() || item.resolvedCusa().equals(versionCusa, ignoreCase = true)
            (sameSource || sameTitle) && sameFileName && sameScope
        }
    }

    private fun isFilekeeperFolderEntryAlreadyCataloged(
        postTitle: String,
        originUrl: String,
        entry: FilekeeperResolver.FolderFileEntry,
        versionCusa: String = ""
    ): Boolean {
        val expectedFile = entry.fileName.trim()
        val cleanTitle = CatalogMetadataHelper.cleanGameName(postTitle)
        val targetTitleKey = CatalogMetadataHelper.normalizedGameKey(cleanTitle)
        val hasValidTitleKey = targetTitleKey.isNotBlank() && !CatalogMetadataHelper.isGenericGameName(cleanTitle)
        val items = runCatching { catalogManager.getAll() }.getOrDefault(emptyList())
        return items.any { item ->
            val sameSource = item.sourceUrl.isNotBlank() && isSameSuperPsxUrl(item.sourceUrl, originUrl)
            val sameTitle = hasValidTitleKey &&
                CatalogMetadataHelper.normalizedGameKey(item.resolvedGameName()) == targetTitleKey
            val sameFileName = item.fileName.trim().equals(expectedFile, ignoreCase = true)
            val sameScope = versionCusa.isBlank() || item.resolvedCusa().isBlank() || item.resolvedCusa().equals(versionCusa, ignoreCase = true)
            (sameSource || sameTitle) && sameFileName && sameScope
        }
    }

    private fun isFolderEntryAlreadyCataloged(
        postTitle: String,
        originUrl: String,
        entry: MochaFolderEntry,
        versionCusa: String = ""
    ): Boolean {
        val expectedFile = entry.fileName.trim()
        val cleanTitle = CatalogMetadataHelper.cleanGameName(postTitle)
        val targetTitleKey = CatalogMetadataHelper.normalizedGameKey(cleanTitle)
        val hasValidTitleKey = targetTitleKey.isNotBlank() && !CatalogMetadataHelper.isGenericGameName(cleanTitle)
        val items = runCatching { catalogManager.getAll() }.getOrDefault(emptyList())
        return items.any { item ->
            val sameSource = item.sourceUrl.isNotBlank() && isSameSuperPsxUrl(item.sourceUrl, originUrl)
            val sameTitle = hasValidTitleKey &&
                CatalogMetadataHelper.normalizedGameKey(item.resolvedGameName()) == targetTitleKey
            val sameFileName = item.fileName.trim().equals(expectedFile, ignoreCase = true)
            val sameScope = versionCusa.isBlank() || item.resolvedCusa().isBlank() || item.resolvedCusa().equals(versionCusa, ignoreCase = true)
            (sameSource || sameTitle) && sameFileName && sameScope
        }
    }

    private suspend fun resolveMochaShareUrl(
        rawUrl: String,
        referer: String?
    ): MochaUrlResolution = withContext(Dispatchers.IO) {
        val initialHost = runCatching { Uri.parse(rawUrl).host?.lowercase().orEmpty() }.getOrDefault("")
        if (initialHost.contains("mocha")) {
            return@withContext MochaUrlResolution.Resolved(rawUrl)
        }

        var current = rawUrl
        var retriedAfter429 = false
        var hop = 0
        while (hop < 4) {
            currentCoroutineContext().ensureActive()
            val currentHost = runCatching { Uri.parse(current).host?.lowercase().orEmpty() }.getOrDefault("")
            if (currentHost.contains("mocha")) {
                return@withContext MochaUrlResolution.Resolved(current)
            }

            if (current.contains("/go/mocha", ignoreCase = true)) {
                val now = System.currentTimeMillis()
                val elapsed = now - lastSuperPsxGoMochaMs
                if (elapsed in 0 until SUPERPSX_GO_MOCHA_MIN_INTERVAL_MS) {
                    delay(SUPERPSX_GO_MOCHA_MIN_INTERVAL_MS - elapsed)
                }
                lastSuperPsxGoMochaMs = System.currentTimeMillis()
            }

            var retryDelayMs = 0L
            val result: MochaUrlResolution? = try {
                val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 10_000
                    readTimeout = 10_000
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", BROWSER_USER_AGENT)
                    setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    setRequestProperty("Accept-Language", "en-US,en;q=0.9,pt-BR;q=0.8")
                    if (!referer.isNullOrBlank()) setRequestProperty("Referer", referer)
                }
                try {
                    val code = conn.responseCode
                    if (code == 429) {
                        val retryAfterSec = conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull()
                        val waitMs = ((retryAfterSec ?: 5L) * 1_000L).coerceIn(3_000L, 12_000L)
                        if (!retriedAfter429) {
                            retriedAfter429 = true
                            retryDelayMs = waitMs
                            null
                        } else {
                            MochaUrlResolution.RateLimited("HTTP 429 no redirecionador SuperPSX (/go/mocha)")
                        }
                    } else if (code in 300..399) {
                        val loc = conn.getHeaderField("Location")?.trim().orEmpty()
                        if (loc.isBlank()) {
                            MochaUrlResolution.Unresolved
                        } else {
                            current = URL(URL(current), loc).toString()
                            hop++
                            null
                        }
                    } else if (code in 400..499) {
                        MochaUrlResolution.Unavailable("HTTP $code no redirecionador")
                    } else {
                        MochaUrlResolution.Unresolved
                    }
                } finally {
                    conn.disconnect()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                MochaUrlResolution.Unresolved
            }

            if (retryDelayMs > 0L) {
                log("[Mocha] HTTP 429 no redirecionador SuperPSX; aguardando ${retryDelayMs / 1000}s para nova tentativa...")
                delay(retryDelayMs)
                continue
            }
            if (result != null) return@withContext result
        }

        val finalHost = runCatching { Uri.parse(current).host?.lowercase().orEmpty() }.getOrDefault("")
        if (finalHost.contains("mocha")) {
            MochaUrlResolution.Resolved(current)
        } else {
            MochaUrlResolution.Unresolved
        }
    }

    private suspend fun inspectMochaShare(
        mochaUrl: String,
        referer: String? = null
    ): MochaPrecheck? = withContext(Dispatchers.IO) {
        val resolvedUrl = when (val res = resolveMochaShareUrl(mochaUrl, referer)) {
            is MochaUrlResolution.Resolved -> res.url
            is MochaUrlResolution.RateLimited -> return@withContext MochaPrecheck.RateLimited(res.reason)
            is MochaUrlResolution.Unavailable -> return@withContext MochaPrecheck.Unavailable(res.reason)
            MochaUrlResolution.Unresolved -> return@withContext null
        }
        val token = extractMochaToken(resolvedUrl) ?: return@withContext null
        try {
            val conn = (URL("https://mocha.my/api/shares/$token").openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 8_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", BROWSER_USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
            val shareJson: JSONObject = try {
                val code = conn.responseCode
                if (code == 429) {
                    return@withContext MochaPrecheck.RateLimited("HTTP 429")
                }
                if (code in 400..499) {
                    return@withContext MochaPrecheck.Unavailable("HTTP $code")
                }
                if (code !in 200..299) return@withContext null
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val root = JSONObject(body)
                root.optJSONObject("publicShare") ?: root.optJSONObject("share") ?: root
            } finally {
                conn.disconnect()
            }

            if (shareJson.optBoolean("dmcaLocked", false)) {
                return@withContext MochaPrecheck.Unavailable("DMCA")
            }
            if (shareJson.optBoolean("passwordProtected", false)) {
                return@withContext MochaPrecheck.Unavailable("protegido por senha")
            }
            if (shareJson.has("isActive") && !shareJson.optBoolean("isActive", true)) {
                return@withContext MochaPrecheck.Unavailable("link inativo")
            }

            val isFolder = shareJson.optBoolean("isFolder", false)
            if (isFolder) {
                val folderName = shareJson.optString("folderName", "Pasta Mocha").trim().ifBlank { "Pasta Mocha" }
                val folderEntries = fetchMochaFolderEntries(token) ?: return@withContext null
                val pkgEntries = folderEntries.filter { it.fileName.trim().lowercase().endsWith(".pkg") }
                return@withContext MochaPrecheck.Folder(
                    folderName = folderName,
                    totalFiles = folderEntries.size,
                    pkgEntries = pkgEntries,
                    skippedNonPkgCount = (folderEntries.size - pkgEntries.size).coerceAtLeast(0),
                    resolvedUrl = resolvedUrl
                )
            }

            val status = shareJson.optString("status", "")
            if (status.equals("failed", ignoreCase = true)) {
                return@withContext MochaPrecheck.Unavailable("status=failed")
            }

            val originalName = shareJson.optString("originalName", "").trim()
            val isPkg = originalName.isBlank() || !hasNonPkgExtension(originalName)
            MochaPrecheck.SingleFile(
                fileName = originalName,
                isPkg = isPkg,
                resolvedUrl = resolvedUrl
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchMochaFolderEntries(token: String): List<MochaFolderEntry>? {
        return try {
            val conn = (URL("https://mocha.my/api/shares/$token/folder").openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 10_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", BROWSER_USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
            try {
                if (conn.responseCode !in 200..299) return null
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val root = JSONObject(body)
                val entriesArr = root.optJSONArray("entries") ?: JSONArray()
                val entries = ArrayList<MochaFolderEntry>(entriesArr.length())
                for (i in 0 until entriesArr.length()) {
                    val obj = entriesArr.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "").trim()
                    val path = obj.optString("path", "").trim()
                    val fileName = obj.optString("fileName", "").trim()
                        .ifBlank { path.substringAfterLast('/').trim() }
                    val fileSize = obj.optLong("fileSize", 0L)
                    if (fileName.isNotBlank()) {
                        entries.add(MochaFolderEntry(id = id, path = path, fileName = fileName, fileSize = fileSize))
                    }
                }
                entries
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun extractMochaToken(url: String): String? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        val host = uri.host?.lowercase().orEmpty()
        val segments = uri.pathSegments.filter { it.isNotBlank() }
        if (host.contains("mocha")) {
            val shareIdx = segments.indexOfFirst { it.equals("share", ignoreCase = true) }
            return if (shareIdx >= 0 && shareIdx + 1 < segments.size) segments[shareIdx + 1] else segments.lastOrNull()
        }
        val goMochaIdx = segments.indexOfFirst { it.equals("mocha", ignoreCase = true) }
        if (goMochaIdx >= 0 && goMochaIdx + 1 < segments.size) {
            return segments[goMochaIdx + 1]
        }
        return null
    }

    private fun extractAkiraShareId(url: String): String? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        if (!(uri.host?.lowercase()?.contains("akirabox") == true)) return null
        val segments = uri.pathSegments.filter { it.isNotBlank() }
        return segments.firstOrNull { !it.equals("file", ignoreCase = true) && !it.equals("folder", ignoreCase = true) }
    }

    private fun extractJsonSegmentAfter(text: String, prefix: String, openCh: Char, closeCh: Char): String? {
        val startIdx = text.indexOf(prefix)
        if (startIdx < 0) return null
        val jsonStart = startIdx + prefix.length - 1
        var depth = 0
        var inString = false
        var escaped = false
        for (i in jsonStart until text.length) {
            val ch = text[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\') {
                escaped = true
                continue
            }
            if (ch == '"') {
                inString = !inString
                continue
            }
            if (!inString) {
                if (ch == openCh) depth++
                else if (ch == closeCh) {
                    depth--
                    if (depth == 0) return text.substring(jsonStart, i + 1)
                }
            }
        }
        return null
    }

    private suspend fun inspectAkiraShare(akiraUrl: String): AkiraPrecheck? = withContext(Dispatchers.IO) {
        try {
            val conn = (URL(akiraUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 10_000
                readTimeout = 10_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", BROWSER_USER_AGENT)
                setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            }
            val html: String = try {
                val code = conn.responseCode
                if (code in 400..499) {
                    return@withContext AkiraPrecheck.Unavailable("HTTP $code")
                }
                if (code !in 200..299) return@withContext null
                conn.inputStream.bufferedReader().use { it.readText() }
            } finally {
                conn.disconnect()
            }

            val normalized = html.replace("\\\"", "\"")
            if (normalized.contains("\"password\":true", ignoreCase = true)) {
                return@withContext AkiraPrecheck.Unavailable("protegido por senha")
            }

            val itemsJson = extractJsonSegmentAfter(normalized, "\"items\":[", '[', ']')
            if (!itemsJson.isNullOrBlank()) {
                val arr = runCatching { JSONArray(itemsJson) }.getOrNull()
                if (arr != null) {
                    val entries = ArrayList<AkiraFolderEntry>(arr.length())
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val kind = obj.optString("kind", "file").trim()
                        if (kind.equals("folder", ignoreCase = true)) continue
                        val id = obj.optString("id", "").trim()
                        val rawName = obj.optString("name", "").trim()
                        val ext = obj.optString("extension", "").trim().trimStart('.')
                        if (id.isBlank() || rawName.isBlank()) continue
                        val fullName = if (ext.isNotBlank() && !rawName.endsWith(".$ext", ignoreCase = true)) {
                            "$rawName.$ext"
                        } else {
                            rawName
                        }
                        val isPkg = fullName.lowercase().endsWith(".pkg")
                        entries.add(AkiraFolderEntry(id = id, fileName = fullName, isPkg = isPkg))
                    }
                    val pkgEntries = entries.filter { it.isPkg }
                    val rawTitle = runCatching { Jsoup.parse(html).title() }.getOrDefault("").trim()
                    val folderName = rawTitle
                        .replace(Regex("\\s*[-|]\\s*Akirabox.*$", RegexOption.IGNORE_CASE), "")
                        .trim()
                        .ifBlank { "Pasta Akirabox" }
                    return@withContext AkiraPrecheck.Folder(
                        folderName = folderName,
                        totalFiles = entries.size,
                        pkgEntries = pkgEntries,
                        skippedNonPkgCount = (entries.size - pkgEntries.size).coerceAtLeast(0)
                    )
                }
            }

            val fileJson = extractJsonSegmentAfter(normalized, "\"file\":{", '{', '}')
            if (!fileJson.isNullOrBlank()) {
                val obj = runCatching { JSONObject(fileJson) }.getOrNull()
                if (obj != null) {
                    val rawName = obj.optString("name", "").trim()
                    val ext = obj.optString("extension", "").trim().trimStart('.')
                    val fullName = when {
                        rawName.isBlank() -> ""
                        ext.isNotBlank() && !rawName.endsWith(".$ext", ignoreCase = true) -> "$rawName.$ext"
                        else -> rawName
                    }
                    val isPkg = fullName.isBlank() || !hasNonPkgExtension(fullName)
                    return@withContext AkiraPrecheck.SingleFile(fileName = fullName, isPkg = isPkg)
                }
            }

            val doc = runCatching { Jsoup.parse(html) }.getOrNull()
            val titleLower = doc?.title()?.lowercase().orEmpty()
            val bodyLower = doc?.body()?.text()?.lowercase().orEmpty()
            if (titleLower == "not found" || titleLower.contains("404") || titleLower.contains("file not found") || titleLower.contains("page not found") || titleLower.contains("not found - akira") || titleLower.contains("not found | akira") ||
                bodyLower.contains("this file is unavailable") ||
                bodyLower.contains("file was removed") ||
                bodyLower.contains("has been deleted") ||
                bodyLower.contains("this folder is unavailable")
            ) {
                return@withContext AkiraPrecheck.Unavailable("link indisponível")
            }

            null
        } catch (_: Exception) {
            null
        }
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
            host.contains("fetchio") ||
            host.contains("vikingfile") ||
            host.contains("vik1ngf1le") ||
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
        val queryDisp = runCatching { Uri.parse(url).getQueryParameter("response-content-disposition") }.getOrNull()
        val queryName = extractFilenameFromDisposition(queryDisp)
        if (queryName.isNotBlank() && hasNonPkgExtension(queryName)) return true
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
                        if (referer.isNotBlank()) setRequestProperty("Referer", referer)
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
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        }

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun handleSilentPopupWindow(
        webContext: Context,
        resultMsg: Message?,
        originHost: String = "",
        targetHost: String = "",
        onUrlCaptured: (String, String?) -> Unit
    ): Boolean {
        val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
        val popup = WebView(webContext)
        popup.settings.javaScriptEnabled = false
        val destroyed = AtomicBoolean(false)

        fun destroyPopupSoon() {
            if (!destroyed.compareAndSet(false, true)) return
            popup.post { runCatching { popup.stopLoading(); popup.destroy() } }
        }

        popup.setDownloadListener { url, _, contentDisposition, mimeType, _ ->
            val safeUrl = url.orEmpty().trim()
            if (safeUrl.isNotBlank() && (
                    isNonPkgDownload(safeUrl, contentDisposition) ||
                        looksLikePkgUrl(safeUrl, contentDisposition) ||
                        safeUrl.contains("/download", ignoreCase = true) ||
                        safeUrl.contains("fetchio", ignoreCase = true) ||
                        mimeType.orEmpty().contains("octet-stream", ignoreCase = true)
                    )
            ) {
                onUrlCaptured(safeUrl, contentDisposition)
            }
            destroyPopupSoon()
        }

        popup.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString()?.trim().orEmpty()
                if (url.isNotBlank() && (isNonPkgDownload(url) || looksLikePkgUrl(url))) {
                    onUrlCaptured(url, null)
                    destroyPopupSoon()
                    return true
                }
                if (url.isNotBlank() && isDomainPermitted(url, originHost, targetHost)) {
                    return false
                }
                destroyPopupSoon()
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                val safeUrl = url.orEmpty().trim()
                if (safeUrl.isNotBlank() && (isNonPkgDownload(safeUrl) || looksLikePkgUrl(safeUrl))) {
                    onUrlCaptured(safeUrl, null)
                    destroyPopupSoon()
                    return
                }
                if (safeUrl.isNotBlank() && !isDomainPermitted(safeUrl, originHost, targetHost)) {
                    destroyPopupSoon()
                }
            }
        }
        popup.postDelayed({ destroyPopupSoon() }, 12_000L)
        transport.webView = popup
        resultMsg.sendToTarget()
        return true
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
                ): Boolean = handleSilentPopupWindow(
                    webContext = webContext,
                    resultMsg = resultMsg,
                    originHost = originHost,
                    targetHost = targetHost
                ) { url, disp -> completeDownload(url, disp) }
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
                            <body data-gt-hop="1"><a id="gt_hop" href="$safeHref">Redirecting</a></body>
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
                waitLoadMs < 25_000L &&
                !outcomeDeferred.isCompleted
            ) {
                delay(300L)
                waitLoadMs += 300L
            }

            var readyWaitMs = 0L
            var turnstileAlreadyOpen = false
            while (readyWaitMs < 20_000L && !outcomeDeferred.isCompleted) {
                val probe = evaluateJs(webView, PROBE_HOSTER_BUTTON_JS)
                if (probe == "READY") break
                if (probe == "TURNSTILE_OPEN") {
                    turnstileAlreadyOpen = true
                    break
                }
                if (probe == "RATE_LIMITED") {
                    outcomeDeferred.complete(WebViewOutcome.RateLimited("Slow down a little"))
                    break
                }
                if (probe == "UNAVAILABLE") {
                    outcomeDeferred.complete(WebViewOutcome.Unavailable("Link Unavailable / Share not found"))
                    break
                }
                delay(400L)
                readyWaitMs += 400L
            }

            suspend fun triggerHosterClick(): String {
                if (hostName.equals("Mocha", ignoreCase = true)) {
                    val initialProbe = evaluateJs(webView, GET_HOSTER_BUTTON_TAP_COORDS_JS)
                    if (initialProbe == "TURNSTILE_ALREADY_OPEN") return "TURNSTILE_ALREADY_OPEN"
                    if (initialProbe.contains('|')) {
                        delay(120L)
                        val settled = evaluateJs(webView, GET_HOSTER_BUTTON_TAP_COORDS_JS)
                        if (settled == "TURNSTILE_ALREADY_OPEN") return "TURNSTILE_ALREADY_OPEN"
                        val target = if (settled.contains('|')) settled else initialProbe
                        val label = target.substringBefore('|').ifBlank { "btn" }
                        val coords = target.substringAfter('|').trim()
                        if (coords.contains(',')) {
                            dispatchNativeTapOnWebView(webView, coords)
                            return "TAPPED_${label}_$coords"
                        }
                    }
                }
                return evaluateJs(webView, CLICK_HOSTER_BUTTON_JS)
            }

            val preClickDelayMs = if (hostName.equals("Mocha", ignoreCase = true)) {
                MOCHA_PRE_CLICK_DELAY_MS
            } else {
                INITIAL_PRE_CLICK_DELAY_MS
            }
            if (!outcomeDeferred.isCompleted && !turnstileAlreadyOpen) {
                log("[$hostName] Aguardando ${preClickDelayMs / 1000}s antes de clicar...")
                val preWait = withTimeoutOrNull(preClickDelayMs) {
                    outcomeDeferred.await()
                }
                if (preWait == null) {
                    for (clickIndex in 1..CONSECUTIVE_CLICK_COUNT) {
                        if (outcomeDeferred.isCompleted) break
                        val clickResult = triggerHosterClick()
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

            var turnstileSeen = turnstileAlreadyOpen
            val outcome = if (outcomeDeferred.isCompleted) {
                outcomeDeferred.await()
            } else {
                var elapsedAfterClicks = 0L
                var recoveryClicksDone = 0
                while (elapsedAfterClicks < POST_CLICKS_WAIT_MS && !outcomeDeferred.isCompleted) {
                    currentCoroutineContext().ensureActive()
                    delay(500L)
                    elapsedAfterClicks += 500L
                    if (elapsedAfterClicks % 2_500L == 0L) {
                        val probe = evaluateJs(webView, PROBE_HOSTER_BUTTON_JS)
                        when {
                            probe == "RATE_LIMITED" -> {
                                outcomeDeferred.complete(WebViewOutcome.RateLimited("Slow down a little"))
                                break
                            }
                            probe == "TURNSTILE_OPEN" -> {
                                if (!turnstileSeen) {
                                    turnstileSeen = true
                                    log("[$hostName] Turnstile aberto; aguardando liberação do download...")
                                }
                                if (hostName.equals("Mocha", ignoreCase = true) &&
                                    (elapsedAfterClicks == 7_500L || elapsedAfterClicks == 15_000L)
                                ) {
                                    val coords = evaluateJs(webView, GET_MOCHA_TURNSTILE_TAP_COORDS_JS)
                                    if (coords.isNotBlank()) {
                                        log("[$hostName] Toque auxiliar no widget Turnstile ($coords)...")
                                        dispatchNativeTapOnWebView(webView, coords)
                                    }
                                }
                            }
                            probe == "TURNSTILE_ERR" -> {
                                val diag = evaluateJs(webView, INSPECT_MOCHA_DOM_JS)
                                log("[$hostName] Erro no Turnstile: $diag")
                                break
                            }
                            probe == "READY" &&
                                (!hostName.equals("Mocha", ignoreCase = true) ||
                                    elapsedAfterClicks == 7_500L ||
                                    elapsedAfterClicks == 15_000L) &&
                                recoveryClicksDone < MAX_EXTRA_RECOVERY_CLICKS -> {
                                recoveryClicksDone++
                                val retryRes = triggerHosterClick()
                                log("[$hostName] Clique extra ($recoveryClicksDone/$MAX_EXTRA_RECOVERY_CLICKS): $retryRes")
                                if (retryRes == "TURNSTILE_ALREADY_OPEN") {
                                    turnstileSeen = true
                                }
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
                    classifyTimeoutFailureFromDiag(hostName, diag, turnstileOpened = turnstileSeen)
                }
                is WebViewOutcome.RateLimited -> {
                    log("[$hostName] Limite de taxa detectado na página: ${outcome.reason}")
                    SingleCaptureAttempt.RateLimited(outcome.reason)
                }
                is WebViewOutcome.Unavailable -> {
                    log("[$hostName] Página retornou: ${outcome.reason}")
                    classifyUnavailableFailure(hostName, outcome.reason)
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
            val msg = e.message ?: "falha no WebView"
            log("Erro em $hostName: $msg")
            SingleCaptureAttempt.Failed(FailureCategory.REAL, "EXCECAO_WEBVIEW", "[$hostName] $msg")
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

    private fun dispatchNativeTapOnWebView(webView: WebView, coordsCsv: String) {
        val parts = coordsCsv.split(',')
        if (parts.size != 2) return
        val x = parts[0].trim().toFloatOrNull() ?: return
        val y = parts[1].trim().toFloatOrNull() ?: return
        if (x <= 0f || y <= 0f) return
        val w = webView.width.takeIf { it >= 100 }?.toFloat() ?: 1080f
        val h = webView.height.takeIf { it >= 100 }?.toFloat() ?: 1920f
        val clampedX = x.coerceIn(4f, w - 4f)
        val clampedY = y.coerceIn(4f, h - 4f)
        val downTime = SystemClock.uptimeMillis()
        val downEvent = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, clampedX, clampedY, 0)
        val upEvent = MotionEvent.obtain(downTime, downTime + 45L, MotionEvent.ACTION_UP, clampedX, clampedY, 0)
        try {
            webView.dispatchTouchEvent(downEvent)
            webView.dispatchTouchEvent(upEvent)
        } finally {
            downEvent.recycle()
            upEvent.recycle()
        }
    }

    private suspend fun resolveAkiraInWebView(
        akiraUrl: String,
        originUrl: String
    ): SingleCaptureAttempt = withContext(Dispatchers.Main) {
        val outcomeDeferred = CompletableDeferred<WebViewOutcome>()
        val pageLoading = AtomicBoolean(true)
        val hasOriginHopped = AtomicBoolean(false)

        val originHost = runCatching { Uri.parse(originUrl).host?.lowercase() }.getOrNull().orEmpty()
        val targetHost = runCatching { Uri.parse(akiraUrl).host?.lowercase() }.getOrNull().orEmpty()
        val normalizedOrigin = originUrl.trim().trimEnd('/')
        var currentPageUrl = akiraUrl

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
            if (clean.contains("hyperdownloadmanager.com", ignoreCase = true)) return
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
                    if ((msg.contains("turnstile", true) && !msg.contains("report-only", true)) ||
                        msg.contains("verification failed", true)
                    ) {
                        log("[Akirabox][JS] $msg")
                    }
                    return true
                }

                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean = handleSilentPopupWindow(
                    webContext = webContext,
                    resultMsg = resultMsg,
                    originHost = originHost,
                    targetHost = targetHost
                ) { url, disp -> completeDownload(url, disp) }
            }

            webView.setDownloadListener { url, _, contentDisposition, mimeType, _ ->
                if (url.isNullOrBlank()) return@setDownloadListener
                if (url.contains("hyperdownloadmanager.com", ignoreCase = true)) return@setDownloadListener
                log("[Akirabox] DownloadListener disparado: $url")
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
                        val safeHref = org.jsoup.nodes.Entities.escape(akiraUrl)
                        val hopHtml = """
                            <!DOCTYPE html>
                            <html>
                            <head><meta name="referrer" content="no-referrer-when-downgrade"></head>
                            <body data-gt-hop="1"><a id="gt_hop" href="$safeHref">Redirecting</a></body>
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
                    if (urlString.contains("hyperdownloadmanager.com", ignoreCase = true)) {
                        log("[Akirabox] Anúncio bloqueado: $urlString")
                        return true
                    }
                    if (isNonPkgDownload(urlString)) {
                        completeDownload(urlString)
                        return true
                    }
                    if (looksLikePkgUrl(urlString)) {
                        completeDownload(urlString)
                        return true
                    }
                    if (request?.isForMainFrame == false) return false
                    if (!isDomainPermitted(urlString, originHost, targetHost)) {
                        log("[Akirabox] Popup/anúncio bloqueado: $urlString")
                        return true
                    }
                    return false
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    pageLoading.set(true)
                    val safeUrl = url.orEmpty()
                    if (safeUrl.contains("hyperdownloadmanager.com", ignoreCase = true)) {
                        view?.stopLoading()
                        return
                    }
                    if (isNonPkgDownload(safeUrl) || looksLikePkgUrl(safeUrl)) {
                        completeDownload(safeUrl)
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
                        !safeUrl.trimEnd('/').endsWith("/downloads", ignoreCase = true) &&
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
                webView.loadUrl(akiraUrl)
            }

            var waitLoadMs = 0L
            while ((pageLoading.get() || !hasOriginHopped.get()) &&
                waitLoadMs < 25_000L &&
                !outcomeDeferred.isCompleted
            ) {
                currentCoroutineContext().ensureActive()
                delay(300L)
                waitLoadMs += 300L
            }

            var elapsed = 0L
            var loggedVerify = false
            var loggedCountdown = false
            var lastAlertLogged = ""
            var clickedReadyOnce = false
            var sawCountdown = false
            var noWidgetElapsedMs = 0L
            var reloadCount = 0

            while (elapsed < AKIRA_WAIT_TIMEOUT_MS && !outcomeDeferred.isCompleted) {
                currentCoroutineContext().ensureActive()
                val probe = evaluateJs(webView, PROBE_AKIRA_JS)
                when {
                    probe == "RATE_LIMITED" -> {
                        outcomeDeferred.complete(WebViewOutcome.RateLimited("Slow down a little"))
                        break
                    }
                    probe == "UNAVAILABLE" -> {
                        outcomeDeferred.complete(WebViewOutcome.Unavailable("Arquivo Akirabox indisponível"))
                        break
                    }
                    probe.startsWith("READY_URL|") -> {
                        noWidgetElapsedMs = 0L
                        val directHref = probe.removePrefix("READY_URL|").trim()
                        log("[Akirabox] Link download-ready capturado em a#download.")
                        completeDownload(directHref)
                        break
                    }
                    probe == "READY_CLICK" && !clickedReadyOnce -> {
                        noWidgetElapsedMs = 0L
                        clickedReadyOnce = true
                        val clickRes = evaluateJs(webView, CLICK_AKIRA_DOWNLOAD_JS)
                        log("[Akirabox] Clique em a#download liberado: $clickRes")
                    }
                    probe.startsWith("ALERT|") -> {
                        noWidgetElapsedMs = 0L
                        val alertMsg = probe.removePrefix("ALERT|").trim()
                        if (alertMsg != lastAlertLogged) {
                            lastAlertLogged = alertMsg
                            log("[Akirabox] Alerta na página: $alertMsg")
                        }
                        val lowerAlert = alertMsg.lowercase()
                        if (lowerAlert.contains("unavailable") ||
                            lowerAlert.contains("not found") ||
                            lowerAlert.contains("deleted") ||
                            lowerAlert.contains("expired")
                        ) {
                            outcomeDeferred.complete(WebViewOutcome.Unavailable(alertMsg))
                            break
                        }
                    }
                    probe == "NEED_VERIFY" -> {
                        noWidgetElapsedMs = 0L
                        if (!loggedVerify) {
                            loggedVerify = true
                            log("[Akirabox] #download-button focado; aguardando verificação Turnstile...")
                        }
                        if (elapsed == 8_000L || elapsed == 20_000L) {
                            val coords = evaluateJs(webView, GET_AKIRA_TURNSTILE_TAP_COORDS_JS)
                            if (coords.isNotBlank()) {
                                delay(100L)
                                val settledCoords = evaluateJs(webView, GET_AKIRA_TURNSTILE_TAP_COORDS_JS).ifBlank { coords }
                                log("[Akirabox] Toque auxiliar no widget Turnstile ($settledCoords)...")
                                dispatchNativeTapOnWebView(webView, settledCoords)
                                delay(450L)
                                if (!outcomeDeferred.isCompleted && evaluateJs(webView, PROBE_AKIRA_JS) == "NEED_VERIFY") {
                                    val retryCoords = evaluateJs(webView, GET_AKIRA_TURNSTILE_TAP_COORDS_JS).ifBlank { settledCoords }
                                    log("[Akirabox] Segundo toque auxiliar no Turnstile ($retryCoords)...")
                                    dispatchNativeTapOnWebView(webView, retryCoords)
                                }
                            }
                        }
                    }
                    probe == "NEED_VERIFY_NO_WIDGET" -> {
                        if (!loggedVerify) {
                            loggedVerify = true
                            log("[Akirabox] Aguardando widget Turnstile montar...")
                        }
                        noWidgetElapsedMs += 500L
                        if (reloadCount < 1 &&
                            (noWidgetElapsedMs >= 10_000L || (sawCountdown && noWidgetElapsedMs >= 4_000L))
                        ) {
                            reloadCount++
                            noWidgetElapsedMs = 0L
                            sawCountdown = false
                            loggedCountdown = false
                            loggedVerify = false
                            clickedReadyOnce = false
                            log("[Akirabox] Widget Turnstile ausente/resetado; recarregando URL original...")
                            pageLoading.set(true)
                            webView.loadUrl(akiraUrl)
                            var reloadWaitMs = 0L
                            while (pageLoading.get() && reloadWaitMs < 15_000L && !outcomeDeferred.isCompleted) {
                                currentCoroutineContext().ensureActive()
                                delay(300L)
                                reloadWaitMs += 300L
                            }
                            continue
                        }
                    }
                    probe == "COUNTDOWN" -> {
                        sawCountdown = true
                        noWidgetElapsedMs = 0L
                        if (!loggedCountdown) {
                            loggedCountdown = true
                            log("[Akirabox] Turnstile validado; gerando link de download...")
                        }
                    }
                    else -> {
                        noWidgetElapsedMs = 0L
                    }
                }
                delay(500L)
                elapsed += 500L
            }

            val outcome = if (outcomeDeferred.isCompleted) outcomeDeferred.await() else null
            when (outcome) {
                null -> {
                    val diag = evaluateJs(webView, INSPECT_AKIRA_DOM_JS)
                    log("Falha em Akirabox: Tempo esgotado aguardando a#download.download-ready. Diag=$diag")
                    classifyTimeoutFailureFromDiag("Akirabox", diag, turnstileOpened = loggedVerify)
                }
                is WebViewOutcome.RateLimited -> {
                    log("[Akirabox] Limite de taxa detectado: ${outcome.reason}")
                    SingleCaptureAttempt.RateLimited(outcome.reason)
                }
                is WebViewOutcome.Unavailable -> {
                    log("[Akirabox] Página retornou: ${outcome.reason}")
                    classifyUnavailableFailure("Akirabox", outcome.reason)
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
                                hostUsed = "Akirabox"
                            )
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message ?: "falha no WebView"
            log("Erro em Akirabox: $msg")
            SingleCaptureAttempt.Failed(FailureCategory.REAL, "EXCECAO_WEBVIEW", "[Akirabox] $msg")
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
        shouldSkipEntry: (MochaFolderEntry) -> Boolean = { false },
        onEntryCaptured: suspend (MochaFolderEntry, CapturedDownload) -> Boolean
    ): FormiguinhaProgress = withContext(Dispatchers.Main) {
        var progress = initialProgress
        var activeDeferred: CompletableDeferred<WebViewOutcome>? = null
        var activeEntry: MochaFolderEntry? = null
        val pageLoading = AtomicBoolean(true)
        val hasOriginHopped = AtomicBoolean(false)

        val originHost = runCatching { Uri.parse(originUrl).host?.lowercase() }.getOrNull().orEmpty()
        val targetHost = runCatching { Uri.parse(mochaUrl).host?.lowercase() }.getOrNull().orEmpty()
        val normalizedOrigin = originUrl.trim().trimEnd('/')
        var currentPageUrl = originUrl.ifBlank { mochaUrl }

        val hostContainer = hostContainerProvider()
        val webContext = hostContainer?.context ?: appContext
        val webView = WebView(webContext)

        fun normalizeFolderFileKey(raw: String): String {
            val decoded = runCatching { Uri.decode(raw) }.getOrDefault(raw)
            return decoded
                .substringBefore('?')
                .substringBefore('#')
                .substringAfterLast('/')
                .trim()
                .replace('+', ' ')
                .replace(Regex("\\s+"), " ")
                .lowercase()
        }

        fun alnumFolderFileKey(raw: String): String {
            return normalizeFolderFileKey(raw)
                .removeSuffix(".pkg")
                .replace(Regex("[^a-z0-9]"), "")
        }

        fun extractCandidateFilename(url: String, contentDisposition: String?): String {
            val disp = extractFilenameFromDisposition(contentDisposition)
            if (disp.isNotBlank()) return disp
            val cleanPath = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
            return runCatching { Uri.decode(cleanPath) }.getOrDefault(cleanPath).trim()
        }

        val lateRawByEntryId = LinkedHashMap<String, Triple<MochaFolderEntry, String, String?>>()
        val succeededEntryIds = HashSet<String>()
        val failedEntryCategories = HashMap<String, FailureCategory>()

        fun completeActive(url: String, contentDisposition: String? = null) {
            val clean = url.trim()
            if (!clean.startsWith("http://", ignoreCase = true) &&
                !clean.startsWith("https://", ignoreCase = true)
            ) return
            if (clean.contains("probe=1", ignoreCase = true)) return
            val def = activeDeferred
            if (isNonPkgDownload(clean, contentDisposition)) {
                val hint = extractFilenameFromDisposition(contentDisposition).ifBlank { clean }
                if (def != null && !def.isCompleted) {
                    def.complete(WebViewOutcome.NonPkg(hint))
                }
                return
            }
            val expected = activeEntry
            val candidateFile = extractCandidateFilename(clean, contentDisposition)
            val candidateAlnum = alnumFolderFileKey(candidateFile)
            val expectedAlnum = expected?.let { alnumFolderFileKey(it.fileName) }.orEmpty()
            if (candidateFile.endsWith(".pkg", ignoreCase = true) &&
                candidateAlnum.isNotBlank() &&
                (expected == null || (expectedAlnum.isNotBlank() && candidateAlnum != expectedAlnum))
            ) {
                val matchedOther = pendingEntries.firstOrNull { alnumFolderFileKey(it.fileName) == candidateAlnum }
                if (matchedOther != null && matchedOther.id !in succeededEntryIds) {
                    lateRawByEntryId[matchedOther.id] = Triple(matchedOther, clean, contentDisposition)
                    log("[Mocha-Pasta] Download atrasado capturado em segundo plano para ${matchedOther.fileName}; reservado para registro.")
                    return
                }
                if (expected != null && allPkgEntries.any { alnumFolderFileKey(it.fileName) == candidateAlnum }) {
                    log("[Mocha-Pasta] Ignorando download duplicado de outro arquivo ($candidateFile) enquanto aguarda ${expected.fileName}.")
                    return
                }
            }
            if (def != null && !def.isCompleted) {
                def.complete(WebViewOutcome.Captured(clean, contentDisposition))
            }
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
                ): Boolean = handleSilentPopupWindow(
                    webContext = webContext,
                    resultMsg = resultMsg,
                    originHost = originHost,
                    targetHost = targetHost
                ) { url, disp -> completeActive(url, disp) }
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
                            <body data-gt-hop="1"><a id="gt_hop" href="$safeHref">Redirecting</a></body>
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
            while ((pageLoading.get() || !hasOriginHopped.get()) && waitLoadMs < 25_000L) {
                currentCoroutineContext().ensureActive()
                delay(300L)
                waitLoadMs += 300L
            }

            var readyWaitMs = 0L
            var folderAvailable = false
            while (readyWaitMs < 20_000L) {
                currentCoroutineContext().ensureActive()
                val probe = evaluateJs(webView, PROBE_FOLDER_READY_JS)
                if (probe == "READY" || probe == "NEED_EXPAND") {
                    folderAvailable = true
                    break
                }
                if (probe == "RATE_LIMITED") {
                    activateMochaCooldown("Slow down a little (pasta)")
                    return@withContext progress.copy(skippedItems = progress.skippedItems + pendingEntries.size)
                }
                if (probe == "UNAVAILABLE") {
                    return@withContext recordFailure(
                        progress,
                        FailureCategory.INEVITABLE,
                        "LINK_MORTO",
                        "[Mocha-Pasta] Pasta indisponível ou vazia."
                    )
                }
                delay(400L)
                readyWaitMs += 400L
            }

            if (!folderAvailable) {
                val diag = evaluateJs(webView, INSPECT_MOCHA_DOM_JS)
                log("[Mocha-Pasta] Conteúdo da pasta não carregou a tempo. Diag=$diag")
                val folderFail = classifyTimeoutFailureFromDiag("Mocha-Pasta", diag)
                return@withContext recordFailure(
                    progress,
                    folderFail.category,
                    folderFail.reasonCode,
                    folderFail.detail.ifBlank { "[Mocha-Pasta] Conteúdo da pasta não carregou a tempo." }
                )
            }

            repeat(4) {
                val expandedNow = evaluateJs(webView, EXPAND_ALL_FOLDERS_JS).toIntOrNull() ?: 0
                if (expandedNow <= 0) return@repeat
                delay(350L)
            }

            val sortedAll = allPkgEntries.sortedBy { it.path.lowercase() }
            val occurrenceById = HashMap<String, Int>()
            val countByName = HashMap<String, Int>()
            for (e in sortedAll) {
                val key = e.fileName.trim().lowercase()
                val occ = countByName.getOrDefault(key, 0)
                occurrenceById[e.id] = occ
                countByName[key] = occ + 1
            }

            var interactiveEntryCount = 0
            for ((idx, entry) in pendingEntries.withIndex()) {
                currentCoroutineContext().ensureActive()

                if (shouldSkipEntry(entry)) {
                    log("[Mocha-Pasta] Pulando ${entry.fileName} (dispensado por regra de prioridade/base).")
                    progress = progress.copy(skippedItems = progress.skippedItems + 1)
                    onProgress(progress)
                    continue
                }

                val preCaptured = lateRawByEntryId.remove(entry.id)
                if (preCaptured != null) {
                    val (_, preUrl, preDisp) = preCaptured
                    log("[Mocha-Pasta] (${idx + 1}/${pendingEntries.size}) ${entry.fileName}: usando download já capturado em segundo plano!")
                    runCatching { CookieManager.getInstance().flush() }
                    val resolvedUrl = resolveDirectRedirectUrl(preUrl, currentPageUrl)
                    val dispName = extractFilenameFromDisposition(preDisp)
                    val finalName = dispName.takeIf { it.isNotBlank() }
                        ?: entry.fileName.takeIf { it.isNotBlank() }
                        ?: URLUtil.guessFileName(resolvedUrl, preDisp, null).trim().ifBlank { "download.pkg" }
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
                        if (ok) {
                            succeededEntryIds.add(entry.id)
                            progress = progress.copy(capturedPkgs = progress.capturedPkgs + 1)
                        } else {
                            failedEntryCategories[entry.id] = FailureCategory.REAL
                            progress = recordFailure(
                                progress,
                                FailureCategory.REAL,
                                "PKG_REDE_OU_SFO",
                                "[Mocha-Pasta] Falha ao registrar ${finalName}."
                            )
                        }
                    }
                    onProgress(progress)
                    continue
                }

                progress = progress.copy(
                    currentStageLabel = "${file.kind.label} (${idx + 1}/${pendingEntries.size}): ${entry.fileName}"
                )
                onProgress(progress)
                log("[Mocha-Pasta] (${idx + 1}/${pendingEntries.size}) ${entry.fileName}...")

                val entryDeferred = CompletableDeferred<WebViewOutcome>()
                activeEntry = entry
                activeDeferred = entryDeferred
                var turnstileOpenedForEntry = false
                val occIndex = occurrenceById[entry.id] ?: 0
                val tapCoordsScript = buildGetFolderEntryTapCoordsJs(entry.fileName, occIndex)
                val clickScript = buildClickFolderEntryJs(entry.fileName, occIndex)

                suspend fun triggerFolderEntryClick(): String {
                    val initialProbe = evaluateJs(webView, tapCoordsScript)
                    if (initialProbe == "TURNSTILE_ALREADY_OPEN" ||
                        initialProbe == "ENTRY_NOT_FOUND" ||
                        initialProbe == "ENTRY_DISABLED"
                    ) {
                        return initialProbe
                    }
                    if (initialProbe.startsWith("TAP|")) {
                        delay(120L)
                        val settled = evaluateJs(webView, tapCoordsScript)
                        if (settled == "TURNSTILE_ALREADY_OPEN" ||
                            settled == "ENTRY_NOT_FOUND" ||
                            settled == "ENTRY_DISABLED"
                        ) {
                            return settled
                        }
                        val target = if (settled.startsWith("TAP|")) settled else initialProbe
                        val coords = target.removePrefix("TAP|").trim()
                        if (coords.contains(',')) {
                            dispatchNativeTapOnWebView(webView, coords)
                            return "TAPPED_FOLDER_ENTRY_$coords"
                        }
                    }
                    return evaluateJs(webView, clickScript)
                }

                val currentInteractiveSlot = interactiveEntryCount
                interactiveEntryCount++
                if (currentInteractiveSlot == 0) {
                    log("[Mocha-Pasta] Aguardando ${MOCHA_PRE_CLICK_DELAY_MS / 1000}s antes do primeiro clique...")
                    val preWait = withTimeoutOrNull(MOCHA_PRE_CLICK_DELAY_MS) { entryDeferred.await() }
                    if (preWait == null) {
                        for (clickIdx in 1..CONSECUTIVE_CLICK_COUNT) {
                            if (entryDeferred.isCompleted) break
                            val res = triggerFolderEntryClick()
                            log("[Mocha-Pasta] Clique $clickIdx/$CONSECUTIVE_CLICK_COUNT (${entry.fileName}): $res")
                            if (res == "TURNSTILE_ALREADY_OPEN") {
                                turnstileOpenedForEntry = true
                                break
                            }
                            if (res == "ENTRY_NOT_FOUND") break
                            if (clickIdx < CONSECUTIVE_CLICK_COUNT) {
                                val early = withTimeoutOrNull(CONSECUTIVE_CLICK_INTERVAL_MS) { entryDeferred.await() }
                                if (early != null) break
                            }
                        }
                    }
                } else {
                    val interEntryDelayMs = if (currentInteractiveSlot == 1) {
                        MOCHA_FOLDER_SECOND_ITEM_DELAY_MS
                    } else {
                        MOCHA_FOLDER_NEXT_ITEM_DELAY_MS
                    }
                    val interWait = withTimeoutOrNull(interEntryDelayMs) { entryDeferred.await() }
                    if (interWait == null) {
                        val subsequentClicks = 2
                        for (clickIdx in 1..subsequentClicks) {
                            if (entryDeferred.isCompleted) break
                            val res = triggerFolderEntryClick()
                            log("[Mocha-Pasta] Clique $clickIdx/$subsequentClicks (${entry.fileName}): $res")
                            if (res == "TURNSTILE_ALREADY_OPEN") {
                                turnstileOpenedForEntry = true
                                break
                            }
                            if (res == "ENTRY_NOT_FOUND") break
                            if (clickIdx < subsequentClicks) {
                                val early = withTimeoutOrNull(CONSECUTIVE_CLICK_INTERVAL_MS) { entryDeferred.await() }
                                if (early != null) break
                                val midProbe = evaluateJs(webView, PROBE_FOLDER_READY_JS)
                                if (midProbe == "TURNSTILE_OPEN") {
                                    turnstileOpenedForEntry = true
                                    break
                                }
                                if (midProbe == "RATE_LIMITED") {
                                    entryDeferred.complete(WebViewOutcome.RateLimited("Slow down a little (pasta)"))
                                    break
                                }
                            }
                        }
                    }
                }

                val outcome = if (entryDeferred.isCompleted) {
                    entryDeferred.await()
                } else {
                    var elapsed = 0L
                    var recovery = 0
                    var loggedModal = turnstileOpenedForEntry
                    while (elapsed < FOLDER_POST_CLICKS_WAIT_MS && !entryDeferred.isCompleted) {
                        currentCoroutineContext().ensureActive()
                        delay(500L)
                        elapsed += 500L
                        if (elapsed % 2_500L == 0L) {
                            val probe = evaluateJs(webView, PROBE_FOLDER_READY_JS)
                            when {
                                probe == "RATE_LIMITED" -> {
                                    entryDeferred.complete(WebViewOutcome.RateLimited("Slow down a little (pasta)"))
                                    break
                                }
                                probe == "TURNSTILE_OPEN" -> {
                                    turnstileOpenedForEntry = true
                                    if (!loggedModal) {
                                        loggedModal = true
                                        log("[Mocha-Pasta] Turnstile aberto para ${entry.fileName}...")
                                    }
                                    if (elapsed == 7_500L || elapsed == 15_000L) {
                                        val coords = evaluateJs(webView, GET_MOCHA_TURNSTILE_TAP_COORDS_JS)
                                        if (coords.isNotBlank()) {
                                            log("[Mocha-Pasta] Toque auxiliar no widget Turnstile ($coords)...")
                                            dispatchNativeTapOnWebView(webView, coords)
                                        }
                                    }
                                }
                                probe == "TURNSTILE_ERR" -> {
                                    turnstileOpenedForEntry = true
                                    log("[Mocha-Pasta] Erro no Turnstile para ${entry.fileName}.")
                                    break
                                }
                                probe == "READY" &&
                                    (elapsed == 7_500L || elapsed == 15_000L) &&
                                    recovery < MAX_EXTRA_RECOVERY_CLICKS -> {
                                    recovery++
                                    val retryRes = triggerFolderEntryClick()
                                    if (retryRes == "ENTRY_DISABLED") {
                                        log("[Mocha-Pasta] Botão em processamento (disabled) para ${entry.fileName}; aguardando resposta...")
                                    } else {
                                        log("[Mocha-Pasta] Clique extra ($recovery/$MAX_EXTRA_RECOVERY_CLICKS): $retryRes")
                                    }
                                    if (retryRes == "TURNSTILE_ALREADY_OPEN") {
                                        turnstileOpenedForEntry = true
                                    }
                                }
                            }
                        }
                    }
                    if (entryDeferred.isCompleted) {
                        entryDeferred.await()
                    } else {
                        val lateForCurrent = lateRawByEntryId.remove(entry.id)
                        if (lateForCurrent != null) {
                            WebViewOutcome.Captured(lateForCurrent.second, lateForCurrent.third)
                        } else {
                            null
                        }
                    }
                }

                activeDeferred = null
                activeEntry = null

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
                            if (ok) {
                                succeededEntryIds.add(entry.id)
                                progress = progress.copy(capturedPkgs = progress.capturedPkgs + 1)
                            } else {
                                failedEntryCategories[entry.id] = FailureCategory.REAL
                                progress = recordFailure(
                                    progress,
                                    FailureCategory.REAL,
                                    "PKG_REDE_OU_SFO",
                                    "[Mocha-Pasta] Falha ao registrar ${finalName}."
                                )
                            }
                        }
                    }
                    is WebViewOutcome.NonPkg -> {
                        log("[Mocha-Pasta] Ignorado (não é PKG): ${outcome.fileNameOrUrl}")
                        progress = progress.copy(skippedItems = progress.skippedItems + 1)
                    }
                    is WebViewOutcome.RateLimited -> {
                        activateMochaCooldown(outcome.reason)
                        val remainingInFolder = pendingEntries.size - idx
                        log("[BLOQUEIO-TEMP | RATE_LIMIT] [Mocha-Pasta] ${outcome.reason} (${remainingInFolder} restante(s) pulado(s)).")
                        progress = progress.copy(skippedItems = progress.skippedItems + remainingInFolder)
                        onProgress(progress)
                        break
                    }
                    else -> {
                        val diag = evaluateJs(webView, INSPECT_MOCHA_DOM_JS)
                        log("[Mocha-Pasta] Timeout/falha em ${entry.fileName}. Diag=$diag")
                        val classified = classifyTimeoutFailureFromDiag(
                            "Mocha-Pasta",
                            diag,
                            turnstileOpened = turnstileOpenedForEntry
                        )
                        when (classified) {
                            is SingleCaptureAttempt.RateLimited -> {
                                activateMochaCooldown(classified.reason)
                                val remainingInFolder = pendingEntries.size - idx
                                log("[BLOQUEIO-TEMP | RATE_LIMIT] [Mocha-Pasta] ${classified.reason} (${remainingInFolder} restante(s) pulado(s)).")
                                progress = progress.copy(skippedItems = progress.skippedItems + remainingInFolder)
                                onProgress(progress)
                                break
                            }
                            is SingleCaptureAttempt.Failed -> {
                                val reason = if (classified.reasonCode == "INTERACAO_BOTAO") {
                                    "PASTA_TRAVADA"
                                } else {
                                    classified.reasonCode
                                }
                                failedEntryCategories[entry.id] = classified.category
                                progress = recordFailure(
                                    progress,
                                    classified.category,
                                    reason,
                                    classified.detail.ifBlank {
                                        "[Mocha-Pasta] Timeout/falha em ${entry.fileName}; seguindo para o próximo."
                                    }
                                )
                            }
                            else -> {
                                failedEntryCategories[entry.id] = FailureCategory.REAL
                                progress = recordFailure(
                                    progress,
                                    FailureCategory.REAL,
                                    "PASTA_TRAVADA",
                                    "[Mocha-Pasta] Timeout/falha em ${entry.fileName}; seguindo para o próximo."
                                )
                            }
                        }
                    }
                }
                onProgress(progress)
                delay(400L)
            }

            if (failedEntryCategories.isNotEmpty() && lateRawByEntryId.isEmpty()) {
                delay(1_200L)
            }
            if (lateRawByEntryId.isNotEmpty()) {
                for ((lateEntry, lateUrl, lateDisp) in lateRawByEntryId.values.toList()) {
                    if (lateEntry.id in succeededEntryIds) continue
                    currentCoroutineContext().ensureActive()
                    runCatching { CookieManager.getInstance().flush() }
                    val resolvedUrl = resolveDirectRedirectUrl(lateUrl, currentPageUrl)
                    val dispName = extractFilenameFromDisposition(lateDisp)
                    val finalName = dispName.takeIf { it.isNotBlank() }
                        ?: lateEntry.fileName.takeIf { it.isNotBlank() }
                        ?: URLUtil.guessFileName(resolvedUrl, lateDisp, null).trim().ifBlank { "download.pkg" }
                    if (hasNonPkgExtension(finalName) || hasNonPkgExtension(resolvedUrl)) {
                        continue
                    }
                    val ok = onEntryCaptured(
                        lateEntry,
                        CapturedDownload(
                            directUrl = resolvedUrl,
                            fileName = finalName,
                            hostUsed = "Mocha"
                        )
                    )
                    if (ok) {
                        succeededEntryIds.add(lateEntry.id)
                        val priorCat = failedEntryCategories.remove(lateEntry.id)
                        progress = when (priorCat) {
                            FailureCategory.INEVITABLE -> progress.copy(
                                capturedPkgs = progress.capturedPkgs + 1,
                                failedItems = (progress.failedItems - 1).coerceAtLeast(0),
                                inevitableFailures = (progress.inevitableFailures - 1).coerceAtLeast(0)
                            )
                            FailureCategory.TEMPORARY_BLOCK -> progress.copy(
                                capturedPkgs = progress.capturedPkgs + 1,
                                failedItems = (progress.failedItems - 1).coerceAtLeast(0),
                                temporaryBlockFailures = (progress.temporaryBlockFailures - 1).coerceAtLeast(0)
                            )
                            FailureCategory.REAL -> progress.copy(
                                capturedPkgs = progress.capturedPkgs + 1,
                                failedItems = (progress.failedItems - 1).coerceAtLeast(0),
                                realFailures = (progress.realFailures - 1).coerceAtLeast(0)
                            )
                            null -> progress.copy(capturedPkgs = progress.capturedPkgs + 1)
                        }
                        log("[Mocha-Pasta] Download atrasado de ${lateEntry.fileName} recuperado e catalogado com sucesso!")
                        onProgress(progress)
                    }
                }
            }
            progress
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Erro na pasta Mocha: ${e.message ?: "falha no WebView"}")
            progress
        } finally {
            activeDeferred = null
            activeEntry = null
            withContext(NonCancellable) {
                runCatching {
                    webView.stopLoading()
                    (webView.parent as? FrameLayout)?.removeView(webView)
                    webView.destroy()
                }
            }
        }
    }

    private suspend fun processDirectFilekeeperUrl(
        filekeeperUrl: String,
        skipAlreadyCataloged: Boolean,
        initialProgress: FormiguinhaProgress
    ): FormiguinhaProgress {
        var progress = initialProgress
        progress = progress.copy(
            currentPageUrl = filekeeperUrl,
            pageNumber = 1,
            postIndexOnPage = 1,
            totalPostsOnPage = 1,
            currentGameTitle = "Filekeeper",
            currentStageLabel = "Inspecionando Filekeeper..."
        )
        onProgress(progress)

        when (val precheck = FilekeeperResolver.inspectShare(filekeeperUrl, filekeeperUrl)) {
            null -> {
                return recordFailure(
                    progress,
                    FailureCategory.REAL,
                    "REDE_HOST",
                    "[Filekeeper-Direto] Falha ao acessar $filekeeperUrl."
                ).copy(processedGames = 1)
            }
            is FilekeeperResolver.PrecheckResult.Unavailable -> {
                val f = classifyUnavailableFailure("Filekeeper-Direto", precheck.reason)
                return recordFailure(
                    progress,
                    f.category,
                    f.reasonCode,
                    "[Filekeeper-Direto] Link indisponível (${precheck.reason}): $filekeeperUrl"
                ).copy(processedGames = 1)
            }
            is FilekeeperResolver.PrecheckResult.SingleFile -> {
                if (!precheck.isPkg) {
                    log("[Filekeeper-Direto] Ignorado (não é PKG): ${precheck.fileName}")
                    return progress.copy(processedGames = 1, skippedItems = progress.skippedItems + 1)
                }
                val entry = FilekeeperResolver.FolderFileEntry(
                    id = precheck.id,
                    fileName = precheck.fileName.ifBlank { "download.pkg" },
                    url = filekeeperUrl,
                    sizeText = "",
                    isPkg = true
                )
                if (skipAlreadyCataloged && isFilekeeperFolderEntryAlreadyCataloged("", filekeeperUrl, entry)) {
                    log("[Filekeeper-Direto] Já catalogado: ${entry.fileName}. Pulando.")
                    return progress.copy(processedGames = 1, skippedItems = progress.skippedItems + 1)
                }

                progress = progress.copy(
                    currentGameTitle = entry.fileName,
                    currentStageLabel = "Capturando PKG..."
                )
                onProgress(progress)

                when (val attempt = resolveFilekeeperLink(filekeeperUrl, filekeeperUrl)) {
                    is SingleCaptureAttempt.Success -> {
                        val dl = attempt.download
                        val reg = withContext(Dispatchers.IO) {
                            runCatching {
                                catalogManager.registerOrUpdateCaptured(
                                    sourceUrl = filekeeperUrl,
                                    directUrl = dl.directUrl,
                                    fileName = dl.fileName
                                )
                            }.getOrNull()
                        }
                        if (reg?.success == true) {
                            log("SUCESSO [Filekeeper-Direto] ${dl.fileName}: ${reg.message}")
                            progress = progress.copy(capturedPkgs = progress.capturedPkgs + 1)
                        } else {
                            progress = recordFailure(
                                progress,
                                FailureCategory.REAL,
                                "PKG_REDE_OU_SFO",
                                "Falha ao registrar [Filekeeper-Direto] ${dl.fileName}: ${reg?.message ?: "erro desconhecido"}"
                            )
                        }
                    }
                    is SingleCaptureAttempt.NonPkgSkipped -> {
                        log("[Filekeeper-Direto] Ignorado (não é PKG): ${attempt.name}")
                        progress = progress.copy(skippedItems = progress.skippedItems + 1)
                    }
                    is SingleCaptureAttempt.RateLimited -> {
                        progress = recordFailure(
                            progress,
                            FailureCategory.TEMPORARY_BLOCK,
                            "RATE_LIMIT",
                            "[Filekeeper-Direto] Limite de taxa: ${attempt.reason}"
                        )
                    }
                    is SingleCaptureAttempt.Failed -> {
                        progress = recordFailure(
                            progress,
                            attempt.category,
                            attempt.reasonCode,
                            attempt.detail.ifBlank { "[Filekeeper-Direto] Falha na captura." }
                        )
                    }
                }
                progress = progress.copy(processedGames = 1)
                onProgress(progress)
                return progress
            }
            is FilekeeperResolver.PrecheckResult.Folder -> {
                log(
                    "[Filekeeper-Direto] Pasta '${precheck.folderTitle}' (${precheck.totalFiles} arquivo(s), " +
                        "${precheck.pkgEntries.size} PKG(s), ${precheck.skippedNonPkgCount} não-PKG ignorado(s))."
                )
                if (precheck.skippedNonPkgCount > 0) {
                    progress = progress.copy(skippedItems = progress.skippedItems + precheck.skippedNonPkgCount)
                    onProgress(progress)
                }

                val sortedPkgs = precheck.pkgEntries.sortedWith(
                    compareBy<FilekeeperResolver.FolderFileEntry> {
                        classifyFileKind(it.fileName, "").priority
                    }.thenBy { it.fileName.lowercase() }
                )
                val pending = if (skipAlreadyCataloged) {
                    sortedPkgs.filter { entry ->
                        val already = isFilekeeperFolderEntryAlreadyCataloged("", filekeeperUrl, entry)
                        if (already) {
                            log("[Filekeeper-Direto] Já catalogado: ${entry.fileName}. Pulando.")
                            progress = progress.copy(skippedItems = progress.skippedItems + 1)
                            onProgress(progress)
                        }
                        !already
                    }
                } else {
                    sortedPkgs
                }

                progress = progress.copy(
                    currentGameTitle = precheck.folderTitle,
                    totalPostsOnPage = pending.size.coerceAtLeast(1)
                )
                onProgress(progress)

                for ((idx, entry) in pending.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val kind = classifyFileKind(entry.fileName, "")
                    progress = progress.copy(
                        postIndexOnPage = idx + 1,
                        currentStageLabel = "${kind.label}: ${entry.fileName}"
                    )
                    onProgress(progress)
                    log("[Filekeeper-Direto] (${idx + 1}/${pending.size}) [${kind.label}] ${entry.fileName}...")

                    when (val attempt = resolveFilekeeperLink(entry.url, filekeeperUrl)) {
                        is SingleCaptureAttempt.Success -> {
                            val dl = attempt.download
                            val reg = withContext(Dispatchers.IO) {
                                runCatching {
                                    catalogManager.registerOrUpdateCaptured(
                                        sourceUrl = filekeeperUrl,
                                        directUrl = dl.directUrl,
                                        fileName = dl.fileName.ifBlank { entry.fileName }
                                    )
                                }.getOrNull()
                            }
                            if (reg?.success == true) {
                                log("SUCESSO [${kind.label}] ${dl.fileName}: ${reg.message}")
                                progress = progress.copy(capturedPkgs = progress.capturedPkgs + 1)
                            } else {
                                progress = recordFailure(
                                    progress,
                                    FailureCategory.REAL,
                                    "PKG_REDE_OU_SFO",
                                    "Falha ao registrar [${kind.label}] ${dl.fileName}: ${reg?.message ?: "erro desconhecido"}"
                                )
                            }
                        }
                        is SingleCaptureAttempt.NonPkgSkipped -> {
                            log("[Filekeeper-Direto] Ignorado (não é PKG): ${attempt.name}")
                            progress = progress.copy(skippedItems = progress.skippedItems + 1)
                        }
                        is SingleCaptureAttempt.RateLimited -> {
                            progress = recordFailure(
                                progress,
                                FailureCategory.TEMPORARY_BLOCK,
                                "RATE_LIMIT",
                                "[Filekeeper-Direto] Limite de taxa em ${entry.fileName}: ${attempt.reason}"
                            )
                        }
                        is SingleCaptureAttempt.Failed -> {
                            progress = recordFailure(
                                progress,
                                attempt.category,
                                attempt.reasonCode,
                                attempt.detail.ifBlank { "[Filekeeper-Direto] Falha ao capturar ${entry.fileName}" }
                            )
                        }
                    }
                    onProgress(progress)
                }

                progress = progress.copy(processedGames = 1)
                onProgress(progress)
                return progress
            }
        }
    }

    private suspend fun resolveFilekeeperLink(
        fileUrl: String,
        refererUrl: String
    ): SingleCaptureAttempt {
        when (val direct = FilekeeperResolver.resolveDirectHttp(fileUrl, refererUrl)) {
            is FilekeeperResolver.DirectResolveResult.Success -> {
                log("[Filekeeper] Capturado via HTTP direto: ${direct.fileName}")
                return SingleCaptureAttempt.Success(
                    CapturedDownload(
                        directUrl = direct.directUrl,
                        fileName = direct.fileName,
                        hostUsed = "Filekeeper"
                    )
                )
            }
            is FilekeeperResolver.DirectResolveResult.NonPkg -> {
                return SingleCaptureAttempt.NonPkgSkipped(direct.fileName)
            }
            is FilekeeperResolver.DirectResolveResult.Unavailable -> {
                log("[Filekeeper] Indisponível: ${direct.reason}")
                return classifyUnavailableFailure("Filekeeper", direct.reason)
            }
            is FilekeeperResolver.DirectResolveResult.NeedsWebView -> {
                log("[Filekeeper] Usando fallback WebView (${direct.reason})...")
                return resolveFilekeeperInWebView(fileUrl, refererUrl)
            }
        }
    }

    private suspend fun resolveFilekeeperInWebView(
        filekeeperUrl: String,
        originUrl: String
    ): SingleCaptureAttempt = withContext(Dispatchers.Main) {
        val outcomeDeferred = CompletableDeferred<WebViewOutcome>()
        val pageLoading = AtomicBoolean(true)
        val hasOriginHopped = AtomicBoolean(false)

        val originHost = runCatching { Uri.parse(originUrl).host?.lowercase() }.getOrNull().orEmpty()
        val targetHost = runCatching { Uri.parse(filekeeperUrl).host?.lowercase() }.getOrNull().orEmpty()
        val normalizedOrigin = originUrl.trim().trimEnd('/')
        var currentPageUrl = filekeeperUrl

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
                override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean = true
                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean = handleSilentPopupWindow(
                    webContext = webContext,
                    resultMsg = resultMsg,
                    originHost = originHost,
                    targetHost = targetHost
                ) { url, disp -> completeDownload(url, disp) }
            }

            webView.setDownloadListener { url, _, contentDisposition, mimeType, _ ->
                if (url.isNullOrBlank()) return@setDownloadListener
                log("[Filekeeper] DownloadListener disparado: $url")
                if (isNonPkgDownload(url, contentDisposition) ||
                    looksLikePkgUrl(url, contentDisposition) ||
                    url.contains("/download", ignoreCase = true) ||
                    url.contains("fetchio", ignoreCase = true) ||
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
                        !normalizedOrigin.equals(filekeeperUrl.trim().trimEnd('/'), ignoreCase = true) &&
                        !hasOriginHopped.get() &&
                        reqUrl.trimEnd('/').equals(normalizedOrigin, ignoreCase = true)
                    ) {
                        val safeHref = org.jsoup.nodes.Entities.escape(filekeeperUrl)
                        val hopHtml = """
                            <!DOCTYPE html>
                            <html>
                            <head><meta name="referrer" content="no-referrer-when-downgrade"></head>
                            <body data-gt-hop="1"><a id="gt_hop" href="$safeHref">Redirecting</a></body>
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
                    if (!isDomainPermitted(urlString, originHost, targetHost)) {
                        log("[Filekeeper] Popup/anúncio bloqueado: $urlString")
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
                        !normalizedOrigin.equals(filekeeperUrl.trim().trimEnd('/'), ignoreCase = true) &&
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
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame == true) pageLoading.set(false)
                }
            }

            if (normalizedOrigin.startsWith("http") &&
                !normalizedOrigin.equals(filekeeperUrl.trim().trimEnd('/'), ignoreCase = true)
            ) {
                webView.loadUrl(originUrl)
            } else {
                hasOriginHopped.set(true)
                webView.loadUrl(filekeeperUrl)
            }

            var waitLoadMs = 0L
            while ((pageLoading.get() || !hasOriginHopped.get()) &&
                waitLoadMs < 25_000L &&
                !outcomeDeferred.isCompleted
            ) {
                currentCoroutineContext().ensureActive()
                delay(300L)
                waitLoadMs += 300L
            }

            var elapsed = 0L
            var clickCount = 0
            var lastClickElapsed = -3_000L
            while (elapsed < 35_000L && !outcomeDeferred.isCompleted) {
                currentCoroutineContext().ensureActive()
                val probe = evaluateJs(webView, PROBE_FILEKEEPER_JS)
                when (probe) {
                    "UNAVAILABLE" -> {
                        outcomeDeferred.complete(WebViewOutcome.Unavailable("Filekeeper indisponível"))
                        break
                    }
                    "READY" -> {
                        if (clickCount < 3 && (elapsed - lastClickElapsed) >= 3_000L) {
                            lastClickElapsed = elapsed
                            clickCount++
                            val clickRes = evaluateJs(webView, CLICK_FILEKEEPER_JS)
                            log("[Filekeeper] Clique $clickCount/3: $clickRes")
                        }
                    }
                    "NEED_VERIFY" -> {
                        if (elapsed == 8_000L || elapsed == 20_000L) {
                            val coords = evaluateJs(webView, GET_AKIRA_TURNSTILE_TAP_COORDS_JS)
                            if (coords.isNotBlank()) dispatchNativeTapOnWebView(webView, coords)
                        }
                    }
                }
                delay(500L)
                elapsed += 500L
            }

            val outcome = if (outcomeDeferred.isCompleted) outcomeDeferred.await() else null
            when (outcome) {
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
                                hostUsed = "Filekeeper"
                            )
                        )
                    }
                }
                is WebViewOutcome.NonPkg -> SingleCaptureAttempt.NonPkgSkipped(outcome.fileNameOrUrl)
                is WebViewOutcome.Unavailable -> {
                    log("[Filekeeper] WebView retornou: ${outcome.reason}")
                    classifyUnavailableFailure("Filekeeper", outcome.reason)
                }
                is WebViewOutcome.RateLimited -> SingleCaptureAttempt.RateLimited(outcome.reason)
                null -> {
                    log("[Filekeeper] Timeout aguardando download no WebView.")
                    SingleCaptureAttempt.Failed(FailureCategory.REAL, "INTERACAO_BOTAO", "[Filekeeper] Timeout aguardando download.")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message ?: "falha no WebView"
            log("Erro em Filekeeper: $msg")
            SingleCaptureAttempt.Failed(FailureCategory.REAL, "EXCECAO_WEBVIEW", "[Filekeeper] $msg")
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

    private fun isDirectVikingAlreadyCataloged(vikingUrl: String): Boolean {
        val cleanOrigin = vikingUrl.trim().trimEnd('/')
        val items = runCatching { catalogManager.getAll() }.getOrDefault(emptyList())
        return items.any { item ->
            item.sourceUrl.trim().trimEnd('/').equals(cleanOrigin, ignoreCase = true)
        }
    }

    private suspend fun processDirectVikingUrl(
        vikingUrl: String,
        skipAlreadyCataloged: Boolean,
        initialProgress: FormiguinhaProgress
    ): FormiguinhaProgress {
        var progress = initialProgress
        progress = progress.copy(
            currentPageUrl = vikingUrl,
            pageNumber = 1,
            postIndexOnPage = 1,
            totalPostsOnPage = 1,
            currentGameTitle = "VikingFile",
            currentStageLabel = "Inspecionando VikingFile..."
        )
        onProgress(progress)

        var precheckName: String? = null
        when (val precheck = VikingFileResolver.inspectFile(vikingUrl)) {
            is VikingFileResolver.PrecheckResult.Unavailable -> {
                val f = classifyUnavailableFailure("VikingFile-Direto", precheck.reason)
                return recordFailure(
                    progress,
                    f.category,
                    f.reasonCode,
                    "[VikingFile-Direto] Link indisponível (${precheck.reason}): $vikingUrl"
                ).copy(processedGames = 1)
            }
            is VikingFileResolver.PrecheckResult.SingleFile -> {
                if (!precheck.isPkg) {
                    log("[VikingFile-Direto] Ignorado (não é PKG): ${precheck.fileName}")
                    return progress.copy(processedGames = 1, skippedItems = progress.skippedItems + 1)
                }
                precheckName = precheck.fileName.takeIf { it.isNotBlank() }
            }
            null -> Unit
        }

        if (skipAlreadyCataloged && isDirectVikingAlreadyCataloged(vikingUrl)) {
            log("[VikingFile-Direto] Já catalogado: ${precheckName ?: vikingUrl}. Pulando.")
            return progress.copy(processedGames = 1, skippedItems = progress.skippedItems + 1)
        }

        progress = progress.copy(
            currentGameTitle = precheckName ?: "VikingFile",
            currentStageLabel = "Capturando PKG via VikingFile..."
        )
        onProgress(progress)

        when (val attempt = resolveVikingInWebView(vikingUrl, precheckName)) {
            is SingleCaptureAttempt.Success -> {
                val dl = attempt.download
                val reg = withContext(Dispatchers.IO) {
                    runCatching {
                        catalogManager.registerOrUpdateCaptured(
                            sourceUrl = vikingUrl,
                            directUrl = dl.directUrl,
                            fileName = dl.fileName
                        )
                    }.getOrNull()
                }
                if (reg?.success == true) {
                    log("SUCESSO [VikingFile-Direto] ${dl.fileName}: ${reg.message}")
                    progress = progress.copy(capturedPkgs = progress.capturedPkgs + 1)
                } else {
                    progress = recordFailure(
                        progress,
                        FailureCategory.REAL,
                        "PKG_REDE_OU_SFO",
                        "Falha ao registrar [VikingFile-Direto] ${dl.fileName}: ${reg?.message ?: "erro desconhecido"}"
                    )
                }
            }
            is SingleCaptureAttempt.NonPkgSkipped -> {
                log("[VikingFile-Direto] Ignorado (não é PKG): ${attempt.name}")
                progress = progress.copy(skippedItems = progress.skippedItems + 1)
            }
            is SingleCaptureAttempt.RateLimited -> {
                progress = recordFailure(
                    progress,
                    FailureCategory.TEMPORARY_BLOCK,
                    "RATE_LIMIT",
                    "[VikingFile-Direto] Limite de taxa: ${attempt.reason}"
                )
            }
            is SingleCaptureAttempt.Failed -> {
                progress = recordFailure(
                    progress,
                    attempt.category,
                    attempt.reasonCode,
                    attempt.detail.ifBlank { "[VikingFile-Direto] Falha na captura." }
                )
            }
        }
        progress = progress.copy(processedGames = 1)
        onProgress(progress)
        return progress
    }

    private suspend fun resolveVikingInWebView(
        vikingUrl: String,
        precheckFileName: String? = null
    ): SingleCaptureAttempt {
        val mirror = VikingFileResolver.resolveMirrorNoReferer(vikingUrl)
        val loadTargetUrl = mirror.resolvedUrl
        val targetHost = mirror.mirrorHost.ifBlank {
            runCatching { Uri.parse(loadTargetUrl).host?.lowercase() }.getOrNull().orEmpty()
        }

        return withContext(Dispatchers.Main) {
            val outcomeDeferred = CompletableDeferred<WebViewOutcome>()
            val pageLoading = AtomicBoolean(true)
            var currentPageUrl = loadTargetUrl

            val hostContainer = hostContainerProvider()
            val webContext = hostContainer?.context ?: appContext
            val webView = WebView(webContext)

            fun completeDownload(url: String, contentDisposition: String? = null) {
                if (outcomeDeferred.isCompleted) return
                val clean = url.trim()
                if (!clean.startsWith("http://", ignoreCase = true) &&
                    !clean.startsWith("https://", ignoreCase = true)
                ) return
                if (clean.contains("probe=1", ignoreCase = true) ||
                    clean.contains("hyperdownloadmanager", ignoreCase = true)
                ) return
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
                    override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean = true
                    override fun onCreateWindow(
                        view: WebView?,
                        isDialog: Boolean,
                        isUserGesture: Boolean,
                        resultMsg: Message?
                    ): Boolean = handleSilentPopupWindow(
                        webContext = webContext,
                        resultMsg = resultMsg,
                        originHost = "",
                        targetHost = targetHost
                    ) { url, disp -> completeDownload(url, disp) }
                }

                webView.setDownloadListener { url, _, contentDisposition, mimeType, _ ->
                    if (url.isNullOrBlank()) return@setDownloadListener
                    log("[VikingFile] DownloadListener disparado: $url")
                    if (isNonPkgDownload(url, contentDisposition) ||
                        looksLikePkgUrl(url, contentDisposition) ||
                        url.contains("/download", ignoreCase = true) ||
                        mimeType.orEmpty().contains("octet-stream", ignoreCase = true)
                    ) {
                        completeDownload(url, contentDisposition)
                    }
                }

                webView.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        val urlString = request?.url?.toString()?.trim().orEmpty()
                        if (urlString.isBlank()) return false
                        if (urlString.contains("hyperdownloadmanager", ignoreCase = true)) {
                            log("[VikingFile] Anúncio bloqueado: $urlString")
                            return true
                        }
                        if (isNonPkgDownload(urlString)) {
                            completeDownload(urlString)
                            return true
                        }
                        if (looksLikePkgUrl(urlString)) {
                            completeDownload(urlString)
                            return true
                        }
                        if (request?.isForMainFrame == false) return false
                        if (urlString.contains("superpsx", ignoreCase = true)) {
                            log("[VikingFile] Redirecionamento para origem bloqueado: $urlString")
                            return true
                        }
                        if (!isDomainPermitted(urlString, "", targetHost)) {
                            log("[VikingFile] Popup/anúncio bloqueado: $urlString")
                            return true
                        }
                        return false
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        pageLoading.set(true)
                        val safeUrl = url.orEmpty()
                        if (safeUrl.contains("hyperdownloadmanager", ignoreCase = true)) {
                            view?.stopLoading()
                            return
                        }
                        if (isNonPkgDownload(safeUrl) || looksLikePkgUrl(safeUrl)) {
                            completeDownload(safeUrl)
                            view?.stopLoading()
                            return
                        }
                        if (safeUrl.isNotBlank() &&
                            (safeUrl.contains("superpsx", ignoreCase = true) ||
                                !isDomainPermitted(safeUrl, "", targetHost))
                        ) {
                            view?.stopLoading()
                            if (currentPageUrl.isNotBlank() && view?.url != currentPageUrl) {
                                view?.loadUrl(currentPageUrl)
                            }
                        }
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        pageLoading.set(false)
                        val safeUrl = url.orEmpty()
                        if (safeUrl.isNotBlank() &&
                            !looksLikePkgUrl(safeUrl) &&
                            !safeUrl.contains("superpsx", ignoreCase = true) &&
                            isDomainPermitted(safeUrl, "", targetHost)
                        ) {
                            currentPageUrl = safeUrl
                        }
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        super.onReceivedError(view, request, error)
                        if (request?.isForMainFrame == true) pageLoading.set(false)
                    }
                }

                // Carrega direto sem Referer para evitar o redirect anti-referer para superpsx.com
                webView.loadUrl(loadTargetUrl)

                var waitLoadMs = 0L
                while (pageLoading.get() && waitLoadMs < 20_000L && !outcomeDeferred.isCompleted) {
                    currentCoroutineContext().ensureActive()
                    delay(300L)
                    waitLoadMs += 300L
                }

                var elapsed = 0L
                var loggedVerify = false
                var loggedGenerating = false
                var captchaErrorRetries = 0
                while (elapsed < AKIRA_WAIT_TIMEOUT_MS && !outcomeDeferred.isCompleted) {
                    currentCoroutineContext().ensureActive()
                    val probe = evaluateJs(webView, VikingFileResolver.PROBE_VIKING_JS)
                    when {
                        probe == "REDIRECTED_ORIGIN" -> {
                            outcomeDeferred.complete(WebViewOutcome.Unavailable("Redirecionado por Referer para SuperPSX"))
                            break
                        }
                        probe == "UNAVAILABLE" -> {
                            outcomeDeferred.complete(WebViewOutcome.Unavailable("Arquivo VikingFile indisponível"))
                            break
                        }
                        probe.startsWith("READY_URL|") -> {
                            val directHref = probe.removePrefix("READY_URL|").trim()
                            log("[VikingFile] Link final capturado em #download-link.")
                            completeDownload(directHref)
                            break
                        }
                        probe.startsWith("CAPTCHA_ERROR|") -> {
                            val errTxt = probe.removePrefix("CAPTCHA_ERROR|").trim()
                            if (captchaErrorRetries < 2) {
                                captchaErrorRetries++
                                log("[VikingFile] $errTxt — recarregando desafio Turnstile (tentativa $captchaErrorRetries/2)...")
                                loggedVerify = false
                                loggedGenerating = false
                                pageLoading.set(true)
                                webView.loadUrl(loadTargetUrl)
                                var reloadWaitMs = 0L
                                while (pageLoading.get() && reloadWaitMs < 12_000L && !outcomeDeferred.isCompleted) {
                                    currentCoroutineContext().ensureActive()
                                    delay(300L)
                                    reloadWaitMs += 300L
                                }
                                continue
                            }
                            outcomeDeferred.complete(WebViewOutcome.Unavailable(errTxt))
                            break
                        }
                        probe == "GENERATING" -> {
                            if (!loggedGenerating) {
                                loggedGenerating = true
                                log("[VikingFile] Turnstile validado; aguardando link em #download-link...")
                            }
                        }
                        probe == "NEED_VERIFY" -> {
                            if (!loggedVerify) {
                                loggedVerify = true
                                log("[VikingFile] Aguardando verificação Turnstile...")
                            }
                            if (elapsed == 8_000L || elapsed == 20_000L) {
                                val coords = evaluateJs(webView, GET_VIKING_TURNSTILE_TAP_COORDS_JS)
                                if (coords.isNotBlank()) {
                                    delay(100L)
                                    val settledCoords = evaluateJs(webView, GET_VIKING_TURNSTILE_TAP_COORDS_JS).ifBlank { coords }
                                    log("[VikingFile] Toque auxiliar no widget Turnstile ($settledCoords)...")
                                    dispatchNativeTapOnWebView(webView, settledCoords)
                                    delay(450L)
                                    if (!outcomeDeferred.isCompleted &&
                                        evaluateJs(webView, VikingFileResolver.PROBE_VIKING_JS) == "NEED_VERIFY"
                                    ) {
                                        val retryCoords = evaluateJs(webView, GET_VIKING_TURNSTILE_TAP_COORDS_JS)
                                            .ifBlank { settledCoords }
                                        log("[VikingFile] Segundo toque auxiliar no Turnstile ($retryCoords)...")
                                        dispatchNativeTapOnWebView(webView, retryCoords)
                                    }
                                }
                            }
                        }
                    }
                    delay(500L)
                    elapsed += 500L
                }

                val outcome = if (outcomeDeferred.isCompleted) outcomeDeferred.await() else null
                when (outcome) {
                    is WebViewOutcome.Captured -> {
                        runCatching { CookieManager.getInstance().flush() }
                        val resolvedUrl = resolveDirectRedirectUrl(outcome.url, "")
                        val dispName = extractFilenameFromDisposition(outcome.contentDisposition)
                        val guessed = URLUtil.guessFileName(resolvedUrl, outcome.contentDisposition, null).trim()
                        val finalName = dispName.takeIf { it.isNotBlank() }
                            ?: guessed.takeIf { it.isNotBlank() && it != "download.bin" }
                            ?: Uri.parse(resolvedUrl).lastPathSegment?.substringBefore('?')?.takeIf { it.isNotBlank() && it.contains('.') }
                            ?: precheckFileName?.takeIf { it.isNotBlank() }
                            ?: "download.pkg"

                        if (hasNonPkgExtension(finalName) || hasNonPkgExtension(resolvedUrl)) {
                            SingleCaptureAttempt.NonPkgSkipped(finalName)
                        } else {
                            SingleCaptureAttempt.Success(
                                CapturedDownload(
                                    directUrl = resolvedUrl,
                                    fileName = finalName,
                                    hostUsed = "VikingFile"
                                )
                            )
                        }
                    }
                    is WebViewOutcome.NonPkg -> SingleCaptureAttempt.NonPkgSkipped(outcome.fileNameOrUrl)
                    is WebViewOutcome.Unavailable -> {
                        log("[VikingFile] Página retornou: ${outcome.reason}")
                        classifyUnavailableFailure("VikingFile", outcome.reason)
                    }
                    is WebViewOutcome.RateLimited -> SingleCaptureAttempt.RateLimited(outcome.reason)
                    null -> {
                        log("[VikingFile] Timeout aguardando Turnstile / #download-link.")
                        if (loggedVerify && !loggedGenerating) {
                            SingleCaptureAttempt.Failed(
                                FailureCategory.TEMPORARY_BLOCK,
                                "CAPTCHA_EXIGIDO",
                                "[VikingFile] Turnstile não concluído a tempo."
                            )
                        } else {
                            SingleCaptureAttempt.Failed(
                                FailureCategory.REAL,
                                "INTERACAO_BOTAO",
                                "[VikingFile] Timeout aguardando #download-link."
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: "falha no WebView"
                log("Erro em VikingFile: $msg")
                SingleCaptureAttempt.Failed(FailureCategory.REAL, "EXCECAO_WEBVIEW", "[VikingFile] $msg")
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
