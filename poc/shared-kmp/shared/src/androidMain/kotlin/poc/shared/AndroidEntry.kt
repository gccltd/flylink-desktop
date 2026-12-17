package poc.shared

/** Android leaf: sees commonMain + jvmSharedMain, plus the Android SDK. */
fun androidEntry(): String = "${greeting()}:${JvmShared.sha256Hex("android").take(8)}"

/** Compile-only Android API reference; never called from host tests. */
fun androidSdkInt(): Int = android.os.Build.VERSION.SDK_INT
