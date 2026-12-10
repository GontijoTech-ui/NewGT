package com.gtstore.agent

import java.net.URI

/**
 * Sites que o agente pode abrir: só os que o usuário citou no pedido (ou liberou na tela).
 * Corta a principal rota de prompt injection: uma página mandando o agente a outro site.
 */
object Allowlist {
    private val hosts = LinkedHashSet<String>()
    private val URL_RE = Regex("https?://[^\\s<>\"')]+", RegexOption.IGNORE_CASE)
    private val DOMAIN_RE = Regex("\\b(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\\.)+[a-z]{2,}\\b", RegexOption.IGNORE_CASE)
    private val TRAILING_PUNCT = Regex("[,.;:!?\\])}>]+$")

    private fun norm(h: String) = h.lowercase().removePrefix("www.").trimEnd('.')

    @Synchronized
    fun seed(userText: String) {
        hosts.clear()
        URL_RE.findAll(userText).forEach { m ->
            val cleanedUrl = m.value.replace(TRAILING_PUNCT, "")
            try { URI(cleanedUrl).host?.let { hosts.add(norm(it)) } } catch (_: Exception) { }
        }
        DOMAIN_RE.findAll(userText).forEach { m ->
            val cleanedHost = norm(m.value)
            if (cleanedHost.isNotBlank()) hosts.add(cleanedHost)
        }
    }

    @Synchronized
    fun allow(host: String) {
        val clean = norm(host)
        if (clean.isNotBlank()) hosts.add(clean)
    }

    @Synchronized
    fun hosts(): List<String> = hosts.toList()

    @Synchronized
    fun isAllowed(url: String): Boolean {
        val h = try { URI(url).host?.let { norm(it) } } catch (_: Exception) { null } ?: return false
        return hosts.any { h == it || h.endsWith(".$it") }
    }
}
