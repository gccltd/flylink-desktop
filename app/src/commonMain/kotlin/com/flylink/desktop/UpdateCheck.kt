package com.flylink.desktop

/**
 * Update-check result (formal batch 1B). The host really asks
 * GitHub for the latest release of gccltd/flylink-desktop and
 * reports exactly what came back: a newer version (link only —
 * nothing is downloaded or installed automatically), already
 * latest, no release published yet, or a failed check. It never
 * claims "latest" without a successful answer.
 */
sealed interface UpdateCheckResult {
    data class Available(val version: String, val releaseUrl: String) :
        UpdateCheckResult

    data object UpToDate : UpdateCheckResult
    data object NoRelease : UpdateCheckResult
    data class Failed(val reason: String) : UpdateCheckResult
}

/** Numeric dotted-version compare; a leading v and any
 * pre-release/build suffix are ignored ("v0.2.0" == "0.2.0").
 * Returns negative/zero/positive like [Comparable.compareTo];
 * unparseable parts count as 0. Pure logic, unit-tested. */
fun compareVersions(a: String, b: String): Int {
    fun parts(v: String): List<Int> = v.trim()
        .removePrefix("v").removePrefix("V")
        .substringBefore('-').substringBefore('+')
        .split('.')
        .map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
    val pa = parts(a)
    val pb = parts(b)
    for (i in 0 until maxOf(pa.size, pb.size)) {
        val diff = (pa.getOrElse(i) { 0 }) - (pb.getOrElse(i) { 0 })
        if (diff != 0) return diff
    }
    return 0
}

/** Decide the result from a fetched latest-release tag. */
fun updateResultForTag(
    currentVersion: String,
    tag: String?,
    releaseUrl: String?,
): UpdateCheckResult {
    val version = tag?.trim()?.removePrefix("v")?.removePrefix("V")
    if (version.isNullOrEmpty()) {
        return UpdateCheckResult.Failed("release response had no tag")
    }
    return if (compareVersions(version, currentVersion) > 0) {
        UpdateCheckResult.Available(
            version,
            releaseUrl?.takeIf { it.isNotBlank() }
                ?: "https://github.com/gccltd/flylink-desktop/releases",
        )
    } else {
        UpdateCheckResult.UpToDate
    }
}
