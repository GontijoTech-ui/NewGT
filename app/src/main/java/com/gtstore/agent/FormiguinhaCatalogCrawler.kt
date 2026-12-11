package com.gtstore.agent

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Collections
import kotlin.coroutines.coroutineContext

/**
 * Orquestrador "Formiguinha" para varrer https://www.superpsx.com/category/ps4/
 * página por página, jogo por jogo:
 *   - Seleciona APENAS 1 versão por jogo (preferência USA -> EUR -> outra),
 *     considerando apenas versões com links Mocha ou Akirabox.
 *   - Se nenhuma versão tiver Mocha/Akirabox, desiste e vai para o próximo jogo.
 *   - Cadastra na ordem: GAME (Base) -> UPDATE -> DLC.
 */
class FormiguinhaCatalogCrawler(
    private val appContext: Context,
    private val catalogManager: CatalogManager
) {
    enum class ItemStage(val priority: Int, val label: String) {
        BASE(0, "GAME BASE"),
        UPDATE(1, "UPDATE"),
        DLC(2, "DLC")
    }

    private data class GamePostEntry(
        val title: String,
        val postUrl: String
    )

    private data class HostOption(
        val hostName: String,
        val url: String,
        val selector: String,
        val elementIndex: Int,
        val refKey: String
    )

    private data class DownloadFileEntry(
        val stage: ItemStage,
        val name: String,
        val note: String,
        val originalIndex: Int,
        val hosts: List<HostOption>
    )

    private data class VersionCandidate(
        val versionLabel: String,
        val sourceUrl: String,
        val regionPriority: Int,
        val originalOrder: Int,
        val files: List<DownloadFileEntry>
    )

    private data class HosterCaptureResult(
        val pkgUrl: String?,
        val fileName: String?,
        val steps: List<RecordedWebStep>,
        val visitedHosts: List<String>,
        val error: String? = null
    )

    data class CrawlStats(
        val pagesVisited: Int = 0,
        val gamesScanned: Int = 0,
        val pkgsRegistered: Int = 0,
        val skippedExisting: Int = 0,
        val failedItems: Int = 0
    )

    private val prefs by lazy {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val cookieManager: CookieManager by lazy {
        CookieManager.getInstance().apply { setAcceptCookie(true) }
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

    fun getSavedNextPageUrl(): String? =
        prefs.getString(KEY_NEXT_PAGE_URL, null)?.takeIf { it.isNotBlank() }

    fun getSavedNextGameIndex(): Int =
        prefs.getInt(KEY_NEXT_GAME_INDEX, 0).coerceAtLeast(0)

    fun clearSavedProgress() {
        prefs.edit().remove(KEY_NEXT_PAGE_URL).remove(KEY_NEXT_GAME_INDEX).apply()
    }

    private fun saveProgress(pageUrl: String, gameIndex: Int) {
        prefs.edit()
            .putString(KEY_NEXT_PAGE_URL, pageUrl)
            .putInt(KEY_NEXT_GAME_INDEX, gameIndex)
            .apply()
    }

    suspend fun run(
        startUrl: String = DEFAULT_CATEGORY_URL,
        resumeFromSaved: Boolean = true,
        skipAlreadyCataloged: Boolean = true,
        onLog: (String) -> Unit
    ): CrawlStats {
        var stats = CrawlStats()
        var currentPageUrl: String? = if (resumeFromSaved) {
            getSavedNextPageUrl() ?: startUrl
        } else {
            clearSavedProgress()
            startUrl
        }
        var startGameIdx = if (resumeFromSaved) getSavedNextGameIndex() else 0
        var pageNumber = extractPageNumber(currentPageUrl ?: startUrl)

        onLog("Iniciando varredura Formiguinha em: $currentPageUrl (índice inicial=$startGameIdx)")

        while (!currentPageUrl.isNullOrBlank()) {
            coroutineContext.ensureActive()
            val pageUrl = currentPageUrl!!
            onLog("========== Página $pageNumber: $pageUrl ==========")

            val categoryDoc = fetchHtmlDocument(pageUrl, referer = DEFAULT_CATEGORY_URL)
            if (categoryDoc == null) {
                onLog("Falha ao abrir página $pageNumber ($pageUrl). Encerrando para retomada segura.")
                break
            }

            val games = extractCategoryGames(categoryDoc)
            val nextPageUrl = extractNextPageUrl(categoryDoc, pageUrl)
            stats = stats.copy(pagesVisited = stats.pagesVisited + 1)

            onLog("Página $pageNumber: ${games.size} post(s) encontrado(s). Próxima página: ${nextPageUrl ?: "(última)"}")

            if (games.isEmpty()) {
                onLog("Nenhum post encontrado na página $pageNumber. Varredura concluída.")
                clearSavedProgress()
                break
            }

            val firstIdx = startGameIdx.coerceIn(0, games.size)
            startGameIdx = 0

            for (idx in firstIdx until games.size) {
                coroutineContext.ensureActive()
                saveProgress(pageUrl, idx)
                val game = games[idx]
                stats = stats.copy(gamesScanned = stats.gamesScanned + 1)
                onLog("---- [${idx + 1}/${games.size}] ${game.title} ----")
                onLog("Abrindo post: ${game.postUrl}")

                val postDoc = fetchHtmlDocument(game.postUrl, referer = pageUrl)
                if (postDoc == null) {
                    onLog("Aviso: falha ao carregar post de ${game.title}. Pulando para o próximo.")
                    stats = stats.copy(failedItems = stats.failedItems + 1)
                    continue
                }

                val dllUrls = extractDownloadPageUrls(postDoc, game.postUrl)
                val sourcePagesToInspect = if (dllUrls.isNotEmpty()) dllUrls else listOf(game.postUrl)

                if (dllUrls.isEmpty()) {
                    val hasInlineFiles = postDoc.select(".spsx-file").isNotEmpty() ||
                        postDoc.select("a[href*='mocha.'], a[href*='akirabox.']").isNotEmpty()
                    if (!hasInlineFiles) {
                        onLog("Post sem links de download PS4 (${game.title}). Pulando.")
                        continue
                    }
                }

                // Coleta todas as versões disponíveis no jogo que possuam Mocha ou Akirabox
                val allCandidates = mutableListOf<VersionCandidate>()
                var candidateOrder = 0
                for (sourceUrl in sourcePagesToInspect) {
                    coroutineContext.ensureActive()
                    val dllDoc = if (sourceUrl == game.postUrl) {
                        postDoc
                    } else {
                        onLog("Inspecionando página de links: $sourceUrl")
                        fetchHtmlDocument(sourceUrl, referer = game.postUrl)
                    }
                    if (dllDoc == null) {
                        onLog("Aviso: falha ao abrir $sourceUrl.")
                        continue
                    }
                    val found = extractVersionCandidates(dllDoc, sourceUrl, candidateOrder)
                    candidateOrder += found.size
                    allCandidates.addAll(found)
                }

                // Seleciona APENAS 1 versão (USA > EUR > outra). Se nenhuma tiver Mocha/Akirabox, desiste e vai para o próximo jogo.
                val chosenVersion = allCandidates
                    .sortedWith(compareBy({ it.regionPriority }, { it.originalOrder }))
                    .firstOrNull()

                if (chosenVersion == null) {
                    onLog("Nenhuma versão de \"${game.title}\" possui links Mocha ou Akirabox. Desistindo e indo para o próximo jogo.")
                    continue
                }

                val sourceUrl = chosenVersion.sourceUrl
                val filesOrdered = chosenVersion.files
                onLog("Versão selecionada (única): ${chosenVersion.versionLabel} | Origem: $sourceUrl")
                onLog(
                    "Ordem de captura (${filesOrdered.size}): " +
                        filesOrdered.joinToString(" -> ") { "${it.stage.label}: ${it.name}" }
                )

                for (fileEntry in filesOrdered) {
                    coroutineContext.ensureActive()
                    onLog("Processando [${fileEntry.stage.label}] ${fileEntry.name}...")

                    if (skipAlreadyCataloged && isFileAlreadyProcessed(fileEntry, sourceUrl)) {
                        onLog("Já catalogado/com receita salva: ${fileEntry.name}. Pulando.")
                        stats = stats.copy(skippedExisting = stats.skippedExisting + 1)
                        continue
                    }

                    var capturedThisEntry = false
                    for (hostOption in fileEntry.hosts) {
                        coroutineContext.ensureActive()

                        // Pré-check rápido no Mocha para evitar abrir WebView se não for .pkg (ex.: .rar/.zip)
                        if (hostOption.hostName == "Mocha") {
                            val metaName = fetchMochaOriginalName(hostOption.url)
                            if (metaName != null && !metaName.endsWith(".pkg", ignoreCase = true)) {
                                onLog("Ignorado em Mocha (não é .pkg): $metaName")
                                continue
                            }
                        }

                        onLog("Resolvendo ${hostOption.hostName} (${hostOption.url}) com Referer=$sourceUrl...")
                        val result = capturePkgFromHoster(
                            originUrl = sourceUrl,
                            hostOption = hostOption
                        )

                        val pkgUrl = result.pkgUrl
                        if (pkgUrl.isNullOrBlank()) {
                            onLog("Falha em ${hostOption.hostName}: ${result.error ?: "PKG não capturado"}")
                            continue
                        }

                        val fileName = result.fileName.orEmpty().ifBlank {
                            URLUtil.guessFileName(pkgUrl, null, null).trim().ifBlank { "download.pkg" }
                        }

                        val recipeSteps = buildList {
                            add(
                                RecordedWebStep(
                                    pageUrl = sourceUrl,
                                    selector = hostOption.selector,
                                    text = hostOption.hostName,
                                    href = hostOption.url,
                                    tag = "a",
                                    elementIndex = hostOption.elementIndex,
                                    expectedNextHost = WebActionRecorder.extractHost(hostOption.url).orEmpty()
                                )
                            )
                            addAll(result.steps)
                        }
                        val recipe = RecordedActionRecipe(
                            mochaRef = hostOption.refKey,
                            sourceUrl = sourceUrl,
                            steps = recipeSteps,
                            expectedPkgCount = 1,
                            allowedHosts = (listOfNotNull(
                                WebActionRecorder.extractHost(sourceUrl),
                                WebActionRecorder.extractHost(hostOption.url)
                            ) + result.visitedHosts).distinct()
                        )
                        val recipeSaved = WebActionRecorder.saveRecipe(
                            context = appContext,
                            recipe = recipe,
                            mochaReference = hostOption.refKey
                        )

                        val opResult = withContext(Dispatchers.IO) {
                            catalogManager.registerOrUpdateCaptured(
                                sourceUrl = sourceUrl,
                                directUrl = pkgUrl,
                                fileName = fileName
                            )
                        }

                        if (opResult.success) {
                            onLog("CADASTRADO [${fileEntry.stage.label}]: $fileName (receita=${if (recipeSaved) "OK" else "não"}, ${opResult.message})")
                            stats = stats.copy(pkgsRegistered = stats.pkgsRegistered + 1)
                            capturedThisEntry = true
                            break
                        } else {
                            onLog("Falha ao cadastrar $fileName: ${opResult.message}")
                        }
                    }

                    if (!capturedThisEntry) {
                        stats = stats.copy(failedItems = stats.failedItems + 1)
                    }
                }
            }

            if (nextPageUrl.isNullOrBlank() || nextPageUrl == pageUrl) {
                onLog("Todas as páginas da categoria foram concluídas!")
                clearSavedProgress()
                break
            }

            saveProgress(nextPageUrl, 0)
            currentPageUrl = nextPageUrl
            pageNumber = extractPageNumber(nextPageUrl)
        }

        onLog(
            "Resumo Formiguinha: páginas=${stats.pagesVisited}, jogos=${stats.gamesScanned}, " +
                "cadastrados=${stats.pkgsRegistered}, pulados=${stats.skippedExisting}, falhas=${stats.failedItems}"
        )
        return stats
    }

    // -------------------------------------------------------------------------
    // HTTP + Jsoup (Categoria, Post, Versões USA/EUR e /dll-.../)
    // -------------------------------------------------------------------------

    private suspend fun fetchHtmlDocument(rawUrl: String, referer: String?): Document? =
        withContext(Dispatchers.IO) {
            var currentUrl = rawUrl
            var currentReferer = referer

            for (hop in 0 until 6) {
                val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 20_000
                    readTimeout = 20_000
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", cleanUserAgent)
                    setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    setRequestProperty("Accept-Language", "pt-BR,pt;q=0.9,en-US;q=0.8,en;q=0.7")
                    if (!currentReferer.isNullOrBlank()) {
                        setRequestProperty("Referer", currentReferer)
                    }
                    cookieManager.getCookie(currentUrl)?.takeIf { it.isNotBlank() }?.let {
                        setRequestProperty("Cookie", it)
                    }
                }

                try {
                    val code = conn.responseCode
                    saveResponseCookies(currentUrl, conn)
                    if (code in 300..399) {
                        val loc = conn.getHeaderField("Location")?.trim().orEmpty()
                        if (loc.isBlank()) return@withContext null
                        currentReferer = currentUrl
                        currentUrl = URI(currentUrl).resolve(loc).toString()
                        continue
                    }
                    if (code !in 200..299) return@withContext null
                    val bytes = readStreamLimited(conn.inputStream, 1_500_000)
                    val html = bytes.toString(StandardCharsets.UTF_8)
                    return@withContext Jsoup.parse(html, currentUrl)
                } catch (_: Exception) {
                    return@withContext null
                } finally {
                    conn.disconnect()
                }
            }
            null
        }

    private fun extractCategoryGames(doc: Document): List<GamePostEntry> {
        val seen = HashSet<String>()
        val result = mutableListOf<GamePostEntry>()
        val links = doc.select("article h2.entry-title a[href], article h2 a[href], .penci-wrapper-posts-content article h2 a[href]")
        for (a in links) {
            val href = a.absUrl("href").ifBlank { a.attr("href") }.trim()
            val title = a.text().replace(Regex("\\s+"), " ").trim()
            if (href.isBlank() || title.isBlank()) continue
            if (!href.contains("superpsx.com", ignoreCase = true)) continue
            if (href.contains("/category/", ignoreCase = true)) continue
            if (seen.add(href.trimEnd('/'))) {
                result.add(GamePostEntry(title = title, postUrl = href))
            }
        }
        return result
    }

    private fun extractNextPageUrl(doc: Document, currentPageUrl: String): String? {
        val currentPage = extractPageNumber(currentPageUrl)
        val pagination = doc.selectFirst(".penci-pagination, .pagination, .nav-links") ?: doc

        pagination.selectFirst("a.next[href], a[rel=next][href]")?.let { el ->
            val u = el.absUrl("href").ifBlank { el.attr("href") }.trim()
            if (u.isNotBlank() && u != currentPageUrl) return u
        }

        pagination.select("a[href]:has(i.fa-angle-right), a[href]:has(.fa-angle-right)").firstOrNull()?.let { el ->
            val u = el.absUrl("href").ifBlank { el.attr("href") }.trim()
            if (u.isNotBlank() && u != currentPageUrl) return u
        }

        val expectedSuffix = "/page/${currentPage + 1}"
        for (a in pagination.select("a[href*='/page/']")) {
            val u = a.absUrl("href").ifBlank { a.attr("href") }.trim()
            if (u.contains(expectedSuffix)) return u
        }
        return null
    }

    private fun extractPageNumber(url: String): Int {
        val m = Regex("/page/(\\d+)/?").find(url)
        return m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
    }

    private fun extractDownloadPageUrls(postDoc: Document, postUrl: String): List<String> {
        val seen = LinkedHashSet<String>()
        for (a in postDoc.select("a[href*='/dll-']")) {
            val href = a.absUrl("href").ifBlank { a.attr("href") }.trim()
            if (href.contains("superpsx.com", ignoreCase = true)) {
                seen.add(href)
            }
        }
        if (seen.isEmpty()) {
            for (a in postDoc.select("a.spsx-btn[href], a:containsOwn(Download)[href]")) {
                val href = a.absUrl("href").ifBlank { a.attr("href") }.trim()
                if (href.contains("superpsx.com", ignoreCase = true) && href.trimEnd('/') != postUrl.trimEnd('/')) {
                    seen.add(href)
                }
            }
        }
        return seen.toList()
    }

    private fun extractVersionCandidates(
        doc: Document,
        sourceUrl: String,
        startOrder: Int
    ): List<VersionCandidate> {
        val versionSections = doc.select(".spsx-ver")
        val candidates = mutableListOf<VersionCandidate>()

        if (versionSections.isNotEmpty()) {
            versionSections.forEachIndexed { idx, verEl ->
                val verTitle = verEl.selectFirst(".spsx-ver-t, .spsx-ver-head")?.text()?.trim()
                    .orEmpty()
                    .ifBlank { doc.title().trim() }
                val files = extractOrderedFilesInContainer(verEl, doc, sourceUrl)
                if (files.isNotEmpty()) {
                    candidates.add(
                        VersionCandidate(
                            versionLabel = verTitle,
                            sourceUrl = sourceUrl,
                            regionPriority = regionPriority(verTitle),
                            originalOrder = startOrder + idx,
                            files = files
                        )
                    )
                }
            }
        } else {
            val title = doc.title().trim().ifBlank { sourceUrl }
            val files = extractOrderedFilesInContainer(doc, doc, sourceUrl)
            if (files.isNotEmpty()) {
                candidates.add(
                    VersionCandidate(
                        versionLabel = title,
                        sourceUrl = sourceUrl,
                        regionPriority = regionPriority(title),
                        originalOrder = startOrder,
                        files = files
                    )
                )
            }
        }
        return candidates
    }

    /**
     * Prioridade de região:
     *   0 = USA
     *   1 = EUR
     *   2 = Outras regiões (JPN/ASIA/etc., só se não houver USA nem EUR)
     */
    private fun regionPriority(versionLabel: String): Int {
        val upper = versionLabel.uppercase()
        return when {
            Regex("\\bUSA\\b|\\bUS\\b").containsMatchIn(upper) -> 0
            Regex("\\bEUR\\b|\\bEU\\b").containsMatchIn(upper) -> 1
            else -> 2
        }
    }

    private fun extractOrderedFilesInContainer(
        container: Element,
        doc: Document,
        sourceUrl: String
    ): List<DownloadFileEntry> {
        val fileBoxes = container.select(".spsx-file")
        val extracted = mutableListOf<DownloadFileEntry>()

        if (fileBoxes.isNotEmpty()) {
            fileBoxes.forEachIndexed { idx, box ->
                val name = box.selectFirst(".spsx-file-name")?.text()?.trim().orEmpty()
                val note = box.selectFirst(".spsx-file-note")?.text()?.trim().orEmpty()
                val hosts = extractPreferredHosts(box.select(".spsx-file-hosts a[href], a[href]"), doc)
                if (hosts.isNotEmpty()) {
                    extracted.add(
                        DownloadFileEntry(
                            stage = classifyStage(name, note),
                            name = name.ifBlank { "Arquivo ${idx + 1}" },
                            note = note,
                            originalIndex = idx,
                            hosts = hosts
                        )
                    )
                }
            }
        } else {
            val hosts = extractPreferredHosts(container.select("a[href*='mocha.'], a[href*='akirabox.']"), doc)
            if (hosts.isNotEmpty()) {
                extracted.add(
                    DownloadFileEntry(
                        stage = ItemStage.BASE,
                        name = doc.title().ifBlank { sourceUrl },
                        note = "",
                        originalIndex = 0,
                        hosts = hosts
                    )
                )
            }
        }

        // Garante ordem fixa: GAME BASE -> UPDATE -> DLC
        return extracted.sortedWith(compareBy({ it.stage.priority }, { it.originalIndex }))
    }

    private fun extractPreferredHosts(links: List<Element>, doc: Document): List<HostOption> {
        val allClickable = doc.select("a, button, [role=button], input[type=button], input[type=submit]")
        val options = mutableListOf<HostOption>()
        for (a in links) {
            val href = a.absUrl("href").ifBlank { a.attr("href") }.trim()
            if (!href.startsWith("https://", ignoreCase = true)) continue
            val low = href.lowercase()
            val hostName = when {
                low.contains("mocha.") -> "Mocha"
                low.contains("akirabox.") -> "Akirabox"
                else -> continue
            }
            val selector = if (href.contains("'")) a.cssSelector() else "a[href='$href']"
            val elIndex = allClickable.indexOf(a)
            options.add(
                HostOption(
                    hostName = hostName,
                    url = href,
                    selector = selector,
                    elementIndex = elIndex,
                    refKey = extractHostReference(href, hostName)
                )
            )
        }
        // Prioriza Mocha primeiro, depois Akirabox
        return options.sortedBy { if (it.hostName == "Mocha") 0 else 1 }.distinctBy { it.url }
    }

    private fun classifyStage(name: String, note: String): ItemStage {
        val n = name.lowercase()
        val combined = "$name $note".lowercase()
        return when {
            n.contains("dlc") || n.contains("unlocker") || n.contains("season pass") ||
                n.contains("addon") || n.contains("add-on") -> ItemStage.DLC
            n.contains("update") || n.contains("patch") -> ItemStage.UPDATE
            n.contains("game") || n.contains("base") -> ItemStage.BASE
            combined.contains("dlc") || combined.contains("unlocker") -> ItemStage.DLC
            combined.contains("update") || combined.contains("patch") -> ItemStage.UPDATE
            else -> ItemStage.BASE
        }
    }

    private fun extractHostReference(url: String, hostName: String): String {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return url
        val segments = uri.pathSegments.filter { it.isNotBlank() }
        if (hostName == "Mocha") {
            val shareIdx = segments.indexOfFirst { it.equals("share", ignoreCase = true) }
            if (shareIdx >= 0 && shareIdx + 1 < segments.size) return segments[shareIdx + 1].trim()
        }
        val slug = segments.lastOrNull().orEmpty()
        return if (hostName == "Mocha") slug.ifBlank { url } else "akira_${slug.ifBlank { url.hashCode().toString() }}"
    }

    private fun isFileAlreadyProcessed(entry: DownloadFileEntry, sourceUrl: String): Boolean {
        val recipes = WebActionRecorder.getAllRecipes(appContext)
        val hasRecipeForHost = entry.hosts.any { hostOpt ->
            recipes.any {
                WebActionRecorder.normalizeMochaRef(it.mochaRef).equals(hostOpt.refKey, ignoreCase = true)
            }
        }
        if (!hasRecipeForHost) return false

        val catalogItems = runCatching { catalogManager.getAll() }.getOrDefault(emptyList())
        val expectedType = when (entry.stage) {
            ItemStage.BASE -> "GAME"
            ItemStage.UPDATE -> "UPDATE"
            ItemStage.DLC -> "DLC"
        }
        return catalogItems.any { item ->
            item.sourceUrl.trim().removeSuffix("/").equals(sourceUrl.trim().removeSuffix("/"), ignoreCase = true) &&
                item.type.equals(expectedType, ignoreCase = true)
        }
    }

    private suspend fun fetchMochaOriginalName(mochaUrl: String): String? = withContext(Dispatchers.IO) {
        val token = extractHostReference(mochaUrl, "Mocha")
        if (token.isBlank() || token.startsWith("http")) return@withContext null
        val apiUrl = "https://mocha.my/api/shares/$token"
        val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 8_000
            requestMethod = "GET"
            setRequestProperty("User-Agent", cleanUserAgent)
            setRequestProperty("Referer", mochaUrl)
        }
        try {
            if (conn.responseCode !in 200..299) return@withContext null
            val raw = readStreamLimited(conn.inputStream, 64_000).toString(StandardCharsets.UTF_8)
            val share = JSONObject(raw).optJSONObject("share") ?: return@withContext null
            share.optString("originalName", "").trim().ifBlank { null }
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    // -------------------------------------------------------------------------
    // WebView oculta com configs idênticas à PkgLinkCaptureScreen manual
    //   - Viewport real medido/layoutado (sem 0x0)
    //   - Bloqueio de anúncios externos (isDomainPermitted)
    //   - Espera inicial de 5s + até 3 cliques consecutivos espaçados (1,5s)
    // -------------------------------------------------------------------------

    private fun isDomainPermitted(urlString: String, hostOptionUrl: String, visitedHosts: Set<String>): Boolean {
        val host = WebActionRecorder.extractHost(urlString)?.lowercase().orEmpty()
        if (host.isBlank()) return false
        val expectedHost = WebActionRecorder.extractHost(hostOptionUrl)?.lowercase().orEmpty()
        if (expectedHost.isNotBlank() && (host == expectedHost || host.endsWith(".$expectedHost"))) {
            return true
        }
        if (visitedHosts.any { h -> host == h || host.endsWith(".$h") }) {
            return true
        }
        return host.contains("superpsx.com") ||
            host.contains("mocha.") ||
            host.contains("akirabox.") ||
            host.contains("matchaup.") ||
            host.contains("filekeeper.") ||
            host.contains("cloudflare") ||
            host.contains("challenges.cloudflare") ||
            host.contains("hcaptcha") ||
            host.contains("dlproxy")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun capturePkgFromHoster(
        originUrl: String,
        hostOption: HostOption
    ): HosterCaptureResult = withContext(Dispatchers.Main) {
        var capturedPkgUrl: String? = null
        var capturedFileName: String? = null
        var isPageLoading = true
        var currentSafeUrl = hostOption.url
        val recordedSteps = Collections.synchronizedList(mutableListOf<RecordedWebStep>())
        val visited = Collections.synchronizedSet(mutableSetOf<String>()).apply {
            WebActionRecorder.extractHost(originUrl)?.let { add(it.lowercase()) }
            WebActionRecorder.extractHost(hostOption.url)?.let { add(it.lowercase()) }
        }
        val doneSignal = CompletableDeferred<Unit>()

        fun onPkgFound(url: String, cd: String? = null, mime: String? = null) {
            if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return
            if (capturedPkgUrl == null) {
                capturedPkgUrl = url.trim()
                capturedFileName = URLUtil.guessFileName(url, cd, mime).trim().ifBlank { "download.pkg" }
                WebActionRecorder.extractHost(url)?.let { visited.add(it.lowercase()) }
                doneSignal.complete(Unit)
            }
        }

        val dm = appContext.resources.displayMetrics
        val viewWidth = dm.widthPixels.coerceAtLeast(1080)
        val viewHeight = dm.heightPixels.coerceAtLeast(1920)

        val webView = WebView(appContext).apply {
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

            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean = true
                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean = false
            }

            addJavascriptInterface(
                object {
                    @JavascriptInterface
                    fun onStepClicked(rawJson: String) {
                        runCatching {
                            val o = JSONObject(rawJson)
                            val sel = o.optString("selector", "")
                            if (sel.isNotBlank()) {
                                val step = RecordedWebStep(
                                    pageUrl = o.optString("pageUrl", hostOption.url),
                                    selector = sel,
                                    text = o.optString("text", ""),
                                    href = o.optString("href", ""),
                                    tag = o.optString("tag", ""),
                                    elementIndex = o.optInt("elementIndex", -1),
                                    expectedNextHost = ""
                                )
                                val last = recordedSteps.lastOrNull()
                                if (last == null || last.selector != step.selector || last.pageUrl != step.pageUrl) {
                                    recordedSteps.add(step)
                                }
                            }
                        }
                    }

                    @JavascriptInterface
                    fun onPkgHrefFound(href: String) {
                        if (looksLikePkgUrl(href)) {
                            onPkgFound(href)
                        }
                    }
                },
                "CrawlerBridge"
            )

            setDownloadListener { url, _, contentDisposition, mimeType, _ ->
                if (!url.isNullOrBlank()) {
                    onPkgFound(url, contentDisposition, mimeType)
                }
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val u = request?.url?.toString()?.trim().orEmpty()
                    if (u.isBlank()) return false
                    if (u.contains("filekeeper.net", ignoreCase = true)) {
                        WebActionRecorder.extractHost(u)?.let { visited.add(it.lowercase()) }
                        return false
                    }
                    if (looksLikePkgUrl(u)) {
                        onPkgFound(u)
                        return true
                    }
                    if (!isDomainPermitted(u, hostOption.url, visited)) {
                        return true
                    }
                    WebActionRecorder.extractHost(u)?.let { visited.add(it.lowercase()) }
                    return false
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    isPageLoading = true
                    val safe = url.orEmpty()
                    val isNotIntermediate = !safe.contains("filekeeper.net", ignoreCase = true)
                    val isPkg = looksLikePkgUrl(safe)
                    if (safe.isNotBlank() && isNotIntermediate && !isPkg && !isDomainPermitted(safe, hostOption.url, visited)) {
                        view?.stopLoading()
                        if (currentSafeUrl.isNotBlank() && view?.url != currentSafeUrl) {
                            view?.loadUrl(currentSafeUrl)
                        }
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    isPageLoading = false
                    val safe = url.orEmpty()
                    if (safe.isNotBlank() && !looksLikePkgUrl(safe) && isDomainPermitted(safe, hostOption.url, visited)) {
                        currentSafeUrl = safe
                        WebActionRecorder.extractHost(safe)?.let { visited.add(it.lowercase()) }
                    }
                    view?.evaluateJavascript(
                        "(function(){try{window.dispatchEvent(new Event('resize'));window.dispatchEvent(new Event('scroll'));}catch(e){}})();",
                        null
                    )
                    cookieManager.flush()
                }
            }
        }

        try {
            webView.loadUrl(hostOption.url, mapOf("Referer" to originUrl))

            // 1. Aguarda carregamento inicial da página
            var loadWait = 0L
            while (isPageLoading && loadWait < 15_000L && !doneSignal.isCompleted) {
                delay(350L)
                loadWait += 350L
            }

            // 2. Aguarda o botão de download surgir no DOM (hidratação SPA)
            var buttonReady = false
            for (attempt in 1..14) {
                if (doneSignal.isCompleted) break
                val probe = evalJs(webView, PROBE_HOSTER_BUTTON_JS)
                if (probe == "PKG_LINK_FOUND") break
                if (probe == "READY") {
                    buttonReady = true
                    break
                }
                delay(450L)
            }

            if (!buttonReady && !doneSignal.isCompleted) {
                return@withContext HosterCaptureResult(
                    pkgUrl = null,
                    fileName = null,
                    steps = recordedSteps.toList(),
                    visitedHosts = visited.toList(),
                    error = "Botão de download não apareceu em ${hostOption.hostName}."
                )
            }

            // 3. Regra Akira / Mocha: espera 5 segundos antes do 1º clique
            if (!doneSignal.isCompleted) {
                delay(INITIAL_PRE_CLICK_DELAY_MS)
            }

            // 4. Até 3 cliques consecutivos não muito rápidos (1,5s entre cliques)
            var anyClickDispatched = false
            for (clickRound in 1..CONSECUTIVE_CLICK_COUNT) {
                if (doneSignal.isCompleted) break

                var innerWait = 0L
                while (isPageLoading && innerWait < 4_000L && !doneSignal.isCompleted) {
                    delay(300L)
                    innerWait += 300L
                }
                if (doneSignal.isCompleted) break

                val status = evalJs(webView, CLICK_HOSTER_BUTTON_JS)
                if (status == "PKG_LINK_FOUND") break
                if (status == "CLICKED") {
                    anyClickDispatched = true
                }

                val stepsInInterval = (CONSECUTIVE_CLICK_INTERVAL_MS / 300L).toInt().coerceAtLeast(1)
                for (tick in 1..stepsInInterval) {
                    if (doneSignal.isCompleted) break
                    evalJs(webView, CHECK_GENERATED_PKG_LINK_JS)
                    if (!doneSignal.isCompleted) delay(300L)
                }
            }

            if (!anyClickDispatched && !doneSignal.isCompleted) {
                return@withContext HosterCaptureResult(
                    pkgUrl = null,
                    fileName = null,
                    steps = recordedSteps.toList(),
                    visitedHosts = visited.toList(),
                    error = "Botão de download não ficou clicável em ${hostOption.hostName}."
                )
            }

            // 5. Aguarda resposta final do servidor/Turnstile após os cliques
            withTimeoutOrNull(16_000L) {
                while (!doneSignal.isCompleted) {
                    evalJs(webView, CHECK_GENERATED_PKG_LINK_JS)
                    delay(450L)
                }
            }

            val finalPkg = capturedPkgUrl
            if (finalPkg != null && recordedSteps.isNotEmpty()) {
                val pkgHost = WebActionRecorder.extractHost(finalPkg).orEmpty()
                val lastIdx = recordedSteps.lastIndex
                val last = recordedSteps[lastIdx]
                if (pkgHost.isNotBlank() && last.expectedNextHost.isBlank()) {
                    recordedSteps[lastIdx] = last.copy(expectedNextHost = pkgHost)
                }
            }

            HosterCaptureResult(
                pkgUrl = finalPkg,
                fileName = capturedFileName,
                steps = recordedSteps.toList(),
                visitedHosts = visited.toList(),
                error = if (finalPkg == null) "Tempo esgotado aguardando .pkg após 3 cliques." else null
            )
        } finally {
            withContext(NonCancellable) {
                runCatching {
                    webView.stopLoading()
                    webView.destroy()
                }
            }
        }
    }

    private suspend fun evalJs(webView: WebView, script: String): String {
        val d = CompletableDeferred<String>()
        webView.evaluateJavascript(script) { value ->
            d.complete(value?.trim('"') ?: "")
        }
        return withTimeoutOrNull(2_500L) { d.await() } ?: "TIMEOUT"
    }

    private fun saveResponseCookies(url: String, conn: HttpURLConnection) {
        for ((key, values) in conn.headerFields) {
            if (key != null && key.equals("Set-Cookie", ignoreCase = true)) {
                for (cookie in values) {
                    if (!cookie.isNullOrBlank()) cookieManager.setCookie(url, cookie)
                }
            }
        }
        cookieManager.flush()
    }

    private fun looksLikePkgUrl(url: String): Boolean =
        url.substringBefore("?").endsWith(".pkg", ignoreCase = true)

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

    companion object {
        const val DEFAULT_CATEGORY_URL = "https://www.superpsx.com/category/ps4/"
        private const val PREFS_NAME = "GTSTORE_FORMIGUINHA_CRAWLER"
        private const val KEY_NEXT_PAGE_URL = "next_page_url"
        private const val KEY_NEXT_GAME_INDEX = "next_game_index"

        private const val INITIAL_PRE_CLICK_DELAY_MS = 5_000L
        private const val CONSECUTIVE_CLICK_COUNT = 3
        private const val CONSECUTIVE_CLICK_INTERVAL_MS = 1_500L

        private val PROBE_HOSTER_BUTTON_JS = """
            (function() {
              var directPkg = document.querySelector('a[href*=".pkg"]');
              if (directPkg && directPkg.href) {
                if (window.CrawlerBridge) CrawlerBridge.onPkgHrefFound(directPkg.href);
                return 'PKG_LINK_FOUND';
              }
              var all = Array.from(document.querySelectorAll('button, a[href], [role="button"], input[type="button"], input[type="submit"]'));
              for (var i = 0; i < all.length; i++) {
                var el = all[i];
                var r = el.getBoundingClientRect();
                var st = window.getComputedStyle(el);
                if (r.width <= 0 || r.height <= 0 || st.display === 'none' || st.visibility === 'hidden' || el.disabled) continue;
                var txt = (el.innerText || el.textContent || el.value || '').trim().toLowerCase();
                if (txt.indexOf('download') !== -1 || txt.indexOf('baixar') !== -1) {
                  return 'READY';
                }
              }
              return 'WAITING';
            })();
        """.trimIndent()

        private val CLICK_HOSTER_BUTTON_JS = """
            (function() {
              function sel(el) {
                if (!el || el.nodeType !== 1) return '';
                if (el.id) return '#' + el.id;
                var parts = [], cur = el;
                while (cur && cur.nodeType === 1 && cur.tagName.toLowerCase() !== 'html') {
                  var part = cur.tagName.toLowerCase();
                  if (cur.id) { parts.unshift('#' + cur.id); break; }
                  var p = cur.parentElement;
                  if (p) {
                    var same = [];
                    for (var j = 0; j < p.children.length; j++) {
                      if (p.children[j].tagName === cur.tagName) same.push(p.children[j]);
                    }
                    if (same.length > 1) part += ':nth-of-type(' + (same.indexOf(cur) + 1) + ')';
                  }
                  parts.unshift(part);
                  cur = p;
                }
                return parts.join(' > ');
              }
              var directPkg = document.querySelector('a[href*=".pkg"]');
              if (directPkg && directPkg.href) {
                if (window.CrawlerBridge) CrawlerBridge.onPkgHrefFound(directPkg.href);
                return 'PKG_LINK_FOUND';
              }
              var all = Array.from(document.querySelectorAll('button, a[href], [role="button"], input[type="button"], input[type="submit"]'));
              for (var i = 0; i < all.length; i++) {
                var el = all[i];
                var r = el.getBoundingClientRect();
                var st = window.getComputedStyle(el);
                if (r.width <= 0 || r.height <= 0 || st.display === 'none' || st.visibility === 'hidden' || el.disabled) continue;
                var txt = (el.innerText || el.textContent || el.value || '').trim().toLowerCase();
                if (txt.indexOf('download') !== -1 || txt.indexOf('baixar') !== -1) {
                  if (window.CrawlerBridge) {
                    CrawlerBridge.onStepClicked(JSON.stringify({
                      pageUrl: location.href || '',
                      selector: sel(el),
                      text: (el.innerText || el.textContent || el.value || '').trim().slice(0, 120),
                      href: el.href || el.getAttribute('href') || '',
                      tag: (el.tagName || '').toLowerCase(),
                      elementIndex: i
                    }));
                  }
                  if ((el.getAttribute('target') || '').toLowerCase() === '_blank') {
                    try { el.removeAttribute('target'); } catch (e) {}
                  }
                  el.click();
                  return 'CLICKED';
                }
              }
              return 'WAITING';
            })();
        """.trimIndent()

        private val CHECK_GENERATED_PKG_LINK_JS = """
            (function() {
              var links = document.querySelectorAll('a[href*=".pkg"], body > a[href^="http"]');
              for (var i = 0; i < links.length; i++) {
                var href = links[i].href || links[i].getAttribute('href') || '';
                if (/\.pkg(\?|$)/i.test(href) && window.CrawlerBridge) {
                  CrawlerBridge.onPkgHrefFound(href);
                  return 'FOUND';
                }
              }
              return 'WAITING';
            })();
        """.trimIndent()
    }
}
