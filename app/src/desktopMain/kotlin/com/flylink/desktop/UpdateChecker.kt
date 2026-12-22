package com.flylink.desktop

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Real update check (formal batch 1B): one GET to the GitHub
 * releases API for gccltd/flylink-desktop, version compared
 * against [FlinkAppVersion]. A 404 means no release has been
 * published yet and is reported as such; any other failure is
 * reported as a failure. Nothing is downloaded or installed —
 * an available update only links to its release page.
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

/** Minimal `"field": "value"` extraction for the two string
 * fields read from the releases payload; no JSON dependency. */
internal fun jsonStringField(json: String, field: String): String? {
    val match = Regex(
        "\"" + Regex.escape(field) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"",
    ).find(json) ?: return null
    return match.groupValues[1]
        .replace("\\/", "/")
        .replace("\\\"", "\"")
        .replace("\\\\", "\\")
}
