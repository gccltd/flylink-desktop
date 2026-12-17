// POC-SHARED-CMP-01 root: versions pinned to the existing baseline
// (Kotlin 2.3.10 / AGP 9.2.0, same as POC-SHARED-KMP-01 and the Android app).
// Compose Multiplatform candidate: 1.11.1 (Jetpack Compose 1.11.2 based;
// Android app BOM 2026.06.01 resolves Jetpack Compose 1.11.4).
// 1.12+/1.13 need newer Kotlin / compileSdk, see evidence/REPORT.md.
plugins {
    id("org.jetbrains.kotlin.multiplatform") version "2.3.10" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.10" apply false
    id("org.jetbrains.compose") version "1.11.1" apply false
    id("com.android.kotlin.multiplatform.library") version "9.2.0" apply false
}
