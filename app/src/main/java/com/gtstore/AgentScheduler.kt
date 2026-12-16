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
 * Mantido apenas para cancelar eventuais agendamentos legados do WorkManager.
 * Atualizações e capturas ocorrem exclusivamente mediante ação manual do usuário.
 */
object AgentScheduler {
    const val UNIQUE_WORK_NAME = "gtstore_homebrew_catalog_agent"
    private const val NEXT_WORK_NAME = "${UNIQUE_WORK_NAME}_next"
    const val KEY_FORCE_ALL = "force_all"

    fun disable(context: Context) {
        WorkManager.getInstance(context).apply {
            cancelUniqueWork(UNIQUE_WORK_NAME)
            cancelUniqueWork(NEXT_WORK_NAME)
        }
        AgentPreferences.setEnabled(context, false)
    }
}
