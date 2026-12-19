import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    // AGP 9: KMP modules must use the Android-KMP library plugin
    // (proven in POC-SHARED-KMP-01).
    id("com.android.kotlin.multiplatform.library")
    id("org.jetbrains.compose")
    // Compose Compiler plugin version must equal the Kotlin version.
    id("org.jetbrains.kotlin.plugin.compose")
}

kotlin {
    jvmToolchain(17)

    android {
        namespace = "com.flylink.desktop.shared"
        compileSdk = 36
        minSdk = 26
        withHostTest { }
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    jvm("desktop") {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    applyDefaultHierarchyTemplate()

    sourceSets {
        // CMP 1.11: compose.* dependency accessors are deprecated-as-error;
        // coordinates are written directly (material3 has its own version).
        commonMain.dependencies {
            implementation(project(":shared-core"))
            implementation("org.jetbrains.compose.runtime:runtime:1.11.1")
            implementation("org.jetbrains.compose.foundation:foundation:1.11.1")
            implementation("org.jetbrains.compose.material3:material3:1.11.0-alpha07")
            implementation("org.jetbrains.compose.ui:ui:1.11.1")
        }
        val desktopMain by getting {
            dependencies {
                // Skiko native runtime for the host OS (windows/macos/linux
                // artifacts resolve on those hosts).
                implementation(compose.desktop.currentOs)
                // JNA: Windows DPAPI (crypt32 CryptProtectData) for the
                // Phase 6 secure session store. No plaintext fallback.
                implementation("net.java.dev.jna:jna:5.14.0")
            }
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

// Desktop entry point + native packaging shape. Packaging itself is a
// release gate (signing/entitlement/license not yet cleared); CI only
// compiles and tests, it does not produce distributable installers.
compose.desktop {
    application {
        mainClass = "com.flylink.desktop.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Msi, TargetFormat.Dmg, TargetFormat.Deb)
            packageName = "FlyLink"
            packageVersion = "0.1.0"
            description = "FlyLink desktop client (development build)"
        }
    }
}

// Desktop tests render offscreen (ImageComposeScene); force AWT headless
// and Skiko software rendering so no display/GPU is needed on CI.
tasks.withType<Test>().configureEach {
    systemProperty("java.awt.headless", "true")
    systemProperty("skiko.renderApi", "SOFTWARE")
    // Real Named Pipe E2E (Windows CI / Yi PC): only runs when the helper
    // executable path is provided; otherwise the test skips itself.
    System.getenv("FLYLINK_HELPER_EXE")?.let { systemProperty("flylink.helper.exe", it) }
    System.getenv("FLYLINK_PIPE_NAME")?.let { systemProperty("flylink.pipe.name", it) }
    System.getenv("FLYLINK_PIPE_ALLOW_NETWORK_LOGON")?.let {
        systemProperty("flylink.pipe.allowNetworkLogon", it)
    }
}
