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

// Desktop entry point + native packaging.
// MSI test package (2026-12-19, Yi approved): CI on a Windows runner
// really builds the MSI, installs/upgrades/uninstalls it on the runner
// only, and uploads it as a short-lived test artifact. This is NOT a
// public release: license/SBOM and a CA-issued code-signing certificate
// remain release gates, and a self-signed test signature (when the CI
// signing secrets are provided) still triggers SmartScreen warnings.
// See docs/MSI-TEST-PACKAGE.md.
compose.desktop {
    application {
        mainClass = "com.flylink.desktop.MainKt"
        // Memory budget (v0.1.17, Yi measured 839 MB GUI):
        // heap alone was capped at 384 MB in v0.1.13, but
        // metaspace/code-cache/direct buffers/thread stacks and
        // Skiko's GPU resource cache were not, so total working
        // set ran far past the heap cap. Every pool is now
        // capped: 192 MB heap is still multiples of the Compose
        // UI + node-list live set, SerialGC has the smallest
        // footprint and returns memory on the tray-hide GC,
        // C1-only JIT keeps code cache small, 512k stacks halve
        // thread-stack commit, and Skiko's GPU cache is held to
        // 32 MB (its default budget is far larger and Windows
        // keeps those textures in system RAM). CI asserts every
        // one of these lands in the packaged FlyLink.cfg.
        jvmArgs(
            "-Xms16m",
            "-Xmx192m",
            "-Xss512k",
            "-XX:+UseSerialGC",
            "-XX:+UseStringDeduplication",
            "-XX:MaxMetaspaceSize=96m",
            "-XX:ReservedCodeCacheSize=64m",
            "-XX:MaxDirectMemorySize=64m",
            "-XX:TieredStopAtLevel=1",
            "-XX:CICompilerCount=2",
            "-XX:MinHeapFreeRatio=10",
            "-XX:MaxHeapFreeRatio=30",
            "-Dskiko.gpu.resourceCacheLimit=33554432",
        )
        nativeDistributions {
            targetFormats(TargetFormat.Msi, TargetFormat.Dmg, TargetFormat.Deb)
            // java.net.http is NOT pulled in by jpackage's automatic
            // module detection for this app, but the account system
            // (HttpsCognitoAuthGateway / HttpPortalApi, created before
            // the main window) needs HttpClient at startup. Without
            // this the installed app dies with NoClassDefFoundError
            // on first launch while install CI stays green (PR #11
            // independent acceptance P0). The windows-msi CI job now
            // audits jdeps-required modules against the installed
            // runtime image and really launches the installed exe,
            // so a future missing module fails CI, not users.
            // java.instrument + jdk.unsupported: found by the CI
            // jdeps audit of the installed jars (Compose/Kotlin
            // runtime paths), also absent from the auto-detected set.
            modules("java.net.http", "java.instrument", "jdk.unsupported")
            packageName = "FlyLink"
            // Overridable so CI can prove an in-place upgrade
            // (0.1.0 -> 0.1.8) with the same upgradeUuid:
            //   ./gradlew :app:packageMsi -Pflylink.packageVersion=0.1.8
            packageVersion =
                providers.gradleProperty("flylink.packageVersion").orElse("0.1.17").get()
            description = "FlinkVPN desktop client (development build)"
            vendor = "FlinkVPN"
            // Bundled extra files land in the app image resources dir.
            // CI stages Engine/ (flylink-engine.exe + pinned
            // mihomo.exe + wintun.dll) and licenses/ under
            // resources/windows-x64/ before createDistributable;
            // binaries are never committed. The unified WiX MSI
            // (windows/ci/Build-Msi.ps1) harvests the app image and
            // auto-registers FlyLinkEngine; jpackage only builds the
            // app image now.
            appResourcesRootDir.set(project.layout.projectDirectory.dir("resources"))
            windows {
                // Per-machine install under Program Files: the app
                // talks to a LocalSystem service, so its binaries must
                // not live in a user-writable directory. Installing the
                // service itself (later, separate step) needs elevation
                // either way.
                perUserInstall = false
                menu = true
                menuGroup = "FlinkVPN"
                shortcut = true
                dirChooser = true
                console = false
                // Stable product-line identity for Windows Installer
                // upgrades. NEVER change this: a new UUID would install
                // side-by-side instead of upgrading in place.
                upgradeUuid = "ae643e6f-8ce9-45ab-b282-5650b74d3bc3"
                // Official FlinkVPN gradient-F icon (Yi 2026-12-22):
                // generated multi-size ico (16-256) from the site
                // source gccltd/gccwebos-site public/favicon.svg
                // (= public/assets/growth/mark.svg), kept beside it
                // as app/icon/flinkvpn-source-favicon.svg. Without
                // this jpackage ships its default icon on the exe,
                // shortcuts and taskbar.
                iconFile.set(
                    project.layout.projectDirectory.file("icon/flinkvpn.ico"),
                )
            }
            macOS {
                // macOS DMG test package (formal batch 1C): Compose
                // Desktop jpackage DMG built on the macOS CI runner
                // only. Unsigned and NOT notarized (no Developer ID
                // CA signing in this batch): Gatekeeper will warn on
                // first open, and this is not a public release. No
                // PacketTunnel/engine is bundled yet; CI stages
                // licenses/ + SBOM under resources/macos-<arch>/
                // (macos/ci/stage-licenses.sh) before packageDmg.
                bundleID = "com.flinkvpn.desktop"
                appCategory = "public.app-category.utilities"
                minimumSystemVersion = "11.0"
            }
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
