package com.flylink.desktop.account

import com.flylink.shared.core.account.DesktopBackendConfig
import com.flylink.shared.core.ipc.Json
import java.math.BigInteger
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

enum class AccountErrorKind {
    NETWORK, LOGIN_FAILED, RATE_LIMITED, SESSION_EXPIRED,
    PROTOCOL, UNAVAILABLE, EMAIL_NOT_CONFIRMED, TOTP_FAILED,
}

/** UI-safe failure: message is plain language, never carries secrets. */
class AccountException(
    val kind: AccountErrorKind,
    message: String,
) : Exception(message) {
    companion object {
        fun network() = AccountException(
            AccountErrorKind.NETWORK, "网络连接失败，请检查网络后重试。",
        )
        fun sessionExpired() = AccountException(
            AccountErrorKind.SESSION_EXPIRED, "登录已过期，请重新登录。",
        )
        fun protocol() = AccountException(
            AccountErrorKind.PROTOCOL, "服务器返回了无法识别的数据，请稍后重试。",
        )
        fun unavailable() = AccountException(
            AccountErrorKind.UNAVAILABLE, "服务暂时不可用，请稍后重试。",
        )
    }
}

/** Tokens are memory-only except the refresh token in the secure store. */
class AuthTokens(
    val accessToken: String,
    val refreshToken: String?,
    val expiresInSeconds: Long,
) {
    override fun toString(): String = "AuthTokens([REDACTED])"
}

sealed interface AuthOutcome {
    class Authenticated(val tokens: AuthTokens) : AuthOutcome
    class TotpRequired(val cognitoSession: String, val username: String) : AuthOutcome {
        override fun toString(): String = "TotpRequired([REDACTED])"
    }
}

interface AuthGateway {
    fun login(email: String, password: String): AuthOutcome
    fun totp(cognitoSession: String, username: String, code: String): AuthTokens
    fun refresh(refreshToken: String): AuthTokens

    // Account-security surface (Cognito client APIs, same as
    // Portal's portal-cognito-auth.ts). Defaults fail honestly:
    // isolated mode has no Cognito pool, so these stay unavailable
    // there instead of pretending to work.
    fun securityInfo(accessToken: String): SecurityInfo =
        throw AccountException(
            AccountErrorKind.UNAVAILABLE,
            "当前模式不支持账户安全设置。",
        )

    fun changePassword(
        accessToken: String,
        currentPassword: String,
        newPassword: String,
    ): Unit = throw AccountException(
        AccountErrorKind.UNAVAILABLE, "当前模式不支持修改密码。",
    )

    /** Returns the TOTP secret once, for enrollment display only. */
    fun associateTotp(accessToken: String): String =
        throw AccountException(
            AccountErrorKind.UNAVAILABLE, "当前模式不支持二次验证设置。",
        )

    fun verifyTotp(accessToken: String, code: String): Unit =
        throw AccountException(
            AccountErrorKind.UNAVAILABLE, "当前模式不支持二次验证设置。",
        )

    fun disableTotp(accessToken: String): Unit =
        throw AccountException(
            AccountErrorKind.UNAVAILABLE, "当前模式不支持二次验证设置。",
        )
}

/** Cognito GetUser facts; null fields mean "server did not say". */
data class SecurityInfo(
    val emailVerified: Boolean?,
    val mfaEnabled: Boolean?,
)

/**
 * Cognito SRP-6a maths (3072-bit group), ported from the Android client
 * (CognitoAuth.kt), which mirrors amazon-cognito-identity-js used by
 * the web Portal. The password never leaves this process in plaintext
 * on the main client; the bootstrap first login is the production
 * hash-import migration step and its tokens are discarded.
 */
internal object CognitoSrp {
    private val nHex = listOf(
        "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD1",
        "29024E088A67CC74020BBEA63B139B22514A08798E3404DD",
        "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245",
        "E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED",
        "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3D",
        "C2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F",
        "83655D23DCA3AD961C62F356208552BB9ED529077096966D",
        "670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B",
        "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9",
        "DE2BCBF6955817183995497CEA956AE515D2261898FA0510",
        "15728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64",
        "ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7",
        "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6B",
        "F12FFA06D98A0864D87602733EC86A64521F2B18177B200C",
        "BBE117577A615D6C770988C0BAD946E208E24FA074E5AB31",
        "43DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF",
    ).joinToString("")
    val bigN: BigInteger = BigInteger(nHex, 16)
    private val g: BigInteger = BigInteger.valueOf(2)
    private val k: BigInteger = BigInteger(hexHash("00" + nHex + "02"), 16)

    fun padHex(value: BigInteger): String = padHex(value.toString(16))
    fun padHex(hex: String): String {
        var result = hex.lowercase()
        if (result.length % 2 == 1) result = "0$result"
        else if (result.isNotEmpty() && result[0] in "89abcdef") result = "00$result"
        return result
    }

    fun hexToBytes(hex: String): ByteArray {
        val clean = if (hex.length % 2 == 1) "0$hex" else hex
        return ByteArray(clean.length / 2) {
            clean.substring(it * 2, it * 2 + 2).toInt(16).toByte()
        }
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    fun hexHash(hex: String): String = sha256Hex(hexToBytes(hex))

    private fun hmac(key: ByteArray, message: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256")
            .apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(message)

    /** HKDF-SHA256, 16-byte output, info "Caldera Derived Key". */
    fun hkdf(ikm: ByteArray, salt: ByteArray): ByteArray {
        val prk = hmac(salt, ikm)
        return hmac(
            prk,
            "Caldera Derived Key".toByteArray(Charsets.UTF_8) + byteArrayOf(1),
        ).copyOf(16)
    }

    class ClientKey(val smallA: BigInteger, val largeA: BigInteger)

    fun clientKey(random: SecureRandom = SecureRandom()): ClientKey {
        val bytes = ByteArray(128).also(random::nextBytes)
        val smallA = BigInteger(1, bytes).mod(bigN)
        bytes.fill(0)
        require(smallA.signum() > 0)
        val largeA = g.modPow(smallA, bigN)
        require(largeA.mod(bigN).signum() != 0)
        return ClientKey(smallA, largeA)
    }

    fun signature(
        poolName: String,
        userIdForSrp: String,
        password: String,
        key: ClientKey,
        serverBHex: String,
        saltHex: String,
        secretBlockBase64: String,
        timestamp: String,
    ): String {
        val serverB = BigInteger(serverBHex, 16)
        val u = BigInteger(hexHash(padHex(key.largeA) + padHex(serverB)), 16)
        require(u.signum() != 0)
        val usernamePasswordHash =
            sha256Hex("$poolName$userIdForSrp:$password".toByteArray(Charsets.UTF_8))
        val x = BigInteger(hexHash(padHex(saltHex) + usernamePasswordHash), 16)
        val s = serverB.subtract(k.multiply(g.modPow(x, bigN)))
            .modPow(key.smallA.add(u.multiply(x)), bigN)
        val derived = hkdf(hexToBytes(padHex(s)), hexToBytes(padHex(u)))
        val secretBlock = Base64.getDecoder().decode(secretBlockBase64)
        val message = poolName.toByteArray(Charsets.UTF_8) +
            userIdForSrp.toByteArray(Charsets.UTF_8) +
            secretBlock + timestamp.toByteArray(Charsets.UTF_8)
        return Base64.getEncoder().encodeToString(hmac(derived, message))
    }

    private val timestampFormat =
        DateTimeFormatter.ofPattern("EEE MMM d HH:mm:ss 'UTC' yyyy", Locale.US)
            .withZone(ZoneOffset.UTC)

    fun timestamp(now: Instant): String = timestampFormat.format(now)
}

class HttpsCognitoAuthGateway(
    private val now: () -> Instant = Instant::now,
    private val http: HttpClient = defaultHttpClient(),
    private val config: DesktopBackendConfig =
        DesktopBackendConfig.production(),
) : AuthGateway {

    override fun login(email: String, password: String): AuthOutcome {
        bootstrapFirstLogin(email, password)
        val key = CognitoSrp.clientKey()
        val initiate = call(
            "InitiateAuth",
            mapOf(
                "AuthFlow" to "USER_SRP_AUTH",
                "ClientId" to config.cognitoMainClientId,
                "AuthParameters" to mapOf(
                    "USERNAME" to email,
                    "SRP_A" to key.largeA.toString(16),
                ),
            ),
        )
        if (initiate["ChallengeName"] != "PASSWORD_VERIFIER") {
            throw loginFailure(initiate)
        }
        val params = initiate["ChallengeParameters"] as? Map<*, *>
            ?: throw AccountException.protocol()
        val userId = params["USER_ID_FOR_SRP"] as? String
            ?: throw AccountException.protocol()
        val secretBlock = params["SECRET_BLOCK"] as? String
            ?: throw AccountException.protocol()
        val timestamp = CognitoSrp.timestamp(now())
        val signature = try {
            CognitoSrp.signature(
                config.cognitoPoolName, userId, password, key,
                params["SRP_B"] as? String ?: throw AccountException.protocol(),
                params["SALT"] as? String ?: throw AccountException.protocol(),
                secretBlock, timestamp,
            )
        } catch (e: AccountException) {
            throw e
        } catch (_: Exception) {
            throw AccountException.protocol()
        }
        val response = call(
            "RespondToAuthChallenge",
            mapOf(
                "ChallengeName" to "PASSWORD_VERIFIER",
                "ClientId" to config.cognitoMainClientId,
                "ChallengeResponses" to mapOf(
                    "USERNAME" to userId,
                    "PASSWORD_CLAIM_SECRET_BLOCK" to secretBlock,
                    "PASSWORD_CLAIM_SIGNATURE" to signature,
                    "TIMESTAMP" to timestamp,
                ),
            ),
        )
        return outcome(response, email)
    }

    override fun totp(cognitoSession: String, username: String, code: String): AuthTokens {
        val response = call(
            "RespondToAuthChallenge",
            mapOf(
                "ChallengeName" to "SOFTWARE_TOKEN_MFA",
                "ClientId" to config.cognitoMainClientId,
                "Session" to cognitoSession,
                "ChallengeResponses" to mapOf(
                    "USERNAME" to username,
                    "SOFTWARE_TOKEN_MFA_CODE" to code,
                ),
            ),
        )
        return when (val result = outcome(response, username)) {
            is AuthOutcome.Authenticated -> result.tokens
            is AuthOutcome.TotpRequired -> throw AccountException(
                AccountErrorKind.TOTP_FAILED, "动态验证码不正确，请核对后重试。",
            )
        }
    }

    override fun refresh(refreshToken: String): AuthTokens {
        val response = call(
            "InitiateAuth",
            mapOf(
                "AuthFlow" to "REFRESH_TOKEN_AUTH",
                "ClientId" to config.cognitoMainClientId,
                "AuthParameters" to mapOf("REFRESH_TOKEN" to refreshToken),
            ),
            sessionContext = true,
        )
        val tokens = tokens(response)
        return AuthTokens(
            tokens.accessToken,
            tokens.refreshToken ?: refreshToken,
            tokens.expiresInSeconds,
        )
    }


    override fun securityInfo(accessToken: String): SecurityInfo {
        val payload = call("GetUser", mapOf("AccessToken" to accessToken))
        val attributes = payload["UserAttributes"] as? List<*>
        val emailVerified = attributes
            ?.mapNotNull { it as? Map<*, *> }
            ?.firstOrNull { it["Name"] == "email_verified" }
            ?.get("Value") as? String
        val settings = payload["UserMFASettingList"] as? List<*>
        return SecurityInfo(
            emailVerified = when (emailVerified) {
                "true" -> true
                "false" -> false
                else -> null
            },
            mfaEnabled = settings?.contains("SOFTWARE_TOKEN_MFA"),
        )
    }

    override fun changePassword(
        accessToken: String,
        currentPassword: String,
        newPassword: String,
    ) {
        try {
            call(
                "ChangePassword",
                mapOf(
                    "AccessToken" to accessToken,
                    "PreviousPassword" to currentPassword,
                    "ProposedPassword" to newPassword,
                ),
            )
        } catch (e: AccountException) {
            throw when (e.kind) {
                AccountErrorKind.LOGIN_FAILED -> AccountException(
                    AccountErrorKind.LOGIN_FAILED,
                    "当前密码不正确，或新密码不符合要求，请核对后重试。",
                )
                else -> e
            }
        }
    }

    override fun associateTotp(accessToken: String): String {
        val payload = call(
            "AssociateSoftwareToken", mapOf("AccessToken" to accessToken),
        )
        val secret = payload["SecretCode"] as? String
        if (secret.isNullOrBlank()) throw AccountException.protocol()
        return secret
    }

    override fun verifyTotp(accessToken: String, code: String) {
        val payload = try {
            call(
                "VerifySoftwareToken",
                mapOf("AccessToken" to accessToken, "UserCode" to code),
            )
        } catch (e: AccountException) {
            throw when (e.kind) {
                AccountErrorKind.LOGIN_FAILED -> AccountException(
                    AccountErrorKind.TOTP_FAILED,
                    "动态验证码不正确或已过期，请重试。",
                )
                else -> e
            }
        }
        if (payload["Status"] != "SUCCESS") {
            throw AccountException(
                AccountErrorKind.TOTP_FAILED,
                "动态验证码不正确或已过期，请重试。",
            )
        }
        call(
            "SetUserMFAPreference",
            mapOf(
                "AccessToken" to accessToken,
                "SoftwareTokenMfaSettings" to mapOf(
                    "Enabled" to true, "PreferredMfa" to true,
                ),
            ),
        )
    }

    override fun disableTotp(accessToken: String) {
        call(
            "SetUserMFAPreference",
            mapOf(
                "AccessToken" to accessToken,
                "SoftwareTokenMfaSettings" to mapOf(
                    "Enabled" to false, "PreferredMfa" to false,
                ),
            ),
        )
    }

    /**
     * First login for hash-imported users; tokens discarded by design.
     * Mirrors the web Portal: any bootstrap failure falls through to
     * SRP, which is authoritative (and re-issues an MFA challenge on
     * the main client where it can be answered).
     */
    private fun bootstrapFirstLogin(email: String, password: String) {
        // Isolated pools have no hash-import bootstrap client unless
        // one was explicitly configured; skip instead of mixing pools.
        val bootstrapClientId = config.cognitoBootstrapClientId ?: return
        try {
            call(
                "InitiateAuth",
                mapOf(
                    "AuthFlow" to "USER_PASSWORD_AUTH",
                    "ClientId" to bootstrapClientId,
                    "AuthParameters" to mapOf(
                        "USERNAME" to email,
                        "PASSWORD" to password,
                    ),
                ),
            )
        } catch (_: AccountException) {
            // SRP below decides; see class doc.
        }
    }

    private fun outcome(response: Map<*, *>, username: String): AuthOutcome {
        if (response.containsKey("AuthenticationResult")) {
            return AuthOutcome.Authenticated(tokens(response))
        }
        if (response["ChallengeName"] == "SOFTWARE_TOKEN_MFA") {
            val session = response["Session"] as? String
            if (!session.isNullOrBlank()) {
                return AuthOutcome.TotpRequired(session, username)
            }
        }
        throw loginFailure(response)
    }

    private fun tokens(response: Map<*, *>): AuthTokens {
        val result = response["AuthenticationResult"] as? Map<*, *>
            ?: throw loginFailure(response)
        val access = result["AccessToken"] as? String
        val expires = (result["ExpiresIn"] as? Number)?.toLong() ?: 0
        if (access.isNullOrBlank() || expires <= 0) throw AccountException.protocol()
        val refresh = (result["RefreshToken"] as? String)?.takeIf { it.isNotBlank() }
        return AuthTokens(access, refresh, expires)
    }

    private fun loginFailure(response: Map<*, *>, sessionContext: Boolean = false): AccountException {
        val type = response["__type"] as? String ?: ""
        return when {
            "TooManyRequests" in type || "LimitExceeded" in type ||
                "TooManyFailedAttempts" in type -> AccountException(
                AccountErrorKind.RATE_LIMITED, "操作太频繁，请稍后再试。",
            )
            "UserNotConfirmed" in type -> AccountException(
                AccountErrorKind.EMAIL_NOT_CONFIRMED,
                "邮箱尚未验证，请先在用户中心完成注册验证。",
            )
            "CodeMismatch" in type || "ExpiredCode" in type -> AccountException(
                AccountErrorKind.TOTP_FAILED, "动态验证码不正确或已过期，请重试。",
            )
            sessionContext && ("NotAuthorized" in type || "UserNotFound" in type) ->
                AccountException.sessionExpired()
            else -> AccountException(
                AccountErrorKind.LOGIN_FAILED, "邮箱或密码不正确，请核对后重试。",
            )
        }
    }

    private fun call(
        action: String,
        body: Map<String, Any?>,
        sessionContext: Boolean = false,
    ): Map<*, *> {
        val request = HttpRequest.newBuilder()
            .uri(URI.create(config.cognitoEndpoint))
            .timeout(Duration.ofSeconds(20))
            .header("Content-Type", "application/x-amz-json-1.1")
            .header("X-Amz-Target", "AWSCognitoIdentityProviderService.$action")
            .header("Cache-Control", "no-store")
            .POST(HttpRequest.BodyPublishers.ofString(Json.encode(body)))
            .build()
        val response = try {
            http.send(request, HttpResponse.BodyHandlers.ofString())
        } catch (_: Exception) {
            throw AccountException.network()
        }
        if (response.body().length > 65_536) throw AccountException.protocol()
        val parsed = runCatching { Json.parse(response.body()) }.getOrNull()
            as? Map<*, *> ?: emptyMap<String, Any?>()
        if (response.statusCode() !in 200..299) {
            throw loginFailure(parsed, sessionContext)
        }
        return parsed
    }

    companion object {
        fun defaultHttpClient(): HttpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()
    }
}
