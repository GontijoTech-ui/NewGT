package com.gtstore.agent

import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.WebView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.gtstore.CatalogManager
import com.gtstore.LocalAIEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

/** Valores que o agente precisa (ctx menor que 4096 não comporta a página + histórico). */
private const val AGENT_CTX = 4096
private const val AGENT_BATCH = 512
private const val AGENT_THREADS = 6 // ~80% dos núcleos de um aparelho de 8 núcleos

private class AskState(
    val message: String,
    val positiveLabel: String,
    val answer: CompletableDeferred<Boolean>
)

private fun buildCatalogSummaryForAgent(
    catalogManager: CatalogManager,
    maxItems: Int = 70
): String {
    val items = runCatching { catalogManager.getAll() }.getOrDefault(emptyList())
    if (items.isEmpty()) {
        return "Catálogo atual: vazio (nenhum jogo, update ou DLC cadastrado ainda)."
    }

    val preview = items.takeLast(maxItems).joinToString("\n") { item ->
        val src = item.sourceUrl.takeIf { it.isNotBlank() }?.let { " | origem: $it" }.orEmpty()
        "- [${item.type}] ${item.title} (${item.contentId}, v=${item.version.ifBlank { "-" }})$src"
    }

    val omitted = (items.size - maxItems).coerceAtLeast(0)
    val extraNote = if (omitted > 0) "\n(+$omitted itens anteriores omitidos por limite de contexto)" else ""

    return "Itens já existentes no catálogo (${items.size} no total) — evite duplicar ou cadastrar o que já consta aqui:\n$preview$extraNote"
}

@Composable
fun AgentScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val modelStatus by LocalAIEngine.status.collectAsState()

    var goal by remember { mutableStateOf("") }
    var autoChainStages by remember { mutableStateOf(true) }
    var running by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var ask by remember { mutableStateOf<AskState?>(null) }
    val log = remember { mutableStateListOf<String>() }
    val listState = rememberLazyListState()

    val catalogManager = remember(appContext) { CatalogManager(appContext) }

    val controller = remember(appContext) {
        BrowserController(appContext) { message, positive ->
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
            log.add("A copiar e a carregar o modelo: $fileName…")
            val loaded = LocalAIEngine.ensureModelLoaded(appContext)
            log.add(
                if (loaded) "Modelo pronto na memória interna: $fileName"
                else "Falha ao carregar o modelo: ${LocalAIEngine.status.value.detail}"
            )
        }
    }

    LaunchedEffect(appContext) {
        LocalAIEngine.initializeFromPreferences(appContext)
    }

    // Mantém o ecrã aceso enquanto o agente trabalha (o WebView pausa em segundo plano).
    LaunchedEffect(running) { view.keepScreenOn = running }
    LaunchedEffect(log.size) { if (log.isNotEmpty()) listState.animateScrollToItem(log.size - 1) }
    DisposableEffect(Unit) {
        onDispose {
            job?.cancel()
            LocalAIEngine.cancelGeneration()
        }
    }

    fun start() {
        val task = goal.trim()
        if (task.isEmpty() || running) return
        job = scope.launch {
            running = true
            log.clear()
            try {
                val st = LocalAIEngine.status.value
                if (st.nCtx < AGENT_CTX || st.nBatch < AGENT_BATCH || st.nThreads != AGENT_THREADS) {
                    LocalAIEngine.updateRuntimeConfig(
                        appContext, nCtx = AGENT_CTX, nThreads = AGENT_THREADS, nBatch = AGENT_BATCH
                    )
                }
                log.add("A carregar o modelo…")
                if (!LocalAIEngine.ensureModelLoaded(appContext)) {
                    log.add("Modelo não carregou: ${LocalAIEngine.status.value.detail}")
                    return@launch
                }

                var currentStage: FormiguinhaStage? = FormiguinhaStage.BASE
                var completedAnyStage = false

                while (currentStage != null) {
                    val stageTask = FormiguinhaTask(title = task, stage = currentStage)
                    val baseStageGoal = FormiguinhaPlanner.buildStageGoal(stageTask, catalogManager)
                    val catalogSummary = buildCatalogSummaryForAgent(catalogManager)
                    val fullGoal = "$baseStageGoal\n\n$catalogSummary"

                    val llmBridge = object : AgentLlm {
                        override suspend fun next(prompt: String): String {
                            return LocalAIEngine.generate(
                                context = appContext,
                                prompt = prompt,
                                maxTokens = 512,
                                temperature = 0.2f
                            )
                        }

                        override fun stop() {
                            LocalAIEngine.cancelGeneration()
                        }
                    }

                    val loop = AgentLoop(
                        llm = llmBridge,
                        browser = controller,
                        format = Phi4Format
                    )

                    var stageSucceeded = false
                    loop.run(fullGoal)
                        .catch { e ->
                            log.add("Erro na execução: ${e.message ?: "falha desconhecida"}")
                        }
                        .collect { event ->
                            when (event) {
                                is AgentEvent.TurnStarted -> {
                                    log.add("Turno ${event.n + 1} [${currentStage.label}]")
                                }
                                is AgentEvent.Thought -> {
                                    log.add("Pensamento: ${event.text}")
                                }
                                is AgentEvent.ActionStarted -> {
                                    log.add("Ação: ${event.description}")
                                }
                                is AgentEvent.Observation -> {
                                    val prefix = if (event.ok) "OK" else "Aviso"
                                    log.add("$prefix: ${event.preview}")
                                }
                                is AgentEvent.Final -> {
                                    stageSucceeded = true
                                    completedAnyStage = true
                                    log.add("Etapa concluída: ${event.summary}")
                                }
                                is AgentEvent.Stopped -> {
                                    if (event.reason == StopReason.DONE) {
                                        stageSucceeded = true
                                        completedAnyStage = true
                                    }
                                    log.add("Parado: ${event.reason.name}")
                                }
                                is AgentEvent.Failed -> {
                                    log.add("Falha: ${event.message}")
                                }
                            }
                        }

                    currentStage = if (autoChainStages && stageSucceeded) {
                        currentStage.next()
                    } else {
                        null
                    }
                }

                if (!completedAnyStage) {
                    log.add("Execução encerrada sem concluir etapas.")
                }
            } catch (e: CancellationException) {
                log.add("Execução cancelada.")
                throw e
            } catch (e: Exception) {
                log.add("Erro inesperado: ${e.message ?: "falha ao iniciar agente"}")
            } finally {
                running = false
                job = null
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(text = "Agente Web / Catálogo")

        Text(
            text = "Modelo: ${modelStatus.displayName.ifBlank { "Nenhum selecionado" }} " +
                "(ctx=${modelStatus.nCtx}, threads=${modelStatus.nThreads})"
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = { pickModelLauncher.launch(arrayOf("*/*")) },
                enabled = !running,
                modifier = Modifier.weight(1f)
            ) {
                Text("Selecionar .gguf")
            }

            if (running) {
                OutlinedButton(
                    onClick = {
                        job?.cancel()
                        LocalAIEngine.cancelGeneration()
                        running = false
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Parar")
                }
            } else {
                Button(
                    onClick = { start() },
                    enabled = goal.isNotBlank(),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Executar")
                }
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
            Text(text = "Encadear etapas automaticamente (Base / Update / DLC)")
        }

        OutlinedTextField(
            value = goal,
            onValueChange = { goal = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            enabled = !running,
            label = { Text("Objetivo / Jogo") },
            placeholder = { Text("Ex.: God of War Ragnarök") }
        )

        val currentAsk = ask
        if (currentAsk != null) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(text = currentAsk.message)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { currentAsk.answer.complete(true) }) {
                            Text(currentAsk.positiveLabel.ifBlank { "Confirmar" })
                        }
                        OutlinedButton(onClick = { currentAsk.answer.complete(false) }) {
                            Text("Cancelar")
                        }
                    }
                }
            }
        }

        AndroidView(
            factory = { ctx ->
                WebView(ctx).also { wv ->
                    controller.attach(wv)
                }
            },
            onRelease = {
                controller.detach()
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(220.dp)
        )

        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            items(log) { line ->
                Text(text = line)
            }
        }
    }
}
```[span_4](start_span)[span_4](end_span)[span_5](start_span)[span_5](end_span)[span_6](start_span)[span_6](end_span)[span_7](start_span)[span_7](end_span)

### O que foi reunido neste ficheiro
* **Configuração e carregamento do modelo:** inicializa o `LocalAIEngine`, permite escolher o ficheiro `.gguf` via SAF e ajusta `nCtx = 4096`, `nBatch = 512` e `nThreads = 6` antes de iniciar[span_8](start_span)[span_8](end_span)[span_9](start_span)[span_9](end_span).
* **Ciclo de etapas e `AgentLoop`:** encadeia `FormiguinhaStage` usando `FormiguinhaPlanner.buildStageGoal(...)`, o resumo actual do `CatalogManager` e o `AgentLoop` com `Phi4Format`[span_10](start_span)[span_10](end_span)[span_11](start_span)[span_11](end_span)[span_12](start_span)[span_12](end_span).
* **Interface Compose:** inclui botões de **Selecionar .gguf**, **Executar** / **Parar**, caixa de encadeamento automático, campo de objetivo, diálogo de confirmação (`AskState`), `WebView` ligado via `controller.attach` / `controller.detach` e lista de logs[span_13](start_span)[span_13](end_span)[span_14](start_span)[span_14](end_span)[span_15](start_span)[span_15](end_span).

Se quiser que eu gere também algum dos outros ficheiros completos (como `MainActivity.kt` com a rota `AGENTE`, `BrowserController.kt` ou `AgentProtocol.kt`), é só pedir.
