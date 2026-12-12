package com.gtstore

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import org.json.JSONObject

data class PkgCaptureResult(
    val sourceUrl: String,
    val directUrl: String,
    val fileName: String
)

private class MochaDiagnosticLogger(
    private val context: Context
) {
    fun start(sourceUrl: String, userAgent: String) {}
    fun log(message: String) {}
    fun finish() {}
}

private val CLICK_RECORDER_JS = """
    (function() {
        if (window.__gtstoreClickRecorderInstalled) return;
        window.__gtstoreClickRecorderInstalled = true;

        function buildSelector(el) {
            if (!el || el.nodeType !== 1) return '';
            if (el.id) return '#' + CSS.escape(el.id);
            const parts = [];
            let cur = el;
            while (cur && cur.nodeType === 1 && cur.tagName.toLowerCase() !== 'html') {
                let part = cur.tagName.toLowerCase();
                if (cur.id) {
                    part = '#' + CSS.escape(cur.id);
                    parts.unshift(part);
                    break;
                }
                const parent = cur.parentElement;
                if (parent) {
                    const sameTag = Array.from(parent.children).filter(c => c.tagName === cur.tagName);
                    if (sameTag.length > 1) {
                        const idx = sameTag.indexOf(cur) + 1;
                        part += ':nth-of-type(' + idx + ')';
                    }
                }
                parts.unshift(part);
                cur = parent;
            }
            return parts.join(' > ');
        }

        document.addEventListener('click', function(ev) {
            try {
                const target = ev.target && ev.target.closest
                    ? (ev.target.closest('a, button, [role="button"], input[type="button"], input[type="submit"], [onclick]') || ev.target)
                    : ev.target;
                if (!target || target.nodeType !== 1) return;

                const allClickable = Array.from(document.querySelectorAll('a, button, [role="button"], input[type="button"], input[type="submit"], [onclick]'));
                const elementIndex = allClickable.indexOf(target);
                const text = (target.innerText || target.textContent || target.value || target.getAttribute('aria-label') || target.getAttribute('title') || '').trim().replace(/\s+/g, ' ').slice(0, 120);
                const href = target.href || target.getAttribute('href') || '';
                const selector = buildSelector(target);

                const payload = JSON.stringify({
                    pageUrl: window.location.href || '',
                    selector: selector,
                    text: text,
                    href: href,
                    tag: (target.tagName || '').toLowerCase(),
                    elementIndex: elementIndex
                });

                if (window.GTStoreRecorder && window.GTStoreRecorder.onElementClicked) {
                    window.GTStoreRecorder.onElementClicked(payload);
                }
            } catch (e) {}
        }, true);
    })();
""".trimIndent()

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun PkgLinkCaptureScreen(
    sourceUrl: String,
    allowedDomains: List<String> = emptyList(),
    onCaptured: (
        result: PkgCaptureResult,
        onComplete: () -> Unit
    ) -> Unit,
    onCancel: () -> Unit
) {
    val appContext = LocalContext.current.applicationContext
    var currentDisplayUrl by remember { mutableStateOf(sourceUrl) }
    var currentPageUrl by remember { mutableStateOf(sourceUrl) }
    var returnPageUrl by remember { mutableStateOf("") }
    var originPageUrl by remember { mutableStateOf("") }
    var lastSuperPsxUrl by remember {
        mutableStateOf(if (WebActionRecorder.isSuperPsxOrigin(sourceUrl)) sourceUrl else "")
    }
    var status by remember { mutableStateOf("Aguardando download do PKG...") }
    var captured by remember { mutableStateOf(false) }
    var processing by remember { mutableStateOf(false) }
    var canGoBack by remember { mutableStateOf(false) }
    var browser by remember { mutableStateOf<WebView?>(null) }

    val capturedList = remember { mutableStateListOf<String>() }
    val recordedSteps = remember { mutableStateListOf<RecordedWebStep>() }
    val visitedHosts = remember { mutableStateListOf<String>() }

    val sourceHost = remember(sourceUrl) {
        try {
            Uri.parse(sourceUrl).host?.lowercase() ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            browser?.removeCallbacks(null)
            browser?.stopLoading()
            browser?.destroy()
            browser = null
        }
    }

    fun isDomainPermitted(url: String): Boolean {
        val host = try {
            Uri.parse(url).host?.lowercase() ?: ""
        } catch (_: Exception) {
            ""
        }

        if (host.isBlank()) return true

        val isSource = sourceHost.isNotEmpty() &&
            (host.contains(sourceHost) || sourceHost.contains(host))

        val isAllowed = allowedDomains.any { domain ->
            val cleanDomain = domain.trim().lowercase()
            cleanDomain.isNotBlank() && host.contains(cleanDomain)
        }

        val isCommonCdn = host.contains("filekeeper") ||
            host.contains("fetchio") ||
            host.contains("vikingfile") ||
            host.contains("vik1ngf1le") ||
            host.contains("dlproxy") ||
            host.contains("akirabox") ||
            host.contains("mocha") ||
            host.contains("matchaup") ||
            host.contains("cloudflare") ||
            host.contains("challenges.cloudflare") ||
            host.contains("hcaptcha")

        return isSource || isAllowed || isCommonCdn
    }

    fun getCurrentBrowserUrl(): String {
        val webViewUrl = browser?.url?.trim().orEmpty()
        return when {
            webViewUrl.isNotBlank() -> webViewUrl
            currentPageUrl.isNotBlank() -> currentPageUrl
            currentDisplayUrl.isNotBlank() -> currentDisplayUrl
            else -> sourceUrl
        }
    }

    fun saveReturnPage() {
        val url = getCurrentBrowserUrl()
        if (url.isBlank()) {
            status = "Não foi possível salvar página de retorno."
            return
        }
        returnPageUrl = url
        status = "Página de retorno salva!"
        AppLogger.log("[PkgLinkCaptureScreen] Página de RETORNO salva: $returnPageUrl")
    }

    fun saveOriginPage() {
        val url = getCurrentBrowserUrl()
        if (url.isBlank()) {
            status = "Não foi possível salvar página de origem."
            return
        }
        originPageUrl = url
        // Limpa cliques anteriores à definição da página de origem para gravar a partir dela
        recordedSteps.clear()
        visitedHosts.clear()
        WebActionRecorder.extractHost(url)?.let { visitedHosts.add(it) }
        status = "Página de origem salva! Gravando ações..."
        AppLogger.log("[PkgLinkCaptureScreen] Página de ORIGEM salva: $originPageUrl")
    }

    fun persistRecordedStepsForCurrentSession(finalSourceUrl: String) {
        if (recordedSteps.isEmpty()) return

        // Filtra cliques que aconteceram a partir da página de origem (Site A) em diante
        val normalizedTarget = finalSourceUrl.substringBefore("#").trim().removeSuffix("/")
        val originIndex = recordedSteps.indexOfFirst {
            it.pageUrl.substringBefore("#").trim().removeSuffix("/") == normalizedTarget
        }
        val effectiveSteps = if (originIndex >= 0) {
            recordedSteps.subList(originIndex, recordedSteps.size).toList()
        } else {
            recordedSteps.toList()
        }

        if (effectiveSteps.isEmpty()) return

        val recipe = RecordedActionRecipe(
            sourceUrl = finalSourceUrl,
            steps = effectiveSteps,
            expectedPkgCount = capturedList.size.coerceAtLeast(1),
            allowedHosts = visitedHosts.toList()
        )
        WebActionRecorder.saveRecipe(appContext, recipe)
    }

    fun finishProcessingAndReturn() {
        val targetUrl = returnPageUrl.trim()
        if (targetUrl.isBlank()) {
            processing = false
            captured = false
            returnPageUrl = ""
            originPageUrl = ""
            recordedSteps.clear()
            status = "Aguardando download do PKG..."
            return
        }

        status = "Concluído! Retornando..."
        val view = browser
        if (view != null) {
            view.post {
                view.loadUrl(targetUrl)
            }
        }

        processing = false
        captured = false
        returnPageUrl = ""
        originPageUrl = ""
        recordedSteps.clear()
        status = "Aguardando download do PKG..."
    }

    fun handleCapturedUrl(
        url: String,
        contentDisposition: String? = null,
        mimeType: String? = null
    ) {
        val isHttp = url.startsWith("http://", ignoreCase = true)
        val isHttps = url.startsWith("https://", ignoreCase = true)
        if (!isHttp && !isHttps) return

        if (capturedList.contains(url)) return
        capturedList.add(url)

        val guessedFileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
        val finalFileName = guessedFileName.trim().ifBlank { "download.pkg" }

        val recordedSuperPsxUrl = recordedSteps
            .lastOrNull { WebActionRecorder.isSuperPsxOrigin(it.pageUrl) }
            ?.pageUrl
            ?.substringBefore("#")
            ?.trim()
            .orEmpty()
        val trackedSuperPsxUrl = lastSuperPsxUrl
            .substringBefore("#")
            .trim()
            .takeIf { WebActionRecorder.isSuperPsxOrigin(it) }
            .orEmpty()

        val finalSourceUrl = originPageUrl.trim()
            .ifBlank { recordedSuperPsxUrl }
            .ifBlank { trackedSuperPsxUrl }
            .ifBlank { currentPageUrl.trim() }
            .ifBlank { sourceUrl }

        persistRecordedStepsForCurrentSession(finalSourceUrl)

        captured = true
        status = "Capturado (${capturedList.size}): $finalFileName"

        AppLogger.log("[PkgLinkCaptureScreen] Link capturado (${capturedList.size}): $url")
        AppLogger.log("[PkgLinkCaptureScreen] Nome: $finalFileName | Origem: $finalSourceUrl")

        val result = PkgCaptureResult(
            sourceUrl = finalSourceUrl,
            directUrl = url,
            fileName = finalFileName
        )

        onCaptured(result) {}

        browser?.removeCallbacks(null)
        browser?.postDelayed({
            if (!processing && capturedList.isNotEmpty()) {
                processing = true
                status = "Todos os ${capturedList.size} ficheiros foram registados!"
                finishProcessingAndReturn()
            }
        }, 3000)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                val diagnosticLogger = MochaDiagnosticLogger(context)

                WebView(context).apply {
                    browser = this

                    val defaultUa = settings.userAgentString
                    diagnosticLogger.start(sourceUrl = sourceUrl, userAgent = defaultUa)

                    isVerticalScrollBarEnabled = true
                    isHorizontalScrollBarEnabled = false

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

                    settings.javaScriptCanOpenWindowsAutomatically = false
                    settings.setSupportMultipleWindows(false)
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW

                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                        settings.isAlgorithmicDarkeningAllowed = true
                    } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                        @Suppress("DEPRECATION")
                        settings.forceDark = WebSettings.FORCE_DARK_ON
                    }

                    val cookieManager = CookieManager.getInstance()
                    cookieManager.setAcceptCookie(true)
                    cookieManager.setAcceptThirdPartyCookies(this, true)

                    addJavascriptInterface(
                        object {
                            @JavascriptInterface
                            fun onElementClicked(rawJson: String) {
                                post {
                                    runCatching {
                                        val obj = JSONObject(rawJson)
                                        val step = RecordedWebStep(
                                            pageUrl = obj.optString("pageUrl", currentDisplayUrl),
                                            selector = obj.optString("selector", ""),
                                            text = obj.optString("text", ""),
                                            href = obj.optString("href", ""),
                                            tag = obj.optString("tag", ""),
                                            elementIndex = obj.optInt("elementIndex", -1)
                                        )
                                        // Evita duplicar exatamente o mesmo clique em menos de 400ms
                                        val last = recordedSteps.lastOrNull()
                                        if (last == null || last.selector != step.selector || last.pageUrl != step.pageUrl || last.text != step.text) {
                                            recordedSteps.add(step)
                                            if (WebActionRecorder.isSuperPsxOrigin(step.pageUrl)) {
                                                lastSuperPsxUrl = step.pageUrl
                                            }
                                            AppLogger.log(
                                                "[WebActionRecorder] Passo #${recordedSteps.size} gravado em ${step.pageUrl}: tag=${step.tag} text='${step.text}' sel='${step.selector}'"
                                            )
                                        }
                                    }
                                }
                            }
                        },
                        "GTStoreRecorder"
                    )

                    webChromeClient = object : WebChromeClient() {
                        override fun onConsoleMessage(consoleMessage: android.webkit.ConsoleMessage): Boolean {
                            diagnosticLogger.log("[JS][${consoleMessage.messageLevel()}] ${consoleMessage.message()}")
                            return true
                        }
                    }

                    webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView,
                            request: WebResourceRequest
                        ): WebResourceResponse? {
                            return super.shouldInterceptRequest(view, request)
                        }

                        override fun shouldOverrideUrlLoading(
                            view: WebView,
                            request: WebResourceRequest
                        ): Boolean {
                            val urlString = request.url.toString()

                            if (urlString.contains("filekeeper.net", ignoreCase = true)) {
                                currentDisplayUrl = urlString
                                WebActionRecorder.extractHost(urlString)?.let { h ->
                                    if (!visitedHosts.contains(h)) visitedHosts.add(h)
                                }
                                return false
                            }

                            val cleanPath = urlString.substringBefore("?")
                            if (cleanPath.endsWith(".pkg", ignoreCase = true)) {
                                currentDisplayUrl = urlString
                                handleCapturedUrl(urlString)
                                return true
                            }

                            if (!isDomainPermitted(urlString)) {
                                diagnosticLogger.log("[NAV_BLOCK] Navegação bloqueada: $urlString")
                                return true
                            }

                            // Se o clique anterior levou para este novo host (Site A -> Site B), anota o host de destino no passo
                            val newHost = WebActionRecorder.extractHost(urlString)
                            if (!newHost.isNullOrBlank()) {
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

                            currentDisplayUrl = urlString
                            return false
                        }

                        override fun onPageStarted(
                            view: WebView,
                            url: String,
                            favicon: android.graphics.Bitmap?
                        ) {
                            super.onPageStarted(view, url, favicon)
                            val isNotIntermediate = !url.contains("filekeeper.net", ignoreCase = true)
                            val isPkg = url.substringBefore("?").endsWith(".pkg", ignoreCase = true)

                            if (isNotIntermediate && !isPkg && !isDomainPermitted(url)) {
                                view.stopLoading()
                                if (currentPageUrl.isNotBlank() && view.url != currentPageUrl) {
                                    view.loadUrl(currentPageUrl)
                                }
                            }
                        }

                        override fun onPageFinished(view: WebView, url: String) {
                            super.onPageFinished(view, url)
                            currentDisplayUrl = url
                            canGoBack = view.canGoBack()

                            val isPkg = url.substringBefore("?").endsWith(".pkg", ignoreCase = true)
                            if (!isPkg && isDomainPermitted(url)) {
                                currentPageUrl = url
                                if (WebActionRecorder.isSuperPsxOrigin(url)) {
                                    lastSuperPsxUrl = url
                                }
                                WebActionRecorder.extractHost(url)?.let { h ->
                                    if (!visitedHosts.contains(h)) visitedHosts.add(h)
                                }
                            }

                            view.evaluateJavascript(CLICK_RECORDER_JS, null)
                            view.evaluateJavascript(
                                """
                                (function() {
                                    try {
                                        window.dispatchEvent(new Event('resize'));
                                        window.dispatchEvent(new Event('scroll'));
                                    } catch(e) {}
                                })();
                                """.trimIndent(),
                                null
                            )

                            if (!captured && !processing) {
                                status = if (recordedSteps.isNotEmpty()) {
                                    "Gravando ações (${recordedSteps.size} clique(s))..."
                                } else {
                                    "Página carregada."
                                }
                            }
                        }

                        override fun onReceivedError(
                            view: WebView,
                            request: WebResourceRequest,
                            error: WebResourceError
                        ) {
                            super.onReceivedError(view, request, error)
                        }

                        override fun onReceivedHttpError(
                            view: WebView,
                            request: WebResourceRequest,
                            errorResponse: WebResourceResponse
                        ) {
                            super.onReceivedHttpError(view, request, errorResponse)
                        }
                    }

                    setDownloadListener { url, _, contentDisposition, mimeType, _ ->
                        AppLogger.log("[PkgLinkCaptureScreen] DownloadListener disparado: $url")
                        handleCapturedUrl(
                            url = url,
                            contentDisposition = contentDisposition,
                            mimeType = mimeType
                        )
                    }

                    loadUrl(sourceUrl)
                }
            },
            update = { view ->
                browser = view
                canGoBack = view.canGoBack()
            }
        )

        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .align(Alignment.TopCenter),
            shape = RoundedCornerShape(12.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xDD121212)),
            border = BorderStroke(1.dp, Color(0x66FFFFFF))
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "CAPTURA GTSTORE · REC (${recordedSteps.size})",
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = when {
                            processing -> "PROCESSANDO..."
                            captured -> "✓ CAPTURADO (${capturedList.size})"
                            returnPageUrl.isNotBlank() && originPageUrl.isNotBlank() -> "✓ ORIGEM & RETORNO"
                            returnPageUrl.isNotBlank() -> "1/2 RETORNO OK"
                            else -> "PRONTO"
                        },
                        color = when {
                            processing -> Color(0xFFFFC107)
                            captured || originPageUrl.isNotBlank() -> GreenLed
                            returnPageUrl.isNotBlank() -> Color(0xFF64B5F6)
                            else -> Color(0xFFAAAAAA)
                        },
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                if (currentDisplayUrl.isNotBlank()) {
                    Text(
                        text = currentDisplayUrl,
                        color = Color(0xFF90CAF9),
                        fontSize = 10.sp,
                        maxLines = 1
                    )
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .align(Alignment.BottomCenter),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = {
                    when {
                        returnPageUrl.isBlank() -> saveReturnPage()
                        originPageUrl.isBlank() -> saveOriginPage()
                    }
                },
                enabled = !processing && originPageUrl.isBlank(),
                modifier = Modifier
                    .weight(1.3f)
                    .height(44.dp),
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = when {
                        returnPageUrl.isBlank() -> Color(0xEE0070CC)
                        originPageUrl.isBlank() -> Color(0xEE35C759)
                        else -> Color(0xAA222222)
                    },
                    contentColor = Color.White
                )
            ) {
                Text(
                    text = when {
                        returnPageUrl.isBlank() -> "1. SALVAR RETORNO"
                        originPageUrl.isBlank() -> "2. SALVAR ORIGEM"
                        else -> "PÁGINAS SALVAS"
                    },
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Button(
                onClick = {
                    val view = browser
                    if (view != null && view.canGoBack()) {
                        view.goBack()
                    }
                },
                enabled = canGoBack && !processing,
                modifier = Modifier
                    .weight(0.85f)
                    .height(44.dp),
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xDD2A2A2A),
                    contentColor = Color.White
                )
            ) {
                Text(text = "VOLTAR", fontSize = 11.sp, fontWeight = FontWeight.Bold)
            }

            Button(
                onClick = onCancel,
                enabled = !processing,
                modifier = Modifier
                    .weight(0.85f)
                    .height(44.dp),
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xDD2A2A2A),
                    contentColor = Color(0xFFFF6B6B)
                )
            ) {
                Text(text = "SAIR", fontSize = 11.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}
