package com.gtstore

import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Window
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.gtstore.agent.AgentScreen
import com.gtstore.agent.FormiguinhaRunManager
import com.gtstore.agent.FormiguinhaUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

enum class GTStoreScreen {
    DASHBOARD,
    CATALOGO,
    CATALOGO_CADASTRADO,
    AGENTE,
    ADMIN,
    CONFIGURACOES
}

private const val OLED_SAVER_INACTIVITY_MS = 60_000L
private const val OLED_SAVER_SHIFT_INTERVAL_MS = 120_000L

class MainActivity : ComponentActivity() {

    companion object {
        private val startupSyncScheduled = AtomicBoolean(false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        super.onCreate(savedInstanceState)

        actionBar?.hide()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        enableEdgeToEdge()

        AppLogger.init(this)
        AgentScheduler.disable(applicationContext)

        if (startupSyncScheduled.compareAndSet(false, true)) {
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
        }

        setContent {
            val agentUiState by FormiguinhaRunManager.state.collectAsState()
            var lastInteractionElapsedMs by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
            var screenSaverActive by remember { mutableStateOf(false) }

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

            LaunchedEffect(agentUiState.running) {
                if (!agentUiState.running) {
                    screenSaverActive = false
                    return@LaunchedEffect
                }
                lastInteractionElapsedMs = SystemClock.elapsedRealtime()
                screenSaverActive = false
                while (isActive) {
                    if (!screenSaverActive &&
                        SystemClock.elapsedRealtime() - lastInteractionElapsedMs >= OLED_SAVER_INACTIVITY_MS
                    ) {
                        screenSaverActive = true
                    }
                    delay(1_000L)
                }
            }

            DisposableEffect(screenSaverActive) {
                val attrs = window.attributes
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                if (screenSaverActive) {
                    attrs.screenBrightness = 0.01f
                    window.attributes = attrs
                    controller.systemBarsBehavior =
                        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    controller.hide(WindowInsetsCompat.Type.systemBars())
                } else {
                    attrs.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                    window.attributes = attrs
                    controller.show(WindowInsetsCompat.Type.systemBars())
                }
                onDispose {
                    val restoreAttrs = window.attributes
                    restoreAttrs.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                    window.attributes = restoreAttrs
                    WindowCompat.getInsetsController(window, window.decorView)
                        .show(WindowInsetsCompat.Type.systemBars())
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
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(PureBlack)
                        .pointerInput(agentUiState.running, screenSaverActive) {
                            if (agentUiState.running && !screenSaverActive) {
                                awaitPointerEventScope {
                                    while (true) {
                                        awaitPointerEvent(PointerEventPass.Initial)
                                        lastInteractionElapsedMs = SystemClock.elapsedRealtime()
                                    }
                                }
                            }
                        }
                ) {
                    Surface(
                        modifier = Modifier
                            .fillMaxSize()
                            .safeDrawingPadding(),
                        color = PureBlack
                    ) {
                        GTStoreApp()
                    }

                    if (agentUiState.running && screenSaverActive) {
                        OledBurnInScreenSaver(
                            uiState = agentUiState,
                            onWake = {
                                screenSaverActive = false
                                lastInteractionElapsedMs = SystemClock.elapsedRealtime()
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun OledBurnInScreenSaver(
    uiState: FormiguinhaUiState,
    onWake: () -> Unit
) {
    var positionSlot by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        while (isActive) {
            delay(OLED_SAVER_SHIFT_INTERVAL_MS)
            positionSlot = (positionSlot + 1) % 6
        }
    }

    BackHandler(enabled = true) {
        onWake()
    }

    val anchorAlignment = when (positionSlot) {
        0 -> Alignment.TopStart
        1 -> Alignment.CenterEnd
        2 -> Alignment.BottomStart
        3 -> Alignment.TopEnd
        4 -> Alignment.CenterStart
        else -> Alignment.BottomEnd
    }

    val progress = uiState.progress
    val isUpdateMode = uiState.activeMode.contains("Atualizador", ignoreCase = true)
    val statusText = when {
        progress != null && isUpdateMode ->
            "PKGs: ${progress.capturedPkgs}  |  Orig. ${progress.postIndexOnPage}/${progress.totalPostsOnPage.coerceAtLeast(1)}  |  Rodando..."
        progress != null ->
            "PKGs: ${progress.capturedPkgs}  |  Pág. ${progress.pageNumber}  |  Rodando..."
        else ->
            "PKGs: 0  |  Rodando..."
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .testTag("oled_screen_saver_overlay")
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = { onWake() }
                )
            }
            .padding(horizontal = 28.dp, vertical = 56.dp),
        contentAlignment = anchorAlignment
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = statusText,
                color = Color(0xFF3A3A3A),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = "Toque duplo para exibir a tela",
                color = Color(0xFF242424),
                fontSize = 11.sp
            )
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
