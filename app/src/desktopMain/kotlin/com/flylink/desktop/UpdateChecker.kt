package com.flylink.desktop

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.util.Base64
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Duration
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
            .proxy(systemProxySelector())
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build()
        val request = HttpRequest.newBuilder(URI(LATEST_RELEASE_URL))
            .timeout(Duration.ofSeconds(15))
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "FlinkVPN-Desktop/$FlinkAppVersion")
            .GET()
            .build()
        val response = client.sendWithDirectFallback(request, HttpResponse.BodyHandlers.ofString())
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
 * Plain-language signature failure for the settings UI
 * (Yi 2026-12-23): never echo the raw PowerShell output —
 * a CLIXML progress blob ("Preparing modules for first
 * use") once landed in the status field and was shown to
 * the user verbatim. Only the known status category
 * shapes the sentence; anything else is "cannot confirm".
 */
internal fun signatureFailureMessage(info: SignatureInfo?): String =
    when (info?.status?.trim()) {
        "HashMismatch" ->
            "签名校验未通过：文件内容与签名不一致（可能已损坏），" +
                "更新未安装，请重新下载或从官网手动安装"
        "NotSigned" ->
            "签名校验未通过：安装包没有签名，更新未安装，" +
                "请从官网手动下载安装"
        else ->
            "签名校验未通过：无法确认安装包签名，更新未安装，" +
                "请重试或从官网手动下载安装"
    }

/**
 * Extract `Status|Thumbprint` from PowerShell output
 * tolerantly (Yi 2026-12-23): first use of a module makes
 * PowerShell serialize a progress record as CLIXML
 * ("Preparing modules for first use") onto stderr; with
 * streams merged that blob became the last line, the old
 * last-line parser took the XML as the status, and a
 * perfectly valid pinned signature was refused. The
 * command now prints a `FLINK-SIG:` marker line and
 * suppresses progress, streams are separated, and this
 * parser still finds the marker anywhere in the output
 * (CLIXML before or after it) instead of trusting line
 * position. Legacy bare `Status|Thumbprint` lines from
 * older output shapes are accepted as a fallback.
 */
internal fun parseSignatureInfoOutput(output: String): SignatureInfo? {
    val marker = Regex(
        "FLINK-SIG:([A-Za-z]+)\\|([0-9A-Fa-f]*)",
    ).findAll(output).lastOrNull()
    val legacy = if (marker == null) {
        Regex(
            "(?m)^(Valid|NotTrusted|UnknownError|HashMismatch|" +
                "NotSigned|Incompatible)\\|([0-9A-Fa-f]*)",
        ).findAll(output).lastOrNull()
    } else {
        null
    }
    val match = marker ?: legacy ?: return null
    val status = match.groupValues[1].trim()
    if (status.isEmpty()) return null
    return SignatureInfo(
        status = status,
        thumbprint = match.groupValues[2].trim()
            .takeIf { it.isNotEmpty() },
    )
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
    private val download: suspend (
        String, File, Long, (UpdateDownloadProgress) -> Unit,
    ) -> Unit = ::downloadFile,
    private val signatureInfo: (File) -> SignatureInfo? = ::authenticodeInfo,
    private val launch: (File) -> Unit = ::launchMsi,
) {
    suspend fun downloadVerifyAndLaunch(
        available: UpdateCheckResult.Available,
        onProgress: (UpdateDownloadProgress) -> Unit = {},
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
                download(asset.downloadUrl, target, asset.sizeBytes, onProgress)
                onProgress(UpdateDownloadProgress(
                    target.length(), asset.sizeBytes, 0,
                    UpdateStage.Verifying,
                ))
                if (asset.sizeBytes > 0 && target.length() != asset.sizeBytes) {
                    target.delete()
                    return@withContext UpdateInstallResult.Failed(
                        "下载不完整（大小不一致），请重试",
                    )
                }
                val actual = sha256Hex(target)
                if (!actual.equals(expected, ignoreCase = true)) {
                    target.delete()
                    return@withContext UpdateInstallResult.Failed(
                        "下载文件 SHA-256 与发布摘要不一致，已删除，请重试",
                    )
                }
                val info = signatureInfo(target)
                if (!signatureAccepted(info)) {
                    target.delete()
                    return@withContext UpdateInstallResult.Failed(
                        signatureFailureMessage(info),
                    )
                }
                onProgress(UpdateDownloadProgress(
                    target.length(), asset.sizeBytes, 0,
                    UpdateStage.Launching,
                ))
                try {
                    launch(target)
                } catch (e: Exception) {
                    // Keep the verified MSI: user can run it
                    // manually instead of re-downloading 108 MB.
                    return@withContext UpdateInstallResult.Failed(
                        "校验已通过，但安装程序未能启动：" +
                            (e.message ?: e.javaClass.simpleName) +
                            "。安装包已保留在 ${target.absolutePath}，" +
                            "可双击手动安装",
                    )
                }
                UpdateInstallResult.Launched
            }
        } catch (e: Exception) {
            UpdateInstallResult.Failed(
                e.message?.takeIf { it.isNotBlank() }
                    ?: e.javaClass.simpleName,
            )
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

/** Windows system proxy (Clash etc.) from the registry; the
 * Java default ignores it, so a 113 MB MSI went direct and
 * stalled while the small check request passed (Yi 2026-12-23). */
internal fun parseProxyServer(value: String?): Proxy? {
    val raw = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val entry = raw.split(';').map { it.trim() }
        .firstOrNull { it.startsWith("https=", true) }
        ?.substringAfter('=')
        ?: raw.split(';').map { it.trim() }
            .firstOrNull { it.startsWith("http=", true) }
            ?.substringAfter('=')
        ?: raw.substringBefore(';')
    val hostPort = entry.removePrefix("http://").removePrefix("https://")
        .substringBefore('/')
    val host = hostPort.substringBeforeLast(':').trim()
    val port = hostPort.substringAfterLast(':').toIntOrNull()
    if (host.isEmpty() || port == null || port !in 1..65535) return null
    return Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
}

/** System-proxy endpoint incl. SOCKS entries, for the latency
 *  probe's CONNECT/SOCKS5 fallback. The HTTP-only [parseProxyServer]
 *  above feeds HttpClient (which cannot use SOCKS); a registry
 *  value like `socks=127.0.0.1:10808` (v2rayN) or
 *  `http=…;https=…;socks=…` must still reach the probe
 *  (Yi 2026-12-23: third-party latency all timed out). */
internal data class SystemProxyEndpoint(
    val host: String,
    val port: Int,
    val socks: Boolean,
)

internal fun parseSystemProxyEndpoint(value: String?): SystemProxyEndpoint? {
    val raw = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val entries = raw.split(';').map { it.trim() }.filter { it.isNotEmpty() }
    fun entry(prefix: String): String? = entries
        .firstOrNull { it.startsWith("$prefix=", true) }
        ?.substringAfter('=')
    val socksEntry = entry("socks")
    val httpEntry = entry("https") ?: entry("http")
    val (chosen, socks) = when {
        httpEntry != null -> httpEntry to false
        socksEntry != null -> socksEntry to true
        entries.size == 1 && '=' !in entries[0] -> entries[0] to false
        else -> return null
    }
    val hostPort = chosen.trim()
        .removePrefix("http://").removePrefix("https://")
        .removePrefix("socks5://").removePrefix("socks://")
        .substringBefore('/')
    val host = hostPort.substringBeforeLast(':').trim()
        .removeSurrounding("[", "]")
    val port = hostPort.substringAfterLast(':').toIntOrNull()
    if (host.isEmpty() || port == null || port !in 1..65535) return null
    return SystemProxyEndpoint(host, port, socks)
}

@Volatile private var cachedProxyEndpoint: SystemProxyEndpoint? = null
@Volatile private var cachedProxyEndpointAtMs: Long = 0

internal fun windowsSystemProxyEndpoint(): SystemProxyEndpoint? {
    val now = System.currentTimeMillis()
    if (now - cachedProxyEndpointAtMs < 3_000) return cachedProxyEndpoint
    val fresh = try {
        val key = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion" +
            "\\Internet Settings"
        if (readWindowsRegistryValue(key, "ProxyEnable")?.trim() != "1") {
            null
        } else {
            parseSystemProxyEndpoint(
                readWindowsRegistryValue(key, "ProxyServer"),
            )
        }
    } catch (e: Throwable) {
        null
    }
    cachedProxyEndpoint = fresh; cachedProxyEndpointAtMs = now
    return fresh
}

@Volatile private var cachedProxy: Proxy? = null
@Volatile private var cachedProxyAtMs: Long = 0

internal fun windowsSystemProxy(): Proxy? {
    val now = System.currentTimeMillis()
    if (now - cachedProxyAtMs < 3_000) return cachedProxy
    val fresh = readWindowsSystemProxy()
    cachedProxy = fresh; cachedProxyAtMs = now
    return fresh
}

private fun readWindowsSystemProxy(): Proxy? = try {
    val key = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion" +
        "\\Internet Settings"
    if (readWindowsRegistryValue(key, "ProxyEnable")?.trim() != "1") {
        null
    } else {
        parseProxyServer(readWindowsRegistryValue(key, "ProxyServer"))
    }
} catch (e: Throwable) {
    null
}

internal fun systemProxySelector(): java.net.ProxySelector {
    return object : java.net.ProxySelector() {
        // Re-read per request: capturing once at app start left
        // sync/Grant on a dead proxy after Clash toggled
        // (Yi 2026-12-23). Direct listed second as fallback.
        override fun select(uri: URI?): List<Proxy> {
            val proxy = windowsSystemProxy()
            return if (proxy != null) listOf(proxy, Proxy.NO_PROXY)
            else listOf(Proxy.NO_PROXY)
        }
        override fun connectFailed(
            uri: URI?, sa: java.net.SocketAddress?, ioe: java.io.IOException?,
        ) = Unit
    }
}

/**
 * Streaming download with real progress, a 30 s stall timeout
 * (read timeout: no bytes for 30 s aborts with a reason instead
 * of hanging on "下载并校验中…" for 10 minutes), a 10 min total
 * cap, and the Windows system proxy first with one direct
 * retry (Yi 2026-12-23).
 */
private suspend fun downloadFile(
    url: String,
    target: File,
    totalBytes: Long,
    onProgress: (UpdateDownloadProgress) -> Unit,
) {
    withContext(Dispatchers.IO) {
        val proxy = windowsSystemProxy()
        // Yi 2026-12-23: download reached 92% then the capsule
        // silently reverted. A truncated/reset transfer must
        // resume (Range) and retry, not fail the whole update.
        val attempts = if (proxy != null) {
            listOf(proxy, proxy, Proxy.NO_PROXY)
        } else {
            listOf(Proxy.NO_PROXY, Proxy.NO_PROXY)
        }
        if (totalBytes > 0 && target.isFile &&
            target.length() == totalBytes
        ) return@withContext // already fully downloaded
        var lastError: Exception? = null
        for ((index, attemptProxy) in attempts.withIndex()) {
            try {
                downloadOnce(url, target, totalBytes, attemptProxy, onProgress)
                if (totalBytes <= 0 || target.length() == totalBytes) {
                    return@withContext
                }
                lastError = IllegalStateException(
                    "下载不完整 ${target.length()}/$totalBytes 字节",
                )
            } catch (e: Exception) {
                lastError = e
                // Keep the partial file for Range resume; only a
                // size-overflow partial is unusable.
                if (totalBytes > 0 && target.length() > totalBytes) {
                    target.delete()
                }
                if (index == attempts.lastIndex) break
                Thread.sleep(1000)
            }
        }
        throw lastError ?: IllegalStateException("download failed")
    }
}

private fun downloadOnce(
    url: String,
    target: File,
    totalBytes: Long,
    proxy: Proxy,
    onProgress: (UpdateDownloadProgress) -> Unit,
) {
    var current = URL(url)
    var redirects = 0
    while (true) {
        val conn = current.openConnection(proxy) as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.instanceFollowRedirects = false
        conn.setRequestProperty(
            "User-Agent", "FlinkVPN-Desktop/$FlinkAppVersion",
        )
        val resumeFrom = if (target.isFile) target.length() else 0L
        if (resumeFrom > 0 && (totalBytes <= 0 || resumeFrom < totalBytes)) {
            conn.setRequestProperty("Range", "bytes=$resumeFrom-")
        }
        val status = conn.responseCode
        if (status in 301..308) {
            val location = conn.getHeaderField("Location")
            conn.disconnect()
            check(!location.isNullOrBlank() && ++redirects <= 5) {
                "download redirect failed (HTTP $status)"
            }
            current = URL(current, location)
            continue
        }
        check(status in 200..299) { "download HTTP $status" }
        // 206 = server honoured Range (append); 200 = full body
        // (restart from zero even if a partial file exists).
        val append = status == 206 && resumeFrom > 0
        val total = if (totalBytes > 0) totalBytes
            else conn.contentLengthLong.coerceAtLeast(0)
        val started = System.nanoTime()
        var downloaded = if (append) resumeFrom else 0L
        var lastReport = 0L
        var lastBytes = 0L
        var speed = 0L
        try {
            conn.inputStream.use { input ->
                java.io.FileOutputStream(target, append).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = try {
                            input.read(buffer)
                        } catch (e: java.net.SocketTimeoutException) {
                            throw IllegalStateException(
                                "下载停滞：30 秒无数据，已中止，请重试",
                            )
                        }
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        val now = System.nanoTime()
                        check(now - started < 600_000_000_000L) {
                            "下载超时：超过 10 分钟，已中止，请重试"
                        }
                        if (now - lastReport >= 250_000_000L) {
                            val elapsed = (now - lastReport) / 1e9
                            if (lastReport > 0 && elapsed > 0) {
                                speed = ((downloaded - lastBytes) / elapsed)
                                    .toLong()
                            }
                            lastReport = now
                            lastBytes = downloaded
                            onProgress(
                                UpdateDownloadProgress(
                                    downloaded, total, speed,
                                ),
                            )
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
        onProgress(UpdateDownloadProgress(downloaded, total, speed))
        return
    }
}

/**
 * Authenticode status + signer thumbprint via PowerShell,
 * printed as one `Status|Thumbprint` line; null when
 * unreadable (which [signatureAccepted] refuses).
 */
private fun authenticodeInfo(file: File): SignatureInfo? = try {
    val path = file.absolutePath.replace("'", "''")
    // Suppress progress/information/warning streams at the
    // source: first module use otherwise emits a CLIXML
    // progress record ("Preparing modules for first use")
    // that polluted the parse and refused a valid pinned
    // signature on Yi's machine (2026-12-23). The result
    // is one marker line, parsed tolerantly anywhere in
    // stdout; stderr never reaches the parser.
    val command =
        "\$ProgressPreference = 'SilentlyContinue'; " +
            "\$InformationPreference = 'SilentlyContinue'; " +
            "\$WarningPreference = 'SilentlyContinue'; " +
            "\$VerbosePreference = 'SilentlyContinue'; " +
            "\$s = Get-AuthenticodeSignature -LiteralPath '$path'; " +
            "\"FLINK-SIG:\$(\$s.Status)|" +
            "\$(\$s.SignerCertificate.Thumbprint)\""
    // 113 MB MSI + antivirus scan can exceed 30 s on a real
    // machine (Yi 2026-12-23); 120 s, and if the hidden
    // CreateProcess path yields no marker line, retry via a
    // plain ProcessBuilder PowerShell before refusing.
    val result = runHiddenPowerShell(command, timeoutSeconds = 120)
        ?.takeIf { it.first == 0 && "FLINK-SIG:" in it.second }
        ?: runPlainPowerShell(command, timeoutSeconds = 120)
    if (result == null || result.first != 0) {
        null
    } else {
        parseSignatureInfoOutput(result.second)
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
private interface Shell32RunAs : Library {
    fun ShellExecuteW(
        hwnd: Pointer?, verb: WString, file: WString,
        params: WString, dir: WString?, show: Int,
    ): Pointer?
}

private val shell32RunAs: Shell32RunAs? by lazy {
    try { Native.load("shell32", Shell32RunAs::class.java) }
    catch (e: Throwable) { null }
}

private fun launchMsi(file: File) {
    // Primary: ShellExecute "runas" directly from the GUI process.
    // Hidden PowerShell Start-Process -Verb RunAs verified then
    // silently never installed on Yi's machine (CREATE_NO_WINDOW
    // parent suppresses the UAC foreground); ShellExecute is the
    // shell verb Explorer itself uses, no console involved.
    val log = File(file.parentFile, "flinkvpn-update-install.log")
    runCatching { log.delete() }
    // FLYLINK_LAUNCH_AFTER_INSTALL=1: after the capsule upgrade
    // the MSI commit action relaunches the main window as the
    // ordinary user, foreground (v0.1.13). Explicit even though
    // interactive installs default to launching, so a future
    // default change cannot strand the user without a window.
    val params = "/i \"${file.absolutePath}\" /passive /norestart " +
        "FLYLINK_LAUNCH_AFTER_INSTALL=1 " +
        "/L*v \"${log.absolutePath}\""
    val shell = shell32RunAs
    if (shell != null) {
        val result = shell.ShellExecuteW(
            null, WString("runas"), WString("msiexec.exe"),
            WString(params), null, 1, // SW_SHOWNORMAL
        )
        val code = result?.let { Pointer.nativeValue(it) } ?: 0L
        // ShellExecute returns >32 on success; <=32 is an error
        // (5 = UAC declined). Only fall through on load failure,
        // never double-launch after a declined UAC.
        check(code > 32) { "installer launch failed (ShellExecute $code); UAC may have been declined" }
        // Confirm msiexec really started (Yi 2026-12-23: capsule
        // verified, nothing installed, UI claimed launched).
        // The /L*v log appears as soon as msiexec runs; if it
        // never does, fall back to a VISIBLE PowerShell launch
        // instead of reporting a launch that never happened.
        // UAC consent can take the user a while; the old 20 s
        // wait then fired a SECOND visible launch (double UAC)
        // or reported failure while the prompt was still up.
        // Wait up to 180 s for the installer log; never
        // double-launch after ShellExecute accepted the verb.
        val deadline = System.currentTimeMillis() + 180_000
        while (System.currentTimeMillis() < deadline) {
            if (log.isFile && log.length() > 0) return
            Thread.sleep(250)
        }
        throw IllegalStateException(
            "180 秒内安装程序未启动（UAC 可能被取消或未确认）",
        )
    }
    launchMsiViaPowerShell(file)
}

private fun launchMsiViaPowerShell(file: File, visible: Boolean = false) {
    val msi = file.absolutePath.replace("'", "''")
    val log = File(file.parentFile, "flinkvpn-update-install.log")
        .absolutePath.replace("'", "''")
    val command =
        "\$ProgressPreference = 'SilentlyContinue'; " +
            "\$p = Start-Process msiexec.exe -Verb RunAs -PassThru " +
            "-ArgumentList '/i','\"$msi\"','/passive','/norestart'," +
            "'FLYLINK_LAUNCH_AFTER_INSTALL=1'," +
            "'/L*v','\"$log\"' -ErrorAction Stop; " +
            "Start-Sleep -Milliseconds 1500; " +
            "if (\$p.HasExited -and \$p.ExitCode -notin 0,3010) " +
            "{ throw \"msiexec exited \$(\$p.ExitCode)\" }; " +
            "\"MSI-LAUNCHED pid=\$(\$p.Id)\""
    val result = if (visible) {
        // Visible console: the hidden path already failed to
        // start anything once; the user must see this attempt.
        val proc = ProcessBuilder(
            "powershell.exe", "-NoProfile", "-ExecutionPolicy",
            "Bypass", "-Command", command,
        ).redirectErrorStream(true).start()
        val output = proc.inputStream.readBytes().toString(Charsets.UTF_8)
        proc.waitFor() to output
    } else {
        runHiddenPowerShell(command, timeoutSeconds = 120)
            ?: throw IllegalStateException("installer launch timed out")
    }
    val output = result.second
    // Never echo raw PowerShell output to the user: it can
    // carry CLIXML progress XML (Yi 2026-12-23).
    check(result.first == 0 && "MSI-LAUNCHED" in output) {
        "安装程序未能启动，请重试或手动安装"
    }
}


private fun runPlainPowerShell(
    command: String,
    timeoutSeconds: Long,
): Pair<Int, String>? = try {
    val encoded = Base64.getEncoder().encodeToString(
        command.toByteArray(Charsets.UTF_16LE),
    )
    val proc = ProcessBuilder(
        "powershell.exe", "-NoProfile", "-NonInteractive",
        "-WindowStyle", "Hidden", "-ExecutionPolicy", "Bypass",
        "-EncodedCommand", encoded,
    ).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    if (!proc.waitFor(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)) {
        proc.destroyForcibly(); null
    } else {
        proc.exitValue() to
            proc.inputStream.readBytes().toString(Charsets.UTF_8)
    }
} catch (e: Exception) {
    null
}

/**
 * Run PowerShell with CREATE_NO_WINDOW and output to a file.
 * ProcessBuilder + -WindowStyle Hidden still flashed a console
 * (powershell.exe is a console-subsystem binary; the window is
 * created before the style applies), and readText() before
 * waitFor() could block forever so the timeout never fired
 * (Yi 2026-12-23). Here the timeout is real: wait first, then
 * read the output file. Returns exit code to output, or null
 * on timeout/spawn failure.
 */
private interface Kernel32Hidden : Library {
    fun CreateFileW(
        name: WString, access: Int, share: Int, security: Pointer?,
        disposition: Int, flags: Int, template: Pointer?,
    ): Pointer?
    fun CreateProcessW(
        app: WString?, command: WString, procSec: Pointer?,
        threadSec: Pointer?, inherit: Boolean, flags: Int,
        env: Pointer?, dir: WString?, startup: Pointer,
        processInfo: Pointer,
    ): Boolean
    fun WaitForSingleObject(handle: Pointer, millis: Int): Int
    fun GetExitCodeProcess(handle: Pointer, code: IntByReference): Boolean
    fun TerminateProcess(handle: Pointer, code: Int): Boolean
    fun CloseHandle(handle: Pointer): Boolean
}

private val kernel32Hidden: Kernel32Hidden? by lazy {
    try {
        Native.load("kernel32", Kernel32Hidden::class.java)
    } catch (e: Throwable) {
        null
    }
}

internal fun runHiddenPowerShell(
    command: String,
    timeoutSeconds: Long,
): Pair<Int, String>? {
    val lib = kernel32Hidden ?: return null
    val outFile = File.createTempFile("flinkvpn-ps-", ".log")
    val errFile = File.createTempFile("flinkvpn-ps-err-", ".log")
    try {
        val security = Memory(24)
        security.setInt(0, 24)
        security.setPointer(8, null)
        security.setInt(16, 1) // bInheritHandle
        fun createHandle(path: String, access: Int): Pointer? {
            val h = lib.CreateFileW(
                WString(path), access,
                0x00000003, security, 2, // CREATE_ALWAYS
                0x00000080, null, // FILE_ATTRIBUTE_NORMAL
            ) ?: return null
            return if (Pointer.nativeValue(h) == -1L) null else h
        }
        // stdout and stderr MUST be separate files: merged
        // streams let a CLIXML progress record on stderr
        // ("Preparing modules for first use") pollute the
        // stdout result parse and refuse a valid signature
        // (Yi 2026-12-23). Only stdout is returned.
        val handle = createHandle(
            outFile.absolutePath, 0x40000000, // GENERIC_WRITE
        ) ?: return null
        val errHandle = createHandle(
            errFile.absolutePath, 0x40000000,
        )
        val nulHandle = lib.CreateFileW(
            WString("NUL"), 0x80000000.toInt(), // GENERIC_READ
            0x00000003, security, 3, // OPEN_EXISTING
            0x00000080, null,
        )?.takeIf { Pointer.nativeValue(it) != -1L }
        val startup = Memory(104)
        startup.clear()
        startup.setInt(0, 104)
        startup.setInt(60, 0x00000100) // STARTF_USESTDHANDLES
        startup.setShort(64, 0) // SW_HIDE
        startup.setPointer(80, nulHandle ?: handle)
        startup.setPointer(88, handle)
        startup.setPointer(96, errHandle ?: handle)
        val processInfo = Memory(24)
        processInfo.clear()
        val encoded = Base64.getEncoder().encodeToString(
            command.toByteArray(Charsets.UTF_16LE),
        )
        val commandLine = "\"powershell.exe\" -NoProfile " +
            "-NonInteractive -ExecutionPolicy Bypass " +
            "-EncodedCommand $encoded"
        val created = lib.CreateProcessW(
            null, WString(commandLine), null, null, true,
            0x08000000, // CREATE_NO_WINDOW: no console flash
            null, null, startup, processInfo,
        )
        lib.CloseHandle(handle)
        errHandle?.let { lib.CloseHandle(it) }
        nulHandle?.let { lib.CloseHandle(it) }
        if (!created) return null
        val process = processInfo.getPointer(0)
        val thread = processInfo.getPointer(8)
        try {
            val wait = lib.WaitForSingleObject(
                process, (timeoutSeconds * 1000).toInt(),
            )
            if (wait != 0) { // WAIT_OBJECT_0
                lib.TerminateProcess(process, 1)
                return null
            }
            val code = IntByReference(1)
            lib.GetExitCodeProcess(process, code)
            return code.value to outFile.readText()
        } finally {
            if (thread != null) lib.CloseHandle(thread)
            if (process != null) lib.CloseHandle(process)
        }
    } catch (e: Exception) {
        return null
    } finally {
        outFile.delete()
        errFile.delete()
    }
}
