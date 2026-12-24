package ru.gureev

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Subject
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection

private val light = lightColorScheme(
    primary = Color(0xFFA44300), onPrimary = Color.White, primaryContainer = Color(0xFFFFE2C7),
    onPrimaryContainer = Color(0xFF4A2100), secondary = Color(0xFF2B3D6B), onSecondary = Color.White,
    secondaryContainer = Color(0xFFE0E7FF), onSecondaryContainer = Color(0xFF162146),
    background = Color(0xFFF5F6FA), surface = Color(0xFFFCFCFF), surfaceVariant = Color(0xFFE8EAF3),
    onBackground = Color(0xFF162146), onSurface = Color(0xFF162146), onSurfaceVariant = Color(0xFF48526B),
    outline = Color(0xFF6D7893), outlineVariant = Color(0xFFD5DBEB),
    inverseSurface = Color(0xFF2B3D6B), inverseOnSurface = Color(0xFFF5F6FA), inversePrimary = Color(0xFFF3A053),
)
private val dark = darkColorScheme(
    primary = Color(0xFFF3A053), onPrimary = Color(0xFF351800), primaryContainer = Color(0xFF542B10),
    onPrimaryContainer = Color(0xFFFFE2C7), secondary = Color(0xFFB9C9F7), onSecondary = Color(0xFF162146),
    secondaryContainer = Color(0xFF2B3D6B), onSecondaryContainer = Color(0xFFE0E7FF),
    background = Color(0xFF0F172E), surface = Color(0xFF162146), surfaceVariant = Color(0xFF25345A),
    onBackground = Color(0xFFE5EAFF), onSurface = Color(0xFFE5EAFF), onSurfaceVariant = Color(0xFFB9C4E1),
    outline = Color(0xFF909CBD), outlineVariant = Color(0xFF39496F),
    inverseSurface = Color(0xFFE5EAFF), inverseOnSurface = Color(0xFF162146), inversePrimary = Color(0xFFA44300),
)

@Composable
internal fun launcherColors(theme: AppTheme) = when (theme) {
    AppTheme.SYSTEM -> if (isSystemInDarkTheme()) dark else light
    AppTheme.LIGHT -> light
    AppTheme.DARK -> dark
}

internal typealias BrowseFile = (String, String, (String) -> Unit) -> Unit

@Composable
internal fun LauncherScreen(
    state: UiState, model: MainViewModel, settingsTab: Boolean, selectSettings: (Boolean) -> Unit,
    visible: Boolean, tray: Boolean, minimize: () -> Unit, restart: () -> Unit, browse: BrowseFile,
) {
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(state.message, visible) {
        if (visible && state.message != null) {
            snackbar.showSnackbar(state.message, withDismissAction = true)
            model.clearMessage()
        }
    }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            Column(Modifier.background(MaterialTheme.colorScheme.surface)) {
                Header(model.elevated, tray && !state.exiting, !state.exiting, restart, minimize)
                TabRow(
                    selectedTabIndex = if (settingsTab) 1 else 0,
                    containerColor = MaterialTheme.colorScheme.surface,
                ) {
                    Tab(!settingsTab, { selectSettings(false) }, text = { Text(tr("Панель", "Dashboard")) },
                        icon = { Icon(Icons.Rounded.Dashboard, null, Modifier.size(19.dp)) })
                    Tab(settingsTab, { selectSettings(true) }, text = { Text(tr("Настройки", "Settings")) },
                        icon = { Icon(Icons.Rounded.Settings, null, Modifier.size(19.dp)) })
                }
            }
        },
    ) { inset ->
        if (settingsTab) {
            SettingsScreen(state, model, browse, Modifier.padding(inset))
        } else {
            val profileDialog = tr("Выберите профиль OpenVPN", "Select an OpenVPN profile")
            Dashboard(state, model, Modifier.padding(inset)) {
                browse(profileDialog, "ovpn") { path -> model.updateSettings { it.copy(profile = path) } }
            }
        }
    }
    state.credentials?.let { request ->
        key(request) { CredentialsDialog(request, model::stop, model::submitCredentials) }
    }
}

@Composable
private fun Header(elevated: Boolean, tray: Boolean, enabled: Boolean, restart: () -> Unit, minimize: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        val scheme = MaterialTheme.colorScheme
        Surface(color = scheme.primaryContainer, shape = RoundedCornerShape(13.dp)) {
            Box(Modifier.size(42.dp), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.VpnLock, null, Modifier.size(23.dp), tint = scheme.onPrimaryContainer)
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(appTitle, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Surface(
                shape = CircleShape,
                color = if (elevated) scheme.primaryContainer else scheme.surfaceVariant,
                contentColor = if (elevated) scheme.onPrimaryContainer else scheme.onSurfaceVariant,
            ) {
                Text(if (elevated) tr("Администратор", "Administrator") else tr("Обычные права", "Standard access"),
                    Modifier.padding(horizontal = 8.dp, vertical = 1.dp), style = MaterialTheme.typography.labelSmall)
            }
        }
        if (!elevated) {
            TextButton(onClick = restart, enabled = enabled, contentPadding = PaddingValues(horizontal = 8.dp)) {
                Text(tr("Как админ", "Run as admin"), maxLines = 1)
            }
        }
        IconButton(onClick = minimize, enabled = tray) { Icon(Icons.Rounded.Minimize, tr("Свернуть в трей", "Minimize to tray")) }
    }
}

@Composable
private fun Dashboard(state: UiState, model: MainViewModel, modifier: Modifier, browse: () -> Unit) {
    var logOpen by rememberSaveable { mutableStateOf(false) }
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(13.dp),
    ) {
        ConnectionCard(state, model::start, model::stop, model::resetConnection, model::restartConnection)
        SectionCard {
            SectionTitle(Icons.Rounded.FolderOpen, tr("Профиль OpenVPN", "OpenVPN profile"))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    state.settings.profile, {}, Modifier.weight(1f), readOnly = true, singleLine = true,
                    label = { Text(tr("Файл профиля", "Profile file")) }, placeholder = { Text(tr("Профиль не выбран", "No profile selected")) },
                )
                OutlinedButton(onClick = browse, enabled = state.canChangeProfile) { Text(tr("Выбрать .ovpn", "Select .ovpn")) }
            }
        }
        SectionCard {
            SectionTitle(Icons.Rounded.Bolt, tr("Быстрый запуск", "Quick launch"))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LaunchButton(Icons.Rounded.Terminal, tr("Запустить Codex CLI", "Launch Codex CLI"), state.canLaunch, model::launchCodex, Modifier.weight(1f))
                LaunchButton(Icons.AutoMirrored.Rounded.OpenInNew, tr("Запустить Orca", "Launch Orca"), state.canLaunch, model::launchOrca, Modifier.weight(1f))
            }
            LaunchButton(Icons.Rounded.Language, tr("Войти в Codex при отсутствии сессии", "Sign in to Codex if needed"), state.canLaunch,
                model::launchOAuth, Modifier.fillMaxWidth())
        }
        SectionCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) { SectionTitle(Icons.Rounded.Language, tr("Внешний IPv4", "Public IPv4")) }
                OutlinedButton(model::checkPublicIps, enabled = !state.exiting && !state.checkingPublicIp) {
                    Text(if (state.checkingPublicIp) tr("Проверяем…", "Checking…") else tr("Проверить IP", "Check IP"))
                }
            }
            val comparison = state.publicIps
            if (comparison != null) {
                SelectionContainer {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Box(Modifier.weight(1f)) { PublicIpResultView(tr("Напрямую", "Direct"), comparison.direct) }
                        Box(Modifier.weight(1f)) { PublicIpResultView(tr("Через прокси", "Through proxy"), comparison.proxied) }
                    }
                }
                val direct = comparison.direct.address
                val proxied = comparison.proxied?.address
                if (direct != null && proxied != null) {
                    Text(if (direct == proxied) tr("Внешние IPv4 совпадают.", "The public IPv4 addresses match.") else tr("Внешние IPv4 различаются.", "The public IPv4 addresses differ."),
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        SectionCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { SectionTitle(Icons.AutoMirrored.Rounded.Subject, tr("Журнал подключения", "Connection log")) }
                Text("${state.logs.size}", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                IconButton(onClick = { logOpen = !logOpen }) {
                    Icon(if (logOpen) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        if (logOpen) tr("Свернуть журнал", "Collapse log") else tr("Развернуть журнал", "Expand log"))
                }
            }
            AnimatedVisibility(logOpen) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val scroll = rememberScrollState()
                    LaunchedEffect(state.logs) { scroll.scrollTo(scroll.maxValue) }
                    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                        SelectionContainer {
                            Text(
                                state.logs.joinToString("\n").ifEmpty { tr("Записей пока нет.", "No log entries yet.") },
                                Modifier.fillMaxWidth().height(166.dp).verticalScroll(scroll).padding(10.dp),
                                fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                        TextButton(model::openLogs) { Text(tr("Папка логов", "Open log folder")) }
                        TextButton(model::clearLogs, enabled = state.logs.isNotEmpty()) { Text(tr("Очистить", "Clear")) }
                        TextButton({ copyText(state.logs.joinToString("\n")) }, enabled = state.logs.isNotEmpty()) {
                            Text(tr("Копировать логи", "Copy log"))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PublicIpResultView(label: String, result: PublicIpResult?) {
    Column {
        Text(label, style = MaterialTheme.typography.labelLarge)
        Text(result?.address ?: result?.error ?: tr("Подключите VPN", "Connect the VPN"),
            style = MaterialTheme.typography.bodySmall,
            color = if (result?.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            fontFamily = if (result?.address != null) FontFamily.Monospace else null,
        )
    }
}

@Composable
private fun ConnectionCard(state: UiState, start: () -> Unit, stop: () -> Unit, reset: () -> Unit, restart: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Card(colors = CardDefaults.cardColors(containerColor = scheme.primaryContainer, contentColor = scheme.onPrimaryContainer),
        shape = RoundedCornerShape(22.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(tr("VPN-подключение", "VPN connection"), style = MaterialTheme.typography.titleLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        val indicator = when (state.status) {
                            VpnStatus.CONNECTED -> scheme.primary
                            VpnStatus.ERROR -> scheme.error
                            VpnStatus.CONNECTING, VpnStatus.STOPPING -> scheme.secondary
                            VpnStatus.DISCONNECTED -> scheme.outline
                        }
                        Box(Modifier.size(8.dp).background(indicator, CircleShape))
                        Text(statusLabel(state.status, LocalAppLanguage.current), style = MaterialTheme.typography.labelMedium)
                    }
                }
                val stopping = state.status in listOf(VpnStatus.CONNECTING, VpnStatus.CONNECTED, VpnStatus.STOPPING)
                Button(
                    onClick = if (stopping) stop else start,
                    enabled = if (stopping) state.canStop else state.canStart,
                    colors = if (stopping) ButtonDefaults.buttonColors(containerColor = scheme.error, contentColor = scheme.onError)
                    else ButtonDefaults.buttonColors(),
                ) {
                    Icon(if (stopping) Icons.Rounded.Stop else Icons.Rounded.PowerSettingsNew, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (stopping) tr("Остановить", "Stop") else tr("Подключить", "Connect"))
                }
            }
            if (state.recovering || state.status == VpnStatus.CONNECTING || state.status == VpnStatus.STOPPING) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr("Локальный прокси", "Local proxy"), style = MaterialTheme.typography.labelLarge)
                Text(when (state.proxyStatus) {
                    ProxyStatus.STOPPED -> tr("Остановлен", "Stopped")
                    ProxyStatus.STARTING -> tr("Запускается…", "Starting…")
                    ProxyStatus.LISTENING -> tr("Слушает", "Listening")
                    ProxyStatus.ERROR -> tr("Ошибка", "Error")
                }, style = MaterialTheme.typography.bodyMedium,
                    color = if (state.proxyStatus == ProxyStatus.ERROR) scheme.error else scheme.onPrimaryContainer)
            }
            state.connection?.let { connection ->
                HorizontalDivider(color = scheme.onPrimaryContainer.copy(alpha = 0.18f))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Telemetry("IPv4 VPN", connection.vpnIp)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Telemetry(tr("Прокси", "Proxy"), connection.proxy)
                        IconButton({ copyText(connection.proxy) }, Modifier.size(34.dp)) {
                            Icon(Icons.Rounded.ContentCopy, tr("Копировать прокси", "Copy proxy address"), Modifier.size(16.dp))
                        }
                    }
                    Telemetry(tr("Время", "Uptime"), state.uptime)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(reset, enabled = state.canRecover) { Text(tr("Сбросить сеанс", "Reset session")) }
                FilledTonalButton(restart, enabled = state.canRecover && state.settings.profile.isNotBlank()) {
                    Text(tr("Переподключить", "Reconnect"))
                }
            }
        }
    }
}

@Composable
private fun Telemetry(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall)
        Text(value, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun LaunchButton(icon: ImageVector, label: String, enabled: Boolean, launch: () -> Unit, modifier: Modifier) {
    FilledTonalButton(onClick = launch, enabled = enabled, modifier = modifier, contentPadding = PaddingValues(horizontal = 10.dp)) {
        Icon(icon, null, Modifier.size(17.dp))
        Spacer(Modifier.width(6.dp))
        Text(label)
    }
}

@Composable
private fun CredentialsDialog(request: VpnCredentials, cancel: () -> Unit, submit: (String, String) -> Unit) {
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = cancel,
        title = { Text(tr("Вход в OpenVPN", "OpenVPN sign-in")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (request.needsUsername) {
                    OutlinedTextField(username, { username = it }, label = { Text(tr("Имя пользователя", "Username")) }, singleLine = true)
                }
                OutlinedTextField(password, { password = it }, label = { Text(tr("Пароль", "Password")) }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation())
            }
        },
        confirmButton = {
            Button({ submit(username, password) }, enabled = password.isNotEmpty() && (!request.needsUsername || username.isNotBlank())) {
                Text(tr("Войти", "Sign in"))
            }
        },
        dismissButton = { TextButton(cancel) { Text(tr("Отмена", "Cancel")) } },
    )
}

@Composable
internal fun SectionCard(content: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(
        modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
internal fun SectionTitle(icon: ImageVector, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
        Text(label, style = MaterialTheme.typography.titleSmall)
    }
}

internal fun statusLabel(status: VpnStatus, language: AppLanguage) = when (status) {
    VpnStatus.DISCONNECTED -> language.text("Отключено", "Disconnected")
    VpnStatus.CONNECTING -> language.text("Подключаемся…", "Connecting…")
    VpnStatus.CONNECTED -> language.text("Подключено", "Connected")
    VpnStatus.STOPPING -> language.text("Останавливаем…", "Stopping…")
    VpnStatus.ERROR -> language.text("Ошибка", "Error")
}

private fun copyText(value: String) {
    runCatching { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(value), null) }
}
