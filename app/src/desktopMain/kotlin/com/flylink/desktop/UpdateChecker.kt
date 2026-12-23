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
 * Signer-certificate thumbprints pinned into the app
 * (Yi 2026-12-23, fingerprint-whitelist release): the current
 * self-signed FlinkVPN code-signing certificate (expires
 * 2029-12-19; the same thumbprint CI asserts after signing,
 * see .github/workflows/ci.yml). A self-signed MSI reports
 * Authenticode status NotTrusted — on the CI runner it
 * actually reports UnknownError (untrusted chain; measured
 * 2026-12-23, PR #76) — even though its signature is intact,
 * so the in-app updater accepts that
 * exact signer by thumbprint until the Certum OV certificate
 * lands; a formally signed package passes via Valid instead.
 * This is a public certificate fingerprint, not a secret.
 */
internal val TrustedSignerThumbprints: Set<String> = setOf(
    "DD8FF7A83D71D59C9BB393DF0596D550AF157BFB",
)

/** Authenticode outcome for one file: Windows status string
 * (Valid / NotTrusted / HashMismatch / NotSigned / …) plus the
 * signer certificate thumbprint when a signer exists. */
data class SignatureInfo(
    val status: String?,
    val thumbprint: String?,
)

/** Thumbprints compare case/space/colon-insensitively. */
internal fun normalizeThumbprint(thumbprint: String?): String =
    thumbprint.orEmpty().filter { it.isLetterOrDigit() }.uppercase()

/**
 * Dual-accept signature decision (Yi 2026-12-23):
 * - Valid: a CA-issued (e.g. Certum OV) signature whose chain
 *   Windows trusts and whose hash matches — accept any signer.
 * - NotTrusted/UnknownError + pinned thumbprint: the chain is
 *   untrusted because the cert is self-signed (Windows reports
 *   either status for that; the real signed MSI measured
 *   UnknownError on the CI runner, PR #76). Chain trust is
 *   exactly what the thumbprint pin replaces, so accept only
 *   our exact pinned signer in those two statuses.
 * Everything else refuses — in particular HashMismatch (file
 * tampered after signing) refuses even when the thumbprint is
 * pinned, and NotSigned/Incompatible/unreadable never pass.
 * The SHA-256-vs-release-digest check runs before this, so a
 * swapped file fails there first regardless of signature.
 */
internal fun signatureAccepted(
    info: SignatureInfo?,
    trustedThumbprints: Set<String> = TrustedSignerThumbprints,
): Boolean {
    val status = info?.status?.trim().orEmpty()
    if (status.equals("Valid", ignoreCase = true)) return true
    val untrustedChain = status.equals("NotTrusted", ignoreCase = true) ||
        status.equals("UnknownError", ignoreCase = true)
    if (!untrustedChain) return false
    val thumbprint = normalizeThumbprint(info?.thumbprint)
    if (thumbprint.isEmpty()) return false
    return trustedThumbprints.any { normalizeThumbprint(it) == thumbprint }
}

/**
 * Download → verify → launch, in that order, installing
 * nothing on any failure (Yi 2026-12-23):
 * 1. MSI asset downloads to a temp directory.
 * 2. SHA-256 of the downloaded file must equal the release
 *    asset digest (missing digest = refuse).
 * 3. Authenticode signature must pass [signatureAccepted]:
 *    Valid formal certificate OR untrusted-chain status
 *    (NotTrusted/UnknownError) with the pinned
 *    self-signed signer thumbprint (Windows
 *    Get-AuthenticodeSignature; other hosts cannot verify an
 *    MSI signature and refuse rather than guess).
 * 4. Only then msiexec starts the upgrade.
 * Any verification failure deletes the download and installs
 * nothing. Download/signature/launch are injectable for tests.
 */
class UpdateInstaller(
    private val osName: String = System.getProperty("os.name") ?: "",
    private val tempDir: File = File(
        System.getProperty("java.io.tmpdir"), "flylink-update",
    ),
    private val download: suspend (String, File) -> Unit = ::downloadFile,
    private val signatureInfo: (File) -> SignatureInfo? = ::authenticodeInfo,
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
                val info = signatureInfo(target)
                if (!signatureAccepted(info)) {
                    target.delete()
                    return@withContext UpdateInstallResult.Failed(
                        "signature not valid: " +
                            "${info?.status ?: "unreadable"} " +
                            "thumbprint=${info?.thumbprint ?: "none"}",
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

/**
 * Authenticode status + signer thumbprint via PowerShell,
 * printed as one `Status|Thumbprint` line; null when
 * unreadable (which [signatureAccepted] refuses).
 */
private fun authenticodeInfo(file: File): SignatureInfo? = try {
    val path = file.absolutePath.replace("'", "''")
    val command = "\$s = Get-AuthenticodeSignature -LiteralPath '$path'; " +
        "\"\$(\$s.Status)|\$(\$s.SignerCertificate.Thumbprint)\""
    val process = ProcessBuilder(
        "powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-Command",
        command,
    ).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    if (!process.waitFor(30, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        null
    } else if (process.exitValue() != 0) {
        null
    } else {
        val line = output.trim().lines().lastOrNull()?.trim()
        val parts = line?.split("|", limit = 2)
        if (parts.isNullOrEmpty() || parts[0].isBlank()) {
            null
        } else {
            SignatureInfo(
                status = parts[0].trim(),
                thumbprint = parts.getOrNull(1)?.trim()
                    ?.takeIf { it.isNotEmpty() },
            )
        }
    }
} catch (e: Exception) {
    null
}

/**
 * Launch the verified MSI elevated (Yi 2026-12-23: v0.1.0
 * capsule verified then nothing installed). The MSI is
 * perMachine/elevated; a plain ProcessBuilder msiexec from
 * the non-elevated GUI never brought the UAC prompt/installer
 * to the foreground on the real machine and the app stayed
 * running holding its files, so the upgrade silently never
 * started while the UI claimed it had. Start-Process
 * -Verb RunAs forces the UAC consent foreground, /passive
 * shows real install progress without clicks, /L*v keeps a
 * log next to the download, and a cancelled UAC or a dead
 * msiexec throws here instead of faking Launched. The caller
 * exits the app right after a successful launch so no GUI
 * process holds files the upgrade must replace.
 */
private fun launchMsi(file: File) {
    val msi = file.absolutePath.replace("'", "''")
    val log = File(file.parentFile, "flinkvpn-update-install.log")
        .absolutePath.replace("'", "''")
    val command =
        "\$p = Start-Process msiexec.exe -Verb RunAs -PassThru " +
            "-ArgumentList '/i','\"$msi\"','/passive','/norestart'," +
            "'/L*v','\"$log\"' -ErrorAction Stop; " +
            "Start-Sleep -Milliseconds 1500; " +
            "if (\$p.HasExited -and \$p.ExitCode -notin 0,3010) " +
            "{ throw \"msiexec exited \$(\$p.ExitCode)\" }; " +
            "\"MSI-LAUNCHED pid=\$(\$p.Id)\""
    val process = ProcessBuilder(
        "powershell.exe", "-NoProfile", "-NonInteractive",
        "-WindowStyle", "Hidden", "-ExecutionPolicy", "Bypass",
        "-Command", command,
    ).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    if (!process.waitFor(120, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        throw IllegalStateException("installer launch timed out")
    }
    check(process.exitValue() == 0 && "MSI-LAUNCHED" in output) {
        "installer launch failed: ${output.trim().take(300)}"
    }
}

