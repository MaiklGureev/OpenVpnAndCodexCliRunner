package ru.gureev

import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

internal object OvpnConfigSanitizer {
    const val VPN_ROUTE_METRIC = 9999

    private val managed = setOf(
        "redirect-gateway", "redirect-private", "route-noexec", "route-nopull", "route", "route-ipv6",
        "route-metric", "route-method", "pull-filter", "block-outside-dns", "register-dns", "dhcp-option",
        "dns", "dns-updown", "ifconfig-ipv6", "route-ipv6-gateway", "log", "log-append", "syslog",
        "mute", "management", "management-hold",
    )
    private val forbidden = setOf(
        "config", "cd", "chroot", "plugin", "up", "down", "route-up", "route-pre-down", "ipchange",
        "tls-verify", "auth-user-pass-verify", "tls-crypt-v2-verify", "client-connect", "client-disconnect",
        "learn-address", "iproute", "script-security", "service", "daemon", "writepid", "status",
        "ifconfig-pool-persist", "server", "server-bridge", "mode", "compat-names", "setenv", "setenv-safe",
        "ip-win32", "tap-sleep", "dhcp-release", "dhcp-renew", "remap-usr1",
        "auth-retry", "lladdr", "show-net", "show-adapters", "show-net-up",
    )
    private val inlineFiles = setOf(
        "ca", "cert", "extra-certs", "key", "pkcs12", "secret", "tls-auth", "tls-crypt",
        "tls-crypt-v2", "auth-user-pass", "crl-verify", "peer-fingerprint",
    )
    private val tag = Regex("""<(/?)([a-zA-Z0-9-]+)>""")
    private val option = Regex("""(?:--)?([a-zA-Z][a-zA-Z0-9-]*)(?:\s|$)""")
    private val optionalDnsBlock = Regex(
        """(?:--)?setenv\s+opt\s+(?:block-outside-dns|"block-outside-dns"|'block-outside-dns')(?:\s+[#;].*)?""",
    )

    fun write(profile: Path, directory: Path): Path {
        require(Files.isRegularFile(profile) && profile.fileName.toString().endsWith(".ovpn", ignoreCase = true)) {
            "Выберите существующий файл .ovpn."
        }
        val sanitized = sanitize(Files.readString(profile))
        val target = Files.createTempFile(directory, "sanitized_", ".ovpn")
        return Files.writeString(target, sanitized)
    }

    internal fun sanitize(source: String): String = buildString {
        // Validate the launcher's options before any profile-level compatibility exceptions.
        appendLine("route-nopull")
        appendLine("pull-filter ignore \"redirect-\"")
        appendLine("pull-filter ignore \"dns\"")
        appendLine("pull-filter ignore \"dhcp-option \"")
        appendLine("pull-filter ignore \"ifconfig-ipv6\"")
        appendLine("route 0.0.0.0 0.0.0.0 vpn_gateway $VPN_ROUTE_METRIC")
        appendLine("script-security 1")
        var inline: String? = null
        var inConnection = false
        for ((index, line) in source.removePrefix("\uFEFF").lineSequence().withIndex()) {
            val trimmed = line.trim()
            val match = tag.matchEntire(trimmed)
            val closing = match?.groupValues?.get(1) == "/"
            val name = match?.groupValues?.get(2)
            if (inline != null) {
                if (trimmed.startsWith("</$inline>")) {
                    require(closing && name == inline) { "Некорректное закрытие блока в строке ${index + 1}." }
                    inline = null
                }
                appendLine(line)
                continue
            }
            if (name != null) {
                when {
                    name == "connection" && closing == inConnection -> inConnection = !closing
                    name in inlineFiles && !closing && !inConnection -> inline = name
                    else -> error("Неподдерживаемый блок профиля в строке ${index + 1}.")
                }
                appendLine(line)
                continue
            }
            if (trimmed.isEmpty() || trimmed.startsWith('#') || trimmed.startsWith(';')) {
                appendLine(line)
                continue
            }
            val directive = option.find(trimmed)?.takeIf { it.range.first == 0 }?.groupValues?.get(1)
                ?.lowercase(Locale.ROOT) ?: error("Неподдерживаемая директива в строке ${index + 1}.")
            if (directive in managed || directive.startsWith("management-") || optionalDnsBlock.matches(trimmed)) continue
            require(directive !in forbidden && !trimmed.endsWith('\\')) {
                "Директива «$directive» в строке ${index + 1} несовместима с управляемым туннелем."
            }
            appendLine(line)
        }
        require(inline == null && !inConnection) { "В профиле не закрыт встроенный блок." }
    }
}
