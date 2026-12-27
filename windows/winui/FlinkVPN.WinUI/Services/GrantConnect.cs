using System.Net;
using System.Net.Http.Headers;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace FlinkVPN.WinUI.Services;

/// <summary>Connect chains ported from EngineController.kt +
/// GrantBackend.kt + CngDeviceKey.kt. Account mode: register ->
/// provision -> challenge -> grant -> config staging ->
/// engine.start (same device key name and proof payloads; Grant
/// never cached/logged). Subscription-link mode: locally generated
/// single-node projection (SubLinkLocal) staged the same way and
/// started through engine.startLocal, no Grant involved.</summary>
public static class GrantConnect
{
    private const string GrantOrigin = "https://agent-control.flinkvpn.com";
    private const string KeyName = "FlyLink-DeviceKey-v1";
    private static readonly SemaphoreSlim Gate = new(1, 1);

    private static string Tr(string zh, string en) => SettingsStore.Tr(zh, en);

    private sealed record DeviceKey(string Grade, string X, string Y, string Fingerprint);

    public static async Task<string> ConnectAsync(CancellationToken ct = default)
    {
        await Gate.WaitAsync(ct);
        try { return await ConnectLockedAsync(ct); }
        finally { Gate.Release(); }
    }

    private static async Task<string> ConnectLockedAsync(CancellationToken ct)
    {
        // Cold start: queue behind session restore+sync instead
        // of racing it with a half-restored identity (the GUI is
        // clickable before restore settles).
        await AccountSync.WaitForRestoreGateAsync(ct);
        var state = AppState.Current;
        var ipc = MainWindow.Ipc;
        if (!ipc.IsConnected)
        {
            var hello = await ipc.EnsureConnectedAsync(ct);
            if (hello.EngineState == "CONNECTED")
            {
                state.ObserveEngineState("CONNECTED");
                return "CONNECTED";
            }
            if (hello.EngineState == "BUSY") throw new InvalidOperationException(Tr("连接服务忙，请稍后再试。(ENGINE_BUSY)", "The connection service is busy. Please try again later (ENGINE_BUSY)."));
        }
        else if (await ipc.StatusAsync(ct) == "CONNECTED")
        {
            state.ObserveEngineState("CONNECTED");
            return "CONNECTED";
        }

        // Yi 2026-12-23 first-connect: no saved node -> probe
        // availability and pick the fastest; any connect
        // failure switches to the next candidate, up to 3
        // switches, instead of leaving the user disconnected.
        var candidates = await CandidatesAsync(ct);
        if (candidates.Count == 0)
            return await ConnectOnceAsync(ipc, ct);
        var originalSelected = state.SelectedNodeId;
        Exception? last = null;
        for (var i = 0; i < candidates.Count; i++)
        {
            state.SelectedNodeId = candidates[i].Id;
            try { return await ConnectOnceAsync(ipc, ct); }
            catch (Exception ex) when (i < candidates.Count - 1
                && IsSwitchable(ex))
            {
                last = ex;
                try { await ipc.StopEngineAsync(ct); } catch { }
                state.ObserveEngineState("DISCONNECTED");
            }
            catch
            {
                state.SelectedNodeId = originalSelected;
                throw;
            }
        }
        state.SelectedNodeId = originalSelected;
        throw last ?? new InvalidOperationException(Tr("连接失败，请重试。", "Connection failed. Please try again."));
    }

    private static bool IsSwitchable(Exception ex)
    {
        // Account-level refusals are not node problems: trying
        // the next candidate repeats the same refusal (and, for
        // entitlement errors, used to burn through every
        // candidate before telling the user).
        if (ex is GrantHttpException grant)
            return grant.Code is not (
                "ENTITLEMENT_EXPIRED" or "SUBSCRIPTION_EXPIRED" or
                "PLAN_EXPIRED" or "GRANT_ENTITLEMENT_EXPIRED" or
                "TRAFFIC_EXHAUSTED" or "QUOTA_EXHAUSTED" or
                "ENTITLEMENT_EXHAUSTED" or "GRANT_TRAFFIC_EXHAUSTED" or
                "NODE_NOT_ENTITLED" or "ACCOUNT_DISABLED" or
                "ACCOUNT_SUSPENDED" or "DEVICE_LIMIT_EXCEEDED" or
                "DEVICE_LIMIT" or "MAX_DEVICES_EXCEEDED" or
                "unauthorized" or "desktop_login_invalid");
        // Identity switched mid-connect: switching candidates
        // would connect the new identity to a node chosen for
        // the old one. Fail and let the user tap again.
        if (AccountSync.IsStaleGeneration(ex)) return false;
        var m = ex.Message;
        return !(m.Contains("NOT_SIGNED_IN") || m.Contains("登录已过期")
            || m.Contains("sign-in has expired")
            || m.Contains("SESSION_RESTORING")
            || m.Contains("SPLIT_MODE")
            || m.Contains("KILL_SWITCH") || m.Contains("OTHER_TUN")
            || m.Contains("ENGINE_BINARY") || m.Contains("NO_NODE")
            || m.Contains("LOCAL_NODE_VANISHED"));
    }

    /// <summary>Codes where one fresh challenge + grant attempt
    /// is the right retry (challenge claimed/expired, grant
    /// replay window passed, config projection transiently
    /// unavailable).</summary>
    internal static bool IsFreshRetryCode(string code) => code is
        "CHALLENGE_REPLAY" or "CHALLENGE_EXPIRED" or
        "GRANT_EXPIRED" or "IDEMPOTENCY_CONFLICT" or
        "GRANT_CONFIG_UNAVAILABLE";

    /// <summary>Codes where local plan/node state may simply be
    /// stale: sync once, then retry the same node once.</summary>
    internal static bool IsSyncRetryCode(string code) => code is
        "ENTITLEMENT_EXPIRED" or "SUBSCRIPTION_EXPIRED" or
        "PLAN_EXPIRED" or "GRANT_ENTITLEMENT_EXPIRED" or
        "TRAFFIC_EXHAUSTED" or "QUOTA_EXHAUSTED" or
        "ENTITLEMENT_EXHAUSTED" or "GRANT_TRAFFIC_EXHAUSTED" or
        "NODE_NOT_ENTITLED";

    private static int LatencyMs(AppState.NodeItem n) =>
        int.TryParse(n.Latency.Replace("ms", "").Trim(), out var ms)
            ? ms : int.MaxValue;

    private static async Task<List<AppState.NodeItem>> CandidatesAsync(
        CancellationToken ct)
    {
        var state = AppState.Current;
        var nodes = state.Nodes.Where(n => !n.Info).ToList();
        if (nodes.Count <= 1) return nodes;
        var selected = nodes.FirstOrDefault(
            n => n.Id == state.SelectedNodeId);
        if (selected == null)
        {
            // First connect: check availability, fastest first.
            MainWindow.ShowProgressToast(Tr("正在检查可用节点…", "Checking available nodes…"));
            try { await LatencyProbe.ProbeAllAsync(nodes, null, ct); }
            catch { /* fall through with whatever measured */ }
            return nodes.OrderBy(LatencyMs).Take(4).ToList();
        }
        return new[] { selected }
            .Concat(nodes.Where(n => n != selected)
                .OrderBy(LatencyMs).Take(3)).ToList();
    }

    private static async Task<string> ConnectOnceAsync(
        EngineIpcClient ipc, CancellationToken ct)
    {
        var state = AppState.Current;
        // Subscription-link identity connects locally; it has no
        // access token and must never fall into the Grant chain.
        if (state.AuthKind == "sublink")
            return await ConnectLocalLockedAsync(ipc, ct);

        if (string.IsNullOrEmpty(state.AccessToken) &&
            string.IsNullOrEmpty(state.RefreshToken))
            throw new InvalidOperationException(Tr("还不能连接：请先登录。(NOT_SIGNED_IN)", "Can't connect yet: please sign in first (NOT_SIGNED_IN)."));
        // The access token lives only in memory and dies in
        // minutes (web 15min); account sync refreshes it, the
        // connect chain used to present it dead and surface
        // "登录已过期 (unauthorized)" (Yi 2026-12-26). Refresh
        // first when expired/near expiry; only a dead refresh
        // credential asks for a fresh sign-in.
        if (!await AccountSync.EnsureAccessTokenFreshAsync(ct) ||
            string.IsNullOrEmpty(state.AccessToken))
            throw new InvalidOperationException(
                Tr("还不能连接：登录已过期，请重新登录。(unauthorized)", "Can't connect yet: your sign-in has expired. Please sign in again (unauthorized)."));
        // Stale plan/node state syncs before granting, so a plan
        // bought/renewed elsewhere (or a cold start) does not
        // meet a stale ENTITLEMENT/NODE refusal. A sync network
        // failure does not block connecting with known nodes.
        if (AccountSync.SyncIsStale)
        {
            try { await AccountSync.SyncAsync(ct); }
            catch (Exception ex) when (
                state.Nodes.Any(n => !n.Info) &&
                !AccountSync.IsStaleGeneration(ex) &&
                !ex.Message.Contains("登录已过期") &&
                !ex.Message.Contains("sign-in has expired"))
            {
                DiagLog.Write("connect.presync", "SYNC_FAILED_CONTINUE");
            }
        }
        var node = state.Nodes.FirstOrDefault(n => n.Id == state.SelectedNodeId)
            ?? state.Nodes.FirstOrDefault(n => !n.Info);
        if (node == null || node.Info)
            throw new InvalidOperationException(Tr("还不能连接：没有可用的节点。(NO_NODE_SELECTED)", "Can't connect yet: no node is available (NO_NODE_SELECTED)."));
        var nodeId = string.IsNullOrEmpty(node.GrantNodeId) ? node.Id : node.GrantNodeId;
        if (string.IsNullOrEmpty(nodeId))
            throw new InvalidOperationException(Tr("还不能连接：节点缺少授权标识。(NODE_ID_UNAVAILABLE)", "Can't connect yet: this node has no authorization ID (NODE_ID_UNAVAILABLE)."));
        var mode = SettingsStore.Current.Mode;
        if (mode is not ("auto" or "global" or "rule"))
            throw new InvalidOperationException(Tr("连接失败：分流模式不识别。(SPLIT_MODE_UNKNOWN)", "Connection failed: unrecognized split-routing mode (SPLIT_MODE_UNKNOWN)."));
        // Fail-closed split check before the Grant chain (Compose
        // validateSplitIntent): edited rules must project cleanly,
        // e.g. an enabled GeoIP rule without staged geo data stops
        // here with a plain message. The backend builds the account
        // projection from the mode; rules themselves stay local,
        // same contract as Compose.
        SplitRules.ValidateForConnect(mode,
            SettingsStore.Current.EffectiveRules,
            SettingsStore.Current.FallbackAction);

        var key = EnsureKey();
        var deviceId = LoadDeviceId(key.Fingerprint);
        // One retry each, never a loop: re-register an unknown
        // device, and refresh-and-retry once on 401 (token died
        // between the freshness check and the grant call, or
        // the server revoked it early). A second 401, or a dead
        // refresh credential, surfaces the existing
        // "登录已过期" message.
        var deviceRetried = false;
        var authRetried = false;
        var freshRetried = false;
        var syncRetried = false;
        while (true)
        {
            try
            {
                deviceId ??= await RegisterAsync(state.AccessToken, key, ct);
                await ProvisionAsync(ipc, deviceId, key, ct);
                var challenge = await ChallengeAsync(ipc, ct);
                var issued = await RequestGrantAsync(state.AccessToken, deviceId,
                    challenge, nodeId, mode, ct);
                var stagedRef = await StageConfigAsync(ipc, issued.Projection, ct);
                try
                {
                    var resp = await ipc.RequestAsync("engine.start", new()
                    {
                        ["stagedConfigRef"] = stagedRef,
                        ["grant"] = issued.Grant,
                        ["challenge_id"] = challenge.ChallengeId,
                        ["challenge_nonce"] = challenge.Nonce,
                    }, ct);
                    var st = resp.GetProperty("payload").TryGetProperty("state", out var v)
                        ? v.GetString() ?? "" : "";
                    if (st != "CONNECTED")
                    {
                        try { await ipc.StopEngineAsync(ct); } catch { }
                        throw new InvalidOperationException(Tr("连接失败：引擎未确认连接。(START_NOT_CONNECTED)", "Connection failed: the engine did not confirm the connection (START_NOT_CONNECTED)."));
                    }
                    state.SelectedNodeId = node.Id;
                    state.SelectedNodeName = node.Name;
                    if (SettingsStore.Current.SelectedNodeName != node.Name)
                    {
                        SettingsStore.Current.SelectedNodeName = node.Name;
                        SettingsStore.Save();
                    }
                    state.SelectedProtocol = node.Protocol.ToLowerInvariant();
                    state.ObserveEngineState("CONNECTED");
                    return "CONNECTED";
                }
                finally { CryptographicOperations.ZeroMemory(issued.Projection); }
            }
            catch (GrantHttpException ex) when (!deviceRetried &&
                ex.Code is "DEVICE_NOT_REGISTERED" or "DEVICE_UNKNOWN" or "DEVICE_UNREGISTERED")
            {
                deviceRetried = true;
                ClearDeviceId();
                deviceId = null;
            }
            catch (GrantHttpException ex) when (!authRetried &&
                ex.Status == 401 && IsAuthCode(ex.Code))
            {
                authRetried = true;
                if (!await AccountSync.TryRefreshAccessTokenAsync(ct))
                    throw;
            }
            catch (GrantHttpException ex) when (!freshRetried &&
                IsFreshRetryCode(ex.Code))
            {
                // Challenge/grant expired or already claimed:
                // one retry with a fresh challenge (the loop
                // re-challenges and mints a new idempotency key).
                freshRetried = true;
                DiagLog.Write("connect.grant", ex.Code);
            }
            catch (GrantHttpException ex) when (!syncRetried &&
                IsSyncRetryCode(ex.Code))
            {
                // Plan/node refusal may be stale local state:
                // sync once and retry the same node once instead
                // of switching candidates or giving up.
                syncRetried = true;
                DiagLog.Write("connect.grant", ex.Code);
                try { await AccountSync.SyncAsync(ct); }
                catch (Exception syncEx) when (
                    AccountSync.IsStaleGeneration(syncEx))
                {
                    // Identity changed during the sync: surface
                    // that, not the old identity's entitlement
                    // refusal.
                    throw;
                }
                catch { throw ex; }
                var refreshed = state.Nodes.FirstOrDefault(
                    n => n.Id == node.Id);
                if (refreshed == null || refreshed.Info)
                    throw ex;
                node = refreshed;
                nodeId = string.IsNullOrEmpty(node.GrantNodeId)
                    ? node.Id : node.GrantNodeId;
            }
        }
    }

    /// <summary>
    /// Subscription-link connect (Compose localIntentProvider +
    /// engine.startLocal): build the single-node projection for the
    /// selected node with the current split mode / kill-switch
    /// setting, stage it in chunks like the Grant path, and start
    /// it on the local channel. Only a CONNECTED receipt shows
    /// connected; anything else rolls back via engine.stop. The
    /// projection copy is wiped either way.
    /// </summary>
    private static async Task<string> ConnectLocalLockedAsync(
        EngineIpcClient ipc, CancellationToken ct)
    {
        var state = AppState.Current;
        AppState.NodeItem? node;
        if (!string.IsNullOrEmpty(state.SelectedNodeId))
        {
            node = state.Nodes.FirstOrDefault(
                n => n.Id == state.SelectedNodeId);
            if (node == null)
                throw new InvalidOperationException(
                    Tr("所选节点已失效，请同步订阅后重新选择。(LOCAL_NODE_VANISHED)", "The selected node is no longer available. Sync your subscription and choose again (LOCAL_NODE_VANISHED)."));
        }
        else
        {
            node = state.Nodes.FirstOrDefault(n => !n.Info);
        }
        if (node == null)
            throw new InvalidOperationException(
                Tr("还不能连接：请先选择一个节点，再点连接。(NO_NODE_SELECTED)", "Can't connect yet: choose a node first, then tap Connect (NO_NODE_SELECTED)."));
        if (node.Info)
            throw new InvalidOperationException(
                Tr("这个节点暂时不能连接，请同步订阅后重试或换一个节点。(LOCAL_NODE_UNAVAILABLE)", "This node can't connect right now. Sync your subscription and try again, or choose another node (LOCAL_NODE_UNAVAILABLE)."));

        var intent = await SubLinkLocal.BuildIntentAsync(
            node.Id, node.Name,
            SettingsStore.Current.Mode,
            SettingsStore.Current.KillSwitch, ct);
        try
        {
            var stagedRef = await StageConfigAsync(ipc, intent.Projection, ct);
            var reported = await ipc.StartLocalAsync(stagedRef, ct);
            if (reported != "CONNECTED")
            {
                try { await ipc.StopEngineAsync(ct); } catch { }
                state.ObserveEngineState("DISCONNECTED");
                throw new InvalidOperationException(
                    Tr("连接没有成功，当前未连接，请稍后再试。(START_NOT_CONNECTED)", "The connection did not succeed and you are not connected. Please try again later (START_NOT_CONNECTED)."));
            }
            state.SelectedNodeId = node.Id;
            state.SelectedNodeName = node.Name;
            if (SettingsStore.Current.SelectedNodeName != node.Name)
            {
                SettingsStore.Current.SelectedNodeName = node.Name;
                SettingsStore.Save();
            }
            state.SelectedProtocol = node.Protocol.ToLowerInvariant();
            state.ObserveEngineState("CONNECTED");
            return "CONNECTED";
        }
        catch (IpcException ex)
        {
            // Helper refusal categories surface as a plain cause
            // plus the code; the helper message itself is never
            // echoed (it must not carry config content to the UI).
            state.ObserveEngineState("FAILED");
            throw MapLocalIpc(ex);
        }
        finally
        {
            intent.Wipe();
        }
    }

    private static InvalidOperationException MapLocalIpc(IpcException ex)
    {
        var plain = ex.Code switch
        {
            "LOCAL_CONFIG_INVALID" or "CONFIG_INVALID" or
            "CONFIG_UPLOAD_INVALID" or "CONFIG_DIGEST_MISMATCH" =>
                Tr("连接准备没有通过检查，当前未连接，请重新点连接。",
                    "Connection setup did not pass its checks and you are not connected. Please tap Connect again."),
            "CONFIG_PROJECTION_INVALID" =>
                Tr("节点连接信息不完整（节点地址未解析），当前未连接，请同步订阅后重试。",
                    "This node's connection details are incomplete (its address could not be resolved) and you are not connected. Sync your subscription and try again."),
            "ENGINE_NOT_CONFIGURED" or "ENGINE_NOT_READY" =>
                Tr("连接服务尚未就绪，当前未连接，请稍后再试。",
                    "The connection service is not ready yet and you are not connected. Please try again later."),
            "KILL_SWITCH_NOT_ENABLED" =>
                Tr("断网保护还没有就绪，当前未连接，请稍后再试。",
                    "Kill switch protection is not ready yet and you are not connected. Please try again later."),
            "OTHER_TUN_ACTIVE" =>
                Tr("检测到其他代理软件（如 Clash）接管了网络，请先关闭它的 TUN 模式再连接。",
                    "Another proxy app (such as Clash) has taken over the network. Turn off its TUN mode, then connect."),
            "ENGINE_HEALTH_FAILED" =>
                Tr("连接引擎启动后没有响应，当前未连接，请稍后再试。",
                    "The connection engine stopped responding after starting and you are not connected. Please try again later."),
            "ENGINE_START_FAILED" =>
                Tr("连接引擎启动失败，当前未连接，请稍后再试。",
                    "The connection engine failed to start and you are not connected. Please try again later."),
            "ENGINE_BINARY_MISSING" or "ENGINE_BINARY_HASH_MISMATCH" =>
                Tr("连接组件缺失或损坏，当前未连接，请重新安装 FlinkVPN 后再试。",
                    "A connection component is missing or damaged and you are not connected. Reinstall FlinkVPN and try again."),
            "TUN_FAILED" or "TUN_MODE_UNSUPPORTED" =>
                Tr("虚拟网卡创建失败，当前未连接，请稍后再试。",
                    "The virtual network adapter could not be created and you are not connected. Please try again later."),
            "NETTX_FAILED" or "GATEWAY_DISCOVERY_FAILED" =>
                Tr("网络路由设置失败，当前未连接，请稍后再试。",
                    "Network routing could not be set up and you are not connected. Please try again later."),
            "RECOVERY_REQUIRED" =>
                Tr("上次连接残留还没有清理完，当前未连接，请稍后再试。",
                    "Cleanup from the previous connection is not finished and you are not connected. Please try again later."),
            "ENGINE_ALREADY_CONNECTED" =>
                Tr("已经在连接中，请稍候。",
                    "Already connecting. Please wait."),
            "IPC_UNKNOWN_TYPE" or "IPC_VERSION_UNSUPPORTED" =>
                Tr("客户端版本过旧，请更新 FlinkVPN 后再试。",
                    "This app version is too old. Update FlinkVPN and try again."),
            "IPC_TIMEOUT" or "IPC_CLOSED" or "IPC_UNAUTHORIZED" or
            "IPC_MESSAGE_TOO_LARGE" or "ENGINE_NOT_RUNNING" =>
                Tr("连接服务还没有准备好，当前未连接，请稍后再试。",
                    "The connection service is not ready yet and you are not connected. Please try again later."),
            _ => Tr("连接失败，当前未连接，请稍后再试。",
                    "Connection failed and you are not connected. Please try again later."),
        };
        return new InvalidOperationException(
            Tr($"{plain}({ex.Code})", $"{plain} ({ex.Code})"));
    }

    // ---- device key (CNG, shared with the Compose shell) ----
    private static DeviceKey EnsureKey()
    {
        var providers = new[]
        {
            (CngProvider.MicrosoftPlatformCryptoProvider, "tpm"),
            (CngProvider.MicrosoftSoftwareKeyStorageProvider, "software"),
        };
        foreach (var (provider, grade) in providers)
        {
            try
            {
                if (CngKey.Exists(KeyName, provider))
                    return Export(CngKey.Open(KeyName, provider), grade);
            }
            catch { /* try next provider */ }
        }
        foreach (var (provider, grade) in providers)
        {
            try
            {
                var key = CngKey.Create(new CngAlgorithm("ECDSA_P256"), KeyName,
                    new CngKeyCreationParameters
                    {
                        Provider = provider,
                        ExportPolicy = CngExportPolicies.None,
                    });
                return Export(key, grade);
            }
            catch { /* TPM unavailable: fall through to software */ }
        }
        throw new InvalidOperationException(Tr("连接失败：设备密钥不可用。(DEVICE_KEY_UNAVAILABLE)", "Connection failed: the device key is unavailable (DEVICE_KEY_UNAVAILABLE)."));
    }

    private static DeviceKey Export(CngKey key, string grade)
    {
        using (key)
        {
            var blob = key.Export(CngKeyBlobFormat.EccPublicBlob);
            if (blob.Length < 72 || BitConverter.ToInt32(blob, 4) != 32)
                throw new InvalidOperationException(Tr("设备密钥格式异常。", "The device key format is invalid."));
            var x = Base64Url(blob[8..40]);
            var y = Base64Url(blob[40..72]);
            return new DeviceKey(grade, x, y, Sha256Hex(Encoding.UTF8.GetBytes($"{x}.{y}")));
        }
    }

    private static string Sign(string payload)
    {
        foreach (var provider in new[]
        {
            CngProvider.MicrosoftPlatformCryptoProvider,
            CngProvider.MicrosoftSoftwareKeyStorageProvider,
        })
        {
            try
            {
                if (!CngKey.Exists(KeyName, provider)) continue;
                using var key = CngKey.Open(KeyName, provider);
                using var ecdsa = new ECDsaCng(key);
                var sig = ecdsa.SignData(Encoding.UTF8.GetBytes(payload),
                    HashAlgorithmName.SHA256,
                    DSASignatureFormat.IeeeP1363FixedFieldConcatenation);
                if (sig.Length != 64) throw new InvalidOperationException(Tr("签名长度异常。", "The signature length is invalid."));
                return Base64Url(sig);
            }
            catch (InvalidOperationException) { throw; }
            catch { /* try next provider */ }
        }
        throw new InvalidOperationException(Tr("连接失败：设备密钥不可用。(DEVICE_KEY_UNAVAILABLE)", "Connection failed: the device key is unavailable (DEVICE_KEY_UNAVAILABLE)."));
    }

    private static string Proof(params (string, string)[] fields) =>
        Sign(string.Join("\n", fields.Select(f => $"{f.Item1}={f.Item2}")));

    // ---- HTTP ----
    private sealed class GrantHttpException(string code, string message,
        int status = 0) : Exception(message)
    {
        public string Code { get; } = code;
        public int Status { get; } = status;
    }

    private static readonly HttpClient HttpProxy = new(new SocketsHttpHandler
    { AllowAutoRedirect = false, ConnectTimeout = TimeSpan.FromSeconds(10) });
    private static readonly HttpClient HttpDirect = new(new SocketsHttpHandler
    { AllowAutoRedirect = false, ConnectTimeout = TimeSpan.FromSeconds(10), UseProxy = false });

    private static async Task<JsonElement> PostAsync(string path, string token,
        object body, string? idempotency, CancellationToken ct)
    {
        async Task<HttpResponseMessage> Send(HttpClient client,
            TimeSpan budget)
        {
            using var req = new HttpRequestMessage(HttpMethod.Post, GrantOrigin + path);
            req.Headers.Accept.Add(new MediaTypeWithQualityHeaderValue("application/json"));
            req.Headers.CacheControl = new CacheControlHeaderValue { NoStore = true };
            req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
            if (idempotency != null) req.Headers.Add("Idempotency-Key", idempotency);
            req.Content = new StringContent(JsonSerializer.Serialize(body),
                Encoding.UTF8, "application/json");
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeout.CancelAfter(budget);
            return await client.SendAsync(req, timeout.Token);
        }
        // Proxy leg capped at 3s (was a 20s hang behind a dead
        // proxy), then direct. Resubmission rules mirror
        // AccountSync: with an idempotency key the exact replay
        // is safe (backend returns the same grant); without one
        // (device register) only a provably-undelivered proxy
        // failure may fall back.
        HttpResponseMessage resp;
        try { resp = await Send(HttpProxy, TimeSpan.FromSeconds(3)); }
        catch (OperationCanceledException)
            when (ct.IsCancellationRequested) { throw; }
        catch (Exception ex)
        {
            if (idempotency == null &&
                !NetPolicy.ProvablyNotDelivered(ex))
                throw new GrantHttpException(
                    "GRANT_SERVICE_UNREACHABLE",
                    NetPolicy.Describe(
                        NetPolicy.Classify(ex, viaProxy: true)));
            try { resp = await Send(HttpDirect, TimeSpan.FromSeconds(20)); }
            catch (OperationCanceledException)
                when (ct.IsCancellationRequested) { throw; }
            catch (Exception directEx)
            {
                DiagLog.Write("connect.grant.http",
                    NetPolicy.Classify(directEx, false).ToString());
                throw new GrantHttpException(
                    "GRANT_SERVICE_UNREACHABLE",
                    NetPolicy.Describe(
                        NetPolicy.Classify(directEx, viaProxy: false)));
            }
        }
        using (resp)
        {
            var text = await resp.Content.ReadAsStringAsync(ct);
            if (text.Length > 2_097_152)
                throw new GrantHttpException("GRANT_RESPONSE_TOO_LARGE", Tr("授权服务响应异常。", "The authorization service returned an invalid response."));
            JsonElement root;
            try { root = JsonDocument.Parse(text).RootElement.Clone(); }
            catch { throw new GrantHttpException("GRANT_BAD_RESPONSE", Tr("授权服务响应异常。", "The authorization service returned an invalid response.")); }
            if (!resp.IsSuccessStatusCode)
            {
                var code = GetString(root, "error", "code") ?? GetString(root, "code")
                    ?? $"HTTP_{(int)resp.StatusCode}";
                DiagLog.Write("connect.grant", code);
                throw new GrantHttpException(code,
                    MapError((int)resp.StatusCode, code),
                    (int)resp.StatusCode);
            }
            return root;
        }
    }

    /// <summary>Auth codes that mean the access token itself was
    /// rejected (refresh-and-retry applies). A 401 carrying any
    /// other code is mapped by that code, not as 登录已过期.</summary>
    internal static bool IsAuthCode(string code) => code is
        "unauthorized" or "desktop_login_invalid" or
        "TOKEN_EXPIRED" or "SESSION_EXPIRED" or "HTTP_401";

    /// <summary>Code first, status second. ENTITLEMENT_EXPIRED
    /// covers no-plan / not-yet-active / expired / inactive on
    /// the backend, so the copy must not assert 到期 alone. It
    /// also must not claim 已同步确认: this message is built
    /// before any sync-retry runs, and when that sync itself
    /// fails the original refusal is what surfaces. Raw
    /// English codes go to the local diag log, not the UI.</summary>
    internal static string MapError(int status, string code)
    {
        if (IsAuthCode(code))
            return Tr("还不能连接：登录已过期，请重新登录。",
                "Can't connect yet: your sign-in has expired. Please sign in again.");
        return code switch
        {
            "ENTITLEMENT_EXPIRED" or "SUBSCRIPTION_EXPIRED" or "PLAN_EXPIRED"
                or "GRANT_ENTITLEMENT_EXPIRED" => Tr(
                    "还不能连接：套餐未生效或已到期，请到用户中心查看套餐状态。",
                    "Can't connect yet: your plan is not active yet or has expired. Check your plan in the user center."),
            "TRAFFIC_EXHAUSTED" or "QUOTA_EXHAUSTED" or "ENTITLEMENT_EXHAUSTED"
                or "GRANT_TRAFFIC_EXHAUSTED" => Tr(
                    "还不能连接：套餐流量已用完，请到用户中心确认。",
                    "Can't connect yet: your plan data is used up. Check it in the user center."),
            "DEVICE_LIMIT_EXCEEDED" or "DEVICE_LIMIT" or "MAX_DEVICES_EXCEEDED"
                => Tr("还不能连接：设备数量已达上限。",
                    "Can't connect yet: the device limit has been reached."),
            "ACCOUNT_DISABLED" or "ACCOUNT_SUSPENDED" => Tr(
                "还不能连接：账户已被停用，请联系客服确认。",
                "Can't connect yet: this account has been disabled. Please contact support."),
            "NODE_NOT_ENTITLED" => Tr(
                "还不能连接：当前套餐不包含这个节点，请换一个节点或到用户中心查看套餐。",
                "Can't connect yet: your current plan does not include this node. Choose another node or check your plan in the user center."),
            "DEVICE_NOT_REGISTERED" or "DEVICE_UNKNOWN" or
            "DEVICE_UNREGISTERED" => Tr(
                "还不能连接：设备尚未注册，请重试。",
                "Can't connect yet: this device is not registered yet. Please try again."),
            "DEVICE_PROOF_INVALID" => Tr(
                "连接失败：设备校验未通过，请重试。",
                "Connection failed: device verification did not pass. Please try again."),
            "CHALLENGE_REPLAY" or "CHALLENGE_EXPIRED" or
            "GRANT_EXPIRED" or "IDEMPOTENCY_CONFLICT" => Tr(
                "连接验证已过期，请重新点连接。",
                "Connection verification has expired. Please tap Connect again."),
            "GRANT_CONFIG_UNAVAILABLE" or
            "GRANT_SERVICE_UNAVAILABLE" => Tr(
                "连接失败：授权服务暂时不可用，请稍后重试。",
                "Connection failed: the authorization service is temporarily unavailable. Please try again later."),
            "GRANT_REQUEST_INVALID" or "CONFIG_HASH_MISMATCH" => Tr(
                "连接失败：连接请求未通过校验，请重试。",
                "Connection failed: the connection request did not pass validation. Please try again."),
            _ when status == 401 => Tr(
                "还不能连接：登录已过期，请重新登录。",
                "Can't connect yet: your sign-in has expired. Please sign in again."),
            _ when status >= 500 => Tr(
                "连接失败：授权服务暂时不可用，请稍后重试。",
                "Connection failed: the authorization service is temporarily unavailable. Please try again later."),
            _ => Tr("连接失败，请重试。",
                "Connection failed. Please try again."),
        };
    }

    /// <summary>Offline error-mapping checks (FLINK_SELFTEST):
    /// code beats status, entitlement copy does not assert
    /// expiry alone, raw codes never reach the message, and the
    /// fresh/sync retry code sets stay disjoint.</summary>
    public static bool SelfTest()
    {
        var entitlement = MapError(401, "ENTITLEMENT_EXPIRED");
        var node = MapError(403, "NODE_NOT_ENTITLED");
        var auth = MapError(401, "unauthorized");
        var unknown = MapError(400, "SOME_NEW_CODE");
        return entitlement.Contains("未生效或已到期") ||
                entitlement.Contains("not active yet or has expired")
            ? !entitlement.Contains("ENTITLEMENT")
                && !entitlement.Contains("已同步确认")
                && !entitlement.Contains("synced to confirm")
                && !node.Contains("NODE_NOT_ENTITLED")
                && !node.Contains("已同步确认")
                && !node.Contains("synced to confirm")
                && (auth.Contains("登录已过期") ||
                    auth.Contains("sign-in has expired"))
                && !unknown.Contains("SOME_NEW_CODE")
                && IsAuthCode("unauthorized")
                && !IsAuthCode("ENTITLEMENT_EXPIRED")
                && IsFreshRetryCode("CHALLENGE_REPLAY")
                && IsFreshRetryCode("GRANT_EXPIRED")
                && IsSyncRetryCode("NODE_NOT_ENTITLED")
                && IsSyncRetryCode("ENTITLEMENT_EXPIRED")
                && !IsFreshRetryCode("NODE_NOT_ENTITLED")
                && !IsSyncRetryCode("CHALLENGE_REPLAY")
                && !IsSwitchable(new GrantHttpException(
                    "NODE_NOT_ENTITLED", node))
                && IsSwitchable(new GrantHttpException(
                    "GRANT_CONFIG_UNAVAILABLE", "x"))
            : false;
    }

    private static async Task<string> RegisterAsync(string token, DeviceKey key, CancellationToken ct)
    {
        var nonce = Base64Url(RandomNumberGenerator.GetBytes(32));
        var issuedAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var proof = Proof(
            ("v", "1"), ("platform", "windows"), ("audience", "flylink-desktop"),
            ("alg", "ES256"), ("key_grade", key.Grade),
            ("public_key_x", key.X), ("public_key_y", key.Y),
            ("client_nonce", nonce), ("issued_at_ms", issuedAt.ToString()));
        var root = await PostAsync("/api/desktop/devices/register", token, new
        {
            platform = "windows", audience = "flylink-desktop", alg = "ES256",
            key_grade = key.Grade,
            public_key = new { kty = "EC", crv = "P-256", x = key.X, y = key.Y },
            client_nonce = nonce, issued_at_ms = issuedAt, proof_signature = proof,
        }, null, ct);
        var deviceId = GetString(root, "device_id") ?? GetString(root, "deviceId")
            ?? throw new GrantHttpException("REGISTER_NO_DEVICE_ID", Tr("设备注册失败。", "Device registration failed."));
        var keyId = GetString(root, "device_key_id") ?? GetString(root, "deviceKeyId");
        if (keyId != null && keyId != key.Fingerprint)
            throw new GrantHttpException("REGISTER_DEVICE_KEY_MISMATCH", Tr("设备注册校验失败。", "Device registration verification failed."));
        SaveDeviceId(key.Fingerprint, deviceId);
        return deviceId;
    }

    private sealed record Challenge(string SessionId, string ChallengeId, string Nonce);
    private sealed record Issued(string Grant, byte[] Projection);

    private static async Task<Issued> RequestGrantAsync(string token, string deviceId,
        Challenge ch, string nodeId, string mode, CancellationToken ct)
    {
        var configHash = Sha256Hex(Encoding.UTF8.GetBytes($"flylink-config-v1|{nodeId}|{mode}"));
        var idempotency = $"desktop-{Guid.NewGuid():D}";
        var issuedAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var proof = Proof(
            ("v", "1"), ("platform", "windows"), ("audience", "flylink-desktop"),
            ("device_id", deviceId), ("session_id", ch.SessionId),
            ("challenge_id", ch.ChallengeId), ("challenge_nonce", ch.Nonce),
            ("config_hash", configHash), ("node_id", nodeId), ("mode", mode),
            ("idempotency_key", idempotency), ("issued_at_ms", issuedAt.ToString()));
        var root = await PostAsync("/api/desktop/grants", token, new
        {
            device_id = deviceId, session_id = ch.SessionId,
            challenge_id = ch.ChallengeId, challenge_nonce = ch.Nonce,
            config_hash = configHash, node_id = nodeId, mode,
            issued_at_ms = issuedAt, proof_signature = proof,
        }, idempotency, ct);
        var grant = GetString(root, "grant")
            ?? throw new GrantHttpException("GRANT_MISSING", Tr("授权响应缺少 grant。", "The authorization response is missing its grant."));
        var projectionText = GetString(root, "config_projection")
            ?? GetString(root, "configProjection")
            ?? throw new GrantHttpException("CONFIG_PROJECTION_MISSING", Tr("授权响应缺少配置。", "The authorization response is missing its configuration."));
        byte[] projection;
        try { projection = Convert.FromBase64String(projectionText); }
        catch
        {
            try { projection = Base64UrlDecode(projectionText); }
            catch { throw new GrantHttpException("CONFIG_PROJECTION_BAD_BASE64", Tr("配置数据损坏。", "The configuration data is corrupted.")); }
        }
        if (projection.Length is < 1 or > 2 * 1024 * 1024)
            throw new GrantHttpException("CONFIG_PROJECTION_SIZE", Tr("配置数据大小异常。", "The configuration data has an invalid size."));
        return new Issued(grant, projection);
    }

    // ---- IPC steps ----
    private static async Task ProvisionAsync(EngineIpcClient ipc, string deviceId,
        DeviceKey key, CancellationToken ct)
    {
        var ch = await ipc.RequestAsync("helper.provisionChallenge", ct: ct);
        var p = ch.GetProperty("payload");
        var challengeId = GetString(p, "challengeId");
        var nonce = GetString(p, "challengeNonce");
        if (string.IsNullOrEmpty(challengeId) || string.IsNullOrEmpty(nonce))
            throw new InvalidOperationException(Tr("连接服务未启动。(PROVISION_NO_CHALLENGE)", "The connection service has not started (PROVISION_NO_CHALLENGE)."));
        var issuedAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var proof = Proof(
            ("v", "1"), ("purpose", "helper-provision"), ("platform", "windows"),
            ("audience", "windows"), ("device_id", deviceId),
            ("device_key_id", key.Fingerprint), ("challenge_id", challengeId),
            ("challenge_nonce", nonce), ("issued_at_ms", issuedAt.ToString()));
        var resp = await ipc.RequestAsync("helper.provision", new()
        {
            ["deviceId"] = deviceId, ["deviceKeyId"] = key.Fingerprint,
            ["devicePublicKeyX"] = key.X, ["devicePublicKeyY"] = key.Y,
            ["challengeId"] = challengeId, ["challengeNonce"] = nonce,
            ["issuedAtMs"] = issuedAt, ["proofSignature"] = proof,
        }, ct);
        var rp = resp.GetProperty("payload");
        var ok = rp.TryGetProperty("provisioned", out var v) && v.ValueKind == JsonValueKind.True;
        if (!ok || GetString(rp, "deviceId") != deviceId)
            throw new InvalidOperationException(Tr("连接服务未确认设备。(PROVISION_NOT_CONFIRMED)", "The connection service did not confirm this device (PROVISION_NOT_CONFIRMED)."));
    }

    private static readonly Regex Uuid = new(
        "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");

    private static async Task<Challenge> ChallengeAsync(EngineIpcClient ipc, CancellationToken ct)
    {
        var resp = await ipc.RequestAsync("grant.challenge", ct: ct);
        var p = resp.GetProperty("payload");
        var session = GetString(p, "session_id") ?? GetString(p, "sessionId") ?? ipc.SessionId;
        var id = GetString(p, "challenge_id") ?? GetString(p, "challengeId");
        var nonce = GetString(p, "challenge_nonce") ?? GetString(p, "challengeNonce");
        if (string.IsNullOrEmpty(session)) throw new InvalidOperationException(Tr("连接服务未启动。(CHALLENGE_NO_SESSION)", "The connection service has not started (CHALLENGE_NO_SESSION)."));
        if (string.IsNullOrEmpty(id)) throw new InvalidOperationException(Tr("连接服务未启动。(CHALLENGE_NO_ID)", "The connection service has not started (CHALLENGE_NO_ID)."));
        if (string.IsNullOrEmpty(nonce)) throw new InvalidOperationException(Tr("连接服务未启动。(CHALLENGE_NO_NONCE)", "The connection service has not started (CHALLENGE_NO_NONCE)."));
        if (!Uuid.IsMatch(session) || !Uuid.IsMatch(id))
            throw new InvalidOperationException(Tr("连接服务版本过旧。(CHALLENGE_WEAK_ID)", "The connection service version is too old (CHALLENGE_WEAK_ID)."));
        byte[] nonceBytes;
        try { nonceBytes = Base64UrlDecode(nonce); }
        catch { throw new InvalidOperationException(Tr("连接服务未启动。(CHALLENGE_WEAK_NONCE)", "The connection service has not started (CHALLENGE_WEAK_NONCE).")); }
        if (nonceBytes.Length < 32)
            throw new InvalidOperationException(Tr("连接服务未启动。(CHALLENGE_WEAK_NONCE)", "The connection service has not started (CHALLENGE_WEAK_NONCE)."));
        if (!p.TryGetProperty("expires_at_ms", out var exp) || !exp.TryGetInt64(out var expMs))
            throw new InvalidOperationException(Tr("连接服务未启动。(CHALLENGE_NO_EXPIRY)", "The connection service has not started (CHALLENGE_NO_EXPIRY)."));
        if (expMs <= DateTimeOffset.UtcNow.ToUnixTimeMilliseconds())
            throw new InvalidOperationException(Tr("连接验证已过期，请重试。(CHALLENGE_EXPIRED)", "Connection verification has expired. Please try again (CHALLENGE_EXPIRED)."));
        return new Challenge(session, id, nonce);
    }

    private static async Task<string> StageConfigAsync(EngineIpcClient ipc,
        byte[] projection, CancellationToken ct)
    {
        var begin = await ipc.RequestAsync("config.begin", new()
        {
            ["totalBytes"] = (long)projection.Length,
            ["sha256"] = Sha256Hex(projection),
        }, ct);
        var stagingId = GetString(begin.GetProperty("payload"), "stagingId")
            ?? throw new InvalidOperationException(Tr("配置上传失败。(CONFIG_BEGIN_NO_ID)", "Configuration upload failed (CONFIG_BEGIN_NO_ID)."));
        try
        {
            const int chunkSize = 16 * 1024;
            for (var seq = 0; seq * chunkSize < projection.Length; seq++)
            {
                var offset = seq * chunkSize;
                var length = Math.Min(chunkSize, projection.Length - offset);
                await ipc.RequestAsync("config.chunk", new()
                {
                    ["stagingId"] = stagingId,
                    ["seq"] = (long)seq,
                    ["data"] = Convert.ToBase64String(projection, offset, length),
                }, ct);
            }
            var commit = await ipc.RequestAsync("config.commit",
                new() { ["stagingId"] = stagingId }, ct);
            return GetString(commit.GetProperty("payload"), "stagedConfigRef") ?? stagingId;
        }
        catch
        {
            try { await ipc.RequestAsync("config.abort", new() { ["stagingId"] = stagingId }, ct); }
            catch { }
            throw;
        }
    }

    // ---- device id store (same file as the Compose shell) ----
    private static string DeviceFile => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.UserProfile),
        ".flylink", "device.properties");

    private static string? LoadDeviceId(string fingerprint)
    {
        try
        {
            if (!File.Exists(DeviceFile)) return null;
            string? fp = null, id = null;
            foreach (var line in File.ReadAllLines(DeviceFile))
            {
                if (line.StartsWith("keyFingerprint=")) fp = line["keyFingerprint=".Length..].Trim();
                if (line.StartsWith("deviceId=")) id = line["deviceId=".Length..].Trim();
            }
            return fp == fingerprint ? id : null;
        }
        catch { return null; }
    }

    private static void SaveDeviceId(string fingerprint, string deviceId)
    {
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(DeviceFile)!);
            File.WriteAllText(DeviceFile, $"keyFingerprint={fingerprint}\ndeviceId={deviceId}\n");
        }
        catch { /* save failure does not block this connect */ }
    }

    private static void ClearDeviceId()
    {
        try { File.Delete(DeviceFile); } catch { }
    }

    // ---- helpers ----
    private static string Base64Url(byte[] bytes) =>
        Convert.ToBase64String(bytes).Replace('+', '-').Replace('/', '_').TrimEnd('=');

    private static byte[] Base64UrlDecode(string text)
    {
        var s = text.Replace('-', '+').Replace('_', '/');
        switch (s.Length % 4)
        {
            case 2: s += "=="; break;
            case 3: s += "="; break;
            case 1: throw new FormatException("bad base64url length");
        }
        return Convert.FromBase64String(s);
    }

    private static string Sha256Hex(byte[] bytes) =>
        Convert.ToHexString(SHA256.HashData(bytes)).ToLowerInvariant();

    private static string? GetString(JsonElement root, string name) =>
        root.ValueKind == JsonValueKind.Object && root.TryGetProperty(name, out var v)
            && v.ValueKind == JsonValueKind.String ? v.GetString() : null;

    private static string? GetString(JsonElement root, string name, string child) =>
        root.ValueKind == JsonValueKind.Object && root.TryGetProperty(name, out var v)
            ? GetString(v, child) : null;
}
