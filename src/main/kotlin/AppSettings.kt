package ru.gureev

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.Inet4Address
import java.net.InetAddress
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.isRegularFile

@Serializable
enum class Terminal { WINDOWS_TERMINAL, POWERSHELL }

@Serializable
enum class AppTheme { SYSTEM, LIGHT, DARK }

@Serializable
enum class AppLanguage {
    RUSSIAN, ENGLISH;

    fun text(russian: String, english: String) = if (this == ENGLISH) english else russian
}

@Serializable
data class AppSettings(
    val profile: String = "",
    val proxyPort: Int = 10808,
    val dns: String = "1.1.1.1",
    val autoConnect: Boolean = false,
    val openVpnPath: String = "",
    val orcaPath: String = "",
    val terminal: Terminal = Terminal.WINDOWS_TERMINAL,
    val closeToTray: Boolean = true,
    val startInTray: Boolean = false,
    val theme: AppTheme = AppTheme.SYSTEM,
    val language: AppLanguage = AppLanguage.RUSSIAN,
) {
    companion object {
        fun defaults() = AppSettings(
            openVpnPath = detectOpenVpn(),
            orcaPath = System.getenv("LOCALAPPDATA")
                ?.let { Path.of(it, "Programs", "orca", "Orca.exe") }
                ?.takeIf { it.isRegularFile() }?.toString().orEmpty(),
        )

        internal fun detectOpenVpn(): String {
            val installed = Path.of(System.getenv("ProgramFiles") ?: "C:/Program Files", "OpenVPN", "bin", "openvpn.exe")
            val appHome = System.getProperty("jpackage.app-path")?.let { Path.of(it).parent }
                ?: Path.of("").toAbsolutePath()
            return listOfNotNull(
                appHome.resolve("openvpn/bin/openvpn.exe"),
                appHome.resolve("openvpn.exe"),
                System.getProperty("compose.application.resources.dir")?.let {
                    Path.of(it, "openvpn", "bin", "openvpn.exe")
                },
                OpenVpnInstaller.registeredExecutable(),
                installed,
            ).firstOrNull { it.isRegularFile() }?.toString() ?: installed.toString()
        }
    }
}

internal fun appDataDirectory(): Path =
    Path.of(System.getenv("APPDATA") ?: System.getProperty("user.home"), "OpenVpnSplitLauncher")

internal class SettingsRepository(private val file: Path = appDataDirectory().resolve("settings.json")) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }

    fun load(): AppSettings {
        if (!Files.exists(file)) return AppSettings.defaults()
        val saved = json.decodeFromString<AppSettings>(Files.readString(file))
        val defaults = AppSettings.defaults()
        return saved.copy(
            proxyPort = saved.proxyPort.takeIf { it in 1024..65535 } ?: defaults.proxyPort,
            dns = saved.dns.takeIf { ipv4Literal(it)?.isUnicastTarget() == true } ?: defaults.dns,
        )
    }

    fun save(settings: AppSettings) {
        Files.createDirectories(file.parent)
        val temporary = Files.createTempFile(file.parent, "settings-", ".tmp")
        try {
            Files.writeString(temporary, json.encodeToString(settings))
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }
}

internal val loopback: Inet4Address = ipv4Literal("127.0.0.1")!!

internal fun ipv4Literal(value: String): Inet4Address? {
    val parts = value.split('.')
    if (parts.size != 4) return null
    val octets = ByteArray(4)
    for ((index, part) in parts.withIndex()) {
        if (part.length !in 1..3 || part.any { it !in '0'..'9' }) return null
        val number = part.toInt()
        if (number !in 0..255 || number.toString() != part) return null
        octets[index] = number.toByte()
    }
    return InetAddress.getByAddress(octets) as Inet4Address
}

internal fun Inet4Address.isUnicastTarget(): Boolean =
    (address[0].toInt() and 255) in 1..223 && !isLoopbackAddress && !isLinkLocalAddress
