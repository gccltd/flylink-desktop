package com.flylink.desktop.grant

import com.flylink.desktop.EngineController
import com.flylink.desktop.GrantConnectDependencies
import com.flylink.desktop.UiSnapshot
import com.flylink.desktop.account.LocalConnectIntent
import com.flylink.shared.core.ConnectionState
import com.flylink.shared.core.routing.SplitMode
import com.flylink.shared.core.routing.SplitSettings
import com.flylink.shared.core.ipc.EngineIpcClient
import com.flylink.shared.core.ipc.EngineTransport
import com.flylink.shared.core.ipc.Envelope
import com.flylink.shared.core.ipc.IpcError
import com.flylink.shared.core.ipc.IpcException
import com.flylink.shared.core.ipc.Json
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.Executor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * BE-GRANT-01 M2 client chaining tests: apply -> stage -> start,
 * refusal presentation, receipt-only 已连接, disconnect cleanup and
 * the three error classes. The helper and backend are fakes here;
 * the real pipe is covered by NamedPipeIntegrationTest (Windows CI).
 * Wire shapes follow contract v1.
 */
class EngineControllerGrantTest {

    // --- fakes -------------------------------------------------------

    private class FakeTransport(
        var statusState: String = "DISCONNECTED",
        var startState: String? = "CONNECTED",
        var startError: String? = null,
        var stopState: String = "DISCONNECTED",
        var helloError: String? = null,
        var helloFailuresRemaining: Int = 0,
        var weakChallenge: Boolean = false,
        var provisionError: String? = null,
    ) : EngineTransport {
        val requests = mutableListOf<Pair<String, Map<String, Any?>>>()
        val stagedChunks = mutableListOf<ByteArray>()
        var challengeCount = 0
        var closeCount = 0
        private var sessionSeq = 0

        override fun exchange(frame: String, timeoutMs: Long): String {
            val env = Envelope.decode(frame)
            @Suppress("UNCHECKED_CAST")
            val payload = env.payload
            requests += env.type to payload
            fun ok(p: Map<String, Any?>): String = Envelope(
                v = 1, id = env.id, type = env.type + ".result",
                sessionId = "sess-test", ts = 0, payload = p,
                ok = true, error = null,
            ).encode()
            fun err(code: String): String = Envelope(
                v = 1, id = env.id, type = env.type + ".result",
                sessionId = "sess-test", ts = 0, payload = emptyMap(),
                ok = false, error = IpcError(code, code.lowercase(), false),
            ).encode()
            return when (env.type) {
                "ipc.hello" -> when {
                    helloFailuresRemaining > 0 -> {
                        helloFailuresRemaining--
                        throw IpcException("IPC_CLOSED", "helper closed the pipe")
                    }
                    helloError != null -> throw IpcException(helloError!!, helloError!!)
                    else -> ok(
                        mapOf(
                            "service" to "flylink-engine",
                            "pid" to 4242L,
                            "supported" to listOf(1L),
                            "sessionId" to "sess-test",
                            "state" to statusState,
                        ),
                    )
                }
                "engine.status" -> ok(mapOf("state" to statusState))
                "helper.provisionChallenge" -> ok(
                    mapOf(
                        "challengeId" to
                            "11111111-2222-4333-8444-555555555555",
                        "challengeNonce" to
                            base64Url(ByteArray(32) { 9 }),
                        "expires_at_ms" to 1_900_000_000_000L,
                    ),
                )
                "helper.provision" -> provisionError?.let { err(it) }
                    ?: ok(
                        mapOf(
                            "provisioned" to true,
                            "deviceId" to payload["deviceId"],
                            "state" to "DISCONNECTED",
                        ),
                    )
                "helper.provisionStatus" -> ok(
                    mapOf("provisioned" to true, "state" to statusState),
                )
                "grant.challenge" -> {
                    challengeCount++
                    val nonce = if (weakChallenge) {
                        "nonce-1-$challengeCount"
                    } else {
                        base64Url(ByteArray(32) { (it + challengeCount).toByte() })
                    }
                    ok(
                        mapOf(
                            "session_id" to
                                "aaaaaaaa-1111-4222-8333-444444444444",
                            "challenge_id" to
                                "bbbbbbbb-1111-4222-8333-" +
                                challengeCount.toString().padStart(12, '0'),
                            "challenge_nonce" to nonce,
                            "expires_at_ms" to 1_900_000_000_000L,
                        ),
                    )
                }
                "config.begin" -> ok(
                    mapOf("stagingId" to "stg-1", "maxChunk" to 32768L),
                )
                "config.chunk" -> {
                    stagedChunks += Base64.getDecoder()
                        .decode(payload["data"] as String)
                    ok(mapOf("seq" to payload["seq"]))
                }
                "config.commit" -> ok(mapOf("stagedConfigRef" to "stg-1"))
                "config.abort" -> ok(emptyMap())
                "engine.start" -> startError?.let { err(it) }
                    ?: ok(mapOf("state" to (startState ?: "DISCONNECTED")))
                "engine.startLocal" -> startError?.let { err(it) }
                    ?: ok(
                        mapOf(
                            "state" to (startState ?: "DISCONNECTED"),
                            "source" to "subscription",
                        ),
                    )
                "engine.stop" -> ok(mapOf("state" to stopState))
                else -> err("IPC_UNKNOWN_TYPE")
            }
        }

        override fun close() {
            closeCount++
        }

        fun types(): List<String> = requests.map { it.first }
        fun payloadOf(type: String): Map<String, Any?> =
            requests.last { it.first == type }.second
    }

    private class FakeBackend(
        var grantResult: () -> GrantIssued = {
            GrantIssued(
                "grant-secret-text",
                "projection-bytes".toByteArray(),
                1_900_000_000_000L,
            )
        },
    ) : GrantBackend {
        var registerCount = 0
        val grantRequests = mutableListOf<GrantRequest>()
        var lastRegistration: DeviceRegistration? = null

        override fun registerDevice(
            accessToken: String,
            registration: DeviceRegistration,
        ): String {
            registerCount++
            lastRegistration = registration
            return "device-1"
        }

        override fun requestGrant(
            accessToken: String,
            request: GrantRequest,
        ): GrantIssued {
            grantRequests += request
            return grantResult()
        }
    }

    /** Real P-256 key in memory; raw JOSE signatures like CNG. */
    private class FakeDeviceKey : DeviceKeyStore {
        val keyPair: KeyPair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()

        override fun ensureKey(): DevicePublicKey {
            val pub = keyPair.public as ECPublicKey
            return DevicePublicKey(
                x = base64Url(pub.w.affineX.toFixed32()),
                y = base64Url(pub.w.affineY.toFixed32()),
                grade = KeyGrade.SOFTWARE,
                keyName = "test-key",
            )
        }

        override fun signEs256(data: ByteArray): ByteArray {
            val der = Signature.getInstance("SHA256withECDSA").apply {
                initSign(keyPair.private)
                update(data)
            }.sign()
            return derToRaw(der)
        }

        fun verify(data: ByteArray, rawSignature: ByteArray): Boolean =
            Signature.getInstance("SHA256withECDSA").apply {
                initVerify(keyPair.public)
                update(data)
            }.verify(rawToDer(rawSignature))
    }

    private class MemoryDeviceIdStore : DeviceIdStore {
        private var fingerprint: String? = null
        private var deviceId: String? = null
        override fun load(keyFingerprint: String): String? =
            if (fingerprint == keyFingerprint) deviceId else null
        override fun save(keyFingerprint: String, deviceId: String) {
            fingerprint = keyFingerprint
            this.deviceId = deviceId
        }
        override fun clear() {
            fingerprint = null
            deviceId = null
        }
    }

    private class Harness(
        val transport: FakeTransport = FakeTransport(),
        val backend: FakeBackend = FakeBackend(),
        val deviceKey: FakeDeviceKey = FakeDeviceKey(),
        intent: ConnectIntent? = ConnectIntent("token-1", "node-1", "节点 A"),
        localIntent: (() -> LocalConnectIntent?)? = null,
    ) {
        val snapshots = mutableListOf<UiSnapshot>()
        var serviceStartCount = 0
        private var idemSeq = 0
        val controller = EngineController(
            clientFactory = {
                EngineIpcClient({ transport }, clockMs = { 1_000L })
            },
            connectDeps = GrantConnectDependencies(
                backend = backend,
                deviceKey = deviceKey,
                deviceIdStore = MemoryDeviceIdStore(),
                intentProvider = { intent },
                localIntentProvider = localIntent ?: { null },
                nowMs = { 1_700_000_000_000L },
                idempotencyKeyFactory = { "idem-${++idemSeq}" },
                clientNonceFactory = { base64Url(ByteArray(32) { 7 }) },
            ),
            executor = Executor { it.run() },
            onSnapshot = { snapshots += it },
            serviceStarter = { serviceStartCount++ },
            healSleepMs = {},
        )
        val last: UiSnapshot get() = snapshots.last()
    }

    // --- happy path --------------------------------------------------

    @Test
    fun connectAppliesStagesStartsAndOnlyReceiptShowsConnected() {
        val h = Harness()
        h.controller.onButtonClick()
        assertEquals(ConnectionState.Connected, h.last.state)
        assertEquals("断开", h.last.buttonLabel)
        assertEquals(
            listOf(
                "ipc.hello", "engine.status",
                "helper.provisionChallenge", "helper.provision",
                "grant.challenge",
                "config.begin", "config.chunk", "config.commit",
                "engine.start",
            ),
            h.transport.types(),
        )
        // Config reassembled by the helper equals the projection.
        val staged = h.transport.stagedChunks
            .fold(ByteArray(0)) { acc, chunk -> acc + chunk }
        assertEquals("projection-bytes", String(staged))
        // Grant handed to the helper exactly once, with the challenge.
        val start = h.transport.payloadOf("engine.start")
        assertEquals("grant-secret-text", start["grant"])
        assertEquals("stg-1", start["stagedConfigRef"])
        assertEquals("bbbbbbbb-1111-4222-8333-000000000001", start["challenge_id"])
        // Device registered once, proof verifies over the 9 fields.
        assertEquals(1, h.backend.registerCount)
        val reg = h.backend.lastRegistration!!
        assertEquals(
            9,
            registrationProofFields(reg.publicKey, reg.clientNonce, reg.issuedAtMs).size,
        )
        assertTrue(
            h.deviceKey.verify(
                registrationProofPayload(reg.publicKey, reg.clientNonce, reg.issuedAtMs),
                base64UrlDecode(reg.proofSignature),
            ),
        )
        // Grant proof binds challenge/config/node and verifies.
        val req = h.backend.grantRequests.single()
        assertEquals("device-1", req.deviceId)
        assertEquals(configIntentHash("node-1", "default"), req.configHash)
        assertTrue(
            h.deviceKey.verify(
                grantProofPayload(
                    req.deviceId, req.challenge, req.configHash, req.nodeId,
                    req.mode, req.idempotencyKey, req.issuedAtMs,
                ),
                base64UrlDecode(req.proofSignature),
            ),
        )
        // Provisioning carried only the registration result + proof:
        // no issuer/keys/path fields, proof verifies over the
        // provision canonical payload.
        val prov = h.transport.payloadOf("helper.provision")
        assertEquals("device-1", prov["deviceId"])
        assertFalse(prov.containsKey("issuer"))
        assertFalse(prov.containsKey("keys"))
        assertFalse(prov.containsKey("path"))
        assertTrue(
            h.deviceKey.verify(
                provisionProofPayload(
                    prov["deviceId"] as String,
                    prov["deviceKeyId"] as String,
                    prov["challengeId"] as String,
                    prov["challengeNonce"] as String,
                    (prov["issuedAtMs"] as Number).toLong(),
                ),
                base64UrlDecode(prov["proofSignature"] as String),
            ),
        )
        // No snapshot before the receipt claimed Connected, and the
        // grant text never appears in any UI note.
        assertTrue(h.snapshots.dropLast(1).none { it.state == ConnectionState.Connected })
        assertTrue(h.snapshots.none { it.note.contains("grant-secret-text") })
    }

    @Test
    fun splitModeEntersGrantRequestHashAndProof() {
        val split = SplitSettings.default().copy(mode = SplitMode.GLOBAL)
        val h = Harness(
            intent = ConnectIntent(
                "token-1", "node-1", "节点 A",
                mode = split.mode.wireName, splitSettings = split,
            ),
        )
        h.controller.onButtonClick()
        assertEquals(ConnectionState.Connected, h.last.state)
        val req = h.backend.grantRequests.single()
        assertEquals("global", req.mode)
        assertEquals(configIntentHash("node-1", "global"), req.configHash)
        assertTrue(
            h.deviceKey.verify(
                grantProofPayload(
                    req.deviceId, req.challenge, req.configHash, req.nodeId,
                    req.mode, req.idempotencyKey, req.issuedAtMs,
                ),
                base64UrlDecode(req.proofSignature),
            ),
        )
    }

    @Test
    fun invalidSplitRulesFailBeforeAnyGrantApplication() {
        // GeoIP rule enabled without staged geo data: projection
        // refuses, so no registration and no Grant request happen.
        val base = SplitSettings.default().copy(mode = SplitMode.RULE)
        val split = base.copy(
            rules = base.rules.map {
                if (it.id == "geoip-cn") it.copy(enabled = true) else it
            },
        )
        val h = Harness(
            intent = ConnectIntent(
                "token-1", "node-1", "节点 A",
                mode = split.mode.wireName, splitSettings = split,
            ),
        )
        h.controller.onButtonClick()
        assertTrue(h.last.state is ConnectionState.Failed)
        assertEquals(0, h.backend.registerCount)
        assertTrue(h.backend.grantRequests.isEmpty())
        assertTrue(h.last.note.contains("分流规则"))
    }

    @Test
    fun unknownSplitModeFailsClosedBeforeBackend() {
        val h = Harness(
            intent = ConnectIntent("token-1", "node-1", "节点 A", mode = "warp"),
        )
        h.controller.onButtonClick()
        assertTrue(h.last.state is ConnectionState.Failed)
        assertEquals(0, h.backend.registerCount)
        assertTrue(h.backend.grantRequests.isEmpty())
    }

    @Test
    fun secondConnectUsesFreshChallengeGrantAndCachedDevice() {
        val h = Harness()
        h.controller.onButtonClick() // connect
        h.controller.onButtonClick() // disconnect
        assertEquals(ConnectionState.Disconnected, h.last.state)
        h.controller.onButtonClick() // connect again (e.g. new node)
        assertEquals(ConnectionState.Connected, h.last.state)
        assertEquals(2, h.transport.challengeCount)
        assertEquals(1, h.backend.registerCount) // device_id cached
        val (first, second) = h.backend.grantRequests
        assertTrue(first.challenge.challengeId != second.challenge.challengeId)
        assertTrue(first.idempotencyKey != second.idempotencyKey)
    }

    @Test
    fun disconnectWaitsReceiptAndClearsLocalConfigCopy() {
        val projection = "projection-bytes".toByteArray()
        val backend = FakeBackend { GrantIssued("g", projection, null) }
        val h = Harness(backend = backend)
        h.controller.onButtonClick()
        assertEquals(ConnectionState.Connected, h.last.state)
        // Local copy already wiped after staging; helper holds its own.
        assertTrue(projection.all { it == 0.toByte() })
        h.controller.onButtonClick()
        assertEquals(ConnectionState.Disconnected, h.last.state)
        assertEquals("engine.stop", h.transport.types().last())
        assertTrue(h.transport.closeCount > 0)
    }

    @Test
    fun disconnectWithoutReceiptIsFailureNotDisconnected() {
        val h = Harness(transport = FakeTransport(stopState = "CONNECTED"))
        h.controller.onButtonClick()
        h.controller.onButtonClick()
        assertTrue(h.last.state is ConnectionState.Failed)
        assertEquals(ConnectFailureCategory.NODE_FAILURE, h.last.failureCategory)
    }

    // --- receipt-only connected --------------------------------------

    @Test
    fun startOkWithoutConnectedReceiptRollsBack() {
        val h = Harness(transport = FakeTransport(startState = "DISCONNECTED"))
        h.controller.onButtonClick()
        assertTrue(h.last.state is ConnectionState.Failed)
        assertEquals(ConnectFailureCategory.NODE_FAILURE, h.last.failureCategory)
        assertTrue("engine.stop" in h.transport.types()) // rollback attempted
        assertTrue(h.snapshots.none { it.state == ConnectionState.Connected })
    }

    @Test
    fun engineNotReadyIsNodeFailureAndConfigWiped() {
        val projection = "projection-bytes".toByteArray()
        val backend = FakeBackend { GrantIssued("g", projection, null) }
        val h = Harness(
            transport = FakeTransport(startError = "ENGINE_NOT_READY"),
            backend = backend,
        )
        h.controller.onButtonClick()
        assertTrue(h.last.state is ConnectionState.Failed)
        assertEquals(ConnectFailureCategory.NODE_FAILURE, h.last.failureCategory)
        assertTrue(h.last.note.contains("尚未就绪"))
        assertTrue(projection.all { it == 0.toByte() })
        assertTrue("config.abort" in h.transport.types())
    }

    @Test
    fun helperGrantRefusalIsAuthorizationDenied() {
        val h = Harness(transport = FakeTransport(startError = "GRANT_INVALID"))
        h.controller.onButtonClick()
        assertEquals(
            ConnectFailureCategory.AUTHORIZATION_DENIED, h.last.failureCategory,
        )
    }

    // --- service not started -----------------------------------------

    @Test
    fun serviceNotRunningNeverSuggestsSwitchingNode() {
        val h = Harness(
            transport = FakeTransport(helloError = "ENGINE_NOT_RUNNING"),
        )
        h.controller.onButtonClick()
        assertTrue(h.last.state is ConnectionState.Failed)
        assertEquals(
            ConnectFailureCategory.SERVICE_NOT_STARTED, h.last.failureCategory,
        )
        assertTrue(h.last.note.contains("连接服务"))
        assertFalse(h.last.note.contains("换"))
        assertEquals(0, h.backend.grantRequests.size)
    }

    @Test
    fun transientHelperFailureSelfHealsWithoutUserRestart() {
        // Upgrade race: helper closes the pipe twice (old session
        // tearing down / service restarting), third attempt answers.
        // Connect must recover on its own, asking SCM to start the
        // service between attempts, with no Grant side effect lost.
        val h = Harness(
            transport = FakeTransport(helloFailuresRemaining = 2),
        )
        h.controller.onButtonClick()
        assertEquals(ConnectionState.Connected, h.last.state)
        assertEquals(2, h.serviceStartCount)
        assertEquals(
            3, h.transport.types().count { it == "ipc.hello" },
        )
    }

    @Test
    fun weakChallengeNonceRejectedBeforeBackend() {
        val h = Harness(transport = FakeTransport(weakChallenge = true))
        h.controller.onButtonClick()
        assertEquals(
            ConnectFailureCategory.SERVICE_NOT_STARTED, h.last.failureCategory,
        )
        assertEquals(0, h.backend.grantRequests.size)
        // Registration+provisioning precede the challenge (an
        // unprovisioned helper refuses challenges), so the device
        // was registered once before the weak challenge was seen.
        assertEquals(1, h.backend.registerCount)
    }

    @Test
    fun provisionFailureStopsBeforeChallengeAndGrant() {
        val h = Harness(
            transport = FakeTransport(
                provisionError = "PROVISION_KEYS_UNAVAILABLE",
            ),
        )
        h.controller.onButtonClick()
        assertTrue(h.last.state is ConnectionState.Failed)
        assertEquals(
            ConnectFailureCategory.AUTHORIZATION_DENIED,
            h.last.failureCategory,
        )
        assertTrue(h.last.note.contains("连不上服务器"))
        assertFalse("grant.challenge" in h.transport.types())
        assertEquals(0, h.backend.grantRequests.size)
    }

    // --- authorization refusals --------------------------------------

    private fun refusal(reason: GrantDenyReason, code: String): Harness {
        val backend = FakeBackend { throw ConnectFailure.denied(reason, code) }
        return Harness(backend = backend).also { it.controller.onButtonClick() }
    }

    @Test
    fun expiredRefusalPresentedPlainly() {
        val h = refusal(GrantDenyReason.EXPIRED, "ENTITLEMENT_EXPIRED")
        assertEquals(
            ConnectFailureCategory.AUTHORIZATION_DENIED, h.last.failureCategory,
        )
        assertTrue(h.last.note.contains("到期"))
        assertFalse("config.begin" in h.transport.types())
    }

    @Test
    fun exhaustedRefusalPresentedPlainly() {
        val h = refusal(GrantDenyReason.EXHAUSTED, "TRAFFIC_EXHAUSTED")
        assertTrue(h.last.note.contains("流量已用完"))
        assertFalse("engine.start" in h.transport.types())
    }

    @Test
    fun deviceLimitRefusalGuidesUnbind() {
        val h = refusal(GrantDenyReason.DEVICE_LIMIT, "DEVICE_LIMIT_EXCEEDED")
        assertTrue(h.last.note.contains("解绑"))
    }

    @Test
    fun offlineRefusalIsFailClosed() {
        val h = refusal(GrantDenyReason.OFFLINE, "GRANT_SERVICE_UNREACHABLE")
        assertTrue(h.last.note.contains("连不上服务器"))
        assertTrue(h.snapshots.none { it.state == ConnectionState.Connected })
    }

    @Test
    fun notSignedInAndNoNodeAreAuthorizationClass() {
        val signedOut = Harness(intent = ConnectIntent(null, "node-1", "A"))
        signedOut.controller.onButtonClick()
        assertEquals(
            ConnectFailureCategory.AUTHORIZATION_DENIED,
            signedOut.last.failureCategory,
        )
        assertTrue(signedOut.last.note.contains("先登录"))

        val noNode = Harness(intent = ConnectIntent("token-1", null, null))
        noNode.controller.onButtonClick()
        assertTrue(noNode.last.note.contains("选择一个节点"))
        assertEquals(0, noNode.backend.grantRequests.size)
    }

    @Test
    fun deviceNotRegisteredReregistersWithFreshChallenge() {
        var calls = 0
        val backend = FakeBackend {
            calls++
            if (calls == 1) {
                throw ConnectFailure.denied(
                    GrantDenyReason.DEVICE_NOT_REGISTERED, "DEVICE_NOT_REGISTERED",
                )
            }
            GrantIssued("g2", "projection-bytes".toByteArray(), null)
        }
        val h = Harness(backend = backend)
        h.controller.onButtonClick()
        assertEquals(ConnectionState.Connected, h.last.state)
        assertEquals(2, h.transport.challengeCount) // fresh challenge
        assertEquals(2, h.backend.registerCount) // initial + re-register
        val (first, second) = h.backend.grantRequests
        assertTrue(first.idempotencyKey != second.idempotencyKey)
    }

    // --- backend wire parsing / error mapping ------------------------

    @Test
    fun grantIssuedParsingAcceptsSnakeAndCamelCase() {
        val projection = Base64.getEncoder()
            .encodeToString("cfg".toByteArray())
        val snake = parseGrantIssued(
            Json.encode(
                mapOf(
                    "grant" to "g",
                    "config_projection" to projection,
                    "expires_at_ms" to 123L,
                ),
            ),
        )
        assertEquals("cfg", String(snake.configProjection))
        assertEquals(123L, snake.expiresAtMs)
        val camel = parseGrantIssued(
            Json.encode(
                mapOf("grant" to "g", "configProjection" to projection),
            ),
        )
        assertEquals("cfg", String(camel.configProjection))
    }

    @Test
    fun backendErrorCodesMapToPlainReasons() {
        fun reason(status: Int, code: String): String =
            mapGrantError(
                status,
                Json.encode(mapOf("error" to mapOf("code" to code))),
            ).plainMessage
        assertTrue(reason(403, "ENTITLEMENT_EXPIRED").contains("到期"))
        assertTrue(reason(403, "TRAFFIC_EXHAUSTED").contains("流量"))
        assertTrue(reason(409, "DEVICE_LIMIT_EXCEEDED").contains("解绑"))
        assertTrue(reason(401, "WHATEVER").contains("重新登录"))
        assertTrue(reason(503, "WHATEVER").contains("连不上服务器"))
        assertEquals(
            "SOME_NEW_CODE",
            mapGrantError(
                400,
                Json.encode(mapOf("code" to "SOME_NEW_CODE")),
            ).code,
        )
    }

    @Test
    fun grantAndIntentToStringRedactSecrets() {
        val issued = GrantIssued("super-secret", byteArrayOf(1, 2), null)
        assertFalse(issued.toString().contains("super-secret"))
        val intent = ConnectIntent("token-secret", "n", "A")
        assertFalse(intent.toString().contains("token-secret"))
    }

    // --- subscription-link local channel ---------------------------

    @Test
    fun localConnectStagesAndStartsWithoutGrant() {
        val projection = "local-projection".toByteArray()
        val h = Harness(
            localIntent = { LocalConnectIntent("香港 01", projection) },
        )
        h.controller.onButtonClick()
        assertEquals(ConnectionState.Connected, h.last.state)
        assertEquals(
            listOf(
                "ipc.hello", "engine.status",
                "config.begin", "config.chunk", "config.commit",
                "engine.startLocal",
            ),
            h.transport.types(),
        )
        val start = h.transport.payloadOf("engine.startLocal")
        assertEquals("subscription", start["source"])
        assertFalse(start.containsKey("grant"))
        assertEquals(0, h.backend.registerCount)
        assertTrue(h.backend.grantRequests.isEmpty())
        // Local projection copy wiped after staging.
        assertTrue(projection.all { it == 0.toByte() })
    }

    @Test
    fun localConnectNonConnectedReceiptRollsBack() {
        val h = Harness(
            transport = FakeTransport(startState = "DISCONNECTED"),
            localIntent = {
                LocalConnectIntent("香港 01", "local-projection".toByteArray())
            },
        )
        h.controller.onButtonClick()
        assertTrue(h.last.state is ConnectionState.Failed)
        assertTrue(h.transport.types().contains("engine.stop"))
    }

    @Test
    fun helperEngineCategoriesShowPlainCauseAndCode() {
        // v0.1.12: helper engine categories must not collapse into
        // the generic "连接失败，请稍后再试" — the note carries the
        // plain cause plus the error code (node page shows it too).
        val cases = listOf(
            "ENGINE_HEALTH_FAILED" to "启动后没有响应",
            "ENGINE_START_FAILED" to "引擎启动失败",
            "ENGINE_BINARY_MISSING" to "连接组件缺失或损坏",
            "ENGINE_BINARY_HASH_MISMATCH" to "连接组件缺失或损坏",
            "TUN_FAILED" to "虚拟网卡创建失败",
            "TUN_MODE_UNSUPPORTED" to "虚拟网卡创建失败",
            "NETTX_FAILED" to "网络路由设置失败",
            "GATEWAY_DISCOVERY_FAILED" to "网络路由设置失败",
            "RECOVERY_REQUIRED" to "上次连接残留",
            "KILL_SWITCH_NOT_ENABLED" to "断网保护还没有就绪",
            "ENGINE_ALREADY_CONNECTED" to "已经在连接中",
            "CONFIG_PROJECTION_INVALID" to "节点地址未解析",
        )
        for ((code, plain) in cases) {
            val h = Harness(transport = FakeTransport(startError = code))
            h.controller.onButtonClick()
            assertTrue(h.last.state is ConnectionState.Failed, code)
            assertTrue(h.last.note.contains(plain), "$code note: ${h.last.note}")
            assertTrue(h.last.note.contains(code), "$code note: ${h.last.note}")
            assertFalse(
                h.last.note.contains("连接失败，当前未连接，请稍后再试"),
                "$code fell back to generic: ${h.last.note}",
            )
        }
    }

    @Test
    fun localConnectHelperRefusalIsNodeFailure() {
        val h = Harness(
            transport = FakeTransport(startError = "LOCAL_CONFIG_INVALID"),
            localIntent = {
                LocalConnectIntent("香港 01", "local-projection".toByteArray())
            },
        )
        h.controller.onButtonClick()
        assertTrue(h.last.state is ConnectionState.Failed)
        assertEquals(
            ConnectFailureCategory.NODE_FAILURE,
            h.last.failureCategory,
        )
    }
}

// --- EC signature format helpers (DER <-> raw JOSE) --------------------

private fun BigInteger.toFixed32(): ByteArray {
    val raw = toByteArray()
    return when {
        raw.size == 32 -> raw
        raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
        else -> ByteArray(32 - raw.size) + raw
    }
}

private fun derToRaw(der: ByteArray): ByteArray {
    var offset = 2 // SEQUENCE tag + length (short form for P-256)
    fun readInt(): ByteArray {
        check(der[offset].toInt() == 0x02)
        val len = der[offset + 1].toInt()
        val value = der.copyOfRange(offset + 2, offset + 2 + len)
        offset += 2 + len
        return BigInteger(1, value).toFixed32()
    }
    return readInt() + readInt()
}

private fun rawToDer(raw: ByteArray): ByteArray {
    fun encodeInt(bytes: ByteArray): ByteArray {
        var value = bytes.dropWhile { it == 0.toByte() }.toByteArray()
        if (value.isEmpty()) value = byteArrayOf(0)
        if (value[0].toInt() and 0x80 != 0) value = byteArrayOf(0) + value
        return byteArrayOf(0x02, value.size.toByte()) + value
    }
    val body = encodeInt(raw.copyOfRange(0, 32)) +
        encodeInt(raw.copyOfRange(32, 64))
    return byteArrayOf(0x30, body.size.toByte()) + body
}
