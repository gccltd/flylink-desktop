package com.flylink.shared.core.account

/**
 * Which backend the desktop client talks to: production by default,
 * or an explicitly opted-in isolated backend for real-machine
 * verification windows (Yi approved 2026-12-20, after the lucky
 * window report found every origin hard-coded to production).
 *
 * Isolation is opt-in only and fail-closed:
 * - No environment at all => production, byte-for-byte the previous
 *   behaviour ([PortalConfig] constants).
 * - `FLYLINK_ISOLATED_BACKEND=1` plus `FLYLINK_ISOLATED_API_ORIGIN`
 *   points login (Cognito, when overridden), entitlements/nodes
 *   (PortalApi), device registration + Grant issuance (GrantBackend)
 *   and the subscription-artifact allowlist at the isolated backend.
 * - Any `FLYLINK_ISOLATED_*` variable present without the master
 *   switch, or an invalid origin, is a configuration error. The
 *   client must refuse to log in / connect in that state instead of
 *   silently falling back to production: an operator who believes
 *   they are isolated must never touch production by accident.
 * - Isolated origins are restricted to http(s) loopback or https on
 *   a FlyLink-owned domain — the same policy the helper enforces for
 *   its grant-keys override (provision.ValidateKeysURL). The
 *   Cognito endpoint may additionally be https on amazonaws.com
 *   (an isolated user pool) or loopback (a local mock).
 * - In isolated mode the subscription allowlist contains ONLY the
 *   isolated origins (never the production sub.* hosts), and Portal
 *   web destinations are blocked unless an isolated Portal origin is
 *   configured, so commercial flows cannot leak to production.
 * - Session/device caches are namespaced by backend
 *   ([storageNamespace]) so a production refresh token or device_id
 *   is never presented to the isolated backend and vice versa.
 */
data class DesktopBackendConfig(
    val isolated: Boolean,
    /** PortalApi + GrantBackend origin, no trailing slash. */
    val apiOrigin: String,
    /** Only these origins may serve a subscription artifact. */
    val subscriptionOrigins: Set<String>,
    val cognitoEndpoint: String,
    val cognitoPoolId: String,
    val cognitoMainClientId: String,
    /** Null = no bootstrap first login (isolated pool needs none). */
    val cognitoBootstrapClientId: String?,
    /** Null in isolated mode without an isolated Portal: blocked. */
    val portalWebOrigin: String?,
) {
    val cognitoPoolName: String get() = cognitoPoolId.substringAfter('_')

    /** Where the helper must fetch grant-keys for this backend. */
    val grantKeysUrl: String get() = "$apiOrigin/api/desktop/grant-keys"

    /**
     * Cache namespace: production keeps the historical locations;
     * each isolated backend gets its own, keyed by its origins.
     */
    val storageNamespace: String
        get() = if (!isolated) {
            "production"
        } else {
            "isolated-" + namespaceHash("$apiOrigin|$cognitoPoolId")
        }

    /** Plain-language banner; null in production (no banner shown). */
    val bannerLabel: String?
        get() = if (!isolated) {
            null
        } else {
            "隔离模式：后端 $apiOrigin（非生产，登录/权益/节点/授权均走隔离后端）"
        }

    /** One-line log identity; origins only, never credentials. */
    val logLabel: String
        get() = if (!isolated) {
            "backend=production api=$apiOrigin"
        } else {
            "backend=ISOLATED api=$apiOrigin subscription=" +
                "${subscriptionOrigins.sorted()} cognito=$cognitoEndpoint " +
                "pool=$cognitoPoolId portalWeb=${portalWebOrigin ?: "blocked"} " +
                "grantKeys=$grantKeysUrl namespace=$storageNamespace"
        }

    companion object {
        fun production(): DesktopBackendConfig = DesktopBackendConfig(
            isolated = false,
            apiOrigin = PortalConfig.API_ORIGIN,
            subscriptionOrigins = PortalConfig.SUBSCRIPTION_ORIGINS,
            cognitoEndpoint = PortalConfig.COGNITO_ENDPOINT,
            cognitoPoolId = PortalConfig.COGNITO_USER_POOL_ID,
            cognitoMainClientId = PortalConfig.COGNITO_MAIN_CLIENT_ID,
            cognitoBootstrapClientId = PortalConfig.COGNITO_BOOTSTRAP_CLIENT_ID,
            portalWebOrigin = PortalConfig.PORTAL_WEB_ORIGIN,
        )
    }
}

sealed interface BackendConfigResult {
    data class Ok(val config: DesktopBackendConfig) : BackendConfigResult

    /** Misconfigured isolation: caller must block login/connect. */
    data class Invalid(val message: String) : BackendConfigResult
}

object IsolatedBackendEnv {
    const val MASTER = "FLYLINK_ISOLATED_BACKEND"
    const val API_ORIGIN = "FLYLINK_ISOLATED_API_ORIGIN"
    const val SUBSCRIPTION_ORIGIN = "FLYLINK_ISOLATED_SUBSCRIPTION_ORIGIN"
    const val COGNITO_ENDPOINT = "FLYLINK_ISOLATED_COGNITO_ENDPOINT"
    const val COGNITO_POOL_ID = "FLYLINK_ISOLATED_COGNITO_POOL_ID"
    const val COGNITO_MAIN_CLIENT_ID = "FLYLINK_ISOLATED_COGNITO_MAIN_CLIENT_ID"
    const val COGNITO_BOOTSTRAP_CLIENT_ID =
        "FLYLINK_ISOLATED_COGNITO_BOOTSTRAP_CLIENT_ID"
    const val PORTAL_WEB_ORIGIN = "FLYLINK_ISOLATED_PORTAL_WEB_ORIGIN"

    val ALL = listOf(
        MASTER, API_ORIGIN, SUBSCRIPTION_ORIGIN, COGNITO_ENDPOINT,
        COGNITO_POOL_ID, COGNITO_MAIN_CLIENT_ID,
        COGNITO_BOOTSTRAP_CLIENT_ID, PORTAL_WEB_ORIGIN,
    )
}

/**
 * Parse the process environment into a backend config. Pure (the map
 * is injected) so the production default and every refusal are
 * unit-tested without touching a real environment.
 */
fun parseBackendConfig(env: Map<String, String>): BackendConfigResult {
    fun value(name: String): String? =
        env[name]?.trim()?.takeIf { it.isNotEmpty() }

    val master = value(IsolatedBackendEnv.MASTER)
    val present = IsolatedBackendEnv.ALL.filter { value(it) != null }
    if (master == null) {
        if (present.isNotEmpty()) {
            return BackendConfigResult.Invalid(
                "检测到隔离配置 ${present.joinToString(", ")}，但未设置 " +
                    "${IsolatedBackendEnv.MASTER}=1。已阻止登录与连接，" +
                    "不会回退到生产后端；请补齐开关或清除隔离配置后重启。",
            )
        }
        return BackendConfigResult.Ok(DesktopBackendConfig.production())
    }
    if (master !in setOf("1", "true", "TRUE")) {
        return BackendConfigResult.Invalid(
            "${IsolatedBackendEnv.MASTER} 只能是 1（开启隔离）或不设置" +
                "（生产），当前值无法识别。已阻止登录与连接，不会回退到生产后端。",
        )
    }

    val apiOrigin = value(IsolatedBackendEnv.API_ORIGIN)
        ?: return BackendConfigResult.Invalid(
            "隔离模式已开启但未设置 ${IsolatedBackendEnv.API_ORIGIN}。" +
                "已阻止登录与连接，不会回退到生产后端。",
        )
    validateIsolatedOrigin(apiOrigin)?.let {
        return BackendConfigResult.Invalid(
            "${IsolatedBackendEnv.API_ORIGIN} 不合规：$it",
        )
    }
    val api = normalizeOrigin(apiOrigin)

    val subscriptionOrigin = value(IsolatedBackendEnv.SUBSCRIPTION_ORIGIN)
    if (subscriptionOrigin != null) {
        validateIsolatedOrigin(subscriptionOrigin)?.let {
            return BackendConfigResult.Invalid(
                "${IsolatedBackendEnv.SUBSCRIPTION_ORIGIN} 不合规：$it",
            )
        }
    }
    // Isolated allowlist only: production sub.* hosts are excluded so
    // an isolated backend can never hand back a production artifact.
    val subscriptionOrigins = setOfNotNull(
        api,
        subscriptionOrigin?.let { normalizeOrigin(it) },
    )

    val portalWeb = value(IsolatedBackendEnv.PORTAL_WEB_ORIGIN)
    if (portalWeb != null) {
        validateIsolatedOrigin(portalWeb)?.let {
            return BackendConfigResult.Invalid(
                "${IsolatedBackendEnv.PORTAL_WEB_ORIGIN} 不合规：$it",
            )
        }
    }

    // Cognito override is all-or-nothing (endpoint + pool + main
    // client); a partial override would mix identity pools.
    val cognitoEndpoint = value(IsolatedBackendEnv.COGNITO_ENDPOINT)
    val cognitoPoolId = value(IsolatedBackendEnv.COGNITO_POOL_ID)
    val cognitoMain = value(IsolatedBackendEnv.COGNITO_MAIN_CLIENT_ID)
    val cognitoBootstrap = value(IsolatedBackendEnv.COGNITO_BOOTSTRAP_CLIENT_ID)
    val cognitoParts = listOfNotNull(cognitoEndpoint, cognitoPoolId, cognitoMain)
    val production = DesktopBackendConfig.production()
    val cognito: DesktopBackendConfig = when {
        cognitoParts.isEmpty() && cognitoBootstrap == null -> production
        cognitoParts.size != 3 -> return BackendConfigResult.Invalid(
            "隔离 Cognito 必须同时设置 ${IsolatedBackendEnv.COGNITO_ENDPOINT}、" +
                "${IsolatedBackendEnv.COGNITO_POOL_ID}、" +
                "${IsolatedBackendEnv.COGNITO_MAIN_CLIENT_ID}（三者缺一不可）。" +
                "已阻止登录与连接，不会混用生产身份池。",
        )
        else -> {
            validateCognitoEndpoint(cognitoEndpoint!!)?.let {
                return BackendConfigResult.Invalid(
                    "${IsolatedBackendEnv.COGNITO_ENDPOINT} 不合规：$it",
                )
            }
            if (!Regex("^[a-z]{2}-[a-z]+-\\d_[A-Za-z0-9]+$")
                    .matches(cognitoPoolId!!)
            ) {
                return BackendConfigResult.Invalid(
                    "${IsolatedBackendEnv.COGNITO_POOL_ID} 形状不合规" +
                        "（应为 <region>_<pool>）。",
                )
            }
            if (!Regex("^[A-Za-z0-9]{10,64}$").matches(cognitoMain!!) ||
                (cognitoBootstrap != null &&
                    !Regex("^[A-Za-z0-9]{10,64}$").matches(cognitoBootstrap))
            ) {
                return BackendConfigResult.Invalid(
                    "隔离 Cognito client id 形状不合规。",
                )
            }
            production.copy(
                cognitoEndpoint = normalizeEndpoint(cognitoEndpoint),
                cognitoPoolId = cognitoPoolId,
                cognitoMainClientId = cognitoMain,
                // No bootstrap client unless explicitly given: the
                // bootstrap login is the production hash-import
                // migration step, an isolated pool does not need it.
                cognitoBootstrapClientId = cognitoBootstrap,
            )
        }
    }

    return BackendConfigResult.Ok(
        DesktopBackendConfig(
            isolated = true,
            apiOrigin = api,
            subscriptionOrigins = subscriptionOrigins,
            cognitoEndpoint = cognito.cognitoEndpoint,
            cognitoPoolId = cognito.cognitoPoolId,
            cognitoMainClientId = cognito.cognitoMainClientId,
            cognitoBootstrapClientId = cognito.cognitoBootstrapClientId,
            portalWebOrigin = portalWeb?.let { normalizeOrigin(it) },
        ),
    )
}

private fun namespaceHash(text: String): String {
    var hash = 0xcbf29ce484222325uL
    val prime = 0x100000001b3uL
    for (ch in text) {
        hash = hash xor ch.code.toULong()
        hash *= prime
    }
    return hash.toString(16).padStart(16, '0').substring(0, 12)
}

private data class OriginParts(
    val scheme: String,
    val host: String,
    val port: Int?,
    val rest: String,
)

private fun parseOrigin(raw: String): OriginParts? {
    val schemeEnd = raw.indexOf("://")
    if (schemeEnd <= 0) return null
    val scheme = raw.substring(0, schemeEnd).lowercase()
    val afterScheme = raw.substring(schemeEnd + 3)
    if (afterScheme.isEmpty() || '@' in afterScheme.substringBefore('/')) {
        return null
    }
    val authority = afterScheme.substringBefore('/')
    val rest = afterScheme.substring(authority.length)
    if (authority.isEmpty() || authority.any { it.isWhitespace() }) return null
    val host: String
    val port: Int?
    if (authority.startsWith("[")) {
        val close = authority.indexOf(']')
        if (close < 0) return null
        host = authority.substring(1, close).lowercase()
        val tail = authority.substring(close + 1)
        port = when {
            tail.isEmpty() -> null
            tail.startsWith(":") -> tail.substring(1).toIntOrNull() ?: return null
            else -> return null
        }
    } else {
        val colon = authority.lastIndexOf(':')
        if (colon >= 0) {
            host = authority.substring(0, colon).lowercase()
            port = authority.substring(colon + 1).toIntOrNull() ?: return null
        } else {
            host = authority.lowercase()
            port = null
        }
    }
    if (host.isEmpty() || (port != null && port !in 1..65535)) return null
    return OriginParts(scheme, host, port, rest)
}

private fun isLoopbackHost(host: String): Boolean =
    host == "localhost" || host == "::1" ||
        Regex("^127\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}$").matches(host)

private fun isFlyLinkHost(host: String): Boolean =
    host == "flinkvpn.com" || host.endsWith(".flinkvpn.com") ||
        host == "gccwebos.com" || host.endsWith(".gccwebos.com")

/** Null when valid; otherwise the plain-language refusal reason. */
fun validateIsolatedOrigin(raw: String): String? {
    val parts = parseOrigin(raw.trim())
        ?: return "必须是形如 http://127.0.0.1:8787 或 " +
            "https://iso.gccwebos.com 的 origin（无账号、无路径）。"
    if (parts.rest.isNotEmpty() && parts.rest != "/") {
        return "只能是 origin，不能带路径/查询串。"
    }
    return when {
        isLoopbackHost(parts.host) ->
            if (parts.scheme in setOf("http", "https")) {
                null
            } else {
                "loopback 只允许 http/https。"
            }
        parts.scheme == "https" && isFlyLinkHost(parts.host) -> null
        else -> "只允许 http(s) loopback（隔离本机后端）或 https " +
            "FlyLink 自有域名（*.flinkvpn.com / *.gccwebos.com）。"
    }
}

private fun validateCognitoEndpoint(raw: String): String? {
    val parts = parseOrigin(raw.trim())
        ?: return "必须是形如 https://cognito-idp.<region>.amazonaws.com/ " +
            "或 http://127.0.0.1:<port>/ 的 endpoint。"
    if (parts.rest.isNotEmpty() && parts.rest != "/") {
        return "只能是 endpoint origin，不能带路径/查询串。"
    }
    return when {
        isLoopbackHost(parts.host) && parts.scheme in setOf("http", "https") ->
            null
        parts.scheme == "https" &&
            (parts.host == "amazonaws.com" ||
                parts.host.endsWith(".amazonaws.com")) -> null
        else -> "只允许 https amazonaws.com（隔离用户池）或 http(s) loopback。"
    }
}

private fun normalizeOrigin(raw: String): String {
    val parts = parseOrigin(raw.trim())!!
    val host = if (':' in parts.host) "[${parts.host}]" else parts.host
    val port = parts.port?.let { ":$it" } ?: ""
    return "${parts.scheme}://$host$port"
}

private fun normalizeEndpoint(raw: String): String =
    normalizeOrigin(raw) + "/"
