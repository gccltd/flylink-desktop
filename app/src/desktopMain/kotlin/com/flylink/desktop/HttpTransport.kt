package com.flylink.desktop

import java.net.ConnectException
import java.net.Proxy
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * API transport fallback (Yi 2026-12-23, v0.1.5 真机): every API
 * client used ONLY the Windows system proxy captured at app
 * start. A stale/dead proxy entry (Clash closed, TUN toggled)
 * then broke sync, Grant connect and login together with a
 * generic network failure, while direct node probes still
 * answered. On a connect failure (connection never established,
 * so no request reached the server and a retry cannot double
 * submit) retry once direct. The selector also re-reads the
 * registry per request (see systemProxySelector).
 */
private val directClient: HttpClient by lazy {
    HttpClient.newBuilder()
        .proxy(java.net.ProxySelector.of(null))
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()
}

internal fun <T> HttpClient.sendWithDirectFallback(
    request: HttpRequest,
    handler: HttpResponse.BodyHandler<T>,
): HttpResponse<T> = try {
    send(request, handler)
} catch (e: ConnectException) {
    directClient.send(request, handler)
} catch (e: HttpConnectTimeoutException) {
    directClient.send(request, handler)
}
