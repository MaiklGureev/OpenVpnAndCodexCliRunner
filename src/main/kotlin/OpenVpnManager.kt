package ru.gureev

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.isRegularFile

internal data class ConnectionInfo(val vpnIp: String, val port: Int, val since: Instant = Instant.now()) {
    val proxy get() = "http://127.0.0.1:$port"
}

internal enum class VpnStatus { DISCONNECTED, CONNECTING, CONNECTED, STOPPING, ERROR }
internal enum class ProxyStatus { STOPPED, STARTING, LISTENING, ERROR }
internal data class VpnCredentials(val realm: String, val needsUsername: Boolean)

internal class OpenVpnManager(
    private val status: (VpnStatus, ConnectionInfo?) -> Unit,
    private val auth: (VpnCredentials?) -> Unit,
    private val log: (String) -> Unit,
    private val proxyStatus: (ProxyStatus) -> Unit,
) : Closeable {
    @Volatile private var session: Session? = null
    @Volatile private var closing = false
    private val shutdown = Thread({ close() }, "openvpn-shutdown")
    private val recovery = VpnRecovery(log = log)

    init {
        Runtime.getRuntime().addShutdownHook(shutdown)
    }

    @Synchronized
    fun prepare(settings: AppSettings): (() -> Unit)? {
        if (closing || session != null) return null
        val next = Session(settings)
        session = next
        return {
            try {
                recovery.exclusive {
                    if (!next.isStopping()) {
                        recovery.recover()
                        next.run()
                    }
                }
            } catch (problem: Exception) {
                next.recordFailure(problem)
            } finally {
                synchronized(this) {
                    if (session === next) session = null
                    next.publishFinalStatus()
                }
                next.finished.countDown()
            }
        }
    }

    fun stop() = session?.requestStop()

    fun stopAndWait() {
        val active = session ?: return
        active.requestStop()
        if (!active.finished.await(14, TimeUnit.SECONDS)) {
            active.forceStop()
            check(active.finished.await(3, TimeUnit.SECONDS)) { "OpenVPN is still stopping." }
        }
    }

    fun hasRecoveryRecord() = recovery.hasRecord()

    fun recover() = recovery.exclusive { recovery.recover() }

    fun submitCredentials(username: String, password: String) {
        session?.submitCredentials(username, password)
    }

    override fun close() {
        val active = synchronized(this) {
            closing = true
            session
        }
        if (active != null) stopAndWait()
        if (Thread.currentThread() !== shutdown) runCatching { Runtime.getRuntime().removeShutdownHook(shutdown) }
    }

    private inner class Session(private val settings: AppSettings) {
        val finished = CountDownLatch(1)
        private val lock = Any()
        private var stoppedAt = 0L
        private var phaseSince = System.nanoTime()
        private var credentials: VpnCredentials? = null
        private var failure: String? = null
        private var listener: ServerSocket? = null
        private var control: Management? = null
        private var process: Process? = null
        private var proxy: InterfaceBoundProxyServer? = null
        private var adapter: VpnAdapter? = null
        private var lastOpenVpnError: String? = null
        private var initialRoutes = emptyList<WindowsNetwork.Route>()
        private var savedProcess = false
        private var proxyFailed = false

        fun run() {
            var directory: Path? = null
            var watcher: Thread? = null
            try {
                if (isStopping()) return
                check(WindowsApps.isElevated()) { "Для запуска OpenVPN перезапустите приложение от администратора." }
                log("Исходные маршруты IPv4 по умолчанию: ${WindowsNetwork.describeDefaults()}.")
                WindowsNetwork.requireDirectDefault()
                initialRoutes = WindowsNetwork.defaults()
                proxyStatus(ProxyStatus.STARTING)
                val profile = Path.of(settings.profile).toAbsolutePath()
                val executable = Path.of(settings.openVpnPath).toAbsolutePath()
                require(executable.isRegularFile()) { "Укажите путь к openvpn.exe в настройках." }
                directory = Files.createTempDirectory("OpenVpnSplitLauncher-")
                val safeProfile = OvpnConfigSanitizer.write(profile, directory)
                val password = UUID.randomUUID().toString()
                val passwordFile = Files.writeString(directory.resolve("management.password"), "$password\n")
                val server = ServerSocket()
                val vpn = synchronized(lock) {
                    listener = server
                    if (stoppedAt != 0L) return
                    server.bind(InetSocketAddress(loopback, 0))
                    server.soTimeout = 400
                    val command = listOf(
                        executable.toString(),
                        "--management", "127.0.0.1", server.localPort.toString(), passwordFile.toString(),
                        "--management-client", "--management-hold", "--management-query-passwords",
                        "--config", safeProfile.toString(),
                    )
                    log("OpenVPN: запуск ${profile.fileName}. Служебный порт ${server.localPort}, порт HTTP-прокси ${settings.proxyPort}.")
                    ProcessBuilder(command).directory(profile.parent.toFile()).redirectErrorStream(true)
                        .start().also { child ->
                            process = child
                            recovery.recordProcess(child)
                            savedProcess = true
                            child.outputStream.close()
                        }
                }
                Thread.startVirtualThread { readProcessLog(vpn) }
                watcher = Thread.startVirtualThread { monitor() }
                val socket = acceptOpenVpn(server, vpn) ?: return
                socket.use {
                    server.close()
                    val management = Management(socket)
                    val authenticated = management.authenticate(password)
                    check(authenticated) { "Не удалось открыть интерфейс управления OpenVPN." }
                    log("OpenVPN: интерфейс управления подключён (PID ${vpn.pid()}).")
                    synchronized(lock) {
                        control = management
                        if (stoppedAt != 0L) {
                            management.send("signal SIGTERM")
                            return
                        }
                    }
                    management.startTunnel()
                    while (true) {
                        val line = management.reader.readLine() ?: break
                        when {
                            line.startsWith(">STATE:") -> onState(line.removePrefix(">STATE:"))
                            line.startsWith(">PASSWORD:") -> onPassword(line.removePrefix(">PASSWORD:"))
                            line.startsWith(">FATAL:") -> error(line.removePrefix(">FATAL:"))
                            line.startsWith("ERROR:") -> log("OpenVPN: $line")
                        }
                    }
                }
                if (!isStopping()) error(processError("OpenVPN закрыл интерфейс управления."))
            } catch (problem: Exception) {
                if (!isStopping()) recordFailure(problem)
            } finally {
                watcher?.interrupt()
                requestStop()
                try {
                    cleanup()
                    if (savedProcess) recovery.recover()
                } catch (problem: Exception) {
                    recordFailure(problem)
                }
                if (directory != null) runCatching {
                    Files.newDirectoryStream(directory).use { entries -> entries.forEach { Files.deleteIfExists(it) } }
                    Files.deleteIfExists(directory)
                }.onFailure { log("OpenVPN: не удалось удалить временный профиль.") }
            }
        }

        fun recordFailure(problem: Exception) = synchronized(lock) {
            failure = problem.message ?: "Ошибка OpenVPN."
        }

        fun publishFinalStatus() {
            val completed = synchronized(lock) { failure }
            if (completed != null) log(completed)
            status(if (completed == null) VpnStatus.DISCONNECTED else VpnStatus.ERROR, null)
        }

        private fun acceptOpenVpn(server: ServerSocket, vpn: Process): Socket? {
            while (!isStopping() && vpn.isAlive) {
                val incoming = try { server.accept() } catch (_: SocketTimeoutException) { continue }
                try {
                    repeat(5) {
                        if (WindowsNetwork.isManagementPeer(vpn.pid(), incoming.localPort, incoming.port)) return incoming
                        Thread.sleep(25)
                    }
                } catch (failure: Exception) {
                    incoming.close()
                    throw failure
                }
                incoming.close()
            }
            if (isStopping()) return null
            error(processError("OpenVPN завершился до подключения интерфейса управления (код ${vpn.exitValue()})."))
        }

        private fun processError(fallback: String) = synchronized(lock) { lastOpenVpnError ?: fallback }

        private fun readProcessLog(vpn: Process) {
            runCatching {
                vpn.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach { line ->
                        if (line.contains("Options error:") || line.contains("Exiting due to fatal error") ||
                            line.contains("AUTH_FAILED") || line.contains("All TAP-Windows adapters"))
                        {
                            synchronized(lock) {
                                if (!line.contains("Exiting due")) lastOpenVpnError = line
                            }
                        }
                        log(line)
                    }
                }
            }
        }

        private fun onState(event: String) {
            val fields = event.split(',')
            val state = fields.getOrNull(1) ?: return
            log("OpenVPN: $event")
            when (state) {
                "CONNECTED" -> {
                    val ip = fields.getOrNull(3)?.let(::ipv4Literal)
                        ?.takeIf { it.isUnicastTarget() } ?: error("OpenVPN не сообщил адрес IPv4 туннеля.")
                    val selected = awaitSplitRoute(ip)
                    synchronized(lock) {
                        if (stoppedAt != 0L) return
                        if (adapter == selected && proxy != null) return
                        deactivateProxy()
                        log("VPN-адаптер ${selected.index}, IPv4 ${ip.hostAddress}. Маршруты по умолчанию: ${WindowsNetwork.describeDefaults()}.")
                        val dns = ipv4Literal(settings.dns) ?: error("Укажите IPv4-адрес DNS.")
                        val newDefault = WindowsNetwork.defaults().singleOrNull {
                            it.index == selected.index && it.metric >= OvpnConfigSanitizer.VPN_ROUTE_METRIC && it !in initialRoutes
                        }
                        if (newDefault != null) recovery.recordRoute(newDefault)
                        proxyStatus(ProxyStatus.STARTING)
                        val localProxy = try {
                            InterfaceBoundProxyServer(settings.proxyPort, selected, dns, onListenerFailure = { error ->
                                synchronized(lock) {
                                    if (stoppedAt == 0L) {
                                        proxyFailed = true
                                        proxyStatus(ProxyStatus.ERROR)
                                        fail(error.message ?: "Локальный прокси остановился.")
                                    }
                                }
                            }, log = log)
                        } catch (problem: IOException) {
                            proxyFailed = true
                            proxyStatus(ProxyStatus.ERROR)
                            throw problem
                        }
                        proxy = localProxy
                        adapter = selected
                        status(VpnStatus.CONNECTED, ConnectionInfo(ip.hostAddress, settings.proxyPort))
                        proxyStatus(ProxyStatus.LISTENING)
                    }
                }
                "RECONNECTING", "EXITING", "ASSIGN_IP", "RESOLVE", "TCP_CONNECT" -> synchronized(lock) {
                    if (stoppedAt != 0L) return
                    val wasConnected = adapter != null
                    deactivateProxy()
                    if (wasConnected) phaseSince = System.nanoTime()
                    status(VpnStatus.CONNECTING, null)
                    if (state == "EXITING") error(processError("OpenVPN завершает соединение: ${fields.getOrNull(2).orEmpty()}"))
                }
            }
        }

        private fun awaitSplitRoute(ip: java.net.Inet4Address): VpnAdapter {
            repeat(40) {
                if (isStopping()) throw IOException("Подключение остановлено.")
                WindowsNetwork.requireDirectDefault()
                val adapter = VpnAdapter.find(ip)
                if (adapter != null && WindowsNetwork.hasSplitDefault(adapter)) return adapter
                Thread.sleep(150)
            }
            error("Не найден VPN-маршрут с более высокой метрикой. Маршруты IPv4 по умолчанию: ${WindowsNetwork.describeDefaults()}.")
        }

        private fun onPassword(event: String) {
            val entry = passwordRequest.find(event)
            synchronized(lock) {
                if (stoppedAt != 0L) return
                when {
                    event.startsWith("Verification Failed") -> error("OpenVPN отклонил учётные данные.")
                    entry != null -> {
                        check(!event.contains("SC:")) { "Этот профиль запрашивает интерактивный challenge OpenVPN." }
                        credentials = VpnCredentials(entry.groupValues[1], entry.groupValues[2] == "username/password")
                        auth(credentials)
                    }
                }
            }
        }

        fun submitCredentials(username: String, password: String) = synchronized(lock) {
            val request = credentials ?: return@synchronized
            val management = control ?: return@synchronized
            if (stoppedAt != 0L) return@synchronized
            val realm = quote(request.realm)
            if (request.needsUsername) management.send("username $realm ${quote(username)}")
            management.send("password $realm ${quote(password)}")
            credentials = null
            phaseSince = System.nanoTime()
            auth(null)
        }

        private fun monitor() {
            try {
                while (true) {
                    Thread.sleep(750)
                    synchronized(lock) {
                        val now = System.nanoTime()
                        val activeAdapter = adapter
                        when {
                            stoppedAt != 0L -> if (now - stoppedAt >= TimeUnit.SECONDS.toNanos(5)) {
                                disconnectControl()
                                return
                            }
                            activeAdapter != null && !WindowsNetwork.hasSplitDefault(activeAdapter) ->
                                fail("Основной маршрут или VPN-адаптер изменился. Туннель остановлен.")
                            activeAdapter == null && credentials == null && now - phaseSince >= TimeUnit.SECONDS.toNanos(90) ->
                                fail("OpenVPN не подключился за 90 секунд.")
                        }
                    }
                }
            } catch (_: InterruptedException) {
                return
            } catch (problem: Exception) {
                synchronized(lock) { if (stoppedAt == 0L) fail(problem.message ?: "Ошибка проверки маршрута.") }
                forceStop()
            }
        }

        private fun fail(message: String) {
            failure = message
            requestStop()
        }

        fun isStopping(): Boolean = synchronized(lock) { stoppedAt != 0L }

        fun requestStop() = synchronized(lock) {
            if (stoppedAt != 0L) return@synchronized
            stoppedAt = System.nanoTime()
            deactivateProxy()
            credentials = null
            auth(null)
            status(VpnStatus.STOPPING, null)
            runCatching { control?.send("signal SIGTERM") }
            runCatching { listener?.close() }
        }

        fun forceStop() = synchronized(lock) {
            disconnectControl()
            process?.takeIf { it.isAlive }?.destroyForcibly()
        }

        private fun disconnectControl() = synchronized(lock) {
            runCatching { listener?.close() }
            runCatching { control?.close() }
        }

        private fun deactivateProxy() {
            adapter = null
            proxy?.close()
            proxy = null
            if (!proxyFailed) proxyStatus(ProxyStatus.STOPPED)
        }

        private fun cleanup() {
            val child = synchronized(lock) { process }
            if (child != null && !child.waitFor(5, TimeUnit.SECONDS)) {
                disconnectControl()
                if (!child.waitFor(3, TimeUnit.SECONDS)) {
                    forceStop()
                    check(child.waitFor(2, TimeUnit.SECONDS)) { "OpenVPN is still stopping." }
                }
            }
            synchronized(lock) {
                runCatching { control?.close() }
                runCatching { listener?.close() }
            }
        }
    }

    internal class Management(private val socket: Socket) : Closeable {
        val reader: BufferedReader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
        private val writer: BufferedWriter = socket.getOutputStream().bufferedWriter(Charsets.UTF_8)

        fun startTunnel() {
            socket.soTimeout = 4000
            try {
                send("state on")
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
                while (System.nanoTime() < deadline) {
                    val reply = reader.readLine() ?: break
                    if (reply == "SUCCESS: real-time state notification set to ON") {
                        send("hold release")
                        return
                    }
                    check(!reply.startsWith("ERROR:") && !reply.startsWith(">FATAL:")) { reply }
                }
                error("OpenVPN не подтвердил подписку на события подключения.")
            } catch (_: SocketTimeoutException) {
                error("OpenVPN не подтвердил подписку на события подключения за 4 секунды.")
            } finally {
                socket.soTimeout = 0
            }
        }

        fun authenticate(password: String): Boolean {
            socket.soTimeout = 4000
            val prompt = "ENTER PASSWORD:"
            repeat(256) {
                val character = reader.read()
                if (character < 0) return false
                // OpenVPN sends this prompt with no terminating newline.
                if (character.toChar() == prompt.first()) {
                    val rest = CharArray(prompt.length - 1) { reader.read().toChar() }
                    if (rest.concatToString() == prompt.substring(1)) {
                        send(password)
                        repeat(12) {
                            val line = reader.readLine() ?: return false
                            if (line.startsWith("SUCCESS:")) {
                                socket.soTimeout = 0
                                return true
                            }
                            if (line.startsWith("ERROR:")) return false
                        }
                        return false
                    }
                }
            }
            return false
        }

        @Synchronized
        fun send(command: String) {
            writer.write(command)
            writer.write("\n")
            writer.flush()
        }

        override fun close() = socket.close()
    }

    companion object {
        private val passwordRequest = Regex("""^Need '([^']+)' (username/password|password)""")

        private fun quote(value: String): String {
            require(value.none { it == '\n' || it == '\r' || it == '\u0000' }) { "Недопустимый символ в учётных данных." }
            return "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""
        }
    }
}
