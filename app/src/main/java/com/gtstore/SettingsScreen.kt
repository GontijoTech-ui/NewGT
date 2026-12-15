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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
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

    var workerUrlInput by remember { mutableStateOf(AdminSecurityStore.getWorkerBaseUrl(context)) }
    var adminKeyInput by remember { mutableStateOf(AdminSecurityStore.getAdminApiKey(context)) }
    var cfAccessIdInput by remember { mutableStateOf(AdminSecurityStore.getCfAccessClientId(context)) }
    var cfAccessSecretInput by remember { mutableStateOf(AdminSecurityStore.getCfAccessClientSecret(context)) }
    var totpSecretInput by remember { mutableStateOf(AdminSecurityStore.getTotpSecret(context)) }
    var adminPinInput by remember { mutableStateOf("") }
    var showAdvancedSecurity by remember { mutableStateOf(false) }
    var workerStatus by remember { mutableStateOf("") }
    var workerBusy by remember { mutableStateOf(false) }

    var executandoBackup by remember { mutableStateOf(false) }
    var restaurandoIcones by remember { mutableStateOf(false) }
    var statusIcones by remember { mutableStateOf("") }
    var statusBackup by remember { mutableStateOf("") }
    var showClearConfirmStep1 by remember { mutableStateOf(false) }
    var showClearConfirmStep2 by remember { mutableStateOf(false) }
    val agentUiState by com.gtstore.agent.FormiguinhaRunManager.state.collectAsState()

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

    if (showClearConfirmStep1) {
        AlertDialog(
            onDismissRequest = { showClearConfirmStep1 = false },
            containerColor = CardBlack,
            title = {
                Text(
                    text = "Zerar catálogo para captação limpa?",
                    color = TextWhite,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    text = "Isso apagará TODOS os jogos cadastrados localmente, capas em cache, o ponto de retomada da Formiguinha e sincronizará o catálogo vazio com o Worker.\n\nRecomendamos usar 'EXPORTAR ZIP' antes de continuar.",
                    color = TextMuted,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirmStep1 = false
                        showClearConfirmStep2 = true
                    },
                    modifier = Modifier.testTag("clear_catalog_step1_confirm")
                ) {
                    Text("CONTINUAR", color = RedLed, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirmStep1 = false }) {
                    Text("Cancelar", color = TextMuted)
                }
            }
        )
    }

    if (showClearConfirmStep2) {
        AlertDialog(
            onDismissRequest = { showClearConfirmStep2 = false },
            containerColor = CardBlack,
            title = {
                Text(
                    text = "Confirmação final",
                    color = RedLed,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    text = "Tem certeza absoluta? O catálogo será zerado para uma nova varredura limpa (próximo índice #000001). Credenciais do Worker e exceções de domínio serão mantidas.",
                    color = TextMuted,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirmStep2 = false
                        executandoBackup = true
                        statusBackup = "Zerando catálogo local e checkpoint..."
                        scope.launch {
                            val resultMsg = withContext(Dispatchers.IO) {
                                catalogManager.clearCatalogForCleanRecrawl()
                                com.gtstore.agent.FormiguinhaRunManager.refreshCheckpoint(context)
                                if (AdminSecurityStore.isWorkerConfigured(context)) {
                                    val syncRes = WorkerAdminClient.publishCatalogAndPurge(
                                        context = context,
                                        items = emptyList(),
                                        catalogManager = catalogManager
                                    )
                                    if (syncRes.success) {
                                        "✓ Catálogo zerado localmente e limpo no Worker (${syncRes.message}). Pronto para captação limpa!"
                                    } else {
                                        "⚠ Catálogo local zerado, mas o Worker não confirmou limpeza: ${syncRes.message}"
                                    }
                                } else {
                                    "✓ Catálogo local e checkpoint zerados! Pronto para captação limpa."
                                }
                            }
                            executandoBackup = false
                            statusBackup = resultMsg
                            Toast.makeText(context, resultMsg, Toast.LENGTH_LONG).show()
                        }
                    },
                    modifier = Modifier.testTag("clear_catalog_step2_confirm")
                ) {
                    Text("ZERAR TUDO AGORA", color = RedLed, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirmStep2 = false }) {
                    Text("Cancelar", color = TextMuted)
                }
            }
        )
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
                    subtitle = "Worker, segurança Admin, backup ZIP e logs",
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
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "WORKER CLOUDFLARE & CHAVE ADMIN",
                            color = TextWhite,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold
                        )

                        Text(
                            text = "Publicação do catálogo (PUT /admin/catalog), purge automático (/admin/purge-catalog) e gestão de licenças. A X-Admin-Key é armazenada exclusivamente em EncryptedSharedPreferences.",
                            color = TextMuted,
                            fontSize = 12.sp
                        )

                        OutlinedTextField(
                            value = workerUrlInput,
                            onValueChange = {
                                workerUrlInput = it
                                workerStatus = ""
                            },
                            label = { Text("URL Base do Worker", fontSize = 12.sp) },
                            placeholder = { Text("https://api.gontijotech.com.br", fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("worker_url_input"),
                            colors = gtStoreTextFieldColors()
                        )

                        OutlinedTextField(
                            value = adminKeyInput,
                            onValueChange = {
                                adminKeyInput = it
                                workerStatus = ""
                            },
                            label = { Text("X-Admin-Key (Keystore)", fontSize = 12.sp) },
                            placeholder = { Text("Cole sua chave administrativa secreta", fontSize = 12.sp) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("worker_admin_key_input"),
                            colors = gtStoreTextFieldColors()
                        )

                        OutlinedButton(
                            onClick = { showAdvancedSecurity = !showAdvancedSecurity },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp),
                            border = BorderStroke(1.dp, BorderDark),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = if (showAdvancedSecurity) "OCULTAR CF ACCESS / 2FA / PIN" else "CLOUDFLARE ACCESS / 2FA / PIN (OPCIONAL)",
                                color = TextMuted,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }

                        if (showAdvancedSecurity) {
                            OutlinedTextField(
                                value = cfAccessIdInput,
                                onValueChange = { cfAccessIdInput = it },
                                label = { Text("CF-Access-Client-Id (opcional)", fontSize = 12.sp) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                                colors = gtStoreTextFieldColors()
                            )

                            OutlinedTextField(
                                value = cfAccessSecretInput,
                                onValueChange = { cfAccessSecretInput = it },
                                label = { Text("CF-Access-Client-Secret (opcional)", fontSize = 12.sp) },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(),
                                colors = gtStoreTextFieldColors()
                            )

                            OutlinedTextField(
                                value = totpSecretInput,
                                onValueChange = { totpSecretInput = it },
                                label = { Text("Segredo 2FA TOTP Base32 (envia X-Admin-2FA)", fontSize = 12.sp) },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(),
                                colors = gtStoreTextFieldColors()
                            )

                            OutlinedTextField(
                                value = adminPinInput,
                                onValueChange = { adminPinInput = it },
                                label = {
                                    Text(
                                        if (AdminSecurityStore.hasAdminPin(context)) {
                                            "Novo PIN Admin (deixe vazio p/ manter ou digite '0' p/ remover)"
                                        } else {
                                            "PIN Local do Admin (opcional)"
                                        },
                                        fontSize = 11.sp
                                    )
                                },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                modifier = Modifier.fillMaxWidth(),
                                colors = gtStoreTextFieldColors()
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    val saveRes = AdminSecurityStore.saveWorkerCredentials(
                                        context = context,
                                        workerBaseUrl = workerUrlInput,
                                        adminApiKey = adminKeyInput,
                                        cfAccessClientId = cfAccessIdInput,
                                        cfAccessClientSecret = cfAccessSecretInput,
                                        totpSecret = totpSecretInput
                                    )
                                    if (saveRes.isFailure) {
                                        workerStatus = "✕ " + (saveRes.exceptionOrNull()?.message ?: "Erro ao salvar.")
                                        return@Button
                                    }
                                    if (adminPinInput.trim() == "0") {
                                        AdminSecurityStore.setAdminPin(context, "")
                                        adminPinInput = ""
                                    } else if (adminPinInput.isNotBlank()) {
                                        AdminSecurityStore.setAdminPin(context, adminPinInput)
                                        adminPinInput = ""
                                    }
                                    workerUrlInput = AdminSecurityStore.getWorkerBaseUrl(context)
                                    workerStatus = "✓ Credenciais salvas com criptografia (Keystore)."
                                },
                                enabled = !workerBusy,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("save_worker_credentials_button"),
                                colors = ButtonDefaults.buttonColors(containerColor = RedAccent),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text("SALVAR CHAVES", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }

                            Button(
                                onClick = {
                                    workerBusy = true
                                    workerStatus = "Testando autenticação no Worker..."
                                    scope.launch {
                                        val res = withContext(Dispatchers.IO) {
                                            WorkerAdminClient.testAdminConnection(context)
                                        }
                                        workerBusy = false
                                        workerStatus = if (res.first) "✓ ${res.second}" else "✕ ${res.second}"
                                    }
                                },
                                enabled = !workerBusy,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("test_worker_connection_button"),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E293B)),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text("TESTAR CONEXÃO", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                        }

                        Button(
                            onClick = {
                                workerBusy = true
                                workerStatus = "Publicando catálogo e purgando cache..."
                                scope.launch {
                                    val res = withContext(Dispatchers.IO) {
                                        WorkerAdminClient.publishCatalogAndPurge(context, catalogManager.getAll(), catalogManager)
                                    }
                                    workerBusy = false
                                    workerStatus = (if (res.success) "✓ " else "✕ ") + res.message
                                }
                            },
                            enabled = !workerBusy,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("sync_worker_catalog_button"),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0F766E)),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text("SINCRONIZAR CATÁLOGO & PURGAR CACHE", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }

                        if (workerStatus.isNotBlank()) {
                            Text(
                                text = workerStatus,
                                color = when {
                                    workerStatus.startsWith("✓") -> GreenLed
                                    workerStatus.startsWith("✕") -> RedLed
                                    else -> Color(0xFF64B5F6)
                                },
                                fontSize = 12.sp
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
                            text = "Exporte jogos e capas num único arquivo ZIP para Download/logs/gtstore_complete_backup.zip.",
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
                                    statusBackup = "Restaurando backup..."
                                    scope.launch {
                                        statusBackup = "Restaurando backup e sincronizando com Worker..."
                                        val result = withContext(Dispatchers.IO) {
                                            val restoreMessage = catalogManager.importCatalogZipBackup()
                                            if (!restoreMessage.startsWith("Sucesso!")) {
                                                return@withContext restoreMessage to null
                                            }

                                            val syncRes = WorkerAdminClient.publishCatalogAndPurge(
                                                context,
                                                catalogManager.getAll(),
                                                catalogManager
                                            )
                                            restoreMessage to syncRes
                                        }

                                        executandoBackup = false
                                        val syncRes = result.second
                                        statusBackup = if (syncRes?.success == true) {
                                            "✓ ${result.first} ${syncRes.message}"
                                        } else if (result.first.startsWith("Sucesso!")) {
                                            "⚠ ${result.first} Restauração local concluída, mas o Worker não confirmou: ${syncRes?.message ?: ""}"
                                        } else {
                                            "✕ ${result.first}"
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

                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 4.dp),
                            color = BorderDark
                        )

                        OutlinedButton(
                            onClick = { showClearConfirmStep1 = true },
                            enabled = !executandoBackup && !restaurandoIcones && !workerBusy && !agentUiState.running,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("clear_catalog_button"),
                            border = BorderStroke(1.dp, RedLed),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = if (agentUiState.running) {
                                    "PARE A FORMIGUINHA P/ ZERAR CATÁLOGO"
                                } else {
                                    "ZERAR CATÁLOGO (CAPTAÇÃO LIMPA)"
                                },
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = RedLed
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
