package ru.gureev

import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.io.path.isRegularFile

internal enum class InstallStage { DOWNLOADING, VERIFYING, INSTALLING }

internal object OpenVpnInstaller {
    val website = URI("https://openvpn.net/community/")
    private val source = URI("https://build.openvpn.net/downloads/releases/OpenVPN-2.7.10-I001-amd64.msi")

    fun registeredExecutable(): Path? = runCatching {
        val path = Advapi32Util.registryGetStringValue(WinReg.HKEY_LOCAL_MACHINE, "SOFTWARE\\OpenVPN", "exe_path")
        Path.of(path).takeIf { it.isRegularFile() }
    }.getOrNull()

    fun executableExists(path: String): Boolean =
        path.isNotBlank() && runCatching { Path.of(path).isRegularFile() }.getOrDefault(false)

    fun install(language: AppLanguage, stage: (InstallStage) -> Unit): Boolean {
        val temp = Files.createTempFile("OpenVPN-Community-", ".msi")
        try {
            stage(InstallStage.DOWNLOADING)
            download(temp, language)
            stage(InstallStage.VERIFYING)
            verifySignature(temp, language)
            stage(InstallStage.INSTALLING)
            val result = process(systemExecutable("msiexec.exe"), "/i", temp.toString(), "/norestart").waitFor()
            return when (result) {
                0 -> false
                3010, 1641 -> true
                1602 -> throw IOException(language.text("Установка OpenVPN отменена.", "OpenVPN setup was cancelled."))
                else -> throw IOException(language.text("Код Windows Installer: $result.", "Windows Installer returned $result."))
            }
        } finally {
            runCatching { Files.deleteIfExists(temp) }
        }
    }

    private fun download(target: Path, language: AppLanguage) {
        val connection = source.toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = 12_000
        connection.readTimeout = 20_000
        connection.instanceFollowRedirects = false
        try {
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw IOException(language.text("Сервер OpenVPN вернул HTTP $code.", "The OpenVPN server returned HTTP $code."))
            }
            val maxBytes = 32 * 1024 * 1024
            connection.inputStream.use { input ->
                Files.newOutputStream(target).use { output ->
                    val buffer = ByteArray(16_384)
                    var total = 0
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > maxBytes) {
                            throw IOException(language.text("Установщик OpenVPN слишком большой.", "The OpenVPN installer is too large."))
                        }
                        output.write(buffer, 0, count)
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun verifySignature(file: Path, language: AppLanguage) {
        val quotedPath = file.toString().replace("'", "''")
        val script = """
            ${'$'}ErrorActionPreference = 'Stop'
            ${'$'}signature = Get-AuthenticodeSignature -LiteralPath '$quotedPath'
            if (${'$'}signature.Status -ne 'Valid') { exit 1 }
            if (${'$'}signature.SignerCertificate.GetNameInfo('SimpleName', ${'$'}false) -ne 'OpenVPN Inc.') { exit 1 }
            exit 0
        """.trimIndent()
        val command = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))
        val verifier = process(systemExecutable("WindowsPowerShell/v1.0/powershell.exe"),
            "-NoProfile", "-NonInteractive", "-EncodedCommand", command)
        if (!verifier.waitFor(45, TimeUnit.SECONDS)) {
            verifier.destroyForcibly()
            throw IOException(language.text("Проверка подписи OpenVPN заняла слишком много времени.", "OpenVPN signature verification timed out."))
        }
        if (verifier.exitValue() != 0) {
            throw IOException(language.text("Не удалось подтвердить подпись OpenVPN Inc.", "Could not verify the OpenVPN Inc. signature."))
        }
    }

    private fun systemExecutable(relativePath: String): String =
        Path.of(System.getenv("SystemRoot") ?: "C:/Windows", "System32", relativePath).toString()

    private fun process(vararg arguments: String): Process = ProcessBuilder(*arguments)
        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .start().also { it.outputStream.close() }
}
