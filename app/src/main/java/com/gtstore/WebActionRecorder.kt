package com.gtstore

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

data class RecordedWebStep(
    val pageUrl: String,
    val selector: String,
    val text: String,
    val href: String,
    val tag: String,
    val elementIndex: Int,
    val expectedNextHost: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("pageUrl", pageUrl)
        put("selector", selector)
        put("text", text)
        put("href", href)
        put("tag", tag)
        put("elementIndex", elementIndex)
        put("expectedNextHost", expectedNextHost)
    }

    companion object {
        fun fromJson(obj: JSONObject): RecordedWebStep {
            return RecordedWebStep(
                pageUrl = obj.optString("pageUrl", ""),
                selector = obj.optString("selector", ""),
                text = obj.optString("text", ""),
                href = obj.optString("href", ""),
                tag = obj.optString("tag", ""),
                elementIndex = obj.optInt("elementIndex", -1),
                expectedNextHost = obj.optString("expectedNextHost", "")
            )
        }
    }
}

data class RecordedActionRecipe(
    val sourceUrl: String,
    val steps: List<RecordedWebStep>,
    val expectedPkgCount: Int = 1,
    val allowedHosts: List<String> = emptyList(),
    val updatedAt: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("sourceUrl", sourceUrl)
        put("expectedPkgCount", expectedPkgCount.coerceAtLeast(1))
        put("updatedAt", updatedAt)
        put("steps", JSONArray().apply {
            steps.forEach { put(it.toJson()) }
        })
        put("allowedHosts", JSONArray().apply {
            allowedHosts.forEach { put(it) }
        })
    }

    companion object {
        fun fromJson(obj: JSONObject): RecordedActionRecipe {
            val stepsArr = obj.optJSONArray("steps") ?: JSONArray()
            val steps = buildList {
                for (i in 0 until stepsArr.length()) {
                    stepsArr.optJSONObject(i)?.let { add(RecordedWebStep.fromJson(it)) }
                }
            }
            val hostsArr = obj.optJSONArray("allowedHosts") ?: JSONArray()
            val hosts = buildList {
                for (i in 0 until hostsArr.length()) {
                    val h = hostsArr.optString(i, "").trim().lowercase()
                    if (h.isNotBlank()) add(h)
                }
            }
            return RecordedActionRecipe(
                sourceUrl = obj.optString("sourceUrl", "").trim(),
                steps = steps,
                expectedPkgCount = obj.optInt("expectedPkgCount", 1).coerceAtLeast(1),
                allowedHosts = hosts,
                updatedAt = obj.optLong("updatedAt", System.currentTimeMillis())
            )
        }
    }
}

object WebActionRecorder {
    private const val PREFS = "GTSTORE_WEB_ACTION_RECIPES"
    private const val KEY_RECIPES = "recipes_map"

    private fun normalizeKey(url: String): String {
        return url.trim().removeSuffix("/")
    }

    @Synchronized
    fun saveRecipe(context: Context, recipe: RecordedActionRecipe) {
        val cleanSource = recipe.sourceUrl.trim()
        if (cleanSource.isBlank() || recipe.steps.isEmpty()) return

        val all = loadAllInternal(context).toMutableMap()
        val key = normalizeKey(cleanSource)

        val derivedHosts = buildSet {
            addAll(recipe.allowedHosts.map { it.lowercase() })
            extractHost(cleanSource)?.let { add(it) }
            recipe.steps.forEach { step ->
                extractHost(step.pageUrl)?.let { add(it) }
                extractHost(step.href)?.let { add(it) }
                if (step.expectedNextHost.isNotBlank()) add(step.expectedNextHost.lowercase())
            }
        }.toList()

        val finalRecipe = recipe.copy(
            sourceUrl = cleanSource,
            allowedHosts = derivedHosts,
            updatedAt = System.currentTimeMillis()
        )

        all[key] = finalRecipe
        persistAllInternal(context, all)
        AppLogger.log(
            "[WebActionRecorder] Receita salva para '$cleanSource' com ${finalRecipe.steps.size} passo(s) e ${finalRecipe.expectedPkgCount} PKG(s) esperado(s)."
        )
    }

    @Synchronized
    fun getRecipe(context: Context, sourceUrl: String): RecordedActionRecipe? {
        val clean = sourceUrl.trim()
        if (clean.isBlank()) return null
        val all = loadAllInternal(context)
        return all[normalizeKey(clean)] ?: all[clean]
    }

    @Synchronized
    fun deleteRecipe(context: Context, sourceUrl: String) {
        val all = loadAllInternal(context).toMutableMap()
        all.remove(normalizeKey(sourceUrl))
        all.remove(sourceUrl.trim())
        persistAllInternal(context, all)
    }

    @Synchronized
    fun exportToJsonString(context: Context): String {
        val root = JSONObject()
        loadAllInternal(context).forEach { (key, recipe) ->
            root.put(key, recipe.toJson())
        }
        return root.toString()
    }

    @Synchronized
    fun importFromJsonString(context: Context, rawJson: String) {
        if (rawJson.isBlank()) return
        try {
            val root = JSONObject(rawJson)
            val current = loadAllInternal(context).toMutableMap()
            val keys = root.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val obj = root.optJSONObject(key) ?: continue
                val recipe = RecordedActionRecipe.fromJson(obj)
                if (recipe.sourceUrl.isNotBlank() && recipe.steps.isNotEmpty()) {
                    current[normalizeKey(recipe.sourceUrl)] = recipe
                }
            }
            persistAllInternal(context, current)
            AppLogger.log("[WebActionRecorder] ${current.size} receita(s) de automação restaurada(s).")
        } catch (e: Exception) {
            AppLogger.log("[WebActionRecorder] Erro ao importar receitas: ${e.message}")
        }
    }

    private fun loadAllInternal(context: Context): Map<String, RecordedActionRecipe> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_RECIPES, null) ?: return emptyMap()
        return try {
            val root = JSONObject(raw)
            val result = LinkedHashMap<String, RecordedActionRecipe>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val obj = root.optJSONObject(k) ?: continue
                result[k] = RecordedActionRecipe.fromJson(obj)
            }
            result
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun persistAllInternal(context: Context, map: Map<String, RecordedActionRecipe>) {
        val root = JSONObject()
        map.forEach { (k, v) -> root.put(k, v.toJson()) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RECIPES, root.toString())
            .apply()
    }

    fun extractHost(url: String): String? {
        if (url.isBlank()) return null
        return runCatching { Uri.parse(url).host?.lowercase()?.takeIf { it.isNotBlank() } }.getOrNull()
    }
}
