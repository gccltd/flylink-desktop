package com.flylink.desktop

import com.flylink.desktop.account.LocalConnectIntent
import com.flylink.desktop.grant.ConnectFailure
import com.flylink.desktop.grant.ConnectFailureCategory
import com.flylink.desktop.grant.ConnectIntent
import com.flylink.desktop.grant.DeviceChallenge
import com.flylink.desktop.grant.DeviceIdStore
import com.flylink.desktop.grant.DeviceKeyStore
import com.flylink.desktop.grant.DevicePublicKey
import com.flylink.desktop.grant.DeviceRegistration
import com.flylink.desktop.grant.GrantBackend
import com.flylink.desktop.grant.GrantDenyReason
import com.flylink.desktop.grant.GrantIssued
import com.flylink.desktop.grant.GrantRequest
import com.flylink.desktop.grant.base64Url
import com.flylink.desktop.grant.base64UrlDecode
import com.flylink.desktop.grant.configIntentHash
import com.flylink.desktop.grant.grantProofPayload
import com.flylink.desktop.grant.provisionProofPayload
import com.flylink.desktop.grant.registrationProofPayload
import com.flylink.desktop.grant.sha256Hex
import com.flylink.shared.core.ConnectionEvent
import com.flylink.shared.core.ConnectionState
import com.flylink.shared.core.transition
import com.flylink.shared.core.ipc.EngineIpc
import com.flylink.shared.core.ipc.EngineIpcClient
import com.flylink.shared.core.ipc.EngineState
import com.flylink.shared.core.ipc.IpcException
import com.flylink.shared.core.routing.SplitMode
import com.flylink.shared.core.routing.SplitRoutingException
import com.flylink.shared.core.routing.projectToMihomo
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** Immutable UI snapshot fed to [FlyLinkApp]. */
data class UiSnapshot(
    val state: ConnectionState = ConnectionState.Disconnected,
    val note: String = tr("登录并选择节点后点连接。", "Sign in, pick a node, then tap Connect."),
    val buttonLabel: String = "连接",
    val buttonEnabled: Boolean = true,
    /** Set on failure so the UI/tests can tell the three classes apart. */
    val failureCategory: ConnectFailureCategory? = null,
)

/**
 * Everything the connect chain needs beyond the helper pipe. Null in
 * previews/tests that only probe the helper; the real Windows build
 * wires the HTTP backend, the CNG device key and the live account
 * intent (see Main). [intentProvider] runs on the controller thread
 * at click time so the access token is fresh.
 */
class GrantConnectDependencies(
    val backend: GrantBackend,
    val deviceKey: DeviceKeyStore,
    val deviceIdStore: DeviceIdStore,
    val intentProvider: () -> ConnectIntent?,
    /**
     * Subscription-link mode: non-null only when the current
     * identity is an imported link. The projection is generated
     * locally for the selected node and started through the
     * helper's engine.startLocal channel (no Grant, whitelist
     * re-validated helper-side). May throw IllegalStateException
     * with a plain message when the node cannot connect.
     */
    val localIntentProvider: () -> LocalConnectIntent? = { null },
    val nowMs: () -> Long = System::currentTimeMillis,
    val idempotencyKeyFactory: () -> String = { "desktop-${UUID.randomUUID()}" },
    val clientNonceFactory: () -> String = {
        base64Url(ByteArray(32).also { SecureRandom().nextBytes(it) })
    },
)

private class AppliedGrant(
    val challenge: DeviceChallenge,
    val issued: GrantIssued,
)

/**
 * Owns the engine IPC client on a background thread and runs the full
 * BE-GRANT-01 connection chain. The state machine only advances on
 * receipts; nothing here simulates a connection:
 *
 *   click connect
 *   -> hello+status: helper unreachable = 服务未启动 (never suggests
 *      switching nodes; the node was never reached)
 *   -> already CONNECTED receipt: adopt it, button becomes 断开
 *   -> device registration (if needed) then helper provisioning:
 *      the client proves device-key possession, the helper fetches
 *      and pins grant-keys itself (no issuer/keys/paths over IPC)
 *   -> grant.challenge from the helper (UUID three IDs, validated)
 *   -> device proof + backend Grant application (refusals surface as
 *      授权被拒 with the plain reason: 到期/耗尽/设备超限/未注册/
 *      离线 fail-closed)
 *   -> config projection staged in chunks (SHA-256 checked by helper)
 *   -> engine.start(Grant): only a CONNECTED receipt shows 已连接;
 *      refusal/timeout rolls back with the class (授权被拒 vs
 *      节点故障) and wipes the local config copy
 *   disconnect -> engine.stop -> only a DISCONNECTED receipt shows
 *   未连接; the local config copy is cleared either way.
 *
 * Every connect (including after a node change) takes a fresh
 * Challenge and a fresh Grant with a fresh idempotency key; the
 * Grant text is never cached or logged.
 */
class EngineController(
    private val clientFactory: () -> EngineIpcClient = {
        EngineIpcClient({ NamedPipeTransport() }, clockMs = { System.currentTimeMillis() })
    },
    private val connectDeps: GrantConnectDependencies? = null,
    private val executor: Executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "flylink-engine-controller").apply { isDaemon = true }
    },
    private val onSnapshot: (UiSnapshot) -> Unit,
    /**
     * Best-effort start of the FlyLinkEngine Windows service, used by
     * the connect self-heal when the helper pipe is unreachable
     * (service stopped / still restarting after an upgrade). The GUI
     * is not elevated; SCM may refuse, which is fine — the retry
     * still covers a service that is merely slow to come back.
     * Injectable for tests; never throws.
     */
    private val serviceStarter: () -> Unit = { startEngineServiceBestEffort() },
    /** Backoff between helper-connect attempts; injectable for tests. */
    private val healSleepMs: (Long) -> Unit = { Thread.sleep(it) },
) {
    private var client: EngineIpcClient? = null
    private var state: ConnectionState = ConnectionState.Disconnected

    /**
     * Local copy of the staged config projection. Wiped right after
     * staging and again on disconnect/failure; retained only as a
     * zeroed reference so cleanup is explicit, never as usable bytes.
     */
    private var localConfigCopy: ByteArray? = null

    fun onButtonClick() {
        when (state) {
            ConnectionState.Connected -> disconnectEngine()
            ConnectionState.Connecting, ConnectionState.Disconnecting -> Unit
            else -> connectEngine()
        }
    }

    /** Disconnect when connected (identity switch / clear). */
    fun disconnectIfConnected() {
        if (state == ConnectionState.Connected) disconnectEngine()
    }

    /**
     * Node-page confirm ("使用此节点"): connect with the currently
     * selected node, switching when already connected. Switching is
     * disconnect (only on DISCONNECTED receipt) then a fresh connect
     * chain (new Challenge + Grant, or a fresh local projection) on
     * the same serial executor — never a second engine session over
     * the old one, and a failed disconnect does not proceed.
     */
    fun useSelectedNode() {
        when (state) {
            ConnectionState.Connected -> disconnectEngine { connectEngine() }
            ConnectionState.Connecting, ConnectionState.Disconnecting -> Unit
            else -> connectEngine()
        }
    }

    private fun connectEngine() {
        state = state.transition(ConnectionEvent.CONNECT_REQUESTED)
        emit(note = tr("正在准备连接…", "Preparing to connect…"), enabled = false)
        executor.execute {
            var stagedRef: String? = null
            var issued: GrantIssued? = null
            var local: LocalConnectIntent? = null
            try {
                val (c, helperState) = connectHelperWithHeal()
                client = c
                when (helperState) {
                    EngineState.CONNECTED -> {
                        state = state.transition(ConnectionEvent.ENGINE_CONNECTED)
                        emit(
                            note = tr("已连接。", "Connected."),
                            label = "断开",
                        )
                        return@execute
                    }
                    EngineState.BUSY -> throw ConnectFailure.nodeFailure(
                        "连接服务正被其他窗口占用，当前未连接。", "ENGINE_BUSY",
                        "The connection service is busy in another window. Not connected.",
                    )
                    else -> Unit
                }
                val deps = connectDeps
                if (deps == null) {
                    // Probe-only build (preview/tests): honest
                    // disconnected, helper answered, nothing faked.
                    state = ConnectionState.Disconnected
                    emit(
                        note = tr("当前未连接。", "Not connected."),
                    )
                    closeClient()
                    return@execute
                }
                local = try {
                    deps.localIntentProvider()
                } catch (e: IllegalStateException) {
                    throw ConnectFailure.nodeFailure(
                        e.message ?: "这个节点暂时不能连接，请换一个节点。",
                        "LOCAL_NODE_UNAVAILABLE",
                        "This node cannot connect right now. Pick another node.",
                    )
                }
                if (local != null) {
                    emit(
                        note = tr("正在连接所选节点…", "Connecting to the selected node…"),
                        enabled = false,
                    )
                    stagedRef = stageConfig(c, local.projection)
                    localConfigCopy = local.projection
                    val startResp = c.request(
                        "engine.startLocal",
                        mapOf(
                            "stagedConfigRef" to stagedRef,
                            "source" to "subscription",
                        ),
                    )
                    val reported = parseState(startResp.payload["state"] as? String)
                    if (reported != EngineState.CONNECTED) {
                        runCatching { c.stopEngine() }
                        throw ConnectFailure.nodeFailure(
                            "连接没有成功，当前未连接，请稍后再试。",
                            "START_NOT_CONNECTED",
                            "The connection did not succeed. Not connected; please try again later.",
                        )
                    }
                    state = state.transition(ConnectionEvent.ENGINE_CONNECTED)
                    emit(
                        note = tr("已连接", "Connected") +
                            (local.nodeName?.let { tr("：$it", ": $it") } ?: "") +
                            tr("。", "."),
                        label = "断开",
                    )
                    return@execute
                }
                val intent = deps.intentProvider()
                    ?: throw ConnectFailure.denied(GrantDenyReason.NOT_SIGNED_IN)
                val token = intent.accessToken?.takeIf { it.isNotBlank() }
                    ?: throw ConnectFailure.denied(GrantDenyReason.NOT_SIGNED_IN)
                // intent.nodeId is the wire node_id (artifact stable id
                // or verbatim name, NodeItem.grantNodeId) — never the
                // local selection fingerprint. A selected node without
                // a grant-addressable id fails closed here, before any
                // registration/provisioning/Grant request is made.
                val nodeId = intent.nodeId?.takeIf { it.isNotBlank() }
                    ?: throw ConnectFailure.denied(
                        if (intent.nodeName.isNullOrBlank()) {
                            GrantDenyReason.NO_NODE_SELECTED
                        } else {
                            GrantDenyReason.NODE_ID_UNAVAILABLE
                        },
                    )

                // Split mode enters the chain here: unknown modes
                // fail closed, and the user's rules must project
                // cleanly (same engine the helper validates
                // against) before any Grant is applied for.
                validateSplitIntent(intent)
                emit(note = tr("正在验证账号与套餐…", "Checking your account and plan…"), enabled = false)
                val applied = applyForGrant(c, deps, token, intent, nodeId)
                issued = applied.issued

                emit(note = tr("验证通过，正在准备连接…", "Verified. Preparing the connection…"), enabled = false)
                stagedRef = stageConfig(c, issued.configProjection)
                localConfigCopy = issued.configProjection

                emit(note = tr("正在连接所选节点…", "Connecting to the selected node…"), enabled = false)
                val startResp = c.request(
                    "engine.start",
                    mapOf(
                        "stagedConfigRef" to stagedRef,
                        "grant" to issued.grant,
                        "challenge_id" to applied.challenge.challengeId,
                        "challenge_nonce" to applied.challenge.nonce,
                    ),
                )
                val reported = parseState(startResp.payload["state"] as? String)
                if (reported != EngineState.CONNECTED) {
                    // An ok envelope without a CONNECTED receipt is
                    // not a connection. Roll back and say so.
                    runCatching { c.stopEngine() }
                    throw ConnectFailure.nodeFailure(
                        "连接没有成功，当前未连接，请稍后再试。", "START_NOT_CONNECTED",
                        "The connection did not succeed. Not connected; please try again later.",
                    )
                }
                state = state.transition(ConnectionEvent.ENGINE_CONNECTED)
                emit(
                    note = tr("已连接", "Connected") +
                        (intent.nodeName?.let { tr("：$it", ": $it") } ?: "") + tr("。", "."),
                    label = "断开",
                )
            } catch (e: ConnectFailure) {
                rollbackAfterFailure(stagedRef)
                state = state.transition(ConnectionEvent.ENGINE_FAILED, e.plainMessage)
                emit(note = e.uiNote, failureCategory = e.category)
            } catch (e: IpcException) {
                val failure = classifyIpcFailure(e)
                rollbackAfterFailure(stagedRef)
                state = state.transition(ConnectionEvent.ENGINE_FAILED, failure.plainMessage)
                emit(note = failure.uiNote, failureCategory = failure.category)
            } catch (e: Exception) {
                rollbackAfterFailure(stagedRef)
                state = state.transition(
                    ConnectionEvent.ENGINE_FAILED,
                    e.message ?: "未知错误",
                )
                emit(
                    note = tr(
                        "连接失败：${e.message ?: e.javaClass.simpleName}，当前未连接。",
                        "Connection failed: ${e.message ?: e.javaClass.simpleName}. Not connected.",
                    ),
                    failureCategory = ConnectFailureCategory.NODE_FAILURE,
                )
            } finally {
                // Grant/config never outlive the attempt in usable
                // form, connected or not: the helper holds its own
                // staged copy, ours is wiped.
                issued?.wipeConfig()
                local?.projection?.fill(0)
                if (state != ConnectionState.Connected) {
                    clearLocalConfigCopy()
                }
            }
        }
    }

    /**
     * Fail-closed split check at connect time. The mode wire name
     * must be a known split mode (legacy "default" = auto) and, when
     * the full settings ride along, they must agree with the mode
     * and project to Mihomo rules without error — e.g. an enabled
     * GeoIP rule without staged geo data stops here with a plain
     * message instead of breaking the connect halfway.
     */
    private fun validateSplitIntent(intent: ConnectIntent) {
        val mode = SplitMode.fromWire(intent.mode)
            ?: throw ConnectFailure.nodeFailure(
                "分流模式无法识别，当前未连接，请在节点页重新选择分流模式。",
                "SPLIT_MODE_UNKNOWN",
                "The split mode was not recognized. Not connected; pick a split mode on the Nodes page.",
            )
        val split = intent.splitSettings ?: return
        if (split.mode != mode) {
            throw ConnectFailure.nodeFailure(
                "分流设置不一致，当前未连接，请在节点页重新选择分流模式。",
                "SPLIT_MODE_MISMATCH",
                "Split settings do not match. Not connected; pick a split mode on the Nodes page.",
            )
        }
        try {
            projectToMihomo(split)
        } catch (e: SplitRoutingException) {
            throw ConnectFailure.nodeFailure(
                "分流规则有问题，当前未连接，请在节点页检查规则后重试。",
                "SPLIT_RULES_INVALID",
                "A split rule has a problem. Not connected; check the rules on the Nodes page and retry.",
            )
        }
    }

    /**
     * Register (if needed) -> provision helper -> Challenge -> Grant
     * application. Provisioning must precede the Challenge: an
     * unprovisioned helper refuses grant.challenge with
     * GRANT_NOT_CONFIGURED, so asking first would deadlock first
     * install. A DEVICE_NOT_REGISTERED refusal re-registers once,
     * re-provisions and retries with a brand-new Challenge and
     * idempotency key, because the first Challenge may already be
     * consumed server-side.
     */
    private fun applyForGrant(
        c: EngineIpcClient,
        deps: GrantConnectDependencies,
        token: String,
        intent: ConnectIntent,
        nodeId: String,
    ): AppliedGrant {
        val publicKey = try {
            deps.deviceKey.ensureKey()
        } catch (e: Exception) {
            throw ConnectFailure.denied(
                GrantDenyReason.UNKNOWN, "DEVICE_KEY_UNAVAILABLE",
            )
        }
        var deviceId = deps.deviceIdStore.load(publicKey.fingerprint)
        var attempt = 0
        while (true) {
            attempt++
            if (deviceId == null) {
                deviceId = registerDevice(deps, token, publicKey)
            }
            provisionHelper(c, deps, publicKey, deviceId)
            val challenge = requestChallenge(c, deps)
            val configHash = configIntentHash(nodeId, intent.mode)
            val idempotencyKey = deps.idempotencyKeyFactory()
            val issuedAtMs = deps.nowMs()
            val proof = base64Url(
                deps.deviceKey.signEs256(
                    grantProofPayload(
                        deviceId, challenge, configHash, nodeId,
                        intent.mode, idempotencyKey, issuedAtMs,
                    ),
                ),
            )
            try {
                return AppliedGrant(
                    challenge,
                    deps.backend.requestGrant(
                    token,
                    GrantRequest(
                        deviceId = deviceId,
                        challenge = challenge,
                        configHash = configHash,
                        nodeId = nodeId,
                        mode = intent.mode,
                        idempotencyKey = idempotencyKey,
                        issuedAtMs = issuedAtMs,
                        proofSignature = proof,
                    ),
                    ),
                )
            } catch (e: ConnectFailure) {
                val notRegistered = e.code in NOT_REGISTERED_CODES
                if (notRegistered && attempt == 1) {
                    deps.deviceIdStore.clear()
                    deviceId = null
                    continue
                }
                throw e
            }
        }
    }

    /**
     * Delivers the registration result to the helper: device_id +
     * device public key + proof of possession over the helper's
     * one-time provision challenge. Issuer/audience are contract
     * constants in the helper and the public key set is fetched and
     * pinned by the helper itself from the fixed grant-keys origin,
     * so nothing here can substitute trust roots or binary paths
     * (docs/BE-GRANT-PROVISIONING.md). Runs on every connect so key
     * rotation and device rebinding take effect without reinstall;
     * the helper refuses while CONNECTED.
     */
    private fun provisionHelper(
        c: EngineIpcClient,
        deps: GrantConnectDependencies,
        publicKey: DevicePublicKey,
        deviceId: String,
    ) {
        try {
            val pc = c.request("helper.provisionChallenge").payload
            val challengeId = (pc["challengeId"] as? String)
                ?.takeIf { it.isNotBlank() }
                ?: throw ConnectFailure.serviceNotStarted(
                    "PROVISION_NO_CHALLENGE",
                )
            val challengeNonce = (pc["challengeNonce"] as? String)
                ?.takeIf { it.isNotBlank() }
                ?: throw ConnectFailure.serviceNotStarted(
                    "PROVISION_NO_CHALLENGE",
                )
            val issuedAtMs = deps.nowMs()
            val proof = base64Url(
                deps.deviceKey.signEs256(
                    provisionProofPayload(
                        deviceId, publicKey.fingerprint,
                        challengeId, challengeNonce, issuedAtMs,
                    ),
                ),
            )
            val resp = c.request(
                "helper.provision",
                mapOf(
                    "deviceId" to deviceId,
                    "deviceKeyId" to publicKey.fingerprint,
                    "devicePublicKeyX" to publicKey.x,
                    "devicePublicKeyY" to publicKey.y,
                    "challengeId" to challengeId,
                    "challengeNonce" to challengeNonce,
                    "issuedAtMs" to issuedAtMs,
                    "proofSignature" to proof,
                ),
            )
            val p = resp.payload
            if (p["provisioned"] != true || p["deviceId"] != deviceId) {
                throw ConnectFailure.serviceNotStarted(
                    "PROVISION_NOT_CONFIRMED",
                )
            }
        } catch (e: IpcException) {
            throw when (e.code) {
                "PROVISION_KEYS_UNAVAILABLE" -> ConnectFailure.denied(
                    GrantDenyReason.OFFLINE, e.code,
                )
                "IPC_UNKNOWN_TYPE" -> ConnectFailure(
                    ConnectFailureCategory.SERVICE_NOT_STARTED,
                    "客户端版本过旧，请更新 FlinkVPN 后再试。",
                    "PROVISION_UNSUPPORTED_HELPER",
                    "This app version is too old. Update FlinkVPN and try again.",
                )
                else -> ConnectFailure(
                    ConnectFailureCategory.SERVICE_NOT_STARTED,
                    "连接服务还没有准备好，请稍后再试。",
                    e.code,
                    "The connection service is not ready yet. Please try again later.",
                )
            }
        }
    }

    private fun registerDevice(
        deps: GrantConnectDependencies,
        token: String,
        publicKey: DevicePublicKey,
    ): String {
        val clientNonce = deps.clientNonceFactory()
        val issuedAtMs = deps.nowMs()
        val proof = base64Url(
            deps.deviceKey.signEs256(
                registrationProofPayload(publicKey, clientNonce, issuedAtMs),
            ),
        )
        val deviceId = deps.backend.registerDevice(
            token,
            DeviceRegistration(publicKey, clientNonce, issuedAtMs, proof),
        )
        deps.deviceIdStore.save(publicKey.fingerprint, deviceId)
        return deviceId
    }

    /**
     * Asks the helper for a Challenge and validates its shape: the
     * three IDs must be present and the nonce must be 32 CSPRNG bytes
     * (the old deterministic seq nonce is rejected as a stale helper).
     */
    private fun requestChallenge(
        c: EngineIpcClient,
        deps: GrantConnectDependencies,
    ): DeviceChallenge {
        val resp = c.request("grant.challenge")
        val p = resp.payload
        val sessionId = (p["session_id"] as? String)
            ?: (p["sessionId"] as? String)
            ?: c.sessionId
            ?: throw ConnectFailure.serviceNotStarted("CHALLENGE_NO_SESSION")
        val challengeId = (p["challenge_id"] as? String)?.takeIf { it.isNotBlank() }
            ?: throw ConnectFailure.serviceNotStarted("CHALLENGE_NO_ID")
        val nonce = (p["challenge_nonce"] as? String)?.takeIf { it.isNotBlank() }
            ?: throw ConnectFailure.serviceNotStarted("CHALLENGE_NO_NONCE")
        val nonceBytes = runCatching { base64UrlDecode(nonce) }.getOrNull()
        if (nonceBytes == null || nonceBytes.size < 32) {
            throw ConnectFailure(
                ConnectFailureCategory.SERVICE_NOT_STARTED,
                "客户端版本过旧，请更新 FlinkVPN 后再试。",
                "CHALLENGE_WEAK_NONCE",
                "This app version is too old. Update FlinkVPN and try again.",
            )
        }
        // Backend isUuid-validates both IDs; a ch-/sess- style ID
        // means a stale helper build and would be refused server-side.
        if (!UUID_SHAPE.matches(sessionId) || !UUID_SHAPE.matches(challengeId)) {
            throw ConnectFailure(
                ConnectFailureCategory.SERVICE_NOT_STARTED,
                "客户端版本过旧，请更新 FlinkVPN 后再试。",
                "CHALLENGE_WEAK_ID",
                "This app version is too old. Update FlinkVPN and try again.",
            )
        }
        val expiresAtMs = (p["expires_at_ms"] as? Number)?.toLong()
            ?: throw ConnectFailure.serviceNotStarted("CHALLENGE_NO_EXPIRY")
        if (expiresAtMs <= deps.nowMs()) {
            throw ConnectFailure.serviceNotStarted("CHALLENGE_EXPIRED")
        }
        return DeviceChallenge(sessionId, challengeId, nonce, expiresAtMs)
    }

    /** Stages the projection via config.begin/chunk/commit (+SHA). */
    private fun stageConfig(c: EngineIpcClient, projection: ByteArray): String {
        if (projection.isEmpty() || projection.size > EngineIpc.MAX_CONFIG_BYTES) {
            throw ConnectFailure.nodeFailure(
                "服务器返回的连接信息不完整，当前未连接，请稍后再试。", "CONFIG_PROJECTION_SIZE",
            "The server returned incomplete connection details. Not connected; please try again later.",
            )
        }
        val begin = c.request(
            "config.begin",
            mapOf(
                "totalBytes" to projection.size.toLong(),
                "sha256" to sha256Hex(projection),
            ),
        )
        val stagingId = (begin.payload["stagingId"] as? String)
            ?: throw ConnectFailure.nodeFailure(
                "连接准备失败，当前未连接，请稍后再试。", "CONFIG_BEGIN_NO_ID",
            "Connection setup failed. Not connected; please try again later.",
            )
        try {
            var offset = 0
            var seq = 0
            while (offset < projection.size) {
                val end = minOf(offset + CHUNK_BYTES, projection.size)
                val chunk = projection.copyOfRange(offset, end)
                c.request(
                    "config.chunk",
                    mapOf(
                        "stagingId" to stagingId,
                        "seq" to seq.toLong(),
                        "data" to Base64.getEncoder().encodeToString(chunk),
                    ),
                )
                chunk.fill(0)
                offset = end
                seq++
            }
            val commit = c.request(
                "config.commit",
                mapOf("stagingId" to stagingId),
            )
            return (commit.payload["stagedConfigRef"] as? String) ?: stagingId
        } catch (e: Exception) {
            runCatching {
                c.request("config.abort", mapOf("stagingId" to stagingId))
            }
            throw e
        }
    }

    /**
     * Hello+status with self-heal. Only this phase is retried: no
     * Grant/config side effect has happened yet, so a fresh attempt
     * cannot double-submit anything. An upgrade leaves exactly the
     * failures retried here — service stopped or restarting (pipe
     * missing/busy), a stale pipe instance whose DACL rejects this
     * account, or a helper that closes the pipe while the old
     * session tears down — all of which used to surface immediately
     * as IPC_UNAUTHORIZED / "restart FlinkVPN" (Yi, v0.1.10). Between
     * attempts we ask SCM to start the service (best effort) and
     * back off; a helper that is truly broken still fails honestly
     * with its real error class after the last attempt.
     */
    private fun connectHelperWithHeal(): Pair<EngineIpcClient, EngineState> {
        var last: IpcException? = null
        for (attempt in 1..HELPER_CONNECT_ATTEMPTS) {
            val c = clientFactory()
            try {
                c.connect()
                return c to c.status()
            } catch (e: IpcException) {
                runCatching { c.disconnect() }
                if (e.code !in HEALABLE_IPC_CODES) throw e
                last = e
                if (attempt < HELPER_CONNECT_ATTEMPTS) {
                    runCatching { serviceStarter() }
                    healSleepMs(HELPER_HEAL_BACKOFF_MS * attempt)
                }
            }
        }
        throw last ?: IpcException("ENGINE_NOT_RUNNING", "引擎服务未运行")
    }

    private fun disconnectEngine(onDisconnected: (() -> Unit)? = null) {
        state = state.transition(ConnectionEvent.DISCONNECT_REQUESTED)
        emit(note = tr("正在断开…", "Disconnecting…"), enabled = false)
        executor.execute {
            try {
                val reported = client?.stopEngine()
                if (reported == EngineState.DISCONNECTED) {
                    state = state.transition(ConnectionEvent.ENGINE_DISCONNECTED)
                    emit(note = tr("已断开。选择节点后可再次连接。", "Disconnected. Pick a node to connect again."))
                    onDisconnected?.invoke()
                } else {
                    state = state.transition(
                        ConnectionEvent.ENGINE_FAILED,
                        "断开未确认",
                    )
                    emit(
                        note = tr("断开没有完成，请稍后再试或重启 FlinkVPN。", "Disconnect did not finish. Try again or restart FlinkVPN."),
                        failureCategory = ConnectFailureCategory.NODE_FAILURE,
                    )
                }
            } catch (e: Exception) {
                val failure = (e as? IpcException)?.let { classifyIpcFailure(it) }
                state = state.transition(
                    ConnectionEvent.ENGINE_FAILED,
                    failure?.plainMessage ?: (e.message ?: "未知错误"),
                )
                emit(
                    note = failure?.uiNote ?: tr("断开失败，请稍后再试。", "Disconnect failed. Please try again later."),
                    failureCategory = failure?.category
                        ?: ConnectFailureCategory.NODE_FAILURE,
                )
            } finally {
                clearLocalConfigCopy()
                closeClient()
            }
        }
    }

    /** Best-effort helper cleanup + transport close after a failure. */
    private fun rollbackAfterFailure(stagedRef: String?) {
        val c = client ?: return
        if (stagedRef != null) {
            runCatching {
                c.request("config.abort", mapOf("stagingId" to stagedRef))
            }
        }
        closeClient()
    }

    private fun clearLocalConfigCopy() {
        localConfigCopy?.fill(0)
        localConfigCopy = null
    }

    private fun closeClient() {
        runCatching { client?.disconnect() }
        client = null
    }

    private fun parseState(raw: String?): EngineState = when (raw) {
        "DISCONNECTED" -> EngineState.DISCONNECTED
        "CONNECTED" -> EngineState.CONNECTED
        "BUSY" -> EngineState.BUSY
        else -> EngineState.UNKNOWN
    }

    /**
     * IPC error -> one of the three classes. Service reachability and
     * identity/version problems are 服务未启动; Grant/Challenge
     * refusals from the helper are 授权被拒; everything after that
     * (config, engine, node) is 节点故障.
     */
    private fun classifyIpcFailure(e: IpcException): ConnectFailure = when (e.code) {
        "ENGINE_NOT_RUNNING", "IPC_TIMEOUT", "IPC_UNAUTHORIZED",
        "IPC_VERSION_UNSUPPORTED", "IPC_MESSAGE_TOO_LARGE",
        "IPC_PIPE_BUSY", "IPC_CLOSED",
        -> ConnectFailure.serviceNotStarted(e.code)
        "IPC_ACCESS_DENIED" -> ConnectFailure(
            ConnectFailureCategory.SERVICE_NOT_STARTED,
            "连接服务拒绝了当前账号，当前未连接。请重新安装 FlinkVPN 后再试。",
            e.code,
            "The connection service refused this account. Not connected; reinstall FlinkVPN and try again.",
        )
        "GRANT_INVALID", "GRANT_EXPIRED", "GRANT_REPLAYED",
        "GRANT_SIGNATURE_INVALID", "GRANT_ISSUER_MISMATCH",
        "GRANT_AUDIENCE_MISMATCH", "GRANT_UNKNOWN_KEY",
        "GRANT_CHALLENGE_MISMATCH", "GRANT_CHALLENGE_EXPIRED",
        "GRANT_CHALLENGE_REPLAY", "GRANT_DEVICE_MISMATCH",
        "GRANT_CONFIG_MISMATCH", "GRANT_REVOKED_EPOCH",
        "GRANT_NOT_CONFIGURED",
        "CHALLENGE_INVALID", "CHALLENGE_EXPIRED", "DEVICE_NOT_REGISTERED",
        -> ConnectFailure(
            ConnectFailureCategory.AUTHORIZATION_DENIED,
            "这次连接验证没有通过，请重新点连接。",
            e.code,
            "Connection verification did not pass. Tap Connect again.",
        )
        "OTHER_TUN_ACTIVE" -> ConnectFailure.nodeFailure(
            "检测到其他代理软件（如 Clash）接管了网络，请先关闭它的 TUN 模式再连接。",
            e.code,
            "Another proxy app (such as Clash) is handling your network. Turn off its TUN mode, then connect.",
        )
        "ENGINE_NOT_READY" -> ConnectFailure.nodeFailure(
            "连接服务尚未就绪，当前未连接，请稍后再试。",
            e.code,
            "The connection service is not ready yet. Not connected; please try again later.",
        )
        "CONFIG_PROJECTION_INVALID" -> ConnectFailure.nodeFailure(
            "服务器返回的连接信息不完整（节点地址未解析），当前未连接，请稍后再试或联系客服。",
            e.code,
            "The server returned incomplete connection info (node address unresolved). Not connected; try again later or contact support.",
        )
        "CONFIG_INVALID", "CONFIG_UPLOAD_INVALID", "CONFIG_DIGEST_MISMATCH",
        "LOCAL_CONFIG_INVALID",
        -> ConnectFailure.nodeFailure(
            "连接准备没有通过检查，当前未连接，请重新点连接。",
            e.code,
            "Connection setup did not pass its checks. Not connected; tap Connect again.",
        )
        "ENGINE_HEALTH_FAILED" -> ConnectFailure.nodeFailure(
            "连接引擎启动后没有响应，当前未连接，请稍后再试。",
            e.code,
            "The connection engine did not respond after starting. Not connected; please try again later.",
        )
        "ENGINE_START_FAILED" -> ConnectFailure.nodeFailure(
            "连接引擎启动失败，当前未连接，请稍后再试。",
            e.code,
            "The connection engine failed to start. Not connected; please try again later.",
        )
        "ENGINE_BINARY_MISSING", "ENGINE_BINARY_HASH_MISMATCH" -> ConnectFailure(
            ConnectFailureCategory.SERVICE_NOT_STARTED,
            "连接组件缺失或损坏，当前未连接，请重新安装 FlinkVPN 后再试。",
            e.code,
            "A connection component is missing or damaged. Not connected; reinstall FlinkVPN and try again.",
        )
        "TUN_FAILED", "TUN_MODE_UNSUPPORTED" -> ConnectFailure.nodeFailure(
            "虚拟网卡创建失败，当前未连接，请稍后再试。",
            e.code,
            "Creating the virtual network adapter failed. Not connected; please try again later.",
        )
        "NETTX_FAILED", "GATEWAY_DISCOVERY_FAILED" -> ConnectFailure.nodeFailure(
            "网络路由设置失败，当前未连接，请稍后再试。",
            e.code,
            "Setting up network routes failed. Not connected; please try again later.",
        )
        "RECOVERY_REQUIRED" -> ConnectFailure.nodeFailure(
            "上次连接残留还没有清理完，当前未连接，请稍后再试。",
            e.code,
            "Leftovers from the last connection are still being cleaned up. Not connected; please try again later.",
        )
        "KILL_SWITCH_NOT_ENABLED" -> ConnectFailure.nodeFailure(
            "断网保护还没有就绪，当前未连接，请稍后再试。",
            e.code,
            "Disconnect protection is not ready yet. Not connected; please try again later.",
        )
        "ENGINE_ALREADY_CONNECTED" -> ConnectFailure.nodeFailure(
            "已经在连接中，请稍候。",
            e.code,
            "A connection is already in progress. Please wait.",
        )
        "IPC_UNKNOWN_TYPE" -> ConnectFailure(
            ConnectFailureCategory.SERVICE_NOT_STARTED,
            "客户端版本过旧，请更新 FlinkVPN 后再试。",
            e.code,
            "This app version is too old. Update FlinkVPN and try again.",
        )
        else -> ConnectFailure.nodeFailure(
            "连接失败，当前未连接，请稍后再试。",
            e.code,
            "Connection failed. Not connected; please try again later.",
        )
    }

    private fun emit(
        note: String,
        label: String = "连接",
        enabled: Boolean = true,
        failureCategory: ConnectFailureCategory? = null,
    ) {
        onSnapshot(
            UiSnapshot(
                state = state,
                note = note,
                buttonLabel = label,
                buttonEnabled = enabled,
                failureCategory = failureCategory,
            ),
        )
    }

    private companion object {
        /** Raw bytes per chunk; base64 stays well under the 64 KiB cap. */
        const val CHUNK_BYTES = 16 * 1024
        val UUID_SHAPE = Regex(
            "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$",
        )
        /** Hello/status attempts before giving up (self-heal). */
        const val HELPER_CONNECT_ATTEMPTS = 3
        const val HELPER_HEAL_BACKOFF_MS = 1_500L

        /** IPC failures an upgrade/service-restart race can cause. */
        val HEALABLE_IPC_CODES = setOf(
            "ENGINE_NOT_RUNNING", "IPC_TIMEOUT", "IPC_UNAUTHORIZED",
            "IPC_PIPE_BUSY", "IPC_CLOSED", "IPC_ACCESS_DENIED",
        )

        val NOT_REGISTERED_CODES = setOf(
            "DEVICE_NOT_REGISTERED", "DEVICE_UNKNOWN", "DEVICE_UNREGISTERED",
        )
    }
}

/**
 * `sc.exe start FlyLinkEngine`, hidden and best-effort. A stopped
 * service after an upgrade is the common case; if SCM refuses the
 * non-elevated GUI, the connect retry still covers a slow restart.
 * Output is discarded; the pipe retry is the real verdict.
 */
private fun startEngineServiceBestEffort() {
    if (!NamedPipeTransport.isWindows()) return
    runCatching {
        val proc = ProcessBuilder("sc.exe", "start", "FlyLinkEngine")
            .redirectErrorStream(true)
            .start()
        proc.inputStream.readBytes()
        proc.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
    }
}
