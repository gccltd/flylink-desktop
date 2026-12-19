import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    // AGP 9: KMP modules must use the Android-KMP library plugin
    // (proven in POC-SHARED-KMP-01).
    id("com.android.kotlin.multiplatform.library")
}

// Shared Core: platform-independent account / subscription / node / API /
// connection-state / engine-IPC logic. No Android, Windows or macOS APIs
// may leak in here; platform hosts (desktop app, future Android migration
// under separate approval) depend on this module, never the reverse.
kotlin {
    jvmToolchain(17)

    android {
        namespace = "com.flylink.shared.core"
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
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}
