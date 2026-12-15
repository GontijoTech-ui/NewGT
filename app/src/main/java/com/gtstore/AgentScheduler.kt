package com.gtstore

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.gtstore.agent.FormiguinhaCatalogUpdateWorker
import java.util.concurrent.TimeUnit

/**
 * Gerencia o ciclo automático de 10h do Atualizador Formiguinha
 * usando as origens superpsx.com já cadastradas no catálogo.
 */
object AgentScheduler {
    const val UNIQUE_WORK_NAME = "gtstore_homebrew_catalog_agent"
    private const val NEXT_WORK_NAME = "${UNIQUE_WORK_NAME}_next"
    const val KEY_FORCE_ALL = "force_all"
    private const val INTERVAL_HOURS = 10L

    fun enableAutoCycle(
        context: Context,
        forceAll: Boolean = AgentPreferences.isForceUpdateAll(context),
        runImmediately: Boolean = true
    ) {
        AgentPreferences.setForceUpdateAll(context, forceAll)
        AgentPreferences.setEnabled(context, true)
        AppLogger.log("[Formiguinha Atualizador] Ciclo automático de 10h ativado (forceAll=$forceAll).")

        val manager = WorkManager.getInstance(context)
        manager.cancelUniqueWork(NEXT_WORK_NAME)

        if (runImmediately) {
            enqueueImmediateUpdate(context, forceAll, replaceRunning = false)
        } else {
            scheduleNextScan(context)
        }
    }

    fun enqueueImmediateUpdate(
        context: Context,
        forceAll: Boolean = AgentPreferences.isForceUpdateAll(context),
        replaceRunning: Boolean = false
    ) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val input = Data.Builder()
            .putBoolean(KEY_FORCE_ALL, forceAll)
            .build()

        val immediateWork = OneTimeWorkRequestBuilder<FormiguinhaCatalogUpdateWorker>()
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

    fun scheduleNextScan(context: Context) {
        if (!AgentPreferences.isEnabled(context)) return

        val forceAll = AgentPreferences.isForceUpdateAll(context)
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val input = Data.Builder()
            .putBoolean(KEY_FORCE_ALL, forceAll)
            .build()

        val nextWork = OneTimeWorkRequestBuilder<FormiguinhaCatalogUpdateWorker>()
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
        AppLogger.log("[Formiguinha Atualizador] Ciclo automático de 10h desativado pelo usuário.")
    }
}
