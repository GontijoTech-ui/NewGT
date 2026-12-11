package com.gtstore.agent

import org.json.JSONObject

data class PageElement(
    val ref: Int,
    val tag: String,
    val type: String?,
    val label: String,
    val href: String?,
    val sensitive: Boolean,
    val disabled: Boolean
)

data class PageSnapshot(
    val url: String,
    val title: String,
    val text: String,
    val elements: List<PageElement>,
    val scrollY: Int,
    val scrollMax: Int,
    val rawLastAction: JSONObject? = null
) {
    /** Formato compacto para o modelo: poucos tokens, referências numéricas sem cortar o fim do .pkg. */
    fun format(): String {
        val els = elements.joinToString("\n") { e ->
            val kind = when {
                e.tag == "a" -> "link"
                !e.type.isNullOrEmpty() -> "${e.tag}(${e.type})"
                else -> e.tag
            }
            val flags = (if (e.sensitive) " [SENSÍVEL]" else "") + (if (e.disabled) " [off]" else "")
            val href = if (!e.href.isNullOrEmpty()) {
                val clean = e.href.substringBefore("?")
                val display = if (clean.length <= 115) clean else clean.take(50) + "..." + clean.takeLast(60)
                " -> $display"
            } else ""
            "[${e.ref}] $kind \"${e.label}\"$flags$href"
        }
        return "URL: $url\nTÍTULO: $title\nTEXTO:\n$text\nELEMENTOS:\n${els.ifEmpty { "(nenhum)" }}\nROLAGEM: $scrollY/$scrollMax"
    }

    companion object {
        fun fromJson(o: JSONObject): PageSnapshot {
            val arr = o.optJSONArray("elements")
            val els = ArrayList<PageElement>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val e = arr.optJSONObject(i) ?: continue
                    els.add(
                        PageElement(
                            ref = e.optInt("ref"),
                            tag = e.optString("tag"),
                            type = if (e.has("type") && !e.isNull("type")) e.optString("type") else null,
                            label = e.optString("label"),
                            href = if (e.has("href") && !e.isNull("href")) e.optString("href") else null,
                            sensitive = e.optBoolean("sensitive"),
                            disabled = e.optBoolean("disabled")
                        )
                    )
                }
            }
            return PageSnapshot(
                url = o.optString("url"),
                title = o.optString("title"),
                text = o.optString("text"),
                elements = els,
                scrollY = o.optInt("scrollY"),
                scrollMax = o.optInt("scrollMax"),
                rawLastAction = o.optJSONObject("lastAction")
            )
        }
    }
}
