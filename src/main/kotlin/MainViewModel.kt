package ru.gureev

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Desktop
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.format.DateTimeFormatter

internal data class UiState(
    val settings: AppSettings = AppSettings.defaults(),
    val status: VpnStatus = VpnStatus.DISCONNECTED,
    val connection: ConnectionInfo? = null,
    val credentials: VpnCredentials? = null,
    val logs: List<String> = emptyList(),
    val uptime: String = "00:00:00",
    val message: String? = null,
    val exiting: Boolean = false,
    val checkingPublicIp: Boolean = false,
    val publicIps: PublicIpComparison? = null,
    val installation: InstallStage? = null,
    val proxyStatus: ProxyStatus = ProxyStatus.STOPPED,
    val recovering: Boolean = false,
) {
    val canStart get() = !exiting && !recovering && installation == null && settings.profile.isNotBlank() &&
        status in listOf(VpnStatus.DISCONNECTED, VpnStatus.ERROR)
    val canStop get() = !exiting && !recovering && status in listOf(VpnStatus.CONNECTING, VpnStatus.CONNECTED)
    val canLaunch get() = !exiting && !recovering && status == VpnStatus.CONNECTED &&
        proxyStatus == ProxyStatus.LISTENING && connection != null
    val canChangeProfile get() = !exiting && !recovering && status in listOf(VpnStatus.DISCONNECTED, VpnStatus.ERROR)
    val canRecover get() = !exiting && !recovering && installation == null && status != VpnStatus.STOPPING
}

internal class MainViewModel(private val repository: SettingsRepository = SettingsRepository()) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val stateFlow = MutableStateFlow(UiState())
    val state = stateFlow.asStateFlow()
    val elevated = runCatching(WindowsApps::isElevated).getOrDefault(false)
    private data class SaveRequest(val settings: AppSettings, val completion: CompletableDeferred<Result<Unit>>? = null)

    private val pendingSettings = Channel<SaveRequest>(Channel.CONFLATED)
    private val launcher = AppLauncher(::log)
    private val vpn = OpenVpnManager(::setStatus, { prompt -> stateFlow.update { it.copy(credentials = prompt) } }, ::log) { proxy ->
        stateFlow.update { it.copy(proxyStatus = proxy) }
    }
    private var recoveryJob: Job? = null
    private val writer = scope.launch(Dispatchers.IO) {
        for (request in pendingSettings) {
            val result = runCatching { repository.save(request.settings) }
            if (request.completion != null) request.completion.complete(result)
            else result.onFailure { notifyUser("Не удалось сохранить настройки: ${it.message}") }
        }
    }

    init {
        log("$appTitle ${System.getProperty("jpackage.app-version").orEmpty()} · PID ${ProcessHandle.current().pid()} · " +
            "Windows ${System.getProperty("os.version")} · " +
            "Java ${System.getProperty("java.version")} · администратор: ${if (elevated) "да" else "нет"}")
        runCatching { repository.load() }.onSuccess { saved -> stateFlow.update { it.copy(settings = saved) } }
            .onFailure { notifyUser("Не удалось прочитать настройки: ${it.message}") }
        scope.launch {
            while (true) {
                stateFlow.update { current ->
                    val seconds = current.connection?.let { Duration.between(it.since, Instant.now()).seconds }
                        ?.coerceAtLeast(0) ?: 0
                    current.copy(uptime = "%02d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60))
                }
                delay(500)
            }
        }
    }

    fun updateSettings(update: (AppSettings) -> AppSettings) {
        val current = state.value
        if (current.exiting) return
        val settings = update(current.settings)
        if (settings == current.settings) return
        stateFlow.update { it.copy(settings = settings) }
        pendingSettings.trySend(SaveRequest(settings))
    }

    fun resetSettings() = updateSettings { AppSettings.defaults() }

    fun installOpenVpn() {
        val current = state.value
        if (!current.canChangeProfile || current.installation != null ||
            OpenVpnInstaller.executableExists(current.settings.openVpnPath)) return
        val language = current.settings.language
        stateFlow.update { it.copy(installation = InstallStage.DOWNLOADING) }
        scope.launch {
            try {
                val (executable, restartRequired) = withContext(Dispatchers.IO) {
                    val found = AppSettings.detectOpenVpn()
                    if (OpenVpnInstaller.executableExists(found)) found to false
                    else {
                        val restart = OpenVpnInstaller.install(language) { stage ->
                            stateFlow.update { it.copy(installation = stage) }
                        }
                        AppSettings.detectOpenVpn() to restart
                    }
                }
                if (OpenVpnInstaller.executableExists(executable)) {
                    updateSettings { it.copy(openVpnPath = executable) }
                    notifyUser(if (restartRequired) {
                        language.text("OpenVPN найден. Перезагрузите Windows перед подключением.",
                            "OpenVPN is ready. Restart Windows before connecting.")
                    } else language.text("Путь к OpenVPN сохранён.", "The OpenVPN path was saved."))
                } else {
                    notifyUser(language.text("Укажите расположение openvpn.exe после установки.",
                        "Select the location of openvpn.exe after setup."))
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val title = language.text("Не удалось установить OpenVPN.", "OpenVPN setup did not complete.")
                notifyUser("$title ${failure.message.orEmpty()}")
            } finally {
                stateFlow.update { it.copy(installation = null) }
            }
        }
    }

    fun openOpenVpnWebsite() {
        val language = state.value.settings.language
        scope.launch(Dispatchers.IO) {
            runCatching { Desktop.getDesktop().browse(OpenVpnInstaller.website) }
                .onFailure {
                    notifyUser(language.text("Не удалось открыть сайт OpenVPN.", "Could not open the OpenVPN website."))
                }
        }
    }

    fun start() {
        val current = state.value
        if (!current.canStart) return
        val language = current.settings.language
        if (!OpenVpnInstaller.executableExists(current.settings.openVpnPath)) {
            notifyUser(language.text("Откройте настройки, чтобы найти или установить OpenVPN.",
                "Open Settings to find or install OpenVPN."))
            return
        }
        if (!elevated) {
            val error = language.text("Перезапустите приложение от администратора, чтобы подключить OpenVPN.",
                "Restart the launcher as administrator to connect OpenVPN.")
            setStatus(VpnStatus.ERROR, null)
            notifyUser(error)
            return
        }
        val runVpn = vpn.prepare(current.settings) ?: return
        setStatus(VpnStatus.CONNECTING, null)
        scope.launch(Dispatchers.IO) { runVpn() }
    }

    fun stop() {
        if (state.value.canStop) vpn.stop()
    }

    fun startOnLaunch() {
        val autoConnect = state.value.settings.autoConnect
        if (elevated && vpn.hasRecoveryRecord()) recoverConnection(restart = autoConnect)
        else if (autoConnect) start()
    }

    fun resetConnection() = recoverConnection(restart = false)
    fun restartConnection() = recoverConnection(restart = true)

    private fun recoverConnection(restart: Boolean) {
        val current = state.value
        if (!current.canRecover) return
        val language = current.settings.language
        stateFlow.update { it.copy(recovering = true) }
        recoveryJob = scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    vpn.stopAndWait()
                    vpn.recover()
                }
                setStatus(VpnStatus.DISCONNECTED, null)
                stateFlow.update { it.copy(proxyStatus = ProxyStatus.STOPPED, message = null) }
                log(language.text("Сеанс VPN сброшен.", "VPN session reset."))
            } catch (problem: Exception) {
                setStatus(VpnStatus.ERROR, null)
                notifyUser(problem.message ?: language.text("Сброс соединения не завершён.", "Connection reset did not complete."))
                return@launch
            } finally {
                stateFlow.update { it.copy(recovering = false) }
            }
            if (restart) start()
        }
    }

    fun launchCodex() = launchApp { info, settings -> launcher.codex(info, settings.terminal) }
    fun launchOrca() = launchApp { info, settings -> launcher.orca(info, settings.orcaPath) }
    fun launchOAuth() = launchApp { info, settings -> launcher.oauth(info, settings.terminal) }

    fun checkPublicIps() {
        val current = state.value
        if (current.exiting || current.checkingPublicIp) return
        val connection = current.connection
        stateFlow.update { it.copy(checkingPublicIp = true, publicIps = null) }
        scope.launch {
            try {
                val checker = PublicIpCheck(language = current.settings.language)
                val direct = async(Dispatchers.IO) { checker.lookup() }
                val proxied = connection?.let { active -> async(Dispatchers.IO) { checker.lookup(active.port) } }
                val result = PublicIpComparison(direct.await(), proxied?.await())
                stateFlow.update { state ->
                    if (state.connection == connection) state.copy(publicIps = result) else state
                }
            } finally {
                stateFlow.update { it.copy(checkingPublicIp = false) }
            }
        }
    }

    private fun launchApp(action: (ConnectionInfo, AppSettings) -> Unit) {
        val current = state.value
        val info = current.connection ?: return
        if (!current.canLaunch) return
        scope.launch(Dispatchers.IO) {
            if (state.value.connection == info && state.value.canLaunch) {
                runCatching { action(info, current.settings) }
                    .onFailure { notifyUser(it.message ?: "Не удалось запустить приложение.") }
            }
        }
    }

    fun submitCredentials(username: String, password: String) {
        scope.launch(Dispatchers.IO) {
            runCatching { vpn.submitCredentials(username, password) }
                .onFailure { notifyUser(it.message ?: "Не удалось передать учётные данные.") }
        }
    }

    fun clearLogs() = stateFlow.update { it.copy(logs = emptyList()) }
    fun clearMessage() = stateFlow.update { it.copy(message = null) }

    fun openLogs() {
        scope.launch(Dispatchers.IO) {
            runCatching { Desktop.getDesktop().open(Files.createDirectories(ApplicationLog.directory).toFile()) }
                .onFailure { notifyUser("Журнал: ${ApplicationLog.directory}") }
        }
    }

    fun exit(done: () -> Unit) = finish(restart = false, done)
    fun restartElevated(done: () -> Unit) = finish(restart = true, done)

    private fun finish(restart: Boolean, done: () -> Unit) {
        if (state.value.exiting) return
        stateFlow.update { it.copy(exiting = true) }
        scope.launch {
            recoveryJob?.join()
            if (restart) {
                val completed = CompletableDeferred<Result<Unit>>()
                pendingSettings.send(SaveRequest(state.value.settings, completed))
                val result = runCatching {
                    completed.await().getOrThrow()
                    withContext(Dispatchers.IO) { WindowsApps.restartElevated() }
                }
                if (result.isFailure) {
                    stateFlow.update { it.copy(exiting = false) }
                    notifyUser(result.exceptionOrNull()?.message ?: "Не удалось перезапустить приложение.")
                    return@launch
                }
            }
            pendingSettings.close()
            writer.join()
            val closed = withContext(Dispatchers.IO) { runCatching { vpn.close() } }
            if (closed.isFailure) {
                log(closed.exceptionOrNull()?.message ?: "Не удалось дождаться остановки OpenVPN.")
            }
            log(if (restart) "Перезапуск от администратора." else "Выход из приложения.")
            done()
            scope.cancel()
        }
    }

    private fun setStatus(status: VpnStatus, connection: ConnectionInfo?) =
        stateFlow.update { state ->
            state.copy(status = status, connection = connection, uptime = "00:00:00",
                publicIps = state.publicIps.takeIf { state.connection == connection })
        }

    private fun notifyUser(message: String) {
        log(message)
        stateFlow.update { it.copy(message = message) }
    }

    private fun log(message: String) {
        val safe = redactLog(message)
        ApplicationLog.info(safe)
        val line = "${LocalTime.now().format(timeFormat)}  ${safe.take(2000)}"
        stateFlow.update { it.copy(logs = (it.logs + line).takeLast(500)) }
    }

    companion object {
        private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss")
    }
}
