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
import com.gtstore.AppLogger
import com.gtstore.CatalogManager
import com.gtstore.LocalAIEngine
import com.gtstore.WebActionRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

private const val AGENT_CTX = 4096
private const val AGENT_BATCH = 512
private const val AGENT_THREADS = 4
private const val AGENT_MAX_TOKENS = 120
private val DEFAULT_AGENT_HOSTS = listOf(
    "superpsx.com",
    "mocha.my",
    "akirabox.com"
)

class AskState(
    val message: String,
    val positiveLabel: String,
    val answer: CompletableDeferred<Boolean>
)

data class FormiguinhaUiState(
    val running: Boolean = false,
    val activeMode: String = "",
    val progress: FormiguinhaCatalogCrawler.FormiguinhaProgress? = null,
    val log: List<String> = emptyList(),
    val hasCheckpoint: Boolean = false,
    val checkpointLabel: String = "",
    val ask: AskState? = null
)

object FormiguinhaRunManager {

    private const val TAG_WEB_WRAPPER = "gtstore_hidden_web_wrapper"
    private const val TAG_WEB_HOST = "gtstore_hidden_web_host"
    private const val MAX_UI_LOG_LINES = 600
    private const val NOTIF_UPDATE_INTERVAL_MS = 850L

    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val callbacksRegistered = AtomicBoolean(false)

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
        runCatching { LocalAIEngine.writeLogToDownloads(appCtx, "[Agent] $line") }
            .onFailure { runCatching { AppLogger.log("[Agent] $line") } }
    }

    @Synchronized
    fun startFormiguinhaCrawl(
        context: Context,
        restartFromBeginning: Boolean,
        skipAlreadyCataloged: Boolean
    ) {
        if (_state.value.running) return
        val appCtx = context.applicationContext
        ensureInitialized(context)

        _state.update {
            it.copy(
                running = true,
                activeMode = "Varredura PS4 (Formiguinha)",
                progress = null,
                log = emptyList(),
                ask = null
            )
        }

        FormiguinhaForegroundService.start(
            appCtx,
            "Formiguinha · Varredura PS4",
            "Iniciando varredura em segundo plano..."
        )

        val catalogManager = CatalogManager(appCtx)
        val crawler = FormiguinhaCatalogCrawler(
            appContext = appCtx,
            catalogManager = catalogManager,
            hostContainerProvider = { acquireWebHost() },
            onProgress = { p ->
                _state.update { it.copy(progress = p) }
                val now = System.currentTimeMillis()
                if (now - lastNotificationUpdateMs >= NOTIF_UPDATE_INTERVAL_MS) {
                    lastNotificationUpdateMs = now
                    val game = p.currentGameTitle.ifBlank { "Carregando página..." }
                    val stage = p.currentStageLabel.ifBlank { "-" }
                    FormiguinhaForegroundService.update(
                        appCtx,
                        "Formiguinha · Pág. ${p.pageNumber} (${p.postIndexOnPage}/${p.totalPostsOnPage}) · PKGs=${p.capturedPkgs}",
                        "$game\n$stage"
                    )
                }
            },
            onLog = { line -> appendLog(appCtx, line) }
        )

        currentJob = managerScope.launch {
            try {
                crawler.crawlAll(
                    restartFromBeginning = restartFromBeginning,
                    skipAlreadyCataloged = skipAlreadyCataloged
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
                        activeMode = "",
                        ask = null
                    )
                }
                currentJob = null
                FormiguinhaForegroundService.stop(appCtx)
            }
        }
    }

    @Synchronized
    fun startSingleGameWithAi(
        context: Context,
        rawGoal: String,
        autoChainStages: Boolean
    ) {
        val task = rawGoal.trim()
        if (task.isEmpty() || _state.value.running) return
        val appCtx = context.applicationContext
        ensureInitialized(context)

        _state.update {
            it.copy(
                running = true,
                activeMode = "Busca com IA: $task",
                log = emptyList(),
                ask = null
            )
        }

        FormiguinhaForegroundService.start(
            appCtx,
            "Formiguinha IA · $task",
            "Preparando busca individual..."
        )

        val catalogManager = CatalogManager(appCtx)
        val httpBrowser = HttpAgentBrowser(
            appContext = appCtx,
            catalogManager = catalogManager,
            hostContainerProvider = { acquireWebHost() }
        ) { message, positive ->
            val answer = CompletableDeferred<Boolean>()
            _state.update { it.copy(ask = AskState(message, positive, answer)) }
            try {
                answer.await()
            } finally {
                _state.update { it.copy(ask = null) }
            }
        }

        currentJob = managerScope.launch {
            try {
                appendLog(appCtx, "A carregar/validar o modelo GGUF na memória…")
                val st = LocalAIEngine.status.value
                if (st.nCtx != AGENT_CTX || st.nBatch != AGENT_BATCH || st.nThreads != AGENT_THREADS) {
                    LocalAIEngine.updateRuntimeConfig(
                        appCtx,
                        nCtx = AGENT_CTX,
                        nThreads = AGENT_THREADS,
                        nBatch = AGENT_BATCH
                    )
                }
                val modelReady = LocalAIEngine.ensureModelLoaded(appCtx)
                if (!modelReady) {
                    appendLog(appCtx, "Modelo não carregado: ${LocalAIEngine.status.value.detail}")
                    return@launch
                }
                Allowlist.seed("$task ${DEFAULT_AGENT_HOSTS.joinToString(" ")}")
                val activeModelName = LocalAIEngine.status.value.displayName
                val format = chatFormatForModel(activeModelName)
                val llm = LocalAgentLlm(appCtx, maxTokens = AGENT_MAX_TOKENS, temperature = 0.05f)
                val loop = AgentLoop(llm, httpBrowser, format = format, maxTurns = 16)

                var currentStage: FormiguinhaStage? = FormiguinhaStage.BASE
                var discoveredSourceUrl: String? = null
                var completedAnyStage = false

                while (currentStage != null) {
                    val stage = currentStage
                    val stageTask = FormiguinhaTask(
                        title = task,
                        sourceUrl = discoveredSourceUrl,
                        stage = stage
                    )
                    val recipeHint = runCatching {
                        WebActionRecorder.buildAdaptiveModelHint(appCtx, maxSteps = 6)
                    }.getOrDefault("")
                    val stageGoal = FormiguinhaPlanner.buildStageGoal(
                        task = stageTask,
                        catalogManager = catalogManager,
                        maxCatalogItems = 6,
                        recipeModelHint = recipeHint
                    )
                    val startUrl = discoveredSourceUrl ?: FormiguinhaPlanner.buildSearchUrl(task)
                    appendLog(appCtx, "=== Etapa Formiguinha: ${stage.label} ===")
                    FormiguinhaForegroundService.update(
                        appCtx,
                        "Formiguinha IA · $task",
                        "Etapa: ${stage.label}"
                    )

                    var stageSucceeded = false
                    loop.run(stageGoal, startUrl = startUrl)
                        .catch { e ->
                            if (e is CancellationException) throw e
                            appendLog(appCtx, "Erro no agente: ${e.message ?: "falha"}")
                        }
                        .collect { event ->
                            when (event) {
                                is AgentEvent.TurnStarted -> appendLog(appCtx, "Turno ${event.n + 1} [${stage.label}]")
                                is AgentEvent.Thought -> appendLog(appCtx, "Pensamento: ${event.text}")
                                is AgentEvent.ActionStarted -> appendLog(appCtx, "Ação: ${event.description}")
                                is AgentEvent.Observation -> {
                                    val prefix = if (event.ok) "OK" else "Aviso"
                                    appendLog(appCtx, "$prefix: ${event.preview}")
                                }
                                is AgentEvent.Final -> {
                                    stageSucceeded = true
                                    completedAnyStage = true
                                    appendLog(appCtx, "Etapa concluída: ${event.summary}")
                                }
                                is AgentEvent.Stopped -> {
                                    if (event.reason == StopReason.DONE) {
                                        stageSucceeded = true
                                        completedAnyStage = true
                                    }
                                    appendLog(appCtx, "Parado: ${event.reason.name}")
                                }
                                is AgentEvent.Failed -> appendLog(appCtx, "Falha: ${event.message}")
                            }
                        }

                    if (!httpBrowser.lastSavedSourceUrl.isNullOrBlank()) {
                        discoveredSourceUrl = httpBrowser.lastSavedSourceUrl
                    }

                    val baseFound = stage != FormiguinhaStage.BASE ||
                        httpBrowser.savedRecipesInRun > 0 ||
                        runCatching {
                            catalogManager.getAll().any {
                                it.title.contains(task, ignoreCase = true) &&
                                    (it.type.equals("GAME", true) || it.category.equals("gd", true))
                            }
                        }.getOrDefault(false)

                    currentStage = if (autoChainStages && stageSucceeded && baseFound) {
                        stage.next()
                    } else {
                        null
                    }
                }
                if (!completedAnyStage) {
                    appendLog(appCtx, "Execução encerrada sem concluir etapas.")
                }
            } catch (e: CancellationException) {
                appendLog(appCtx, "Execução cancelada.")
                throw e
            } catch (e: Exception) {
                appendLog(appCtx, "Erro inesperado: ${e.message ?: "falha ao iniciar agente"}")
            } finally {
                _state.update {
                    it.copy(
                        running = false,
                        activeMode = "",
                        ask = null
                    )
                }
                currentJob = null
                FormiguinhaForegroundService.stop(appCtx)
            }
        }
    }

    @Synchronized
    fun stop(context: Context) {
        val appCtx = context.applicationContext
        currentJob?.cancel()
        currentJob = null
        runCatching { LocalAIEngine.cancelGeneration() }
        _state.value.ask?.answer?.complete(false)
        _state.update {
            it.copy(
                running = false,
                activeMode = "",
                ask = null
            )
        }
        refreshCheckpoint(appCtx)
        FormiguinhaForegroundService.stop(appCtx)
    }
}
