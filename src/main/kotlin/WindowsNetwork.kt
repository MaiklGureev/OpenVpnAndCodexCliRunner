package ru.gureev

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import kotlinx.serialization.Serializable

internal data class VpnAdapter(val index: Int, val address: Inet4Address) {
    companion object {
        fun find(address: Inet4Address): VpnAdapter? {
            val adapter = NetworkInterface.getByInetAddress(address) ?: return null
            return VpnAdapter(adapter.index, address).takeIf { adapter.isUp && !adapter.isLoopback && it.index > 0 }
        }
    }
}

internal object WindowsNetwork {
    @Serializable
    data class Route(val index: Int, val metric: Long, val nextHop: Int, val protocol: Int)

    fun requireDirectDefault() {
        check(defaults().any { it.metric < OvpnConfigSanitizer.VPN_ROUTE_METRIC }) {
            "Windows не нашла основной IPv4-маршрут с метрикой ниже ${OvpnConfigSanitizer.VPN_ROUTE_METRIC}."
        }
    }

    fun describeDefaults(): String = defaults().sortedBy { it.metric }.joinToString { route ->
        "интерфейс ${route.index}, метрика ${route.metric}"
    }.ifEmpty { "нет маршрутов" }

    fun hasSplitDefault(adapter: VpnAdapter): Boolean {
        val routes = defaults()
        val vpn = routes.filter { it.index == adapter.index }.minOfOrNull { it.metric } ?: return false
        val direct = routes.filter { it.index != adapter.index }.minOfOrNull { it.metric } ?: return false
        return direct < vpn && vpn >= OvpnConfigSanitizer.VPN_ROUTE_METRIC &&
            VpnAdapter.find(adapter.address) == adapter
    }

    fun defaults(): List<Route> = defaultRows { table, rows -> rows.map { readRoute(table, it) } }

    fun interfaceLuid(index: Int): Long? = Memory(8).use {
        if (ipHelper.ConvertInterfaceIndexToLuid(index, it) == 0) it.getLong(0) else null
    }

    fun removeOwnedDefault(route: Route, luid: Long) {
        check(route.metric >= OvpnConfigSanitizer.VPN_ROUTE_METRIC && route.protocol in setOf(3, 10006)) {
            "The saved route is not a managed VPN default route."
        }
        val result = defaultRows { table, rows ->
            val row = rows.firstOrNull { readRoute(table, it) == route } ?: return@defaultRows 0
            check(interfaceLuid(route.index) == luid) { "The saved VPN interface has changed." }
            ipHelper.DeleteIpForwardEntry(table.share(row))
        }
        check(result == 0 || route !in defaults()) { "Could not remove the saved VPN route (Windows $result)." }
    }

    private fun readRoute(table: Pointer, row: Long) = Route(
        table.getInt(row + 16), table.getInt(row + 36).toUInt().toLong(),
        table.getInt(row + 12), table.getInt(row + 24),
    )

    private fun <T> defaultRows(read: (Memory, List<Long>) -> T): T = readTable { table, size ->
        ipHelper.GetIpForwardTable(table, size, false)
    }.use { table ->
        // MIB_IPFORWARDTABLE starts with a DWORD count, then packed 14-DWORD IPv4 rows.
        val rows = List(table.getInt(0)) { 4L + it * 56L }
            .filter { table.getInt(it) == 0 && table.getInt(it + 4) == 0 }
        read(table, rows)
    }

    fun isManagementPeer(pid: Long, localPort: Int, peerPort: Int): Boolean =
        loopbackPeerPid(localPort, peerPort) == pid

    fun loopbackPeerPid(localPort: Int, peerPort: Int): Long? =
        readTable { table, size -> ipHelper.GetExtendedTcpTable(table, size, false, 2, 5, 0) }.use { table ->
            // TCP_TABLE_OWNER_PID_ALL, IPv4. Match the client half of the loopback connection.
            val encodedPeer = networkPort(peerPort).toInt() and 0xffff
            val encodedLocal = networkPort(localPort).toInt() and 0xffff
            val rowIndex = (0 until table.getInt(0)).firstOrNull { index ->
                val row = 4L + index * 24L
                table.getInt(row) == 5 && table.getInt(row + 4) == 0x0100007f &&
                    (table.getInt(row + 8) and 0xffff) == encodedPeer &&
                    table.getInt(row + 12) == 0x0100007f &&
                    (table.getInt(row + 16) and 0xffff) == encodedLocal
            }
            rowIndex?.let { table.getInt(4L + it * 24L + 20).toUInt().toLong() }
        }

    fun describeLoopbackPeer(localPort: Int, peerPort: Int): String {
        val pid = runCatching { loopbackPeerPid(localPort, peerPort) }.getOrNull()
            ?: return "процесс не определён"
        val name = runCatching {
            ProcessHandle.of(pid).orElse(null)?.info()?.command()?.orElse(null)
                ?.let { java.nio.file.Path.of(it).fileName.toString() }
        }.getOrNull() ?: "имя недоступно"
        return "$name (PID $pid)"
    }

    private fun readTable(call: (Pointer?, IntByReference) -> Int): Memory {
        val size = IntByReference()
        check(call(null, size) == 122) { "Не удалось запросить таблицу сети Windows." }
        repeat(4) {
            val memory = Memory(size.value.toLong())
            val result = call(memory, size)
            if (result == 0) return memory
            memory.close()
            check(result == 122) { "Ошибка таблицы сети Windows ($result)." }
        }
        error("Таблица сети Windows постоянно меняется.")
    }

    private interface IpHelper : StdCallLibrary {
        fun GetIpForwardTable(table: Pointer?, size: IntByReference, sort: Boolean): Int
        fun DeleteIpForwardEntry(route: Pointer): Int
        fun ConvertInterfaceIndexToLuid(index: Int, luid: Pointer): Int
        fun GetExtendedTcpTable(table: Pointer?, size: IntByReference, sort: Boolean, family: Int, kind: Int, reserved: Int): Int
    }

    private val ipHelper by lazy { Native.load("iphlpapi", IpHelper::class.java) }
}

private fun networkPort(port: Int): Short = java.lang.Short.reverseBytes(port.toShort())

internal class VpnSocket private constructor(private val handle: Pointer) : Closeable {
    private val lock = Any()
    private var users = 0
    private var closed = false

    private fun <T> useHandle(operation: () -> T): T {
        synchronized(lock) {
            if (closed) throw IOException("VPN socket closed")
            users++
        }
        try {
            return operation()
        } finally {
            synchronized(lock) {
                users--
                if (closed && users == 0) winsock.closesocket(handle)
            }
        }
    }

    fun receive(buffer: ByteArray, length: Int = buffer.size): Int = nativeIo {
        winsock.recv(handle, buffer, length, 0).also { checkResult(it, "recv") }
    }

    fun send(buffer: ByteArray, length: Int = buffer.size): Int = nativeIo {
        winsock.send(handle, buffer, length, 0).also { checkResult(it, "send") }
    }

    val input: InputStream = object : InputStream() {
        override fun read(): Int {
            val byte = ByteArray(1)
            return if (read(byte) < 0) -1 else byte[0].toInt() and 255
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val target = if (offset == 0) bytes else ByteArray(length)
            val count = receive(target, length)
            if (count == 0) return -1
            if (offset != 0) target.copyInto(bytes, offset, endIndex = count)
            return count
        }
    }

    val output: OutputStream = object : OutputStream() {
        override fun write(byte: Int) = write(byteArrayOf(byte.toByte()))
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            var sent = 0
            while (sent < length) {
                val payload = if (offset + sent == 0) bytes else bytes.copyOfRange(offset + sent, offset + length)
                val count = send(payload, length - sent)
                if (count == 0) throw IOException("VPN socket sent zero bytes")
                sent += count
            }
        }
    }

    fun finishSending() {
        runCatching { useHandle { winsock.shutdown(handle, 1) } }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            winsock.shutdown(handle, 2)
            if (users == 0) winsock.closesocket(handle)
        }
    }

    private fun bindAndConnect(
        adapter: VpnAdapter, address: Inet4Address, port: Int, timeout: Int, receiveTimeout: Int,
    ) =
        nativeIo {
            setOption(0, 31, Integer.reverseBytes(adapter.index)) // IP_UNICAST_IF in network byte order.
            setOption(0xffff, 0x1006, receiveTimeout) // SO_RCVTIMEO
            setOption(0xffff, 0x1005, minOf(receiveTimeout, 30_000)) // SO_SNDTIMEO
            sockaddr(adapter.address, 0).use { checkResult(winsock.bind(handle, it, 16), "bind VPN IPv4") }
            val nonBlocking = IntByReference(1)
            checkResult(winsock.ioctlsocket(handle, 0x8004667e.toInt(), nonBlocking), "FIONBIO")
            sockaddr(address, port).use {
                if (winsock.connect(handle, it, 16) != 0) {
                    val code = Native.getLastError()
                    if (code != 10035) throw socketError("connect", code)
                    waitForConnect(timeout)
                }
            }
            nonBlocking.value = 0
            checkResult(winsock.ioctlsocket(handle, 0x8004667e.toInt(), nonBlocking), "FIONBIO")
        }

    // Blocking JNA calls pin Java 21 virtual threads. Keep them on platform workers so a
    // waiting tunnel cannot stall the carrier threads that accept and close connections.
    private fun <T> nativeIo(operation: () -> T): T {
        val pending = nativeWorkers.submit<T> { useHandle(operation) }
        try {
            return pending.get()
        } catch (_: InterruptedException) {
            pending.cancel(false)
            Thread.currentThread().interrupt()
            throw InterruptedIOException("VPN socket operation interrupted")
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        }
    }

    private fun setOption(level: Int, option: Int, value: Int) {
        checkResult(winsock.setsockopt(handle, level, option, IntByReference(value), 4), "setsockopt $option")
    }

    private fun waitForConnect(timeout: Int) {
        val pointerSize = Native.POINTER_SIZE.toLong()
        Memory(pointerSize * 2).use { writable ->
            Memory(pointerSize * 2).use { failed ->
                for (set in listOf(writable, failed)) {
                    set.clear()
                    set.setInt(0, 1)
                    set.setPointer(pointerSize, handle)
                }
                Memory(8).use { time ->
                    time.setInt(0, timeout / 1000)
                    time.setInt(4, timeout % 1000 * 1000)
                    val count = winsock.select(0, null, writable, failed, time)
                    checkResult(count, "select")
                    if (count == 0) throw SocketTimeoutException("VPN connect timed out")
                }
            }
        }
        val error = IntByReference()
        checkResult(winsock.getsockopt(handle, 0xffff, 0x1007, error, IntByReference(4)), "SO_ERROR")
        if (error.value != 0) throw socketError("connect", error.value)
    }

    companion object {
        private val nativeWorkers = Executors.newCachedThreadPool(
            Thread.ofPlatform().daemon().name("winsock-", 0).factory(),
        )
        private val winsock by lazy {
            Native.load("ws2_32", Winsock::class.java).also { api ->
                Memory(512).use {
                    val code = api.WSAStartup(0x0202, it)
                    check(code == 0) { "WSAStartup failed ($code)." }
                }
            }
        }

        fun connect(
            adapter: VpnAdapter, address: Inet4Address, port: Int, udp: Boolean, timeout: Int,
            receiveTimeout: Int = if (udp) timeout else 300_000,
        ): VpnSocket {
            require(address.isUnicastTarget() && NetworkInterface.getByInetAddress(address) == null) {
                "Недопустимый IPv4-адрес назначения."
            }
            return connectBound(adapter, address, port, udp, timeout, receiveTimeout)
        }

        internal fun connectBound(
            adapter: VpnAdapter, address: Inet4Address, port: Int, udp: Boolean, timeout: Int, receiveTimeout: Int,
        ): VpnSocket {
            val handle = winsock.socket(2, if (udp) 2 else 1, if (udp) 17 else 6)
            if (handle == null || Pointer.nativeValue(handle) == -1L) {
                throw socketError("socket", Native.getLastError())
            }
            val socket = VpnSocket(handle)
            try {
                socket.bindAndConnect(adapter, address, port, timeout, receiveTimeout)
                return socket
            } catch (failure: Exception) {
                socket.close()
                throw failure
            }
        }

        private fun sockaddr(address: Inet4Address, port: Int) = Memory(16).apply {
            clear()
            setShort(0, 2)
            setShort(2, networkPort(port))
            write(4, address.address, 0, 4)
        }

        private fun checkResult(result: Int, action: String) {
            if (result < 0) throw socketError(action, Native.getLastError())
        }

        private fun socketError(action: String, code: Int): IOException =
            if (code == 10060) SocketTimeoutException("$action timed out")
            else IOException("$action failed (Winsock $code)")
    }

    private interface Winsock : StdCallLibrary {
        fun WSAStartup(version: Short, data: Pointer): Int
        fun socket(family: Int, type: Int, protocol: Int): Pointer?
        fun closesocket(socket: Pointer): Int
        fun bind(socket: Pointer, address: Pointer, length: Int): Int
        fun connect(socket: Pointer, address: Pointer, length: Int): Int
        fun shutdown(socket: Pointer, how: Int): Int
        fun ioctlsocket(socket: Pointer, command: Int, argument: IntByReference): Int
        fun setsockopt(socket: Pointer, level: Int, option: Int, value: IntByReference, length: Int): Int
        fun getsockopt(socket: Pointer, level: Int, option: Int, value: IntByReference, length: IntByReference): Int
        fun select(count: Int, read: Pointer?, write: Pointer?, errors: Pointer?, timeout: Pointer): Int
        fun recv(socket: Pointer, bytes: ByteArray, length: Int, flags: Int): Int
        fun send(socket: Pointer, bytes: ByteArray, length: Int, flags: Int): Int
    }
}
