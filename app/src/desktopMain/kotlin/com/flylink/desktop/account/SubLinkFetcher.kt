package com.flylink.desktop.account

import com.flylink.desktop.sendWithDirectFallback

import java.io.InputStream
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.zip.GZIPInputStream

/** Plain-language subscription-link failure classes for the UI. */
enum class SubLinkErrorKind(val plainMessage: String) {
    INVALID_LINK("链接格式不对，请检查后重新粘贴完整的订阅链接。"),
    BLOCKED_HOST("这个链接指向本机或内网地址，已拒绝拉取。"),
    LINK_EXPIRED("订阅链接已失效或被拒绝，请向服务商确认后重新导入。"),
    FETCH_FAILED("拉取订阅失败，可能是网络问题或链接暂时不可用，请稍后重试。"),
    TOO_LARGE("订阅内容过大，已停止导入。"),
    NO_NODES("这个链接里没有解析出节点，请确认是 Clash 或通用订阅链接。"),
    ALL_UNSUPPORTED("订阅里的节点协议暂不支持，暂时不能连接。"),
}

class SubLinkException(
    val kind: SubLinkErrorKind,
) : Exception(kind.plainMessage)

/** Fetches one user-pasted subscription artifact. Never logs the URL. */
interface SubLinkFetcher {
    fun fetch(url: String): String
}

/**
 * Validate a pasted link before any network use. https only; http
 * is accepted solely for loopback test subscriptions. Userinfo and
 * fragments are rejected/stripped so credentials cannot hide in
 * unexpected places. Returns the normalised URI.
 */
internal fun validateSubLinkUrl(raw: String): URI {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed.length > 8192 ||
        trimmed.any { it.isWhitespace() || it.code < 0x20 }
    ) {
        throw SubLinkException(SubLinkErrorKind.INVALID_LINK)
    }
    val uri = runCatching { URI.create(trimmed) }.getOrNull()
        ?: throw SubLinkException(SubLinkErrorKind.INVALID_LINK)
    val scheme = uri.scheme?.lowercase()
    val host = uri.host?.lowercase()
        ?: throw SubLinkException(SubLinkErrorKind.INVALID_LINK)
    if (uri.userInfo != null) {
        throw SubLinkException(SubLinkErrorKind.INVALID_LINK)
    }
    val loopback = host == "localhost" || host == "127.0.0.1" || host == "::1"
    when {
        scheme == "https" -> Unit
        scheme == "http" && loopback -> Unit
        else -> throw SubLinkException(SubLinkErrorKind.INVALID_LINK)
    }
    if (uri.port > 65535) {
        throw SubLinkException(SubLinkErrorKind.INVALID_LINK)
    }
    // IP-literal private targets are refused without DNS; hostnames
    // are checked after resolution in the fetcher.
    if (!loopback && isPrivateIpLiteral(host)) {
        throw SubLinkException(SubLinkErrorKind.BLOCKED_HOST)
    }
    return URI(
        scheme, null, host, uri.port,
        uri.path?.ifEmpty { "/" } ?: "/",
        uri.query, null,
    )
}

internal fun isPrivateIpLiteral(host: String): Boolean {
    val addr = runCatching {
        // Only parse literals here; never resolve a hostname.
        if (host.contains(':') || host.all { it.isDigit() || it == '.' }) {
            InetAddress.getByName(host)
        } else {
            null
        }
    }.getOrNull() ?: return false
    return addr.isLoopbackAddress || addr.isSiteLocalAddress ||
        addr.isLinkLocalAddress || addr.isMulticastAddress ||
        addr.isAnyLocalAddress
}

/**
 * HTTPS subscription download with manual redirects (each hop
 * re-validated), a 4 MB cap, gzip handling and a Clash-compatible
 * user agent (many providers shape the response by UA). The link
 * itself is a capability: it is never logged, never put in an
 * error message, and no Authorization header is sent.
 *
 * SSRF posture: the user pastes their own link into their own
 * client, so fetching it is the feature; loopback/private/
 * link-local targets are still refused (loopback http test links
 * excepted). Hostname resolution is checked before the request;
 * a hostile DNS rebinding between check and connect remains a
 * documented residual risk of any local subscription client.
 */
class HttpSubLinkFetcher(
    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build(),
    private val resolveHost: (String) -> Array<InetAddress> =
        { InetAddress.getAllByName(it) },
) : SubLinkFetcher {
    override fun fetch(url: String): String {
        var uri = validateSubLinkUrl(url)
        var redirects = 0
        while (true) {
            checkHostAllowed(uri)
            val request = HttpRequest.newBuilder()
                .uri(uri)
                .timeout(Duration.ofSeconds(20))
                .header("User-Agent", "clash.meta/1.19.35 FlinkVPN/0.1.0")
                .header("Accept", "*/*")
                .header("Accept-Encoding", "gzip")
                .header("Cache-Control", "no-store")
                .GET()
                .build()
            val response = try {
                http.sendWithDirectFallback(request, HttpResponse.BodyHandlers.ofInputStream())
            } catch (e: Exception) {
                throw SubLinkException(SubLinkErrorKind.FETCH_FAILED)
            }
            val status = response.statusCode()
            if (status in 300..399) {
                response.body().close()
                val location = response.headers().firstValue("location")
                    .orElse(null)
                    ?: throw SubLinkException(SubLinkErrorKind.FETCH_FAILED)
                if (++redirects > 5) {
                    throw SubLinkException(SubLinkErrorKind.FETCH_FAILED)
                }
                uri = validateSubLinkUrl(uri.resolve(location).toString())
                continue
            }
            if (status == 401 || status == 403 || status == 404) {
                response.body().close()
                throw SubLinkException(SubLinkErrorKind.LINK_EXPIRED)
            }
            if (status !in 200..299) {
                response.body().close()
                throw SubLinkException(SubLinkErrorKind.FETCH_FAILED)
            }
            val encoding = response.headers()
                .firstValue("content-encoding").orElse("")
            val stream: InputStream = if (encoding.contains("gzip", true)) {
                try {
                    GZIPInputStream(response.body())
                } catch (e: Exception) {
                    throw SubLinkException(SubLinkErrorKind.FETCH_FAILED)
                }
            } else {
                response.body()
            }
            val bytes = stream.use { readCapped(it, MAX_ARTIFACT_BYTES) }
            return String(bytes, Charsets.UTF_8)
        }
    }

    private fun checkHostAllowed(uri: URI) {
        val host = uri.host?.lowercase() ?: return
        if (host == "localhost" || host == "127.0.0.1" || host == "::1") {
            return // loopback test subscription (http) / local https
        }
        val addresses = try {
            resolveHost(host)
        } catch (e: Exception) {
            throw SubLinkException(SubLinkErrorKind.FETCH_FAILED)
        }
        if (addresses.isEmpty() || addresses.any { addr ->
                addr.isLoopbackAddress || addr.isSiteLocalAddress ||
                    addr.isLinkLocalAddress || addr.isMulticastAddress ||
                    addr.isAnyLocalAddress
            }
        ) {
            throw SubLinkException(SubLinkErrorKind.BLOCKED_HOST)
        }
    }

    private fun readCapped(stream: InputStream, cap: Int): ByteArray {
        val buffer = ByteArray(64 * 1024)
        val out = java.io.ByteArrayOutputStream()
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            if (out.size() + read > cap) {
                throw SubLinkException(SubLinkErrorKind.TOO_LARGE)
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private companion object {
        const val MAX_ARTIFACT_BYTES = 4_000_000
    }
}
