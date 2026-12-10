package com.gtstore.agent

import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.gtstore.AppLogger
import com.gtstore.PureBlack
import com.gtstore.RedAccent
import com.gtstore.TextMuted
import com.gtstore.TextWhite
import kotlinx.coroutines.CompletableDeferred

// Mude para false depois de confirmar que o WebView renderiza.
private const val DEBUG_LOAD_TEST_PAGE = true

@Composable
fun AgentScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }

    var testInput by remember { mutableStateOf("") }
    var initError by remember { mutableStateOf<String?>(null) }

    val controller = remember(appContext) {
        runCatching { AppLogger.log("[AgentTest] Criando BrowserController...") }
        runCatching {
            BrowserController(appContext) { _, _ ->
                CompletableDeferred<Boolean>().apply { complete(false) }.await()
            }
        }.onSuccess {
            runCatching { AppLogger.log("[AgentTest] BrowserController criado com sucesso.") }
        }.getOrElse { ex ->
            val msg = "Erro BrowserController: ${ex.javaClass.simpleName}: ${ex.message}"
            runCatching { AppLogger.log("[AgentTest] $msg") }
            initError = msg
            null
        }
    }

    // detach() agora é chamado só no onRelease do AndroidView (sem DisposableEffect duplicado).

    // Sem verticalScroll: AndroidView + WebView dentro de scroll vertical pode renderizar em branco.
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(PureBlack)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "TESTE AGENTE (LOG INTERNO)",
            color = TextWhite
        )

        initError?.let { err ->
            Text(
                text = err,
                color = RedAccent
            )
        }

        OutlinedTextField(
            value = testInput,
            onValueChange = { testInput = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("Campo de teste") },
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = TextWhite,
                unfocusedTextColor = TextWhite,
                focusedBorderColor = RedAccent,
                unfocusedBorderColor = TextMuted,
                focusedLabelColor = RedAccent,
                unfocusedLabelColor = TextMuted,
                cursorColor = RedAccent
            )
        )

        if (controller != null) {
            AndroidView(
                factory = { ctx ->
                    val wv = WebView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        // Evita que o WebView roube foco e abra o teclado sozinho.
                        isFocusable = false
                        isFocusableInTouchMode = false
                    }
                    runCatching {
                        AppLogger.log("[AgentTest] Chamando controller.attach...")
                        controller.attach(wv)
                        AppLogger.log("[AgentTest] controller.attach concluído.")
                    }.onFailure { ex ->
                        val msg = "Erro WebView/attach: ${ex.javaClass.simpleName}: ${ex.message}"
                        runCatching { AppLogger.log("[AgentTest] $msg") }
                        initError = msg
                    }
                    if (DEBUG_LOAD_TEST_PAGE) {
                        runCatching { wv.loadUrl("https://example.com") }
                    }
                    wv
                },
                onRelease = { wv ->
                    runCatching { controller.detach() }
                    runCatching { wv.destroy() }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(220.dp)
            )
        }
    }
}
