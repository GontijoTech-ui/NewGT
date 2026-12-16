package com.gtstore

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.gtstore.agent.AgentScreen
import com.gtstore.agent.FormiguinhaRunManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class GTStoreScreen {
    DASHBOARD,
    CATALOGO,
    CATALOGO_CADASTRADO,
    AGENTE,
    ADMIN,
    CONFIGURACOES
}

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableEdgeToEdge()

        AppLogger.init(this)
        AgentScheduler.disable(applicationContext)

        CoroutineScope(Dispatchers.IO).launch {
            try {
                delay(3000)
                val catManager = CatalogManager(applicationContext)
                val localItems = catManager.getAll()
                if (localItems.isNotEmpty() && AdminSecurityStore.isWorkerConfigured(applicationContext)) {
                    WorkerAdminClient.publishCatalogAndPurge(applicationContext, localItems, catManager)
                }
            } catch (_: Throwable) {
            }
        }

        setContent {
            val agentUiState by FormiguinhaRunManager.state.collectAsState()

            DisposableEffect(agentUiState.running) {
                if (agentUiState.running) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
                onDispose {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }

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
            onBack = { currentScreen = GTStoreScreen.DASHBOARD },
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
