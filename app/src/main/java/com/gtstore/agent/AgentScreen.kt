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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

@Composable
fun AgentScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val view = LocalView.current

    val uiState by FormiguinhaRunManager.state.collectAsState()

    var skipAlreadyCataloged by remember { mutableStateOf(true) }
    var autoUpdateEnabled by remember { mutableStateOf(AgentPreferences.isEnabled(context)) }
    var updateInfo by remember { mutableStateOf(AgentPreferences.lastSummary(context)) }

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

    LaunchedEffect(context) {
        FormiguinhaRunManager.ensureInitialized(context)
    }

    LaunchedEffect(autoUpdateEnabled) {
        while (isActive) {
            autoUpdateEnabled = AgentPreferences.isEnabled(context)
            val savedSummary = AgentPreferences.lastSummary(context)
            val lastCycleLine = withContext(Dispatchers.IO) {
                AppLogger.getLogContent()
                    .lineSequence()
                    .lastOrNull { it.contains("[GTSTORE AI]") }
                    ?.substringAfter("[GTSTORE AI]")
                    ?.trim()
            }

            updateInfo = when {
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
            delay(2000L)
        }
    }

    LaunchedEffect(uiState.running) { view.keepScreenOn = uiState.running }

    LaunchedEffect(uiState.log.size) {
        if (uiState.log.isNotEmpty()) listState.animateScrollToItem(uiState.log.size - 1)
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
                                "Etapa: ${p.currentStageLabel.ifBlank { "-" }} | PKGs=${p.capturedPkgs} | Pulados=${p.skippedItems} | Falhas=${p.failedItems}",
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
                                    FormiguinhaRunManager.startFormiguinhaCrawl(
                                        context = context,
                                        restartFromBeginning = false,
                                        skipAlreadyCataloged = skipAlreadyCataloged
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
                                    text = if (uiState.hasCheckpoint) "Continuar Formiguinha" else "Varrer PS4 (Formiguinha)",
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
                                            skipAlreadyCataloged = skipAlreadyCataloged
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
                    .weight(1f),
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
                    Text(
                        text = "LOG EM TEMPO REAL",
                        color = TextMuted,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp
                    )

                    if (uiState.log.isEmpty()) {
                        Text(
                            text = "Nenhuma execução ativa no momento.",
                            color = TextMuted,
                            fontSize = 12.sp
                        )
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            items(uiState.log) { line ->
                                Text(text = line, color = TextWhite, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}
