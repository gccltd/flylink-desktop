package poc.cmp

actual fun platformLabel(): String =
    "Desktop JVM (${System.getProperty("os.name")} ${System.getProperty("os.arch")})"
