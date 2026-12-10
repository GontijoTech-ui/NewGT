package com.gtstore.agent

import android.webkit.WebView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.gtstore.PureBlack
import com.gtstore.RedAccent
import com.gtstore.TextMuted
import com.gtstore.TextWhite
import kotlinx.coroutines.CompletableDeferred

@Composable
fun AgentScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }

    var testInput by remember { mutableStateOf("") }
    var initError by remember { mutableStateOf<String?>(null) }

    val controller = remember(appContext) {
        runCatching {
            BrowserController(appContext) { _, _ ->
                CompletableDeferred<Boolean>().apply { complete(false) }.await()
            }
        }.getOrElse { ex ->
            initError = "Erro ao criar BrowserController: ${ex.javaClass.simpleName}: ${ex.message}"
            null
        }
    }

    DisposableEffect(controller) {
        onDispose {
            runCatching { controller?.detach() }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(PureBlack)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "TESTE AGENTE (BROWSER + WEBVIEW)",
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
                    runCatching {
                        WebView(ctx).also { wv ->
                            controller.attach(wv)
                        }
                    }.getOrElse { ex ->
                        initError = "Erro no WebView/attach: ${ex.javaClass.simpleName}: ${ex.message}"
                        WebView(ctx)
                    }
                },
                onRelease = {
                    runCatching { controller.detach() }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(220.dp)
            )
        }
    }
}
