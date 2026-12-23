using System.Net;
using System.Net.Http.Headers;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace FlinkVPN.WinUI.Services;

/// <summary>Grant connect chain ported from EngineController.kt +
/// GrantBackend.kt + CngDeviceKey.kt. Same device key name, same proof
/// payloads, same order: register -> provision -> challenge -> grant
/// -> config staging -> engine.start. Grant never cached/logged.</summary>
public static class GrantConnect
{
    private const string GrantOrigin = "https://agent-control.flinkvpn.com";
    private const string KeyName = "FlyLink-DeviceKey-v1";
    private static readonly SemaphoreSlim Gate = new(1, 1);

    private sealed record DeviceKey(string Grade, string X, string Y, string Fingerprint);

    public static async Task<string> ConnectAsync(CancellationToken ct = default)
    {
        await Gate.WaitAsync(ct);
        try { return await ConnectLockedAsync(ct); }
        finally { Gate.Release(); }
    }

    private static async Task<string> ConnectLockedAsync(CancellationToken ct)
    {
        var state = AppState.Current;
        var ipc = MainWindow.Ipc;
        if (!ipc.IsConnected)
        {
            var hello = await ipc.ConnectAsync(ct);
            if (hello.EngineState == "CONNECTED") return "CONNECTED";
            if (hello.EngineState == "BUSY") throw new InvalidOperationException("连接服务忙，请稍后再试。(ENGINE_BUSY)");
        }
        else if (await ipc.StatusAsync(ct) == "CONNECTED") return "CONNECTED";

        if (string.IsNullOrEmpty(state.AccessToken))
            throw new InvalidOperationException("还不能连接：请先登录。(NOT_SIGNED_IN)");
        var node = state.Nodes.FirstOrDefault(n => n.Id == state.SelectedNodeId)
            ?? state.Nodes.FirstOrDefault();
        if (node == null)
            throw new InvalidOperationException("还不能连接：没有可用的节点。(NO_NODE_SELECTED)");
        var nodeId = string.IsNullOrEmpty(node.GrantNodeId) ? node.Id : node.GrantNodeId;
        if (string.IsNullOrEmpty(nodeId))
            throw new InvalidOperationException("还不能连接：节点缺少授权标识。(NODE_ID_UNAVAILABLE)");
        var mode = SettingsStore.Current.Mode;
        if (mode is not ("auto" or "global" or "rule"))
            throw new InvalidOperationException("连接失败：分流模式不识别。(SPLIT_MODE_UNKNOWN)");

        var key = EnsureKey();
        var deviceId = LoadDeviceId(key.Fingerprint);
        for (var attempt = 0; attempt < 2; attempt++)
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
                        throw new InvalidOperationException("连接失败：引擎未确认连接。(START_NOT_CONNECTED)");
                    }
                    state.SelectedNodeId = node.Id;
                    state.EngineState = "CONNECTED";
                    return "CONNECTED";
                }
                finally { CryptographicOperations.ZeroMemory(issued.Projection); }
            }
            catch (GrantHttpException ex) when (attempt == 0 &&
                ex.Code is "DEVICE_NOT_REGISTERED" or "DEVICE_UNKNOWN" or "DEVICE_UNREGISTERED")
            {
                ClearDeviceId();
                deviceId = null;
            }
        }
        throw new InvalidOperationException("连接失败，请重试。");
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
        throw new InvalidOperationException("连接失败：设备密钥不可用。(DEVICE_KEY_UNAVAILABLE)");
    }

    private static DeviceKey Export(CngKey key, string grade)
    {
        using (key)
        {
            var blob = key.Export(CngKeyBlobFormat.EccPublicBlob);
            if (blob.Length < 72 || BitConverter.ToInt32(blob, 4) != 32)
                throw new InvalidOperationException("设备密钥格式异常。");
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
                if (sig.Length != 64) throw new InvalidOperationException("签名长度异常。");
                return Base64Url(sig);
            }
            catch (InvalidOperationException) { throw; }
            catch { /* try next provider */ }
        }
        throw new InvalidOperationException("连接失败：设备密钥不可用。(DEVICE_KEY_UNAVAILABLE)");
    }

    private static string Proof(params (string, string)[] fields) =>
        Sign(string.Join("\n", fields.Select(f => $"{f.Item1}={f.Item2}")));

    // ---- HTTP ----
    private sealed class GrantHttpException(string code, string message) : Exception(message)
    { public string Code { get; } = code; }

    private static readonly HttpClient HttpProxy = new(new SocketsHttpHandler
    { AllowAutoRedirect = false, ConnectTimeout = TimeSpan.FromSeconds(10) });
    private static readonly HttpClient HttpDirect = new(new SocketsHttpHandler
    { AllowAutoRedirect = false, ConnectTimeout = TimeSpan.FromSeconds(10), UseProxy = false });

    private static async Task<JsonElement> PostAsync(string path, string token,
        object body, string? idempotency, CancellationToken ct)
    {
        async Task<HttpResponseMessage> Send(HttpClient client)
        {
            using var req = new HttpRequestMessage(HttpMethod.Post, GrantOrigin + path);
            req.Headers.Accept.Add(new MediaTypeWithQualityHeaderValue("application/json"));
            req.Headers.CacheControl = new CacheControlHeaderValue { NoStore = true };
            req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
            if (idempotency != null) req.Headers.Add("Idempotency-Key", idempotency);
            req.Content = new StringContent(JsonSerializer.Serialize(body),
                Encoding.UTF8, "application/json");
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeout.CancelAfter(TimeSpan.FromSeconds(20));
            return await client.SendAsync(req, timeout.Token);
        }
        HttpResponseMessage resp;
        try { resp = await Send(HttpProxy); }
        catch (HttpRequestException)
        {
            try { resp = await Send(HttpDirect); }
            catch { throw new GrantHttpException("GRANT_SERVICE_UNREACHABLE",
                "连接失败：授权服务暂时无法连接。(GRANT_SERVICE_UNREACHABLE)"); }
        }
        using (resp)
        {
            var text = await resp.Content.ReadAsStringAsync(ct);
            if (text.Length > 2_097_152)
                throw new GrantHttpException("GRANT_RESPONSE_TOO_LARGE", "授权服务响应异常。");
            JsonElement root;
            try { root = JsonDocument.Parse(text).RootElement.Clone(); }
            catch { throw new GrantHttpException("GRANT_BAD_RESPONSE", "授权服务响应异常。"); }
            if (!resp.IsSuccessStatusCode)
            {
                var code = GetString(root, "error", "code") ?? GetString(root, "code")
                    ?? $"HTTP_{(int)resp.StatusCode}";
                throw new GrantHttpException(code, MapError((int)resp.StatusCode, code));
            }
            return root;
        }
    }

    private static string MapError(int status, string code)
    {
        if (status == 401) return $"还不能连接：登录已过期，请重新登录。({code})";
        return code switch
        {
            "ENTITLEMENT_EXPIRED" or "SUBSCRIPTION_EXPIRED" or "PLAN_EXPIRED"
                or "GRANT_ENTITLEMENT_EXPIRED" => $"还不能连接：套餐已到期。({code})",
            "TRAFFIC_EXHAUSTED" or "QUOTA_EXHAUSTED" or "ENTITLEMENT_EXHAUSTED"
                or "GRANT_TRAFFIC_EXHAUSTED" => $"还不能连接：流量已用完。({code})",
            "DEVICE_LIMIT_EXCEEDED" or "DEVICE_LIMIT" or "MAX_DEVICES_EXCEEDED"
                => $"还不能连接：设备数量已达上限。({code})",
            "ACCOUNT_DISABLED" or "ACCOUNT_SUSPENDED" => $"还不能连接：账户已被停用。({code})",
            "NODE_NOT_ENTITLED" => $"还不能连接：当前套餐不包含这个节点。({code})",
            _ when status >= 500 => $"连接失败：授权服务暂时不可用。({code})",
            _ => $"连接失败，请重试。({code})",
        };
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
            ?? throw new GrantHttpException("REGISTER_NO_DEVICE_ID", "设备注册失败。");
        var keyId = GetString(root, "device_key_id") ?? GetString(root, "deviceKeyId");
        if (keyId != null && keyId != key.Fingerprint)
            throw new GrantHttpException("REGISTER_DEVICE_KEY_MISMATCH", "设备注册校验失败。");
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
            ?? throw new GrantHttpException("GRANT_MISSING", "授权响应缺少 grant。");
        var projectionText = GetString(root, "config_projection")
            ?? GetString(root, "configProjection")
            ?? throw new GrantHttpException("CONFIG_PROJECTION_MISSING", "授权响应缺少配置。");
        byte[] projection;
        try { projection = Convert.FromBase64String(projectionText); }
        catch
        {
            try { projection = Base64UrlDecode(projectionText); }
            catch { throw new GrantHttpException("CONFIG_PROJECTION_BAD_BASE64", "配置数据损坏。"); }
        }
        if (projection.Length is < 1 or > 2 * 1024 * 1024)
            throw new GrantHttpException("CONFIG_PROJECTION_SIZE", "配置数据大小异常。");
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
            throw new InvalidOperationException("连接服务未启动。(PROVISION_NO_CHALLENGE)");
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
            throw new InvalidOperationException("连接服务未确认设备。(PROVISION_NOT_CONFIRMED)");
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
        if (string.IsNullOrEmpty(session)) throw new InvalidOperationException("连接服务未启动。(CHALLENGE_NO_SESSION)");
        if (string.IsNullOrEmpty(id)) throw new InvalidOperationException("连接服务未启动。(CHALLENGE_NO_ID)");
        if (string.IsNullOrEmpty(nonce)) throw new InvalidOperationException("连接服务未启动。(CHALLENGE_NO_NONCE)");
        if (!Uuid.IsMatch(session) || !Uuid.IsMatch(id))
            throw new InvalidOperationException("连接服务版本过旧。(CHALLENGE_WEAK_ID)");
        byte[] nonceBytes;
        try { nonceBytes = Base64UrlDecode(nonce); }
        catch { throw new InvalidOperationException("连接服务未启动。(CHALLENGE_WEAK_NONCE)"); }
        if (nonceBytes.Length < 32)
            throw new InvalidOperationException("连接服务未启动。(CHALLENGE_WEAK_NONCE)");
        if (!p.TryGetProperty("expires_at_ms", out var exp) || !exp.TryGetInt64(out var expMs))
            throw new InvalidOperationException("连接服务未启动。(CHALLENGE_NO_EXPIRY)");
        if (expMs <= DateTimeOffset.UtcNow.ToUnixTimeMilliseconds())
            throw new InvalidOperationException("连接验证已过期，请重试。(CHALLENGE_EXPIRED)");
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
            ?? throw new InvalidOperationException("配置上传失败。(CONFIG_BEGIN_NO_ID)");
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
