// POC-SHARED-KMP-01 root: plugin versions pinned to the Android repo baseline
// (Kotlin 2.3.10, AGP 9.2.0). Declared apply=false so :shared shares one classpath.
plugins {
    id("org.jetbrains.kotlin.multiplatform") version "2.3.10" apply false
    id("com.android.kotlin.multiplatform.library") version "9.2.0" apply false
}
