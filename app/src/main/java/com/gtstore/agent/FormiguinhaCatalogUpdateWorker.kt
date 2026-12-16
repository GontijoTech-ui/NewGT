package com.gtstore.agent

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.gtstore.AgentScheduler

/**
 * Worker legado mantido apenas para cancelar qualquer tarefa agendada restante;
 * atualizações automáticas periódicas foram removidas (somente ação manual).
 */
class FormiguinhaCatalogUpdateWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        AgentScheduler.disable(applicationContext)
        return Result.success()
    }
}
