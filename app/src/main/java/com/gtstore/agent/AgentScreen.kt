package com.gtstore.agent

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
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

/** Configuração para S25+ (12 GB RAM) com GBNF ativo. */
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
    val modelStatus by LocalAIEngine.status.collectAsState()

    var goal by remember { mutableStateOf("") }
    var autoChainStages by remember { mutableStateOf(true) }
    var skipAlreadyCataloged by remember { mutableStateOf(true) }
    var running by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var ask by remember { mutableStateOf<AskState?>(null) }
    val log = remember { mutableStateOf(listOf<String>()) }
    val listState = rememberLazyListState()

    fun appendLog(line: String) {
        log.value = log.value + line
        runCatching { LocalAIEngine.writeLogToDownloads(appContext, "[Agent] $line") }
            .onFailure { runCatching { AppLogger.log("[Agent] $line") } }
    }

    val catalogManager = remember(appContext) { CatalogManager(appContext) }
    val crawler = remember(appContext, catalogManager) {
        FormiguinhaCatalogCrawler(appContext, catalogManager)
    }
    var hasSavedProgress by remember { mutableStateOf(crawler.getSavedNextPageUrl() != null) }

    val controller = remember(appContext, catalogManager) {
        HttpAgentBrowser(appContext, catalogManager) { message, positive ->
            val answer = CompletableDeferred<Boolean>()
            ask = AskState(message, positive, answer)
            try {
                answer.await()
            } finally {
                ask = null
            }
        }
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
    }

    LaunchedEffect(running) { view.keepScreenOn = running }
    LaunchedEffect(log.value.size) {
        if (log.value.isNotEmpty()) listState.animateScrollToItem(log.value.size - 1)
    }

    DisposableEffect(Unit) {
        onDispose {
            job?.cancel()
            runCatching { LocalAIEngine.cancelGeneration() }
            runCatching { controller.detach() }
        }
    }

    fun startFormiguinhaCatalog(resume: Boolean) {
        if (running) return
        job = scope.launch {
            running = true
            log.value = emptyList()
            try {
                crawler.run(
                    startUrl = FormiguinhaCatalogCrawler.DEFAULT_CATEGORY_URL,
                    resumeFromSaved = resume,
                    skipAlreadyCataloged = skipAlreadyCataloged
                ) { msg ->
                    appendLog(msg)
                }
            } catch (e: CancellationException) {
                appendLog("Varredura Formiguinha cancelada pelo usuário.")
                throw e
            } catch (e: Exception) {
                appendLog("Erro na varredura Formiguinha: ${e.message ?: "falha desconhecida"}")
            } finally {
                hasSavedProgress = crawler.getSavedNextPageUrl() != null
                running = false
                job = null
            }
        }
    }

    fun startSingleGameAi() {
        val task = goal.trim()
        if (task.isEmpty() || running) return
        job = scope.launch {
            running = true
            log.value = emptyList()
            try {
                Allowlist.seed(task)
                DEFAULT_AGENT_HOSTS.forEach { host -> Allowlist.allow(host) }
                appendLog("Allowlist ativa: ${Allowlist.hosts().joinToString(", ")}")

                val st = LocalAIEngine.status.value
                if (st.nCtx != AGENT_CTX || st.nBatch != AGENT_BATCH || st.nThreads != AGENT_THREADS) {
                    LocalAIEngine.updateRuntimeConfig(
                        appContext, nCtx = AGENT_CTX, nThreads = AGENT_THREADS, nBatch = AGENT_BATCH
                    )
                }

                appendLog("A carregar o modelo…")
                if (!LocalAIEngine.ensureModelLoaded(appContext)) {
                    appendLog("Modelo não carregou: ${LocalAIEngine.status.value.detail}")
                    return@launch
                }

                val selectedFormat = chatFormatForModel(LocalAIEngine.status.value.displayName)
                appendLog("Formato de chat: ${selectedFormat::class.simpleName}")

                var discoveredSourceUrl: String? = runCatching {
                    catalogManager.getAll().firstOrNull {
                        it.title.contains(task, ignoreCase = true) && it.sourceUrl.isNotBlank()
                    }?.sourceUrl
                }.getOrNull()

                var currentStage: FormiguinhaStage? = FormiguinhaStage.BASE
                var completedAnyStage = false

                while (currentStage != null) {
                    val stage = currentStage
                    val stageTask = FormiguinhaTask(
                        title = task,
                        sourceUrl = discoveredSourceUrl,
                        stage = stage
                    )
                    val recipeHint = WebActionRecorder.buildAdaptiveModelHint(appContext)
                    val fullGoal = FormiguinhaPlanner.buildStageGoal(
                        task = stageTask,
                        catalogManager = catalogManager,
                        recipeModelHint = recipeHint
                    )
                    val stageStartUrl = when {
                        !discoveredSourceUrl.isNullOrBlank() -> discoveredSourceUrl!!
                        task.startsWith("https://", ignoreCase = true) -> task
                        else -> FormiguinhaPlanner.buildSearchUrl(task)
                    }

                    val baseLlm = LocalAgentLlm(
                        context = appContext,
                        maxTokens = AGENT_MAX_TOKENS,
                        temperature = 0.1f
                    )
                    val llmBridge = object : AgentLlm {
                        override suspend fun next(prompt: String): String {
                            appendLog("A gerar resposta do LLM com GBNF (prompt=${prompt.length} chars, maxTokens=$AGENT_MAX_TOKENS)...")
                            val response = baseLlm.next(prompt)
                            appendLog("Resposta LLM recebida (${response.length} chars).")
                            return response
                        }

                        override fun stop() {
                            baseLlm.stop()
                        }
                    }

                    val loop = AgentLoop(
                        llm = llmBridge,
                        browser = controller,
                        format = selectedFormat
                    )

                    var stageSucceeded = false
                    loop.run(fullGoal, startUrl = stageStartUrl)
                        .catch { e ->
                            appendLog("Erro na execução: ${e.message ?: "falha desconhecida"}")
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

                    if (!controller.lastSavedSourceUrl.isNullOrBlank()) {
                        discoveredSourceUrl = controller.lastSavedSourceUrl
                    }

                    val baseFound = stage != FormiguinhaStage.BASE ||
                        controller.savedRecipesInRun > 0 ||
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

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(PureBlack)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(text = "Agente Web / Catálogo", color = TextWhite)
        Text(
            text = "Modelo IA: ${modelStatus.displayName.ifBlank { "Nenhum selecionado" }} " +
                "(ctx=${modelStatus.nCtx}, threads=${modelStatus.nThreads})",
            color = TextMuted
        )

        // Controles da Varredura Formiguinha (superpsx.com/category/ps4/)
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
                    Text("Parar", color = TextWhite)
                }
            } else {
                Button(
                    onClick = { startFormiguinhaCatalog(resume = hasSavedProgress) },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        if (hasSavedProgress) "Continuar Formiguinha" else "Varrer PS4 (Formiguinha)",
                        color = TextWhite
                    )
                }
                if (hasSavedProgress) {
                    OutlinedButton(
                        onClick = { startFormiguinhaCatalog(resume = false) }
                    ) {
                        Text("Reiniciar Pág. 1", color = TextWhite)
                    }
                }
            }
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
                text = "Pular itens já catalogados / com receita salva",
                color = TextWhite
            )
        }

        // Busca pontual com IA local (opcional)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = { pickModelLauncher.launch(arrayOf("*/*")) },
                enabled = !running,
                modifier = Modifier.weight(1f)
            ) {
                Text("Selecionar .gguf", color = TextWhite)
            }
            Button(
                onClick = { startSingleGameAi() },
                enabled = !running && goal.isNotBlank(),
                modifier = Modifier.weight(1f)
            ) {
                Text("Buscar Jogo (IA)", color = TextWhite)
            }
        }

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
                text = "Encadear etapas na busca IA (Base / Update / DLC)",
                color = TextWhite
            )
        }

        OutlinedTextField(
            value = goal,
            onValueChange = { goal = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            enabled = !running,
            colors = textFieldColors,
            label = { Text("Buscar jogo específico (opcional, usa IA)") },
            placeholder = { Text("Ex.: God of War Ragnarök", color = TextMuted) }
        )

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
                Text(text = line, color = TextWhite)
            }
        }
    }
}
