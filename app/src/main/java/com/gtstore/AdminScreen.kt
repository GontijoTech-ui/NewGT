package com.gtstore

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class AdminTab {
    ORDERS,
    LICENSES
}

private enum class LicenseFilter(val label: String) {
    ALL("Todas"),
    FREE("Livres"),
    BOUND("Vinculadas"),
    REVOKED("Revogadas")
}

@Composable
fun AdminScreen(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val catalogManager = remember(context) { CatalogManager(context) }

    val tamperDetected = remember { AdminSecurityStore.isDebugTamperDetected(context) }
    if (tamperDetected) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(PureBlack)
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 420.dp),
                colors = CardDefaults.cardColors(containerColor = CardBlack),
                border = BorderStroke(1.dp, RedLed),
                shape = RoundedCornerShape(12.dp)
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        imageVector = Icons.Default.Lock,
                        contentDescription = "Acesso Admin bloqueado por segurança",
                        tint = RedLed,
                        modifier = Modifier.size(32.dp)
                    )
                    Text(
                        text = "ACESSO BLOQUEADO",
                        color = RedLed,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Depuração não autorizada detectada em build de produção.",
                        color = TextMuted,
                        fontSize = 12.sp
                    )
                    OutlinedButton(
                        onClick = onBack,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        border = BorderStroke(1.dp, BorderDark),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("VOLTAR", color = TextWhite)
                    }
                }
            }
        }
        return
    }

    val hasPinConfigured = remember { AdminSecurityStore.hasAdminPin(context) }
    var isUnlocked by remember { mutableStateOf(!hasPinConfigured) }
    var pinInput by remember { mutableStateOf("") }
    var pinError by remember { mutableStateOf("") }

    if (!isUnlocked) {
        AdminPinGate(
            pinInput = pinInput,
            pinError = pinError,
            onPinChange = {
                pinInput = it
                pinError = ""
            },
            onUnlock = {
                if (AdminSecurityStore.verifyAdminPin(context, pinInput)) {
                    isUnlocked = true
                    pinInput = ""
                    pinError = ""
                } else {
                    pinError = "PIN incorreto."
                }
            },
            onBack = onBack
        )
        return
    }

    var activeTab by remember { mutableStateOf(AdminTab.ORDERS) }
    var pendingOrders by remember { mutableStateOf(OrderManager.listPendingOrders()) }

    var workerConfigured by remember { mutableStateOf(AdminSecurityStore.isWorkerConfigured(context)) }
    var showCredentialsDialog by remember { mutableStateOf(false) }

    var licenses by remember { mutableStateOf<List<LicenseRecord>>(emptyList()) }
    var licensesLoading by remember { mutableStateOf(false) }
    var licensesStatusMsg by remember { mutableStateOf("") }
    var licenseSearch by remember { mutableStateOf("") }
    var licenseFilter by remember { mutableStateOf(LicenseFilter.ALL) }

    var customerNameInput by remember { mutableStateOf("") }
    var whatsappInput by remember { mutableStateOf("") }
    var orderIdInput by remember { mutableStateOf("") }
    var creatingLicense by remember { mutableStateOf(false) }
    var lastCreatedLicense by remember { mutableStateOf<LicenseRecord?>(null) }

    var confirmResetLicense by remember { mutableStateOf<LicenseRecord?>(null) }
    var confirmRevokeLicense by remember { mutableStateOf<LicenseRecord?>(null) }
    var busyLicenseKey by remember { mutableStateOf<String?>(null) }

    fun refreshLicenses() {
        if (!AdminSecurityStore.isWorkerConfigured(context)) {
            workerConfigured = false
            licensesStatusMsg = "Configure a URL do Worker e a X-Admin-Key para gerenciar licenças."
            return
        }
        workerConfigured = true
        licensesLoading = true
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                WorkerAdminClient.listLicenses(context)
            }
            licensesLoading = false
            if (res.success) {
                licenses = res.licenses
                licensesStatusMsg = res.message
            } else {
                licensesStatusMsg = res.message
            }
        }
    }

    DisposableEffect(Unit) {
        val listener = {
            pendingOrders = OrderManager.listPendingOrders()
        }
        OrderManager.addListener(listener)
        pendingOrders = OrderManager.listPendingOrders()

        onDispose {
            OrderManager.removeListener(listener)
        }
    }

    LaunchedEffect(Unit) {
        while (isActive) {
            val freshList = OrderManager.listPendingOrders()
            if (freshList.size != pendingOrders.size || freshList != pendingOrders) {
                pendingOrders = freshList
            }
            delay(1000)
        }
    }

    LaunchedEffect(activeTab, workerConfigured) {
        if (activeTab == AdminTab.LICENSES && workerConfigured) {
            refreshLicenses()
        }
    }

    if (showCredentialsDialog) {
        WorkerCredentialsDialog(
            context = context,
            onDismiss = { showCredentialsDialog = false },
            onSaved = {
                showCredentialsDialog = false
                workerConfigured = AdminSecurityStore.isWorkerConfigured(context)
                if (workerConfigured && activeTab == AdminTab.LICENSES) {
                    refreshLicenses()
                }
            }
        )
    }

    confirmResetLicense?.let { target ->
        AlertDialog(
            onDismissRequest = { confirmResetLicense = null },
            containerColor = CardBlack,
            title = { Text("Resetar Dispositivo?", color = TextWhite, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "Desvincular o dispositivo atual (${target.deviceId.ifBlank { "N/D" }}) e a chave de hardware (Keystore) da licença ${target.key}? O cliente poderá ativar em um novo celular.",
                    color = TextMuted,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val key = target.key
                    confirmResetLicense = null
                    busyLicenseKey = key
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            WorkerAdminClient.resetLicenseDevice(context, key)
                        }
                        busyLicenseKey = null
                        Toast.makeText(context, res.message, Toast.LENGTH_LONG).show()
                        if (res.success) refreshLicenses()
                    }
                }) {
                    Text("RESETAR", color = Color(0xFF60A5FA), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmResetLicense = null }) {
                    Text("Cancelar", color = TextMuted)
                }
            }
        )
    }

    confirmRevokeLicense?.let { target ->
        val nextActive = !target.active
        AlertDialog(
            onDismissRequest = { confirmRevokeLicense = null },
            containerColor = CardBlack,
            title = {
                Text(
                    if (nextActive) "Reativar Licença?" else "Revogar Licença?",
                    color = TextWhite,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    if (nextActive) {
                        "Definir active = true novamente para a chave ${target.key}?"
                    } else {
                        "Definir active = false para a chave ${target.key}? O aplicativo cliente perderá o acesso imediatamente."
                    },
                    color = TextMuted,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val key = target.key
                    confirmRevokeLicense = null
                    busyLicenseKey = key
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            WorkerAdminClient.setLicenseActive(context, key, nextActive)
                        }
                        busyLicenseKey = null
                        Toast.makeText(context, res.message, Toast.LENGTH_LONG).show()
                        if (res.success) refreshLicenses()
                    }
                }) {
                    Text(
                        if (nextActive) "REATIVAR" else "REVOGAR",
                        color = if (nextActive) GreenLed else RedAccent,
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmRevokeLicense = null }) {
                    Text("Cancelar", color = TextMuted)
                }
            }
        )
    }

    val filteredLicenses = remember(licenses, licenseSearch, licenseFilter) {
        val q = licenseSearch.trim().lowercase()
        licenses.filter { item ->
            val isBound = item.deviceId.isNotBlank() || item.hardwareBound
            val matchesFilter = when (licenseFilter) {
                LicenseFilter.ALL -> true
                LicenseFilter.FREE -> item.active && !isBound
                LicenseFilter.BOUND -> item.active && isBound
                LicenseFilter.REVOKED -> !item.active
            }
            val matchesQuery = if (q.isBlank()) {
                true
            } else {
                item.key.lowercase().contains(q) ||
                    item.customerName.lowercase().contains(q) ||
                    item.whatsapp.lowercase().contains(q) ||
                    item.orderId.lowercase().contains(q) ||
                    item.note.lowercase().contains(q) ||
                    item.deviceId.lowercase().contains(q)
            }
            matchesFilter && matchesQuery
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
                    title = "ADMIN — GTSTORE",
                    subtitle = "Pedidos PS4, Licenças & Worker",
                    onBack = onBack
                )
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AdminTabButton(
                        text = "PEDIDOS PS4",
                        badge = if (pendingOrders.isNotEmpty()) pendingOrders.size.toString() else null,
                        selected = activeTab == AdminTab.ORDERS,
                        onClick = { activeTab = AdminTab.ORDERS },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("admin_tab_orders")
                    )

                    AdminTabButton(
                        text = "LICENÇAS",
                        badge = if (licenses.isNotEmpty()) licenses.size.toString() else null,
                        selected = activeTab == AdminTab.LICENSES,
                        onClick = { activeTab = AdminTab.LICENSES },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("admin_tab_licenses")
                    )
                }
            }

            if (activeTab == AdminTab.ORDERS) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = CardBlack),
                        border = BorderStroke(1.dp, BorderDark),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .clip(CircleShape)
                                        .background(if (pendingOrders.isNotEmpty()) GreenLed else RedLed)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = if (pendingOrders.isNotEmpty()) "PEDIDOS PENDENTES" else "NENHUMA SOLICITAÇÃO",
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (pendingOrders.isNotEmpty()) GreenLed else TextMuted
                                )
                            }

                            Text(
                                text = "Carrinhos aguardando liberação: ${pendingOrders.size}",
                                color = TextWhite,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold
                            )

                            Text(
                                text = "Ao aprovar, o cliente recebe a liberação imediata no navegador.",
                                color = TextMuted,
                                fontSize = 12.sp
                            )
                        }
                    }
                }

                if (pendingOrders.isEmpty()) {
                    item {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = CardBlack),
                            border = BorderStroke(1.dp, BorderDark),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text(
                                text = "Aguardando solicitações de liberação vindas da loja...",
                                modifier = Modifier.padding(20.dp),
                                color = TextMuted,
                                fontSize = 15.sp
                            )
                        }
                    }
                } else {
                    items(
                        items = pendingOrders,
                        key = { it.id }
                    ) { order ->
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = CardBlack),
                            border = BorderStroke(1.dp, Color(0xFF1E293B)),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "PEDIDO #${order.id.takeLast(8).uppercase()}",
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = TextWhite
                                        )
                                        Text(
                                            text = "${order.items.size} jogo(s) solicitado(s)",
                                            fontSize = 11.sp,
                                            color = TextMuted
                                        )
                                    }

                                    Surface(
                                        color = Color(0xFF0F172A),
                                        shape = RoundedCornerShape(6.dp),
                                        border = BorderStroke(1.dp, Color(0xFF1E3A8A))
                                    ) {
                                        Text(
                                            text = "PS4: ${if (order.targetPs4Ip.isNotBlank()) order.targetPs4Ip else "N/D"}",
                                            color = Color(0xFF60A5FA),
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                        )
                                    }
                                }

                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(Color(0xFF111111), RoundedCornerShape(6.dp))
                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    order.items.forEachIndexed { idx, itemKey ->
                                        val catalogItem = catalogManager.getByIndex(itemKey.toIntOrNull() ?: -1)
                                            ?: catalogManager.getByContentId(itemKey)
                                        val itemTitle = catalogItem?.title ?: itemKey

                                        Text(
                                            text = "${idx + 1}. $itemTitle",
                                            color = Color(0xFFE2E8F0),
                                            fontSize = 12.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Button(
                                        onClick = {
                                            OrderManager.updateStatus(order.id, OrderStatus.APPROVED)
                                            pendingOrders = OrderManager.listPendingOrders()
                                            Toast.makeText(context, "Pedido #${order.id} APROVADO!", Toast.LENGTH_SHORT).show()
                                        },
                                        modifier = Modifier
                                            .weight(1.1f)
                                            .height(48.dp),
                                        colors = ButtonDefaults.buttonColors(containerColor = GreenLed),
                                        shape = RoundedCornerShape(6.dp),
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                                    ) {
                                        Text(
                                            text = "APROVAR",
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 11.sp,
                                            color = Color.Black
                                        )
                                    }

                                    Button(
                                        onClick = {
                                            OrderManager.updateStatus(order.id, OrderStatus.REJECTED)
                                            pendingOrders = OrderManager.listPendingOrders()
                                            Toast.makeText(context, "Pedido #${order.id} RECUSADO.", Toast.LENGTH_SHORT).show()
                                        },
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(48.dp),
                                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF262626)),
                                        shape = RoundedCornerShape(6.dp),
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                                    ) {
                                        Text(
                                            text = "RECUSAR",
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 11.sp,
                                            color = TextWhite
                                        )
                                    }

                                    Button(
                                        onClick = {
                                            val gamesFormatted = order.items.mapIndexed { idx, key ->
                                                val catalogItem = catalogManager.getByIndex(key.toIntOrNull() ?: -1)
                                                    ?: catalogManager.getByContentId(key)
                                                "${idx + 1}. ${catalogItem?.title ?: key}"
                                            }.joinToString("\n")

                                            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                                type = "text/plain"
                                                putExtra(
                                                    Intent.EXTRA_TEXT,
                                                    "Olá! O seu pedido *#${order.id}* foi liberado!\n\n*Jogos Liberados:*\n$gamesFormatted\n\n⚠️ Já pode concluir a instalação na sua consola."
                                                )
                                            }
                                            context.startActivity(
                                                Intent.createChooser(sendIntent, "Notificar Cliente")
                                            )
                                        },
                                        modifier = Modifier
                                            .weight(1.1f)
                                            .height(48.dp),
                                        colors = ButtonDefaults.buttonColors(containerColor = RedAccent),
                                        shape = RoundedCornerShape(6.dp),
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                                    ) {
                                        Text(
                                            text = "WHATSAPP",
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 10.sp,
                                            color = TextWhite
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                // ======================================================
                // ABA DE LICENÇAS (WORKER CLOUDFLARE + X-ADMIN-KEY)
                // ======================================================
                item {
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
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(
                                        modifier = Modifier
                                            .size(10.dp)
                                            .clip(CircleShape)
                                            .background(if (workerConfigured) GreenLed else RedLed)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = if (workerConfigured) "WORKER AUTENTICADO" else "WORKER NÃO CONFIGURADO",
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (workerConfigured) GreenLed else RedLed
                                    )
                                }

                                Icon(
                                    imageVector = Icons.Default.Lock,
                                    contentDescription = "Armazenado em EncryptedSharedPreferences",
                                    tint = TextMuted,
                                    modifier = Modifier.size(16.dp)
                                )
                            }

                            if (workerConfigured) {
                                Text(
                                    text = "Endpoint: ${AdminSecurityStore.getWorkerBaseUrl(context)}",
                                    color = TextMuted,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "X-Admin-Key (Keystore): ${AdminSecurityStore.maskKey(AdminSecurityStore.getAdminApiKey(context))}",
                                    color = Color(0xFF94A3B8),
                                    fontSize = 11.sp
                                )
                            } else {
                                Text(
                                    text = "Configure a URL do Worker e a X-Admin-Key (armazenada com EncryptedSharedPreferences).",
                                    color = TextMuted,
                                    fontSize = 12.sp
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedButton(
                                    onClick = { showCredentialsDialog = true },
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("configure_worker_button"),
                                    border = BorderStroke(1.dp, BorderDark),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Text(
                                        text = if (workerConfigured) "EDITAR CHAVES" else "CONFIGURAR WORKER",
                                        color = TextWhite,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }

                                Button(
                                    onClick = { refreshLicenses() },
                                    enabled = !licensesLoading && workerConfigured,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("refresh_licenses_button"),
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E293B)),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Refresh,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = TextWhite
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = if (licensesLoading) "CARREGANDO..." else "ATUALIZAR",
                                        color = TextWhite,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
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
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "GERAR NOVA LICENÇA",
                                color = TextWhite,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold
                            )

                            OutlinedTextField(
                                value = customerNameInput,
                                onValueChange = { customerNameInput = it },
                                label = { Text("Nome do cliente", fontSize = 12.sp) },
                                placeholder = { Text("Ex.: João Silva", fontSize = 12.sp) },
                                singleLine = true,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("license_customer_name_input"),
                                colors = gtStoreTextFieldColors()
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = whatsappInput,
                                    onValueChange = { whatsappInput = it },
                                    label = { Text("WhatsApp", fontSize = 12.sp) },
                                    placeholder = { Text("55319...", fontSize = 12.sp) },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("license_whatsapp_input"),
                                    colors = gtStoreTextFieldColors()
                                )

                                OutlinedTextField(
                                    value = orderIdInput,
                                    onValueChange = { orderIdInput = it },
                                    label = { Text("Pedido / Obs.", fontSize = 12.sp) },
                                    placeholder = { Text("#1042", fontSize = 12.sp) },
                                    singleLine = true,
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("license_order_input"),
                                    colors = gtStoreTextFieldColors()
                                )
                            }

                            Button(
                                onClick = {
                                    if (!workerConfigured) {
                                        showCredentialsDialog = true
                                        return@Button
                                    }
                                    if (customerNameInput.isBlank() && whatsappInput.isBlank() && orderIdInput.isBlank()) {
                                        Toast.makeText(
                                            context,
                                            "Informe ao menos nome, WhatsApp ou número do pedido.",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                        return@Button
                                    }
                                    creatingLicense = true
                                    scope.launch {
                                        val res = withContext(Dispatchers.IO) {
                                            WorkerAdminClient.createLicense(
                                                context = context,
                                                customerName = customerNameInput,
                                                whatsapp = whatsappInput,
                                                orderId = orderIdInput
                                            )
                                        }
                                        creatingLicense = false
                                        Toast.makeText(context, res.message, Toast.LENGTH_LONG).show()
                                        if (res.success) {
                                            lastCreatedLicense = res.license
                                            customerNameInput = ""
                                            whatsappInput = ""
                                            orderIdInput = ""
                                            refreshLicenses()
                                        }
                                    }
                                },
                                enabled = !creatingLicense,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("generate_license_button"),
                                colors = ButtonDefaults.buttonColors(containerColor = RedAccent),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text(
                                    text = if (creatingLicense) "GERANDO..." else "GERAR CHAVE ÚNICA",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    color = TextWhite
                                )
                            }

                            lastCreatedLicense?.let { created ->
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(Color(0xFF0F291A), RoundedCornerShape(8.dp))
                                        .padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = "CHAVE GERADA COM SUCESSO",
                                        color = GreenLed,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = created.key,
                                        color = TextWhite,
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.ExtraBold,
                                        fontFamily = FontFamily.Monospace
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Button(
                                            onClick = {
                                                copyToClipboard(context, "Chave GTSTORE", created.key)
                                                Toast.makeText(context, "Chave copiada!", Toast.LENGTH_SHORT).show()
                                            },
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(48.dp),
                                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E293B)),
                                            shape = RoundedCornerShape(6.dp)
                                        ) {
                                            Text("COPIAR CHAVE", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                        }

                                        Button(
                                            onClick = {
                                                shareLicenseViaWhatsApp(context, created)
                                            },
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(48.dp),
                                            colors = ButtonDefaults.buttonColors(containerColor = GreenLed),
                                            shape = RoundedCornerShape(6.dp)
                                        ) {
                                            Text("WHATSAPP", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.Black)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                item {
                    OutlinedTextField(
                        value = licenseSearch,
                        onValueChange = { licenseSearch = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("license_search_input"),
                        placeholder = { Text("Buscar chave, cliente, WhatsApp ou deviceId...", fontSize = 12.sp) },
                        leadingIcon = {
                            Icon(imageVector = Icons.Default.Search, contentDescription = null, tint = TextMuted)
                        },
                        trailingIcon = {
                            if (licenseSearch.isNotBlank()) {
                                IconButton(onClick = { licenseSearch = "" }) {
                                    Icon(imageVector = Icons.Default.Clear, contentDescription = "Limpar busca", tint = TextMuted)
                                }
                            }
                        },
                        singleLine = true,
                        colors = gtStoreTextFieldColors()
                    )
                }

                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        LicenseFilter.entries.forEach { filter ->
                            val selected = licenseFilter == filter
                            Button(
                                onClick = { licenseFilter = filter },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (selected) RedAccent else Color(0xFF161616)
                                ),
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                            ) {
                                Text(
                                    text = filter.label,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = TextWhite,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                if (licensesStatusMsg.isNotBlank()) {
                    item {
                        Text(
                            text = licensesStatusMsg,
                            color = if (licensesStatusMsg.startsWith("Erro") || licensesStatusMsg.startsWith("Falha")) {
                                RedLed
                            } else {
                                TextMuted
                            },
                            fontSize = 12.sp
                        )
                    }
                }

                if (filteredLicenses.isEmpty()) {
                    item {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = CardBlack),
                            border = BorderStroke(1.dp, BorderDark),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text(
                                text = when {
                                    !workerConfigured -> "Configure o Worker e a X-Admin-Key para listar e gerenciar licenças."
                                    licensesLoading -> "Consultando licenças no Worker..."
                                    licenses.isEmpty() -> "Nenhuma licença cadastrada ainda."
                                    else -> "Nenhuma licença encontrada para o filtro atual."
                                },
                                modifier = Modifier.padding(20.dp),
                                color = TextMuted,
                                fontSize = 14.sp
                            )
                        }
                    }
                } else {
                    items(
                        items = filteredLicenses,
                        key = { it.key }
                    ) { license ->
                        LicenseItemCard(
                            license = license,
                            busy = busyLicenseKey == license.key,
                            onCopyKey = {
                                copyToClipboard(context, "Chave GTSTORE", license.key)
                                Toast.makeText(context, "Chave copiada!", Toast.LENGTH_SHORT).show()
                            },
                            onWhatsApp = { shareLicenseViaWhatsApp(context, license) },
                            onResetDevice = { confirmResetLicense = license },
                            onToggleRevoke = { confirmRevokeLicense = license }
                        )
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
                    Text("VOLTAR", color = TextWhite)
                }
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun AdminTabButton(
    text: String,
    badge: String?,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Button(
        onClick = onClick,
        modifier = modifier.height(48.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (selected) RedAccent else Color(0xFF161616),
            contentColor = TextWhite
        ),
        shape = RoundedCornerShape(8.dp),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
    ) {
        Text(
            text = text,
            fontSize = 12.sp,
            fontWeight = FontWeight.ExtraBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (!badge.isNullOrBlank()) {
            Spacer(modifier = Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .background(Color(0x44000000), RoundedCornerShape(6.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                Text(
                    text = badge,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextWhite
                )
            }
        }
    }
}

@Composable
private fun LicenseItemCard(
    license: LicenseRecord,
    busy: Boolean,
    onCopyKey: () -> Unit,
    onWhatsApp: () -> Unit,
    onResetDevice: () -> Unit,
    onToggleRevoke: () -> Unit
) {
    val badgeBg = when {
        !license.active -> Color(0xFF3F1215)
        license.deviceId.isNotBlank() -> Color(0xFF0F172A)
        else -> Color(0xFF0F291A)
    }
    val badgeBorder = when {
        !license.active -> RedLed
        license.deviceId.isNotBlank() -> Color(0xFF1E3A8A)
        else -> GreenLed
    }
    val badgeText = when {
        !license.active -> RedLed
        license.deviceId.isNotBlank() -> Color(0xFF60A5FA)
        else -> GreenLed
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = CardBlack),
        border = BorderStroke(1.dp, if (license.active) BorderDark else Color(0xFF451A1A)),
        shape = RoundedCornerShape(10.dp)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = license.key,
                        color = TextWhite,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.ExtraBold,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val clientLabel = listOfNotNull(
                        license.customerName.takeIf { it.isNotBlank() },
                        license.whatsapp.takeIf { it.isNotBlank() },
                        license.orderId.takeIf { it.isNotBlank() }?.let { "Pedido $it" }
                    ).joinToString(" • ").ifBlank { license.note.ifBlank { "Sem anotação" } }

                    Text(
                        text = clientLabel,
                        color = Color(0xFFE2E8F0),
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                Surface(
                    color = badgeBg,
                    shape = RoundedCornerShape(6.dp),
                    border = BorderStroke(1.dp, badgeBorder)
                ) {
                    Text(
                        text = license.statusLabel,
                        color = badgeText,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF111111), RoundedCornerShape(6.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (license.note.isNotBlank() && license.customerName.isNotBlank()) {
                    Text(
                        text = "Nota: ${license.note}",
                        color = TextMuted,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = "Device ID: ${license.deviceId.ifBlank { "Livre (nenhum dispositivo vinculado)" }}",
                    color = if (license.deviceId.isNotBlank()) Color(0xFF93C5FD) else TextMuted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (license.hardwareBound) {
                    Text(
                        text = "Hardware Keystore (ECDSA P-256) vinculado",
                        color = GreenLed,
                        fontSize = 11.sp
                    )
                }
                Text(
                    text = "Última atividade: ${license.formattedLastActivity}",
                    color = TextMuted,
                    fontSize = 11.sp
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Button(
                    onClick = onResetDevice,
                    enabled = !busy && (license.deviceId.isNotBlank() || license.hardwareBound),
                    modifier = Modifier
                        .weight(1.2f)
                        .height(48.dp)
                        .testTag("reset_device_${license.key}"),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF1E3A8A),
                        disabledContainerColor = Color(0xFF1A1A1A)
                    ),
                    shape = RoundedCornerShape(6.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                ) {
                    Text(
                        text = "RESETAR DEVICE",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = TextWhite,
                        maxLines = 1
                    )
                }

                Button(
                    onClick = onToggleRevoke,
                    enabled = !busy,
                    modifier = Modifier
                        .weight(1.1f)
                        .height(48.dp)
                        .testTag("revoke_license_${license.key}"),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (license.active) Color(0xFF7F1D1D) else GreenLed
                    ),
                    shape = RoundedCornerShape(6.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                ) {
                    Text(
                        text = if (license.active) "REVOGAR" else "REATIVAR",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (license.active) TextWhite else Color.Black,
                        maxLines = 1
                    )
                }

                Button(
                    onClick = onCopyKey,
                    enabled = !busy,
                    modifier = Modifier
                        .weight(0.8f)
                        .height(48.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF262626)),
                    shape = RoundedCornerShape(6.dp),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                ) {
                    Text(
                        text = "COPIAR",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = TextWhite,
                        maxLines = 1
                    )
                }

                Button(
                    onClick = onWhatsApp,
                    enabled = !busy,
                    modifier = Modifier
                        .weight(0.75f)
                        .height(48.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = RedAccent),
                    shape = RoundedCornerShape(6.dp),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                ) {
                    Text(
                        text = "ZAP",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = TextWhite,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun AdminPinGate(
    pinInput: String,
    pinError: String,
    onPinChange: (String) -> Unit,
    onUnlock: () -> Unit,
    onBack: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(PureBlack)
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 420.dp),
            colors = CardDefaults.cardColors(containerColor = CardBlack),
            border = BorderStroke(1.dp, BorderDark),
            shape = RoundedCornerShape(12.dp)
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    imageVector = Icons.Default.Lock,
                    contentDescription = "Admin protegido por PIN",
                    tint = RedAccent,
                    modifier = Modifier.size(32.dp)
                )
                Text(
                    text = "ADMIN PROTEGIDO",
                    color = TextWhite,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "Digite o PIN administrativo local para acessar pedidos e licenças.",
                    color = TextMuted,
                    fontSize = 12.sp
                )
                OutlinedTextField(
                    value = pinInput,
                    onValueChange = onPinChange,
                    label = { Text("PIN do Admin") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("admin_pin_unlock_input"),
                    colors = gtStoreTextFieldColors()
                )
                if (pinError.isNotBlank()) {
                    Text(text = pinError, color = RedLed, fontSize = 12.sp)
                }
                Button(
                    onClick = onUnlock,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("admin_pin_unlock_button"),
                    colors = ButtonDefaults.buttonColors(containerColor = RedAccent),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text("DESBLOQUEAR", fontWeight = FontWeight.Bold, color = TextWhite)
                }
                OutlinedButton(
                    onClick = onBack,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    border = BorderStroke(1.dp, BorderDark),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text("VOLTAR", color = TextMuted)
                }
            }
        }
    }
}

@Composable
private fun WorkerCredentialsDialog(
    context: Context,
    onDismiss: () -> Unit,
    onSaved: () -> Unit
) {
    var workerUrl by remember { mutableStateOf(AdminSecurityStore.getWorkerBaseUrl(context)) }
    var adminKey by remember { mutableStateOf(AdminSecurityStore.getAdminApiKey(context)) }
    var cfId by remember { mutableStateOf(AdminSecurityStore.getCfAccessClientId(context)) }
    var cfSecret by remember { mutableStateOf(AdminSecurityStore.getCfAccessClientSecret(context)) }
    var totpSecret by remember { mutableStateOf(AdminSecurityStore.getTotpSecret(context)) }
    var errorMsg by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CardBlack,
        title = {
            Text("Credenciais do Worker (Keystore)", color = TextWhite, fontWeight = FontWeight.Bold, fontSize = 16.sp)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "A X-Admin-Key é gravada apenas em EncryptedSharedPreferences.",
                    color = TextMuted,
                    fontSize = 11.sp
                )
                OutlinedTextField(
                    value = workerUrl,
                    onValueChange = {
                        workerUrl = it
                        errorMsg = ""
                    },
                    label = { Text("URL Base do Worker", fontSize = 12.sp) },
                    placeholder = { Text("https://api.gontijotech.com.br", fontSize = 11.sp) },
                    singleLine = true,
                    colors = gtStoreTextFieldColors()
                )
                OutlinedTextField(
                    value = adminKey,
                    onValueChange = {
                        adminKey = it
                        errorMsg = ""
                    },
                    label = { Text("X-Admin-Key", fontSize = 12.sp) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    colors = gtStoreTextFieldColors()
                )
                OutlinedTextField(
                    value = cfId,
                    onValueChange = { cfId = it },
                    label = { Text("CF-Access-Client-Id (opcional)", fontSize = 12.sp) },
                    singleLine = true,
                    colors = gtStoreTextFieldColors()
                )
                OutlinedTextField(
                    value = cfSecret,
                    onValueChange = { cfSecret = it },
                    label = { Text("CF-Access-Client-Secret (opcional)", fontSize = 12.sp) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    colors = gtStoreTextFieldColors()
                )
                OutlinedTextField(
                    value = totpSecret,
                    onValueChange = {
                        totpSecret = it
                        errorMsg = ""
                    },
                    label = { Text("Segredo 2FA TOTP Base32 (opcional)", fontSize = 12.sp) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    colors = gtStoreTextFieldColors()
                )
                if (errorMsg.isNotBlank()) {
                    Text(text = errorMsg, color = RedLed, fontSize = 11.sp)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val res = AdminSecurityStore.saveWorkerCredentials(
                    context = context,
                    workerBaseUrl = workerUrl,
                    adminApiKey = adminKey,
                    cfAccessClientId = cfId,
                    cfAccessClientSecret = cfSecret,
                    totpSecret = totpSecret
                )
                if (res.isSuccess) {
                    Toast.makeText(context, "Credenciais criptografadas salvas!", Toast.LENGTH_SHORT).show()
                    onSaved()
                } else {
                    errorMsg = res.exceptionOrNull()?.message ?: "Erro ao salvar."
                }
            }) {
                Text("SALVAR", color = GreenLed, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancelar", color = TextMuted)
            }
        }
    )
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
}

private fun shareLicenseViaWhatsApp(context: Context, license: LicenseRecord) {
    val msg = buildString {
        append("Olá")
        if (license.customerName.isNotBlank()) {
            append(", *${license.customerName}*")
        }
        append("! Sua chave de acesso *GTSTORE* está pronta:\n\n")
        append("🔑 *Chave:* `${license.key}`\n")
        if (license.orderId.isNotBlank()) {
            append("🧾 *Pedido:* ${license.orderId}\n")
        }
        append("\n⚠️ Essa chave é pessoal e vinculada a 1 dispositivo.")
    }
    val sendIntent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, msg)
    }
    context.startActivity(Intent.createChooser(sendIntent, "Enviar Chave ao Cliente"))
}
