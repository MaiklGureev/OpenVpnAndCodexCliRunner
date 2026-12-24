package ru.gureev

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Widgets
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun SettingsScreen(state: UiState, model: MainViewModel, browse: BrowseFile, modifier: Modifier) {
    val settings = state.settings
    var port by rememberSaveable(settings.proxyPort) { mutableStateOf(settings.proxyPort.toString()) }
    var dns by rememberSaveable(settings.dns) { mutableStateOf(settings.dns) }
    val portValid = port.toIntOrNull()?.let { it in 1024..65535 } == true
    val dnsValid = ipv4Literal(dns)?.isUnicastTarget() == true
    val enabled = !state.exiting
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(13.dp)) {
        SectionCard {
            SectionTitle(Icons.Rounded.Palette, tr("Оформление", "Appearance"))
            Text(tr("Тема", "Theme"), style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((theme, title) in listOf(
                    AppTheme.SYSTEM to tr("Системная", "System"),
                    AppTheme.LIGHT to tr("Светлая", "Light"),
                    AppTheme.DARK to tr("Тёмная", "Dark"),
                )) {
                    FilterChip(settings.theme == theme, { model.updateSettings { it.copy(theme = theme) } },
                        label = { Text(title) }, enabled = enabled)
                }
            }
            Text(tr("Язык интерфейса", "Interface language"), style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(settings.language == AppLanguage.RUSSIAN,
                    { model.updateSettings { it.copy(language = AppLanguage.RUSSIAN) } },
                    label = { Text("Русский") }, enabled = enabled)
                FilterChip(settings.language == AppLanguage.ENGLISH,
                    { model.updateSettings { it.copy(language = AppLanguage.ENGLISH) } },
                    label = { Text("English") }, enabled = enabled)
            }
        }
        SectionCard {
            SectionTitle(Icons.Rounded.Lan, tr("Сеть и прокси", "Network and proxy"))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = port, onValueChange = { value ->
                        if (value.length <= 5 && value.all { it in '0'..'9' }) {
                            port = value
                            value.toIntOrNull()?.takeIf { it in 1024..65535 }?.let { number ->
                                model.updateSettings { it.copy(proxyPort = number) }
                            }
                        }
                    },
                    label = { Text(tr("HTTP-порт прокси", "HTTP proxy port")) }, modifier = Modifier.weight(1f), singleLine = true,
                    enabled = enabled, isError = !portValid, supportingText = { Text("1024–65535") },
                )
                OutlinedTextField(
                    value = dns, onValueChange = { value ->
                        if (value.length <= 15 && value.all { it == '.' || it in '0'..'9' }) {
                            dns = value
                            if (ipv4Literal(value)?.isUnicastTarget() == true) model.updateSettings { it.copy(dns = value) }
                        }
                    },
                    label = { Text(tr("DNS через VPN", "DNS through VPN")) }, modifier = Modifier.weight(1.35f), singleLine = true,
                    enabled = enabled, isError = !dnsValid,
                    supportingText = { if (!dnsValid) Text(tr("Введите IPv4-адрес", "Enter an IPv4 address")) },
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (server in listOf("1.1.1.1", "8.8.8.8", "9.9.9.9")) {
                    FilterChip(dns == server, {
                        dns = server
                        model.updateSettings { it.copy(dns = server) }
                    }, label = { Text(server) }, enabled = enabled)
                }
            }
            if (state.connection != null) Text(tr("Новые параметры сети вступят в силу при следующем подключении.", "Network changes apply the next time you connect."),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            ToggleRow(tr("Подключаться при запуске", "Connect on startup"), settings.autoConnect, enabled) { on ->
                model.updateSettings { it.copy(autoConnect = on) }
            }
        }
        SectionCard {
            SectionTitle(Icons.Rounded.Apps, tr("Приложения", "Applications"))
            val openVpnDialog = tr("Выберите openvpn.exe", "Select openvpn.exe")
            val orcaDialog = tr("Выберите Orca.exe", "Select Orca.exe")
            ExecutableField("openvpn.exe", settings.openVpnPath, enabled && state.installation == null,
                { value -> model.updateSettings { it.copy(openVpnPath = value) } },
                { browse(openVpnDialog, "exe") { path -> model.updateSettings { it.copy(openVpnPath = path) } } },
            )
            if (state.installation != null || !OpenVpnInstaller.executableExists(settings.openVpnPath)) {
                val stage = state.installation
                Text(when (stage) {
                    InstallStage.DOWNLOADING -> tr("Загрузка с сайта OpenVPN…", "Downloading from OpenVPN…")
                    InstallStage.VERIFYING -> tr("Проверка подписи OpenVPN Inc.…", "Verifying the OpenVPN Inc. signature…")
                    InstallStage.INSTALLING -> tr("Завершите установку в окне Windows Installer.", "Finish setup in the Windows Installer window.")
                    null -> tr("Укажите openvpn.exe или установите OpenVPN Community вместе с драйвером.",
                        "Select openvpn.exe or install OpenVPN Community with its driver.")
                }, style = MaterialTheme.typography.bodySmall)
                if (stage != null) LinearProgressIndicator(Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(model::installOpenVpn,
                        enabled = enabled && state.canChangeProfile && stage == null) {
                        Text(tr("Найти или установить", "Find or install OpenVPN"))
                    }
                    TextButton(model::openOpenVpnWebsite, enabled = enabled) {
                        Text(tr("Сайт OpenVPN", "OpenVPN website"))
                    }
                }
            }
            ExecutableField("Orca.exe", settings.orcaPath, enabled,
                { value -> model.updateSettings { it.copy(orcaPath = value) } },
                { browse(orcaDialog, "exe") { path -> model.updateSettings { it.copy(orcaPath = path) } } },
            )
            Text(tr("Терминал для Codex CLI", "Terminal for Codex CLI"), style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((terminal, title) in listOf(Terminal.WINDOWS_TERMINAL to "Windows Terminal", Terminal.POWERSHELL to "PowerShell")) {
                    FilterChip(settings.terminal == terminal, { model.updateSettings { it.copy(terminal = terminal) } },
                        label = { Text(title) }, enabled = enabled)
                }
            }
        }
        SectionCard {
            SectionTitle(Icons.Rounded.Widgets, tr("Трей и окно", "Tray and window"))
            ToggleRow(tr("Сворачивать в трей при закрытии", "Minimize to tray on close"), settings.closeToTray, enabled) { on ->
                model.updateSettings { it.copy(closeToTray = on) }
            }
            ToggleRow(tr("Запускать свёрнутым в трей", "Start minimized to tray"), settings.startInTray, enabled) { on ->
                model.updateSettings { it.copy(startInTray = on) }
            }
        }
        SectionCard {
            SectionTitle(Icons.Rounded.Info, tr("Как это работает", "How it works"))
            Text(tr(
                "Лаунчер запускает OpenVPN и поднимает локальный HTTP-прокси. Прокси отправляет HTTP, HTTPS и DNS через VPN-адаптер. Windows предпочитает основной маршрут для обычных приложений.",
                "The launcher starts OpenVPN and opens a local HTTP proxy. The proxy sends HTTP, HTTPS and DNS through the VPN adapter. Windows prefers the primary route for ordinary apps.",
            ), style = MaterialTheme.typography.bodyMedium)
            Text(tr("Как запустить", "Getting started"), style = MaterialTheme.typography.titleSmall)
            Text(tr(
                "Выберите полный профиль .ovpn на панели, запустите лаунчер от администратора и нажмите «Подключить». Затем откройте Orca или Codex CLI кнопкой на панели. Перед запуском закройте окно Orca. Фоновые процессы Orca лаунчер завершит автоматически.",
                "Select a complete .ovpn profile on the Dashboard, run the launcher as administrator and click Connect. Launch Orca or Codex CLI from the Dashboard. Close the Orca window first. The launcher stops existing background Orca processes automatically.",
            ), style = MaterialTheme.typography.bodyMedium)
            val proxyAddress = state.connection?.proxy ?: "http://127.0.0.1:${settings.proxyPort}"
            Text(tr("Адрес HTTP-прокси для ручной настройки", "HTTP proxy address for manual setup"),
                style = MaterialTheme.typography.labelLarge)
            Text(proxyAddress, style = MaterialTheme.typography.bodyMedium)
        }
        SectionCard {
            SectionTitle(Icons.Rounded.Info, tr("Системные требования", "System requirements"))
            Text(tr("Windows 10 или 11, x64. Java 21 включена в сборку.",
                "Windows 10 or 11, x64. The distribution includes Java 21."), style = MaterialTheme.typography.bodyMedium)
            Text(tr(
                "OpenVPN Community с сетевым драйвером, действующий профиль .ovpn, доступ к VPN-серверу и права администратора для подключения.",
                "OpenVPN Community with its network driver, a valid .ovpn profile, access to the VPN server and administrator rights to connect.",
            ), style = MaterialTheme.typography.bodyMedium)
            Text(tr(
                "Для быстрого запуска установите Orca или Codex CLI. Команда codex должна быть в PATH. Для входа из лаунчера потребуется Edge или Chrome.",
                "Install Orca or Codex CLI to use quick launch. The codex command must be on PATH. Signing in from the launcher requires Edge or Chrome.",
            ), style = MaterialTheme.typography.bodyMedium)
        }
        OutlinedButton(
            onClick = {
                val defaults = AppSettings.defaults()
                port = defaults.proxyPort.toString()
                dns = defaults.dns
                model.resetSettings()
            },
            enabled = enabled && state.canChangeProfile && state.installation == null,
            modifier = Modifier.align(Alignment.End),
        ) { Text(tr("Сбросить по умолчанию", "Reset to defaults")) }
    }
}

@Composable
private fun ExecutableField(label: String, value: String, enabled: Boolean, change: (String) -> Unit, browse: () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(value, change, Modifier.weight(1f), label = { Text(label) }, singleLine = true, enabled = enabled)
        OutlinedButton(browse, enabled = enabled) { Text(tr("Обзор", "Browse")) }
    }
}

@Composable
private fun ToggleRow(title: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked, onChange, enabled = enabled)
    }
}
