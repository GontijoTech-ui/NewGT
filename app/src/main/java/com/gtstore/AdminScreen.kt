package com.gtstore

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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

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
                    title = "ADMIN — ACESSO PS4",
                    subtitle = "Liberação de carrinhos em tempo real",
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
                                        .height(40.dp),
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
                                        .height(40.dp),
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
                                        .height(40.dp),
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
}
