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
import com.gtstore.LocalModelState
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
                    val enrichedGoal = buildString {
                        append(baseStageGoal)
                        append("\n\n")
                        append(catalogSummary)
                        append("\n\nInstruções adicionais: priorize jogos PS4, updates e DLCs que não estejam listados acima. ")
                        append("Ao salvar uma receita com save_recipe, use sempre a URL da página do jogo em superpsx.com.")
                    }

                    Allowlist.seed(enrichedGoal)
                    log.add("── Etapa: ${currentStage.label} ($task) ──")
                    log.add("Sites permitidos: " + Allowlist.hosts().joinToString(", ").ifEmpty { "nenhum (cite um site no pedido)" })

                    var stopReason: StopReason? = null
                    var hadFailure = false

                    AgentLoop(LocalAgentLlm(appContext), controller).run(enrichedGoal)
                        .catch {
                            hadFailure = true
                            log.add("Erro: ${it.message}")
                        }
                        .collect { ev ->
                            when (ev) {
                                is AgentEvent.TurnStarted -> Unit
                                is AgentEvent.Thought -> log.add("💭 ${ev.text}")
                                is AgentEvent.ActionStarted -> log.add("▶ ${ev.description}")
                                is AgentEvent.Observation -> log.add((if (ev.ok) "✓ " else "✗ ") + ev.preview)
                                is AgentEvent.Final -> log.add("✅ ${ev.summary}")
                                is AgentEvent.Stopped -> {
                                    stopReason = ev.reason
                                    log.add("Fim da etapa (${currentStage?.label}): ${ev.reason}")
                                }
                                is AgentEvent.Failed -> {
                                    hadFailure = true
                                    log.add("Erro: ${ev.message}")
                                }
                            }
                        }

                    if (hadFailure || stopReason != StopReason.DONE) {
                        log.add("Ciclo interrompido na etapa ${currentStage.label} (motivo: ${stopReason ?: "falha"}). ")
                        break
                    }

                    completedAnyStage = true
                    currentStage = if (autoChainStages) currentStage.next() else null
                }

                if (completedAnyStage && currentStage == null) {
                    log.add("🏁 Ciclo formiguinha concluído para: $task")
                }
            } finally {
                running = false
            }
        }
    }

    Column(modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = goal,
            onValueChange = { goal = it },
            enabled = !running,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Título PS4 ou tarefa (cite o site)") },
            minLines = 2
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Checkbox(
                checked = autoChainStages,
                onCheckedChange = { autoChainStages = it },
                enabled = !running
            )
            Text("Encadear BASE → UPDATE → DLC automaticamente")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!running) {
                Button(onClick = { start() }, enabled = goal.isNotBlank()) { Text("Iniciar") }
                OutlinedButton(
                    onClick = {
                        pickModelLauncher.launch(
                            arrayOf("application/octet-stream", "application/x-gguf", "*/*")
                        )
                    }
                ) {
                    Text(
                        if (modelStatus.state == LocalModelState.NOT_SELECTED && modelStatus.uriString.isBlank()) {
                            "Escolher GGUF"
                        } else {
                            "Trocar GGUF"
                        }
                    )
                }
            } else {
                OutlinedButton(onClick = {
                    job?.cancel()
                    LocalAIEngine.cancelGeneration()
                }) { Text("Parar") }
            }
        }
        Text(modelStatus.detail)

        ask?.let { a ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(a.message)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { a.answer.complete(true) }) { Text(a.positiveLabel) }
                        OutlinedButton(onClick = { a.answer.complete(false) }) { Text("Negar") }
                    }
                }
            }
        }

        // Fica visível de propósito: acompanhas, resolves login/captcha e o Android não pausa o WebView.
        AndroidView(
            modifier = Modifier.fillMaxWidth().height(260.dp),
            factory = { ctx -> WebView(ctx).also { controller.attach(it) } },
            onRelease = { controller.detach(); it.destroy() }
        )

        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState) {
            items(log) { line -> Text(line, modifier = Modifier.padding(vertical = 2.dp)) }
        }
    }
}
