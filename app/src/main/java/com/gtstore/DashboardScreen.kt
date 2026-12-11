package com.gtstore

import android.graphics.BitmapFactory
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gtstore.agent.FormiguinhaRunManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun Dashboard(
    onNavigate: (GTStoreScreen) -> Unit
) {
    val context = LocalContext.current
    val catalogManager = remember(context) { CatalogManager(context) }

    val logoBitmap = remember {
        try {
            context.assets.open("logo.jpg").use { inputStream ->
                BitmapFactory.decodeStream(inputStream)
            }
        } catch (_: Exception) {
            null
        }
    }

    var catalogCount by remember { mutableIntStateOf(0) }
    var pendingOrdersCount by remember { mutableIntStateOf(OrderManager.listPendingOrders().size) }
    var autoUpdateEnabled by remember { mutableStateOf(AgentPreferences.isEnabled(context)) }
    val agentUiState by FormiguinhaRunManager.state.collectAsState()

    LaunchedEffect(Unit) {
        catalogCount = withContext(Dispatchers.IO) { catalogManager.getAll().size }
        autoUpdateEnabled = AgentPreferences.isEnabled(context)
    }

    DisposableEffect(Unit) {
        val listener = {
            pendingOrdersCount = OrderManager.listPendingOrders().size
        }
        OrderManager.addListener(listener)
        pendingOrdersCount = OrderManager.listPendingOrders().size
        onDispose {
            OrderManager.removeListener(listener)
        }
    }

    val automationLabel = when {
        agentUiState.running -> "Formiguinha ativo"
        autoUpdateEnabled -> "Ciclo 10h ativo"
        else -> "Em espera"
    }
    val automationColor = if (agentUiState.running || autoUpdateEnabled) GreenLed else TextMuted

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
                .padding(horizontal = 22.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            item {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp, bottom = 4.dp)
                ) {
                    if (logoBitmap != null) {
                        Image(
                            bitmap = logoBitmap.asImageBitmap(),
                            contentDescription = "GTSTORE Logo",
                            modifier = Modifier
                                .fillMaxWidth(0.85f)
                                .height(118.dp),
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

                    Spacer(modifier = Modifier.height(6.dp))

                    Text(
                        text = "GONTIJO TECH",
                        fontSize = 17.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 6.sp,
                        color = Color(0xFFDDDDDD),
                        textAlign = TextAlign.Center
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
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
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
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(RedAccent)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "CATÁLOGO",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp,
                                    color = TextWhite
                                )
                            }
                            Text(
                                text = "$catalogCount PKG(s) · PRONTO",
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp,
                                color = TextWhite
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "AUTOMAÇÃO",
                                fontSize = 12.sp,
                                color = TextMuted,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = automationLabel,
                                fontSize = 12.sp,
                                color = automationColor,
                                fontWeight = FontWeight.Bold
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "PEDIDOS PS4",
                                fontSize = 12.sp,
                                color = TextMuted,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = if (pendingOrdersCount > 0) "$pendingOrdersCount pendente(s)" else "Nenhum pendente",
                                fontSize = 12.sp,
                                color = if (pendingOrdersCount > 0) GreenLed else TextMuted,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }

            item {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    RedMenuButton(
                        text = "CATALOG MANAGER",
                        icon = Icons.Default.Add,
                        onClick = { onNavigate(GTStoreScreen.CATALOGO) },
                        modifier = Modifier.testTag("menu_catalog_manager")
                    )

                    RedMenuButton(
                        text = "CATÁLOGO CADASTRADO",
                        icon = Icons.AutoMirrored.Filled.List,
                        badgeText = if (catalogCount > 0) catalogCount.toString() else null,
                        onClick = { onNavigate(GTStoreScreen.CATALOGO_CADASTRADO) },
                        modifier = Modifier.testTag("menu_registered_catalog")
                    )

                    RedMenuButton(
                        text = "AGENTE & ATUALIZAÇÕES",
                        icon = Icons.Default.Refresh,
                        badgeText = if (agentUiState.running || autoUpdateEnabled) "ATIVO" else null,
                        onClick = { onNavigate(GTStoreScreen.AGENTE) },
                        modifier = Modifier.testTag("menu_agent")
                    )

                    RedMenuButton(
                        text = "ADMIN",
                        icon = Icons.Default.CheckCircle,
                        badgeText = if (pendingOrdersCount > 0) pendingOrdersCount.toString() else null,
                        onClick = { onNavigate(GTStoreScreen.ADMIN) },
                        modifier = Modifier.testTag("menu_admin")
                    )

                    RedMenuButton(
                        text = "CONFIGURAÇÕES",
                        icon = Icons.Default.Settings,
                        onClick = { onNavigate(GTStoreScreen.CONFIGURACOES) },
                        modifier = Modifier.testTag("menu_settings")
                    )
                }
            }

            item { Spacer(modifier = Modifier.height(16.dp)) }
        }
    }
}
