package com.gtstore.agent

import java.net.URI

/**
 * Política de segurança do agente. Duas ameaças reais:
 *  1. prompt injection: a página (ou um anúncio) manda o modelo fazer algo;
 *  2. o WebView alcançar a rede local do aparelho/roteador.
 * Só usa java.net.URI (sem Android), então dá para testar em JVM pura.
 */
object BrowserPolicy {
    const val MAX_ACTIONS_PER_RUN = 25
    const val STEP_TIMEOUT_MS = 15_000L
    const val LOAD_TIMEOUT_MS = 20_000L

    private val IPV4 = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")

    /** Clique/envio com efeito no mundo real → pede confirmação ao usuário. */
    private val RISKY_LABEL = Regex(
        "\\b(pagar|comprar|finalizar|confirmar|enviar|transferir|excluir|apagar|remover|assinar|cancelar|" +
            "pay|buy|purchase|order|checkout|confirm|submit|send|delete|remove|subscribe|transfer)\\b",
        RegexOption.IGNORE_CASE
    )

    fun isPrivateHost(rawHost: String): Boolean {
        val h = rawHost.lowercase().trimEnd('.')
        if (h.isEmpty() || h.startsWith("[")) return true // literal IPv6: bloqueia
        if (h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local") || h.endsWith(".internal")) return true
        val m = IPV4.matchEntire(h)
        if (m != null) {
            val a = m.groupValues[1].toInt()
            val b = m.groupValues[2].toInt()
            return a == 10 || a == 127 || a == 0 ||
                (a == 169 && b == 254) || (a == 192 && b == 168) || (a == 172 && b in 16..31)
        }
        return !h.contains('.') // sem ponto ("intranet", IP em decimal "2130706433")
    }

    /** Só https público, sem usuário/senha na URL. */
    fun parseHttpsUrl(raw: String): URI? = try {
        val u = URI(raw.trim())
        val host = u.host
        if (u.scheme?.lowercase() != "https" || u.userInfo != null || host == null || isPrivateHost(host)) null else u
    } catch (_: Exception) {
        null
    }

    fun siteOf(host: String): String = host.lowercase().removePrefix("www.")

    fun isRiskyElement(el: PageElement): Boolean =
        (el.tag == "button" || el.tag == "input" || el.tag == "a") && RISKY_LABEL.containsMatchIn(el.label)

    /** Página com campo de senha/cartão: qualquer envio de formulário exige confirmação. */
    fun pageHasSensitiveFields(s: PageSnapshot): Boolean = s.elements.any { it.sensitive }
}
