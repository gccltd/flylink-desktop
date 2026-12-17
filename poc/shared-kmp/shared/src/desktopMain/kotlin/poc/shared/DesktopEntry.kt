package poc.shared

import java.io.File

/** Desktop JVM leaf: sees commonMain + jvmSharedMain, plus desktop java.*. */
fun desktopEntry(): String = "${greeting()}:${JvmShared.sha256Hex("desktop").take(8)}"

fun desktopHomeName(): String = File(System.getProperty("user.home")).name
