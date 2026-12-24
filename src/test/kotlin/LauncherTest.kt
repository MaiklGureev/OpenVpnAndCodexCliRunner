package ru.gureev

import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.logging.Level
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LauncherTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun duplicateLaunchSignalsTheExistingInstanceAndTheLockCanBeReused() {
        val directory = folder.root.toPath()
        checkNotNull(LauncherInstance.open(directory)).use { primary ->
            assertFalse(primary.takeActivationRequest())
            assertNull(LauncherInstance.open(directory))
            assertNull(LauncherInstance.open(directory))
            assertTrue(primary.takeActivationRequest())
            assertFalse(primary.takeActivationRequest())
        }
        checkNotNull(LauncherInstance.open(directory)).use { primary ->
            assertFalse(primary.takeActivationRequest())
        }
    }

    @Test
    fun elevatedHandoffWaitsForThePreviousInstanceToReleaseTheLock() {
        val directory = folder.root.toPath()
        val previous = checkNotNull(LauncherInstance.open(directory))
        val release = Thread.startVirtualThread {
            Thread.sleep(250)
            previous.close()
        }
        try {
            checkNotNull(LauncherInstance.open(directory, Duration.ofSeconds(5))).use { primary ->
                assertFalse(primary.takeActivationRequest())
                assertNull(LauncherInstance.open(directory))
            }
        } finally {
            release.join()
        }
    }

    @Test
    fun backgroundProcessIsStoppedBeforeTheNextLaunch() {
        val systemRoot = System.getenv("SystemRoot") ?: return
        val executable = Files.copy(
            Path.of(systemRoot, "System32", "ping.exe"), folder.root.toPath().resolve("test-orca.exe"),
        )
        val child = ProcessBuilder(executable.toString(), "-t", "127.0.0.1")
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        try {
            assertTrue(WindowsApps.stopBackgroundOrca(executable))
            assertFalse(child.isAlive)
            assertFalse(WindowsApps.stopBackgroundOrca(executable))
        } finally {
            child.destroyForcibly()
            child.waitFor()
        }
    }

    @Test
    fun profilePreservesInlineAndRelativeMaterialWhileReplacingRoutes() {
        val source = """
            client
            dev tun
            --redirect-gateway def1
            route-noexec
            route 10.0.0.0 255.0.0.0
            route-ipv6 ::/0
            route-gateway 10.0.0.1
            block-outside-dns
            management 0.0.0.0 5555
            dhcp-option DNS 1.2.3.4
            key keys/client.key
            <connection>
            remote vpn.example.test 1194 udp
            </connection>
            <ca>
            -----BEGIN CERTIFICATE-----
            redirect-gateway
            -----END CERTIFICATE-----
            </ca>
        """.trimIndent()
        val result = OvpnConfigSanitizer.sanitize(source)
        val lines = result.lines()
        assertContains(lines, "key keys/client.key")
        assertContains(lines, "route-gateway 10.0.0.1")
        assertContains(lines, "remote vpn.example.test 1194 udp")
        assertContains(lines, "route-nopull")
        assertContains(result, "-----BEGIN CERTIFICATE-----\nredirect-gateway\n-----END CERTIFICATE-----")
        assertEquals(listOf("route 0.0.0.0 0.0.0.0 vpn_gateway 9999"), lines.filter { it.startsWith("route ") })
        assertFalse(lines.any { it.startsWith("management ") || it.startsWith("dhcp-option ") ||
            it.startsWith("--redirect-gateway ") || it.startsWith("route-ipv6 ") ||
            it == "route-noexec" || it == "block-outside-dns" })
    }

    @Test
    fun profileCompatibilityExceptionsDoNotOverrideManagedOptions() {
        val compatibility = "ignore-unknown-option block-outside-dns route-nopull pull-filter script-security future-option"
        val options = OvpnConfigSanitizer.sanitize(
            "$compatibility\nfuture-option setting\nblock-outside-dns\nredirect-gateway def1",
        ).lines()

        assertTrue(options.indexOf(compatibility) > options.indexOf("route-nopull"))
        assertTrue(options.indexOf(compatibility) > options.indexOf("script-security 1"))
        assertContains(options, "future-option setting")
        assertFalse("block-outside-dns" in options)
        assertFalse("redirect-gateway def1" in options)
        assertFailsWith<IllegalArgumentException> {
            OvpnConfigSanitizer.sanitize("ignore-unknown-option config\nconfig nested.ovpn")
        }
    }

    @Test
    fun profileDropsOptionalSystemWideDnsBlockAndKeepsClientOptions() {
        val source = """
            client
            dev tun
            proto udp
            remote vpn.example.test 42206
            resolv-retry infinite
            connect-retry 5 5
            connect-retry-max infinite
            nobind
            float
            persist-key
            persist-tun
            remote-cert-tls server
            verify-x509-name sample_server name
            cipher AES-128-GCM
            auth SHA256
            auth-nocache
            tls-client
            tls-version-min 1.2
            tls-cipher TLS-ECDHE-ECDSA-WITH-AES-128-GCM-SHA256
            tun-mtu 1500
            mssfix 1450
            sndbuf 0
            rcvbuf 0
            fast-io
            keepalive 10 60
            explicit-exit-notify 3
            ignore-unknown-option block-outside-dns
            setenv opt block-outside-dns # Защита от утечки DNS в Windows 10
            verb 3
        """.trimIndent()

        val result = OvpnConfigSanitizer.sanitize(source).lines()
        assertEquals(
            source.lines().filterNot { it.startsWith("setenv ") },
            result.dropWhile { it != "client" }.dropLast(1),
        )
        assertFalse(OvpnConfigSanitizer.sanitize("--setenv opt \"block-outside-dns\" ; compatibility").contains("setenv"))
        for (directive in listOf("setenv FORWARD_COMPATIBLE 1", "setenv opt config nested.ovpn", "setenv opt block-outside-dns extra")) {
            assertFailsWith<IllegalArgumentException> { OvpnConfigSanitizer.sanitize(directive) }
        }
    }

    @Test
    fun malformedBlocksAndExternalConfigurationAreRejected() {
        assertFailsWith<IllegalArgumentException> { OvpnConfigSanitizer.sanitize("config nested.ovpn") }
        assertFailsWith<IllegalArgumentException> { OvpnConfigSanitizer.sanitize("<ca>\nexample") }
        assertFailsWith<IllegalArgumentException> {
            OvpnConfigSanitizer.sanitize("<ca>\ncertificate\n</ca> # trailing\nredirect-gateway def1\n</ca>")
        }
    }

    @Test
    fun settingsRoundTripAndValidatePersistedNetworkValues() {
        val file = folder.root.toPath().resolve("OpenVpnSplitLauncher/settings.json")
        val repository = SettingsRepository(file)
        val settings = AppSettings(profile = "D:/профили/test.ovpn", proxyPort = 12345, dns = "9.9.9.9",
            autoConnect = true, terminal = Terminal.POWERSHELL, closeToTray = false, startInTray = true,
            theme = AppTheme.DARK, language = AppLanguage.ENGLISH)
        repository.save(settings)
        assertEquals(settings, repository.load())
        repository.save(settings.copy(proxyPort = 88, dns = "resolver.example"))
        assertEquals(10808, repository.load().proxyPort)
        assertEquals("1.1.1.1", repository.load().dns)
        assertEquals(listOf("settings.json"), Files.list(file.parent).use { it.map { path -> path.fileName.toString() }.toList() })
        assertNull(ipv4Literal("127.1"))
        assertNull(ipv4Literal("01.1.1.1"))
        assertFalse(loopback.isUnicastTarget())
        Files.writeString(file, """{"proxyPort":12345}""")
        val legacy = repository.load()
        assertEquals(12345, legacy.proxyPort)
        assertEquals(AppTheme.SYSTEM, legacy.theme)
        assertEquals(AppLanguage.RUSSIAN, legacy.language)
    }

    @Test
    fun persistentLogUsesUtf8AndRedactsOpenVpnTokens() {
        val directory = folder.root.toPath().resolve("logs")
        DiskLog(directory).use { log ->
            log.write("Подключение: PUSH_REPLY,auth-token mock-private-value,ping 10", Level.INFO)
            log.write("Ошибка запуска", Level.SEVERE, IllegalStateException("test failure"))
        }
        val contents = Files.readString(directory.resolve("launcher-0.log"))
        assertContains(contents, "[INFO] Подключение:")
        assertContains(contents, "auth-token [скрыто],ping 10")
        assertContains(contents, "[SEVERE] Ошибка запуска")
        assertContains(contents, "IllegalStateException: test failure")
        assertFalse("mock-private-value" in contents)
    }

    @Test
    fun proxyRejectsMalformedRequestsAndClosesWaitingClients() {
        val proxy = InterfaceBoundProxyServer(0, VpnAdapter(1, loopback), ipv4Literal("1.1.1.1")!!) {}
        proxy.use {
            Socket(loopback, proxy.localPort).use { client ->
                client.soTimeout = 3000
                client.getOutputStream().write(
                    "POST http://test.example/ HTTP/1.1\r\nContent-Length: 1\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray(),
                )
                assertEquals("HTTP/1.1 400 Bad Request", client.getInputStream().bufferedReader().readLine())
            }
            Socket(loopback, proxy.localPort).use { waiting ->
                waiting.soTimeout = 3000
                proxy.close()
                val closed = runCatching { waiting.getInputStream().read() }.getOrNull()
                assertTrue(closed == null || closed == -1)
            }
        }
    }

    @Test
    fun publicIpCheckSeparatesDirectRequestsAndProxyTunnels() {
        ServerSocket(0, 1, loopback).use { server ->
            server.soTimeout = 4000
            java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor().use { workers ->
                val requests = workers.submit<List<String>> {
                    listOf("200 OK" to "203.0.113.7\n", "502 Bad Gateway" to "").map { (status, body) ->
                        server.accept().use { client ->
                            client.soTimeout = 4000
                            val reader = client.getInputStream().bufferedReader()
                            val request = reader.readLine()
                            while (!reader.readLine().isNullOrEmpty()) Unit
                            client.getOutputStream().write(
                                "HTTP/1.1 $status\r\nConnection: close\r\nContent-Length: ${body.length}\r\n\r\n$body".toByteArray(),
                            )
                            request
                        }
                    }
                }
                val direct = PublicIpCheck(java.net.URI("http://127.0.0.1:${server.localPort}/")).lookup()
                assertEquals("203.0.113.7", direct.address)
                val proxied = PublicIpCheck(java.net.URI("https://ip.example.test/")).lookup(server.localPort)
                assertNull(proxied.address)
                assertContains(proxied.error.orEmpty(), "502")
                assertEquals(listOf("GET / HTTP/1.1", "CONNECT ip.example.test:443 HTTP/1.1"),
                    requests.get(5, java.util.concurrent.TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun winsockEstablishesAnInterfaceBoundNonblockingTcpConnection() {
        org.junit.Assume.assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val adapter = VpnAdapter(java.net.NetworkInterface.getByInetAddress(loopback).index, loopback)
        ServerSocket(0, 1, loopback).use { listener ->
            listener.soTimeout = 4000
            VpnSocket.connectBound(adapter, loopback, listener.localPort, udp = false, timeout = 3000, receiveTimeout = 3000).use { client ->
                listener.accept().use { peer ->
                    peer.soTimeout = 3000
                    client.output.write(42)
                    assertEquals(42, peer.getInputStream().read())
                    peer.getOutputStream().write(43)
                    assertEquals(43, client.input.read())
                }
            }
        }
    }

    @Test
    fun managementWaitsForStateSubscriptionBeforeReleasingHold() {
        ServerSocket(0, 1, loopback).use { listener ->
            Socket(loopback, listener.localPort).use { client ->
                listener.accept().use { peer ->
                    peer.soTimeout = 150
                    OpenVpnManager.Management(client).use { management ->
                        java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor().use { workers ->
                            val started = workers.submit { management.startTunnel() }
                            val reader = peer.getInputStream().bufferedReader()
                            assertEquals("state on", reader.readLine())
                            assertFailsWith<java.net.SocketTimeoutException> { reader.readLine() }
                            peer.soTimeout = 3000
                            peer.getOutputStream().write(
                                ">HOLD:Waiting for hold release\r\nSUCCESS: real-time state notification set to ON\r\n".toByteArray(),
                            )
                            assertEquals("hold release", reader.readLine())
                            started.get(3, java.util.concurrent.TimeUnit.SECONDS)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun connectTrafficReportsForwardedBytesInEachDirection() {
        val entries = mutableListOf<String>()
        var time = 0L
        val traffic = ConnectTraffic("CONNECT #1 api.example.test:443 · Codex.exe (PID 42)", entries::add) { time }
        val sent = java.io.ByteArrayOutputStream()
        val received = java.io.ByteArrayOutputStream()
        traffic.upload(byteArrayOf(1, 2, 3).inputStream(), sent)
        assertEquals(1, entries.size)
        traffic.download(byteArrayOf(4, 5).inputStream(), received)
        traffic.upload(byteArrayOf(6).inputStream(), sent)
        assertEquals(2, entries.size)
        time = java.util.concurrent.TimeUnit.SECONDS.toNanos(10)
        traffic.download(byteArrayOf(7, 8).inputStream(), received)
        traffic.finish()
        assertEquals(listOf(1, 2, 3, 6), sent.toByteArray().map(Byte::toInt))
        assertEquals(listOf(4, 5, 7, 8), received.toByteArray().map(Byte::toInt))
        assertEquals(
            listOf(
                "открыт · отправлено 0 Б, получено 0 Б",
                "обмен · отправлено 3 Б, получено 2 Б",
                "обмен · отправлено 4 Б, получено 4 Б",
                "закрыт · отправлено 4 Б, получено 4 Б",
            ),
            entries.map { it.substringAfter(" (PID 42) · ") },
        )
    }

    @Test
    fun sessionRecoverySerializesOwnersAndClearsAnExitedSession() {
        val directory = folder.root.toPath().resolve("recovery")
        val recovery = VpnRecovery(directory) {}
        val other = VpnRecovery(directory) {}
        recovery.exclusive {
            assertFailsWith<IllegalStateException> { other.exclusive { error("Another instance acquired the lock") } }
            val receipt = directory.resolve("vpn-session.json")
            Files.writeString(receipt, """{"pid":${ProcessHandle.current().pid()},"started":"1970-01-01T00:00:00Z"}""")
            assertTrue(recovery.hasRecord())
            recovery.recover()
            assertFalse(recovery.hasRecord())
        }
        other.exclusive { assertFalse(other.hasRecord()) }
    }

    @Test
    fun routeRecoveryRefusesOrdinaryOrDynamicDefaults() {
        assertFailsWith<IllegalStateException> {
            WindowsNetwork.removeOwnedDefault(WindowsNetwork.Route(23, 35, 1, 3), 1)
        }
        assertFailsWith<IllegalStateException> {
            WindowsNetwork.removeOwnedDefault(WindowsNetwork.Route(23, 9999, 1, 19), 1)
        }
    }

    @Test
    fun windowsManagementPeerMatchesTheOriginatingProcess() {
        org.junit.Assume.assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        ServerSocket().use { listener ->
            listener.bind(InetSocketAddress(loopback, 0))
            Socket(loopback, listener.localPort).use {
                listener.accept().use { accepted ->
                    val pid = ProcessHandle.current().pid()
                    assertTrue(WindowsNetwork.isManagementPeer(pid, accepted.localPort, accepted.port))
                    assertFalse(WindowsNetwork.isManagementPeer(pid + 1, accepted.localPort, accepted.port))
                    val expectedName = java.nio.file.Path.of(ProcessHandle.current().info().command().orElseThrow())
                        .fileName.toString()
                    assertEquals("$expectedName (PID $pid)",
                        WindowsNetwork.describeLoopbackPeer(accepted.localPort, accepted.port))
                }
            }
        }
    }
}
