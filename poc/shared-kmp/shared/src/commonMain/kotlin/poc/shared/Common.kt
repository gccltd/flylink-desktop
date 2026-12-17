package poc.shared

/**
 * Declared in commonMain, implemented once in jvmSharedMain.
 * If the intermediate source set were not inherited by both leaf targets,
 * either the Android or the desktop compilation would fail with a
 * missing-actual error.
 */
expect fun platformLabel(): String

fun greeting(): String = "hello-${platformLabel()}"

fun add(a: Int, b: Int): Int = a + b
