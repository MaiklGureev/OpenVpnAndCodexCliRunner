package ru.gureev

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.concurrent.TimeUnit

internal class VpnRecovery(
    directory: Path = appDataDirectory(),
    private val log: (String) -> Unit,
) {
    private val receipt = directory.resolve("vpn-session.json")
    private val lock = directory.resolve("vpn-session.lock")

    @Serializable
    private data class SessionRecord(val pid: Long, val started: String, val routes: List<OwnedDefault> = emptyList())

    @Serializable
    internal data class OwnedDefault(val route: WindowsNetwork.Route, val luid: Long)

    fun hasRecord() = Files.exists(receipt)

    fun <T> exclusive(action: () -> T): T {
        Files.createDirectories(lock.parent)
        return FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            val handle = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
            checkNotNull(handle) { "Другой экземпляр лаунчера уже управляет VPN." }.use { action() }
        }
    }

    fun recordProcess(process: Process) {
        val started = process.info().startInstant().orElseThrow { IllegalStateException("Cannot identify the OpenVPN process.") }
        save(SessionRecord(process.pid(), started.toString()))
    }

    fun recordRoute(route: WindowsNetwork.Route) {
        val record = load() ?: error("VPN session record is missing.")
        val luid = WindowsNetwork.interfaceLuid(route.index) ?: error("Cannot identify the VPN interface.")
        val owned = OwnedDefault(route, luid)
        if (owned !in record.routes) save(record.copy(routes = record.routes + owned))
    }

    fun recover() {
        val record = load() ?: return
        val started = Instant.parse(record.started)
        val process = ProcessHandle.of(record.pid).orElse(null)
        val actualStart = process?.info()?.startInstant()?.orElse(null)
        if (process?.isAlive == true && (actualStart == null || actualStart == started)) {
            runCatching { process.onExit().get(8, TimeUnit.SECONDS) }
            check(!process.isAlive) { "Предыдущий OpenVPN ещё завершает работу. Повторите сброс." }
        }
        for ((route, luid) in record.routes) {
            if (route !in WindowsNetwork.defaults()) continue
            WindowsNetwork.removeOwnedDefault(route, luid)
            log("Удалён оставшийся маршрут VPN на интерфейсе ${route.index}.")
        }
        Files.deleteIfExists(receipt)
    }

    private fun load(): SessionRecord? =
        if (hasRecord()) Json.decodeFromString<SessionRecord>(Files.readString(receipt)) else null

    private fun save(record: SessionRecord) {
        val temp = Files.createTempFile(receipt.parent, "vpn-session-", ".tmp")
        try {
            Files.writeString(temp, Json.encodeToString(record), StandardOpenOption.WRITE, StandardOpenOption.SYNC)
            Files.move(temp, receipt, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}
