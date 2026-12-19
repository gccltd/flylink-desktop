// FlyLink Desktop formal build. Versions pinned to the proven POC baseline
// (Kotlin 2.3.10 / AGP 9.2.0 / Compose Multiplatform 1.11.1), identical to
// poc/shared-cmp and the Android app baseline. Do not bump independently.
plugins {
    id("org.jetbrains.kotlin.multiplatform") version "2.3.10" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.10" apply false
    id("org.jetbrains.compose") version "1.11.1" apply false
    id("com.android.kotlin.multiplatform.library") version "9.2.0" apply false
}
