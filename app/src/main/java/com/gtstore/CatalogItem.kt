package com.gtstore

data class CatalogItem(
    val catalogIndex: Int,
    val title: String,
    val contentId: String,
    val category: String,
    val type: String,
    val version: String,
    val size: Long,
    val digest: String,
    val digestMatches: Boolean,
    val url: String,

    // URL original do site onde o PKG foi encontrado.
    // Usada pelo botão ATUALIZAR.
    val sourceUrl: String = "",

    // Nome do arquivo descoberto durante a captura.
    val fileName: String = "",

    val iconFile: String = "",

    // Timestamp (epoch ms) da última atualização do link de download.
    val urlUpdatedAt: Long = 0L,

    // Nome limpo do jogo (para agrupamento no catálogo estilo SuperPSX)
    val gameName: String = "",

    // Região normalizada (PT-BR, USA, EUR, JPN, ASIA, OUTRO)
    val region: String = "",

    // Rótulo da versão/bloco na origem (ex.: Ver 1: CUSA08519 - EUR)
    val versionLabel: String = ""
) {
    val indexString: String
        get() = catalogIndex
            .toString()
            .padStart(6, '0')

    fun resolvedCusa(): String = CatalogMetadataHelper.extractCusa(contentId, fileName, versionLabel)

    fun resolvedRegion(): String = CatalogMetadataHelper.resolveRegion(
        explicitRegion = region,
        versionLabel = versionLabel,
        fileName = fileName,
        contentId = contentId
    )

    fun resolvedGameName(): String = CatalogMetadataHelper.resolveGameName(
        explicitGameName = gameName,
        title = title
    )
}

object CatalogMetadataHelper {
    private val CUSA_REGEX = Regex("CUSA\\d{5}", RegexOption.IGNORE_CASE)

    fun extractCusa(vararg sources: String): String {
        for (src in sources) {
            if (src.isBlank()) continue
            val m = CUSA_REGEX.find(src)
            if (m != null) return m.value.uppercase()
        }
        return ""
    }

    fun cleanGameName(raw: String): String {
        var s = raw.trim()
        if (s.isBlank()) return ""
        s = s.replace(Regex("[\\uF000-\\uF8FF]"), " ")
            .replace("™", "")
            .replace("®", "")
            .replace("©", "")
            .replace(Regex("^download\\s+", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*[-|]\\s*(?:superpsx(?:\\.com)?|download(?:\\s+links)?)\\s*$", RegexOption.IGNORE_CASE), "")
            .replace(
                Regex("\\[(?:UPDATE|PATCH|DLC|PS4|PKG|ISO|FPKG|BACKPORT|FIX|CUSA\\d{5}|USA|EUR|EU|US|PT[-_]?BR|JPN|JP|ASIA|v\\d[^\\]]*)[^\\]]*]", RegexOption.IGNORE_CASE),
                " "
            )
            .replace(
                Regex("\\((?:PS4|PKG|ISO|FPKG|CUSA\\d{5}|USA|EUR|EU|US|PT[-_]?BR|JPN|JP|ASIA)\\)", RegexOption.IGNORE_CASE),
                " "
            )
            .replace(Regex("(?:\\s+(?:PS4|PKG|FPKG|ISO|FREE\\s+DOWNLOAD|DOWNLOAD))+\\s*$", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trim('-', '|', ':')
            .trim()
        return s
    }

    fun isGenericGameName(raw: String): Boolean {
        val norm = normalizedGameKey(raw)
        if (norm.length < 2) return true
        return norm in setOf(
            "download",
            "download links",
            "downloads",
            "links",
            "superpsx",
            "superpsx com",
            "ps4",
            "pkg",
            "ps4 pkg",
            "ps4 games",
            "versao unica",
            "post direto",
            "arquivo ps4",
            "sem titulo",
            "jogo ps4",
            "game",
            "base"
        )
    }

    fun normalizedGameKey(raw: String): String {
        val cleaned = cleanGameName(raw).ifBlank { raw.trim() }
        if (cleaned.isBlank()) return ""
        val nfd = java.text.Normalizer.normalize(cleaned, java.text.Normalizer.Form.NFD)
        return Regex("\\p{InCombiningDiacriticalMarks}+").replace(nfd, "")
            .lowercase()
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()
    }

    fun resolveGameName(explicitGameName: String, title: String): String {
        val cleanExplicit = cleanGameName(explicitGameName)
        if (cleanExplicit.isNotBlank() && !isGenericGameName(cleanExplicit)) return cleanExplicit
        val fromTitle = cleanGameName(title)
        return fromTitle.ifBlank { title.trim().ifBlank { "Sem título" } }
    }

    fun resolveRegion(
        explicitRegion: String = "",
        versionLabel: String = "",
        fileName: String = "",
        contentId: String = ""
    ): String {
        val normExplicit = normalizeRegionTag(explicitRegion)
        if (normExplicit.isNotBlank()) return normExplicit

        val combined = "$versionLabel $fileName"
        val fromCombined = detectRegionInText(combined)
        if (fromCombined.isNotBlank()) return fromCombined

        val cidUpper = contentId.trim().uppercase()
        return when {
            cidUpper.startsWith("UP") -> "USA"
            cidUpper.startsWith("EP") -> "EUR"
            cidUpper.startsWith("JP") -> "JPN"
            cidUpper.startsWith("HP") || cidUpper.startsWith("KP") -> "ASIA"
            else -> "OUTRO"
        }
    }

    fun normalizeRegionTag(raw: String): String {
        val up = raw.trim().uppercase()
        return when {
            up.isBlank() -> ""
            up == "PT-BR" || up == "PT_BR" || up == "PTBR" || up == "BRAZIL" || up == "BRASIL" -> "PT-BR"
            up == "USA" || up == "US" || up == "NTSC-U" -> "USA"
            up == "EUR" || up == "EU" || up == "PAL" -> "EUR"
            up == "JPN" || up == "JP" || up == "JAPAN" || up == "NTSC-J" -> "JPN"
            up == "ASIA" || up == "AS" || up == "HK" || up == "CN" || up == "KOR" || up == "CH" -> "ASIA"
            up == "OUTRO" || up == "OTHER" -> "OUTRO"
            else -> detectRegionInText(up).ifBlank { up }
        }
    }

    fun detectRegionInText(raw: String): String {
        val up = raw.uppercase()
        if (up.isBlank()) return ""
        return when {
            Regex("\\b(PT[-_]?BR|BRAZIL|BRAZILIAN|BRASIL|PORTUGUESE|PORTUGUES)\\b").containsMatchIn(up) -> "PT-BR"
            Regex("\\b(USA|US|NTSC[-_]?U)\\b").containsMatchIn(up) -> "USA"
            Regex("\\b(EUR|EU|PAL)\\b").containsMatchIn(up) -> "EUR"
            Regex("\\b(JPN|JP|JAPAN|NTSC[-_]?J)\\b").containsMatchIn(up) -> "JPN"
            Regex("\\b(ASIA|ASI|HK|CHN|CHT|KOR|CN)\\b").containsMatchIn(up) -> "ASIA"
            else -> ""
        }
    }

    fun regionSortWeight(region: String): Int {
        return when (normalizeRegionTag(region)) {
            "PT-BR" -> 0
            "USA" -> 1
            "EUR" -> 2
            "ASIA" -> 3
            "JPN" -> 4
            else -> 5
        }
    }

    private fun hasVariantToken(combinedLower: String, pattern: String): Boolean {
        return Regex("(?:^|[^a-z0-9])(?:$pattern)(?=$|[^a-z0-9])", RegexOption.IGNORE_CASE)
            .containsMatchIn(combinedLower)
    }

    private fun hasFpsVariantToken(combinedLower: String, fpsNumber: String): Boolean {
        return Regex(
            "(?:^|[^a-z0-9]|(?<=\\dp))(?:$fpsNumber)[._\\s-]*fps(?=$|[^a-z0-9]|(?:720|900|1080|1440)p)",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(combinedLower)
    }

    private fun hasResolutionVariantToken(combinedLower: String, resolution: String): Boolean {
        return Regex(
            "(?:^|[^a-z0-9]|(?<=fps))$resolution(?=$|[^a-z0-9]|(?:30|60|120)[._\\s-]*fps|fps)",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(combinedLower)
    }

    fun isOptionalFixName(vararg sources: String): Boolean {
        val combined = sources.joinToString(" ").lowercase()
        return hasVariantToken(combined, "optional[._\\s-]*fix|fix[._\\s-]*only")
    }

    fun extractRawFirmwareBracketTag(vararg sources: String): String {
        val combined = sources.joinToString(" ")
        if (combined.isBlank()) return ""
        val bracketMatches = Regex("\\[([^\\]]+)]").findAll(combined)
        for (m in bracketMatches) {
            val inside = m.groupValues[1].trim()
            if (hasVariantToken(inside.lowercase(), "5\\.05|6\\.72|7\\.xx|7\\.02|7\\.55|8\\.xx|9\\.00|11\\.00")) {
                return inside
            }
        }
        return ""
    }

    fun extractFirmwareTagSignature(vararg sources: String): String {
        val combined = sources.joinToString(" ")
        if (combined.isBlank()) return ""
        val tokens = linkedSetOf<String>()
        val bracketMatches = Regex("\\[([^\\]]+)]").findAll(combined)
        for (m in bracketMatches) {
            val inside = m.groupValues[1].trim()
            if (hasVariantToken(inside.lowercase(), "5\\.05|6\\.72|7\\.xx|7\\.02|7\\.55|8\\.xx|9\\.00|11\\.00")) {
                val cleaned = inside.lowercase()
                    .replace(Regex("[^a-z0-9.+_-]+"), "-")
                    .trim('-')
                if (cleaned.isNotBlank()) tokens.add("fw:$cleaned")
            }
        }
        if (tokens.isEmpty()) {
            val inlineFw = Regex("(?:^|[^a-z0-9])(?:fix|backport|bp)[._\\s-]*(5\\.05|6\\.72|9\\.00|11\\.00)(?=$|[^a-z0-9])", RegexOption.IGNORE_CASE)
                .findAll(combined)
                .map { "fw:${it.groupValues[1].lowercase()}" }
                .toList()
            tokens.addAll(inlineFw)
        }
        return tokens.sorted().joinToString("|")
    }

    fun variantSignature(vararg sources: String): String {
        val parts = linkedSetOf<String>()
        if (isOptionalFixName(*sources)) {
            parts.add("optional_fix")
        }
        val combinedLower = sources.joinToString(" ").lowercase()
        if (hasVariantToken(combinedLower, "free[._\\s-]*cam")) {
            parts.add("free_cam")
        }
        if (hasFpsVariantToken(combinedLower, "30")) {
            parts.add("30fps")
        }
        if (hasFpsVariantToken(combinedLower, "60")) {
            parts.add("60fps")
        }
        if (hasFpsVariantToken(combinedLower, "120")) {
            parts.add("120fps")
        }
        if (hasResolutionVariantToken(combinedLower, "720p")) {
            parts.add("720p")
        }
        if (hasResolutionVariantToken(combinedLower, "900p")) {
            parts.add("900p")
        }
        if (hasResolutionVariantToken(combinedLower, "1080p")) {
            parts.add("1080p")
        }
        if (hasResolutionVariantToken(combinedLower, "1440p")) {
            parts.add("1440p")
        }
        if (hasVariantToken(combinedLower, "frame[._\\s-]*pacing(?:[._\\s-]*fix)?")) {
            parts.add("frame_pacing")
        }
        if (hasVariantToken(combinedLower, "modded|mod[._\\s-]*menu|mods|cheat|trainer")) {
            parts.add("modded")
        }
        val fw = extractFirmwareTagSignature(*sources)
        if (fw.isNotBlank()) {
            parts.add(fw)
        }
        return parts.joinToString("|")
    }

    fun areVariantsConflicting(
        existingVariant: String,
        incomingVariant: String,
        strictFirmware: Boolean = false
    ): Boolean {
        val aTokens = existingVariant.split('|').filter { it.isNotBlank() }.toSet()
        val bTokens = incomingVariant.split('|').filter { it.isNotBlank() }.toSet()

        val exclusiveFlags = listOf(
            "optional_fix",
            "free_cam",
            "30fps",
            "60fps",
            "120fps",
            "720p",
            "900p",
            "1080p",
            "1440p",
            "frame_pacing",
            "modded"
        )
        for (flag in exclusiveFlags) {
            if ((flag in aTokens) != (flag in bTokens)) return true
        }

        val aFw = aTokens.filter { it.startsWith("fw:") }.sorted()
        val bFw = bTokens.filter { it.startsWith("fw:") }.sorted()
        if (aFw.isNotEmpty() && bFw.isNotEmpty() && aFw != bFw) {
            return true
        }
        if (strictFirmware && aFw != bFw) {
            return true
        }
        return false
    }

    fun buildVariantDisplayTags(
        fileName: String,
        versionLabel: String = "",
        baseTitle: String = "",
        includeFirmwareTag: Boolean = false
    ): String {
        val sig = variantSignature(fileName, versionLabel)
        if (sig.isBlank()) return ""
        val tokens = sig.split('|').toSet()
        val tags = ArrayList<String>()
        if ("optional_fix" in tokens && !baseTitle.contains("OptionalFix", ignoreCase = true)) {
            tags.add("[OptionalFix]")
        }
        if ("modded" in tokens && !baseTitle.contains("Modded", ignoreCase = true)) {
            tags.add("[Modded]")
        }
        if ("free_cam" in tokens && !baseTitle.contains("Free Cam", ignoreCase = true)) {
            tags.add("[Free Cam]")
        }
        when {
            "30fps" in tokens && "frame_pacing" in tokens && !baseTitle.contains("30fps", ignoreCase = true) ->
                tags.add("[30fps Fix]")
            "30fps" in tokens && !baseTitle.contains("30fps", ignoreCase = true) ->
                tags.add("[30fps]")
            "60fps" in tokens && !baseTitle.contains("60fps", ignoreCase = true) ->
                tags.add("[60fps]")
            "120fps" in tokens && !baseTitle.contains("120fps", ignoreCase = true) ->
                tags.add("[120fps]")
            "frame_pacing" in tokens && !baseTitle.contains("Frame Pacing", ignoreCase = true) ->
                tags.add("[Frame Pacing Fix]")
        }
        when {
            "720p" in tokens && !baseTitle.contains("720p", ignoreCase = true) ->
                tags.add("[720p]")
            "900p" in tokens && !baseTitle.contains("900p", ignoreCase = true) ->
                tags.add("[900p]")
            "1080p" in tokens && !baseTitle.contains("1080p", ignoreCase = true) ->
                tags.add("[1080p]")
            "1440p" in tokens && !baseTitle.contains("1440p", ignoreCase = true) ->
                tags.add("[1440p]")
        }
        if (includeFirmwareTag) {
            val rawFw = extractRawFirmwareBracketTag(fileName, versionLabel)
            if (rawFw.isNotBlank() && !baseTitle.contains(rawFw, ignoreCase = true)) {
                tags.add("[$rawFw]")
            }
        }
        return tags.joinToString(" ")
    }
}
