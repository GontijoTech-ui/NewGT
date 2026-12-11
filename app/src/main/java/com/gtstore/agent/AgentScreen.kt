package com.gtstore.agent

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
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
import androidx.core.content.ContextCompat
import com.gtstore.CardBlack
import com.gtstore.LocalAIEngine
import com.gtstore.PureBlack
import com.gtstore.RedAccent
import com.gtstore.TextMuted
import com.gtstore.TextWhite
import kotlinx.coroutines.launch

private const val AGENT_CTX = 4096
private const val AGENT_BATCH = 512
private const val AGENT_THREADS = 4

@Composable
fun AgentScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val scope = rememberCoroutineScope()
    val view = LocalView.current

    val modelStatus by LocalAIEngine.status.collectAsState()
    val uiState by FormiguinhaRunManager.state.collectAsState()

    var goal by remember { mutableStateOf("") }
    var autoChainStages by remember { mutableStateOf(true) }
    var skipAlreadyCataloged by remember { mutableStateOf(true) }

    val listState = rememberLazyListState()

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { /* Permissão concedida ou negada */ }

    fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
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
            FormiguinhaRunManager.appendLog(appContext, "A copiar e a carregar o modelo: $fileName…")
            val loaded = LocalAIEngine.ensureModelLoaded(appContext)
            FormiguinhaRunManager.appendLog(
                appContext,
                if (loaded) "Modelo pronto na memória interna: $fileName"
                else "Falha ao carregar o modelo: ${LocalAIEngine.status.value.detail}"
            )
        }
    }

    LaunchedEffect(context) {
        FormiguinhaRunManager.ensureInitialized(context)
        runCatching { LocalAIEngine.initializeFromPreferences(appContext) }
            .onFailure { FormiguinhaRunManager.appendLog(appContext, "Erro ao inicializar preferências do modelo: ${it.message}") }
    }

    LaunchedEffect(uiState.running) { view.keepScreenOn = uiState.running }

    LaunchedEffect(uiState.log.size) {
        if (uiState.log.isNotEmpty()) listState.animateScrollToItem(uiState.log.size - 1)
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
                    text = "Varredura Autônoma PS4 (2º plano · pastas PKG + bypass RAR/ZIP)",
                    color = TextWhite,
                    fontSize = 14.sp
                )

                val p = uiState.progress
                if (p != null) {
                    Text(
                        text = "Pág. ${p.pageNumber} | Jogo ${p.postIndexOnPage}/${p.totalPostsOnPage}: ${p.currentGameTitle.ifBlank { "-" }}\n" +
                            "Etapa: ${p.currentStageLabel.ifBlank { "-" }} | PKGs=${p.capturedPkgs} | Pulados=${p.skippedItems} | Falhas=${p.failedItems}",
                        color = TextMuted,
                        fontSize = 12.sp
                    )
                } else if (uiState.hasCheckpoint) {
                    Text(
                        text = "Ponto salvo para retomar: ${uiState.checkpointLabel}",
                        color = TextMuted,
                        fontSize = 12.sp
                    )
                }

                if (uiState.running) {
                    Text(
                        text = "Rodando em segundo plano: você pode trocar de tela no app sem interromper.",
                        color = TextMuted,
                        fontSize = 11.sp
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = skipAlreadyCataloged,
                        onCheckedChange = { skipAlreadyCataloged = it },
                        enabled = !uiState.running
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
                    if (uiState.running) {
                        OutlinedButton(
                            onClick = { FormiguinhaRunManager.stop(appContext) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                "Parar (${uiState.activeMode.ifBlank { "em execução" }})",
                                color = TextWhite,
                                fontSize = 12.sp
                            )
                        }
                    } else {
                        Button(
                            onClick = {
                                ensureNotificationPermission()
                                FormiguinhaRunManager.startFormiguinhaCrawl(
                                    context = context,
                                    restartFromBeginning = false,
                                    skipAlreadyCataloged = skipAlreadyCataloged
                                )
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                text = if (uiState.hasCheckpoint) "Continuar Formiguinha" else "Varrer PS4 (Formiguinha)",
                                color = TextWhite,
                                fontSize = 12.sp
                            )
                        }
                        if (uiState.hasCheckpoint) {
                            OutlinedButton(
                                onClick = {
                                    ensureNotificationPermission()
                                    FormiguinhaRunManager.startFormiguinhaCrawl(
                                        context = context,
                                        restartFromBeginning = true,
                                        skipAlreadyCataloged = skipAlreadyCataloged
                                    )
                                },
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
                    enabled = !uiState.running,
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
                        enabled = !uiState.running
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
                        enabled = !uiState.running,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Selecionar .gguf", color = TextWhite, fontSize = 12.sp)
                    }
                    Button(
                        onClick = {
                            ensureNotificationPermission()
                            FormiguinhaRunManager.startSingleGameWithAi(
                                context = context,
                                rawGoal = goal,
                                autoChainStages = autoChainStages
                            )
                        },
                        enabled = !uiState.running && goal.isNotBlank(),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Buscar Jogo (IA)", color = TextWhite, fontSize = 12.sp)
                    }
                }
            }
        }

        val currentAsk = uiState.ask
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
            items(uiState.log) { line ->
                Text(text = line, color = TextWhite, fontSize = 12.sp)
            }
        }
    }
}
