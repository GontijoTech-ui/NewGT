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

    fun isFilekeeperOrigin(url: String): Boolean {
        val clean = url.trim()
        if (!clean.startsWith("http://", ignoreCase = true) &&
            !clean.startsWith("https://", ignoreCase = true)
        ) {
            return false
        }
        val host = extractHost(clean)?.removePrefix("www.").orEmpty()
        return host == "filekeeper.net" || host.endsWith(".filekeeper.net")
    }

    fun isVikingOrigin(url: String): Boolean {
        val clean = url.trim()
        if (!clean.startsWith("http://", ignoreCase = true) &&
            !clean.startsWith("https://", ignoreCase = true)
        ) {
            return false
        }
        val host = extractHost(clean)?.removePrefix("www.").orEmpty()
        return host == "vikingfile.com" ||
            host.endsWith(".vikingfile.com") ||
            host == "vik1ngf1le.online" ||
            host.endsWith(".vik1ngf1le.online")
    }

    fun isSupportedRecipeOrigin(url: String): Boolean {
        return isSuperPsxOrigin(url) || isFilekeeperOrigin(url) || isVikingOrigin(url)
    }

    private fun notifyRecipeNotSaved(context: Context, sourceUrl: String) {
        val displayOrigin = sourceUrl.ifBlank { "(vazia)" }
        val logMsg = "[WebActionRecorder] AVISO: Receita NÃO salva — a origem '$displayOrigin' não deriva de $REQUIRED_ORIGIN_DOMAIN, filekeeper.net ou vikingfile.com."
        AppLogger.log(logMsg)
        runCatching {
            AppLogger.writeLogToDownloads(context.applicationContext, "[GTSTORE AI] $logMsg")
        }

        val toastText = "Receita não salva: a origem precisa derivar de $REQUIRED_ORIGIN_DOMAIN, filekeeper.net ou vikingfile.com."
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
            val segments = uri.pathSegments.filter { it.isNotBlank() }
            if (host.contains("mocha")) {
                val shareIdx = segments.indexOfFirst { it.equals("share", ignoreCase = true) }
                if (shareIdx >= 0 && shareIdx + 1 < segments.size) {
                    return segments[shareIdx + 1].trim()
                }
                if (segments.isNotEmpty()) {
                    return segments.last().trim()
                }
                return url
            }
            val goMochaIdx = segments.indexOfFirst { it.equals("mocha", ignoreCase = true) }
            if (goMochaIdx >= 0 && goMochaIdx + 1 < segments.size) {
                return segments[goMochaIdx + 1].trim()
            }
            if (host.contains("akirabox")) {
                val akiraId = segments.firstOrNull { !it.equals("file", ignoreCase = true) && !it.equals("folder", ignoreCase = true) }
                if (!akiraId.isNullOrBlank()) {
                    return "akira:$akiraId"
                }
            }
            if (host.contains("filekeeper")) {
                if (segments.size >= 2 && segments[0].equals("f", ignoreCase = true)) {
                    return "filekeeper-folder:${segments[1].trim()}"
                }
                val fileId = segments.firstOrNull {
                    !it.equals("download", ignoreCase = true) &&
                        !it.equals("f", ignoreCase = true) &&
                        !it.equals("premium", ignoreCase = true)
                }
                if (!fileId.isNullOrBlank()) {
                    return "filekeeper:$fileId"
                }
            }
            if (host.contains("vikingfile") || host.contains("vik1ngf1le")) {
                val fIdx = segments.indexOfFirst { it.equals("f", ignoreCase = true) }
                val vikingId = if (fIdx >= 0 && fIdx + 1 < segments.size) {
                    segments[fIdx + 1].trim()
                } else {
                    segments.firstOrNull {
                        !it.equals("f", ignoreCase = true) &&
                            !it.equals("api", ignoreCase = true) &&
                            !it.equals("fast-download", ignoreCase = true)
                    }?.trim()
                }
                if (!vikingId.isNullOrBlank()) {
                    return "viking:$vikingId"
                }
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

        if (!isSupportedRecipeOrigin(cleanSource)) {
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
    fun getAllRecipes(context: Context): List<RecordedActionRecipe> {
        return loadAllInternal(context).values.sortedBy { it.updatedAt }
    }

    @Synchronized
    fun exportRecipesJson(context: Context): JSONArray {
        val array = JSONArray()
        getAllRecipes(context).forEach { recipe ->
            array.put(recipe.toJson())
        }
        return array
    }

    @Synchronized
    fun importRecipesFromBackup(context: Context, rawValue: Any?): Int {
        val restored = LinkedHashMap<String, RecordedActionRecipe>()
        when (rawValue) {
            is JSONArray -> {
                for (i in 0 until rawValue.length()) {
                    val obj = rawValue.optJSONObject(i) ?: continue
                    val recipe = RecordedActionRecipe.fromJson(obj)
                    if (recipe.sourceUrl.isNotBlank() && recipe.steps.isNotEmpty()) {
                        restored[recipe.id] = recipe
                    }
                }
            }
            is JSONObject -> {
                val keys = rawValue.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val obj = rawValue.optJSONObject(k) ?: continue
                    val recipe = RecordedActionRecipe.fromJson(obj, fallbackId = k)
                    if (recipe.sourceUrl.isNotBlank() && recipe.steps.isNotEmpty()) {
                        restored[recipe.id] = recipe
                    }
                }
            }
            else -> return 0
        }
        persistAllInternal(context, restored)
        AppLogger.log("[WebActionRecorder] ${restored.size} receita(s) restaurada(s) do backup.")
        return restored.size
    }

    @Synchronized
    fun deleteRecipeById(context: Context, recipeId: String) {
        val all = loadAllInternal(context).toMutableMap()
        all.remove(recipeId.trim())
        persistAllInternal(context, all)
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
