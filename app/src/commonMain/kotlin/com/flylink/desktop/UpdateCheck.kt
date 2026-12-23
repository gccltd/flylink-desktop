package com.flylink.desktop

/**
 * Update check + upgrade via GitHub Releases of the public
 * gccltd/flylink-desktop repo (Yi 2026-12-23): no self-hosted
 * version-manifest server. The host asks releases/latest,
 * compares versions, and — only when the user asks to upgrade —
 * downloads the release's MSI asset to a temp directory,
 * verifies its SHA-256 against the release asset digest and
 * its Authenticode signature (dual-accept: Valid formal
 * certificate, or untrusted-chain status with the pinned
 * signer thumbprint — see UpdateChecker.kt), and starts the
 * installer only when both pass. Any failure installs
 * nothing and deletes the download. No release
 * published yet is reported as such, never as "latest".
 */
sealed interface UpdateCheckResult {
    data class Available(
        val version: String,
        val releaseUrl: String,
        /** MSI asset of that release, when it carries one. */
        val asset: UpdateAsset? = null,
    ) : UpdateCheckResult

    data object UpToDate : UpdateCheckResult
    data object NoRelease : UpdateCheckResult
    data class Failed(val reason: String) : UpdateCheckResult
}

/** One downloadable release asset with its published digest. */
data class UpdateAsset(
    val name: String,
    val downloadUrl: String,
    /** Lowercase hex SHA-256 from the asset `digest` field;
     * null when GitHub published none — then nothing installs. */
    val sha256: String?,
    val sizeBytes: Long = 0L,
)

/** Outcome of download + verify + launch; Failed = not installed. */
enum class UpdateStage { Downloading, Verifying, Launching }

data class UpdateDownloadProgress(
    val bytesDownloaded: Long,
    val totalBytes: Long,
    val bytesPerSecond: Long,
    val stage: UpdateStage = UpdateStage.Downloading,
) {
    val percent: Int get() = if (totalBytes > 0)
        ((bytesDownloaded * 100) / totalBytes).toInt().coerceIn(0, 100) else 0
}

sealed interface UpdateInstallResult {
    data object Launched : UpdateInstallResult
    data class Failed(val reason: String) : UpdateInstallResult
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
    asset: UpdateAsset? = null,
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
            asset,
        )
    } else {
        UpdateCheckResult.UpToDate
    }
}
