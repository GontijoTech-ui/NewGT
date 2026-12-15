package com.gtstore.agent

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.gtstore.AgentPreferences
import com.gtstore.AgentScheduler
import com.gtstore.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Worker periódico (10h) que aciona o Formiguinha em modo Atualizador
 * usando exclusivamente a origem SuperPSX salva em cada item do catálogo.
 */
class FormiguinhaCatalogUpdateWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        private const val CHANNEL_ID = "gtstore_agent_updates"
        private const val CHANNEL_NAME = "GTSTORE Atualizações Formiguinha"
        private const val NOTIFICATION_ID = 4098
    }

    override suspend fun doWork(): Result {
        runCatching { setForeground(createForegroundInfo()) }

        val forceAll = inputData.getBoolean(
            AgentScheduler.KEY_FORCE_ALL,
            AgentPreferences.isForceUpdateAll(applicationContext)
        )

        AppLogger.writeLogToDownloads(
            applicationContext,
            "[FormiguinhaCatalogUpdateWorker] Ciclo automático de 10h iniciado (forceAll=$forceAll)."
        )

        return try {
            val progress = FormiguinhaRunManager.runScheduledCatalogUpdate(
                context = applicationContext,
                forceAll = forceAll
            )
            if (progress == null) {
                AppLogger.writeLogToDownloads(
                    applicationContext,
                    "[FormiguinhaCatalogUpdateWorker] Execução ignorada porque o Formiguinha já estava ativo."
                )
            }
            Result.success()
        } catch (e: CancellationException) {
            AppLogger.writeLogToDownloads(
                applicationContext,
                "[FormiguinhaCatalogUpdateWorker] Ciclo cancelado."
            )
            throw e
        } catch (e: Exception) {
            AppLogger.writeLogToDownloads(
                applicationContext,
                "[FormiguinhaCatalogUpdateWorker] Erro inesperado: ${e.message ?: "falha"}"
            )
            if (runAttemptCount < 2) Result.retry() else Result.failure()
        } finally {
            withContext(NonCancellable) {
                if (AgentPreferences.isEnabled(applicationContext)) {
                    AgentScheduler.scheduleNextScan(applicationContext)
                    AppLogger.writeLogToDownloads(
                        applicationContext,
                        "[FormiguinhaCatalogUpdateWorker] Próxima verificação agendada para daqui a 10 horas."
                    )
                }
            }
        }
    }

    private fun createForegroundInfo(): ForegroundInfo {
        ensureNotificationChannel()
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Formiguinha GTSTORE · Atualizador")
            .setContentText("Verificando e renovando links SuperPSX do catálogo...")
            .setOngoing(true)
            .setSilent(true)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_LOW
            )
            manager.createNotificationChannel(channel)
        }
    }
}
