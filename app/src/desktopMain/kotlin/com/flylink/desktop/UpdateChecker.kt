package com.flylink.desktop

import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Real update check (formal batch 1B, Yi 2026-12-23): one GET
 * to the GitHub releases API for the public
 * gccltd/flylink-desktop repo — no self-hosted version
 * manifest. Version compared against [FlinkAppVersion]; a 404
 * means no release has been published yet and is reported as
 * such; any other failure is reported as a failure. Checking
 * downloads nothing.
 */
class UpdateChecker(
    private val currentVersion: String = FlinkAppVersion,
    private val fetch: suspend () -> Pair<Int, String> = ::fetchLatestRelease,
) {
    suspend fun check(): UpdateCheckResult = try {
        val (status, body) = fetch()
        when (status) {
            200 -> updateResultForTag(
                currentVersion,
                jsonStringField(body, "tag_name"),
                jsonStringField(body, "html_url"),
                parseMsiAsset(body),
            )
            404 -> UpdateCheckResult.NoRelease
            else -> UpdateCheckResult.Failed("GitHub releases HTTP $status")
        }
    } catch (e: Exception) {
        UpdateCheckResult.Failed(e.javaClass.simpleName)
    }
}

private const val LATEST_RELEASE_URL =
    "https://api.github.com/repos/gccltd/flylink-desktop/releases/latest"

private suspend fun fetchLatestRelease(): Pair<Int, String> =
    withContext(Dispatchers.IO) {
        val client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build()
        val request = HttpRequest.newBuilder(URI(LATEST_RELEASE_URL))
            .timeout(Duration.ofSeconds(15))
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "FlinkVPN-Desktop/$FlinkAppVersion")
            .GET()
            .build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        response.statusCode() to response.body()
    }

/** Minimal `"field": "value"` extraction for the string fields
 * read from the releases payload; no JSON dependency. */
internal fun jsonStringField(json: String, field: String): String? {
    val match = Regex(
        "\"" + Regex.escape(field) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"",
    ).find(json) ?: return null
    return match.groupValues[1]
        .replace("\\/", "/")
        .replace("\\\"", "\"")
        .replace("\\\\", "\\")
}

/**
 * The release's MSI asset (name, browser_download_url, digest,
 * size) from the assets array, or null when the release carries
 * no MSI. Asset objects list name before digest/size/
 * browser_download_url, so each asset's fields are read from
 * the slice starting at its name up to the next asset name.
 */
internal fun parseMsiAsset(releaseJson: String): UpdateAsset? {
    val nameRegex = Regex("\"name\"\\s*:\\s*\"([^\"]+)\"")
    val names = nameRegex.findAll(releaseJson).toList()
    for ((index, match) in names.withIndex()) {
        val name = match.groupValues[1]
        if (!name.endsWith(".msi", ignoreCase = true)) continue
        val end = names.getOrNull(index + 1)?.range?.first
            ?: releaseJson.length
        val slice = releaseJson.substring(match.range.first, end)
        val url = jsonStringField(slice, "browser_download_url")
            ?: continue
        val digest = jsonStringField(slice, "digest")
            ?.removePrefix("sha256:")
            ?.lowercase()
            ?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
        val size = Regex("\"size\"\\s*:\\s*(\\d+)").find(slice)
            ?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        return UpdateAsset(name, url, digest, size)
    }
    return null
}

/**
 * Download → verify → launch, in that order, installing
 * nothing on any failure (Yi 2026-12-23):
 * 1. MSI asset downloads to a temp directory.
 * 2. SHA-256 of the downloaded file must equal the release
 *    asset digest (missing digest = refuse).
 * 3. Authenticode signature must verify as Valid (Windows
 *    Get-AuthenticodeSignature; other hosts cannot verify an
 *    MSI signature and refuse rather than guess).
 * 4. Only then msiexec starts the upgrade.
 * Download/signature/launch are injectable for tests.
 */
class UpdateInstaller(
    private val osName: String = System.getProperty("os.name") ?: "",
    private val tempDir: File = File(
        System.getProperty("java.io.tmpdir"), "flylink-update",
    ),
    private val download: suspend (String, File) -> Unit = ::downloadFile,
    private val signatureStatus: (File) -> String? = ::authenticodeStatus,
    private val launch: (File) -> Unit = ::launchMsi,
) {
    suspend fun downloadVerifyAndLaunch(
        available: UpdateCheckResult.Available,
    ): UpdateInstallResult {
        val asset = available.asset
            ?: return UpdateInstallResult.Failed("release has no MSI asset")
        val expected = asset.sha256
            ?: return UpdateInstallResult.Failed(
                "release asset has no SHA-256 digest",
            )
        if (!osName.contains("win", ignoreCase = true)) {
            return UpdateInstallResult.Failed(
                "MSI signature can only be verified on Windows",
            )
        }
        return try {
            withContext(Dispatchers.IO) {
                if (!tempDir.isDirectory && !tempDir.mkdirs()) {
                    return@withContext UpdateInstallResult.Failed(
                        "cannot create temp directory",
                    )
                }
                // Asset name is server-supplied: keep only the
                // file-name part so it cannot escape tempDir.
                val target = File(tempDir, File(asset.name).name)
                download(asset.downloadUrl, target)
                if (asset.sizeBytes > 0 && target.length() != asset.sizeBytes) {
                    target.delete()
                    return@withContext UpdateInstallResult.Failed(
                        "downloaded size mismatch",
                    )
                }
                val actual = sha256Hex(target)
                if (!actual.equals(expected, ignoreCase = true)) {
                    target.delete()
                    return@withContext UpdateInstallResult.Failed(
                        "SHA-256 mismatch with release digest",
                    )
                }
                val status = signatureStatus(target)
                if (!status.equals("Valid", ignoreCase = true)) {
                    target.delete()
                    return@withContext UpdateInstallResult.Failed(
                        "signature not valid: ${status ?: "unreadable"}",
                    )
                }
                launch(target)
                UpdateInstallResult.Launched
            }
        } catch (e: Exception) {
            UpdateInstallResult.Failed(e.javaClass.simpleName)
        }
    }
}

internal fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private suspend fun downloadFile(url: String, target: File) {
    withContext(Dispatchers.IO) {
        val client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build()
        val request = HttpRequest.newBuilder(URI(url))
            .timeout(Duration.ofMinutes(10))
            .header("User-Agent", "FlinkVPN-Desktop/$FlinkAppVersion")
            .GET()
            .build()
        val response = client.send(
            request, HttpResponse.BodyHandlers.ofFile(target.toPath()),
        )
        check(response.statusCode() in 200..299) {
            "download HTTP ${response.statusCode()}"
        }
    }
}

/** Authenticode status via PowerShell; null when unreadable. */
private fun authenticodeStatus(file: File): String? = try {
    val path = file.absolutePath.replace("'", "''")
    val process = ProcessBuilder(
        "powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
        "(Get-AuthenticodeSignature -LiteralPath '$path').Status",
    ).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    if (!process.waitFor(30, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        null
    } else if (process.exitValue() != 0) {
        null
    } else {
        output.trim().lines().lastOrNull()?.trim()
    }
} catch (e: Exception) {
    null
}

private fun launchMsi(file: File) {
    ProcessBuilder("msiexec.exe", "/i", file.absolutePath).start()
}

