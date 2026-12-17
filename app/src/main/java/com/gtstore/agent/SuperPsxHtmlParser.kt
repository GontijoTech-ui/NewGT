package com.gtstore.agent

import com.gtstore.CatalogMetadataHelper
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.text.Normalizer

internal enum class FileKind(val label: String, val priority: Int) {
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

internal enum class RegionRank(val weight: Int) {
    PT_BR(0),
    USA(1),
    EUR(2),
    ASIA(3),
    JPN(4),
    OTHER(5)
}

internal data class CategoryPost(
    val title: String,
    val postUrl: String
)

internal data class HosterLink(
    val hostName: String,
    val url: String
)

internal data class DownloadFileEntry(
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

internal data class VersionBlock(
    val title: String,
    val regionRank: RegionRank,
    val files: List<DownloadFileEntry>
) {
    val cusa: String
        get() = CatalogMetadataHelper.extractCusa(title)
    val regionTag: String
        get() = CatalogMetadataHelper.resolveRegion(versionLabel = title)
}

/**
 * Parser HTML/URL puro (sem dependências android.*) para páginas do SuperPSX e validação de extensões PKG.
 * Executado em produção pelo [FormiguinhaCatalogCrawler] e testado diretamente em JVM.
 */
internal object SuperPsxHtmlParser {

    val NON_PKG_EXTENSIONS = setOf(
        "rar", "zip", "7z", "tar", "gz", "bz2", "xz", "tgz", "tbz2",
        "iso", "img", "nrg", "mds", "cue", "ccd", "pup",
        "txt", "nfo", "pdf", "doc", "docx", "rtf", "md",
        "exe", "msi", "bat", "cmd", "sh", "apk", "ipa", "dmg",
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "svg",
        "mp3", "wav", "flac", "ogg", "mp4", "mkv", "avi", "mov",
        "html", "htm", "url", "lnk", "torrent", "sfv", "md5", "sha1", "par2",
        "z01", "z02", "r00", "r01", "r02", "part", "tmp"
    )

    private val DL_SLUG_REGEX = Regex(
        """(?:^|/)(?:dll?-[^/]+|[^/]+-dll?)(?:/|$)""",
        RegexOption.IGNORE_CASE
    )

    private val DOWNLOAD_TEXT_EXACT_REGEX = Regex(
        """^(?:free\s+)?download(?:\s+(?:links?|now|pkg|fpkg|game|ps4|here))?$""",
        RegexOption.IGNORE_CASE
    )

    private val DOWNLOAD_TEXT_PHRASE_REGEX = Regex(
        """^(?!.*how\s+to)(?:free\s+)?(?:download\s+(?:links?|pkg|fpkg|game|now|here|mirror|ps4)|get\s+(?:download\s+)?links?)""",
        RegexOption.IGNORE_CASE
    )

    fun parseCategoryPage(html: String, baseUrl: String): Pair<List<CategoryPost>, String?> {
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

    fun preservePageQuery(nextUrl: String?, currentPageUrl: String): String? {
        val cleanNext = nextUrl?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val curQuery = runCatching { URI(currentPageUrl).rawQuery }.getOrNull()?.takeIf { it.isNotBlank() }
        val nextHasQuery = runCatching { !URI(cleanNext).rawQuery.isNullOrBlank() }.getOrDefault(cleanNext.contains("?"))
        return if (!curQuery.isNullOrBlank() && !nextHasQuery) {
            val base = cleanNext.substringBefore("#")
            val frag = if (cleanNext.contains("#")) "#" + cleanNext.substringAfter("#") else ""
            "$base?$curQuery$frag"
        } else {
            cleanNext
        }
    }

    fun findNextPageUrl(doc: Document, currentPageUrl: String): String? {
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

    fun isHosterRedirectOrShareUrl(url: String): Boolean {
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

    fun isSameSuperPsxUrl(a: String, b: String): Boolean {
        fun canonical(u: String): String {
            val parsed = runCatching { URI(u.trim()) }.getOrNull()
                ?: return u.trim().trimEnd('/').lowercase()
            val host = parsed.host?.lowercase()?.removePrefix("www.").orEmpty()
            val path = parsed.path?.trimEnd('/').orEmpty().lowercase()
            val query = parsed.rawQuery?.takeIf { it.isNotBlank() }?.let { "?$it" }.orEmpty()
            return "$host$path$query"
        }
        return canonical(a) == canonical(b)
    }

    fun isExcludedLayoutChrome(el: Element): Boolean {
        val chrome = el.closest(
            "header#header, header.site-header, header.penci-header-wrap, nav, footer, aside, #sidebar, " +
                ".penci-sidebar-content, .penci-related-posts, .post-share-box, .spsx-hdr, " +
                ".comments-area, #comments, .penci-pagination"
        )
        if (chrome != null) return true
        val headerEl = el.closest("header") ?: return false
        return headerEl.closest("article, .entry-content, .post-entry, .post-content, .spsx-ph") == null
    }

    fun extractCandidateUrlFromElement(el: Element, baseUrl: String): String {
        val href = el.absUrl("href").trim().ifBlank { el.attr("href").trim() }
        if (href.isNotBlank() && !href.startsWith("#") && !href.startsWith("javascript:", ignoreCase = true)) {
            return if (href.startsWith("http", ignoreCase = true)) href
            else runCatching { URL(URL(baseUrl), href).toString() }.getOrDefault(href)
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

    fun extractDownloadPageUrl(postHtml: String, postUrl: String): String? {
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
                val parsed = runCatching { URI(href) }.getOrNull() ?: return@mapNotNull null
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

        val dlSlugLink = eligibleAnchors.firstOrNull { (_, href) ->
            val path = runCatching { URI(href).path.orEmpty() }.getOrDefault(href)
            DL_SLUG_REGEX.containsMatchIn(path)
        }?.second
        if (!dlSlugLink.isNullOrBlank()) return dlSlugLink

        val downloadTextLink = eligibleAnchors.firstOrNull { (el, _) ->
            val txt = el.text().trim()
            val isSpsxCta = el.hasClass("spsx-cta") || el.hasClass("spsx-btn") ||
                el.closest(".spsx-ph-act, .spsx-dl") != null
            DOWNLOAD_TEXT_EXACT_REGEX.matches(txt) ||
                DOWNLOAD_TEXT_PHRASE_REGEX.containsMatchIn(txt) ||
                (isSpsxCta && (txt.isBlank() ||
                    txt.contains("download", ignoreCase = true) ||
                    txt.contains("baixar", ignoreCase = true) ||
                    txt.contains("link", ignoreCase = true) ||
                    txt.contains("pkg", ignoreCase = true) ||
                    txt.contains("mirror", ignoreCase = true)))
        }?.second
        if (!downloadTextLink.isNullOrBlank()) return downloadTextLink

        val fallbackHeaderDllLink = doc.select("a[href*='/dll-'], a[href*='/dl-']")
            .filterNot {
                it.closest("nav, footer, aside, #sidebar, .penci-sidebar-content, .penci-related-posts, .comments-area, #comments, .penci-pagination") != null
            }
            .mapNotNull { el ->
                val href = extractCandidateUrlFromElement(el, postUrl)
                val parsed = runCatching { URI(href) }.getOrNull() ?: return@mapNotNull null
                val host = parsed.host?.lowercase().orEmpty()
                val path = parsed.path.orEmpty()
                if (!host.contains("superpsx") || isSameSuperPsxUrl(href, postUrl)) return@mapNotNull null
                if (DL_SLUG_REGEX.containsMatchIn(path)) href else null
            }
            .firstOrNull()
        if (!fallbackHeaderDllLink.isNullOrBlank()) return fallbackHeaderDllLink

        val hasMainVersionBlocks = doc.select(".spsx-ver, .spsx-file").any { !isExcludedLayoutChrome(it) }
        if (hasMainVersionBlocks) return postUrl
        return null
    }

    fun extractDirectPostHostEntries(postHtml: String, postUrl: String): List<DownloadFileEntry> {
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

    fun summarizePostLinksForDiag(postHtml: String, postUrl: String): String {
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

    fun pickAllVersionsWithSupportedHosters(dllHtml: String, baseUrl: String = ""): List<VersionBlock> {
        val doc = if (baseUrl.isNotBlank()) Jsoup.parse(dllHtml, baseUrl) else Jsoup.parse(dllHtml)
        val versionElements = doc.select(".spsx-ver").filterNot { isExcludedLayoutChrome(it) }
        val candidates = ArrayList<VersionBlock>()

        if (versionElements.isNotEmpty()) {
            for (verEl in versionElements) {
                val verTitle = verEl.selectFirst(".spsx-ver-t")?.text()?.trim().orEmpty()
                    .ifBlank { verEl.selectFirst("h3, h4, strong")?.text()?.trim().orEmpty() }
                    .ifBlank { "Versão" }
                val files = parseFilesInContainer(verEl, baseUrl)
                if (files.any { it.hasSupportedHoster() }) {
                    candidates.add(VersionBlock(verTitle, classifyRegion(verTitle), files))
                }
            }
        } else {
            val mainContainer = doc.selectFirst(".entry-content, article .post-entry, .post-content, main article") ?: doc.body()
            val files = parseFilesInContainer(mainContainer, baseUrl)
            if (files.any { it.hasSupportedHoster() }) {
                candidates.add(VersionBlock("Versão Única", RegionRank.OTHER, files))
            }
        }

        return candidates.sortedBy { it.regionRank.weight }
    }

    fun parseFilesInContainer(container: Element, baseUrl: String = ""): List<DownloadFileEntry> {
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
            val hostAnchors = row.select(
                ".spsx-file-hosts a[href], .spsx-file-hosts [data-url], .spsx-file-hosts [data-href], .spsx-file-hosts [onclick], a[href]"
            ).distinct()
            for (a in hostAnchors) {
                val href = extractCandidateUrlFromElement(a, baseUrl.ifBlank { row.baseUri() })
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

    fun classifyRegion(versionTitle: String): RegionRank {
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

    fun classifyFileKind(name: String, note: String): FileKind {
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

    fun normalizeTextForLanguage(raw: String): String {
        val nfd = Normalizer.normalize(raw, Normalizer.Form.NFD)
        return Regex("\\p{InCombiningDiacriticalMarks}+").replace(nfd, "")
    }

    fun extractFilenameFromDisposition(contentDisposition: String?): String {
        val raw = contentDisposition.orEmpty()
        if (raw.isBlank()) return ""
        val match = Regex("filename\\*?=(?:UTF-8''|\"?)([^\";]+)", RegexOption.IGNORE_CASE).find(raw)
        return match?.groupValues?.get(1)?.trim()?.trim('"').orEmpty()
    }

    fun hasNonPkgExtension(nameOrUrl: String?): Boolean {
        val raw = nameOrUrl?.trim().orEmpty()
        if (raw.isBlank()) return false
        val clean = raw.substringBefore('?').substringBefore('#').trim().lowercase()
        if (clean.endsWith(".pkg")) return false
        val lastSegment = clean.substringAfterLast('/')
        if (!lastSegment.contains('.')) return false
        val ext = lastSegment.substringAfterLast('.')
        return ext in NON_PKG_EXTENSIONS || Regex("^r\\d{2}$").matches(ext) || Regex("^z\\d{2}$").matches(ext)
    }

    fun isNonPkgDownload(url: String, contentDisposition: String? = null): Boolean {
        val dispName = extractFilenameFromDisposition(contentDisposition)
        if (dispName.isNotBlank() && hasNonPkgExtension(dispName)) return true
        val rawQuery = runCatching { URI(url).rawQuery }.getOrNull().orEmpty()
        if (rawQuery.isNotBlank()) {
            val queryDisp = rawQuery.split('&')
                .firstOrNull { it.startsWith("response-content-disposition=", ignoreCase = true) }
                ?.substringAfter('=')
                ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }
            val queryName = extractFilenameFromDisposition(queryDisp)
            if (queryName.isNotBlank() && hasNonPkgExtension(queryName)) return true
        }
        return hasNonPkgExtension(url)
    }

    fun looksLikePkgUrl(url: String, contentDisposition: String? = null): Boolean {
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
}
