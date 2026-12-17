package com.gtstore

import android.content.Context
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray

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
    var showCaptureBackConfirm by remember { mutableStateOf(false) }

    BackHandler(enabled = captureSourceUrl != null) {
        showCaptureBackConfirm = true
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
                                val syncRes = WorkerAdminClient.publishCatalogAndPurge(context, catalogManager.getAll(), catalogManager)
                                CatalogManager.OperationResult(
                                    success = true,
                                    message = if (syncRes.success) {
                                        "${opResult.message} (${syncRes.message})"
                                    } else {
                                        "${opResult.message} (Aviso Worker: ${syncRes.message})"
                                    },
                                    item = opResult.item
                                )
                            } else {
                                opResult
                            }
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
            onCancel = {
                showCaptureBackConfirm = false
                captureSourceUrl = null
            }
        )
        if (showCaptureBackConfirm) {
            AlertDialog(
                onDismissRequest = { showCaptureBackConfirm = false },
                containerColor = CardBlack,
                title = {
                    Text(
                        text = "Captura em andamento",
                        color = TextWhite,
                        fontWeight = FontWeight.Bold
                    )
                },
                text = {
                    Text(
                        text = "Deseja realmente voltar e fechar a captura manual?",
                        color = TextMuted,
                        fontSize = 13.sp
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showCaptureBackConfirm = false
                            captureSourceUrl = null
                        },
                        modifier = Modifier.testTag("capture_confirm_back_button")
                    ) {
                        Text("Sair", color = RedLed, fontWeight = FontWeight.Bold)
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = { showCaptureBackConfirm = false },
                        modifier = Modifier.testTag("capture_cancel_back_button")
                    ) {
                        Text("Permanecer", color = GreenLed, fontWeight = FontWeight.Bold)
                    }
                }
            )
        }
        return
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
                    title = "CATALOG MANAGER",
                    subtitle = "Cadastrar URL direta ou capturar via navegador",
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
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("catalog_url_input"),
                            singleLine = true,
                            colors = gtStoreTextFieldColors(),
                            placeholder = { Text("https://...") },
                            trailingIcon = {
                                if (url.isNotBlank()) {
                                    IconButton(onClick = { url = "" }) {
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
                                                    val syncRes = WorkerAdminClient.publishCatalogAndPurge(context, catalogManager.getAll(), catalogManager)
                                                    CatalogManager.OperationResult(
                                                        success = true,
                                                        message = if (syncRes.success) {
                                                            "${opResult.message} (${syncRes.message})"
                                                        } else {
                                                            "${opResult.message} (Aviso Worker: ${syncRes.message})"
                                                        },
                                                        item = opResult.item
                                                    )
                                                } else {
                                                    opResult
                                                }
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
                                    .height(48.dp)
                                    .testTag("save_direct_url_button"),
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
                                    .height(48.dp)
                                    .testTag("capture_link_button"),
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
                                } else if (message.contains("não confirmou", ignoreCase = true) ||
                                    message.contains("Aviso Worker", ignoreCase = true) ||
                                    message.contains("falhou", ignoreCase = true)) {
                                    Color(0xFFFFB74D)
                                } else if (message.startsWith("URL atualizada") ||
                                    message.startsWith("Link, página") ||
                                    message.startsWith("PKG reconhecido") ||
                                    message.contains("sincronizado no Worker", ignoreCase = true)) {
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
                                            .padding(start = 10.dp),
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
                                                .padding(vertical = 12.dp)
                                        )

                                        IconButton(
                                            onClick = { deleteRecentSource(recentUrl) },
                                            modifier = Modifier.size(48.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Clear,
                                                contentDescription = "Remover fonte recente",
                                                tint = TextMuted,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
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
        runCatching {
            val bytes = catalogManager.getIcon(item)
            if (bytes != null && bytes.isNotEmpty()) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                while (bounds.outWidth / sample > 256) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            } else {
                null
            }
        }.getOrNull()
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
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = item.contentId,
                            color = Color(0xFF64B5F6),
                            fontSize = 12.sp
                        )
                        val resolvedReg = item.resolvedRegion()
                        if (resolvedReg.isNotBlank() && resolvedReg != "OUTRO") {
                            Box(
                                modifier = Modifier
                                    .background(regionBadgeColor(resolvedReg), RoundedCornerShape(4.dp))
                                    .padding(horizontal = 5.dp, vertical = 1.dp)
                            ) {
                                Text(
                                    text = resolvedReg,
                                    color = TextWhite,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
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
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = "Excluir ${item.title}",
                            tint = Color(0xFF888888)
                        )
                    }

                    Button(
                        onClick = onUpdate,
                        enabled = enabled,
                        modifier = Modifier.height(36.dp),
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
    var showCaptureBackConfirm by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var updating by remember { mutableStateOf(false) }

    var searchQuery by remember { mutableStateOf("") }
    var sortAlphabetical by remember { mutableStateOf(true) }
    var groupByGameRegion by remember { mutableStateOf(true) }
    val expandedGames = remember { mutableStateMapOf<String, Boolean>() }
    val selectedRegionByGame = remember { mutableStateMapOf<String, String>() }

    BackHandler(enabled = captureSourceUrl != null) {
        showCaptureBackConfirm = true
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
                item.resolvedGameName().lowercase().contains(q) ||
                    item.resolvedRegion().lowercase().contains(q) ||
                    item.versionLabel.lowercase().contains(q) ||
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

    val groupedGames = remember(displayedItems, sortAlphabetical) {
        buildGameCatalogGroups(displayedItems, sortAlphabetical)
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
                                val syncRes = WorkerAdminClient.publishCatalogAndPurge(context, catalogManager.getAll(), catalogManager)
                                CatalogManager.OperationResult(
                                    success = true,
                                    message = if (syncRes.success) {
                                        "${opResult.message} (Cache Cloudflare purgado)"
                                    } else {
                                        "${opResult.message} (Aviso Worker: ${syncRes.message})"
                                    },
                                    item = opResult.item
                                )
                            } else {
                                opResult
                            }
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
            onCancel = {
                showCaptureBackConfirm = false
                captureSourceUrl = null
            }
        )
        if (showCaptureBackConfirm) {
            AlertDialog(
                onDismissRequest = { showCaptureBackConfirm = false },
                containerColor = CardBlack,
                title = {
                    Text(
                        text = "Atualização em andamento",
                        color = TextWhite,
                        fontWeight = FontWeight.Bold
                    )
                },
                text = {
                    Text(
                        text = "Deseja realmente voltar e fechar a tela de captura?",
                        color = TextMuted,
                        fontSize = 13.sp
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showCaptureBackConfirm = false
                            captureSourceUrl = null
                        },
                        modifier = Modifier.testTag("registered_capture_confirm_back_button")
                    ) {
                        Text("Sair", color = RedLed, fontWeight = FontWeight.Bold)
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = { showCaptureBackConfirm = false },
                        modifier = Modifier.testTag("registered_capture_cancel_back_button")
                    ) {
                        Text("Permanecer", color = GreenLed, fontWeight = FontWeight.Bold)
                    }
                }
            )
        }
        return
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
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                GTStoreScreenHeader(
                    title = "CATÁLOGO CADASTRADO",
                    trailingText = if (groupByGameRegion) {
                        "${groupedGames.size} jogos • ${displayedItems.size} PKGs"
                    } else {
                        "${displayedItems.size} de ${allItems.size}"
                    },
                    onBack = onBack
                )
            }

            item {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("catalog_search_input"),
                    placeholder = { Text("Buscar jogo, região, CUSA ou índice...", fontSize = 13.sp) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = null,
                            tint = TextMuted
                        )
                    },
                    singleLine = true,
                    colors = gtStoreTextFieldColors(),
                    shape = RoundedCornerShape(8.dp),
                    trailingIcon = {
                        if (searchQuery.isNotBlank()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(
                                    imageVector = Icons.Default.Clear,
                                    contentDescription = "Limpar busca",
                                    tint = TextMuted
                                )
                            }
                        }
                    }
                )
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = { groupByGameRegion = !groupByGameRegion },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("catalog_view_mode_button"),
                        border = BorderStroke(1.dp, if (groupByGameRegion) RedAccent else BorderDark),
                        shape = RoundedCornerShape(6.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = if (groupByGameRegion) "Visão: Jogo/Região" else "Visão: Lista Simples",
                            fontSize = 11.sp,
                            color = TextWhite,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Button(
                        onClick = { sortAlphabetical = !sortAlphabetical },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("catalog_sort_mode_button"),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF222222)),
                        shape = RoundedCornerShape(6.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = if (sortAlphabetical) "Ordem: A-Z" else "Ordem: Índice (#)",
                            fontSize = 11.sp,
                            color = TextWhite,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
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
            } else if (groupByGameRegion) {
                items(
                    items = groupedGames,
                    key = { it.key }
                ) { group ->
                    val isExpanded = expandedGames[group.key] ?: (searchQuery.isNotBlank() || groupedGames.size <= 3)
                    val activeRegionKey = selectedRegionByGame[group.key]
                        ?.takeIf { key -> group.regionGroups.any { it.key == key } }
                        ?: group.regionGroups.firstOrNull()?.key
                        ?: ""

                    GameCatalogGroupCard(
                        group = group,
                        catalogManager = catalogManager,
                        expanded = isExpanded,
                        selectedRegionKey = activeRegionKey,
                        enabled = !updating,
                        onToggleExpand = { expandedGames[group.key] = !isExpanded },
                        onSelectRegion = { regionKey -> selectedRegionByGame[group.key] = regionKey },
                        onUpdateItem = { targetItem ->
                            if (targetItem.sourceUrl.isBlank()) {
                                message = "Este item não possui URL de origem salva."
                            } else {
                                captureSourceUrl = targetItem.sourceUrl
                            }
                        },
                        onDeleteItem = { targetItem ->
                            updating = true
                            scope.launch {
                                val deleteResult = withContext(Dispatchers.IO) {
                                    val deletedLocal = catalogManager.deleteItem(targetItem.catalogIndex)
                                    val synced = if (deletedLocal) {
                                        WorkerAdminClient.publishCatalogAndPurge(context, catalogManager.getAll(), catalogManager).success
                                    } else {
                                        false
                                    }
                                    deletedLocal to synced
                                }

                                allItems = withContext(Dispatchers.IO) { catalogManager.getAll() }
                                updating = false

                                withContext(Dispatchers.Main) {
                                    if (deleteResult.first) {
                                        Toast.makeText(context, "${targetItem.title} excluído!", Toast.LENGTH_SHORT).show()
                                    } else {
                                        message = "Erro ao excluir."
                                    }
                                }
                            }
                        }
                    )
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
                                val deleteResult = withContext(Dispatchers.IO) {
                                    val deletedLocal = catalogManager.deleteItem(item.catalogIndex)
                                    val synced = if (deletedLocal) {
                                        WorkerAdminClient.publishCatalogAndPurge(context, catalogManager.getAll(), catalogManager).success
                                    } else {
                                        false
                                    }
                                    deletedLocal to synced
                                }

                                allItems = withContext(Dispatchers.IO) { catalogManager.getAll() }
                                updating = false

                                withContext(Dispatchers.Main) {
                                    if (deleteResult.first) {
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

            item { Spacer(modifier = Modifier.height(16.dp)) }
        }
    }
}

private data class RegionVersionGroup(
    val key: String,
    val region: String,
    val cusa: String,
    val label: String,
    val items: List<CatalogItem>
)

private data class GameCatalogGroup(
    val key: String,
    val gameName: String,
    val coverItem: CatalogItem?,
    val regionGroups: List<RegionVersionGroup>,
    val totalItems: Int
)

private fun catalogTypeWeight(type: String): Int = when (type.uppercase()) {
    "GAME" -> 0
    "UPDATE" -> 1
    "DLC" -> 2
    else -> 3
}

private fun regionBadgeColor(region: String): Color = when (CatalogMetadataHelper.normalizeRegionTag(region)) {
    "PT-BR" -> Color(0xFF1B5E20)
    "USA" -> Color(0xFF1565C0)
    "EUR" -> Color(0xFF8D4E00)
    "ASIA" -> Color(0xFF6A1B9A)
    "JPN" -> Color(0xFF4A148C)
    else -> Color(0xFF333333)
}

private fun typeBadgeColor(type: String): Color = when (type.uppercase()) {
    "GAME" -> Color(0xFF0F766E)
    "UPDATE" -> Color(0xFFB45309)
    "DLC" -> Color(0xFF7E22CE)
    else -> Color(0xFF374151)
}

private fun formatBytesCompact(bytes: Long): String {
    if (bytes <= 0L) return ""
    val gb = bytes / (1024.0 * 1024.0 * 1024.0)
    if (gb >= 1.0) return String.format(java.util.Locale.US, "%.2f GB", gb)
    val mb = bytes / (1024.0 * 1024.0)
    return String.format(java.util.Locale.US, "%.0f MB", mb)
}

private fun buildGameCatalogGroups(
    items: List<CatalogItem>,
    sortAlphabetical: Boolean
): List<GameCatalogGroup> {
    if (items.isEmpty()) return emptyList()
    val byGame = items.groupBy { item ->
        CatalogMetadataHelper.normalizedGameKey(item.resolvedGameName())
            .ifBlank { item.resolvedGameName().lowercase() }
    }
    val groups = byGame.map { (gameKey, gameItems) ->
        val displayGameName = gameItems
            .firstOrNull { it.type.equals("GAME", ignoreCase = true) }
            ?.resolvedGameName()
            ?: gameItems.first().resolvedGameName()

        val coverItem = gameItems.firstOrNull { it.iconFile.isNotBlank() && it.type.equals("GAME", ignoreCase = true) }
            ?: gameItems.firstOrNull { it.iconFile.isNotBlank() }
            ?: gameItems.firstOrNull()

        val byRegionCusa = gameItems.groupBy { item ->
            val reg = item.resolvedRegion()
            val cusa = item.resolvedCusa()
            if (cusa.isNotBlank()) "$reg|$cusa" else "$reg|NO_CUSA"
        }

        val regionGroups = byRegionCusa.map { (regKey, regItems) ->
            val first = regItems.first()
            val reg = first.resolvedRegion()
            val cusa = first.resolvedCusa()
            val label = if (cusa.isNotBlank()) "$reg • $cusa" else reg
            val sortedRegItems = regItems.sortedWith(
                compareBy<CatalogItem>(
                    { catalogTypeWeight(it.type) },
                    { it.version },
                    { it.title.lowercase() },
                    { it.catalogIndex }
                )
            )
            RegionVersionGroup(
                key = regKey,
                region = reg,
                cusa = cusa,
                label = label,
                items = sortedRegItems
            )
        }.sortedWith(
            compareBy<RegionVersionGroup>(
                { CatalogMetadataHelper.regionSortWeight(it.region) },
                { it.cusa }
            )
        )

        GameCatalogGroup(
            key = gameKey,
            gameName = displayGameName,
            coverItem = coverItem,
            regionGroups = regionGroups,
            totalItems = gameItems.size
        )
    }

    return if (sortAlphabetical) {
        groups.sortedBy { it.gameName.lowercase() }
    } else {
        groups.sortedBy { g ->
            g.regionGroups.minOfOrNull { rg -> rg.items.minOfOrNull { it.catalogIndex } ?: Int.MAX_VALUE } ?: Int.MAX_VALUE
        }
    }
}

@Composable
private fun GameCatalogGroupCard(
    group: GameCatalogGroup,
    catalogManager: CatalogManager,
    expanded: Boolean,
    selectedRegionKey: String,
    enabled: Boolean,
    onToggleExpand: () -> Unit,
    onSelectRegion: (String) -> Unit,
    onUpdateItem: (CatalogItem) -> Unit,
    onDeleteItem: (CatalogItem) -> Unit
) {
    val coverBitmap = remember(group.coverItem?.iconFile) {
        val cover = group.coverItem ?: return@remember null
        runCatching {
            val bytes = catalogManager.getIcon(cover)
            if (bytes != null && bytes.isNotEmpty()) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                while (bounds.outWidth / sample > 256) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            } else {
                null
            }
        }.getOrNull()
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = CardBlack),
        border = BorderStroke(1.dp, if (expanded) Color(0xFF333333) else BorderDark),
        shape = RoundedCornerShape(10.dp)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 64.dp)
                    .clickable(onClick = onToggleExpand)
                    .padding(14.dp)
                    .testTag("game_group_card_${group.key.take(24)}"),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (coverBitmap != null) {
                    Image(
                        bitmap = coverBitmap.asImageBitmap(),
                        contentDescription = group.gameName,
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
                            text = "PS4",
                            color = RedAccent,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = group.gameName,
                        color = TextWhite,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${group.regionGroups.size} versão(ões) • ${group.totalItems} arquivo(s)",
                        color = TextMuted,
                        fontSize = 12.sp
                    )
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        group.regionGroups.forEach { regGroup ->
                            Box(
                                modifier = Modifier
                                    .background(regionBadgeColor(regGroup.region), RoundedCornerShape(4.dp))
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = regGroup.label,
                                    color = TextWhite,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }

                Icon(
                    imageVector = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                    contentDescription = if (expanded) "Recolher ${group.gameName}" else "Expandir ${group.gameName}",
                    tint = TextMuted
                )
            }

            if (expanded) {
                HorizontalDivider(color = BorderDark)

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        group.regionGroups.forEach { regGroup ->
                            val isSelected = regGroup.key == selectedRegionKey
                            OutlinedButton(
                                onClick = { onSelectRegion(regGroup.key) },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("region_tab_${regGroup.key}"),
                                border = BorderStroke(
                                    1.dp,
                                    if (isSelected) RedAccent else BorderDark
                                ),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    containerColor = if (isSelected) Color(0xFF1F090B) else Color(0xFF121212)
                                ),
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    text = "${regGroup.label} (${regGroup.items.size})",
                                    color = if (isSelected) TextWhite else TextMuted,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }

                    val activeRegion = group.regionGroups.firstOrNull { it.key == selectedRegionKey }
                        ?: group.regionGroups.firstOrNull()

                    if (activeRegion != null) {
                        val gameCount = activeRegion.items.count { it.type.equals("GAME", ignoreCase = true) }
                        val updateCount = activeRegion.items.count { it.type.equals("UPDATE", ignoreCase = true) }
                        val dlcCount = activeRegion.items.count { it.type.equals("DLC", ignoreCase = true) }
                        val otherCount = activeRegion.items.size - gameCount - updateCount - dlcCount
                        val summaryParts = buildList {
                            if (gameCount > 0) add("$gameCount Game")
                            if (updateCount > 0) add("$updateCount Update")
                            if (dlcCount > 0) add("$dlcCount DLC")
                            if (otherCount > 0) add("$otherCount Outro")
                        }.joinToString(" • ")

                        Text(
                            text = "${activeRegion.label} — $summaryParts",
                            color = Color(0xFF64B5F6),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )

                        activeRegion.items.forEach { item ->
                            GroupedCatalogFileRow(
                                item = item,
                                enabled = enabled,
                                onUpdate = { onUpdateItem(item) },
                                onDelete = { onDeleteItem(item) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GroupedCatalogFileRow(
    item: CatalogItem,
    enabled: Boolean,
    onUpdate: () -> Unit,
    onDelete: () -> Unit
) {
    var showDeleteConfirm by remember { mutableStateOf(false) }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("Excluir PKG?", color = TextWhite) },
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

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFF121212), RoundedCornerShape(8.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .background(typeBadgeColor(item.type), RoundedCornerShape(4.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                Text(
                    text = item.type,
                    color = TextWhite,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.title,
                    color = TextWhite,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = buildString {
                        append(item.contentId)
                        append(" • #")
                        append(item.indexString)
                        if (item.version.isNotBlank()) {
                            append(" • v")
                            append(item.version)
                        }
                        val sizeStr = formatBytesCompact(item.size)
                        if (sizeStr.isNotBlank()) {
                            append(" • ")
                            append(sizeStr)
                        }
                    },
                    color = TextMuted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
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

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (item.sourceUrl.isBlank()) {
                Text(
                    text = "Sem URL de origem",
                    color = Color(0xFFFF9F0A),
                    fontSize = 11.sp
                )
            } else {
                Text(
                    text = "Origem salva",
                    color = GreenLed,
                    fontSize = 11.sp
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = { showDeleteConfirm = true },
                    enabled = enabled,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = "Excluir ${item.title}",
                        tint = Color(0xFF888888)
                    )
                }

                Button(
                    onClick = onUpdate,
                    enabled = enabled,
                    modifier = Modifier.heightIn(min = 48.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = RedAccent),
                    shape = RoundedCornerShape(7.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = "ATUALIZAR",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

