package com.flylink.shared.core.account

import com.flylink.shared.core.ipc.Json

/**
 * Phase 6 account / subscription / node contract (Shared Core).
 *
 * Wire facts audited 2026-12-19 against the production clients (read-only):
 * - Identity is the production Cognito pool in ap-northeast-1. Web Portal
 *   (`portal-cognito-auth.ts`) and Android (`CognitoAuth.kt`) agree: a
 *   bootstrap-client USER_PASSWORD_AUTH first login (tokens discarded)
 *   followed by SRP on the main client; SOFTWARE_TOKEN_MFA may challenge.
 * - Business reads are Bearer access-token calls on the formal read
 *   surface: GET /api/read/v1/me, /me/entitlements, /me/usage,
 *   /me/subscription/requests. Subscription delivery mints via
 *   POST /api/write/v1/me/subscription/generate {planId, clientTarget}
 *   only when no stored subscriptionUrl exists (Android FormalBackend).
 * - Android's native API origin is https://portal.gccwebos.com and the
 *   subscription artifact origins are sub.flinkvpn.com / sub.gccwebos.com.
 * - There is no verified native server-side logout/revocation endpoint
 *   (Android PortalRepository states this explicitly); sign-out is a
 *   local clear and must be presented as such.
 *
 * Client ids below are public Cognito app-client identifiers (they ship
 * in the web bundle and the Android APK); they are not secrets.
 */
object PortalConfig {
    const val COGNITO_REGION = "ap-northeast-1"
    const val COGNITO_USER_POOL_ID = "ap-northeast-1_k52Oj4Qhc"
    const val COGNITO_MAIN_CLIENT_ID = "bdajqt4ifjkb5cfmlsn9emtv4"
    const val COGNITO_BOOTSTRAP_CLIENT_ID = "2tpmd7u9phuh5bgddibtumeaps"
    const val COGNITO_ENDPOINT = "https://cognito-idp.ap-northeast-1.amazonaws.com/"
    val COGNITO_POOL_NAME: String get() = COGNITO_USER_POOL_ID.substringAfter('_')

    /** Native-client API origin (Android productionRepository). */
    const val API_ORIGIN = "https://portal.gccwebos.com"

    /** Desktop Grant routes live only on the relay host (portal host 404s). */
    const val GRANT_ORIGIN = "https://agent-control.flinkvpn.com"

    /** Only these origins may serve a subscription artifact download. */
    val SUBSCRIPTION_ORIGINS = setOf(
        "https://sub.flinkvpn.com",
        "https://sub.gccwebos.com",
    )

    /** Desktop Portal entry for commercial / account flows. */
    const val PORTAL_WEB_ORIGIN = "https://web.flinkvpn.com"

    /** Refresh-token validity on the production clients is 30 days. */
    const val REFRESH_TOKEN_VALIDITY_MS = 30L * 24 * 60 * 60 * 1000
}

/**
 * Commercial / account destinations that stay in Portal (Phase 6 P0).
 * Paths verified 2026-12-22 against gccltd/flylink-web-portal source
 * (portal-browser-session VIEWS + user-portal-page nav copy):
 * dashboard = 概览 (account status, current plan, traffic),
 * marketplace = 套餐商城, wallet = Coins 钱包, orders = 订单流水,
 * redeem = 礼品卡领取, referrals = 推荐奖励, profile = 个人中心
 * (merged account & security: account info, authenticators,
 * passkeys). No credential, token or subscription link is ever
 * appended to these URLs; the browser session signs in normally.
 */
enum class PortalDestination(val label: String, val path: String) {
    /** 打开网页版用户中心: user-center home （概览）. */
    USER_CENTER("打开网页版用户中心", "/#portal=dashboard"),
    /** 首页 · 管理套餐: current subscription / plan management （概览
     *  shows current plan + traffic; renewals continue to 商城）. */
    MANAGE_PLAN("管理套餐", "/#portal=dashboard"),
    PURCHASE_OR_RENEW("购买与续费", "/#portal=marketplace"),
    RECHARGE("钱包充值", "/#portal=wallet"),
    ORDERS("我的订单", "/#portal=orders"),
    GIFT_CARD("礼品卡", "/#portal=redeem"),
    REFERRAL("邀请好友", "/#portal=referrals"),
    /** 账户安全: merged account & security page （个人中心）. */
    ACCOUNT_SECURITY("账户安全", "/#portal=profile"),
    REGISTER("注册账号", "/web/register/"),
    LOGIN_HELP("登录 / 忘记密码", "/"),
    ;

    /** Production URL (historical default). */
    val url: String get() = PortalConfig.PORTAL_WEB_ORIGIN + path

    /** URL on the configured backend's Portal origin. */
    fun urlFor(portalWebOrigin: String): String =
        portalWebOrigin.trimEnd('/') + path
}

/**
 * How the persisted refresh token was issued, which decides where
 * it may be presented for renewal:
 * - [COGNITO]: native email/password SRP login; refresh goes to
 *   Cognito REFRESH_TOKEN_AUTH.
 * - [WEB]: "在用户中心登录" web-login hand-off; the refresh token is
 *   the backend's own revocable desktop session (`fldtr_…`), never
 *   a Cognito token, and refresh/revoke go to
 *   `/api/write/v1/desktop-login/{refresh,revoke}`. Presenting one
 *   kind to the other endpoint must never happen.
 */
enum class AuthKind(val wire: String) {
    COGNITO("cognito"),
    WEB("web"),
    ;

    companion object {
        fun fromWire(value: String?): AuthKind? =
            entries.firstOrNull { it.wire == value }
    }
}

/**
 * A persisted session. Deliberately has no password field: the password
 * is used for the SRP exchange in memory and never stored. Only the
 * refresh token is persisted, and only inside the platform secure
 * store (DPAPI on Windows).
 *
 * v2 adds [authKind]. A v1 record (written before web login existed)
 * decodes as [AuthKind.COGNITO] — the only kind v1 could hold. An
 * unknown version or authKind fails closed (null) instead of
 * guessing which endpoint the refresh token belongs to.
 */
class StoredSession(
    val email: String,
    val accountId: String,
    val refreshToken: String,
    val savedAtEpochMs: Long,
    val rememberMe: Boolean,
    val authKind: AuthKind = AuthKind.COGNITO,
) {
    override fun toString(): String =
        "StoredSession(email=${maskEmail(email)}, authKind=${authKind.wire}, " +
            "refreshToken=[REDACTED])"

    fun encode(): String = Json.encode(
        mapOf(
            "v" to 2L,
            "email" to email,
            "accountId" to accountId,
            "refreshToken" to refreshToken,
            "savedAtEpochMs" to savedAtEpochMs,
            "rememberMe" to rememberMe,
            "authKind" to authKind.wire,
        ),
    )

    companion object {
        fun decode(text: String): StoredSession? {
            val root = runCatching { Json.parse(text) }.getOrNull() as? Map<*, *> ?: return null
            val email = root["email"] as? String ?: return null
            val accountId = root["accountId"] as? String ?: return null
            val refresh = root["refreshToken"] as? String ?: return null
            if (email.isBlank() || accountId.isBlank() || refresh.isBlank()) return null
            val version = (root["v"] as? Number)?.toLong() ?: 1L
            val authKind = when (version) {
                // v1 predates web login; its refresh token is
                // Cognito's by construction, whatever else is in
                // the record.
                1L -> AuthKind.COGNITO
                2L -> AuthKind.fromWire(root["authKind"] as? String)
                    ?: return null
                else -> return null
            }
            return StoredSession(
                email = email,
                accountId = accountId,
                refreshToken = refresh,
                savedAtEpochMs = (root["savedAtEpochMs"] as? Number)?.toLong() ?: 0L,
                rememberMe = root["rememberMe"] as? Boolean ?: true,
                authKind = authKind,
            )
        }
    }
}

/**
 * A user-pasted subscription link, persisted only inside the
 * platform secure store (DPAPI sub-link.dpapi on Windows), never in
 * plaintext, never logged, never shown back in the UI. [active]
 * records that subscription-link mode was the last identity used,
 * so launch restores (and re-syncs) it instead of the account
 * session; account sign-in flips it off without deleting the link.
 */
class StoredSubLink(
    val url: String,
    val savedAtEpochMs: Long,
    val active: Boolean,
) {
    override fun toString(): String = "StoredSubLink(url=[REDACTED], active=$active)"

    fun encode(): String = Json.encode(
        mapOf(
            "v" to 1L,
            "url" to url,
            "savedAtEpochMs" to savedAtEpochMs,
            "active" to active,
        ),
    )

    companion object {
        fun decode(text: String): StoredSubLink? {
            val root = runCatching { Json.parse(text) }.getOrNull() as? Map<*, *> ?: return null
            val url = root["url"] as? String ?: return null
            if (url.isBlank()) return null
            return StoredSubLink(
                url = url,
                savedAtEpochMs = (root["savedAtEpochMs"] as? Number)?.toLong() ?: 0L,
                active = root["active"] as? Boolean ?: false,
            )
        }
    }
}

/**
 * Platform secure storage for the session + node preferences.
 * Implementations must fail closed: when no platform protection is
 * available they report [persistentAvailable] = false and keep data in
 * memory only — never write tokens to a plaintext file.
 */
interface SecureSessionStore {
    /** True when data survives process restart under platform protection. */
    val persistentAvailable: Boolean

    /** Plain-language description for the UI, e.g. "Windows DPAPI". */
    val protectionLabel: String

    fun loadSession(): StoredSession?
    fun saveSession(session: StoredSession)
    fun clearSession()
    fun loadNodePrefs(): NodePrefs?
    fun saveNodePrefs(prefs: NodePrefs)
    fun clearNodePrefs()

    /**
     * Subscription-link mode storage, fully independent of the
     * account session above: importing/clearing a link never touches
     * the account session or its node prefs, and account logout
     * never touches the stored link or its prefs. Defaults keep
     * older test doubles working (no link persistence).
     */
    fun loadSubLink(): StoredSubLink? = null
    fun saveSubLink(link: StoredSubLink) {}
    fun clearSubLink() {}
    fun hasStoredSubLink(): Boolean = loadSubLink() != null
    fun loadSubLinkNodePrefs(): NodePrefs? = null
    fun saveSubLinkNodePrefs(prefs: NodePrefs) {}
    fun clearSubLinkNodePrefs() {}

    /**
     * Presence, distinct from readability: a stored session that
     * cannot be read (locked / IO error) is still present and must
     * never be reported as cleared.
     */
    fun hasStoredSession(): Boolean = loadSession() != null
    fun hasStoredNodePrefs(): Boolean = loadNodePrefs() != null

    /**
     * Explicit-logout tombstone. Written before clearing so that even
     * when deletion fails (file locked), the next launch refuses to
     * restore the old account. Cleared only by a fresh successful
     * session save.
     */
    fun markLoggedOut() {}
    fun isLoggedOut(): Boolean = false
    fun clearLoggedOutMarker() {}

    /** Logout / account switch: everything account-scoped goes. */
    fun clearAll() {
        clearSession()
        clearNodePrefs()
    }
}

/** In-memory store: honest fallback where DPAPI/Keychain is unavailable. */
class MemorySecureSessionStore(
    override val protectionLabel: String = "仅本次运行（安全存储接入中）",
) : SecureSessionStore {
    override val persistentAvailable: Boolean = false
    private var session: StoredSession? = null
    private var prefs: NodePrefs? = null
    private var subLink: StoredSubLink? = null
    private var subLinkPrefs: NodePrefs? = null
    private var loggedOut: Boolean = false
    override fun loadSession(): StoredSession? = session
    override fun saveSession(session: StoredSession) {
        this.session = session
        loggedOut = false
    }
    override fun clearSession() { session = null }
    override fun loadNodePrefs(): NodePrefs? = prefs
    override fun saveNodePrefs(prefs: NodePrefs) { this.prefs = prefs }
    override fun clearNodePrefs() { prefs = null }
    override fun loadSubLink(): StoredSubLink? = subLink
    override fun saveSubLink(link: StoredSubLink) { subLink = link }
    override fun clearSubLink() { subLink = null }
    override fun hasStoredSubLink(): Boolean = subLink != null
    override fun loadSubLinkNodePrefs(): NodePrefs? = subLinkPrefs
    override fun saveSubLinkNodePrefs(prefs: NodePrefs) { subLinkPrefs = prefs }
    override fun clearSubLinkNodePrefs() { subLinkPrefs = null }
    override fun hasStoredSession(): Boolean = session != null
    override fun hasStoredNodePrefs(): Boolean = prefs != null
    override fun markLoggedOut() { loggedOut = true }
    override fun isLoggedOut(): Boolean = loggedOut
    override fun clearLoggedOutMarker() { loggedOut = false }
}

enum class PlanState {
    /** Server returned no entitlement at all. */
    NONE,
    ACTIVE,
    /** validUntil is in the past. */
    EXPIRED,
    /** Measured usage reached the traffic limit. */
    EXHAUSTED,
    /** Entitlement exists but the server status is not active. */
    DISABLED,
    NOT_YET_ACTIVE,
    UNKNOWN,
}

/**
 * Real subscription snapshot, shaped like Portal's account page:
 * entitlements joined with the /me/usage rollup by entitlementId.
 * Nullable usage means "not measured yet" — never render it as zero.
 * A traffic limit of 0 means unlimited on the server (Portal comment),
 * surfaced as [unlimited] instead of a fake quota.
 */
data class SubscriptionSnapshot(
    val planId: String?,
    val planLabel: String?,
    val state: PlanState,
    val totalBytes: Long?,
    val unlimited: Boolean,
    val usedBytes: Long?,
    val remainingBytes: Long?,
    val validFromEpochMs: Long?,
    val validUntilEpochMs: Long?,
    val usageUpdatedAtEpochMs: Long?,
    val maxDevices: Int?,
) {
    val usable: Boolean get() = state == PlanState.ACTIVE

    fun stateLabel(): String = when (state) {
        PlanState.NONE -> "暂无套餐"
        PlanState.ACTIVE -> "生效中"
        PlanState.EXPIRED -> "已到期"
        PlanState.EXHAUSTED -> "流量已用完"
        PlanState.DISABLED -> "已停用"
        PlanState.NOT_YET_ACTIVE -> "尚未生效"
        PlanState.UNKNOWN -> "状态未知"
    }

    companion object {
        val NONE = SubscriptionSnapshot(
            planId = null, planLabel = null, state = PlanState.NONE,
            totalBytes = null, unlimited = false, usedBytes = null,
            remainingBytes = null, validFromEpochMs = null,
            validUntilEpochMs = null, usageUpdatedAtEpochMs = null,
            maxDevices = null,
        )

        /** Server data could not be confirmed — never render as NONE. */
        val UNKNOWN = NONE.copy(state = PlanState.UNKNOWN)
    }
}

/**
 * Portal plan labels (user-portal-parsers planLabel). Unknown internal
 * ids are never shown raw; they fall back to a generic product name.
 */
fun planLabel(planId: String): String = when (planId) {
    "yearly" -> "年度套餐"
    "monthly_basic" -> "基础月付"
    "monthly_plus" -> "标准月付"
    "trial" -> "7 天订阅"
    "monthly" -> "月付套餐"
    else -> "订阅套餐"
}

/**
 * One real node from the account subscription artifact. Server/port and
 * credentials are deliberately not part of the display model; [id] is a
 * stable non-credential fingerprint (name/protocol/endpoint) so the
 * remembered selection survives list reordering. [id] is LOCAL ONLY:
 * it must never be sent to the backend (the lucky window report found
 * the client sending this FNV fingerprint as node_id, which the
 * backend could never match).
 *
 * [grantNodeId] is the wire node_id for POST /api/desktop/grants.
 * The server resolves a node by `server.id == node_id ||
 * server.name == node_id` inside the account's entitled set and is
 * the authority on whether connection is open (production grant
 * opened 2026-12-23). The subscription artifact carries no server
 * id today and real node names are Chinese / bracketed
 * (US-专线优化-vless, [3P] HK 1 | Hong Kong 03), so the client
 * sends an explicit stable id when the artifact provides one,
 * otherwise the artifact name verbatim; the backend node_id check
 * accepts a plain node name (1-128 chars, no control characters).
 * A name that differs from server.name (display alias) is refused
 * by the server as NODE_NOT_ENTITLED — the client never guesses,
 * mangles, or sends its local fingerprint.
 */
data class NodeItem(
    val id: String,
    val name: String,
    val protocol: String,
    val supported: Boolean,
    val info: Boolean,
    val grantNodeId: String? = null,
    /**
     * Subscription-link nodes only: a complete whitelisted proxy
     * config is held in memory (never in this display model), so
     * the node can connect through the helper's local channel
     * without a Grant. Account nodes always leave this false and
     * connect only via [grantNodeId].
     */
    val localConnectable: Boolean = false,
) {
    val selectable: Boolean get() = supported && !info
    /** Can actually be staged/used right now, either channel. */
    val usable: Boolean get() = selectable && (grantNodeId != null || localConnectable)
}

/** Backend #1157 isId shape for node_id (desktop-grant-routes). */
val GRANT_NODE_ID_SHAPE = Regex("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$")

/**
 * Resolve the wire node_id for one artifact node: explicit stable id
 * first (backend isId shape), then the verbatim artifact name when
 * it is a plain node name the backend accepts (1-128 chars, no
 * control characters). Null = not grant-addressable.
 */
fun grantNodeIdFor(explicitId: String?, name: String): String? =
    explicitId?.trim()?.takeIf { GRANT_NODE_ID_SHAPE.matches(it) }
        ?: name.takeIf {
            it.isNotBlank() && it.length <= 128 &&
                it.none { c -> c.isISOControl() }
        }

/** Account-scoped node preferences: selection memory, favourites, recents. */
data class NodePrefs(
    val accountId: String,
    val selectedNodeId: String? = null,
    val selectedNodeName: String? = null,
    val favoriteIds: List<String> = emptyList(),
    val recentIds: List<String> = emptyList(),
) {
    fun withSelection(node: NodeItem): NodePrefs = copy(
        selectedNodeId = node.id,
        selectedNodeName = node.name,
        recentIds = (listOf(node.id) + recentIds.filter { it != node.id }).take(MAX_RECENTS),
    )

    fun withFavoriteToggled(nodeId: String): NodePrefs = copy(
        favoriteIds = if (nodeId in favoriteIds) {
            favoriteIds.filter { it != nodeId }
        } else {
            (favoriteIds + nodeId).take(MAX_FAVORITES)
        },
    )

    fun encode(): String = Json.encode(
        mapOf(
            "v" to 1L,
            "accountId" to accountId,
            "selectedNodeId" to selectedNodeId,
            "selectedNodeName" to selectedNodeName,
            "favoriteIds" to favoriteIds,
            "recentIds" to recentIds,
        ),
    )

    companion object {
        const val MAX_RECENTS = 8
        const val MAX_FAVORITES = 64

        fun decode(text: String): NodePrefs? {
            val root = runCatching { Json.parse(text) }.getOrNull() as? Map<*, *> ?: return null
            val accountId = root["accountId"] as? String ?: return null
            if (accountId.isBlank()) return null
            fun strings(key: String): List<String> =
                (root[key] as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
            return NodePrefs(
                accountId = accountId,
                selectedNodeId = root["selectedNodeId"] as? String,
                selectedNodeName = root["selectedNodeName"] as? String,
                favoriteIds = strings("favoriteIds").take(MAX_FAVORITES),
                recentIds = strings("recentIds").take(MAX_RECENTS),
            )
        }
    }
}

data class NodeReconcileResult(
    val prefs: NodePrefs,
    /** The previously remembered node is gone / no longer selectable. */
    val selectionVanished: Boolean,
    val vanishedNodeName: String?,
)

/**
 * Reconcile remembered selection against a freshly synced list.
 * A vanished selection is reported (never silently kept pointing at a
 * dead node) and replaced by the preferred selectable node, vless first
 * (the established FlyLink default). Favourites/recents are pruned to
 * nodes that still exist.
 */
fun reconcileNodePrefs(prefs: NodePrefs, nodes: List<NodeItem>): NodeReconcileResult {
    val selectable = nodes.filter { it.selectable }
    val byId = selectable.associateBy { it.id }
    val kept = prefs.copy(
        favoriteIds = prefs.favoriteIds.filter { it in byId },
        recentIds = prefs.recentIds.filter { it in byId },
    )
    val remembered = prefs.selectedNodeId?.let { byId[it] }
    if (remembered != null) {
        return NodeReconcileResult(
            kept.copy(selectedNodeName = remembered.name),
            selectionVanished = false,
            vanishedNodeName = null,
        )
    }
    val vanished = prefs.selectedNodeId != null
    val fallback = selectable
        .sortedWith(
            compareBy<NodeItem> { if (it.protocol.equals("vless", ignoreCase = true)) 0 else 1 }
                .thenBy { it.name },
        )
        .firstOrNull()
    return NodeReconcileResult(
        prefs = kept.copy(
            selectedNodeId = fallback?.id,
            selectedNodeName = fallback?.name,
        ),
        selectionVanished = vanished,
        vanishedNodeName = if (vanished) prefs.selectedNodeName else null,
    )
}


/** Region carried explicitly by a node name (flag emoji, code token, or region word). */
data class NodeRegion(val code: String, val zhName: String, val enName: String)

private val NODE_REGIONS: Map<String, NodeRegion> = listOf(
    Triple("HK", "香港", "Hong Kong"), Triple("TW", "台湾", "Taiwan"),
    Triple("JP", "日本", "Japan"), Triple("SG", "新加坡", "Singapore"),
    Triple("KR", "韩国", "South Korea"), Triple("US", "美国", "United States"),
    Triple("GB", "英国", "United Kingdom"), Triple("DE", "德国", "Germany"),
    Triple("FR", "法国", "France"), Triple("NL", "荷兰", "Netherlands"),
    Triple("CA", "加拿大", "Canada"), Triple("AU", "澳大利亚", "Australia"),
    Triple("CN", "中国", "China"), Triple("IN", "印度", "India"),
    Triple("TH", "泰国", "Thailand"), Triple("VN", "越南", "Vietnam"),
    Triple("MY", "马来西亚", "Malaysia"), Triple("PH", "菲律宾", "Philippines"),
    Triple("ID", "印度尼西亚", "Indonesia"), Triple("RU", "俄罗斯", "Russia"),
    Triple("TR", "土耳其", "Turkey"), Triple("AE", "阿联酋", "UAE"),
    Triple("IT", "意大利", "Italy"), Triple("ES", "西班牙", "Spain"),
    Triple("CH", "瑞士", "Switzerland"), Triple("SE", "瑞典", "Sweden"),
    Triple("PL", "波兰", "Poland"), Triple("BR", "巴西", "Brazil"),
    Triple("MX", "墨西哥", "Mexico"), Triple("NZ", "新西兰", "New Zealand"),
    Triple("IE", "爱尔兰", "Ireland"), Triple("FI", "芬兰", "Finland"),
    Triple("NO", "挪威", "Norway"), Triple("DK", "丹麦", "Denmark"),
    Triple("AT", "奥地利", "Austria"), Triple("PT", "葡萄牙", "Portugal"),
    Triple("GR", "希腊", "Greece"), Triple("IL", "以色列", "Israel"),
    Triple("AR", "阿根廷", "Argentina"), Triple("ZA", "南非", "South Africa"),
    Triple("MO", "澳门", "Macau"),
).associate { (code, zh, en) -> code to NodeRegion(code, zh, en) }

/** Explicit region words (Chinese city/region or English region name) -> code. */
private val NODE_REGION_WORDS: List<Pair<String, String>> = listOf(
    "香港" to "HK", "Hong Kong" to "HK", "台湾" to "TW", "台北" to "TW", "Taipei" to "TW",
    "日本" to "JP", "东京" to "JP", "大阪" to "JP", "Tokyo" to "JP", "Osaka" to "JP",
    "新加坡" to "SG", "Singapore" to "SG", "韩国" to "KR", "首尔" to "KR", "Seoul" to "KR",
    "美国" to "US", "洛杉矶" to "US", "纽约" to "US", "Los Angeles" to "US",
    "英国" to "GB", "伦敦" to "GB", "London" to "GB", "德国" to "DE", "法兰克福" to "DE",
    "法国" to "FR", "巴黎" to "FR", "荷兰" to "NL", "加拿大" to "CA",
    "澳大利亚" to "AU", "澳洲" to "AU", "悉尼" to "AU", "Sydney" to "AU",
    "印度" to "IN", "泰国" to "TH", "曼谷" to "TH", "越南" to "VN",
    "马来西亚" to "MY", "菲律宾" to "PH", "印度尼西亚" to "ID", "俄罗斯" to "RU",
    "土耳其" to "TR", "阿联酋" to "AE", "迪拜" to "AE", "意大利" to "IT",
    "西班牙" to "ES", "瑞士" to "CH", "瑞典" to "SE", "波兰" to "PL",
    "巴西" to "BR", "墨西哥" to "MX", "新西兰" to "NZ", "澳门" to "MO",
)

/**
 * Region of a node from explicit metadata in its real name only:
 * a flag emoji (regional-indicator pair), a standalone uppercase
 * code token (US / HK / JP.Tokyo / [3P] HK 1), a code token inside an
 * id-shaped name (iso-hk-01), or an explicit region word. Returns
 * null when the name carries no region — never a guessed flag.
 */
fun nodeRegion(name: String): NodeRegion? {
    // Flag emoji: two regional indicators U+1F1E6..U+1F1FF.
    var i = 0
    while (i + 3 < name.length) {
        val a = name[i]; val b = name[i + 1]; val c = name[i + 2]; val d = name[i + 3]
        if (a == '\uD83C' && c == '\uD83C' &&
            b in '\uDDE6'..'\uDDFF' && d in '\uDDE6'..'\uDDFF'
        ) {
            val code = "${'A' + (b - '\uDDE6')}${'A' + (d - '\uDDE6')}"
            NODE_REGIONS[code]?.let { return it }
            return NodeRegion(code, code, code)
        }
        i++
    }
    val tokens = name.split(Regex("[^A-Za-z]+")).filter { it.isNotEmpty() }
    for (token in tokens) {
        if (token.length == 2 && token.all { it in 'A'..'Z' }) {
            NODE_REGIONS[token]?.let { return it }
        }
    }
    if (GRANT_NODE_ID_SHAPE.matches(name)) {
        for (token in tokens) {
            if (token.length == 2) NODE_REGIONS[token.uppercase()]?.let { return it }
        }
    }
    for ((word, code) in NODE_REGION_WORDS) {
        if (word in name) return NODE_REGIONS[code]
    }
    return null
}

/**
 * Display name for a node: flag emoji (which some fonts render as
 * bare "us"/"HK" letters) stripped, a leading code prefix that only
 * repeats the region dropped, and the region name prefixed when the
 * remaining name does not already say it. The stored name, id and
 * grant node_id are untouched.
 */
fun nodeDisplayName(name: String, chinese: Boolean): String {
    // Strip flag-emoji regional indicators by hand: regex engines
    // match whole code points, so a surrogate-half character class
    // would never match and the flag letters would survive.
    val stripped = StringBuilder()
    var i = 0
    while (i < name.length) {
        if (i + 1 < name.length && name[i] == '\uD83C' &&
            name[i + 1] in '\uDDE6'..'\uDDFF'
        ) {
            i += 2
        } else if (name[i] == '\uFE0F') {
            i++
        } else {
            stripped.append(name[i]); i++
        }
    }
    var cleaned = stripped.toString().trim()
        .trim('-', '·', '|', ' ', '_')
    val region = nodeRegion(name) ?: return cleaned.ifBlank { name }
    // Drop a leading "US-" / "US " / "us " prefix repeating the region.
    val prefix = Regex(
        "^" + region.code + "(?=[\\s\\-·|_])", RegexOption.IGNORE_CASE,
    )
    repeat(2) {
        if (prefix.containsMatchIn(cleaned)) {
            cleaned = cleaned.replaceFirst(prefix, "").trim('-', '·', '|', ' ', '_')
        }
    }
    if (cleaned.isBlank()) return if (chinese) region.zhName else region.enName
    val regionLabel = if (chinese) region.zhName else region.enName
    val alreadySaysRegion = region.zhName in cleaned ||
        cleaned.contains(region.enName, ignoreCase = true)
    return if (alreadySaysRegion) cleaned else "$regionLabel · $cleaned"
}

/** Search over the real list; info notices stay visible but unselectable. */
fun filterNodes(nodes: List<NodeItem>, query: String): List<NodeItem> {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return nodes
    return nodes.filter { node ->
        val region = nodeRegion(node.name)
        node.name.lowercase().contains(q) ||
            nodeDisplayName(node.name, chinese = true).lowercase().contains(q) ||
            node.protocol.lowercase().contains(q) ||
            region?.code?.lowercase() == q ||
            region?.zhName?.contains(q) == true ||
            region?.enName?.lowercase()?.contains(q) == true
    }
}

fun maskEmail(email: String): String {
    val at = email.indexOf('@')
    if (at <= 0) return "***"
    return "${email.first()}***${email.substring(at)}"
}

private val BEARER_PATTERN = Regex("(?i)Bearer\\s+[A-Za-z0-9._~+/=-]+")
private val KV_SECRET_PATTERN =
    Regex("(?i)(password|refreshToken|accessToken|token|secret|subscriptionUrl)\"?\\s*[:=]\\s*\"?[^\",\\s}]+")

/**
 * Last line of defence for logs/diagnostics: strip bearer tokens,
 * credential key-values and any exact secret the caller knows about.
 * Account code must still never log request/response bodies.
 */
fun redactForLog(text: String, knownSecrets: List<String> = emptyList()): String {
    var out = text
    for (secret in knownSecrets) {
        if (secret.length >= 4) out = out.replace(secret, "[REDACTED]")
    }
    out = BEARER_PATTERN.replace(out, "Bearer [REDACTED]")
    out = KV_SECRET_PATTERN.replace(out) { m ->
        val key = m.value.substringBefore(':').substringBefore('=')
        "$key=[REDACTED]"
    }
    return out
}

/** Human traffic size, binary units like Portal (1024-based). */
fun formatBytes(bytes: Long?): String {
    if (bytes == null) return "暂无数据"
    if (bytes < 1024) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = "B"
    for (u in units) {
        value /= 1024.0
        unit = u
        if (value < 1024.0) break
    }
    val rounded = (value * 100).toLong() / 100.0
    val text = if (rounded == rounded.toLong().toDouble()) {
        rounded.toLong().toString()
    } else {
        // Trim to at most 2 decimals without platform formatters.
        val scaled = (rounded * 100).toLong()
        val whole = scaled / 100
        val frac = (scaled % 100).toString().padStart(2, '0').trimEnd('0')
        if (frac.isEmpty()) whole.toString() else "$whole.$frac"
    }
    return "$text $unit"
}
