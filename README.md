# OpenVPN Split Launcher

[Русская документация](docs/README.ru.md) · [Windows builds](https://github.com/MaiklGureev/OpenVpnAndCodexCliRunner/actions/workflows/windows.yml)

A Windows desktop app that runs Codex CLI and Orca through OpenVPN while Windows keeps using its regular internet connection. Built with Kotlin and Compose Multiplatform.

Licensed under the [MIT License](LICENSE).

## Screenshots

| Dashboard | Settings |
| --- | --- |
| ![Dashboard with VPN and local proxy status, profile selection, quick launch and public IPv4 check](docs/screenshots/dashboard.png) | ![Settings with theme, language and proxy configuration](docs/screenshots/settings.png) |

## Install and connect

1. Download the Windows x64 MSI or portable ZIP from [GitHub Releases](https://github.com/MaiklGureev/OpenVpnAndCodexCliRunner/releases/latest). Open the MSI to install, or extract the ZIP and open `OpenVpnSplitLauncher.exe`. Keep the portable folder intact. Both packages include Java.
2. On Windows 10 or 11 (x64), install OpenVPN Community with its virtual network driver. In **Settings**, choose an existing `openvpn.exe` or use **Find or install OpenVPN** to download and verify the official x64 installer. Complete the interactive setup.
3. Select a trusted `.ovpn` profile, restart the launcher as administrator if prompted, then click **Connect**. The server must provide IPv4 connectivity and reach the DNS resolver configured for the proxy.
4. When **Local proxy** shows **Listening**, use the matching quick-launch button. Codex CLI must be on `PATH`. Close the Orca window before launching it with the proxy. The launcher stops any remaining background processes for the configured Orca executable. The optional Codex sign-in button checks the existing login and can start device sign-in in an isolated Edge or Chrome window when needed.

## Check the connection

- **Check IP** compares the public IPv4 seen by ipify over a direct connection and through the local proxy.
- The journal records successful HTTP CONNECT tunnels, the destination, the client executable and PID when Windows can identify them, and bytes transferred in each direction. This shows which connections reached the proxy.
- **Stop** closes the proxy and tunnel. Use **Reconnect** to restart the session or **Reset session** to clean up after an interrupted session. Use **Exit** in the tray to quit. Closing the window hides it when **Minimize to tray on close** is enabled.
- Settings and rotating logs are stored in `%APPDATA%\OpenVpnSplitLauncher`. Settings include English and Russian, system/light/dark themes, and the proxy port and DNS resolver.

## How routing works

The HTTP/HTTPS proxy listens on loopback at `127.0.0.1:10808` by default. HTTPS uses CONNECT. Outbound proxy TCP and DNS sockets bind to the VPN IPv4 address and adapter. The launcher passes proxy settings to the processes it starts.

OpenVPN runs from a temporary copy of the profile with `route-nopull` and an IPv4 default route on the tunnel at metric 9999. The regular default route must have priority. If the launcher detects that the regular route lost priority or disappeared, it stops the proxy and VPN. Windows can briefly reevaluate routing before that check runs. The launcher leaves Windows proxy and DNS settings as configured.

## Build from source

On Windows, install JDK 21 and WiX Toolset 3. Set `JAVA_HOME` and put the WiX `candle.exe` and `light.exe` tools on `PATH`.

```powershell
.\gradlew.bat --no-daemon test createDistributable packageMsi
```

The installer is under `build/compose/binaries/main/msi/`. The portable app is under `build/compose/binaries/main/app/OpenVpnSplitLauncher/`. GitHub Actions runs the same build and uploads both packages.
