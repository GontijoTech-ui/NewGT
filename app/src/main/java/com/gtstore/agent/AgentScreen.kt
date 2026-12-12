package com.gtstore.agent

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.gtstore.AgentPreferences
import com.gtstore.AgentScheduler
import com.gtstore.AppLogger
import com.gtstore.BorderDark
import com.gtstore.CardBlack
import com.gtstore.GTStoreScreenHeader
import com.gtstore.GreenLed
import com.gtstore.PureBlack
import com.gtstore.RedAccent
import com.gtstore.RedLed
import com.gtstore.TextMuted
import com.gtstore.TextWhite
import com.gtstore.gtStoreTextFieldColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun AgentScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val view = LocalView.current
    val coroutineScope = rememberCoroutineScope()
    val uiState by FormiguinhaRunManager.state.collectAsState()
    val liveLogs by AppLogger.liveLines.collectAsState()

    var skipAlreadyCataloged by remember { mutableStateOf(true) }
    var customStartUrl by remember { mutableStateOf("") }
    var autoUpdateEnabled by remember { mutableStateOf(AgentPreferences.isEnabled(context)) }
    var updateInfo by remember { mutableStateOf(AgentPreferences.lastSummary(context)) }
    var isAuditRunning by remember { mutableStateOf(false) }

    val pageScrollState = rememberScrollState()
    val listState = rememberLazyListState()
    val isNearBottom by remember {
        derivedStateOf {
            val total = listState.layoutInfo.totalItemsCount
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            total == 0 || lastVisible >= total - 3
        }
    }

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

    LaunchedEffect(context) {
        FormiguinhaRunManager.ensureInitialized(context)
    }

    LaunchedEffect(autoUpdateEnabled, liveLogs.size) {
        while (isActive) {
            autoUpdateEnabled = AgentPreferences.isEnabled(context)
            val savedSummary = AgentPreferences.lastSummary(context)
            val workState = withContext(Dispatchers.IO) {
                runCatching {
                    WorkManager.getInstance(context)
                        .getWorkInfosForUniqueWork(AgentScheduler.UNIQUE_WORK_NAME)
                        .get()
                        .firstOrNull()
                        ?.state
                }.getOrNull()
            }
            isAuditRunning = workState == WorkInfo.State.RUNNING
            val lastCycleLine = liveLogs
                .lastOrNull { it.contains("[GTSTORE AI]") || it.contains("[CatalogLinkAuditWorker]") }
                ?.let { line ->
                    when {
                        line.contains("[GTSTORE AI]") -> line.substringAfter("[GTSTORE AI]").trim()
                        else -> line.substringAfter("[CatalogLinkAuditWorker]").trim()
                    }
                }
            updateInfo = when {
                workState == WorkInfo.State.RUNNING ->
                    lastCycleLine ?: "Executando revalidação de links em tempo real..."
                workState == WorkInfo.State.ENQUEUED || workState == WorkInfo.State.BLOCKED ->
                    "Aguardando conexão / fila para iniciar atualização de links..."
                !autoUpdateEnabled && savedSummary == "Ainda não executado" ->
                    "Toque em ATUALIZAR LINKS para revalidar os PKGs cadastrados."
                !autoUpdateEnabled ->
                    "$savedSummary · Ciclo automático desativado"
                lastCycleLine?.contains("Próxima verificação agendada") == true &&
                    savedSummary != "Ainda não executado" ->
                    "$savedSummary · Concluído (próxima em 10h)"
                savedSummary != "Ainda não executado" -> savedSummary
                else -> updateInfo
            }
            delay(1500L)
        }
    }

    LaunchedEffect(uiState.running, isAuditRunning) {
        view.keepScreenOn = uiState.running || isAuditRunning
    }

    LaunchedEffect(Unit) {
        if (liveLogs.isNotEmpty()) {
            listState.scrollToItem(liveLogs.size - 1)
        }
    }

    LaunchedEffect(liveLogs.size, liveLogs.lastOrNull()) {
        if (liveLogs.isNotEmpty() && isNearBottom) {
            listState.animateScrollToItem(liveLogs.size - 1)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(PureBlack),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 600.dp)
                .verticalScroll(pageScrollState)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            GTStoreScreenHeader(
                title = "AGENTE & ATUALIZAÇÕES",
                subtitle = "Revalidação periódica e varredura Formiguinha",
                onBack = onBack
            )

            // Cartão 1: Atualizador de Links (Ciclo 10h)
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = CardBlack),
                border = BorderStroke(1.dp, BorderDark),
                shape = RoundedCornerShape(10.dp)
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "ATUALIZADOR DE LINKS (CICLO 10H)",
                        color = TextWhite,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = updateInfo,
                        color = if (autoUpdateEnabled) GreenLed else TextMuted,
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            onClick = {
                                ensureNotificationPermission()
                                val refUrl = AgentPreferences.sourceUrl(context)
                                    .ifBlank { "https://superpsx.com" }
                                try {
                                    AgentScheduler.enable(context, refUrl)
                                    autoUpdateEnabled = true
                                    updateInfo = "Revalidando links cadastrados... Acompanhe pela notificação."
                                    Toast.makeText(
                                        context,
                                        "Atualização de links iniciada!",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                } catch (e: Exception) {
                                    Toast.makeText(
                                        context,
                                        e.message ?: "Não foi possível iniciar a atualização.",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("update_links_button"),
                            colors = ButtonDefaults.buttonColors(containerColor = RedAccent),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = "ATUALIZAR LINKS",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = TextWhite
                            )
                        }

                        if (autoUpdateEnabled) {
                            OutlinedButton(
                                onClick = {
                                    AgentScheduler.disable(context)
                                    autoUpdateEnabled = false
                                    Toast.makeText(
                                        context,
                                        "Ciclo automático de 10h desativado.",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                },
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("stop_cycle_button"),
                                border = BorderStroke(1.dp, RedLed),
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp)
                            ) {
                                Text(
                                    text = "PARAR CICLO",
                                    color = RedLed,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }
            }

            // Cartão 2: Varredura Autônoma PS4 (Formiguinha)
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = CardBlack),
                border = BorderStroke(1.dp, BorderDark),
                shape = RoundedCornerShape(10.dp)
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "FORMIGUINHA · VARREDURA PS4",
                        color = TextWhite,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Varredura em 2º plano · pastas PKG + bypass RAR/ZIP",
                        color = TextMuted,
                        fontSize = 12.sp
                    )

                    val p = uiState.progress
                    if (p != null) {
                        Text(
                            text = "Pág. ${p.pageNumber} | Jogo ${p.postIndexOnPage}/${p.totalPostsOnPage}: ${p.currentGameTitle.ifBlank { "-" }}\n" +
                                "Etapa: ${p.currentStageLabel.ifBlank { "-" }} | PKGs=${p.capturedPkgs} | Pulados=${p.skippedItems} | " +
                                "Falhas=${p.failedItems} (Reais=${p.realFailures}, Inev=${p.inevitableFailures}, Bloq=${p.temporaryBlockFailures})",
                            color = GreenLed,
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
                            text = "Rodando em segundo plano: você pode trocar de tela sem interromper.",
                            color = TextMuted,
                            fontSize = 11.sp
                        )
                    }

                    OutlinedTextField(
                        value = customStartUrl,
                        onValueChange = { customStartUrl = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("formiguinha_custom_url_input"),
                        enabled = !uiState.running,
                        singleLine = true,
                        colors = gtStoreTextFieldColors(),
                        label = {
                            Text(
                                text = "URL de varredura (opcional)",
                                fontSize = 12.sp
                            )
                        },
                        placeholder = {
                            Text(
                                text = "Vazio = padrão (${FormiguinhaCatalogCrawler.START_CATEGORY_URL})",
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        trailingIcon = {
                            if (customStartUrl.isNotBlank() && !uiState.running) {
                                IconButton(onClick = { customStartUrl = "" }) {
                                    Icon(
                                        imageVector = Icons.Default.Clear,
                                        contentDescription = "Limpar URL",
                                        tint = TextMuted
                                    )
                                }
                            }
                        }
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = skipAlreadyCataloged,
                            onCheckedChange = { skipAlreadyCataloged = it },
                            enabled = !uiState.running,
                            colors = CheckboxDefaults.colors(
                                checkedColor = RedAccent,
                                uncheckedColor = TextMuted,
                                checkmarkColor = TextWhite
                            )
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
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("stop_formiguinha_button"),
                                border = BorderStroke(1.dp, RedLed),
                                shape = RoundedCornerShape(8.dp)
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
                                    val manualUrl = customStartUrl.trim().ifBlank { null }
                                    FormiguinhaRunManager.startFormiguinhaCrawl(
                                        context = context,
                                        restartFromBeginning = false,
                                        skipAlreadyCataloged = skipAlreadyCataloged,
                                        customStartUrl = manualUrl
                                    )
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("start_formiguinha_button"),
                                colors = ButtonDefaults.buttonColors(containerColor = RedAccent),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text(
                                    text = when {
                                        customStartUrl.isNotBlank() -> "Iniciar pela URL"
                                        uiState.hasCheckpoint -> "Continuar Formiguinha"
                                        else -> "Varrer PS4 (Formiguinha)"
                                    },
                                    color = TextWhite,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            if (uiState.hasCheckpoint) {
                                OutlinedButton(
                                    onClick = {
                                        ensureNotificationPermission()
                                        FormiguinhaRunManager.startFormiguinhaCrawl(
                                            context = context,
                                            restartFromBeginning = true,
                                            skipAlreadyCataloged = skipAlreadyCataloged,
                                            customStartUrl = null
                                        )
                                    },
                                    modifier = Modifier
                                        .weight(0.75f)
                                        .height(48.dp)
                                        .testTag("restart_formiguinha_button"),
                                    border = BorderStroke(1.dp, BorderDark),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Text("Reiniciar Pág. 1", color = TextWhite, fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }

            // Console de logs ao vivo
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(340.dp),
                colors = CardDefaults.cardColors(containerColor = CardBlack),
                border = BorderStroke(1.dp, BorderDark),
                shape = RoundedCornerShape(10.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "LOG EM TEMPO REAL (${liveLogs.size})",
                            color = TextMuted,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.sp
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (!isNearBottom && liveLogs.isNotEmpty()) {
                                TextButton(
                                    onClick = {
                                        coroutineScope.launch {
                                            listState.animateScrollToItem(liveLogs.size - 1)
                                        }
                                    },
                                    modifier = Modifier.testTag("agent_log_scroll_bottom_button"),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Text(
                                        text = "↓ Fim",
                                        color = GreenLed,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                            if (liveLogs.isNotEmpty()) {
                                TextButton(
                                    onClick = { AppLogger.clearLog() },
                                    modifier = Modifier.testTag("agent_log_clear_button"),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Text(
                                        text = "Limpar",
                                        color = TextMuted,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }
                    }

                    if (liveLogs.isEmpty()) {
                        Text(
                            text = "Aguardando registros do agente ou atualizações...",
                            color = TextMuted,
                            fontSize = 12.sp
                        )
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("agent_live_log_list"),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            itemsIndexed(liveLogs) { _, line ->
                                val lineColor = when {
                                    line.contains("FALHA", ignoreCase = true) ||
                                        line.contains("Erro", ignoreCase = true) ||
                                        line.contains("indisponível", ignoreCase = true) -> RedLed
                                    line.contains("ATUALIZADO", ignoreCase = true) ||
                                        line.contains("sucesso", ignoreCase = true) ||
                                        line.contains("capturado", ignoreCase = true) ||
                                        line.contains("Concluído", ignoreCase = true) -> GreenLed
                                    else -> TextWhite
                                }
                                Text(
                                    text = line,
                                    color = lineColor,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}
