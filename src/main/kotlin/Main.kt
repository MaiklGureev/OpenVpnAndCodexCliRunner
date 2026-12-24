package ru.gureev

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.loadImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import kotlinx.coroutines.delay
import java.awt.Dimension
import java.awt.EventQueue
import java.awt.SystemTray
import java.time.Duration
import kotlin.system.exitProcess

internal const val appTitle = "OpenVPN Split Launcher"

fun main(args: Array<String>) {
    Thread.setDefaultUncaughtExceptionHandler { thread, problem ->
        ApplicationLog.failure("Необработанная ошибка в потоке ${thread.name}.", problem)
    }
    try {
        val handoff = "--after-elevation" in args && WindowsApps.isElevated()
        val timeout = if (handoff) Duration.ofSeconds(30) else Duration.ZERO
        LauncherInstance.open(appDataDirectory(), timeout)?.use { launchDesktop(args, it) }
    } catch (problem: Throwable) {
        ApplicationLog.failure("Не удалось запустить $appTitle.", problem)
        exitProcess(1)
    }
}

private fun launchDesktop(args: Array<String>, instance: LauncherInstance) = application {
    val model = remember { MainViewModel() }
    val state by model.state.collectAsState()
    val traySupported = remember { SystemTray.isSupported() }
    val windowState = rememberWindowState(width = 520.dp, height = 640.dp)
    var windowVisible by remember {
        mutableStateOf("--show" in args || !traySupported || !model.state.value.settings.startInTray)
    }
    var settingsTab by rememberSaveable { mutableStateOf(false) }
    var activation by remember { mutableIntStateOf(0) }
    val showWindow = {
        windowVisible = true
        windowState.isMinimized = false
        activation++
        Unit
    }
    val connected = state.status == VpnStatus.CONNECTED
    val trayIcon = remember(connected) { TrayStatusIcon(connected) }
    val windowIcon = remember {
        TrayStatusIcon::class.java.getResourceAsStream("/launcher-icon.png")?.use {
            BitmapPainter(loadImageBitmap(it))
        }
    }
    val exit = { model.exit(::exitApplication) }

    LaunchedEffect(Unit) { model.startOnLaunch() }
    LaunchedEffect(state.credentials) { if (state.credentials != null) showWindow() }
    LaunchedEffect(instance) {
        while (true) {
            if (instance.takeActivationRequest()) showWindow()
            delay(250)
        }
    }

    Window(
        title = appTitle, state = windowState, visible = windowVisible, icon = windowIcon,
        onCloseRequest = {
            if (traySupported && state.settings.closeToTray && !state.exiting) windowVisible = false else exit()
        },
    ) {
        val owner = window
        SideEffect { owner.minimumSize = Dimension(440, 470) }
        LaunchedEffect(windowVisible, activation) {
            if (windowVisible) EventQueue.invokeLater { owner.toFront(); owner.requestFocus() }
        }
        CompositionLocalProvider(LocalAppLanguage provides state.settings.language) {
            MaterialTheme(colorScheme = launcherColors(state.settings.theme)) {
                LauncherScreen(
                    state, model, settingsTab, { settingsTab = it }, windowVisible,
                    { model.restartElevated(::exitApplication) },
                    browse = { label, extension, onPicked -> FileDialogPicker.open(owner, label, extension)?.let(onPicked) },
                )
            }
        }
    }
    if (traySupported) {
        val language = state.settings.language
        Tray(trayIcon, tooltip = "$appTitle · ${statusLabel(state.status, language)}", onAction = showWindow) {
            Item(language.text("Открыть окно", "Open window"), onClick = showWindow)
            Separator()
            Item(
                if (state.canStop || state.status == VpnStatus.STOPPING) language.text("Остановить", "Stop") else language.text("Подключить", "Connect"),
                enabled = state.canStart || state.canStop,
                onClick = { if (state.canStop) model.stop() else model.start() },
            )
            Item(language.text("Запустить Codex CLI", "Launch Codex CLI"), enabled = state.canLaunch, onClick = model::launchCodex)
            Item(language.text("Запустить Orca", "Launch Orca"), enabled = state.canLaunch, onClick = model::launchOrca)
            Separator()
            Item(language.text("Выход", "Exit"), enabled = !state.exiting, onClick = exit)
        }
    }
}

private class TrayStatusIcon(private val connected: Boolean) : Painter() {
    override val intrinsicSize = Size(32f, 32f)
    override fun DrawScope.onDraw() {
        val radius = size.minDimension / 2f
        val color = if (connected) Color(0xFFED7F22) else Color(0xFF69758F)
        val ring = if (connected) Color(0xFF162146) else Color.White
        drawCircle(color, radius * 0.94f)
        drawCircle(ring, radius * 0.52f)
        drawCircle(color, radius * 0.32f)
    }
}
