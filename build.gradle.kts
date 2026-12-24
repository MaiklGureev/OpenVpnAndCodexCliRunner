import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.1.21"
    kotlin("plugin.serialization") version "2.1.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.21"
    id("org.jetbrains.compose") version "1.8.2"
}

kotlin {
    jvmToolchain(21)
    compilerOptions.jvmTarget.set(JvmTarget.JVM_21)
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(compose.materialIconsExtended)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    implementation("net.java.dev.jna:jna-platform:5.17.0")
    implementation("dnsjava:dnsjava:3.6.3")

    testImplementation(kotlin("test-junit"))
}

tasks.processResources {
    from("LICENSE")
}

compose.desktop {
    application {
        mainClass = "ru.gureev.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Msi)
            packageName = "OpenVpnSplitLauncher"
            packageVersion = "1.0.11"
            vendor = "MaiklGureev"
            description = "OpenVPN split tunneling for Codex CLI and Orca"
            modules("java.naming", "java.management", "jdk.crypto.ec", "java.desktop", "jdk.unsupported")
            windows {
                iconFile.set(project.file("src/main/packaging/launcher.ico"))
                menu = true
                menuGroup = "MaiklGureev"
                shortcut = true
                dirChooser = true
                upgradeUuid = "3cef1a3e-131d-4c48-bf00-0c961a72471b"
            }
        }
    }
}
