package com.gtstore

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.gtstore.agent.AgentScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray

val PureBlack = Color(0xFF000000)
val CardBlack = Color(0xFF080808)
val BorderDark = Color(0xFF222222)
val RedAccent = Color(0xFFE50914)
val GreenLed = Color(0xFF35C759)
val RedLed = Color(0xFFFF3B30)
val TextWhite = Color(0xFFFFFFFF)
val TextMuted = Color(0xFFAAAAAA)

enum class GTStoreScreen {
    DASHBOARD,
    CATALOGO,
    CATALOGO_CADASTRADO,
    AGENTE,
    ADMIN,
    CONFIGURACOES
}

fun normalizeInputUrl(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isBlank()) return ""
    return if (!trimmed.startsWith("http://", ignoreCase = true) &&
        !trimmed.startsWith("https://", ignoreCase = true)
    ) {
        "https://$trimmed"
    } else {
        trimmed
    }
}

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableEdgeToEdge()

        AppLogger.init(this)
        OrderManager.startListening()

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val catManager = CatalogManager(applicationContext)
                val localItems = catManager.getAll()
                if (localItems.isNotEmpty()) {
                    OrderManager.syncCatalogToFirebase(localItems, catManager)
                }
            } catch (_: Exception) {}
        }

        setContent {
            val colorScheme = darkColorScheme(
                background = PureBlack,
                surface = PureBlack,
                primary = RedAccent,
                onPrimary = TextWhite,
                onBackground = TextWhite,
                onSurface = TextWhite
            )

            MaterialTheme(colorScheme = colorScheme) {
                Surface(
                    modifier = Modifier
                        .fillMaxSize()
                        .safeDrawingPadding(),
                    color = PureBlack
                ) {
                    GTStoreApp()
                }
            }
        }
    }
}

@Composable
fun StatusCardSimple(
    title: String,
    status: String,
    statusColor: Color
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = CardBlack),
        border = BorderStroke(1.dp, BorderDark),
        shape = RoundedCornerShape(10.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(RedAccent)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = title,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                    color = TextWhite
                )
            }

            Text(
                text = status,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp,
                color = statusColor
            )
        }
    }
}

@Composable
fun RedMenuButton(
    text: String,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = RedAccent,
            contentColor = TextWhite
        ),
        shape = RoundedCornerShape(10.dp)
    ) {
        Text(
            text = text,
            fontSize = 16.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 1.sp
        )
    }
}

@Composable
fun Dashboard(
    onNavigate: (GTStoreScreen) -> Unit
) {
    val context = LocalContext.current

    val logoBitmap = remember {
        try {
            context.assets.open("logo.jpg").use { inputStream ->
                BitmapFactory.decodeStream(inputStream)
            }
        } catch (_: Exception) {
            null
        }
    }

    var autoUpdateEnabled by remember { mutableStateOf(AgentPreferences.isEnabled(context)) }
    var updateInfo by remember { mutableStateOf(AgentPreferences.lastSummary(context)) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { /* Permissão concedida ou negada */ }

    LaunchedEffect(autoUpdateEnabled) {
        while (isActive) {
            autoUpdateEnabled = AgentPreferences.isEnabled(context)
            val savedSummary = AgentPreferences.lastSummary(context)
            val logText = AppLogger.getLogContent()
            val lastCycleLine = logText.lineSequence()
                .lastOrNull { it.contains("[GTSTORE AI]") }
                ?.substringAfter("[GTSTORE AI]")
                ?.trim()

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
            delay(1500L)
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(PureBlack)
            .padding(horizontal = 22.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item { Spacer(modifier = Modifier.height(16.dp)) }

        item {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp)
            ) {
                if (logoBitmap != null) {
                    Image(
                        bitmap = logoBitmap.asImageBitmap(),
                        contentDescription = "GTSTORE Logo",
                        modifier = Modifier
                            .fillMaxWidth(0.85f)
                            .height(130.dp),
                        contentScale = ContentScale.Fit
                    )
                } else {
                    Text(
                        text = "GTSTORE",
                        fontSize = 36.sp,
                        fontWeight = FontWeight.Black,
                        color = RedAccent
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = "GONTIJO TECH",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 6.sp,
                    color = Color(0xFFDDDDDD),
                    textAlign = TextAlign.Center
                )
            }
        }

        item {
            StatusCardSimple(
                title = "CATÁLOGO",
                status = "PRONTO",
                statusColor = TextWhite
            )
        }

        item {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                RedMenuButton(
                    text = "ATUALIZAR LINKS",
                    onClick = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.POST_NOTIFICATIONS
                            ) != PackageManager.PERMISSION_GRANTED
                        ) {
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }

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
                    }
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = updateInfo,
                        color = if (autoUpdateEnabled) GreenLed else TextMuted,
                        fontSize = 11.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )

                    if (autoUpdateEnabled) {
                        Spacer(modifier = Modifier.width(8.dp))
                        TextButton(
                            onClick = {
                                AgentScheduler.disable(context)
                                autoUpdateEnabled = false
                                Toast.makeText(
                                    context,
                                    "Ciclo automático de 10h desativado.",
                                    Toast.LENGTH_SHORT
                                ).show()
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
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

        item {
            RedMenuButton(
                text = "CATALOG MANAGER",
                onClick = { onNavigate(GTStoreScreen.CATALOGO) }
            )
        }

        item {
            RedMenuButton(
                text = "CATÁLOGO CADASTRADO",
                onClick = { onNavigate(GTStoreScreen.CATALOGO_CADASTRADO) }
            )
        }

        item {
            RedMenuButton(
                text = "AGENTE",
                onClick = { onNavigate(GTStoreScreen.AGENTE) }
            )
        }

        item {
            RedMenuButton(
                text = "ADMIN",
                onClick = { onNavigate(GTStoreScreen.ADMIN) }
            )
        }

        item {
            RedMenuButton(
                text = "CONFIGURAÇÕES",
                onClick = { onNavigate(GTStoreScreen.CONFIGURACOES) }
            )
        }

        item { Spacer(modifier = Modifier.height(20.dp)) }
    }
}

@Composable
fun GTStoreApp() {
    var currentScreen by remember { mutableStateOf(GTStoreScreen.DASHBOARD) }

    BackHandler(enabled = currentScreen != GTStoreScreen.DASHBOARD) {
        currentScreen = GTStoreScreen.DASHBOARD
    }

    when (currentScreen) {
        GTStoreScreen.DASHBOARD -> Dashboard(
            onNavigate = { target: GTStoreScreen -> currentScreen = target }
        )
        GTStoreScreen.CATALOGO -> CatalogManagerScreen(
            onBack = { currentScreen = GTStoreScreen.DASHBOARD }
        )
        GTStoreScreen.CATALOGO_CADASTRADO -> RegisteredCatalogScreen(
            onBack = { currentScreen = GTStoreScreen.DASHBOARD }
        )
        GTStoreScreen.AGENTE -> AgentScreen(
            modifier = Modifier.fillMaxSize()
        )
        GTStoreScreen.ADMIN -> AdminScreen(
            onBack = { currentScreen = GTStoreScreen.DASHBOARD }
        )
        GTStoreScreen.CONFIGURACOES -> SettingsScreen(
            onBack = { currentScreen = GTStoreScreen.DASHBOARD }
        )
    }
}

@Composable
fun CatalogManagerScreen(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val catalogManager = remember(context) { CatalogManager(context) }
    val prefsSettings = remember { context.getSharedPreferences("GTSTORE_SETTINGS", Context.MODE_PRIVATE) }
    val prefsSources = remember { context.getSharedPreferences("GTSTORE_SOURCES_HISTORY", Context.MODE_PRIVATE) }

    var url by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var captureSourceUrl by remember { mutableStateOf<String?>(null) }

    BackHandler(enabled = captureSourceUrl != null) {
        captureSourceUrl = null
    }

    var recentSources by remember {
        mutableStateOf<List<String>>(
            try {
                val raw = prefsSources.getString("recent_sources", "[]") ?: "[]"
                val json = JSONArray(raw)
                val list = mutableListOf<String>()
                for (i in 0 until json.length()) {
                    list.add(json.getString(i))
                }
                list
            } catch (_: Exception) {
                emptyList()
            }
        )
    }

    fun saveRecentSource(newUrl: String) {
        val clean = newUrl.trim()
        if (clean.isBlank()) return
        val currentList = recentSources.toMutableList()
        currentList.remove(clean)
        currentList.add(0, clean)
        if (currentList.size > 15) {
            currentList.removeAt(currentList.lastIndex)
        }
        recentSources = currentList
        val jsonArray = JSONArray()
        currentList.forEach { jsonArray.put(it) }
        prefsSources.edit().putString("recent_sources", jsonArray.toString()).apply()
    }

    fun deleteRecentSource(target: String) {
        val currentList = recentSources.toMutableList()
        currentList.remove(target)
        recentSources = currentList
        val jsonArray = JSONArray()
        currentList.forEach { jsonArray.put(it) }
        prefsSources.edit().putString("recent_sources", jsonArray.toString()).apply()
    }

    if (captureSourceUrl != null) {
        val exceptionsList = remember {
            val raw = prefsSettings.getString("domain_exceptions", "") ?: ""
            raw.split(",", "\n").map { it.trim().lowercase() }.filter { it.isNotBlank() }
        }

        PkgLinkCaptureScreen(
            sourceUrl = captureSourceUrl!!,
            allowedDomains = exceptionsList,
            onCaptured = { captureResult, onComplete ->
                saving = true
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        try {
                            val opResult = catalogManager.registerOrUpdateCaptured(
                                sourceUrl = captureResult.sourceUrl,
                                directUrl = captureResult.directUrl,
                                fileName = captureResult.fileName
                            )
                            if (opResult.success) {
                                OrderManager.syncCatalogToFirebase(catalogManager.getAll(), catalogManager)
                            }
                            opResult
                        } catch (e: Exception) {
                            CatalogManager.OperationResult(
                                success = false,
                                message = e.message ?: "Erro ao processar o PKG."
                            )
                        }
                    }

                    saving = false
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
                        onComplete()
                    }
                }
            },
            onCancel = { captureSourceUrl = null }
        )
        return
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(PureBlack)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Spacer(modifier = Modifier.height(16.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(vertical = 8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(14.dp)
                        .clip(CircleShape)
                        .background(RedAccent)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = "CATALOG MANAGER",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextWhite
                )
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
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "INSERIR URL",
                        color = TextWhite,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )

                    OutlinedTextField(
                        value = url,
                        onValueChange = {
                            url = it
                            message = ""
                        },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        placeholder = { Text("https://...") }
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                val normalizedUrl = normalizeInputUrl(url)
                                if (normalizedUrl.isBlank()) {
                                    message = "Informe uma URL."
                                    return@Button
                                }

                                saving = true
                                message = "Analisando PKG remoto..."

                                scope.launch {
                                    val result = withContext(Dispatchers.IO) {
                                        try {
                                            val opResult = catalogManager.registerOrUpdate(normalizedUrl)
                                            if (opResult.success) {
                                                OrderManager.syncCatalogToFirebase(catalogManager.getAll(), catalogManager)
                                            }
                                            opResult
                                        } catch (e: Exception) {
                                            CatalogManager.OperationResult(
                                                success = false,
                                                message = e.message ?: "Erro ao processar a URL."
                                            )
                                        }
                                    }

                                    saving = false
                                    message = result.message
                                    if (result.success) {
                                        url = ""
                                    }
                                }
                            },
                            enabled = !saving,
                            modifier = Modifier
                                .weight(1f)
                                .height(46.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = RedAccent),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = if (saving) "..." else "SALVAR DIRETA",
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp
                            )
                        }

                        Button(
                            onClick = {
                                val source = normalizeInputUrl(url)
                                if (source.isBlank()) {
                                    message = "Informe a URL inicial do site."
                                    return@Button
                                }
                                saveRecentSource(source)
                                message = ""
                                captureSourceUrl = source
                            },
                            enabled = !saving,
                            modifier = Modifier
                                .weight(1f)
                                .height(46.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF222222)),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = "CAPTURAR LINK",
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp
                            )
                        }
                    }

                    if (message.isNotBlank()) {
                        Text(
                            text = message,
                            color = if (saving) {
                                TextMuted
                            } else if (message.startsWith("URL atualizada") || message.startsWith("PKG reconhecido")) {
                                GreenLed
                            } else {
                                TextMuted
                            },
                            fontSize = 12.sp
                        )
                    }

                    if (recentSources.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "FONTES RECENTES (TOQUE PARA ABRIR):",
                            color = Color(0xFFDDDDDD),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )

                        Column(
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            for (recentUrl in recentSources) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(Color(0xFF141414), RoundedCornerShape(6.dp))
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = recentUrl,
                                        color = Color(0xFF64B5F6),
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier
                                            .weight(1f)
                                            .clickable {
                                                url = recentUrl
                                                saveRecentSource(recentUrl)
                                                captureSourceUrl = recentUrl
                                            }
                                    )

                                    Spacer(modifier = Modifier.width(8.dp))

                                    Text(
                                        text = "✕",
                                        color = Color(0xFF888888),
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier
                                            .clickable { deleteRecentSource(recentUrl) }
                                            .padding(4.dp)
                                    )
                                }
                            }
                        }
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

@Composable
fun CatalogManagerItemCard(
    item: CatalogItem,
    catalogManager: CatalogManager,
    enabled: Boolean,
    onUpdate: () -> Unit,
    onDelete: () -> Unit
) {
    var showDeleteConfirm by remember { mutableStateOf(false) }

    val iconBitmap = remember(item.iconFile) {
        val bytes = catalogManager.getIcon(item)
        if (bytes != null && bytes.isNotEmpty()) {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } else {
            null
        }
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("Excluir Jogo?", color = TextWhite) },
            text = { Text("Tem certeza que deseja remover '${item.title}' do catálogo?", color = TextMuted) },
            containerColor = CardBlack,
            confirmButton = {
                TextButton(onClick = {
                    showDeleteConfirm = false
                    onDelete()
                }) {
                    Text("EXCLUIR", color = RedAccent, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text("Cancelar", color = TextMuted)
                }
            }
        )
    }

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
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (iconBitmap != null) {
                    Image(
                        bitmap = iconBitmap.asImageBitmap(),
                        contentDescription = item.title,
                        modifier = Modifier
                            .size(54.dp)
                            .clip(RoundedCornerShape(8.dp)),
                        contentScale = ContentScale.Crop
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(54.dp)
                            .background(Color(0xFF181818), RoundedCornerShape(8.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = item.type.take(3),
                            color = RedAccent,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.title,
                        color = TextWhite,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = item.contentId,
                        color = Color(0xFF64B5F6),
                        fontSize = 12.sp
                    )
                    Text(
                        text = buildString {
                            append("Índice: ")
                            append(item.indexString)
                            if (item.version.isNotBlank()) {
                                append(" • v")
                                append(item.version)
                            }
                        },
                        color = TextMuted,
                        fontSize = 12.sp
                    )
                }

                Column(
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    horizontalAlignment = Alignment.End
                ) {
                    IconButton(
                        onClick = { showDeleteConfirm = true },
                        enabled = enabled,
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = "Excluir",
                            tint = Color(0xFF888888)
                        )
                    }

                    Button(
                        onClick = onUpdate,
                        enabled = enabled,
                        modifier = Modifier.height(34.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = RedAccent),
                        shape = RoundedCornerShape(7.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                    ) {
                        Text(
                            text = "ATUALIZAR",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            if (item.fileName.isNotBlank()) {
                Text(
                    text = item.fileName,
                    color = Color(0xFF888888),
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (item.sourceUrl.isBlank()) {
                Text(
                    text = "Sem URL de origem salva",
                    color = Color(0xFFFF9F0A),
                    fontSize = 11.sp
                )
            }
        }
    }
}

@Composable
fun RegisteredCatalogScreen(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val catalogManager = remember(context) { CatalogManager(context) }
    val prefsSettings = remember { context.getSharedPreferences("GTSTORE_SETTINGS", Context.MODE_PRIVATE) }

    var allItems by remember { mutableStateOf<List<CatalogItem>>(emptyList()) }
    var captureSourceUrl by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf("") }
    var updating by remember { mutableStateOf(false) }

    var searchQuery by remember { mutableStateOf("") }
    var sortAlphabetical by remember { mutableStateOf(true) }

    BackHandler(enabled = captureSourceUrl != null) {
        captureSourceUrl = null
    }

    LaunchedEffect(Unit) {
        allItems = withContext(Dispatchers.IO) {
            catalogManager.getAll()
        }
    }

    val displayedItems = remember(allItems, searchQuery, sortAlphabetical) {
        val filtered = if (searchQuery.isBlank()) {
            allItems
        } else {
            val q = searchQuery.trim().lowercase()
            allItems.filter { item ->
                item.title.lowercase().contains(q) ||
                item.contentId.lowercase().contains(q) ||
                item.fileName.lowercase().contains(q) ||
                item.indexString.contains(q)
            }
        }

        if (sortAlphabetical) {
            filtered.sortedBy { it.title.lowercase() }
        } else {
            filtered.sortedBy { it.catalogIndex }
        }
    }

    if (captureSourceUrl != null) {
        val exceptionsList = remember {
            val raw = prefsSettings.getString("domain_exceptions", "") ?: ""
            raw.split(",", "\n").map { it.trim().lowercase() }.filter { it.isNotBlank() }
        }

        PkgLinkCaptureScreen(
            sourceUrl = captureSourceUrl!!,
            allowedDomains = exceptionsList,
            onCaptured = { captureResult, onComplete ->
                updating = true
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        try {
                            val opResult = catalogManager.registerOrUpdateCaptured(
                                sourceUrl = captureResult.sourceUrl,
                                directUrl = captureResult.directUrl,
                                fileName = captureResult.fileName
                            )
                            if (opResult.success) {
                                OrderManager.syncCatalogToFirebase(catalogManager.getAll(), catalogManager)
                            }
                            opResult
                        } catch (e: Exception) {
                            CatalogManager.OperationResult(
                                success = false,
                                message = e.message ?: "Erro ao atualizar."
                            )
                        }
                    }

                    updating = false
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
                    }

                    allItems = withContext(Dispatchers.IO) { catalogManager.getAll() }

                    withContext(Dispatchers.Main) {
                        onComplete()
                    }
                }
            },
            onCancel = { captureSourceUrl = null }
        )
        return
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(PureBlack)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Spacer(modifier = Modifier.height(16.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(vertical = 4.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(14.dp)
                        .clip(CircleShape)
                        .background(RedAccent)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = "CATÁLOGO CADASTRADO",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextWhite
                )
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = "${displayedItems.size} de ${allItems.size}",
                    fontSize = 12.sp,
                    color = TextMuted
                )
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

        item {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("Buscar título, CUSA ou índice...", color = TextMuted, fontSize = 13.sp) },
                singleLine = true,
                shape = RoundedCornerShape(8.dp),
                trailingIcon = {
                    if (searchQuery.isNotBlank()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Text("✕", color = TextMuted, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            )
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (sortAlphabetical) "Ordem: Alfabética (A-Z)" else "Ordem: Índice (#)",
                    color = TextMuted,
                    fontSize = 12.sp
                )

                Button(
                    onClick = { sortAlphabetical = !sortAlphabetical },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF222222)),
                    shape = RoundedCornerShape(6.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = if (sortAlphabetical) "Alternar p/ Índice" else "Alternar p/ A-Z",
                        fontSize = 11.sp,
                        color = TextWhite,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        if (message.isNotBlank()) {
            item {
                Text(
                    text = message,
                    color = if (updating) TextMuted else GreenLed,
                    fontSize = 13.sp
                )
            }
        }

        if (displayedItems.isEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = CardBlack),
                    border = BorderStroke(1.dp, BorderDark),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(
                        text = if (searchQuery.isBlank()) "Nenhum PKG cadastrado." else "Nenhum resultado para \"$searchQuery\".",
                        modifier = Modifier.padding(20.dp),
                        color = TextMuted,
                        fontSize = 14.sp
                    )
                }
            }
        } else {
            items(
                items = displayedItems,
                key = { it.catalogIndex }
            ) { item ->
                CatalogManagerItemCard(
                    item = item,
                    catalogManager = catalogManager,
                    enabled = !updating,
                    onUpdate = {
                        if (item.sourceUrl.isBlank()) {
                            message = "Este item não possui URL de origem salva."
                            return@CatalogManagerItemCard
                        }
                        captureSourceUrl = item.sourceUrl
                    },
                    onDelete = {
                        updating = true
                        scope.launch {
                            val success = withContext(Dispatchers.IO) {
                                val deletedLocal = catalogManager.deleteItem(item.catalogIndex)
                                if (deletedLocal) {
                                    OrderManager.syncCatalogToFirebase(catalogManager.getAll(), catalogManager)
                                }
                                deletedLocal
                            }

                            allItems = withContext(Dispatchers.IO) { catalogManager.getAll() }
                            updating = false

                            withContext(Dispatchers.Main) {
                                if (success) {
                                    Toast.makeText(context, "${item.title} excluído!", Toast.LENGTH_SHORT).show()
                                } else {
                                    message = "Erro ao excluir."
                                }
                            }
                        }
                    }
                )
            }
        }
    }
}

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

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(PureBlack)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Spacer(modifier = Modifier.height(16.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(vertical = 8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(14.dp)
                        .clip(CircleShape)
                        .background(RedAccent)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = "CONFIGURAÇÕES",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextWhite
                )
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
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = false,
                        minLines = 4,
                        maxLines = 8,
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
                            .height(50.dp),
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
                        text = "Exporte todos os jogos e capas num único arquivo ZIP para Download/logs/gtstore_complete_backup.zip.",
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
                                .height(44.dp),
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
                                scope.launch {
                                    val res = withContext(Dispatchers.IO) {
                                        catalogManager.importCatalogZipBackup()
                                    }
                                    executandoBackup = false
                                    Toast.makeText(context, res, Toast.LENGTH_LONG).show()
                                }
                            },
                            enabled = !executandoBackup && !restaurandoIcones,
                            modifier = Modifier
                                .weight(1f)
                                .height(44.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2E7D32)),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(if (executandoBackup) "..." else "RESTAURAR ZIP", fontSize = 12.sp, fontWeight = FontWeight.Bold)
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
                            .height(44.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E3A8A)),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text(
                            text = if (restaurandoIcones) "A RECUPERAR..." else "RECUPERAR ÍCONES (TMDB)",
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
                                .height(44.dp),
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
                                .height(44.dp),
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
                            .height(38.dp),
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

@Composable
fun AdminScreen(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val catalogManager = remember(context) { CatalogManager(context) }

    var pendingOrders by remember {
        mutableStateOf(OrderManager.listPendingOrders())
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

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(PureBlack)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Spacer(modifier = Modifier.height(16.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(vertical = 8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(14.dp)
                        .clip(CircleShape)
                        .background(RedAccent)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = "ADMIN — CONTROLE DE ACESSO PS4",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextWhite
                )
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
                                    .height(38.dp),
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
                                    .height(38.dp),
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
                                    .height(38.dp),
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
