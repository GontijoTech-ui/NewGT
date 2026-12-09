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
import android.webkit.DownloadListener
import android.webkit.WebResourceRequest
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
        val allowedDomains = loadAllowedDomains(applicationContext)

        LocalAIEngine.writeLogToDownloads(
            applicationContext,
            "[GTSTORE AI] Iniciando varredura direta nas sourceUrls via WebView..."
        )

        var shouldReschedule = AgentPreferences.isEnabled(applicationContext)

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
                        "[GTSTORE AI] Worker interrompido; tentando novamente."
                    )
                    updateProgressNotification(
                        title = "GTSTORE Atualização de Links",
                        text = "Revalidação pausada pelo sistema (${index}/$total). Nova tentativa agendada.",
                        progress = index,
                        max = total,
                        indeterminate = false,
                        ongoing = false
                    )
                    return@withContext Result.retry()
                }

                val originUrl = item.sourceUrl.trim()
                val label = item.title.ifBlank { originUrl }

                updateProgressNotification(
                    title = "GTSTORE Atualização de Links (${index + 1}/$total)",
                    text = "Revalidando: $label",
                    progress = index,
                    max = total,
                    indeterminate = false,
                    ongoing = true
                )

                checked++

                val capturedUrl = runCatching {
                    capturePkgFromSourceWebView(
                        context = applicationContext,
                        sourceUrl = originUrl,
                        allowedDomains = allowedDomains
                    )
                }.getOrElse { err ->
                    LocalAIEngine.writeLogToDownloads(
                        applicationContext,
                        "[GTSTORE AI] Erro no WebView em $originUrl: ${err.message}"
                    )
                    null
                }

                if (!capturedUrl.isNullOrBlank()) {
                    capturedCount++
                    val fileName = runCatching {
                        Uri.parse(capturedUrl).lastPathSegment
                    }.getOrNull()
                        ?.substringBefore('?')
                        ?.takeIf { it.isNotBlank() }
                        ?: "update.pkg"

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
                } else {
                    LocalAIEngine.writeLogToDownloads(
                        applicationContext,
                        "[GTSTORE AI] Nenhum link PKG capturado em: $originUrl"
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

    private fun isDomainAllowed(url: String, sourceHost: String?, allowedDomains: List<String>): Boolean {
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull() ?: return false
        if (sourceHost != null && (host == sourceHost || host.endsWith(".$sourceHost"))) return true
        return allowedDomains.any { domain -> host == domain || host.endsWith(".$domain") }
    }

    private fun looksLikePkgUrl(url: String): Boolean {
        val lower = url.lowercase()
        val path = runCatching { Uri.parse(url).path.orEmpty().lowercase() }.getOrDefault("")
        return path.endsWith(".pkg") || lower.contains(".pkg?") || lower.contains("%2epkg")
    }

    private val clickDownloadJs = """
        (function() {
            const candidates = Array.from(document.querySelectorAll('a, button, [role="button"], input[type="button"], input[type="submit"]'));
            for (const el of candidates) {
                const style = window.getComputedStyle(el);
                if (style.display === 'none' || style.visibility === 'hidden') continue;
                const txt = (el.innerText || el.textContent || el.value || '').toLowerCase();
                const href = (el.getAttribute('href') || '').toLowerCase();
                if (href.includes('.pkg') || txt.includes('download') || txt.includes('baixar') || href.includes('download')) {
                    el.click();
                    return true;
                }
            }
            return false;
        })();
    """.trimIndent()

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun capturePkgFromSourceWebView(
        context: Context,
        sourceUrl: String,
        allowedDomains: List<String>
    ): String? = withContext(Dispatchers.Main) {
        val resultDeferred = CompletableDeferred<String?>()
        val sourceHost = runCatching { Uri.parse(sourceUrl).host?.lowercase() }.getOrNull()
        var pageLoaded = false

        val webView = WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.userAgentString =
                "Mozilla/5.0 (Linux; Android 15; SM-S931B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

            setDownloadListener(DownloadListener { url, _, _, _, _ ->
                if (!url.isNullOrBlank() && !resultDeferred.isCompleted) {
                    resultDeferred.complete(url.trim())
                }
            })

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val targetUrl = request?.url?.toString()?.trim().orEmpty()
                    if (targetUrl.isBlank()) return false

                    if (looksLikePkgUrl(targetUrl)) {
                        if (!resultDeferred.isCompleted) {
                            resultDeferred.complete(targetUrl)
                        }
                        return true
                    }

                    val scheme = Uri.parse(targetUrl).scheme?.lowercase()
                    if (scheme != "http" && scheme != "https") {
                        return true
                    }

                    return !isDomainAllowed(targetUrl, sourceHost, allowedDomains)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    pageLoaded = true
                    view?.evaluateJavascript(clickDownloadJs, null)
                }
            }
        }

        try {
            webView.loadUrl(sourceUrl)

            withTimeoutOrNull(25_000L) {
                var elapsedMs = 0L
                while (!resultDeferred.isCompleted) {
                    delay(1_500L)
                    elapsedMs += 1_500L
                    if (pageLoaded && elapsedMs % 3_000L == 0L) {
                        webView.evaluateJavascript(clickDownloadJs, null)
                    }
                }
                resultDeferred.await()
            }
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
