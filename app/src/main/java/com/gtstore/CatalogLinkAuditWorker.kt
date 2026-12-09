package com.gtstore

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Message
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
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.Collections

class CatalogLinkAuditWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        private const val CHANNEL_ID = "gtstore_agent_progress"
        private const val NOTIFICATION_ID = 4021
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

        LocalAIEngine.writeLogToDownloads(
            applicationContext,
            "[GTSTORE AI] Iniciando revalidação via receitas gravadas (fluxo Site A -> Site B)..."
        )

        var shouldReschedule: Boolean

        try {
            val itemsWithSource = catalogManager.getAll()
                .filter { it.sourceUrl.isNotBlank() }
                .distinctBy { it.sourceUrl.trim() }

            val total = itemsWithSource.size
            var checked = 0
            var capturedCount = 0
            var updated = 0

            updateProgressNotification(
                title = "GTSTORE Atualização de Links",
                text = if (total == 0) {
                    "Nenhuma página de origem cadastrada."
                } else {
                    "Preparando revalidação de $total origem(ns)..."
                },
                progress = 0,
                max = total.coerceAtLeast(1),
                indeterminate = total == 0,
                ongoing = total > 0
            )

            for ((index, item) in itemsWithSource.withIndex()) {
                if (isStopped) {
                    LocalAIEngine.writeLogToDownloads(
                        applicationContext,
                        "[GTSTORE AI] Worker interrompido (stopReason=${if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) stopReason else -1}); tentando novamente."
                    )
                    updateProgressNotification(
                        title = "GTSTORE Atualização de Links",
                        text = "Revalidação pausada pelo sistema ($index/$total). Nova tentativa agendada.",
                        progress = index,
                        max = total,
                        indeterminate = false,
                        ongoing = false
                    )
                    return@withContext Result.retry()
                }

                val originUrl = item.sourceUrl.trim()
                val label = item.title.ifBlank { originUrl }
                val recipe = WebActionRecorder.getRecipe(applicationContext, originUrl)

                AppLogger.log(
                    "[CatalogLinkAuditWorker] Item ${index + 1}/$total | title='$label' | originUrl='$originUrl' | hasRecipe=${recipe != null} | steps=${recipe?.steps?.size ?: 0} | expectedPkg=${recipe?.expectedPkgCount ?: 1} | allowedHosts=${recipe?.allowedHosts ?: emptyList()}"
                )

                updateProgressNotification(
                    title = "GTSTORE Atualização de Links (${index + 1}/$total)",
                    text = if (recipe != null) {
                        "Reproduzindo ${recipe.steps.size} passo(s): $label"
                    } else {
                        "Sem receita gravada (modo padrão): $label"
                    },
                    progress = index,
                    max = total,
                    indeterminate = false,
                    ongoing = true
                )

                checked++

                val capturedUrls = runCatching {
                    replayRecipeInWebView(
                        context = applicationContext,
                        sourceUrl = originUrl,
                        recipe = recipe,
                        globalAllowedDomains = globalAllowedDomains
                    )
                }.getOrElse { err ->
                    LocalAIEngine.writeLogToDownloads(
                        applicationContext,
                        "[GTSTORE AI] Erro no WebView em $originUrl: ${err::class.java.simpleName}: ${err.message}"
                    )
                    emptyList()
                }

                if (capturedUrls.isNotEmpty()) {
                    capturedCount += capturedUrls.size
                    for (capturedUrl in capturedUrls) {
                        val guessed = URLUtil.guessFileName(capturedUrl, null, null)
                        val fileName = guessed.trim().takeIf { it.isNotBlank() }
                            ?: runCatching { Uri.parse(capturedUrl).lastPathSegment }
                                .getOrNull()
                                ?.substringBefore('?')
                                ?.takeIf { it.isNotBlank() }
                            ?: "download.pkg"

                        val opResult = runCatching {
                            catalogManager.registerOrUpdateCaptured(originUrl, capturedUrl, fileName)
                        }.getOrNull()

                        if (opResult?.success == true) {
                            updated++
                        }
                        LocalAIEngine.writeLogToDownloads(
                            applicationContext,
                            "[GTSTORE AI] Origem $originUrl -> ${if (opResult?.success == true) "ATUALIZADO" else "FALHA"}: $capturedUrl"
                        )
                    }
                } else {
                    LocalAIEngine.writeLogToDownloads(
                        applicationContext,
                        "[GTSTORE AI] Nenhum link PKG capturado em: $originUrl (receita=${recipe != null})"
                    )
                }

                updateProgressNotification(
                    title = "GTSTORE Atualização de Links (${index + 1}/$total)",
                    text = "Concluído: $label ($updated atualizado(s))",
                    progress = index + 1,
                    max = total,
                    indeterminate = false,
                    ongoing = (index + 1) < total
                )
            }

            if (updated > 0) {
                runCatching {
                    OrderManager.syncCatalogToFirebase(catalogManager.getAll(), catalogManager)
                }
            }

            val summary = "Origens: $checked | links capturados: $capturedCount | atualizados: $updated"
            AgentPreferences.saveRun(applicationContext, summary)
            LocalAIEngine.writeLogToDownloads(applicationContext, "[GTSTORE AI] $summary")

            updateProgressNotification(
                title = "GTSTORE Atualização de Links · Concluído",
                text = "$summary · Próxima em 10h",
                progress = total.coerceAtLeast(1),
                max = total.coerceAtLeast(1),
                indeterminate = false,
                ongoing = false
            )

            Result.success()
        } catch (e: Exception) {
            LocalAIEngine.writeLogToDownloads(
                applicationContext,
                "[GTSTORE AI] Falha na varredura via WebView: ${e::class.java.simpleName}: ${e.message}"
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
                    LocalAIEngine.writeLogToDownloads(
                        applicationContext,
                        "[GTSTORE AI] Ciclo concluído. Próxima verificação agendada em 10h."
                    )
                }
            }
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

        val isCommonCdn = host.contains("filekeeper") ||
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

    private fun looksLikePkgUrl(url: String): Boolean {
        if (!isHttpOrHttps(url)) return false
        val cleanPath = url.substringBefore("?")
        if (cleanPath.endsWith(".pkg", ignoreCase = true)) return true
        val lower = url.lowercase()
        return lower.contains(".pkg?") || lower.contains("%2epkg")
    }

    private fun buildReplayStepJs(step: RecordedWebStep): String {
        val payload = JSONObject().apply {
            put("selector", step.selector)
            put("text", step.text)
            put("href", step.href)
            put("tag", step.tag)
            put("elementIndex", step.elementIndex)
        }.toString()

        return """
            (function() {
                const step = $payload;
                function isVisible(el) {
                    if (!el) return false;
                    const style = window.getComputedStyle(el);
                    if (style.display === 'none' || style.visibility === 'hidden' || style.opacity === '0') return false;
                    const rect = el.getBoundingClientRect();
                    return rect.width > 0 && rect.height > 0;
                }
                function describeEl(el) {
                    if (!el) return '';
                    const href = el.href || el.getAttribute('href') || '';
                    const target = el.getAttribute('target') || '';
                    const onclick = el.getAttribute('onclick') || '';
                    const txt = (el.innerText || el.textContent || el.value || '').trim().replace(/\s+/g, ' ').slice(0, 60);
                    return 'tag=' + (el.tagName || '').toLowerCase() +
                        ' txt="' + txt + '"' +
                        ' href="' + href + '"' +
                        ' target="' + target + '"' +
                        ' onclick="' + onclick.slice(0, 60) + '"';
                }
                function triggerClick(el, mode) {
                    if (!el) return 'ERR_NULL';
                    const info = describeEl(el);
                    const rawTarget = (el.getAttribute('target') || '').toLowerCase();
                    const resolvedHref = el.href || el.getAttribute('href') || '';

                    // Neutraliza target="_blank" para que o WebView navegue na mesma aba mantendo o Referer da página
                    if (rawTarget === '_blank' || rawTarget === '_new') {
                        try { el.removeAttribute('target'); } catch (e) {}
                    }

                    try { el.scrollIntoView({ block: 'center', inline: 'center' }); } catch (e) {}
                    try { el.focus(); } catch (e) {}
                    try {
                        ['pointerdown', 'mousedown', 'mouseup'].forEach(evtName => {
                            el.dispatchEvent(new MouseEvent(evtName, { bubbles: true, cancelable: true, view: window }));
                        });
                    } catch (e) {}
                    try {
                        el.click();
                        return mode + ' | ' + info;
                    } catch (e) {}
                    try {
                        el.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true, view: window }));
                        return mode + '_DISPATCH | ' + info;
                    } catch (e) {}

                    if (resolvedHref && resolvedHref.startsWith('http')) {
                        window.location.href = resolvedHref;
                        return mode + '_LOC_HREF | ' + info;
                    }
                    return 'ERR_CLICK | ' + info;
                }

                // 1. Tenta pelo seletor CSS exato
                if (step.selector) {
                    try {
                        const bySel = document.querySelector(step.selector);
                        if (bySel) {
                            if (isVisible(bySel)) {
                                return triggerClick(bySel, 'OK_SELECTOR');
                            } else {
                                return 'HIDDEN_SELECTOR | ' + describeEl(bySel);
                            }
                        }
                    } catch (e) {}
                }

                const candidates = Array.from(document.querySelectorAll('a, button, [role="button"], input[type="button"], input[type="submit"], [onclick]'));

                // 2. Tenta pelo href exato ou caminho do href
                if (step.href) {
                    const cleanHref = step.href.split('?')[0];
                    const byHref = candidates.find(el => {
                        if (!isVisible(el)) return false;
                        const h = (el.href || el.getAttribute('href') || '');
                        return h && (h === step.href || (cleanHref && h.includes(cleanHref)));
                    });
                    if (byHref) {
                        return triggerClick(byHref, 'OK_HREF');
                    }
                }

                // 3. Tenta pelo texto visível gravado
                if (step.text) {
                    const targetText = step.text.trim().toLowerCase();
                    const byText = candidates.find(el => {
                        if (!isVisible(el)) return false;
                        const t = (el.innerText || el.textContent || el.value || el.getAttribute('aria-label') || el.getAttribute('title') || '').trim().replace(/\s+/g, ' ').toLowerCase();
                        return t === targetText || (targetText.length >= 4 && t.includes(targetText));
                    });
                    if (byText) {
                        return triggerClick(byText, 'OK_TEXT');
                    }
                }

                // 4. Fallback pelo índice do elemento clicável
                if (step.elementIndex >= 0 && step.elementIndex < candidates.length) {
                    const byIdx = candidates[step.elementIndex];
                    if (byIdx && isVisible(byIdx)) {
                        return triggerClick(byIdx, 'OK_INDEX');
                    }
                }

                return 'NOT_FOUND (totalCandidates=' + candidates.length + ', url=' + window.location.href + ')';
            })();
        """.trimIndent()
    }

    private val fallbackClickDownloadJs = """
        (function() {
            const candidates = Array.from(document.querySelectorAll('a, button, [role="button"], input[type="button"], input[type="submit"]'));
            for (const el of candidates) {
                const style = window.getComputedStyle(el);
                if (style.display === 'none' || style.visibility === 'hidden') continue;
                const txt = (el.innerText || el.textContent || el.value || '').toLowerCase();
                const href = (el.getAttribute('href') || '').toLowerCase();
                if (href.includes('.pkg') || txt.includes('download') || txt.includes('baixar') || href.includes('download')) {
                    if ((el.getAttribute('target') || '').toLowerCase() === '_blank') {
                        try { el.removeAttribute('target'); } catch (e) {}
                    }
                    el.click();
                    return 'OK_FALLBACK | href=' + href + ' txt=' + txt.trim().slice(0, 40);
                }
            }
            return 'NOT_FOUND';
        })();
    """.trimIndent()

    private suspend fun evaluateJsResult(webView: WebView, script: String): String {
        val deferred = CompletableDeferred<String>()
        webView.evaluateJavascript(script) { value ->
            deferred.complete(value?.trim('"') ?: "")
        }
        return withTimeoutOrNull(3_000L) { deferred.await() } ?: "TIMEOUT"
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun replayRecipeInWebView(
        context: Context,
        sourceUrl: String,
        recipe: RecordedActionRecipe?,
        globalAllowedDomains: List<String>
    ): List<String> = withContext(Dispatchers.Main) {
        val capturedUrls = Collections.synchronizedList(mutableListOf<String>())
        val expectedCount = recipe?.expectedPkgCount?.coerceAtLeast(1) ?: 1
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

        fun registerCaptured(url: String, originTag: String) {
            if (!isHttpOrHttps(url)) return
            val clean = url.trim()
            if (clean.isNotBlank() && !capturedUrls.contains(clean)) {
                capturedUrls.add(clean)
                AppLogger.log("[CatalogLinkAuditWorker][CAPTURED][$originTag] (${capturedUrls.size}/$expectedCount): $clean")
            }
        }

        val webView = WebView(context).apply {
            val defaultUa = settings.userAgentString
            settings.userAgentString = defaultUa
                .replace("; wv", "")
                .replace("Version/4.0 ", "")
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.loadsImagesAutomatically = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.allowContentAccess = true
            settings.allowFileAccess = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW

            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(this, true)

            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                    AppLogger.log("[CatalogLinkAuditWorker][JS_CONSOLE][${consoleMessage.messageLevel()}] ${consoleMessage.message()}")
                    return true
                }

                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean {
                    AppLogger.log("[CatalogLinkAuditWorker][WINDOW] onCreateWindow disparado (isDialog=$isDialog, isUserGesture=$isUserGesture)")
                    return false
                }
            }

            setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimeType, contentLength ->
                AppLogger.log(
                    "[CatalogLinkAuditWorker][DOWNLOAD] url='$url' | mime='$mimeType' | disp='$contentDisposition' | len=$contentLength"
                )
                if (!url.isNullOrBlank()) {
                    registerCaptured(url, "DownloadListener")
                }
            })

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val urlString = request?.url?.toString()?.trim().orEmpty()
                    val isMainFrame = request?.isForMainFrame ?: true
                    val isRedirect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) request?.isRedirect ?: false else false
                    val method = request?.method.orEmpty()

                    AppLogger.log(
                        "[CatalogLinkAuditWorker][NAV_REQ] mainFrame=$isMainFrame redirect=$isRedirect method=$method url='$urlString'"
                    )

                    if (urlString.isBlank()) return false

                    if (urlString.contains("filekeeper.net", ignoreCase = true)) {
                        currentDisplayUrl = urlString
                        WebActionRecorder.extractHost(urlString)?.let { h ->
                            sessionAllowedHosts.add(h.lowercase())
                        }
                        AppLogger.log("[CatalogLinkAuditWorker][NAV_ALLOW] Intermediário filekeeper permitido: $urlString")
                        return false
                    }

                    if (looksLikePkgUrl(urlString)) {
                        currentDisplayUrl = urlString
                        registerCaptured(urlString, "shouldOverrideUrlLoading")
                        return true
                    }

                    if (!isDomainPermitted(urlString, sourceHost, sessionAllowedHosts, globalAllowedDomains)) {
                        AppLogger.log("[CatalogLinkAuditWorker][NAV_BLOCK] Navegação bloqueada: $urlString")
                        return true
                    }

                    WebActionRecorder.extractHost(urlString)?.let { newHost ->
                        sessionAllowedHosts.add(newHost.lowercase())
                    }

                    currentDisplayUrl = urlString
                    AppLogger.log("[CatalogLinkAuditWorker][NAV_ALLOW] Permitido: $urlString")
                    return false
                }

                override fun onPageStarted(
                    view: WebView?,
                    url: String?,
                    favicon: android.graphics.Bitmap?
                ) {
                    super.onPageStarted(view, url, favicon)
                    isPageLoading = true
                    val safeUrl = url.orEmpty()
                    AppLogger.log("[CatalogLinkAuditWorker][PAGE_START] url='$safeUrl'")

                    val isNotIntermediate = !safeUrl.contains("filekeeper.net", ignoreCase = true)
                    val isPkg = looksLikePkgUrl(safeUrl)

                    if (safeUrl.isNotBlank() && isNotIntermediate && !isPkg &&
                        !isDomainPermitted(safeUrl, sourceHost, sessionAllowedHosts, globalAllowedDomains)
                    ) {
                        AppLogger.log("[CatalogLinkAuditWorker][PAGE_STOP] Domínio não permitido em onPageStarted: '$safeUrl' -> voltando para '$currentPageUrl'")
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
                    AppLogger.log("[CatalogLinkAuditWorker][PAGE_FINISH] url='$safeUrl' | title='${view?.title.orEmpty()}'")

                    if (safeUrl.isNotBlank()) {
                        currentDisplayUrl = safeUrl
                        val isPkg = looksLikePkgUrl(safeUrl)
                        if (!isPkg && isDomainPermitted(safeUrl, sourceHost, sessionAllowedHosts, globalAllowedDomains)) {
                            currentPageUrl = safeUrl
                            WebActionRecorder.extractHost(safeUrl)?.let { h ->
                                sessionAllowedHosts.add(h.lowercase())
                            }
                        }
                    }
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame == true) {
                        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) error?.errorCode else -1
                        val desc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) error?.description else ""
                        AppLogger.log("[CatalogLinkAuditWorker][NET_ERR] code=$code desc='$desc' url='${request.url}'")
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: WebResourceResponse?
                ) {
                    super.onReceivedHttpError(view, request, errorResponse)
                    if (request?.isForMainFrame == true) {
                        AppLogger.log(
                            "[CatalogLinkAuditWorker][HTTP_ERR] status=${errorResponse?.statusCode} reason='${errorResponse?.reasonPhrase}' url='${request.url}'"
                        )
                    }
                }
            }
        }

        try {
            AppLogger.log("[CatalogLinkAuditWorker] Abrindo Site A (origem): $sourceUrl")
            webView.loadUrl(sourceUrl)

            var initWait = 0L
            while (isPageLoading && initWait < 15_000L) {
                delay(400L)
                initWait += 400L
            }
            AppLogger.log(
                "[CatalogLinkAuditWorker][INIT_DONE] waitMs=$initWait loading=$isPageLoading webViewUrl='${webView.url.orEmpty()}' displayUrl='$currentDisplayUrl'"
            )
            delay(800L)

            if (recipe != null && recipe.steps.isNotEmpty()) {
                for ((stepIdx, step) in recipe.steps.withIndex()) {
                    if (capturedUrls.size >= expectedCount) break

                    AppLogger.log(
                        "[CatalogLinkAuditWorker][STEP_BEGIN] ${stepIdx + 1}/${recipe.steps.size} | stepPageUrl='${step.pageUrl}' | expectedNextHost='${step.expectedNextHost}' | tag='${step.tag}' | text='${step.text}' | href='${step.href}' | sel='${step.selector}'"
                    )

                    val stepHost = WebActionRecorder.extractHost(step.pageUrl)?.lowercase()
                    if (!stepHost.isNullOrBlank()) {
                        var hostWait = 0L
                        while (hostWait < 12_000L) {
                            val activeUrl = currentDisplayUrl.ifBlank { webView.url.orEmpty() }
                            val activeHost = WebActionRecorder.extractHost(activeUrl)?.lowercase()
                            if (!isPageLoading && activeHost != null &&
                                (activeHost == stepHost || activeHost.endsWith(".$stepHost") || activeHost.contains(stepHost))
                            ) {
                                break
                            }
                            delay(500L)
                            hostWait += 500L
                        }
                        AppLogger.log(
                            "[CatalogLinkAuditWorker][HOST_CHECK] esperado='$stepHost' | atualUrl='${webView.url.orEmpty()}' | displayUrl='$currentDisplayUrl' | loading=$isPageLoading | waitMs=$hostWait"
                        )
                        delay(700L)
                    }

                    val urlBeforeClick = currentDisplayUrl
                    var clicked = false
                    for (attempt in 1..4) {
                        if (capturedUrls.size >= expectedCount) {
                            clicked = true
                            break
                        }
                        val clickOutcome = evaluateJsResult(webView, buildReplayStepJs(step))
                        AppLogger.log(
                            "[CatalogLinkAuditWorker][CLICK] Passo ${stepIdx + 1}/${recipe.steps.size} (tentativa $attempt): $clickOutcome | target='${step.text.ifBlank { step.selector }}'"
                        )
                        if (clickOutcome.startsWith("OK_")) {
                            clicked = true
                            break
                        }
                        delay(1_200L)
                    }

                    if (!clicked) {
                        AppLogger.log(
                            "[CatalogLinkAuditWorker][STEP_WARN] Elemento do passo ${stepIdx + 1} não encontrado/clicado na página atual (webViewUrl='${webView.url.orEmpty()}', displayUrl='$currentDisplayUrl')."
                        )
                    }

                    var postClickWait = 0L
                    val maxPostWait = if (stepIdx == recipe.steps.lastIndex) 12_000L else 8_000L
                    while (postClickWait < maxPostWait && capturedUrls.size < expectedCount) {
                        delay(500L)
                        postClickWait += 500L
                        if (stepIdx < recipe.steps.lastIndex && !isPageLoading &&
                            currentDisplayUrl != urlBeforeClick && currentDisplayUrl.isNotBlank()
                        ) {
                            delay(600L)
                            break
                        }
                    }

                    // Fallback caso o link clicado tivesse target="_blank" e não tenha navegado sozinho
                    val targetHref = step.href.trim()
                    if (clicked &&
                        stepIdx < recipe.steps.lastIndex &&
                        capturedUrls.size < expectedCount &&
                        !isPageLoading &&
                        currentDisplayUrl == urlBeforeClick &&
                        isHttpOrHttps(targetHref) &&
                        targetHref != urlBeforeClick
                    ) {
                        AppLogger.log(
                            "[CatalogLinkAuditWorker][BLANK_FALLBACK] Clique não mudou URL; abrindo href via window.location.href mantendo Referer: $targetHref"
                        )
                        val escapedHref = JSONObject.quote(targetHref)
                        evaluateJsResult(webView, "window.location.href = $escapedHref; 'NAVIGATING';")
                        var fallbackNavWait = 0L
                        while (fallbackNavWait < 10_000L && (isPageLoading || currentDisplayUrl == urlBeforeClick)) {
                            delay(500L)
                            fallbackNavWait += 500L
                        }
                        delay(700L)
                    }

                    AppLogger.log(
                        "[CatalogLinkAuditWorker][STEP_END] ${stepIdx + 1}/${recipe.steps.size} | postWaitMs=$postClickWait | loading=$isPageLoading | webViewUrl='${webView.url.orEmpty()}' | displayUrl='$currentDisplayUrl' | captured=${capturedUrls.size}/$expectedCount"
                    )
                }
            } else {
                withTimeoutOrNull(20_000L) {
                    var elapsed = 0L
                    while (capturedUrls.isEmpty()) {
                        if (!isPageLoading) {
                            val res = evaluateJsResult(webView, fallbackClickDownloadJs)
                            AppLogger.log("[CatalogLinkAuditWorker][FALLBACK] elapsed=${elapsed}ms res=$res url='${webView.url.orEmpty()}'")
                        }
                        delay(2_000L)
                        elapsed += 2_000L
                    }
                }
            }

            var finalGrace = 0L
            while (capturedUrls.size < expectedCount && finalGrace < 8_000L) {
                delay(500L)
                finalGrace += 500L
            }

            AppLogger.log(
                "[CatalogLinkAuditWorker][SUMMARY_ITEM] origin='$sourceUrl' | captured=${capturedUrls.size}/$expectedCount | finalWebViewUrl='${webView.url.orEmpty()}' | finalDisplayUrl='$currentDisplayUrl'"
            )
            capturedUrls.toList()
        } finally {
            withContext(NonCancellable) {
                runCatching {
                    webView.stopLoading()
                    webView.destroy()
                }
            }
        }
    }
}
