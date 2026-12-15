package com.gtstore

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Message
import android.os.SystemClock
import android.view.MotionEvent
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.gtstore.agent.FilekeeperResolver
import com.gtstore.agent.FormiguinhaRunManager
import com.gtstore.agent.VikingFileResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.jsoup.nodes.Entities
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

class CatalogLinkAuditWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    @Volatile
    private var mochaCooldownUntilMs: Long = 0L

    @Volatile
    private var mochaCooldownLoggedActive: Boolean = false

    private sealed class AuditOutcome {
        data class Captured(val url: String, val contentDisposition: String?) : AuditOutcome()
        data class NonPkg(val nameOrUrl: String) : AuditOutcome()
        data class Unavailable(val reason: String) : AuditOutcome()
        object RateLimited : AuditOutcome()
    }

    private sealed class MochaAuditCheck {
        data class SingleFile(val fileName: String, val isPkg: Boolean) : MochaAuditCheck()
        object Folder : MochaAuditCheck()
        data class Unavailable(val reason: String) : MochaAuditCheck()
    }

    private sealed class AkiraAuditCheck {
        object SingleFile : AkiraAuditCheck()
        object Folder : AkiraAuditCheck()
        data class Unavailable(val reason: String) : AkiraAuditCheck()
    }

    private data class AuditCapturedPkg(
        val directUrl: String,
        val fileName: String
    )

    companion object {
        private const val CHANNEL_ID = "gtstore_agent_progress"
        private const val NOTIFICATION_ID = 4021

        private const val INITIAL_PRE_CLICK_DELAY_MS = 5_000L
        private const val CONSECUTIVE_CLICK_COUNT = 3
        private const val CONSECUTIVE_CLICK_INTERVAL_MS = 1_500L
        private const val POST_CLICKS_WAIT_MS = 22_000L
        private const val MAX_EXTRA_RECOVERY_CLICKS = 2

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
                if ((document.body && document.body.getAttribute('data-gt-hop') === '1') || document.getElementById('gt_hop')) {
                    return 'WAITING';
                }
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
                    if (title.includes('download manager') || title.includes('direct link') || href.includes('hyperdownloadmanager')) return false;
                    return txt.includes('download') || txt.includes('baixar') || href.includes('.pkg') || href.includes('/download');
                });
                return looseBtn ? 'READY' : 'WAITING';
            })();
        """.trimIndent()

        private val CLICK_HOSTER_BUTTON_JS = """
            (function() {
                if ((document.body && document.body.getAttribute('data-gt-hop') === '1') || document.getElementById('gt_hop')) {
                    return 'NOT_FOUND';
                }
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
                    if (h.includes('hyperdownloadmanager')) return false;
                    return h.includes('.pkg') || h.includes('/download');
                });
                if (byHref) return fireClick(byHref, 'href');
                const byText = all.find(el => {
                    const t = (el.innerText || el.textContent || el.value || '').replace(/\s+/g, ' ').trim().toLowerCase();
                    const title = (el.getAttribute('title') || '').toLowerCase();
                    const href = (el.getAttribute('href') || '').toLowerCase();
                    if (title.includes('download manager') || title.includes('direct link') || href.includes('hyperdownloadmanager')) return false;
                    return t.includes('download') || t.includes('baixar') || t.includes('continue');
                });
                if (byText) return fireClick(byText, 'text');
                return 'NOT_FOUND';
            })();
        """.trimIndent()

        private val PROBE_FOLDER_READY_JS = """
            (function() {
                if ((document.body && document.body.getAttribute('data-gt-hop') === '1') || document.getElementById('gt_hop')) {
                    return 'WAITING';
                }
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

        private val PROBE_AKIRA_JS = """
            (function() {
                if ((document.body && document.body.getAttribute('data-gt-hop') === '1') || document.getElementById('gt_hop')) {
                    return 'WAITING';
                }
                const bodyText = ((document.body && document.body.innerText) || '').toLowerCase();
                if (bodyText.includes('this file is unavailable') ||
                    bodyText.includes('has been deleted') ||
                    bodyText.includes('file not found') ||
                    bodyText.includes('file does not exist')) {
                    return 'UNAVAILABLE';
                }
                const anchor = document.querySelector('a#download') || document.querySelector('#download-button');
                if (anchor) {
                    try { anchor.scrollIntoView({ block: 'center', inline: 'center' }); } catch (e) {}
                }
                const alertEl = document.getElementById('download-alert');
                const alertText = ((alertEl && (alertEl.innerText || alertEl.textContent)) || '').replace(/\s+/g, ' ').trim().toLowerCase();
                const href = ((anchor && anchor.getAttribute('href')) || '').trim();
                const lowerHref = href.toLowerCase();
                const isReadyClass = anchor && anchor.classList && anchor.classList.contains('download-ready');
                const validHref = href && href !== '#' && !lowerHref.startsWith('javascript:') && !lowerHref.includes('hyperdownloadmanager');
                if (isReadyClass && validHref) {
                    return 'READY_URL|' + href;
                }
                if (validHref && !alertText.includes('generating link') && !alertText.includes('preparing') && !alertText.includes('tick the box')) {
                    return 'READY_URL|' + href;
                }
                if (alertText.includes('tick the box') || alertText.includes('verify') || bodyText.includes('tick the box above first')) {
                    return 'NEED_VERIFY';
                }
                if (alertText.includes('generating link') || alertText.includes('preparing')) {
                    return 'COUNTDOWN';
                }
                if (document.querySelector('iframe[src*="challenges.cloudflare.com"]')) {
                    return 'NEED_VERIFY';
                }
                return anchor ? 'READY_CLICK' : 'WAITING';
            })();
        """.trimIndent()

        private val CLICK_AKIRA_DOWNLOAD_JS = """
            (function() {
                if ((document.body && document.body.getAttribute('data-gt-hop') === '1') || document.getElementById('gt_hop')) {
                    return 'NOT_FOUND';
                }
                const candidates = Array.from(document.querySelectorAll('a#download, #download-button, a.download-ready'));
                for (const el of candidates) {
                    const href = (el.getAttribute('href') || '').toLowerCase();
                    if (href.includes('hyperdownloadmanager')) continue;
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
                        return 'CLICKED_AKIRA';
                    } catch (e) {}
                }
                return 'NOT_FOUND';
            })();
        """.trimIndent()

        private val GET_AKIRA_TURNSTILE_TAP_COORDS_JS = """
            (function() {
                const targets = [
                    document.querySelector('iframe[src*="challenges.cloudflare.com"]'),
                    document.querySelector('.cf-turnstile'),
                    document.querySelector('[data-sitekey]'),
                    document.getElementById('download-button'),
                    document.getElementById('download')
                ];
                for (const el of targets) {
                    if (!el) continue;
                    try { el.scrollIntoView({ block: 'center', inline: 'center' }); } catch (e) {}
                    const r = el.getBoundingClientRect();
                    if (r.width > 10 && r.height > 10) {
                        const x = r.left + Math.min(34, r.width * 0.25);
                        const y = r.top + r.height / 2;
                        const vw = window.innerWidth || document.documentElement.clientWidth || 1080;
                        const vh = window.innerHeight || document.documentElement.clientHeight || 1920;
                        return JSON.stringify({ nx: x / vw, ny: y / vh });
                    }
                }
                return '';
            })();
        """.trimIndent()

        private val PROBE_FILEKEEPER_JS = """
            (function() {
                if ((document.body && document.body.getAttribute('data-gt-hop') === '1') || document.getElementById('gt_hop')) {
                    return 'WAITING';
                }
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
                const targets = [
                    document.querySelector('#captcha iframe[src*="challenges.cloudflare.com"]'),
                    document.querySelector('iframe[src*="challenges.cloudflare.com"]'),
                    document.getElementById('captcha')
                ];
                for (const el of targets) {
                    if (!el) continue;
                    try { el.scrollIntoView({ block: 'center', inline: 'center' }); } catch (e) {}
                    const r = el.getBoundingClientRect();
                    if (r.width > 20 && r.height > 20) {
                        const x = r.left + Math.min(34, r.width * 0.14);
                        const y = r.top + r.height / 2;
                        const vw = window.innerWidth || document.documentElement.clientWidth || 1080;
                        const vh = window.innerHeight || document.documentElement.clientHeight || 1920;
                        return JSON.stringify({ nx: x / vw, ny: y / vh });
                    }
                }
                return '';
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

        private fun buildClickFolderEntryJs(fileName: String): String {
            val quotedName = JSONObject.quote(fileName.trim().lowercase())
            return """
                (function() {
                    const bodyText = ((document.body && document.body.innerText) || '').toLowerCase();
                    if (bodyText.includes('protected by cloudflare turnstile') ||
                        document.querySelector('iframe[src*="challenges.cloudflare.com"]')) {
                        return 'TURNSTILE_ALREADY_OPEN';
                    }
                    const targetName = $quotedName;
                    const downloadBtns = Array.from(document.querySelectorAll('button[title="Download"]'));
                    let chosen = null;
                    for (const btn of downloadBtns) {
                        const row = btn.closest('div.flex.items-center') || btn.parentElement;
                        if (!row) continue;
                        const nameEl = row.querySelector('span.flex-1') || row.querySelector('span.truncate');
                        const rowName = ((nameEl && (nameEl.innerText || nameEl.textContent)) || '')
                            .replace(/\s+/g, ' ').trim().toLowerCase();
                        if (rowName === targetName) {
                            chosen = btn;
                            break;
                        }
                    }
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
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (!AgentPreferences.isEnabled(applicationContext)) {
            return@withContext Result.success()
        }

        ensureNotificationChannel()
        promoteToForegroundSafely()

        val source = inputData.getString(AgentScheduler.KEY_SOURCE_URL)
            ?.takeIf { it.isNotBlank() }
            ?: AgentPreferences.sourceUrl(applicationContext)

        val catalogManager = CatalogManager(applicationContext)
        val globalAllowedDomains = loadAllowedDomains(applicationContext)

        AppLogger.writeLogToDownloads(
            applicationContext,
            "[GTSTORE AI] Iniciando revalidação de todas as receitas catalogadas..."
        )

        var shouldReschedule: Boolean

        try {
            val allRecipes = WebActionRecorder.getAllRecipes(applicationContext)
            val total = allRecipes.size
            var checked = 0
            var capturedCount = 0
            var updated = 0

            updateProgressNotification(
                title = "GTSTORE Atualização de Links",
                text = if (total == 0) {
                    "Nenhuma receita catalogada."
                } else {
                    "Preparando revalidação de $total receita(s)..."
                },
                progress = 0,
                max = total.coerceAtLeast(1),
                indeterminate = total == 0,
                ongoing = total > 0
            )

            // Agrupa receitas consecutivas de uma mesma pasta Mocha para aproveitar a sessão Turnstile
            val processedIndices = HashSet<Int>()

            for ((index, recipe) in allRecipes.withIndex()) {
                if (processedIndices.contains(index)) continue

                if (isStopped || !AgentPreferences.isEnabled(applicationContext)) {
                    AppLogger.writeLogToDownloads(
                        applicationContext,
                        "[GTSTORE AI] Worker interrompido; tentando novamente."
                    )
                    updateProgressNotification(
                        title = "GTSTORE Atualização de Links",
                        text = "Revalidação pausada ($checked/$total).",
                        progress = checked,
                        max = total,
                        indeterminate = false,
                        ongoing = false
                    )
                    return@withContext if (AgentPreferences.isEnabled(applicationContext)) Result.retry() else Result.success()
                }

                val originUrl = recipe.sourceUrl.trim()
                val directHosterUrl = findDirectHosterUrl(recipe)
                val folderFileName = extractFolderFileNameFromRef(recipe.mochaRef)
                val isMochaUrl = directHosterUrl != null &&
                    (directHosterUrl.contains("mocha", ignoreCase = true) ||
                        directHosterUrl.contains("/go/mocha", ignoreCase = true))

                if (isMochaUrl && !folderFileName.isNullOrBlank()) {
                    val baseToken = extractMochaToken(directHosterUrl!!).orEmpty()
                    val groupItems = ArrayList<Pair<Int, RecordedActionRecipe>>()
                    for (j in index until allRecipes.size) {
                        if (processedIndices.contains(j)) continue
                        val candidate = allRecipes[j]
                        val candHoster = findDirectHosterUrl(candidate).orEmpty()
                        val candToken = extractMochaToken(candHoster).orEmpty()
                        val candFile = extractFolderFileNameFromRef(candidate.mochaRef)
                        if (candidate.sourceUrl.trim().equals(originUrl, ignoreCase = true) &&
                            baseToken.isNotBlank() &&
                            candToken == baseToken &&
                            !candFile.isNullOrBlank()
                        ) {
                            groupItems.add(j to candidate)
                            processedIndices.add(j)
                        }
                    }

                    val cooldownRemaining = checkMochaCooldownRemainingMinutes()
                    if (cooldownRemaining > 0L) {
                        checked += groupItems.size
                        if (!mochaCooldownLoggedActive) {
                            mochaCooldownLoggedActive = true
                            AppLogger.writeLogToDownloads(
                                applicationContext,
                                "[GTSTORE AI] Mocha em cooldown (${cooldownRemaining} min restantes). Pulando pastas Mocha neste ciclo."
                            )
                        }
                        continue
                    }

                    val precheck = checkMochaShare(directHosterUrl)
                    if (precheck is MochaAuditCheck.Unavailable) {
                        checked += groupItems.size
                        AppLogger.writeLogToDownloads(
                            applicationContext,
                            "[GTSTORE AI] Pasta Mocha indisponível (${precheck.reason}): $originUrl"
                        )
                        continue
                    }

                    updateProgressNotification(
                        title = "GTSTORE Atualização de Links (${checked + 1}/$total)",
                        text = "Pasta Mocha (${groupItems.size} PKG(s)): $originUrl",
                        progress = checked,
                        max = total,
                        indeterminate = false,
                        ongoing = true
                    )

                    val targetFiles = groupItems.map { (_, r) ->
                        extractFolderFileNameFromRef(r.mochaRef) ?: r.steps.lastOrNull()?.text.orEmpty()
                    }

                    val results = runCatching {
                        replayMochaFolderAudit(
                            context = applicationContext,
                            originUrl = originUrl,
                            mochaUrl = directHosterUrl,
                            targetFileNames = targetFiles,
                            globalAllowedDomains = globalAllowedDomains
                        )
                    }.getOrElse { emptyMap() }

                    for ((_, r) in groupItems) {
                        checked++
                        val fileKey = extractFolderFileNameFromRef(r.mochaRef).orEmpty()
                        val cap = results[fileKey]
                        if (cap != null) {
                            capturedCount++
                            val opResult = runCatching {
                                catalogManager.registerOrUpdateCaptured(originUrl, cap.directUrl, cap.fileName)
                            }.getOrNull()
                            if (opResult?.success == true) updated++
                            AppLogger.writeLogToDownloads(
                                applicationContext,
                                "[GTSTORE AI] Pasta [${r.mochaRef}] -> ${if (opResult?.success == true) "ATUALIZADO" else "FALHA"}: ${cap.directUrl}"
                            )
                        } else {
                            AppLogger.writeLogToDownloads(
                                applicationContext,
                                "[GTSTORE AI] Nenhum link PKG capturado na receita [${r.mochaRef}] ($originUrl)"
                            )
                        }
                    }

                    updateProgressNotification(
                        title = "GTSTORE Atualização de Links ($checked/$total)",
                        text = "Pasta concluída ($updated atualizado(s))",
                        progress = checked,
                        max = total,
                        indeterminate = false,
                        ongoing = checked < total
                    )
                    continue
                }

                processedIndices.add(index)
                val refLabel = recipe.mochaRef.ifBlank { recipe.id.take(8) }

                updateProgressNotification(
                    title = "GTSTORE Atualização de Links (${checked + 1}/$total)",
                    text = "Receita [$refLabel]: $originUrl",
                    progress = checked,
                    max = total,
                    indeterminate = false,
                    ongoing = true
                )

                AppLogger.log(
                    "[CatalogLinkAuditWorker] Executando receita ${checked + 1}/$total | ref='$refLabel' | origem='$originUrl' | passos=${recipe.steps.size}"
                )

                checked++

                val capturedList: List<AuditCapturedPkg> = if (directHosterUrl != null) {
                    val isAkira = directHosterUrl.contains("akirabox", ignoreCase = true)
                    val isFilekeeper = FilekeeperResolver.isFilekeeperUrl(directHosterUrl) ||
                        directHosterUrl.contains("filekeeper.net", ignoreCase = true) ||
                        directHosterUrl.contains("/go/filek", ignoreCase = true)
                    val isViking = VikingFileResolver.isVikingUrl(directHosterUrl) ||
                        directHosterUrl.contains("/go/viki", ignoreCase = true)
                    if (isFilekeeper) {
                        val fkCheck = FilekeeperResolver.inspectShare(directHosterUrl, originUrl)
                        when (fkCheck) {
                            is FilekeeperResolver.PrecheckResult.Unavailable -> {
                                AppLogger.writeLogToDownloads(
                                    applicationContext,
                                    "[GTSTORE AI] Filekeeper indisponível (${fkCheck.reason}) para [$refLabel] ($originUrl)"
                                )
                                emptyList()
                            }
                            is FilekeeperResolver.PrecheckResult.SingleFile -> {
                                if (!fkCheck.isPkg) {
                                    AppLogger.writeLogToDownloads(
                                        applicationContext,
                                        "[GTSTORE AI] Ignorado não-PKG (${fkCheck.fileName}) para [$refLabel]"
                                    )
                                    emptyList()
                                } else {
                                    val hit = resolveFilekeeperForAudit(
                                        filekeeperUrl = directHosterUrl,
                                        refererUrl = originUrl,
                                        refLabel = refLabel,
                                        globalAllowedDomains = globalAllowedDomains
                                    )
                                    if (hit != null) listOf(hit) else emptyList()
                                }
                            }
                            is FilekeeperResolver.PrecheckResult.Folder -> {
                                val resolvedFolder = ArrayList<AuditCapturedPkg>()
                                for (entry in fkCheck.pkgEntries) {
                                    if (isStopped || !AgentPreferences.isEnabled(applicationContext)) break
                                    val hit = resolveFilekeeperForAudit(
                                        filekeeperUrl = entry.url,
                                        refererUrl = directHosterUrl,
                                        refLabel = "$refLabel/${entry.fileName}",
                                        globalAllowedDomains = globalAllowedDomains
                                    )
                                    if (hit != null) resolvedFolder.add(hit)
                                }
                                resolvedFolder
                            }
                            null -> {
                                val hit = resolveFilekeeperForAudit(
                                    filekeeperUrl = directHosterUrl,
                                    refererUrl = originUrl,
                                    refLabel = refLabel,
                                    globalAllowedDomains = globalAllowedDomains
                                )
                                if (hit != null) listOf(hit) else emptyList()
                            }
                        }
                    } else if (isAkira) {
                        val akiraCheck = inspectAkiraShare(directHosterUrl)
                        if (akiraCheck is AkiraAuditCheck.Unavailable) {
                            AppLogger.writeLogToDownloads(
                                applicationContext,
                                "[GTSTORE AI] Akirabox indisponível (${akiraCheck.reason}) para [$refLabel] ($originUrl)"
                            )
                            emptyList()
                        } else {
                            val hit = runCatching {
                                replayAkiraViaHop(
                                    context = applicationContext,
                                    originUrl = originUrl,
                                    akiraUrl = directHosterUrl,
                                    globalAllowedDomains = globalAllowedDomains
                                )
                            }.getOrNull()
                            if (hit != null) listOf(hit) else emptyList()
                        }
                    } else if (isViking) {
                        val vkCheck = VikingFileResolver.inspectFile(directHosterUrl)
                        var precheckName: String? = null
                        var unavailableReason: String? = null
                        var nonPkgName: String? = null
                        when (vkCheck) {
                            is VikingFileResolver.PrecheckResult.Unavailable -> {
                                unavailableReason = vkCheck.reason
                            }
                            is VikingFileResolver.PrecheckResult.SingleFile -> {
                                if (!vkCheck.isPkg) {
                                    nonPkgName = vkCheck.fileName
                                } else {
                                    precheckName = vkCheck.fileName.takeIf { it.isNotBlank() }
                                }
                            }
                            null -> Unit
                        }
                        if (unavailableReason != null) {
                            AppLogger.writeLogToDownloads(
                                applicationContext,
                                "[GTSTORE AI] VikingFile indisponível ($unavailableReason) para [$refLabel] ($originUrl)"
                            )
                            emptyList()
                        } else if (nonPkgName != null) {
                            AppLogger.writeLogToDownloads(
                                applicationContext,
                                "[GTSTORE AI] Ignorado não-PKG VikingFile ($nonPkgName) para [$refLabel]"
                            )
                            emptyList()
                        } else {
                            val hit = runCatching {
                                replayVikingInWebView(
                                    context = applicationContext,
                                    vikingUrl = directHosterUrl,
                                    precheckFileName = precheckName,
                                    globalAllowedDomains = globalAllowedDomains
                                )
                            }.getOrNull()
                            if (hit != null) listOf(hit) else emptyList()
                        }
                    } else if (isMochaUrl && checkMochaCooldownRemainingMinutes() > 0L) {
                        val remain = checkMochaCooldownRemainingMinutes()
                        if (!mochaCooldownLoggedActive) {
                            mochaCooldownLoggedActive = true
                            AppLogger.writeLogToDownloads(
                                applicationContext,
                                "[GTSTORE AI] Mocha em cooldown (${remain} min restantes). Pulando receitas Mocha neste ciclo."
                            )
                        }
                        emptyList()
                    } else {
                        val mochaCheck = if (isMochaUrl) {
                            checkMochaShare(directHosterUrl)
                        } else {
                            null
                        }
                        when (mochaCheck) {
                            is MochaAuditCheck.Unavailable -> {
                                AppLogger.writeLogToDownloads(
                                    applicationContext,
                                    "[GTSTORE AI] Mocha indisponível (${mochaCheck.reason}) para [$refLabel] ($originUrl)"
                                )
                                emptyList()
                            }
                            is MochaAuditCheck.SingleFile -> {
                                if (!mochaCheck.isPkg) {
                                    AppLogger.writeLogToDownloads(
                                        applicationContext,
                                        "[GTSTORE AI] Ignorado não-PKG (${mochaCheck.fileName}) para [$refLabel]"
                                    )
                                    emptyList()
                                } else {
                                    val hit = runCatching {
                                        replayHosterViaHop(
                                            context = applicationContext,
                                            originUrl = originUrl,
                                            hostUrl = directHosterUrl,
                                            globalAllowedDomains = globalAllowedDomains
                                        )
                                    }.getOrNull()
                                    if (hit != null) listOf(hit) else emptyList()
                                }
                            }
                            else -> {
                                val hit = runCatching {
                                    replayHosterViaHop(
                                        context = applicationContext,
                                        originUrl = originUrl,
                                        hostUrl = directHosterUrl,
                                        globalAllowedDomains = globalAllowedDomains
                                    )
                                }.getOrNull()
                                if (hit != null) listOf(hit) else emptyList()
                            }
                        }
                    }
                } else {
                    runCatching {
                        replayRecipeStepsFallback(
                            context = applicationContext,
                            sourceUrl = originUrl,
                            recipe = recipe,
                            globalAllowedDomains = globalAllowedDomains
                        )
                    }.getOrElse { err ->
                        AppLogger.writeLogToDownloads(
                            applicationContext,
                            "[GTSTORE AI] Erro no WebView na receita [$refLabel] ($originUrl): ${err.message}"
                        )
                        emptyList()
                    }
                }

                if (capturedList.isNotEmpty()) {
                    capturedCount += capturedList.size
                    for (cap in capturedList) {
                        val opResult = runCatching {
                            catalogManager.registerOrUpdateCaptured(originUrl, cap.directUrl, cap.fileName)
                        }.getOrNull()
                        if (opResult?.success == true) updated++
                        AppLogger.writeLogToDownloads(
                            applicationContext,
                            "[GTSTORE AI] Receita [$refLabel] ($originUrl) -> ${if (opResult?.success == true) "ATUALIZADO" else "FALHA"}: ${cap.directUrl}"
                        )
                    }
                } else {
                    AppLogger.writeLogToDownloads(
                        applicationContext,
                        "[GTSTORE AI] Nenhum link PKG capturado na receita [$refLabel] ($originUrl)"
                    )
                }

                updateProgressNotification(
                    title = "GTSTORE Atualização de Links ($checked/$total)",
                    text = "Concluído [$refLabel] ($updated atualizado(s))",
                    progress = checked,
                    max = total,
                    indeterminate = false,
                    ongoing = checked < total
                )
            }

            if (updated > 0) {
                runCatching {
                    OrderManager.syncCatalogToWorker(catalogManager.getAll(), catalogManager, applicationContext)
                }
            }

            val summary = "Receitas: $checked | links capturados: $capturedCount | atualizados: $updated"
            AgentPreferences.saveRun(applicationContext, summary)
            AppLogger.writeLogToDownloads(applicationContext, "[GTSTORE AI] $summary")

            updateProgressNotification(
                title = "GTSTORE Atualização de Links · Concluído",
                text = "$summary · Próxima em 10h",
                progress = total.coerceAtLeast(1),
                max = total.coerceAtLeast(1),
                indeterminate = false,
                ongoing = false
            )

            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.writeLogToDownloads(
                applicationContext,
                "[GTSTORE AI] Falha na varredura via WebView: ${e.message}"
            )
            updateProgressNotification(
                title = "GTSTORE Atualização de Links · Erro",
                text = e.message ?: "Falha durante a revalidação.",
                progress = 0,
                max = 0,
                indeterminate = false,
                ongoing = false
            )
            Result.retry()
        } finally {
            shouldReschedule = AgentPreferences.isEnabled(applicationContext)
            if (shouldReschedule) {
                withContext(NonCancellable) {
                    AgentScheduler.scheduleNextScan(applicationContext, source)
                    AppLogger.writeLogToDownloads(
                        applicationContext,
                        "[GTSTORE AI] Ciclo concluído. Próxima verificação agendada em 10h."
                    )
                }
            }
        }
    }

    private fun activateMochaCooldown() {
        mochaCooldownUntilMs = System.currentTimeMillis() + 60L * 60_000L
        mochaCooldownLoggedActive = false
        AppLogger.writeLogToDownloads(
            applicationContext,
            "[GTSTORE AI] [Mocha] Rate-limit detectado ('Slow down a little'). Cooldown de 60 min ativado."
        )
    }

    private fun checkMochaCooldownRemainingMinutes(): Long {
        val until = mochaCooldownUntilMs
        if (until <= 0L) return 0L
        val remainingMs = until - System.currentTimeMillis()
        if (remainingMs <= 0L) {
            mochaCooldownUntilMs = 0L
            mochaCooldownLoggedActive = false
            return 0L
        }
        return ((remainingMs + 59_999L) / 60_000L).coerceAtLeast(1L)
    }

    private fun isSupportedHosterUrl(url: String): Boolean {
        val lower = url.trim().lowercase()
        return FilekeeperResolver.isFilekeeperUrl(url) ||
            VikingFileResolver.isVikingUrl(url) ||
            lower.contains("filekeeper.net") ||
            lower.contains("/go/filek") ||
            lower.contains("/go/viki") ||
            lower.contains("mocha.my/share/") ||
            lower.contains("/go/mocha") ||
            lower.contains("akirabox.")
    }

    private fun findDirectHosterUrl(recipe: RecordedActionRecipe): String? {
        for (step in recipe.steps) {
            val href = step.href.trim()
            if (isSupportedHosterUrl(href)) return href
            val pageUrl = step.pageUrl.trim()
            if (isSupportedHosterUrl(pageUrl)) return pageUrl
        }
        val rawRef = recipe.mochaRef.trim().substringBefore('#')
        if (rawRef.isNotBlank() && !rawRef.startsWith("mocha_") && !rawRef.startsWith("http")) {
            return when {
                rawRef.startsWith("filekeeper-folder:") ->
                    "https://filekeeper.net/f/${rawRef.substringAfter(':')}"
                rawRef.startsWith("filekeeper:") ->
                    "https://filekeeper.net/${rawRef.substringAfter(':')}"
                rawRef.startsWith("viking:") ->
                    "https://vikingfile.com/f/${rawRef.substringAfter(':')}"
                rawRef.startsWith("akira:") ->
                    "https://akirabox.com/downloads/${rawRef.substringAfter(':')}"
                else -> "https://mocha.my/share/$rawRef"
            }
        }
        return null
    }

    private fun extractFolderFileNameFromRef(mochaRef: String): String? {
        val idx = mochaRef.indexOf('#')
        if (idx < 0 || idx + 1 >= mochaRef.length) return null
        return mochaRef.substring(idx + 1).trim().takeIf { it.isNotBlank() }
    }

    private fun extractMochaToken(url: String): String? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        val host = uri.host?.lowercase().orEmpty()
        val segments = uri.pathSegments.filter { it.isNotBlank() }
        if (host.contains("mocha")) {
            val shareIdx = segments.indexOfFirst { it.equals("share", ignoreCase = true) }
            return if (shareIdx >= 0 && shareIdx + 1 < segments.size) segments[shareIdx + 1] else segments.lastOrNull()
        }
        val goIdx = segments.indexOfFirst { it.equals("go", ignoreCase = true) }
        if (goIdx >= 0 && goIdx + 2 < segments.size && segments[goIdx + 1].equals("mocha", ignoreCase = true)) {
            return segments[goIdx + 2]
        }
        return null
    }

    private suspend fun checkMochaShare(mochaUrl: String): MochaAuditCheck? = withContext(Dispatchers.IO) {
        val token = extractMochaToken(mochaUrl) ?: return@withContext null
        try {
            val conn = (URL("https://mocha.my/api/shares/$token").openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 8_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", BROWSER_USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
            try {
                val code = conn.responseCode
                if (code in 400..499) return@withContext MochaAuditCheck.Unavailable("HTTP $code")
                if (code !in 200..299) return@withContext null
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val root = JSONObject(body)
                val share = root.optJSONObject("publicShare") ?: root.optJSONObject("share") ?: root
                if (share.optBoolean("dmcaLocked", false)) return@withContext MochaAuditCheck.Unavailable("DMCA")
                if (share.optBoolean("passwordProtected", false)) return@withContext MochaAuditCheck.Unavailable("senha")
                if (share.has("isActive") && !share.optBoolean("isActive", true)) {
                    return@withContext MochaAuditCheck.Unavailable("inativo")
                }
                if (share.optBoolean("isFolder", false)) return@withContext MochaAuditCheck.Folder
                val status = share.optString("status", "")
                if (status.equals("failed", ignoreCase = true)) {
                    return@withContext MochaAuditCheck.Unavailable("status=failed")
                }
                val originalName = share.optString("originalName", "").trim()
                val isPkg = originalName.isBlank() || !hasNonPkgExtension(originalName)
                MochaAuditCheck.SingleFile(originalName, isPkg)
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun inspectAkiraShare(akiraUrl: String): AkiraAuditCheck? = withContext(Dispatchers.IO) {
        try {
            val conn = (URL(akiraUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 10_000
                readTimeout = 10_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", BROWSER_USER_AGENT)
                setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            }
            try {
                val code = conn.responseCode
                if (code == 404 || code == 410) {
                    return@withContext AkiraAuditCheck.Unavailable("HTTP $code")
                }
                if (code !in 200..299) return@withContext null
                val html = conn.inputStream.bufferedReader().use { it.readText() }
                val lower = html.lowercase()
                if (lower.contains("this file is unavailable") ||
                    lower.contains("has been deleted") ||
                    lower.contains("file not found") ||
                    lower.contains("file does not exist")
                ) {
                    return@withContext AkiraAuditCheck.Unavailable("arquivo removido/indisponível")
                }
                if (lower.contains("\"password\":true") || lower.contains("enter password to access")) {
                    return@withContext AkiraAuditCheck.Unavailable("protegido por senha")
                }
                if (Regex("\"items\"\\s*:\\s*\\[\\s*\\{").containsMatchIn(html)) {
                    return@withContext AkiraAuditCheck.Folder
                }
                if (Regex("\"file\"\\s*:\\s*\\{").containsMatchIn(html)) {
                    return@withContext AkiraAuditCheck.SingleFile
                }
                null
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun promoteToForegroundSafely() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                applicationContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("GTSTORE Atualização de Links")
            .setContentText("Iniciando verificação de links do catálogo...")
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        runCatching {
            val foregroundInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ForegroundInfo(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                ForegroundInfo(NOTIFICATION_ID, notification)
            }
            setForeground(foregroundInfo)
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Atualização de Links GTSTORE",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Exibe o progresso da revalidação de links PKG do catálogo"
                    setShowBadge(false)
                }
                manager.createNotificationChannel(channel)
            }
        }
    }

    private fun updateProgressNotification(
        title: String,
        text: String,
        progress: Int,
        max: Int,
        indeterminate: Boolean,
        ongoing: Boolean
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                applicationContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val builder = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (max > 0) {
            builder.setProgress(max, progress, indeterminate)
        } else {
            builder.setProgress(0, 0, false)
        }

        runCatching {
            NotificationManagerCompat.from(applicationContext).notify(NOTIFICATION_ID, builder.build())
        }
    }

    private fun loadAllowedDomains(context: Context): List<String> {
        val prefs = context.getSharedPreferences("GTSTORE_SETTINGS", Context.MODE_PRIVATE)
        val raw = prefs.getString("domain_exceptions", "") ?: ""
        return raw.split(",", "\n")
            .map { it.trim().lowercase() }
            .filter { it.isNotBlank() }
    }

    private fun isDomainPermitted(
        url: String,
        sourceHost: String,
        sessionAllowedHosts: Set<String>,
        globalAllowedDomains: List<String>
    ): Boolean {
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull().orEmpty()
        if (host.isBlank()) return true

        val isSource = sourceHost.isNotEmpty() &&
            (host.contains(sourceHost) || sourceHost.contains(host))

        val isSessionHost = sessionAllowedHosts.any { allowed ->
            allowed.isNotBlank() && (host.contains(allowed) || allowed.contains(host))
        }

        val isAllowed = globalAllowedDomains.any { domain ->
            val cleanDomain = domain.trim().lowercase()
            cleanDomain.isNotBlank() && host.contains(cleanDomain)
        }

        val isCommonCdn = host.contains("superpsx") ||
            host.contains("filekeeper") ||
            host.contains("vikingfile") ||
            host.contains("vik1ngf1le") ||
            host.contains("fetchio") ||
            host.contains("dlproxy") ||
            host.contains("akirabox") ||
            host.contains("mocha") ||
            host.contains("matchaup") ||
            host.contains("zeppla") ||
            host.contains("cloudflare") ||
            host.contains("challenges.cloudflare") ||
            host.contains("hcaptcha")

        return isSource || isSessionHost || isAllowed || isCommonCdn
    }

    private fun isHttpOrHttps(url: String): Boolean {
        return url.startsWith("http://", ignoreCase = true) ||
            url.startsWith("https://", ignoreCase = true)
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
        if (!isHttpOrHttps(url)) return false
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
    private fun createConfiguredWebView(fallbackContext: Context): Pair<WebView, FrameLayout?> {
        val hostContainer = FormiguinhaRunManager.acquireWebHost()
        val webContext = hostContainer?.context ?: fallbackContext
        val webView = WebView(webContext)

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
        return webView to hostContainer
    }

    private suspend fun evaluateJsResult(webView: WebView, script: String): String {
        val deferred = CompletableDeferred<String>()
        webView.evaluateJavascript(script) { value ->
            val unquoted = runCatching {
                if (value == null || value == "null") "" else JSONObject("{\"v\":$value}").optString("v", "")
            }.getOrElse { value?.trim('"').orEmpty() }
            deferred.complete(unquoted)
        }
        return withTimeoutOrNull(3_000L) { deferred.await() } ?: "TIMEOUT"
    }

    private suspend fun replayHosterViaHop(
        context: Context,
        originUrl: String,
        hostUrl: String,
        globalAllowedDomains: List<String>
    ): AuditCapturedPkg? = withContext(Dispatchers.Main) {
        val outcomeDeferred = CompletableDeferred<AuditOutcome>()
        val pageLoading = AtomicBoolean(true)
        val hasOriginHopped = AtomicBoolean(false)
        val originHost = runCatching { Uri.parse(originUrl).host?.lowercase() }.getOrNull().orEmpty()
        val targetHost = runCatching { Uri.parse(hostUrl).host?.lowercase() }.getOrNull().orEmpty()
        val normalizedOrigin = originUrl.trim().trimEnd('/')
        var currentPageUrl = originUrl.ifBlank { hostUrl }
        val sessionAllowedHosts = Collections.synchronizedSet(mutableSetOf<String>()).apply {
            if (originHost.isNotBlank()) add(originHost)
            if (targetHost.isNotBlank()) add(targetHost)
        }

        val (webView, _) = createConfiguredWebView(context)

        fun completeDownload(url: String, contentDisposition: String? = null) {
            if (outcomeDeferred.isCompleted) return
            val clean = url.trim()
            if (!isHttpOrHttps(clean) || clean.contains("probe=1", ignoreCase = true)) return
            if (isNonPkgDownload(clean, contentDisposition)) {
                val hint = extractFilenameFromDisposition(contentDisposition).ifBlank { clean }
                outcomeDeferred.complete(AuditOutcome.NonPkg(hint))
                return
            }
            outcomeDeferred.complete(AuditOutcome.Captured(clean, contentDisposition))
        }

        try {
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
                        val safeHref = Entities.escape(hostUrl)
                        val hopHtml = """
                            <!DOCTYPE html>
                            <html>
                            <head><meta name="referrer" content="no-referrer-when-downgrade"></head>
                            <body data-gt-hop="1"><a id="gt_hop" href="$safeHref">Download</a></body>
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
                    if (urlString.contains("hyperdownloadmanager", ignoreCase = true)) return true
                    if (isNonPkgDownload(urlString) || looksLikePkgUrl(urlString)) {
                        completeDownload(urlString)
                        return true
                    }
                    if (request?.isForMainFrame == false) return false
                    if (urlString.contains("filekeeper.net", ignoreCase = true)) return false
                    return !isDomainPermitted(urlString, originHost, sessionAllowedHosts, globalAllowedDomains)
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
                    val isIntermediate = safeUrl.contains("filekeeper.net", ignoreCase = true)
                    if (safeUrl.isNotBlank() && !isIntermediate &&
                        !isDomainPermitted(safeUrl, originHost, sessionAllowedHosts, globalAllowedDomains)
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
                        isDomainPermitted(safeUrl, originHost, sessionAllowedHosts, globalAllowedDomains)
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
                    if (request?.isForMainFrame == true) pageLoading.set(false)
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
                !outcomeDeferred.isCompleted &&
                !isStopped
            ) {
                delay(300L)
                waitLoadMs += 300L
            }

            var readyWaitMs = 0L
            var turnstileAlreadyOpen = false
            while (readyWaitMs < 20_000L && !outcomeDeferred.isCompleted && !isStopped) {
                val probe = evaluateJsResult(webView, PROBE_HOSTER_BUTTON_JS)
                if (probe == "READY") break
                if (probe == "RATE_LIMITED") {
                    outcomeDeferred.complete(AuditOutcome.RateLimited)
                    break
                }
                if (probe == "TURNSTILE_OPEN") {
                    turnstileAlreadyOpen = true
                    break
                }
                if (probe == "UNAVAILABLE") {
                    outcomeDeferred.complete(AuditOutcome.Unavailable("Link indisponível"))
                    break
                }
                delay(400L)
                readyWaitMs += 400L
            }

            if (!outcomeDeferred.isCompleted && !turnstileAlreadyOpen && !isStopped) {
                val preWait = withTimeoutOrNull(INITIAL_PRE_CLICK_DELAY_MS) { outcomeDeferred.await() }
                if (preWait == null) {
                    for (clickIndex in 1..CONSECUTIVE_CLICK_COUNT) {
                        if (outcomeDeferred.isCompleted || isStopped) break
                        val clickResult = evaluateJsResult(webView, CLICK_HOSTER_BUTTON_JS)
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
                var elapsed = 0L
                var recovery = 0
                while (elapsed < POST_CLICKS_WAIT_MS && !outcomeDeferred.isCompleted && !isStopped) {
                    delay(500L)
                    elapsed += 500L
                    if (elapsed % 2_500L == 0L) {
                        val probe = evaluateJsResult(webView, PROBE_HOSTER_BUTTON_JS)
                        if (probe == "RATE_LIMITED") {
                            outcomeDeferred.complete(AuditOutcome.RateLimited)
                            break
                        }
                        if (probe == "TURNSTILE_ERR") break
                        if (probe == "READY" && recovery < MAX_EXTRA_RECOVERY_CLICKS) {
                            recovery++
                            evaluateJsResult(webView, CLICK_HOSTER_BUTTON_JS)
                        }
                    }
                }
                if (outcomeDeferred.isCompleted) outcomeDeferred.await() else null
            }

            if (outcome is AuditOutcome.RateLimited) {
                activateMochaCooldown()
                return@withContext null
            }
            if (outcome !is AuditOutcome.Captured) return@withContext null

            runCatching { CookieManager.getInstance().flush() }
            val resolvedUrl = resolveDirectRedirectUrl(outcome.url, currentPageUrl)
            val dispName = extractFilenameFromDisposition(outcome.contentDisposition)
            val guessed = URLUtil.guessFileName(resolvedUrl, outcome.contentDisposition, null).trim()
            val fileName = dispName.takeIf { it.isNotBlank() }
                ?: guessed.takeIf { it.isNotBlank() && it != "download.bin" }
                ?: Uri.parse(resolvedUrl).lastPathSegment?.substringBefore('?')?.takeIf { it.isNotBlank() }
                ?: "download.pkg"

            if (hasNonPkgExtension(fileName) || hasNonPkgExtension(resolvedUrl)) return@withContext null
            AuditCapturedPkg(resolvedUrl, fileName)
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

    private fun dispatchNativeTapOnWebView(webView: WebView, nx: Float, ny: Float) {
        val w = webView.width.takeIf { it > 0 } ?: 1080
        val h = webView.height.takeIf { it > 0 } ?: 1920
        val px = (nx.coerceIn(0.02f, 0.98f) * w)
        val py = (ny.coerceIn(0.02f, 0.98f) * h)
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, px, py, 0)
        val up = MotionEvent.obtain(downTime, downTime + 60L, MotionEvent.ACTION_UP, px, py, 0)
        try {
            webView.dispatchTouchEvent(down)
            webView.dispatchTouchEvent(up)
        } finally {
            down.recycle()
            up.recycle()
        }
    }

    private suspend fun replayAkiraViaHop(
        context: Context,
        originUrl: String,
        akiraUrl: String,
        globalAllowedDomains: List<String>
    ): AuditCapturedPkg? = withContext(Dispatchers.Main) {
        val outcomeDeferred = CompletableDeferred<AuditOutcome>()
        val pageLoading = AtomicBoolean(true)
        val hasOriginHopped = AtomicBoolean(false)
        val originHost = runCatching { Uri.parse(originUrl).host?.lowercase() }.getOrNull().orEmpty()
        val targetHost = runCatching { Uri.parse(akiraUrl).host?.lowercase() }.getOrNull().orEmpty()
        val normalizedOrigin = originUrl.trim().trimEnd('/')
        var currentPageUrl = originUrl.ifBlank { akiraUrl }
        val sessionAllowedHosts = Collections.synchronizedSet(mutableSetOf<String>()).apply {
            if (originHost.isNotBlank()) add(originHost)
            if (targetHost.isNotBlank()) add(targetHost)
        }

        val (webView, _) = createConfiguredWebView(context)

        fun completeDownload(url: String, contentDisposition: String? = null) {
            if (outcomeDeferred.isCompleted) return
            val clean = url.trim()
            if (!isHttpOrHttps(clean) || clean.contains("probe=1", ignoreCase = true)) return
            if (clean.contains("hyperdownloadmanager", ignoreCase = true)) return
            if (isNonPkgDownload(clean, contentDisposition)) {
                val hint = extractFilenameFromDisposition(contentDisposition).ifBlank { clean }
                outcomeDeferred.complete(AuditOutcome.NonPkg(hint))
                return
            }
            outcomeDeferred.complete(AuditOutcome.Captured(clean, contentDisposition))
        }

        try {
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
                if (url.isNullOrBlank() || url.contains("hyperdownloadmanager", ignoreCase = true)) return@setDownloadListener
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
                        val safeHref = Entities.escape(akiraUrl)
                        val hopHtml = """
                            <!DOCTYPE html>
                            <html>
                            <head><meta name="referrer" content="no-referrer-when-downgrade"></head>
                            <body data-gt-hop="1"><a id="gt_hop" href="$safeHref">Download</a></body>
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
                    if (urlString.contains("hyperdownloadmanager", ignoreCase = true)) return true
                    if (isNonPkgDownload(urlString) || looksLikePkgUrl(urlString)) {
                        completeDownload(urlString)
                        return true
                    }
                    if (request?.isForMainFrame == false) return false
                    return !isDomainPermitted(urlString, originHost, sessionAllowedHosts, globalAllowedDomains)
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
                        !isDomainPermitted(safeUrl, originHost, sessionAllowedHosts, globalAllowedDomains)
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
                        !safeUrl.trimEnd('/').endsWith("/downloads", ignoreCase = true) &&
                        isDomainPermitted(safeUrl, originHost, sessionAllowedHosts, globalAllowedDomains)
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
                    if (request?.isForMainFrame == true) pageLoading.set(false)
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
                !outcomeDeferred.isCompleted &&
                !isStopped
            ) {
                delay(300L)
                waitLoadMs += 300L
            }

            var elapsed = 0L
            var clickedFirst = false
            var lastClickElapsed = -2_500L
            var clickAttempts = 0
            while (elapsed < 35_000L && !outcomeDeferred.isCompleted && !isStopped) {
                val probe = evaluateJsResult(webView, PROBE_AKIRA_JS)
                when {
                    probe.startsWith("READY_URL|") -> {
                        val direct = probe.removePrefix("READY_URL|").trim()
                        if (isHttpOrHttps(direct)) {
                            completeDownload(direct)
                            break
                        }
                    }
                    probe == "UNAVAILABLE" -> {
                        outcomeDeferred.complete(AuditOutcome.Unavailable("Akirabox indisponível"))
                        break
                    }
                    probe == "READY_CLICK" -> {
                        if (!clickedFirst) {
                            clickedFirst = true
                            delay(2_000L)
                        }
                        if (clickAttempts < 4 && (elapsed - lastClickElapsed) >= 2_500L) {
                            lastClickElapsed = elapsed
                            clickAttempts++
                            evaluateJsResult(webView, CLICK_AKIRA_DOWNLOAD_JS)
                        }
                    }
                    probe == "NEED_VERIFY" -> {
                        if (elapsed == 8_000L || elapsed == 20_000L) {
                            val rawCoords = evaluateJsResult(webView, GET_AKIRA_TURNSTILE_TAP_COORDS_JS)
                            runCatching {
                                if (rawCoords.startsWith("{")) {
                                    val obj = JSONObject(rawCoords)
                                    val nx = obj.optDouble("nx", 0.5).toFloat()
                                    val ny = obj.optDouble("ny", 0.5).toFloat()
                                    dispatchNativeTapOnWebView(webView, nx, ny)
                                }
                            }
                        }
                    }
                }
                delay(500L)
                elapsed += 500L
            }

            val outcome = if (outcomeDeferred.isCompleted) outcomeDeferred.await() else null
            if (outcome !is AuditOutcome.Captured) return@withContext null

            runCatching { CookieManager.getInstance().flush() }
            val resolvedUrl = resolveDirectRedirectUrl(outcome.url, currentPageUrl)
            val dispName = extractFilenameFromDisposition(outcome.contentDisposition)
            val guessed = URLUtil.guessFileName(resolvedUrl, outcome.contentDisposition, null).trim()
            val fileName = dispName.takeIf { it.isNotBlank() }
                ?: guessed.takeIf { it.isNotBlank() && it != "download.bin" }
                ?: Uri.parse(resolvedUrl).lastPathSegment?.substringBefore('?')?.takeIf { it.isNotBlank() }
                ?: "download.pkg"

            if (hasNonPkgExtension(fileName) || hasNonPkgExtension(resolvedUrl)) return@withContext null
            AuditCapturedPkg(resolvedUrl, fileName)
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

    private suspend fun resolveFilekeeperForAudit(
        filekeeperUrl: String,
        refererUrl: String,
        refLabel: String,
        globalAllowedDomains: List<String>
    ): AuditCapturedPkg? {
        when (val direct = FilekeeperResolver.resolveDirectHttp(filekeeperUrl, refererUrl)) {
            is FilekeeperResolver.DirectResolveResult.Success -> {
                return AuditCapturedPkg(direct.directUrl, direct.fileName)
            }
            is FilekeeperResolver.DirectResolveResult.NonPkg -> {
                AppLogger.writeLogToDownloads(
                    applicationContext,
                    "[GTSTORE AI] Ignorado não-PKG Filekeeper (${direct.fileName}) para [$refLabel]"
                )
                return null
            }
            is FilekeeperResolver.DirectResolveResult.Unavailable -> {
                AppLogger.writeLogToDownloads(
                    applicationContext,
                    "[GTSTORE AI] Filekeeper indisponível (${direct.reason}) para [$refLabel]"
                )
                return null
            }
            is FilekeeperResolver.DirectResolveResult.NeedsWebView -> {
                AppLogger.log("[CatalogLinkAuditWorker] Filekeeper fallback WebView para [$refLabel]: ${direct.reason}")
                return runCatching {
                    replayFilekeeperViaHop(
                        context = applicationContext,
                        originUrl = refererUrl,
                        filekeeperUrl = filekeeperUrl,
                        globalAllowedDomains = globalAllowedDomains
                    )
                }.getOrNull()
            }
        }
    }

    private suspend fun replayFilekeeperViaHop(
        context: Context,
        originUrl: String,
        filekeeperUrl: String,
        globalAllowedDomains: List<String>
    ): AuditCapturedPkg? = withContext(Dispatchers.Main) {
        val outcomeDeferred = CompletableDeferred<AuditOutcome>()
        val pageLoading = AtomicBoolean(true)
        val hasOriginHopped = AtomicBoolean(false)
        val originHost = runCatching { Uri.parse(originUrl).host?.lowercase() }.getOrNull().orEmpty()
        val targetHost = runCatching { Uri.parse(filekeeperUrl).host?.lowercase() }.getOrNull().orEmpty()
        val normalizedOrigin = originUrl.trim().trimEnd('/')
        val normalizedTarget = filekeeperUrl.trim().trimEnd('/')
        val shouldHopFromOrigin = normalizedOrigin.startsWith("http") &&
            !normalizedOrigin.equals(normalizedTarget, ignoreCase = true)
        var currentPageUrl = filekeeperUrl
        val sessionAllowedHosts = Collections.synchronizedSet(mutableSetOf<String>()).apply {
            if (originHost.isNotBlank()) add(originHost)
            if (targetHost.isNotBlank()) add(targetHost)
        }

        val (webView, _) = createConfiguredWebView(context)

        fun completeDownload(url: String, contentDisposition: String? = null) {
            if (outcomeDeferred.isCompleted) return
            val clean = url.trim()
            if (!isHttpOrHttps(clean) || clean.contains("probe=1", ignoreCase = true)) return
            if (isNonPkgDownload(clean, contentDisposition)) {
                val hint = extractFilenameFromDisposition(contentDisposition).ifBlank { clean }
                outcomeDeferred.complete(AuditOutcome.NonPkg(hint))
                return
            }
            outcomeDeferred.complete(AuditOutcome.Captured(clean, contentDisposition))
        }

        try {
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
                        shouldHopFromOrigin &&
                        !hasOriginHopped.get() &&
                        reqUrl.trimEnd('/').equals(normalizedOrigin, ignoreCase = true)
                    ) {
                        val safeHref = Entities.escape(filekeeperUrl)
                        val hopHtml = """
                            <!DOCTYPE html>
                            <html>
                            <head><meta name="referrer" content="no-referrer-when-downgrade"></head>
                            <body data-gt-hop="1"><a id="gt_hop" href="$safeHref">Download</a></body>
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
                        completeDownload(urlString)
                        return true
                    }
                    if (request?.isForMainFrame == false) return false
                    return !isDomainPermitted(urlString, originHost, sessionAllowedHosts, globalAllowedDomains)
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
                    if (safeUrl.isNotBlank() &&
                        !isDomainPermitted(safeUrl, originHost, sessionAllowedHosts, globalAllowedDomains)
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
                    if (shouldHopFromOrigin &&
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
                        isDomainPermitted(safeUrl, originHost, sessionAllowedHosts, globalAllowedDomains)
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
                    if (request?.isForMainFrame == true) pageLoading.set(false)
                }
            }

            if (shouldHopFromOrigin) {
                webView.loadUrl(originUrl)
            } else {
                hasOriginHopped.set(true)
                webView.loadUrl(filekeeperUrl)
            }

            var waitLoadMs = 0L
            while ((pageLoading.get() || !hasOriginHopped.get()) &&
                waitLoadMs < 25_000L &&
                !outcomeDeferred.isCompleted &&
                !isStopped
            ) {
                delay(300L)
                waitLoadMs += 300L
            }

            var elapsed = 0L
            var clickCount = 0
            var lastClickElapsed = -3_000L
            while (elapsed < 35_000L && !outcomeDeferred.isCompleted && !isStopped) {
                val probe = evaluateJsResult(webView, PROBE_FILEKEEPER_JS)
                when (probe) {
                    "UNAVAILABLE" -> {
                        outcomeDeferred.complete(AuditOutcome.Unavailable("Filekeeper indisponível"))
                        break
                    }
                    "READY" -> {
                        if (clickCount < 3 && (elapsed - lastClickElapsed) >= 3_000L) {
                            lastClickElapsed = elapsed
                            clickCount++
                            evaluateJsResult(webView, CLICK_FILEKEEPER_JS)
                        }
                    }
                    "NEED_VERIFY" -> {
                        if (elapsed == 8_000L || elapsed == 20_000L) {
                            val rawCoords = evaluateJsResult(webView, GET_AKIRA_TURNSTILE_TAP_COORDS_JS)
                            runCatching {
                                if (rawCoords.startsWith("{")) {
                                    val obj = JSONObject(rawCoords)
                                    val nx = obj.optDouble("nx", 0.5).toFloat()
                                    val ny = obj.optDouble("ny", 0.5).toFloat()
                                    dispatchNativeTapOnWebView(webView, nx, ny)
                                }
                            }
                        }
                    }
                }
                delay(500L)
                elapsed += 500L
            }

            val outcome = if (outcomeDeferred.isCompleted) outcomeDeferred.await() else null
            if (outcome !is AuditOutcome.Captured) return@withContext null

            runCatching { CookieManager.getInstance().flush() }
            val resolvedUrl = resolveDirectRedirectUrl(outcome.url, currentPageUrl)
            val dispName = extractFilenameFromDisposition(outcome.contentDisposition)
            val guessed = URLUtil.guessFileName(resolvedUrl, outcome.contentDisposition, null).trim()
            val fileName = dispName.takeIf { it.isNotBlank() }
                ?: guessed.takeIf { it.isNotBlank() && it != "download.bin" }
                ?: Uri.parse(resolvedUrl).lastPathSegment?.substringBefore('?')?.takeIf { it.isNotBlank() }
                ?: "download.pkg"

            if (hasNonPkgExtension(fileName) || hasNonPkgExtension(resolvedUrl)) return@withContext null
            AuditCapturedPkg(resolvedUrl, fileName)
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

    private suspend fun replayVikingInWebView(
        context: Context,
        vikingUrl: String,
        precheckFileName: String? = null,
        globalAllowedDomains: List<String>
    ): AuditCapturedPkg? {
        val mirror = VikingFileResolver.resolveMirrorNoReferer(vikingUrl)
        val loadTargetUrl = mirror.resolvedUrl
        val targetHost = mirror.mirrorHost.ifBlank {
            runCatching { Uri.parse(loadTargetUrl).host?.lowercase() }.getOrNull().orEmpty()
        }

        return withContext(Dispatchers.Main) {
            val outcomeDeferred = CompletableDeferred<AuditOutcome>()
            val pageLoading = AtomicBoolean(true)
            var currentPageUrl = loadTargetUrl
            val sessionAllowedHosts = Collections.synchronizedSet(mutableSetOf<String>()).apply {
                if (targetHost.isNotBlank()) add(targetHost)
            }

            val (webView, _) = createConfiguredWebView(context)

            fun completeDownload(url: String, contentDisposition: String? = null) {
                if (outcomeDeferred.isCompleted) return
                val clean = url.trim()
                if (!isHttpOrHttps(clean) ||
                    clean.contains("probe=1", ignoreCase = true) ||
                    clean.contains("hyperdownloadmanager", ignoreCase = true)
                ) return
                if (isNonPkgDownload(clean, contentDisposition)) {
                    val hint = extractFilenameFromDisposition(contentDisposition).ifBlank { clean }
                    outcomeDeferred.complete(AuditOutcome.NonPkg(hint))
                    return
                }
                outcomeDeferred.complete(AuditOutcome.Captured(clean, contentDisposition))
            }

            try {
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
                        if (urlString.contains("hyperdownloadmanager", ignoreCase = true)) return true
                        if (isNonPkgDownload(urlString) || looksLikePkgUrl(urlString)) {
                            completeDownload(urlString)
                            return true
                        }
                        if (request?.isForMainFrame == false) return false
                        if (urlString.contains("superpsx", ignoreCase = true)) return true
                        return !isDomainPermitted(urlString, "", sessionAllowedHosts, globalAllowedDomains)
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
                                !isDomainPermitted(safeUrl, "", sessionAllowedHosts, globalAllowedDomains))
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
                            isDomainPermitted(safeUrl, "", sessionAllowedHosts, globalAllowedDomains)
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
                while (pageLoading.get() &&
                    waitLoadMs < 20_000L &&
                    !outcomeDeferred.isCompleted &&
                    !isStopped
                ) {
                    delay(300L)
                    waitLoadMs += 300L
                }

                var elapsed = 0L
                while (elapsed < 35_000L && !outcomeDeferred.isCompleted && !isStopped) {
                    val probe = evaluateJsResult(webView, VikingFileResolver.PROBE_VIKING_JS)
                    when {
                        probe == "REDIRECTED_ORIGIN" -> {
                            outcomeDeferred.complete(AuditOutcome.Unavailable("Redirecionado por Referer para SuperPSX"))
                            break
                        }
                        probe == "UNAVAILABLE" -> {
                            outcomeDeferred.complete(AuditOutcome.Unavailable("VikingFile indisponível"))
                            break
                        }
                        probe.startsWith("READY_URL|") -> {
                            val directHref = probe.removePrefix("READY_URL|").trim()
                            completeDownload(directHref)
                            break
                        }
                        probe.startsWith("CAPTCHA_ERROR|") -> {
                            val errTxt = probe.removePrefix("CAPTCHA_ERROR|").trim()
                            outcomeDeferred.complete(AuditOutcome.Unavailable(errTxt))
                            break
                        }
                        probe == "NEED_VERIFY" -> {
                            if (elapsed == 8_000L || elapsed == 20_000L) {
                                val rawCoords = evaluateJsResult(webView, GET_VIKING_TURNSTILE_TAP_COORDS_JS)
                                runCatching {
                                    if (rawCoords.startsWith("{")) {
                                        val obj = JSONObject(rawCoords)
                                        val nx = obj.optDouble("nx", 0.5).toFloat()
                                        val ny = obj.optDouble("ny", 0.5).toFloat()
                                        dispatchNativeTapOnWebView(webView, nx, ny)
                                    }
                                }
                            }
                        }
                    }
                    delay(500L)
                    elapsed += 500L
                }

                val outcome = if (outcomeDeferred.isCompleted) outcomeDeferred.await() else null
                if (outcome !is AuditOutcome.Captured) return@withContext null

                runCatching { CookieManager.getInstance().flush() }
                val resolvedUrl = resolveDirectRedirectUrl(outcome.url, "")
                val dispName = extractFilenameFromDisposition(outcome.contentDisposition)
                val guessed = URLUtil.guessFileName(resolvedUrl, outcome.contentDisposition, null).trim()
                val fileName = dispName.takeIf { it.isNotBlank() }
                    ?: guessed.takeIf { it.isNotBlank() && it != "download.bin" }
                    ?: Uri.parse(resolvedUrl).lastPathSegment?.substringBefore('?')?.takeIf { it.isNotBlank() && it.contains('.') }
                    ?: precheckFileName?.takeIf { it.isNotBlank() }
                    ?: "download.pkg"

                if (hasNonPkgExtension(fileName) || hasNonPkgExtension(resolvedUrl)) return@withContext null
                AuditCapturedPkg(resolvedUrl, fileName)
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

    private suspend fun replayMochaFolderAudit(
        context: Context,
        originUrl: String,
        mochaUrl: String,
        targetFileNames: List<String>,
        globalAllowedDomains: List<String>
    ): Map<String, AuditCapturedPkg> = withContext(Dispatchers.Main) {
        val results = LinkedHashMap<String, AuditCapturedPkg>()
        var activeDeferred: CompletableDeferred<AuditOutcome>? = null
        val pageLoading = AtomicBoolean(true)
        val hasOriginHopped = AtomicBoolean(false)
        val originHost = runCatching { Uri.parse(originUrl).host?.lowercase() }.getOrNull().orEmpty()
        val targetHost = runCatching { Uri.parse(mochaUrl).host?.lowercase() }.getOrNull().orEmpty()
        val normalizedOrigin = originUrl.trim().trimEnd('/')
        var currentPageUrl = originUrl.ifBlank { mochaUrl }
        val sessionAllowedHosts = Collections.synchronizedSet(mutableSetOf<String>()).apply {
            if (originHost.isNotBlank()) add(originHost)
            if (targetHost.isNotBlank()) add(targetHost)
        }

        val (webView, _) = createConfiguredWebView(context)

        fun completeActive(url: String, contentDisposition: String? = null) {
            val def = activeDeferred ?: return
            if (def.isCompleted) return
            val clean = url.trim()
            if (!isHttpOrHttps(clean) || clean.contains("probe=1", ignoreCase = true)) return
            if (isNonPkgDownload(clean, contentDisposition)) {
                val hint = extractFilenameFromDisposition(contentDisposition).ifBlank { clean }
                def.complete(AuditOutcome.NonPkg(hint))
                return
            }
            def.complete(AuditOutcome.Captured(clean, contentDisposition))
        }

        try {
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
                        val safeHref = Entities.escape(mochaUrl)
                        val hopHtml = """
                            <!DOCTYPE html>
                            <html>
                            <head><meta name="referrer" content="no-referrer-when-downgrade"></head>
                            <body data-gt-hop="1"><a id="gt_hop" href="$safeHref">Download</a></body>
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
                    return !isDomainPermitted(urlString, originHost, sessionAllowedHosts, globalAllowedDomains)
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
                    if (safeUrl.isNotBlank() &&
                        !isDomainPermitted(safeUrl, originHost, sessionAllowedHosts, globalAllowedDomains)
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
                        isDomainPermitted(safeUrl, originHost, sessionAllowedHosts, globalAllowedDomains)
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
                    if (request?.isForMainFrame == true) pageLoading.set(false)
                }
            }

            if (normalizedOrigin.startsWith("http")) {
                webView.loadUrl(originUrl)
            } else {
                hasOriginHopped.set(true)
                webView.loadUrl(mochaUrl)
            }

            var waitLoadMs = 0L
            while ((pageLoading.get() || !hasOriginHopped.get()) && waitLoadMs < 25_000L && !isStopped) {
                delay(300L)
                waitLoadMs += 300L
            }

            var readyWaitMs = 0L
            var ready = false
            while (readyWaitMs < 20_000L && !isStopped) {
                val probe = evaluateJsResult(webView, PROBE_FOLDER_READY_JS)
                if (probe == "RATE_LIMITED") {
                    activateMochaCooldown()
                    return@withContext emptyMap()
                }
                if (probe == "READY" || probe == "NEED_EXPAND") {
                    ready = true
                    break
                }
                if (probe == "UNAVAILABLE") return@withContext emptyMap()
                delay(400L)
                readyWaitMs += 400L
            }
            if (!ready) return@withContext emptyMap()

            repeat(4) {
                val expanded = evaluateJsResult(webView, EXPAND_ALL_FOLDERS_JS).toIntOrNull() ?: 0
                if (expanded <= 0) return@repeat
                delay(350L)
            }

            for ((idx, fileName) in targetFileNames.withIndex()) {
                if (isStopped || checkMochaCooldownRemainingMinutes() > 0L) break
                if (fileName.isBlank()) continue

                val def = CompletableDeferred<AuditOutcome>()
                activeDeferred = def
                val clickScript = buildClickFolderEntryJs(fileName)

                if (idx == 0) {
                    delay(INITIAL_PRE_CLICK_DELAY_MS)
                    for (clickIdx in 1..CONSECUTIVE_CLICK_COUNT) {
                        if (def.isCompleted || isStopped) break
                        val res = evaluateJsResult(webView, clickScript)
                        if (res == "TURNSTILE_ALREADY_OPEN" || res == "ENTRY_NOT_FOUND") break
                        if (clickIdx < CONSECUTIVE_CLICK_COUNT) {
                            val early = withTimeoutOrNull(CONSECUTIVE_CLICK_INTERVAL_MS) { def.await() }
                            if (early != null) break
                        }
                    }
                } else {
                    delay(if (idx == 1) 800L else 400L)
                    evaluateJsResult(webView, clickScript)
                }

                val outcome = if (def.isCompleted) {
                    def.await()
                } else {
                    var elapsed = 0L
                    var recovery = 0
                    while (elapsed < POST_CLICKS_WAIT_MS && !def.isCompleted && !isStopped) {
                        delay(500L)
                        elapsed += 500L
                        if (elapsed % 2_500L == 0L) {
                            val probe = evaluateJsResult(webView, PROBE_FOLDER_READY_JS)
                            if (probe == "RATE_LIMITED") {
                                def.complete(AuditOutcome.RateLimited)
                                break
                            }
                            if (probe == "TURNSTILE_ERR") break
                            if (probe == "READY" && recovery < MAX_EXTRA_RECOVERY_CLICKS) {
                                recovery++
                                evaluateJsResult(webView, clickScript)
                            }
                        }
                    }
                    if (def.isCompleted) def.await() else null
                }
                activeDeferred = null

                if (outcome is AuditOutcome.RateLimited) {
                    activateMochaCooldown()
                    break
                }

                if (outcome is AuditOutcome.Captured) {
                    runCatching { CookieManager.getInstance().flush() }
                    val resolvedUrl = resolveDirectRedirectUrl(outcome.url, currentPageUrl)
                    val dispName = extractFilenameFromDisposition(outcome.contentDisposition)
                    val finalName = dispName.takeIf { it.isNotBlank() } ?: fileName
                    if (!hasNonPkgExtension(finalName) && !hasNonPkgExtension(resolvedUrl)) {
                        results[fileName] = AuditCapturedPkg(resolvedUrl, finalName)
                    }
                }
                delay(400L)
            }
            results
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

    private fun buildReplayStepJs(step: RecordedWebStep): String {
        val stepJson = JSONObject()
            .put("selector", step.selector)
            .put("text", step.text)
            .put("href", step.href)
            .put("tag", step.tag)
            .put("elementIndex", step.elementIndex)

        return """
            (function() {
                const step = $stepJson;
                const bodyText = ((document.body && document.body.innerText) || '').toLowerCase();
                if (bodyText.includes('protected by cloudflare turnstile') ||
                    document.querySelector('iframe[src*="challenges.cloudflare.com"]')) {
                    return 'OK_TURNSTILE_OPEN';
                }
                function isVisible(el) {
                    if (!el) return false;
                    const style = window.getComputedStyle(el);
                    if (style.display === 'none' || style.visibility === 'hidden' || style.opacity === '0') return false;
                    const rect = el.getBoundingClientRect();
                    return rect.width > 0 && rect.height > 0;
                }
                function triggerClick(el, reason) {
                    const target = (el.getAttribute('target') || '').toLowerCase();
                    if (target === '_blank' || target === '_new') {
                        try { el.removeAttribute('target'); } catch (e) {}
                    }
                    try { el.scrollIntoView({ block: 'center', inline: 'center' }); } catch (e) {}
                    try { el.click(); return reason; } catch (e) {}
                    try {
                        el.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true, view: window }));
                        return reason;
                    } catch (e) {}
                    return 'ERR_CLICK';
                }
                if (step.selector) {
                    try {
                        const direct = document.querySelector(step.selector);
                        if (direct && isVisible(direct)) {
                            const title = (direct.getAttribute('title') || '').toLowerCase();
                            if (!title.includes('download manager') && !title.includes('direct link')) {
                                return triggerClick(direct, 'OK_SELECTOR');
                            }
                        }
                    } catch (e) {}
                }
                const candidates = Array.from(document.querySelectorAll('a, button, [role="button"], input[type="button"], input[type="submit"]'))
                    .filter(isVisible);
                if (step.href) {
                    const cleanHref = step.href.split('?')[0];
                    const byHref = candidates.find(el => {
                        const h = (el.href || el.getAttribute('href') || '');
                        return h && (h === step.href || (cleanHref && h.includes(cleanHref)));
                    });
                    if (byHref) return triggerClick(byHref, 'OK_HREF');
                }
                if (step.text) {
                    const targetText = step.text.trim().toLowerCase();
                    const byText = candidates.find(el => {
                        const title = (el.getAttribute('title') || '').toLowerCase();
                        if (title.includes('download manager') || title.includes('direct link')) return false;
                        const t = (el.innerText || el.textContent || el.value || el.getAttribute('aria-label') || el.getAttribute('title') || '')
                            .trim().replace(/\s+/g, ' ').toLowerCase();
                        return t === targetText || (targetText.length >= 4 && t.includes(targetText));
                    });
                    if (byText) return triggerClick(byText, 'OK_TEXT');
                }
                if (step.elementIndex >= 0 && step.elementIndex < candidates.length) {
                    return triggerClick(candidates[step.elementIndex], 'OK_INDEX');
                }
                return 'NOT_FOUND';
            })();
        """.trimIndent()
    }

    private suspend fun replayRecipeStepsFallback(
        context: Context,
        sourceUrl: String,
        recipe: RecordedActionRecipe?,
        globalAllowedDomains: List<String>
    ): List<AuditCapturedPkg> = withContext(Dispatchers.Main) {
        val capturedUrls = Collections.synchronizedList(mutableListOf<Pair<String, String?>>())
        val expectedCount = 1
        val sourceHost = runCatching { Uri.parse(sourceUrl).host?.lowercase() }.getOrNull().orEmpty()
        val sessionAllowedHosts = Collections.synchronizedSet(mutableSetOf<String>()).apply {
            recipe?.allowedHosts?.forEach { h ->
                val clean = h.trim().lowercase()
                if (clean.isNotBlank()) add(clean)
            }
        }

        var currentDisplayUrl = sourceUrl
        var currentPageUrl = sourceUrl
        var isPageLoading = true

        fun registerCaptured(url: String, contentDisposition: String? = null) {
            if (!isHttpOrHttps(url) || url.contains("probe=1", ignoreCase = true)) return
            val clean = url.trim()
            if (isNonPkgDownload(clean, contentDisposition)) return
            if (clean.isNotBlank() && capturedUrls.none { it.first == clean }) {
                capturedUrls.add(clean to contentDisposition)
            }
        }

        val (webView, _) = createConfiguredWebView(context)

        try {
            webView.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean = true
                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean = false
            }

            webView.setDownloadListener(DownloadListener { url, _, contentDisposition, _, _ ->
                if (!url.isNullOrBlank()) registerCaptured(url, contentDisposition)
            })

            webView.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val urlString = request?.url?.toString()?.trim().orEmpty()
                    if (urlString.isBlank()) return false
                    if (isNonPkgDownload(urlString)) return true
                    if (looksLikePkgUrl(urlString)) {
                        currentDisplayUrl = urlString
                        registerCaptured(urlString)
                        return true
                    }
                    if (request?.isForMainFrame == false) return false
                    if (urlString.contains("filekeeper.net", ignoreCase = true)) {
                        currentDisplayUrl = urlString
                        WebActionRecorder.extractHost(urlString)?.let { sessionAllowedHosts.add(it.lowercase()) }
                        return false
                    }
                    if (!isDomainPermitted(urlString, sourceHost, sessionAllowedHosts, globalAllowedDomains)) {
                        return true
                    }
                    WebActionRecorder.extractHost(urlString)?.let { sessionAllowedHosts.add(it.lowercase()) }
                    currentDisplayUrl = urlString
                    return false
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    isPageLoading = true
                    val safeUrl = url.orEmpty()
                    val isNotIntermediate = !safeUrl.contains("filekeeper.net", ignoreCase = true)
                    val isPkg = looksLikePkgUrl(safeUrl)
                    if (safeUrl.isNotBlank() && isNotIntermediate && !isPkg &&
                        !isDomainPermitted(safeUrl, sourceHost, sessionAllowedHosts, globalAllowedDomains)
                    ) {
                        view?.stopLoading()
                        if (currentPageUrl.isNotBlank() && view?.url != currentPageUrl) {
                            view?.loadUrl(currentPageUrl)
                        }
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    isPageLoading = false
                    val safeUrl = url.orEmpty()
                    if (safeUrl.isNotBlank()) {
                        currentDisplayUrl = safeUrl
                        if (!looksLikePkgUrl(safeUrl) &&
                            isDomainPermitted(safeUrl, sourceHost, sessionAllowedHosts, globalAllowedDomains)
                        ) {
                            currentPageUrl = safeUrl
                            WebActionRecorder.extractHost(safeUrl)?.let { sessionAllowedHosts.add(it.lowercase()) }
                        }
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
                    if (request?.isForMainFrame == true) isPageLoading = false
                }
            }

            webView.loadUrl(sourceUrl)
            var initWait = 0L
            while (isPageLoading && initWait < 15_000L && !isStopped) {
                delay(400L)
                initWait += 400L
            }
            delay(800L)

            if (recipe != null && recipe.steps.isNotEmpty()) {
                for ((stepIdx, step) in recipe.steps.withIndex()) {
                    if (capturedUrls.size >= expectedCount || isStopped) break
                    val urlBeforeClick = currentDisplayUrl
                    val isLastStep = stepIdx == recipe.steps.lastIndex
                    if (isLastStep) delay(INITIAL_PRE_CLICK_DELAY_MS)
                    val attempts = if (isLastStep) CONSECUTIVE_CLICK_COUNT else 3
                    for (attempt in 1..attempts) {
                        if (capturedUrls.size >= expectedCount || isStopped) break
                        val res = evaluateJsResult(webView, buildReplayStepJs(step))
                        if (res == "OK_TURNSTILE_OPEN") break
                        if (!isLastStep && res.startsWith("OK_")) break
                        delay(CONSECUTIVE_CLICK_INTERVAL_MS)
                    }
                    var postWait = 0L
                    val maxPost = if (isLastStep) POST_CLICKS_WAIT_MS else 8_000L
                    while (postWait < maxPost && capturedUrls.size < expectedCount && !isStopped) {
                        delay(500L)
                        postWait += 500L
                        if (!isLastStep && !isPageLoading && currentDisplayUrl != urlBeforeClick) {
                            delay(600L)
                            break
                        }
                    }
                }
            }

            runCatching { CookieManager.getInstance().flush() }
            val resultList = ArrayList<AuditCapturedPkg>()
            for ((rawUrl, disp) in capturedUrls.toList()) {
                val resolved = resolveDirectRedirectUrl(rawUrl, currentPageUrl)
                val dispName = extractFilenameFromDisposition(disp)
                val guessed = URLUtil.guessFileName(resolved, disp, null).trim()
                val fileName = dispName.takeIf { it.isNotBlank() }
                    ?: guessed.takeIf { it.isNotBlank() && it != "download.bin" }
                    ?: Uri.parse(resolved).lastPathSegment?.substringBefore('?')?.takeIf { it.isNotBlank() }
                    ?: "download.pkg"
                if (!hasNonPkgExtension(fileName) && !hasNonPkgExtension(resolved)) {
                    resultList.add(AuditCapturedPkg(resolved, fileName))
                }
            }
            resultList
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
