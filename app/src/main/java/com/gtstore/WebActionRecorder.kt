package com.gtstore

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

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
    val id: String = UUID.randomUUID().toString(),
    val mochaRef: String = "",
    val sourceUrl: String,
    val steps: List<RecordedWebStep>,
    val expectedPkgCount: Int = 1,
    val allowedHosts: List<String> = emptyList(),
    val updatedAt: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("mochaRef", mochaRef)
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
        fun fromJson(obj: JSONObject, fallbackId: String? = null): RecordedActionRecipe {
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
            val parsedId = obj.optString("id", "").trim().ifBlank {
                fallbackId?.takeIf { !it.startsWith("http", ignoreCase = true) }
                    ?: UUID.randomUUID().toString()
            }
            val source = obj.optString("sourceUrl", "").trim()
            val rawMochaRef = obj.optString("mochaRef", "").trim()
            val resolvedRef = rawMochaRef.ifBlank {
                WebActionRecorder.extractMochaReference(steps, source)
            }
            return RecordedActionRecipe(
                id = parsedId,
                mochaRef = resolvedRef,
                sourceUrl = source,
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
    private const val REQUIRED_ORIGIN_DOMAIN = "superpsx.com"

    private fun normalizeKey(url: String): String {
        return url.trim().removeSuffix("/")
    }

    fun isSuperPsxOrigin(url: String): Boolean {
        val clean = url.trim()
        if (!clean.startsWith("http://", ignoreCase = true) &&
            !clean.startsWith("https://", ignoreCase = true)
        ) {
            return false
        }
        val host = extractHost(clean)?.removePrefix("www.").orEmpty()
        if (host.isBlank()) return false
        return host == REQUIRED_ORIGIN_DOMAIN || host.endsWith(".$REQUIRED_ORIGIN_DOMAIN")
    }

    private fun notifyRecipeNotSaved(context: Context, sourceUrl: String) {
        val displayOrigin = sourceUrl.ifBlank { "(vazia)" }
        val logMsg = "[WebActionRecorder] AVISO: Receita NÃO salva — a origem '$displayOrigin' não deriva de $REQUIRED_ORIGIN_DOMAIN."
        AppLogger.log(logMsg)
        runCatching {
            LocalAIEngine.writeLogToDownloads(context.applicationContext, "[GTSTORE AI] $logMsg")
        }

        val toastText = "Receita não salva: a origem precisa derivar de $REQUIRED_ORIGIN_DOMAIN."
        val appCtx = context.applicationContext
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching { Toast.makeText(appCtx, toastText, Toast.LENGTH_LONG).show() }
        } else {
            Handler(Looper.getMainLooper()).post {
                runCatching { Toast.makeText(appCtx, toastText, Toast.LENGTH_LONG).show() }
            }
        }
    }

    fun normalizeMochaRef(ref: String): String {
        return ref.trim()
            .removePrefix("https://mocha.my/share/")
            .removePrefix("http://mocha.my/share/")
            .trim('/')
    }

    fun extractMochaReference(steps: List<RecordedWebStep>, fallbackSourceUrl: String = ""): String {
        val candidateUrls = buildList {
            steps.forEach { step ->
                if (step.href.isNotBlank()) add(step.href.trim())
                if (step.pageUrl.isNotBlank()) add(step.pageUrl.trim())
            }
            if (fallbackSourceUrl.isNotBlank()) add(fallbackSourceUrl.trim())
        }

        for (url in candidateUrls) {
            val uri = runCatching { Uri.parse(url) }.getOrNull() ?: continue
            val host = uri.host?.lowercase().orEmpty()
            if (host.contains("mocha")) {
                val segments = uri.pathSegments.filter { it.isNotBlank() }
                val shareIdx = segments.indexOfFirst { it.equals("share", ignoreCase = true) }
                if (shareIdx >= 0 && shareIdx + 1 < segments.size) {
                    return segments[shareIdx + 1].trim()
                }
                if (segments.isNotEmpty()) {
                    return segments.last().trim()
                }
                return url
            }
        }

        return fallbackSourceUrl.trim().ifBlank { "mocha_default" }
    }

    @Synchronized
    fun saveRecipe(
        context: Context,
        recipe: RecordedActionRecipe,
        mochaReference: String? = null
    ): Boolean {
        val cleanSource = recipe.sourceUrl.trim()
        if (cleanSource.isBlank() || recipe.steps.isEmpty()) return false

        if (!isSuperPsxOrigin(cleanSource)) {
            notifyRecipeNotSaved(context, cleanSource)
            return false
        }

        val all = loadAllInternal(context).toMutableMap()
        val resolvedRef = normalizeMochaRef(
            mochaReference?.takeIf { it.isNotBlank() }
                ?: recipe.mochaRef.takeIf { it.isNotBlank() }
                ?: extractMochaReference(recipe.steps, cleanSource)
        ).ifBlank { "mocha_${UUID.randomUUID().toString().take(8)}" }

        val derivedHosts = buildSet {
            addAll(recipe.allowedHosts.map { it.lowercase() })
            extractHost(cleanSource)?.let { add(it) }
            recipe.steps.forEach { step ->
                extractHost(step.pageUrl)?.let { add(it) }
                extractHost(step.href)?.let { add(it) }
                if (step.expectedNextHost.isNotBlank()) add(step.expectedNextHost.lowercase())
            }
        }.toList()

        // Usa a referência do MoCha como chave principal; se já existir outra receita com a mesma
        // referência MoCha, gera um id independente para não sobrescrever.
        val existingWithSameRef = all.values.firstOrNull {
            normalizeMochaRef(it.mochaRef).equals(resolvedRef, ignoreCase = true)
        }

        val targetId = when {
            existingWithSameRef == null -> recipe.id.ifBlank { UUID.randomUUID().toString() }
            existingWithSameRef.id == recipe.id -> recipe.id
            else -> UUID.randomUUID().toString()
        }

        val finalRecipe = recipe.copy(
            id = targetId,
            mochaRef = resolvedRef,
            sourceUrl = cleanSource,
            expectedPkgCount = 1,
            allowedHosts = derivedHosts,
            updatedAt = System.currentTimeMillis()
        )

        all[targetId] = finalRecipe
        persistAllInternal(context, all)

        AppLogger.log(
            "[WebActionRecorder] Receita salva por referência MoCha='$resolvedRef' (id=${targetId.take(8)}, origem='$cleanSource', passos=${finalRecipe.steps.size})."
        )
        return true
    }

    @Synchronized
    fun getRecipeByMochaRef(context: Context, mochaRef: String): RecordedActionRecipe? {
        val target = normalizeMochaRef(mochaRef)
        if (target.isBlank()) return null
        return loadAllInternal(context).values
            .lastOrNull { normalizeMochaRef(it.mochaRef).equals(target, ignoreCase = true) }
    }

    @Synchronized
    fun getRecipes(context: Context, sourceUrl: String): List<RecordedActionRecipe> {
        val clean = sourceUrl.trim()
        if (clean.isBlank()) return emptyList()
        val norm = normalizeKey(clean)
        return loadAllInternal(context).values
            .filter { normalizeKey(it.sourceUrl) == norm }
            .sortedBy { it.updatedAt }
    }

    @Synchronized
    fun getAllRecipes(context: Context): List<RecordedActionRecipe> {
        return loadAllInternal(context).values.sortedBy { it.updatedAt }
    }

    @Synchronized
    fun getRecipe(context: Context, sourceUrl: String): RecordedActionRecipe? {
        return getRecipes(context, sourceUrl).lastOrNull()
    }

    @Synchronized
    fun deleteRecipeByMochaRef(context: Context, mochaRef: String) {
        val target = normalizeMochaRef(mochaRef)
        if (target.isBlank()) return
        val all = loadAllInternal(context).toMutableMap()
        val keysToRemove = all.filterValues {
            normalizeMochaRef(it.mochaRef).equals(target, ignoreCase = true)
        }.keys.toList()
        keysToRemove.forEach { all.remove(it) }
        persistAllInternal(context, all)
    }

    @Synchronized
    fun deleteRecipeById(context: Context, recipeId: String) {
        val all = loadAllInternal(context).toMutableMap()
        all.remove(recipeId.trim())
        persistAllInternal(context, all)
    }

    @Synchronized
    fun deleteRecipe(context: Context, sourceUrl: String) {
        val norm = normalizeKey(sourceUrl)
        val all = loadAllInternal(context).toMutableMap()
        val keysToRemove = all.filterValues { normalizeKey(it.sourceUrl) == norm }.keys.toList()
        keysToRemove.forEach { all.remove(it) }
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
            var ignoredCount = 0
            while (keys.hasNext()) {
                val key = keys.next()
                val obj = root.optJSONObject(key) ?: continue
                val recipe = RecordedActionRecipe.fromJson(obj, fallbackId = key)
                if (recipe.sourceUrl.isNotBlank() && recipe.steps.isNotEmpty()) {
                    if (isSuperPsxOrigin(recipe.sourceUrl)) {
                        current[recipe.id] = recipe
                    } else {
                        ignoredCount++
                        AppLogger.log(
                            "[WebActionRecorder] AVISO: Receita importada ignorada (origem '${recipe.sourceUrl}' não deriva de $REQUIRED_ORIGIN_DOMAIN)."
                        )
                    }
                }
            }
            persistAllInternal(context, current)
            AppLogger.log("[WebActionRecorder] ${current.size} receita(s) de automação restaurada(s) (ignoradas: $ignoredCount).")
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
                val recipe = RecordedActionRecipe.fromJson(obj, fallbackId = k)
                if (recipe.sourceUrl.isNotBlank() && recipe.steps.isNotEmpty()) {
                    result[recipe.id] = recipe
                }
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
