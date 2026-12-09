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
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.WebResourceRequest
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
                        "[GTSTORE AI] Worker interrompido; tentando novamente."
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
                        "[GTSTORE AI] Erro no WebView em $originUrl: ${err.message}"
                    )
                    emptyList()
                }

                if (capturedUrls.isNotEmpty()) {
                    capturedCount += capturedUrls.size
                    for (capturedUrl in capturedUrls) {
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

    private fun isDomainAllowed(
        url: String,
        sourceHost: String?,
        recipeHosts: List<String>,
        globalAllowedDomains: List<String>
    ): Boolean {
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull() ?: return false
        if (sourceHost != null && (host == sourceHost || host.endsWith(".$sourceHost"))) return true

        val isCommonCdn = host.contains("filekeeper") ||
            host.contains("dlproxy") ||
            host.contains("akirabox") ||
            host.contains("mocha") ||
            host.contains("matchaup") ||
            host.contains("cloudflare") ||
            host.contains("challenges.cloudflare") ||
            host.contains("hcaptcha")
        if (isCommonCdn) return true

        if (recipeHosts.any { d -> host == d || host.endsWith(".$d") || host.contains(d) }) return true
        return globalAllowedDomains.any { d -> host == d || host.endsWith(".$d") || host.contains(d) }
    }

    private fun looksLikePkgUrl(url: String): Boolean {
        val lower = url.lowercase()
        val path = runCatching { Uri.parse(url).path.orEmpty().lowercase() }.getOrDefault("")
        return path.endsWith(".pkg") || lower.contains(".pkg?") || lower.contains("%2epkg")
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
                function triggerClick(el) {
                    if (!el) return false;
                    try { el.scrollIntoView({ block: 'center', inline: 'center' }); } catch (e) {}
                    try { el.focus(); } catch (e) {}
                    try { el.click(); return true; } catch (e) {}
                    try {
                        el.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true, view: window }));
                        return true;
                    } catch (e) {}
                    return false;
                }

                // 1. Tenta pelo seletor CSS exato
                if (step.selector) {
                    try {
                        const bySel = document.querySelector(step.selector);
                        if (bySel && isVisible(bySel)) {
                            return triggerClick(bySel) ? 'OK_SELECTOR' : 'ERR_CLICK';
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
                        return triggerClick(byHref) ? 'OK_HREF' : 'ERR_CLICK';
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
                        return triggerClick(byText) ? 'OK_TEXT' : 'ERR_CLICK';
                    }
                }

                // 4. Fallback pelo índice do elemento clicável
                if (step.elementIndex >= 0 && step.elementIndex < candidates.length) {
                    const byIdx = candidates[step.elementIndex];
                    if (byIdx && isVisible(byIdx)) {
                        return triggerClick(byIdx) ? 'OK_INDEX' : 'ERR_CLICK';
                    }
                }

                return 'NOT_FOUND';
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
                    el.click();
                    return 'OK_FALLBACK';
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
        val recipeHosts = recipe?.allowedHosts ?: emptyList()
        val sourceHost = runCatching { Uri.parse(sourceUrl).host?.lowercase() }.getOrNull()

        @Volatile
        var currentLoadedUrl = ""

        @Volatile
        var isPageLoading = true

        fun registerCaptured(url: String) {
            val clean = url.trim()
            if (clean.isNotBlank() && !capturedUrls.contains(clean)) {
                capturedUrls.add(clean)
                AppLogger.log("[CatalogLinkAuditWorker] PKG capturado (${capturedUrls.size}/$expectedCount): $clean")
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
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.mediaPlaybackRequiresUserGesture = false
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW

            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(this, true)

            setDownloadListener(DownloadListener { url, _, _, _, _ ->
                if (!url.isNullOrBlank()) {
                    registerCaptured(url)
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
                        registerCaptured(targetUrl)
                        return true
                    }

                    val scheme = Uri.parse(targetUrl).scheme?.lowercase()
                    if (scheme != "http" && scheme != "https") {
                        return true
                    }

                    val allowed = isDomainAllowed(targetUrl, sourceHost, recipeHosts, globalAllowedDomains)
                    if (!allowed) {
                        AppLogger.log("[CatalogLinkAuditWorker] Navegação bloqueada (domínio não permitido): $targetUrl")
                    }
                    return !allowed
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    isPageLoading = true
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    isPageLoading = false
                    if (!url.isNullOrBlank()) {
                        currentLoadedUrl = url
                    }
                }
            }
        }

        try {
            // Sempre começa pelo Site A (sourceUrl) para garantir sessão e Referer válidos para o Site B
            AppLogger.log("[CatalogLinkAuditWorker] Abrindo Site A (origem): $sourceUrl")
            webView.loadUrl(sourceUrl)

            // Aguarda carregamento inicial do Site A
            var initWait = 0L
            while (isPageLoading && initWait < 15_000L) {
                delay(400L)
                initWait += 400L
            }
            delay(800L)

            if (recipe != null && recipe.steps.isNotEmpty()) {
                for ((stepIdx, step) in recipe.steps.withIndex()) {
                    if (capturedUrls.size >= expectedCount) break

                    // Se este passo foi gravado em outro host (ex.: Site B), aguarda a transição Site A -> Site B concluir
                    val stepHost = WebActionRecorder.extractHost(step.pageUrl)
                    if (!stepHost.isNullOrBlank()) {
                        var hostWait = 0L
                        while (hostWait < 12_000L) {
                            val activeHost = WebActionRecorder.extractHost(currentLoadedUrl.ifBlank { webView.url.orEmpty() })
                            if (!isPageLoading && activeHost != null && (activeHost == stepHost || activeHost.endsWith(".$stepHost") || activeHost.contains(stepHost))) {
                                break
                            }
                            delay(500L)
                            hostWait += 500L
                        }
                        delay(700L)
                    }

                    // Tenta encontrar e clicar no elemento do passo (até 3 tentativas caso a página renderize botões via JS/timer)
                    var clicked = false
                    for (attempt in 1..4) {
                        if (capturedUrls.size >= expectedCount) {
                            clicked = true
                            break
                        }
                        val clickOutcome = evaluateJsResult(webView, buildReplayStepJs(step))
                        AppLogger.log(
                            "[CatalogLinkAuditWorker] Passo ${stepIdx + 1}/${recipe.steps.size} (tentativa $attempt): $clickOutcome | target='${step.text.ifBlank { step.selector }}'"
                        )
                        if (clickOutcome.startsWith("OK_")) {
                            clicked = true
                            break
                        }
                        delay(1_200L)
                    }

                    if (!clicked) {
                        AppLogger.log(
                            "[CatalogLinkAuditWorker] Aviso: elemento do passo ${stepIdx + 1} não encontrado na página atual (${webView.url})."
                        )
                    }

                    // Aguarda navegação para a próxima página (ex.: Site A -> Site B) ou disparo do download
                    val previousUrl = currentLoadedUrl
                    var postClickWait = 0L
                    val maxPostWait = if (stepIdx == recipe.steps.lastIndex) 12_000L else 8_000L
                    while (postClickWait < maxPostWait && capturedUrls.size < expectedCount) {
                        delay(500L)
                        postClickWait += 500L
                        if (stepIdx < recipe.steps.lastIndex && !isPageLoading && currentLoadedUrl != previousUrl && currentLoadedUrl.isNotBlank()) {
                            // Já navegou para a próxima página (ex.: Site B), pode avançar para o próximo passo
                            delay(600L)
                            break
                        }
                    }
                }
            } else {
                // Fallback para itens antigos cadastrados sem receita gravada
                withTimeoutOrNull(20_000L) {
                    var elapsed = 0L
                    while (capturedUrls.isEmpty()) {
                        if (!isPageLoading) {
                            evaluateJsResult(webView, fallbackClickDownloadJs)
                        }
                        delay(2_000L)
                        elapsed += 2_000L
                    }
                }
            }

            // Janela final curta caso o último clique dispare o download com leve atraso (ex.: contagem regressiva no Site B)
            var finalGrace = 0L
            while (capturedUrls.size < expectedCount && finalGrace < 8_000L) {
                delay(500L)
                finalGrace += 500L
            }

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
