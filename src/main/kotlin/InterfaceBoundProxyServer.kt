package ru.gureev

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class InterfaceBoundProxyServer(
    port: Int,
    private val adapter: VpnAdapter,
    dns: Inet4Address,
    private val onListenerFailure: (IOException) -> Unit = {},
    private val log: (String) -> Unit,
) : Closeable {
    private val listener = ServerSocket().apply {
        try {
            bind(InetSocketAddress(loopback, port))
        } catch (failure: IOException) {
            close()
            throw IOException("Не удалось открыть прокси на 127.0.0.1:$port: ${failure.message}", failure)
        }
    }
    private val resolver = VpnDnsResolver(adapter, dns)
    private val tasks = Executors.newVirtualThreadPerTaskExecutor()
    private val clients = ConcurrentHashMap.newKeySet<Client>()
    private val slots = Semaphore(96)
    private val closed = AtomicBoolean()
    private val tunnelSequence = java.util.concurrent.atomic.AtomicLong()
    val localPort: Int get() = listener.localPort

    init {
        tasks.submit {
            while (!closed.get()) {
                val socket = try {
                    listener.accept()
                } catch (failure: IOException) {
                    if (!closed.get()) log("Прокси: ${failure.message}")
                    if (!closed.get()) onListenerFailure(failure)
                    break
                }
                if (!slots.tryAcquire()) {
                    socket.close()
                    continue
                }
                val client = Client(socket)
                clients.add(client)
                try {
                    tasks.submit {
                        try {
                            client.serve()
                        } finally {
                            client.close()
                            clients.remove(client)
                            slots.release()
                        }
                    }
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    client.close()
                    clients.remove(client)
                    slots.release()
                }
            }
        }
        log("Прокси слушает http://127.0.0.1:$localPort · DNS ${dns.hostAddress} через VPN.")
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { listener.close() }
        clients.forEach { it.close() }
        tasks.shutdownNow()
        log("Прокси остановлен.")
    }

    private inner class Client(private val downstream: Socket) : Closeable {
        private val upstreams = ConcurrentHashMap.newKeySet<VpnSocket>()
        private val done = AtomicBoolean()

        fun serve() {
            var committed = false
            var destination: String? = null
            try {
                if (closed.get() || done.get()) return
                downstream.soTimeout = 30_000
                val input = BufferedInputStream(downstream.getInputStream())
                val output = downstream.getOutputStream()
                val request = readRequest(input)
                destination = "${request.host}:${request.port}"
                val origin = if (request.method == "CONNECT")
                    WindowsNetwork.describeLoopbackPeer(downstream.localPort, downstream.port) else null
                val remote = connect(request)
                if (origin != null) {
                    committed = true
                    output.ascii("HTTP/1.1 200 Connection Established\r\n\r\n")
                    val description = "CONNECT #${tunnelSequence.incrementAndGet()} $destination · $origin · VPN ${adapter.address.hostAddress}"
                    val traffic = ConnectTraffic(description, log)
                    try {
                        downstream.soTimeout = 300_000
                        relay(input, output, remote, traffic)
                    } finally {
                        traffic.finish()
                    }
                    return
                }
                val headers = request.headers
                val remoteOutput = remote.output
                remoteOutput.ascii("${request.method} ${request.path} HTTP/1.1\r\nHost: ${request.authority}\r\n")
                forwardHeaders(headers, remoteOutput, request = true)
                if (headers.values("expect").any { it.equals("100-continue", ignoreCase = true) }) {
                    output.ascii("HTTP/1.1 100 Continue\r\n\r\n")
                }
                copyBody(headers, input, remoteOutput)
                val remoteInput = BufferedInputStream(remote.input)
                var response: Response
                do {
                    response = readResponse(remoteInput)
                } while (response.status in 100..199 && response.status != 101)
                if (response.status == 101) throw IOException("Protocol upgrade requires HTTPS CONNECT")
                committed = true
                output.ascii("${response.line}\r\n")
                forwardHeaders(response.headers, output, request = false)
                if (request.method != "HEAD" && response.status !in listOf(204, 304)) {
                    copyBody(response.headers, remoteInput, output, untilEof = true)
                }
            } catch (failure: Exception) {
                if (done.get() || closed.get()) return
                if (!committed) runCatching {
                    val status = if (failure is BadRequest) "400 Bad Request" else "502 Bad Gateway"
                    downstream.getOutputStream().ascii("HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                }
                if (destination != null && !committed) log("Прокси $destination: ${failure.message ?: "ошибка"}")
            }
        }

        private fun connect(request: Request): VpnSocket {
            if (!WindowsNetwork.hasSplitDefault(adapter)) throw IOException("Маршрут VPN недоступен.")
            val addresses = resolver.resolve(request.host)
            if (addresses.isEmpty()) throw IOException("Нет доступного IPv4-адреса.")
            var failure: IOException? = null
            for (address in addresses.take(4)) {
                if (done.get() || closed.get()) throw IOException("Прокси остановлен.")
                try {
                    val socket = VpnSocket.connect(adapter, address, request.port, udp = false, timeout = 6000)
                    upstreams.add(socket)
                    if (done.get() || closed.get()) {
                        upstreams.remove(socket)
                        socket.close()
                        throw IOException("Прокси остановлен.")
                    }
                    return socket
                } catch (error: IOException) {
                    failure = error
                }
            }
            throw failure ?: IOException("VPN connect failed")
        }

        private fun relay(input: InputStream, output: OutputStream, remote: VpnSocket, traffic: ConnectTraffic) {
            val upload = CompletableFuture<Unit>()
            tasks.execute {
                try {
                    traffic.upload(input, remote.output)
                    remote.finishSending()
                } catch (_: IOException) {
                    close()
                } finally {
                    upload.complete(Unit)
                }
            }
            try {
                traffic.download(remote.input, output)
                downstream.shutdownOutput()
                upload.join()
            } finally {
                close()
                upload.join()
            }
        }

        override fun close() {
            if (!done.compareAndSet(false, true)) return
            runCatching { downstream.close() }
            upstreams.forEach { it.close() }
        }
    }
}

internal class ConnectTraffic(
    private val description: String,
    private val log: (String) -> Unit,
    private val now: () -> Long = System::nanoTime,
) {
    private var sent = 0L
    private var received = 0L
    private var lastReport: Long? = null

    init {
        report("открыт")
    }

    fun upload(input: InputStream, output: OutputStream) = relay(input, output, uploading = true)
    fun download(input: InputStream, output: OutputStream) = relay(input, output, uploading = false)

    private fun relay(input: InputStream, output: OutputStream, uploading: Boolean) {
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return
            output.write(buffer, 0, count)
            record(uploading, count)
        }
    }

    @Synchronized
    private fun record(uploading: Boolean, count: Int) {
        if (uploading) sent += count else received += count
        val time = now()
        val previous = lastReport
        if (sent > 0 && received > 0 && (previous == null || time - previous >= TimeUnit.SECONDS.toNanos(10))) {
            lastReport = time
            report("обмен")
        }
    }

    @Synchronized
    fun finish() = report("закрыт")

    private fun report(state: String) = log("$description · $state · отправлено $sent Б, получено $received Б")
}

private class BadRequest(message: String) : IOException(message)
private val token = Regex("[!#\$%&'*+.^_`|~0-9A-Za-z-]+")
private val hopHeaders = setOf("connection", "proxy-connection", "keep-alive", "proxy-authorization", "proxy-authenticate", "te", "upgrade", "trailer")

private data class Request(
    val method: String, val host: String, val port: Int, val authority: String, val path: String, val headers: Headers,
)

private data class Response(val line: String, val status: Int, val headers: Headers)

private class Headers(val lines: List<Pair<String, String>>) {
    fun values(name: String) = lines.filter { it.first.equals(name, ignoreCase = true) }.map { it.second }
    val length: Long? = values("content-length").let { values ->
        if (values.isEmpty()) null else values.singleOrNull()?.takeIf { it.all { c -> c in '0'..'9' } }
            ?.toLongOrNull() ?: throw BadRequest("Invalid Content-Length")
    }
    val chunked = values("transfer-encoding").let { values ->
        if (values.isEmpty()) false
        else values.singleOrNull()?.equals("chunked", ignoreCase = true)?.takeIf { it && length == null }
            ?: throw BadRequest("Invalid Transfer-Encoding")
    }
}

private fun readRequest(input: InputStream): Request {
    val parts = readLine(input, 8192).split(' ')
    if (parts.size != 3 || !token.matches(parts[0]) || parts[2] !in listOf("HTTP/1.1", "HTTP/1.0")) {
        throw BadRequest("Invalid request line")
    }
    val method = parts[0]
    val rawTarget = parts[1]
    val target = try { URI(if (method == "CONNECT") "http://$rawTarget" else rawTarget) }
    catch (_: java.net.URISyntaxException) { throw BadRequest("Invalid request target") }
    val host = target.host ?: throw BadRequest("Missing target host")
    val port = if (target.port < 0 && method != "CONNECT") 80 else target.port
    if (target.scheme != "http" || target.rawUserInfo != null || target.rawFragment != null ||
        host.contains(':') || port !in 1..65535 ||
        (method == "CONNECT" && (target.rawPath.isNotEmpty() || target.rawQuery != null))
    ) {
        throw BadRequest("Unsupported request target")
    }
    val headers = readHeaders(input)
    if (method == "CONNECT" && (headers.chunked || (headers.length ?: 0) > 0)) throw BadRequest("Unexpected CONNECT body")
    val path = target.rawPath.ifEmpty { "/" } + (target.rawQuery?.let { "?$it" } ?: "")
    return Request(method, host, port, target.rawAuthority, path, headers)
}

private fun readResponse(input: InputStream): Response {
    val line = readLine(input, 8192)
    val parts = line.split(' ', limit = 3)
    val status = parts.getOrNull(1)?.toIntOrNull()
    if (parts.first() !in listOf("HTTP/1.0", "HTTP/1.1") || status == null || status !in 100..599) {
        throw IOException("Invalid upstream response")
    }
    return Response(line, status, readHeaders(input))
}

private fun readHeaders(input: InputStream): Headers {
    val headers = mutableListOf<Pair<String, String>>()
    var remaining = 32_768
    while (true) {
        val line = readLine(input, minOf(8192, remaining))
        if (line.isEmpty()) return Headers(headers)
        remaining -= line.length + 2
        if (remaining <= 0) throw BadRequest("Headers too large")
        val separator = line.indexOf(':')
        val name = if (separator > 0) line.substring(0, separator) else ""
        if (!token.matches(name)) throw BadRequest("Invalid header name")
        headers.add(name to line.substring(separator + 1).trim())
    }
}

private fun forwardHeaders(headers: Headers, output: OutputStream, request: Boolean) {
    val connection = headers.values("connection").flatMap { it.split(',') }.map { it.trim().lowercase() }.toSet()
    val excluded = hopHeaders + connection + setOf("content-length", "transfer-encoding") +
        if (request) setOf("host", "expect") else emptySet()
    for ((name, value) in headers.lines) {
        if (name.lowercase() !in excluded) output.ascii("$name: $value\r\n")
    }
    headers.length?.let { output.ascii("Content-Length: $it\r\n") }
    if (headers.chunked) output.ascii("Transfer-Encoding: chunked\r\n")
    output.ascii("Connection: close\r\n\r\n")
}

private fun copyBody(headers: Headers, input: InputStream, output: OutputStream, untilEof: Boolean = false) {
    val length = headers.length
    val buffer = ByteArray(16_384)
    when {
        length != null -> copyExactly(length, input, output, buffer)
        headers.chunked -> {
            while (true) {
                val line = readLine(input, 1024)
                val size = line.substringBefore(';').takeIf { it.isNotEmpty() && it.all { c -> c.digitToIntOrNull(16) != null } }
                    ?.toLongOrNull(16) ?: throw BadRequest("Invalid chunk size")
                if (size == 0L) {
                    readHeaders(input)
                    output.ascii("0\r\n\r\n")
                    return
                }
                output.ascii("${size.toString(16)}\r\n")
                copyExactly(size, input, output, buffer)
                if (readLine(input, 0).isNotEmpty()) throw BadRequest("Invalid chunk terminator")
                output.ascii("\r\n")
            }
        }
        untilEof -> input.copyTo(output, buffer.size)
    }
}

private fun copyExactly(length: Long, input: InputStream, output: OutputStream, buffer: ByteArray) {
    var left = length
    while (left > 0) {
        val count = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
        if (count < 0) throw EOFException("Incomplete HTTP body")
        output.write(buffer, 0, count)
        left -= count
    }
}

private fun readLine(input: InputStream, limit: Int): String {
    val line = ByteArrayOutputStream()
    while (true) {
        val b = input.read()
        if (b == -1) throw EOFException("Incomplete HTTP line")
        if (b == 13 && input.read() == 10) return line.toString(Charsets.ISO_8859_1)
        if ((b < 32 && b != 9) || b == 127 || line.size() >= limit) throw BadRequest("Invalid HTTP line")
        line.write(b)
    }
}

private fun OutputStream.ascii(value: String) = write(value.toByteArray(Charsets.ISO_8859_1))
