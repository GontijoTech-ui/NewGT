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
            .replace(Regex("\\[(?:UPDATE|PATCH|DLC|PS4|PKG|BACKPORT|FIX)[^\\]]*]", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("\\s+(?:PS4|PKG)\\s*$", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return s
    }

    fun resolveGameName(explicitGameName: String, title: String): String {
        val cleanExplicit = cleanGameName(explicitGameName)
        if (cleanExplicit.isNotBlank()) return cleanExplicit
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

    fun isOptionalFixName(vararg sources: String): Boolean {
        val combined = sources.joinToString(" ").lowercase()
        return Regex("\\boptional[._\\s-]*fix\\b").containsMatchIn(combined) ||
            Regex("\\bfix[._\\s-]*only\\b").containsMatchIn(combined)
    }

    fun extractFirmwareTagSignature(vararg sources: String): String {
        val combined = sources.joinToString(" ")
        if (combined.isBlank()) return ""
        val tokens = linkedSetOf<String>()
        val bracketMatches = Regex("\\[([^\\]]+)]").findAll(combined)
        for (m in bracketMatches) {
            val inside = m.groupValues[1].trim()
            if (Regex("\\b(?:5\\.05|6\\.72|7\\.xx|7\\.02|7\\.55|8\\.xx|9\\.00|11\\.00)\\b", RegexOption.IGNORE_CASE).containsMatchIn(inside)) {
                val cleaned = inside.lowercase()
                    .replace(Regex("[^a-z0-9.+_-]+"), "-")
                    .trim('-')
                if (cleaned.isNotBlank()) tokens.add("fw:$cleaned")
            }
        }
        if (tokens.isEmpty()) {
            val inlineFw = Regex("(?:fix|backport|bp)[._\\s-]*(5\\.05|6\\.72|9\\.00|11\\.00)", RegexOption.IGNORE_CASE)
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
        if (Regex("\\bfree[._\\s-]*cam\\b").containsMatchIn(combinedLower)) {
            parts.add("free_cam")
        }
        if (Regex("\\b60[._\\s-]*fps\\b").containsMatchIn(combinedLower)) {
            parts.add("60fps")
        }
        val fw = extractFirmwareTagSignature(*sources)
        if (fw.isNotBlank()) {
            parts.add(fw)
        }
        return parts.joinToString("|")
    }

    fun areVariantsConflicting(existingVariant: String, incomingVariant: String): Boolean {
        val aOpt = existingVariant.contains("optional_fix")
        val bOpt = incomingVariant.contains("optional_fix")
        if (aOpt != bOpt) return true
        val aCam = existingVariant.contains("free_cam")
        val bCam = incomingVariant.contains("free_cam")
        if (aCam != bCam) return true
        if (existingVariant.isNotBlank() && incomingVariant.isNotBlank() && existingVariant != incomingVariant) {
            return true
        }
        return false
    }
}
