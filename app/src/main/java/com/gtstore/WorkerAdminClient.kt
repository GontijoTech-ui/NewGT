package com.gtstore

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import okhttp3.CertificatePinner
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.Proxy
import java.net.URI
import java.net.URLEncoder
import java.security.SecureRandom
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

data class WorkerCatalogSyncResult(
    val success: Boolean,
    val catalogSynced: Boolean,
    val cachePurged: Boolean,
    val message: String
)

data class LicenseRecord(
    val key: String,
    val active: Boolean = true,
    val product: String = "",
    val itemId: String = "",
    val deviceId: String = "",
    val hardwareBound: Boolean = false,
    val customerName: String = "",
    val customerEmail: String = "",
    val whatsapp: String = "",
    val orderId: String = "",
    val note: String = "",
    val createdAt: Long = 0L,
    val lastActivityAt: Long = 0L,
    val lastActivityRaw: String = ""
) {
    val resolvedProduct: String
        get() = when {
            product.equals("ps4", ignoreCase = true) -> "ps4"
            product.equals("android", ignoreCase = true) -> "android"
            itemId.contains("ps4", ignoreCase = true) -> "ps4"
            key.trim().uppercase(Locale.ROOT).startsWith("PS4-") -> "ps4"
            else -> "android"
        }

    val productLabel: String
        get() = if (resolvedProduct == "ps4") "PKG PS4" else "APK Android"

    val statusLabel: String
        get() = when {
            !active -> "REVOGADA"
            deviceId.isNotBlank() -> "VINCULADA"
            else -> "LIVRE"
        }

    val formattedLastActivity: String
        get() {
            if (lastActivityAt > 0L) {
                return SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()).format(Date(lastActivityAt))
            }
            return lastActivityRaw.ifBlank { "Nunca utilizada" }
        }
}

data class LicenseListResult(
    val success: Boolean,
    val licenses: List<LicenseRecord> = emptyList(),
    val message: String = ""
)

data class LicenseMutationResult(
    val success: Boolean,
    val license: LicenseRecord? = null,
    val message: String = ""
)

object WorkerAdminClient {

    private const val TAG = "WorkerAdminClient"
    private const val CONNECT_TIMEOUT_SEC = 15L
    private const val READ_TIMEOUT_SEC = 45L
    private const val CALL_TIMEOUT_SEC = 90L
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val CUSA_REGEX = Regex("CUSA\\d{5}", RegexOption.IGNORE_CASE)
    private val catalogSyncLock = Any()

    @Volatile
    private var cachedPinnedClient: OkHttpClient? = null

    @Volatile
    private var cachedCustomClient: OkHttpClient? = null

    private fun getHttpClient(url: String): OkHttpClient {
        val host = runCatching { URI(url).host?.lowercase(Locale.ROOT).orEmpty() }.getOrDefault("")
        val usePinning = host == "api.gontijotech.com.br" || host.endsWith(".gontijotech.com.br")
        if (usePinning) {
            cachedPinnedClient?.let { return it }
            synchronized(this) {
                cachedPinnedClient?.let { return it }
                val pinnerBuilder = CertificatePinner.Builder()
                for (pinnedHost in listOf("api.gontijotech.com.br", "*.gontijotech.com.br")) {
                    pinnerBuilder
                        // Google Trust Services WE1 (Intermediate ativo no Cloudflare Edge)
                        .add(pinnedHost, "sha256/kIdp6NNEd8wsugYyyIYFsi1ylMCED3hZbSR8ZFsa/A4=")
                        // Google Trust Services Root R4 & R1
                        .add(pinnedHost, "sha256/mEflZT5enoR1FuXLgYYGqnVEoZvmf9c2bVBpiOjYQ0c=")
                        .add(pinnedHost, "sha256/hxqRlPTu1bMS/0DITB1SSu0vd4u/8l8TjPgfaAp63Gc=")
                        // Let's Encrypt ISRG Root X1 (backup de rotação Cloudflare)
                        .add(pinnedHost, "sha256/C5+lpZ7tcVwmwQIMcRtPbsQtWLABXhQzejna0wHFr8M=")
                        // DigiCert Global Root G2 (backup de rotação Cloudflare)
                        .add(pinnedHost, "sha256/i7WTqTvh0OioIruIfFR4kMPnBqrS2rdiVPl/s2uC/CY=")
                }
                val client = OkHttpClient.Builder()
                    .certificatePinner(pinnerBuilder.build())
                    .proxy(Proxy.NO_PROXY)
                    .connectTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
                    .readTimeout(READ_TIMEOUT_SEC, TimeUnit.SECONDS)
                    .callTimeout(CALL_TIMEOUT_SEC, TimeUnit.SECONDS)
                    .build()
                cachedPinnedClient = client
                return client
            }
        }

        cachedCustomClient?.let { return it }
        synchronized(this) {
            cachedCustomClient?.let { return it }
            val client = OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .connectTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
                .readTimeout(READ_TIMEOUT_SEC, TimeUnit.SECONDS)
                .callTimeout(CALL_TIMEOUT_SEC, TimeUnit.SECONDS)
                .build()
            cachedCustomClient = client
            return client
        }
    }

    /**
     * Gera chave estável por pacote (ex.: CUSA44357_GAME_01.00) em vez de índice
     * posicional que muda ao excluir jogos no celular Admin.
     */
    fun buildStablePackageKey(item: CatalogItem): String {
        val cusa = extractCusa(item)
        val type = item.type.trim().uppercase(Locale.ROOT).ifBlank { "OTHER" }
        val version = sanitizeKeyPart(item.version.trim().ifBlank { "01.00" })
        val contentIdUpper = item.contentId.trim().uppercase(Locale.ROOT)
        val variantSuffix = CatalogMetadataHelper
            .variantSignature(item.fileName, item.versionLabel, item.title)
            .takeIf { it.isNotBlank() }
            ?.let { sanitizeKeyPart(it) }
            .orEmpty()

        val baseKey = if (cusa.isNotBlank()) {
            if (type == PkgCatalogItem.TYPE_DLC || type == PkgCatalogItem.TYPE_OTHER) {
                val productSuffix = contentIdUpper.substringAfterLast('-', "")
                    .let { sanitizeKeyPart(it) }
                if (productSuffix.isNotBlank()) {
                    "${cusa}_${type}_${version}_${productSuffix}"
                } else {
                    "${cusa}_${type}_${version}"
                }
            } else {
                "${cusa}_${type}_${version}"
            }
        } else if (contentIdUpper.isNotBlank()) {
            "${sanitizeKeyPart(contentIdUpper)}_${type}_${version}"
        } else {
            "PKG_${item.indexString}_${type}_${version}"
        }

        return if (variantSuffix.isNotBlank()) {
            "${baseKey}_${variantSuffix}".take(120)
        } else {
            baseKey.take(120)
        }
    }

    private fun extractCusa(item: CatalogItem): String {
        return CUSA_REGEX.find(item.contentId)?.value?.uppercase(Locale.ROOT)
            ?: CUSA_REGEX.find(item.fileName)?.value?.uppercase(Locale.ROOT)
            ?: ""
    }

    private fun sanitizeKeyPart(raw: String): String {
        return raw.trim()
            .uppercase(Locale.ROOT)
            .replace(Regex("[^A-Z0-9_-]"), "_")
            .trim('_')
    }

    /**
     * Publica o catálogo no Worker (PUT /admin/catalog) preservando URLs mais novas
     * renovadas pelos clientes e executa POST /admin/purge-catalog ao concluir.
     */
    fun publishCatalogAndPurge(
        context: Context,
        items: List<CatalogItem>,
        catalogManager: CatalogManager
    ): WorkerCatalogSyncResult = synchronized(catalogSyncLock) {
        val baseUrl = AdminSecurityStore.getWorkerBaseUrl(context)
        val adminKey = AdminSecurityStore.getAdminApiKey(context)
        if (baseUrl.isBlank() || adminKey.isBlank()) {
            val msg = "Worker/X-Admin-Key não configurados nas Configurações de Segurança."
            AppLogger.log("[WorkerAdmin] $msg")
            return WorkerCatalogSyncResult(
                success = false,
                catalogSynced = false,
                cachePurged = false,
                message = msg
            )
        }

        return try {
            val largeCatalog = items.size > 100
            val targetIconWidth = if (largeCatalog) 160 else 220
            val jpegQuality = if (largeCatalog) 65 else 72
            val packagesObj = JSONObject()
            val usedKeys = HashSet<String>()
            val encodedGameIconKeys = HashSet<String>()
            var iconsEncoded = 0
            var iconsSkipped = 0

            items.forEach { item ->
                val rawStableKey = buildStablePackageKey(item)
                val stableKey = if (usedKeys.add(rawStableKey)) {
                    rawStableKey
                } else {
                    var unique = "${rawStableKey.take(110)}_${item.indexString}"
                    var seq = 2
                    while (!usedKeys.add(unique)) {
                        unique = "${rawStableKey.take(104)}_${item.indexString}_$seq"
                        seq++
                    }
                    unique
                }
                val cusa = extractCusa(item)
                val digest = if (item.digest.length == 64) {
                    item.digest.uppercase(Locale.ROOT)
                } else {
                    "0".repeat(64)
                }

                val isBaseGame = isBaseGameCatalogItem(item)
                val gameIconKey = if (isBaseGame) normalizeGameIconKey(item) else ""
                val shouldEncodeIcon = isBaseGame && (gameIconKey.isEmpty() || !encodedGameIconKeys.contains(gameIconKey))
                val iconBase64 = if (shouldEncodeIcon) {
                    encodeCatalogIcon(
                        iconBytes = catalogManager.getIcon(item),
                        stableKey = stableKey,
                        targetWidth = targetIconWidth,
                        jpegQuality = jpegQuality
                    ).also { encoded ->
                        if (encoded.isNotBlank()) {
                            iconsEncoded++
                            if (gameIconKey.isNotEmpty()) {
                                encodedGameIconKeys.add(gameIconKey)
                            }
                        }
                    }
                } else {
                    iconsSkipped++
                    ""
                }

                val itemJson = JSONObject().apply {
                    put("packageKey", stableKey)
                    put("stableId", stableKey)
                    // Mantém id inteiro compatível com GtStoreClient (GET /pkg/{id} e POST /renew/{id})
                    put("id", item.catalogIndex)
                    put("catalogIndex", item.catalogIndex)
                    put("index", item.indexString)
                    put("title", item.title.trim())
                    put("gameName", item.resolvedGameName())
                    put("region", item.resolvedRegion())
                    put("versionLabel", item.versionLabel.trim())
                    put("variantSignature", CatalogMetadataHelper.variantSignature(item.fileName, item.versionLabel, item.title))
                    put("contentId", item.contentId.trim().uppercase(Locale.ROOT))
                    put("cusa", cusa)
                    put("category", item.category.trim().lowercase(Locale.ROOT))
                    put("type", item.type.trim().uppercase(Locale.ROOT))
                    put("version", item.version.ifBlank { "01.00" })
                    put("size", item.size)
                    put("url", item.url.trim())
                    put("urlUpdatedAt", item.urlUpdatedAt)
                    put("digest", digest)
                    put("fileName", item.fileName)
                    put("sourceUrl", item.sourceUrl)
                    put("iconUrl", iconBase64)
                    put("price", 10.0)
                }
                packagesObj.put(stableKey, itemJson)
            }

            AppLogger.log("[WorkerAdmin] Capas otimizadas: $iconsEncoded enviadas | $iconsSkipped omitidas (updates/DLCs/versões repetidas).")

            val payload = JSONObject().apply {
                put("mergeMode", if (items.isEmpty()) "replace" else "preserve_newer_urls")
                put("preserveClientRenewals", items.isNotEmpty())
                put("generatedAt", System.currentTimeMillis())
                put("packages", packagesObj)
            }

            val putResp = executeAdminRequest(
                context = context,
                path = "/admin/catalog",
                method = "PUT",
                body = payload.toString()
            )

            if (putResp.code !in 200..299) {
                val err = "Falha PUT /admin/catalog (HTTP ${putResp.code}): ${extractErrorDetail(putResp.body)}"
                AppLogger.log("[WorkerAdmin] $err")
                return WorkerCatalogSyncResult(
                    success = false,
                    catalogSynced = false,
                    cachePurged = false,
                    message = err
                )
            }

            val purgeResp = executeAdminRequest(
                context = context,
                path = "/admin/purge-catalog",
                method = "POST",
                body = "{}"
            )

            val purged = purgeResp.code in 200..299
            if (!purged) {
                val msg = "Catálogo enviado (${items.size} itens), mas falha ao purgar cache Cloudflare (HTTP ${purgeResp.code})."
                AppLogger.log("[WorkerAdmin] $msg")
                return WorkerCatalogSyncResult(
                    success = false,
                    catalogSynced = true,
                    cachePurged = false,
                    message = msg
                )
            }

            val msg = "Catálogo sincronizado no Worker (${items.size} pacotes) e cache Cloudflare purgado."
            AppLogger.log("[WorkerAdmin] $msg")
            WorkerCatalogSyncResult(
                success = true,
                catalogSynced = true,
                cachePurged = true,
                message = msg
            )
        } catch (t: Throwable) {
            if (t is OutOfMemoryError) {
                System.gc()
            }
            val err = "Erro ao sincronizar catálogo com o Worker: ${t.message ?: t.javaClass.simpleName}"
            Log.e(TAG, err, t)
            AppLogger.log("[WorkerAdmin] $err")
            WorkerCatalogSyncResult(
                success = false,
                catalogSynced = false,
                cachePurged = false,
                message = err
            )
        }
    }

    fun listLicenses(context: Context): LicenseListResult {
        return try {
            val resp = executeAdminRequest(
                context = context,
                path = "/admin/licenses",
                method = "GET"
            )
            if (resp.code !in 200..299) {
                return LicenseListResult(
                    success = false,
                    message = "Erro ao consultar licenças (HTTP ${resp.code}): ${extractErrorDetail(resp.body)}"
                )
            }

            val licenses = parseLicensesResponse(resp.body)
            LicenseListResult(
                success = true,
                licenses = licenses,
                message = "${licenses.size} licença(s) carregada(s)."
            )
        } catch (e: Exception) {
            LicenseListResult(
                success = false,
                message = e.message ?: "Falha de comunicação com o Worker."
            )
        }
    }

    private val keyAlphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private val secureRandom = SecureRandom()

    fun generateLicenseKey(product: String): String {
        val prefix = if (product.equals("ps4", ignoreCase = true)) "PS4" else "GT"
        fun block(len: Int = 4): String = buildString(len) {
            repeat(len) {
                append(keyAlphabet[secureRandom.nextInt(keyAlphabet.length)])
            }
        }
        return "$prefix-${block()}-${block()}-${block()}"
    }

    fun createLicense(
        context: Context,
        customerName: String,
        whatsapp: String,
        orderId: String,
        note: String = "",
        product: String = "ps4"
    ): LicenseMutationResult {
        return try {
            val cleanProduct = if (product.equals("ps4", ignoreCase = true)) "ps4" else "android"
            val itemId = if (cleanProduct == "ps4") "gtstore_ps4_pkg" else "gtstore_cliente_apk"
            val generatedKey = generateLicenseKey(cleanProduct)
            val cleanName = customerName.trim()
            val cleanWhats = whatsapp.trim()
            val cleanOrder = orderId.trim()
            val combinedNote = note.trim().ifBlank {
                listOfNotNull(
                    if (cleanProduct == "ps4") "PKG PS4" else "APK Android",
                    cleanName.takeIf { it.isNotBlank() },
                    cleanWhats.takeIf { it.isNotBlank() }?.let { "WA: $it" },
                    cleanOrder.takeIf { it.isNotBlank() }?.let { "Pedido: $it" }
                ).joinToString(" | ")
            }

            val body = JSONObject().apply {
                put("licenseKey", generatedKey)
                put("key", generatedKey)
                put("product", cleanProduct)
                put("itemId", itemId)
                put("customerName", cleanName)
                put("whatsapp", cleanWhats)
                put("orderId", cleanOrder)
                put("note", combinedNote)
                put("active", true)
            }

            val resp = executeAdminRequest(
                context = context,
                path = "/admin/licenses",
                method = "POST",
                body = body.toString()
            )
            if (resp.code !in 200..299) {
                return LicenseMutationResult(
                    success = false,
                    message = "Erro ao gerar licença (HTTP ${resp.code}): ${extractErrorDetail(resp.body)}"
                )
            }

            val created = parseSingleLicenseResponse(resp.body)?.let { rec ->
                rec.copy(
                    product = rec.product.ifBlank { cleanProduct },
                    itemId = rec.itemId.ifBlank { itemId },
                    customerName = rec.customerName.ifBlank { cleanName },
                    whatsapp = rec.whatsapp.ifBlank { cleanWhats },
                    orderId = rec.orderId.ifBlank { cleanOrder },
                    note = rec.note.ifBlank { combinedNote }
                )
            } ?: LicenseRecord(
                key = generatedKey,
                active = true,
                product = cleanProduct,
                itemId = itemId,
                customerName = cleanName,
                whatsapp = cleanWhats,
                orderId = cleanOrder,
                note = combinedNote,
                createdAt = System.currentTimeMillis()
            )

            LicenseMutationResult(
                success = true,
                license = created,
                message = "Licença ${created.key} gerada com sucesso!"
            )
        } catch (e: Exception) {
            LicenseMutationResult(
                success = false,
                message = e.message ?: "Falha ao criar licença."
            )
        }
    }

    fun resetLicenseDevice(context: Context, licenseKey: String): LicenseMutationResult {
        return try {
            val cleanKey = licenseKey.trim()
            val resetBody = JSONObject().apply {
                put("licenseKey", cleanKey)
                put("key", cleanKey)
                put("resetPublicKey", true)
            }.toString()

            var resp = executeAdminRequest(
                context = context,
                path = "/admin/license/reset-device",
                method = "POST",
                body = resetBody
            )

            if (resp.code == 404 || resp.code == 405) {
                val encodedKey = encodePathSegment(cleanKey)
                resp = executeAdminRequest(
                    context = context,
                    path = "/admin/licenses/$encodedKey/reset-device",
                    method = "POST",
                    body = resetBody
                )
            }

            if (resp.code == 404 || resp.code == 405) {
                val encodedKey = encodePathSegment(cleanKey)
                val patchBody = JSONObject().apply {
                    put("deviceId", JSONObject.NULL)
                    put("publicKey", JSONObject.NULL)
                    put("resetDevice", true)
                    put("resetPublicKey", true)
                }
                resp = executeAdminRequest(
                    context = context,
                    path = "/admin/licenses/$encodedKey",
                    method = "PATCH",
                    body = patchBody.toString()
                )
            }

            if (resp.code !in 200..299) {
                return LicenseMutationResult(
                    success = false,
                    message = "Falha ao resetar dispositivo (HTTP ${resp.code}): ${extractErrorDetail(resp.body)}"
                )
            }
            LicenseMutationResult(
                success = true,
                license = parseSingleLicenseResponse(resp.body),
                message = "Dispositivo da licença $cleanKey resetado!"
            )
        } catch (e: Exception) {
            LicenseMutationResult(
                success = false,
                message = e.message ?: "Erro ao resetar dispositivo."
            )
        }
    }

    fun setLicenseActive(context: Context, licenseKey: String, active: Boolean): LicenseMutationResult {
        return try {
            val cleanKey = licenseKey.trim()
            val payload = JSONObject().apply {
                put("licenseKey", cleanKey)
                put("key", cleanKey)
                put("active", active)
            }.toString()

            var resp = if (!active) {
                executeAdminRequest(
                    context = context,
                    path = "/admin/license/revoke",
                    method = "POST",
                    body = payload
                )
            } else {
                executeAdminRequest(
                    context = context,
                    path = "/admin/licenses",
                    method = "POST",
                    body = payload
                )
            }

            if (resp.code == 404 || resp.code == 405) {
                val encodedKey = encodePathSegment(cleanKey)
                val actionPath = if (active) "reactivate" else "revoke"
                resp = executeAdminRequest(
                    context = context,
                    path = "/admin/licenses/$encodedKey/$actionPath",
                    method = "POST",
                    body = JSONObject().put("active", active).toString()
                )
            }
            if (resp.code == 404 || resp.code == 405) {
                val encodedKey = encodePathSegment(cleanKey)
                resp = executeAdminRequest(
                    context = context,
                    path = "/admin/licenses/$encodedKey",
                    method = "PATCH",
                    body = JSONObject().put("active", active).toString()
                )
            }
            if (resp.code !in 200..299) {
                return LicenseMutationResult(
                    success = false,
                    message = "Falha ao atualizar licença (HTTP ${resp.code}): ${extractErrorDetail(resp.body)}"
                )
            }
            LicenseMutationResult(
                success = true,
                license = parseSingleLicenseResponse(resp.body),
                message = if (active) "Licença $cleanKey reativada!" else "Licença $cleanKey revogada!"
            )
        } catch (e: Exception) {
            LicenseMutationResult(
                success = false,
                message = e.message ?: "Erro ao atualizar status da licença."
            )
        }
    }

    fun resetPs4Trial(context: Context, deviceId: String): Pair<Boolean, String> {
        return try {
            val cleanDev = deviceId.trim()
            if (cleanDev.isBlank()) {
                return false to "Informe o Device ID do console PS4 (ex.: ps4-...)."
            }
            val body = JSONObject().put("deviceId", cleanDev).toString()
            val resp = executeAdminRequest(
                context = context,
                path = "/admin/ps4-trial/reset",
                method = "POST",
                body = body
            )
            if (resp.code in 200..299) {
                true to "Cota do Modo Teste resetada para $cleanDev (0/5)."
            } else {
                false to "Falha ao resetar cota (HTTP ${resp.code}): ${extractErrorDetail(resp.body)}"
            }
        } catch (e: Exception) {
            false to (e.message ?: "Erro ao resetar cota do Modo Teste.")
        }
    }

    fun testAdminConnection(context: Context): Pair<Boolean, String> {
        return try {
            val resp = executeAdminRequest(
                context = context,
                path = "/admin/licenses",
                method = "GET"
            )
            if (resp.code in 200..299) {
                true to "Conexão autenticada com o Worker (HTTP ${resp.code})."
            } else {
                false to "Worker respondeu HTTP ${resp.code}: ${extractErrorDetail(resp.body)}"
            }
        } catch (e: Exception) {
            false to (e.message ?: "Erro ao conectar ao Worker.")
        }
    }

    private data class HttpResp(val code: Int, val body: String)

    private fun executeAdminRequest(
        context: Context,
        path: String,
        method: String,
        body: String? = null
    ): HttpResp {
        val baseUrl = AdminSecurityStore.getWorkerBaseUrl(context)
        val adminKey = AdminSecurityStore.getAdminApiKey(context)
        require(baseUrl.isNotBlank()) { "URL do Worker não configurada." }
        require(adminKey.isNotBlank()) { "Chave X-Admin-Key não configurada." }

        val cleanPath = if (path.startsWith("/")) path else "/$path"
        val fullUrl = "$baseUrl$cleanPath"

        val reqBuilder = Request.Builder()
            .url(fullUrl)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .header("X-Admin-Key", adminKey)

        val cfId = AdminSecurityStore.getCfAccessClientId(context)
        val cfSecret = AdminSecurityStore.getCfAccessClientSecret(context)
        if (cfId.isNotBlank() && cfSecret.isNotBlank()) {
            reqBuilder
                .header("CF-Access-Client-Id", cfId)
                .header("CF-Access-Client-Secret", cfSecret)
        }

        AdminSecurityStore.generateCurrentTotpCode(context)?.let { totp ->
            reqBuilder.header("X-Admin-2FA", totp)
        }

        val upperMethod = method.uppercase(Locale.ROOT)
        if (upperMethod == "GET" || upperMethod == "HEAD") {
            reqBuilder.method(upperMethod, null)
        } else {
            val requestBody = (body ?: "{}").toRequestBody(JSON_MEDIA_TYPE)
            reqBuilder.method(upperMethod, requestBody)
        }

        val client = getHttpClient(fullUrl)
        return client.newCall(reqBuilder.build()).execute().use { resp ->
            HttpResp(resp.code, resp.body?.string().orEmpty())
        }
    }

    private fun isBaseGameCatalogItem(item: CatalogItem): Boolean {
        val rawType = item.type.trim().uppercase(Locale.ROOT)
        val rawCat = item.category.trim().lowercase(Locale.ROOT)
        if (rawType == "GAME" || rawType == "BASE" || rawType == "BASE_GAME") {
            return true
        }
        if (rawType in setOf("UPDATE", "PATCH", "DLC", "ADDON", "AC", "GP")) {
            return false
        }
        if (rawCat.isNotEmpty()) {
            if (rawCat == "gp" || rawCat == "ac" || rawCat.startsWith("gp") || rawCat.startsWith("ac")) {
                return false
            }
            if (rawCat == "gd" || rawCat.startsWith("gd")) {
                return true
            }
        }
        return rawType.isEmpty()
    }

    private fun normalizeGameIconKey(item: CatalogItem): String {
        val raw = item.resolvedGameName().ifBlank { item.title }.trim()
        if (raw.isBlank()) return ""
        val cleaned = raw
            .replace(Regex("\\.pkg$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("[\\[\\(]\\s*CUSA\\d{5}[^\\]\\)]*[\\]\\)]", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("\\bCUSA\\d{5}\\b", RegexOption.IGNORE_CASE), " ")
            .trim()
        if (cleaned.isBlank()) return ""
        val nfd = Normalizer.normalize(cleaned, Normalizer.Form.NFD)
        return nfd
            .replace(Regex("[\\u0300-\\u036f]"), "")
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()
    }

    private fun encodeCatalogIcon(
        iconBytes: ByteArray?,
        stableKey: String,
        targetWidth: Int = 220,
        jpegQuality: Int = 72
    ): String {
        if (iconBytes == null || iconBytes.isEmpty()) return ""
        var bmp: android.graphics.Bitmap? = null
        var scaled: android.graphics.Bitmap? = null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(iconBytes, 0, iconBytes.size, bounds)
            var sampleSize = 1
            if (bounds.outWidth > targetWidth * 2) {
                while ((bounds.outWidth / sampleSize) > targetWidth * 2) {
                    sampleSize *= 2
                }
            }

            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            bmp = BitmapFactory.decodeByteArray(iconBytes, 0, iconBytes.size, decodeOpts)
            if (bmp != null && bmp.width > 0 && bmp.height > 0) {
                val safeW = targetWidth.coerceAtMost(bmp.width).coerceAtLeast(1)
                val targetH = (bmp.height.toFloat() / bmp.width.toFloat() * safeW).toInt().coerceAtLeast(1)
                val stream = ByteArrayOutputStream()
                if (safeW < bmp.width) {
                    scaled = Bitmap.createScaledBitmap(bmp, safeW, targetH, true)
                    scaled.compress(Bitmap.CompressFormat.JPEG, jpegQuality, stream)
                } else {
                    bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, stream)
                }
                "data:image/jpeg;base64," + Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
            } else if (iconBytes.size <= 64 * 1024) {
                "data:image/png;base64," + Base64.encodeToString(iconBytes, Base64.NO_WRAP)
            } else {
                ""
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Falha ao preparar ícone do item $stableKey: ${t.message}")
            if (iconBytes.size <= 64 * 1024) {
                runCatching {
                    "data:image/png;base64," + Base64.encodeToString(iconBytes, Base64.NO_WRAP)
                }.getOrDefault("")
            } else {
                ""
            }
        } finally {
            runCatching {
                if (scaled != null && scaled !== bmp && !scaled.isRecycled) scaled.recycle()
            }
            runCatching {
                if (bmp != null && !bmp.isRecycled) bmp.recycle()
            }
        }
    }

    private fun encodePathSegment(segment: String): String {
        return URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
    }

    private fun extractErrorDetail(body: String): String {
        if (body.isBlank()) return "sem detalhes"
        return try {
            val json = JSONObject(body)
            json.optString("error")
                .ifBlank { json.optString("message") }
                .ifBlank { body.take(140) }
        } catch (_: Exception) {
            body.take(140)
        }
    }

    private fun parseLicensesResponse(raw: String): List<LicenseRecord> {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return emptyList()

        val result = mutableListOf<LicenseRecord>()
        if (trimmed.startsWith("[")) {
            val array = JSONArray(trimmed)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                parseLicenseObject(obj)?.let { result.add(it) }
            }
            return result.sortedByDescending { it.createdAt }
        }

        if (trimmed.startsWith("{")) {
            val root = JSONObject(trimmed)
            val arrayCandidate = root.optJSONArray("licenses")
                ?: root.optJSONArray("items")
                ?: root.optJSONArray("data")
            if (arrayCandidate != null) {
                for (i in 0 until arrayCandidate.length()) {
                    val obj = arrayCandidate.optJSONObject(i) ?: continue
                    parseLicenseObject(obj)?.let { result.add(it) }
                }
                return result.sortedByDescending { it.createdAt }
            }

            val mapCandidate = root.optJSONObject("licenses")
                ?: root.optJSONObject("items")
                ?: root.optJSONObject("data")
            if (mapCandidate != null) {
                val keys = mapCandidate.keys()
                while (keys.hasNext()) {
                    val mapKey = keys.next()
                    val obj = mapCandidate.optJSONObject(mapKey) ?: continue
                    parseLicenseObject(obj, fallbackKey = mapKey)?.let { result.add(it) }
                }
                return result.sortedByDescending { it.createdAt }
            }
        }
        return result
    }

    private fun parseSingleLicenseResponse(raw: String): LicenseRecord? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{")) return null
        return try {
            val root = JSONObject(trimmed)
            val target = root.optJSONObject("license")
                ?: root.optJSONObject("data")
                ?: root
            parseLicenseObject(target)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseLicenseObject(obj: JSONObject, fallbackKey: String = ""): LicenseRecord? {
        val key = obj.optString("key")
            .ifBlank { obj.optString("licenseKey") }
            .ifBlank { obj.optString("id") }
            .ifBlank { fallbackKey }
            .trim()
        if (key.isBlank()) return null

        val active = if (obj.has("active")) {
            obj.optBoolean("active", true)
        } else {
            obj.optBoolean("enabled", true)
        }

        val product = obj.optString("product").takeIf { it != "null" }.orEmpty()
        val itemId = obj.optString("itemId").takeIf { it != "null" }.orEmpty()

        val deviceId = obj.optString("deviceId")
            .takeIf { it != "null" }
            ?: obj.optString("boundDeviceId").takeIf { it != "null" }
            ?: ""

        val pubKeyRaw = obj.optString("publicKey")
            .takeIf { it != "null" }
            .orEmpty()
        val hardwareBound = obj.optBoolean("hardwareBound", false) ||
            obj.optBoolean("hasPublicKey", false) ||
            pubKeyRaw.isNotBlank()

        val customerName = obj.optString("customerName")
            .ifBlank { obj.optString("name") }
            .takeIf { it != "null" }
            .orEmpty()

        val customerEmail = obj.optString("customerEmail")
            .takeIf { it != "null" }
            .orEmpty()

        val whatsapp = obj.optString("whatsapp").takeIf { it != "null" }.orEmpty()
        val orderId = obj.optString("orderId")
            .ifBlank { obj.optString("order") }
            .takeIf { it != "null" }
            .orEmpty()
        val note = obj.optString("note").takeIf { it != "null" }.orEmpty()

        val createdAt = obj.optLong("createdAt", 0L)
        val lastAtLong = obj.optLong("lastSeenAt", 0L)
            .takeIf { it > 0L }
            ?: obj.optLong("lastActivityAt", 0L).takeIf { it > 0L }
            ?: obj.optLong("updatedAt", 0L)

        val lastRaw = listOf("lastSeenAt", "lastActivity", "lastActivityAt", "updatedAt")
            .firstNotNullOfOrNull { field ->
                val rawVal = obj.opt(field)
                when (rawVal) {
                    is String -> rawVal.takeIf { it.isNotBlank() && it != "null" }
                    else -> null
                }
            }.orEmpty()

        return LicenseRecord(
            key = key,
            active = active,
            product = product,
            itemId = itemId,
            deviceId = deviceId,
            hardwareBound = hardwareBound,
            customerName = customerName,
            customerEmail = customerEmail,
            whatsapp = whatsapp,
            orderId = orderId,
            note = note,
            createdAt = createdAt,
            lastActivityAt = lastAtLong,
            lastActivityRaw = lastRaw
        )
    }
}
