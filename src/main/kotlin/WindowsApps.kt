package ru.gureev

import com.sun.jna.Native
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.Shell32
import com.sun.jna.platform.win32.WinBase
import com.sun.jna.platform.win32.WinDef.DWORD
import com.sun.jna.win32.StdCallLibrary
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlin.io.path.isRegularFile

internal object WindowsApps {
    private interface AdminShell : StdCallLibrary {
        fun IsUserAnAdmin(): Boolean
    }

    fun isElevated(): Boolean = Native.load("shell32", AdminShell::class.java).IsUserAnAdmin()

    fun openConsole(executable: String, arguments: List<String>) {
        val kernel = Kernel32.INSTANCE
        val commandLine = (listOf(executable) + arguments).joinToString(" ", transform = ::windowsArgument)
        val startup = WinBase.STARTUPINFO()
        val process = WinBase.PROCESS_INFORMATION()
        val created = kernel.CreateProcessW(
            executable, (commandLine + '\u0000').toCharArray(), null, null, false,
            DWORD(WinBase.CREATE_NEW_CONSOLE.toLong()), null, null, startup, process,
        )
        if (!created) throw IOException("Не удалось открыть окно PowerShell (код Windows ${Native.getLastError()}).")
        kernel.CloseHandle(process.hThread)
        kernel.CloseHandle(process.hProcess)
    }

    fun restartElevated() {
        val packaged = System.getProperty("jpackage.app-path")?.let(Path::of)?.takeIf { it.isRegularFile() }
        val executable = packaged ?: Path.of(System.getProperty("java.home"), "bin", "javaw.exe")
        val arguments = if (packaged != null) listOf("--show") else listOf(
            "-cp", System.getProperty("java.class.path"), "ru.gureev.MainKt", "--show",
        )
        val result = Shell32.INSTANCE.ShellExecute(
            null, "runas", executable.toString(), arguments.joinToString(" ", transform = ::windowsArgument),
            Path.of("").toAbsolutePath().toString(), 1,
        )
        val code = result?.toLong() ?: 0L
        if (code <= 32) throw IOException("Не удалось перезапустить приложение от администратора (код $code).")
    }

    internal fun windowsArgument(argument: String) = buildString {
        append('"')
        var backslashes = 0
        for (character in argument) {
            if (character == '\\') {
                backslashes++
                continue
            }
            append("\\".repeat(if (character == '"') backslashes * 2 + 1 else backslashes))
            backslashes = 0
            append(character)
        }
        append("\\".repeat(backslashes * 2))
        append('"')
    }
}

internal class AppLauncher(private val log: (String) -> Unit) {
    fun codex(connection: ConnectionInfo, terminal: Terminal) = runCodex(connection, terminal, "codex")

    private fun runCodex(connection: ConnectionInfo, terminal: Terminal, action: String) {
        val environment = proxyEnvironment(connection)
        val script = buildString {
            for ((key, value) in environment) appendLine("\$env:$key = '$value'")
            appendLine("Write-Host 'Codex CLI · HTTP proxy ${connection.proxy}'")
            appendLine("if (-not (Get-Command codex -ErrorAction SilentlyContinue)) { Write-Host 'Codex CLI не найден в PATH.'; return }")
            appendLine(action)
        }
        val payload = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))
        val powershell = Path.of(
            System.getenv("SystemRoot") ?: "C:/Windows", "System32", "WindowsPowerShell", "v1.0", "powershell.exe",
        ).toString()
        val arguments = listOf("-NoLogo", "-NoProfile", "-NoExit", "-EncodedCommand", payload)
        if (terminal == Terminal.WINDOWS_TERMINAL) {
            try {
                start(listOf("wt.exe", "-w", "new", "new-tab", powershell) + arguments, environment)
                log("Codex CLI: Windows Terminal.")
                return
            } catch (_: IOException) {
                log("Windows Terminal недоступен. Запуск PowerShell.")
            }
        }
        WindowsApps.openConsole(powershell, arguments)
        log("Открыто окно PowerShell для Codex CLI · прокси ${connection.proxy}.")
    }

    fun orca(connection: ConnectionInfo, configuredPath: String) {
        require(configuredPath.isNotBlank()) { "Укажите путь к Orca.exe в настройках." }
        val executable = Path.of(configuredPath).toAbsolutePath().normalize()
        require(executable.isRegularFile()) { "Не найден Orca.exe: $executable" }
        val alreadyRunning = ProcessHandle.allProcesses().use { processes ->
            processes.anyMatch {
                val command = it.info().command().orElse("")
                command.equals(executable.toString(), ignoreCase = true)
            }
        }
        check(!alreadyRunning) { "Закройте запущенную Orca перед запуском с прокси." }
        start(listOf(executable.toString(), "--proxy-server=${connection.proxy}"), proxyEnvironment(connection))
        log("Orca запущена с прокси ${connection.proxy}.")
    }

    fun oauth(connection: ConnectionInfo, terminal: Terminal) {
        val browser = findBrowser() ?: error("Для окна OAuth нужен установленный Microsoft Edge или Google Chrome.")
        val folder = Path.of(
            System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"),
            "OpenVpnSplitLauncher", "oauth-browser-${connection.port}",
        )
        Files.createDirectories(folder)
        val browserArguments = listOf(
            "--user-data-dir=${WindowsApps.windowsArgument(folder.toString())}", "--new-window", "--no-first-run",
            "--proxy-server=${connection.proxy}", "--disable-quic", "--disable-background-networking",
            "\"--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE localhost\"",
            "--force-webrtc-ip-handling-policy=disable_non_proxied_udp", "https://auth.openai.com/codex/device",
        )
        val script = """
            ${'$'}status = codex login status 2>&1
            ${'$'}statusCode = ${'$'}LASTEXITCODE
            ${'$'}status | ForEach-Object { Write-Host "${'$'}_" }
            if (${'$'}statusCode -ne 1 -or -not (${'$'}status | Where-Object { "${'$'}_".Trim() -ceq 'Not logged in' })) { return }
            Start-Process -FilePath ${powershellLiteral(browser.toString())} -ArgumentList ${powershellLiteral(browserArguments.joinToString(" "))} -ErrorAction Stop
            codex login --device-auth
        """.trimIndent()
        runCodex(connection, terminal, script)
        log("OAuth: проверка текущей авторизации Codex в терминале.")
    }

    private fun powershellLiteral(value: String) = "'${value.replace("'", "''")}'"

    private fun findBrowser(): Path? = listOf("LOCALAPPDATA", "ProgramFiles", "ProgramFiles(x86)")
        .mapNotNull(System::getenv)
        .flatMap { root ->
            listOf(Path.of(root, "Microsoft", "Edge", "Application", "msedge.exe"), Path.of(root, "Google", "Chrome", "Application", "chrome.exe"))
        }.firstOrNull { it.isRegularFile() }

    private fun proxyEnvironment(connection: ConnectionInfo) = mapOf(
        "HTTP_PROXY" to connection.proxy, "HTTPS_PROXY" to connection.proxy, "ALL_PROXY" to connection.proxy,
        "NO_PROXY" to "localhost,127.0.0.1",
    )

    private fun start(command: List<String>, proxy: Map<String, String>) {
        ProcessBuilder(command).apply {
            environment().putAll(proxy)
            redirectOutput(ProcessBuilder.Redirect.DISCARD)
            redirectError(ProcessBuilder.Redirect.DISCARD)
        }.start().outputStream.close()
    }
}
