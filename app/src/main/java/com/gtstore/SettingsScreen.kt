package com.gtstore

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SettingsScreen(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("GTSTORE_SETTINGS", Context.MODE_PRIVATE) }
    val catalogManager = remember(context) { CatalogManager(context) }

    var exceptionsText by remember {
        mutableStateOf(prefs.getString("domain_exceptions", "") ?: "")
    }
    var message by remember { mutableStateOf("") }

    var executandoBackup by remember { mutableStateOf(false) }
    var restaurandoIcones by remember { mutableStateOf(false) }
    var statusIcones by remember { mutableStateOf("") }
    var statusBackup by remember { mutableStateOf("") }
    var detalheSyncBackup by remember { mutableStateOf("") }
    var bytesPreparadosBackup by remember { mutableStateOf(0L) }
    var totalEstimadoBackup by remember { mutableStateOf(0L) }
    var sincronizandoFirebase by remember { mutableStateOf(false) }

    fun verificarPermissaoArmazenamento(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
    }

    fun abrirDefinicoesPermissao() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:${context.packageName}")
                }
                context.startActivity(intent)
            } catch (_: Exception) {
                val intent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                context.startActivity(intent)
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(PureBlack),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 600.dp)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                GTStoreScreenHeader(
                    title = "CONFIGURAÇÕES",
                    subtitle = "Domínios, backup ZIP e logs do sistema",
                    onBack = onBack
                )
            }

            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = CardBlack),
                    border = BorderStroke(1.dp, BorderDark),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = "EXCEÇÕES DE DOMÍNIO",
                            color = TextWhite,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold
                        )

                        Text(
                            text = "Insira os domínios permitidos durante a captura de link (separados por vírgula ou linha). Se o site redirecionar para um destes, a navegação não será bloqueada.",
                            color = TextMuted,
                            fontSize = 13.sp
                        )

                        OutlinedTextField(
                            value = exceptionsText,
                            onValueChange = {
                                exceptionsText = it
                                message = ""
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("domain_exceptions_input"),
                            singleLine = false,
                            minLines = 4,
                            maxLines = 8,
                            colors = gtStoreTextFieldColors(),
                            placeholder = {
                                Text("exemplo: mediafire.com, mega.nz, 1fichier.com")
                            }
                        )

                        Button(
                            onClick = {
                                prefs.edit().putString("domain_exceptions", exceptionsText.trim()).apply()
                                message = "Exceções salvas com sucesso!"
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(50.dp)
                                .testTag("save_settings_button"),
                            colors = ButtonDefaults.buttonColors(containerColor = RedAccent),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = "SALVAR CONFIGURAÇÃO",
                                fontWeight = FontWeight.Bold,
                                fontSize = 15.sp
                            )
                        }

                        if (message.isNotBlank()) {
                            Text(
                                text = message,
                                color = GreenLed,
                                fontSize = 13.sp
                            )
                        }
                    }
                }
            }

            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = CardBlack),
                    border = BorderStroke(1.dp, BorderDark),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "BACKUP DO CATÁLOGO",
                            color = TextWhite,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold
                        )

                        Text(
                            text = "Exporte jogos, capas e receitas do Formiguinha num único arquivo ZIP para Download/logs/gtstore_complete_backup.zip.",
                            color = TextMuted,
                            fontSize = 12.sp
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    if (!verificarPermissaoArmazenamento()) {
                                        Toast.makeText(context, "Conceda permissão de armazenamento primeiro!", Toast.LENGTH_LONG).show()
                                        abrirDefinicoesPermissao()
                                        return@Button
                                    }
                                    executandoBackup = true
                                    scope.launch {
                                        val res = withContext(Dispatchers.IO) {
                                            catalogManager.exportCatalogZipBackup()
                                        }
                                        executandoBackup = false
                                        Toast.makeText(context, res, Toast.LENGTH_LONG).show()
                                    }
                                },
                                enabled = !executandoBackup && !restaurandoIcones,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("export_zip_button"),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E88E5)),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text("EXPORTAR ZIP", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }

                            Button(
                                onClick = {
                                    if (!verificarPermissaoArmazenamento()) {
                                        Toast.makeText(context, "Conceda permissão de armazenamento primeiro!", Toast.LENGTH_LONG).show()
                                        abrirDefinicoesPermissao()
                                        return@Button
                                    }
                                    executandoBackup = true
                                    sincronizandoFirebase = false
                                    bytesPreparadosBackup = 0L
                                    totalEstimadoBackup = 0L
                                    detalheSyncBackup = ""
                                    statusBackup = "Restaurando backup..."
                                    scope.launch {
                                        val restoreMessage = withContext(Dispatchers.IO) {
                                            catalogManager.importCatalogZipBackup()
                                        }

                                        if (!restoreMessage.startsWith("Sucesso!")) {
                                            executandoBackup = false
                                            statusBackup = "✕ $restoreMessage"
                                            Toast.makeText(context, statusBackup, Toast.LENGTH_LONG).show()
                                            return@launch
                                        }

                                        // Exibe a confirmação local antes de iniciar qualquer operação na nuvem.
                                        statusBackup = "✓ Backup restaurado com sucesso. $restoreMessage"
                                        delay(900)

                                        sincronizandoFirebase = true
                                        detalheSyncBackup = "Preparando catálogo para sincronização..."
                                        val synced = withContext(Dispatchers.IO) {
                                            OrderManager.syncCatalogToFirebase(
                                                catalogManager.getAll(),
                                                catalogManager
                                            ) { fase, preparados, total ->
                                                scope.launch {
                                                    bytesPreparadosBackup = preparados
                                                    totalEstimadoBackup = total
                                                    detalheSyncBackup = when (fase) {
                                                        "PREPARANDO" -> "Preparando dados: ${formatBytes(preparados)} organizados..."
                                                        "ENVIANDO" -> "Enviando pacote único ao Firebase. Tamanho estimado: ${formatBytes(total)}. Aguardando confirmação..."
                                                        "CONCLUIDO" -> "Firebase confirmou o recebimento de ${formatBytes(total)}."
                                                        else -> fase
                                                    }
                                                }
                                            }
                                        }

                                        sincronizandoFirebase = false
                                        executandoBackup = false
                                        statusBackup = if (synced) {
                                            "✓ Restauração concluída e sincronização confirmada pelo Firebase."
                                        } else {
                                            "⚠ Restauração local concluída, mas o Firebase não confirmou a sincronização. Tente novamente."
                                        }
                                        if (!synced) {
                                            detalheSyncBackup = "O envio não foi confirmado. Os dados locais restaurados foram mantidos."
                                        }
                                        Toast.makeText(context, statusBackup, Toast.LENGTH_LONG).show()
                                    }
                                },
                                enabled = !executandoBackup && !restaurandoIcones,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("restore_zip_button"),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2E7D32)),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text(if (executandoBackup) "..." else "RESTAURAR ZIP", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }

                        if (statusBackup.isNotBlank()) {
                            Text(
                                text = statusBackup,
                                color = when {
                                    statusBackup.startsWith("✓") -> GreenLed
                                    statusBackup.startsWith("⚠") -> Color(0xFFFFB74D)
                                    statusBackup.startsWith("✕") -> RedAccent
                                    else -> Color(0xFF64B5F6)
                                },
                                fontSize = 12.sp
                            )
                        }

                        if (detalheSyncBackup.isNotBlank()) {
                            if (sincronizandoFirebase) {
                                LinearProgressIndicator(
                                    modifier = Modifier.fillMaxWidth(),
                                    color = Color(0xFF64B5F6),
                                    trackColor = BorderDark
                                )
                            }
                            Text(
                                text = detalheSyncBackup,
                                color = if (sincronizandoFirebase) Color(0xFF64B5F6) else TextMuted,
                                fontSize = 11.sp
                            )
                            if (totalEstimadoBackup > 0L) {
                                Text(
                                    text = "Dados preparados: ${formatBytes(bytesPreparadosBackup)} / ${formatBytes(totalEstimadoBackup)}",
                                    color = TextMuted,
                                    fontSize = 11.sp
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(4.dp))

                        Button(
                            onClick = {
                                if (!restaurandoIcones) {
                                    restaurandoIcones = true
                                    statusIcones = "A verificar capas em falta..."
                                    scope.launch {
                                        val total = catalogManager.restaurarIconesFaltantes { atual, totalItens, nome ->
                                            statusIcones = "Recuperando ($atual/$totalItens): $nome"
                                        }
                                        restaurandoIcones = false
                                        statusIcones = "Concluído! $total capas recuperadas."
                                        Toast.makeText(context, statusIcones, Toast.LENGTH_LONG).show()
                                    }
                                }
                            },
                            enabled = !executandoBackup && !restaurandoIcones,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("restore_icons_button"),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E3A8A)),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = if (restaurandoIcones) "A RECUPERAR..." else "RECUPERAR ÍCONES (PKG)",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = TextWhite
                            )
                        }

                        if (statusIcones.isNotBlank()) {
                            Text(
                                text = statusIcones,
                                color = if (restaurandoIcones) Color(0xFF64B5F6) else GreenLed,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = CardBlack),
                    border = BorderStroke(1.dp, BorderDark),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "LOGS DO SISTEMA",
                            color = TextWhite,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold
                        )

                        Text(
                            text = "Arquivo: ${AppLogger.getLogPath()}",
                            color = TextMuted,
                            fontSize = 11.sp
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    val text = AppLogger.getLogContent()
                                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    clipboard.setPrimaryClip(ClipData.newPlainText("GTStore Log", text))
                                    Toast.makeText(context, "Log copiado!", Toast.LENGTH_SHORT).show()
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF222222)),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text("COPIAR LOG", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }

                            Button(
                                onClick = {
                                    val text = AppLogger.getLogContent()
                                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_TEXT, text)
                                    }
                                    context.startActivity(Intent.createChooser(sendIntent, "Enviar Log"))
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = RedAccent),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text("COMPARTILHAR", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }

                        Button(
                            onClick = {
                                AppLogger.clearLog()
                                Toast.makeText(context, "Log limpo!", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF141414)),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text("LIMPAR ARQUIVO DE LOG", color = TextMuted, fontSize = 11.sp)
                        }
                    }
                }
            }

            item {
                Button(
                    onClick = onBack,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF141414)),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text("VOLTAR", color = TextWhite, fontWeight = FontWeight.Bold)
                }
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }
}


private fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(java.util.Locale.getDefault(), "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(java.util.Locale.getDefault(), "%.2f MB", mb)
    return String.format(java.util.Locale.getDefault(), "%.2f GB", mb / 1024.0)
}
