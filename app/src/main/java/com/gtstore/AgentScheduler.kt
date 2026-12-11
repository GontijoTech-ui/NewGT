package com.gtstore

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/**
 * Executa a varredura imediatamente ao ativar e só agenda a próxima execução
 * após o término do ciclo atual.
 */
object AgentScheduler {
    const val UNIQUE_WORK_NAME = "gtstore_homebrew_catalog_agent"
    private const val NEXT_WORK_NAME = "${UNIQUE_WORK_NAME}_next"
    const val KEY_SOURCE_URL = "source_url"
    private const val INTERVAL_HOURS = 10L

    fun enable(context: Context, sourceUrl: String) {
        val normalized = normalizeInputUrl(sourceUrl)
        require(normalized.startsWith("https://") || normalized.startsWith("http://")) {
            "Endereço inválido"
        }

        AgentPreferences.setSourceUrl(context, normalized)
        AgentPreferences.setEnabled(context, true)
        AppLogger.log("[GTSTORE AI] Atualização de links iniciada ($normalized).")

        val manager = WorkManager.getInstance(context)
        manager.cancelUniqueWork(NEXT_WORK_NAME)

        enqueueImmediateScan(context, normalized, replaceRunning = false)
    }

    fun enqueueImmediateScan(
        context: Context,
        sourceUrl: String,
        replaceRunning: Boolean = false
    ) {
        val normalized = normalizeInputUrl(sourceUrl)
        if (!normalized.startsWith("https://") && !normalized.startsWith("http://")) return

        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val input = Data.Builder()
            .putString(KEY_SOURCE_URL, normalized)
            .build()

        val immediateWork = OneTimeWorkRequestBuilder<CatalogLinkAuditWorker>()
            .setConstraints(constraints)
            .setInputData(input)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .build()

        val policy = if (replaceRunning) {
            ExistingWorkPolicy.REPLACE
        } else {
            ExistingWorkPolicy.KEEP
        }

        WorkManager.getInstance(context).enqueueUniqueWork(
            UNIQUE_WORK_NAME,
            policy,
            immediateWork
        )
    }

    fun scheduleNextScan(context: Context, sourceUrl: String? = null) {
        if (!AgentPreferences.isEnabled(context)) return

        val targetUrl = normalizeInputUrl(sourceUrl ?: AgentPreferences.sourceUrl(context))
        if (!targetUrl.startsWith("https://") && !targetUrl.startsWith("http://")) return

        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val input = Data.Builder()
            .putString(KEY_SOURCE_URL, targetUrl)
            .build()

        val nextWork = OneTimeWorkRequestBuilder<CatalogLinkAuditWorker>()
            .setInitialDelay(INTERVAL_HOURS, TimeUnit.HOURS)
            .setConstraints(constraints)
            .setInputData(input)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            NEXT_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            nextWork
        )
    }

    fun disable(context: Context) {
        WorkManager.getInstance(context).apply {
            cancelUniqueWork(UNIQUE_WORK_NAME)
            cancelUniqueWork(NEXT_WORK_NAME)
        }
        AgentPreferences.setEnabled(context, false)
        AppLogger.log("[GTSTORE AI] Ciclo automático de 10h desativado pelo usuário.")
    }
}
