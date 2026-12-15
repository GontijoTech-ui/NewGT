package com.gtstore.agent

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.gtstore.AgentPreferences
import com.gtstore.AppLogger
import com.gtstore.CatalogManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

data class FormiguinhaUiState(
    val running: Boolean = false,
    val activeMode: String = "",
    val progress: FormiguinhaCatalogCrawler.FormiguinhaProgress? = null,
    val log: List<String> = emptyList(),
    val hasCheckpoint: Boolean = false,
    val checkpointLabel: String = ""
)

object FormiguinhaRunManager {
    private const val TAG_WEB_WRAPPER = "gtstore_hidden_web_wrapper"
    private const val TAG_WEB_HOST = "gtstore_hidden_web_host"
    private const val MAX_UI_LOG_LINES = 600
    private const val NOTIF_UPDATE_INTERVAL_MS = 850L

    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val callbacksRegistered = AtomicBoolean(false)
    private val executionMutex = Mutex()

    @Volatile
    private var currentActivityRef: WeakReference<Activity>? = null

    @Volatile
    private var currentWebHost: FrameLayout? = null

    @Volatile
    private var currentJob: Job? = null

    @Volatile
    private var lastNotificationUpdateMs: Long = 0L

    private val _state = MutableStateFlow(FormiguinhaUiState())
    val state: StateFlow<FormiguinhaUiState> = _state.asStateFlow()

    fun isRunning(): Boolean = _state.value.running

    fun ensureInitialized(context: Context) {
        val appCtx = context.applicationContext
        val app = appCtx as? Application
        if (app != null && callbacksRegistered.compareAndSet(false, true)) {
            app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                    attachActivity(activity)
                }

                override fun onActivityStarted(activity: Activity) {
                    attachActivity(activity)
                }

                override fun onActivityResumed(activity: Activity) {
                    attachActivity(activity)
                }

                override fun onActivityPaused(activity: Activity) {}
                override fun onActivityStopped(activity: Activity) {}
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}

                override fun onActivityDestroyed(activity: Activity) {
                    detachActivity(activity)
                }
            })
        }
        unwrapActivity(context)?.let { attachActivity(it) }
        refreshCheckpoint(appCtx)
    }

    private fun unwrapActivity(context: Context): Activity? {
        var cur: Context? = context
        while (cur is ContextWrapper) {
            if (cur is Activity) return cur
            cur = cur.baseContext
        }
        return null
    }

    fun attachActivity(activity: Activity) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            attachOnMain(activity)
        } else {
            mainHandler.post { attachOnMain(activity) }
        }
    }

    private fun attachOnMain(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        currentActivityRef = WeakReference(activity)
        val contentRoot = activity.findViewById<ViewGroup>(android.R.id.content) ?: return

        val existingWrapper = contentRoot.findViewWithTag<FrameLayout>(TAG_WEB_WRAPPER)
        if (existingWrapper != null) {
            val host = existingWrapper.findViewWithTag<FrameLayout>(TAG_WEB_HOST)
            if (host != null) {
                currentWebHost = host
                if (contentRoot.indexOfChild(existingWrapper) != 0) {
                    contentRoot.removeView(existingWrapper)
                    contentRoot.addView(
                        existingWrapper,
                        0,
                        ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                }
                return
            }
            contentRoot.removeView(existingWrapper)
        }

        val webHost = FrameLayout(activity).apply {
            tag = TAG_WEB_HOST
            setBackgroundColor(Color.BLACK)
            isFocusable = false
            isFocusableInTouchMode = false
        }
        val blackCover = View(activity).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = false
            isFocusable = false
            isFocusableInTouchMode = false
        }
        val wrapper = FrameLayout(activity).apply {
            tag = TAG_WEB_WRAPPER
            isFocusable = false
            isFocusableInTouchMode = false
            addView(
                webHost,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            addView(
                blackCover,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }
        contentRoot.addView(
            wrapper,
            0,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        currentWebHost = webHost
    }

    private fun detachActivity(activity: Activity) {
        val current = currentActivityRef?.get()
        if (current === activity) {
            currentActivityRef = null
            currentWebHost = null
        }
    }

    fun acquireWebHost(): FrameLayout? {
        val host = currentWebHost ?: return null
        return if (host.isAttachedToWindow) host else null
    }

    fun refreshCheckpoint(context: Context) {
        val appCtx = context.applicationContext
        val crawler = FormiguinhaCatalogCrawler(appContext = appCtx)
        val hasCp = crawler.hasSavedCheckpoint()
        val label = crawler.getSavedCheckpointLabel()
        _state.update {
            it.copy(
                hasCheckpoint = hasCp,
                checkpointLabel = label
            )
        }
    }

    fun appendLog(context: Context, line: String) {
        val appCtx = context.applicationContext
        _state.update { cur ->
            val next = (cur.log + line).let { list ->
                if (list.size > MAX_UI_LOG_LINES) list.takeLast(MAX_UI_LOG_LINES) else list
            }
            cur.copy(log = next)
        }
        runCatching { AppLogger.writeLogToDownloads(appCtx, "[Agent] $line") }
            .onFailure { runCatching { AppLogger.log("[Agent] $line") } }
    }

    private fun buildCrawler(
        appCtx: Context,
        notificationPrefix: String,
        updateForegroundService: Boolean
    ): FormiguinhaCatalogCrawler {
        val catalogManager = CatalogManager(appCtx)
        return FormiguinhaCatalogCrawler(
            appContext = appCtx,
            catalogManager = catalogManager,
            hostContainerProvider = { acquireWebHost() },
            onProgress = { p ->
                _state.update { it.copy(progress = p) }
                if (updateForegroundService) {
                    val now = System.currentTimeMillis()
                    if (now - lastNotificationUpdateMs >= NOTIF_UPDATE_INTERVAL_MS) {
                        lastNotificationUpdateMs = now
                        val game = p.currentGameTitle.ifBlank { "Processando..." }
                        val stage = p.currentStageLabel.ifBlank { "-" }
                        FormiguinhaForegroundService.update(
                            appCtx,
                            "$notificationPrefix · ${p.postIndexOnPage}/${p.totalPostsOnPage.coerceAtLeast(1)} · PKGs=${p.capturedPkgs}",
                            "$game\n$stage"
                        )
                    }
                }
            },
            onLog = { line -> appendLog(appCtx, line) }
        )
    }

    fun startFormiguinhaCrawl(
        context: Context,
        restartFromBeginning: Boolean,
        skipAlreadyCataloged: Boolean,
        customStartUrl: String? = null
    ) {
        if (!executionMutex.tryLock()) return
        val appCtx = context.applicationContext
        val cleanedCustomUrl = customStartUrl?.trim()?.takeIf { it.isNotBlank() }
        ensureInitialized(context)

        _state.update {
            it.copy(
                running = true,
                activeMode = "Varredura PS4 (Formiguinha)",
                progress = null,
                log = emptyList()
            )
        }

        FormiguinhaForegroundService.start(
            appCtx,
            "Formiguinha · Varredura PS4",
            if (cleanedCustomUrl != null) "Iniciando varredura em URL manual..." else "Iniciando varredura em segundo plano..."
        )

        val crawler = buildCrawler(
            appCtx = appCtx,
            notificationPrefix = "Formiguinha · Varredura",
            updateForegroundService = true
        )

        currentJob = managerScope.launch {
            try {
                crawler.crawlAll(
                    restartFromBeginning = restartFromBeginning,
                    skipAlreadyCataloged = skipAlreadyCataloged,
                    customStartUrl = cleanedCustomUrl
                )
            } catch (e: CancellationException) {
                appendLog(appCtx, "Varredura Formiguinha cancelada pelo usuário.")
                throw e
            } catch (e: Exception) {
                appendLog(appCtx, "Erro na varredura Formiguinha: ${e.message ?: "falha inesperada"}")
            } finally {
                refreshCheckpoint(appCtx)
                _state.update {
                    it.copy(
                        running = false,
                        activeMode = ""
                    )
                }
                currentJob = null
                FormiguinhaForegroundService.stop(appCtx)
                executionMutex.unlock()
            }
        }
    }

    fun startCatalogUpdate(
        context: Context,
        forceAll: Boolean
    ) {
        if (!executionMutex.tryLock()) return
        val appCtx = context.applicationContext
        ensureInitialized(context)
        AgentPreferences.setForceUpdateAll(appCtx, forceAll)

        val modeTitle = if (forceAll) "Atualizador SuperPSX (Forçar Todos)" else "Atualizador SuperPSX"
        _state.update {
            it.copy(
                running = true,
                activeMode = modeTitle,
                progress = null
            )
        }

        FormiguinhaForegroundService.start(
            appCtx,
            "Formiguinha · Atualizador",
            if (forceAll) "Revalidando todos os links SuperPSX..." else "Verificando links expirados no catálogo..."
        )

        val crawler = buildCrawler(
            appCtx = appCtx,
            notificationPrefix = "Formiguinha · Atualizador",
            updateForegroundService = true
        )

        currentJob = managerScope.launch {
            try {
                crawler.updateCatalogFromSuperPsx(forceAll = forceAll)
            } catch (e: CancellationException) {
                appendLog(appCtx, "Atualização do catálogo cancelada pelo usuário.")
                throw e
            } catch (e: Exception) {
                appendLog(appCtx, "Erro na atualização do catálogo: ${e.message ?: "falha inesperada"}")
            } finally {
                _state.update {
                    it.copy(
                        running = false,
                        activeMode = ""
                    )
                }
                currentJob = null
                FormiguinhaForegroundService.stop(appCtx)
                executionMutex.unlock()
            }
        }
    }

    suspend fun runScheduledCatalogUpdate(
        context: Context,
        forceAll: Boolean
    ): FormiguinhaCatalogCrawler.FormiguinhaProgress? {
        if (!executionMutex.tryLock()) {
            appendLog(context.applicationContext, "[Atualizador 10h] Formiguinha já está em execução; pulando disparo duplicado.")
            return null
        }

        val appCtx = context.applicationContext
        ensureInitialized(appCtx)

        _state.update {
            it.copy(
                running = true,
                activeMode = "Ciclo 10h (SuperPSX)",
                progress = null
            )
        }

        val crawler = buildCrawler(
            appCtx = appCtx,
            notificationPrefix = "Formiguinha · Ciclo 10h",
            updateForegroundService = false
        )

        return try {
            crawler.updateCatalogFromSuperPsx(forceAll = forceAll)
        } finally {
            _state.update {
                it.copy(
                    running = false,
                    activeMode = ""
                )
            }
            executionMutex.unlock()
        }
    }

    @Synchronized
    fun stop(context: Context) {
        val appCtx = context.applicationContext
        currentJob?.cancel()
        currentJob = null
        _state.update {
            it.copy(
                running = false,
                activeMode = ""
            )
        }
        refreshCheckpoint(appCtx)
        FormiguinhaForegroundService.stop(appCtx)
    }
}
