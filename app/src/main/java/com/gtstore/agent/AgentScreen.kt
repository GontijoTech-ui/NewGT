package com.gtstore.agent

import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.gtstore.AppLogger
import com.gtstore.CardBlack
import com.gtstore.CatalogManager
import com.gtstore.LocalAIEngine
import com.gtstore.PureBlack
import com.gtstore.RedAccent
import com.gtstore.TextMuted
import com.gtstore.TextWhite
import com.gtstore.WebActionRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

/** Configuração para S25+ (12 GB RAM) com GBNF ativo (usado na busca individual com IA). */
private const val AGENT_CTX = 4096
private const val AGENT_BATCH = 512
private const val AGENT_THREADS = 4
private const val AGENT_MAX_TOKENS = 120

private val DEFAULT_AGENT_HOSTS = listOf(
    "superpsx.com",
    "mocha.my",
    "akirabox.com"
)

private class AskState(
    val message: String,
    val positiveLabel: String,
    val answer: CompletableDeferred<Boolean>
)

@Composable
fun AgentScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val modelStatus by LocalAIEngine.status.collectAsState()

    var goal by remember { mutableStateOf("") }
    var autoChainStages by remember { mutableStateOf(true) }
    var skipAlreadyCataloged by remember { mutableStateOf(true) }
    var running by remember { mutableStateOf(false) }
    var activeMode by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    var ask by remember { mutableStateOf<AskState?>(null) }
    var hiddenWebHost by remember { mutableStateOf<FrameLayout?>(null) }
    var crawlProgress by remember { mutableStateOf<FormiguinhaCatalogCrawler.FormiguinhaProgress?>(null) }
    val log = remember { mutableStateOf(listOf<String>()) }
    val listState = rememberLazyListState()

    fun appendLog(line: String) {
        mainHandler.post {
            log.value = log.value + line
        }
        runCatching { LocalAIEngine.writeLogToDownloads(appContext, "[Agent] $line") }
            .onFailure { runCatching { AppLogger.log("[Agent] $line") } }
    }

    val catalogManager = remember(appContext) { CatalogManager(appContext) }

    val httpBrowser = remember(appContext, catalogManager) {
        HttpAgentBrowser(
            appContext = appContext,
            catalogManager = catalogManager,
            hostContainerProvider = { hiddenWebHost }
        ) { message, positive ->
            val answer = CompletableDeferred<Boolean>()
            ask = AskState(message, positive, answer)
            try {
                answer.await()
            } finally {
                ask = null
            }
        }
    }

    val crawler = remember(appContext, catalogManager) {
        FormiguinhaCatalogCrawler(
            appContext = appContext,
            catalogManager = catalogManager,
            hostContainerProvider = { hiddenWebHost },
            onProgress = { p ->
                mainHandler.post { crawlProgress = p }
            },
            onLog = { line -> appendLog(line) }
        )
    }

    var hasCheckpoint by remember { mutableStateOf(crawler.hasSavedCheckpoint()) }
    var checkpointLabel by remember { mutableStateOf(crawler.getSavedCheckpointLabel()) }

    fun refreshCheckpointState() {
        hasCheckpoint = crawler.hasSavedCheckpoint()
        checkpointLabel = crawler.getSavedCheckpointLabel()
    }

    fun resolveDisplayName(uri: Uri): String {
        return runCatching {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: (uri.lastPathSegment ?: "model.gguf")
    }

    val pickModelLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        val fileName = resolveDisplayName(uri)
        LocalAIEngine.persistModelUri(appContext, uri, fileName)
        scope.launch {
            val st = LocalAIEngine.status.value
            if (st.nCtx != AGENT_CTX || st.nBatch != AGENT_BATCH || st.nThreads != AGENT_THREADS) {
                LocalAIEngine.updateRuntimeConfig(
                    appContext, nCtx = AGENT_CTX, nThreads = AGENT_THREADS, nBatch = AGENT_BATCH
                )
            }
            appendLog("A copiar e a carregar o modelo: $fileName…")
            val loaded = LocalAIEngine.ensureModelLoaded(appContext)
            appendLog(
                if (loaded) "Modelo pronto na memória interna: $fileName"
                else "Falha ao carregar o modelo: ${LocalAIEngine.status.value.detail}"
            )
        }
    }

    LaunchedEffect(appContext) {
        runCatching { LocalAIEngine.initializeFromPreferences(appContext) }
            .onFailure { appendLog("Erro ao inicializar preferências do modelo: ${it.message}") }
        refreshCheckpointState()
    }

    LaunchedEffect(running) { view.keepScreenOn = running }

    LaunchedEffect(log.value.size) {
        if (log.value.isNotEmpty()) listState.animateScrollToItem(log.value.size - 1)
    }

    DisposableEffect(Unit) {
        onDispose {
            job?.cancel()
            runCatching { LocalAIEngine.cancelGeneration() }
        }
    }

    fun startCatalogCrawl(restartFromBeginning: Boolean) {
        if (running) return
        running = true
        activeMode = "Varredura PS4 (Formiguinha)"
        log.value = emptyList()
        job = scope.launch {
            try {
                crawler.crawlAll(
                    restartFromBeginning = restartFromBeginning,
                    skipAlreadyCataloged = skipAlreadyCataloged
                )
            } catch (e: CancellationException) {
                appendLog("Varredura Formiguinha cancelada pelo usuário.")
                throw e
            } catch (e: Exception) {
                appendLog("Erro na varredura Formiguinha: ${e.message ?: "falha inesperada"}")
            } finally {
                refreshCheckpointState()
                running = false
                activeMode = ""
                job = null
            }
        }
    }

    fun startSingleGameWithAi() {
        val task = goal.trim()
        if (task.isEmpty() || running) return
        running = true
        activeMode = "Busca com IA: $task"
        log.value = emptyList()
        job = scope.launch {
            try {
                appendLog("A carregar/validar o modelo GGUF na memória…")
                val modelReady = LocalAIEngine.ensureModelLoaded(appContext)
                if (!modelReady) {
                    appendLog("Modelo não carregado: ${LocalAIEngine.status.value.detail}")
                    return@launch
                }

                Allowlist.seed("$task ${DEFAULT_AGENT_HOSTS.joinToString(" ")}")
                val activeModelName = LocalAIEngine.status.value.displayName
                val format = chatFormatForModel(activeModelName)
                val llm = LocalAgentLlm(appContext, maxTokens = AGENT_MAX_TOKENS, temperature = 0.05f)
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
                        WebActionRecorder.buildAdaptiveModelHint(appContext, maxSteps = 6)
                    }.getOrDefault("")
                    val stageGoal = FormiguinhaPlanner.buildStageGoal(
                        task = stageTask,
                        catalogManager = catalogManager,
                        maxCatalogItems = 6,
                        recipeModelHint = recipeHint
                    )
                    val startUrl = discoveredSourceUrl ?: FormiguinhaPlanner.buildSearchUrl(task)
                    appendLog("=== Etapa Formiguinha: ${stage.label} ===")

                    var stageSucceeded = false
                    loop.run(stageGoal, startUrl = startUrl)
                        .catch { e ->
                            if (e is CancellationException) throw e
                            appendLog("Erro no agente: ${e.message ?: "falha"}")
                        }
                        .collect { event ->
                            when (event) {
                                is AgentEvent.TurnStarted -> appendLog("Turno ${event.n + 1} [${stage.label}]")
                                is AgentEvent.Thought -> appendLog("Pensamento: ${event.text}")
                                is AgentEvent.ActionStarted -> appendLog("Ação: ${event.description}")
                                is AgentEvent.Observation -> {
                                    val prefix = if (event.ok) "OK" else "Aviso"
                                    appendLog("$prefix: ${event.preview}")
                                }
                                is AgentEvent.Final -> {
                                    stageSucceeded = true
                                    completedAnyStage = true
                                    appendLog("Etapa concluída: ${event.summary}")
                                }
                                is AgentEvent.Stopped -> {
                                    if (event.reason == StopReason.DONE) {
                                        stageSucceeded = true
                                        completedAnyStage = true
                                    }
                                    appendLog("Parado: ${event.reason.name}")
                                }
                                is AgentEvent.Failed -> appendLog("Falha: ${event.message}")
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
                    appendLog("Execução encerrada sem concluir etapas.")
                }
            } catch (e: CancellationException) {
                appendLog("Execução cancelada.")
                throw e
            } catch (e: Exception) {
                appendLog("Erro inesperado: ${e.message ?: "falha ao iniciar agente"}")
            } finally {
                running = false
                activeMode = ""
                job = null
            }
        }
    }

    val textFieldColors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = TextWhite,
        unfocusedTextColor = TextWhite,
        focusedBorderColor = RedAccent,
        unfocusedBorderColor = TextMuted,
        focusedLabelColor = RedAccent,
        unfocusedLabelColor = TextMuted,
        cursorColor = RedAccent
    )

    Box(modifier = modifier.fillMaxSize()) {
        AndroidView(
            factory = { ctx ->
                FrameLayout(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    setBackgroundColor(Color.BLACK)
                    isFocusable = false
                    isFocusableInTouchMode = false
                    hiddenWebHost = this
                }
            },
            onRelease = { container ->
                if (hiddenWebHost === container) {
                    hiddenWebHost = null
                }
                container.removeAllViews()
            },
            modifier = Modifier.fillMaxSize()
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(PureBlack)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(text = "Formiguinha & Agente HTTP", color = TextWhite, fontSize = 18.sp)

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = CardBlack)
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Varredura Autônoma PS4 (sem LLM · HTTP + WebView oculto)",
                        color = TextWhite,
                        fontSize = 14.sp
                    )
                    val p = crawlProgress
                    if (p != null) {
                        Text(
                            text = "Pág. ${p.pageNumber} | Jogo ${p.postIndexOnPage}/${p.totalPostsOnPage}: ${p.currentGameTitle.ifBlank { "-" }}\n" +
                                "Etapa: ${p.currentStageLabel.ifBlank { "-" }} | PKGs=${p.capturedPkgs} | Pulados=${p.skippedItems} | Falhas=${p.failedItems}",
                            color = TextMuted,
                            fontSize = 12.sp
                        )
                    } else if (hasCheckpoint) {
                        Text(
                            text = "Ponto salvo para retomar: $checkpointLabel",
                            color = TextMuted,
                            fontSize = 12.sp
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = skipAlreadyCataloged,
                            onCheckedChange = { skipAlreadyCataloged = it },
                            enabled = !running
                        )
                        Text(
                            text = "Pular itens já catalogados com receita salva",
                            color = TextWhite,
                            fontSize = 12.sp
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (running) {
                            OutlinedButton(
                                onClick = {
                                    job?.cancel()
                                    LocalAIEngine.cancelGeneration()
                                    running = false
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Parar (${activeMode.ifBlank { "em execução" }})", color = TextWhite, fontSize = 12.sp)
                            }
                        } else {
                            Button(
                                onClick = { startCatalogCrawl(restartFromBeginning = false) },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    text = if (hasCheckpoint) "Continuar Formiguinha" else "Varrer PS4 (Formiguinha)",
                                    color = TextWhite,
                                    fontSize = 12.sp
                                )
                            }
                            if (hasCheckpoint) {
                                OutlinedButton(
                                    onClick = { startCatalogCrawl(restartFromBeginning = true) },
                                    modifier = Modifier.weight(0.75f)
                                ) {
                                    Text("Reiniciar Pág. 1", color = TextWhite, fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = CardBlack)
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Busca Individual com IA · Modelo: ${modelStatus.displayName.ifBlank { "Nenhum selecionado" }}",
                        color = TextMuted,
                        fontSize = 12.sp
                    )
                    OutlinedTextField(
                        value = goal,
                        onValueChange = { goal = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        enabled = !running,
                        colors = textFieldColors,
                        label = { Text("Jogo específico (opcional)") },
                        placeholder = { Text("Ex.: God of War Ragnarök", color = TextMuted) }
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = autoChainStages,
                            onCheckedChange = { autoChainStages = it },
                            enabled = !running
                        )
                        Text(
                            text = "Encadear Base / Update / DLC automaticamente",
                            color = TextWhite,
                            fontSize = 12.sp
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { pickModelLauncher.launch(arrayOf("*/*")) },
                            enabled = !running,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Selecionar .gguf", color = TextWhite, fontSize = 12.sp)
                        }
                        Button(
                            onClick = { startSingleGameWithAi() },
                            enabled = !running && goal.isNotBlank(),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Buscar Jogo (IA)", color = TextWhite, fontSize = 12.sp)
                        }
                    }
                }
            }

            val currentAsk = ask
            if (currentAsk != null) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = CardBlack)
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(text = currentAsk.message, color = TextWhite)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { currentAsk.answer.complete(true) }) {
                                Text(currentAsk.positiveLabel.ifBlank { "Confirmar" }, color = TextWhite)
                            }
                            OutlinedButton(onClick = { currentAsk.answer.complete(false) }) {
                                Text("Cancelar", color = TextWhite)
                            }
                        }
                    }
                }
            }

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                items(log.value) { line ->
                    Text(text = line, color = TextWhite, fontSize = 12.sp)
                }
            }
        }
    }
}
