using System.Globalization;
using System.Net.Http.Headers;
using System.Numerics;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace FlinkVPN.WinUI.Services;

/// <summary>Login + Portal sync ported from CognitoAuth.kt, PortalApi.kt,
/// PortalParsers.kt, DpapiSecureStore.kt. Same DPAPI dir/entropy/files
/// as the Compose shell so sessions carry over. Passwords/tokens are
/// never logged or stored in plaintext.</summary>
public static class AccountSync
{
    private const string ApiOrigin = "https://portal.gccwebos.com";
    private const string CognitoEndpoint = "https://cognito-idp.ap-northeast-1.amazonaws.com/";
    private const string PoolName = "k52Oj4Qhc";
    private const string MainClientId = "bdajqt4ifjkb5cfmlsn9emtv4";
    private const string BootstrapClientId = "2tpmd7u9phuh5bgddibtumeaps";
    private static readonly string[] SubscriptionOrigins =
        { "https://sub.flinkvpn.com", "https://sub.gccwebos.com" };

    private static readonly HttpClient HttpProxy = new(new SocketsHttpHandler
    { AllowAutoRedirect = false, ConnectTimeout = TimeSpan.FromSeconds(15) });
    private static readonly HttpClient HttpDirect = new(new SocketsHttpHandler
    { AllowAutoRedirect = false, ConnectTimeout = TimeSpan.FromSeconds(15), UseProxy = false });

    public sealed record LoginResult(bool TotpRequired, string? Session, string? Username);

    // ---------- login ----------
    public static async Task<LoginResult> LoginAsync(string email, string password,
        bool remember, CancellationToken ct = default)
    {
        await BootstrapAsync(email, password, ct);
        var (smallA, largeA) = SrpClientKey();
        var initiate = await CognitoCallAsync("InitiateAuth", new
        {
            AuthFlow = "USER_SRP_AUTH", ClientId = MainClientId,
            AuthParameters = new Dictionary<string, string>
            { ["USERNAME"] = email, ["SRP_A"] = largeA.ToString("x").TrimStart('0') },
        }, ct);
        if (GetStr(initiate, "ChallengeName") != "PASSWORD_VERIFIER")
            throw LoginFailure(initiate);
        var parms = initiate.GetProperty("ChallengeParameters");
        var userId = GetStr(parms, "USER_ID_FOR_SRP") ?? throw Protocol();
        var secretBlock = GetStr(parms, "SECRET_BLOCK") ?? throw Protocol();
        var timestamp = DateTime.UtcNow.ToString("ddd MMM d HH:mm:ss 'UTC' yyyy",
            CultureInfo.GetCultureInfo("en-US"));
        var signature = SrpSignature(userId, password, smallA, largeA,
            GetStr(parms, "SRP_B") ?? throw Protocol(),
            GetStr(parms, "SALT") ?? throw Protocol(), secretBlock, timestamp);
        var response = await CognitoCallAsync("RespondToAuthChallenge", new
        {
            ChallengeName = "PASSWORD_VERIFIER", ClientId = MainClientId,
            ChallengeResponses = new Dictionary<string, string>
            {
                ["USERNAME"] = userId,
                ["PASSWORD_CLAIM_SECRET_BLOCK"] = secretBlock,
                ["PASSWORD_CLAIM_SIGNATURE"] = signature,
                ["TIMESTAMP"] = timestamp,
            },
        }, ct);
        return await OutcomeAsync(response, email, remember, ct);
    }

    public static async Task TotpAsync(string session, string username, string code,
        bool remember, CancellationToken ct = default)
    {
        var response = await CognitoCallAsync("RespondToAuthChallenge", new
        {
            ChallengeName = "SOFTWARE_TOKEN_MFA", ClientId = MainClientId, Session = session,
            ChallengeResponses = new Dictionary<string, string>
            { ["USERNAME"] = username, ["SOFTWARE_TOKEN_MFA_CODE"] = code },
        }, ct);
        var result = await OutcomeAsync(response, username, remember, ct);
        if (result.TotpRequired)
            throw new InvalidOperationException("动态验证码不正确，请核对后重试。");
    }

    private static async Task<LoginResult> OutcomeAsync(JsonElement response,
        string email, bool remember, CancellationToken ct)
    {
        if (response.TryGetProperty("AuthenticationResult", out var auth))
        {
            var access = GetStr(auth, "AccessToken") ?? throw Protocol();
            var refresh = GetStr(auth, "RefreshToken");
            AppState.Current.Email = email;
            AppState.Current.AccessToken = access;
            AppState.Current.RefreshToken = refresh;
            AppState.Current.AuthKind = "cognito";
            var accountId = await AccountIdAsync(access, ct);
            AppState.Current.AccountId = accountId;
            if (remember && refresh != null)
                SaveSession(email, accountId, refresh, "cognito");
            SetSubLinkActive(false);
            // Identity switch: the previous subscription identity's
            // retained credentials and node list must not survive
            // into account mode (Compose clearMemorySession +
            // rawSubProxies reset). Sync repopulates account nodes.
            SubLinkLocal.Clear();
            AppState.Current.Nodes.Clear();
            AppState.Current.SelectedNodeId = "";
            AppState.Current.SelectedNodeName = "自动推荐";
            AppState.Current.SelectedProtocol = "";
            return new LoginResult(false, null, null);
        }
        if (GetStr(response, "ChallengeName") == "SOFTWARE_TOKEN_MFA")
        {
            var session = GetStr(response, "Session");
            if (!string.IsNullOrEmpty(session))
                return new LoginResult(true, session, email);
        }
        throw LoginFailure(response);
    }

    private static async Task BootstrapAsync(string email, string password, CancellationToken ct)
    {
        try
        {
            await CognitoCallAsync("InitiateAuth", new
            {
                AuthFlow = "USER_PASSWORD_AUTH", ClientId = BootstrapClientId,
                AuthParameters = new Dictionary<string, string>
                { ["USERNAME"] = email, ["PASSWORD"] = password },
            }, ct);
        }
        catch { /* SRP below decides */ }
    }

    private static async Task<JsonElement> CognitoCallAsync(string action, object body,
        CancellationToken ct, bool sessionContext = false)
    {
        async Task<HttpResponseMessage> Send(HttpClient client)
        {
            using var req = new HttpRequestMessage(HttpMethod.Post, CognitoEndpoint);
            req.Headers.Add("X-Amz-Target", $"AWSCognitoIdentityProviderService.{action}");
            req.Headers.CacheControl = new CacheControlHeaderValue { NoStore = true };
            req.Content = new StringContent(JsonSerializer.Serialize(body),
                Encoding.UTF8, "application/x-amz-json-1.1");
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeout.CancelAfter(TimeSpan.FromSeconds(20));
            return await client.SendAsync(req, timeout.Token);
        }
        HttpResponseMessage resp;
        try { resp = await Send(HttpProxy); }
        catch { try { resp = await Send(HttpDirect); }
                catch { throw new InvalidOperationException("网络连接失败，请检查网络后重试。"); } }
        using (resp)
        {
            var text = await resp.Content.ReadAsStringAsync(ct);
            if (text.Length > 65_536) throw Protocol();
            JsonElement root;
            try { root = JsonDocument.Parse(text).RootElement.Clone(); }
            catch { root = JsonDocument.Parse("{}").RootElement.Clone(); }
            if (!resp.IsSuccessStatusCode) throw LoginFailure(root, sessionContext);
            return root;
        }
    }

    private static InvalidOperationException Protocol() =>
        new("服务器返回了无法识别的数据，请稍后重试。");

    private static InvalidOperationException LoginFailure(JsonElement root,
        bool sessionContext = false)
    {
        var type = GetStr(root, "__type") ?? "";
        if (type.Contains("TooManyRequests") || type.Contains("LimitExceeded") ||
            type.Contains("TooManyFailedAttempts"))
            return new InvalidOperationException("操作太频繁，请稍后再试。");
        if (type.Contains("UserNotConfirmed"))
            return new InvalidOperationException("邮箱尚未验证，请先在用户中心完成注册验证。");
        if (type.Contains("CodeMismatch") || type.Contains("ExpiredCode"))
            return new InvalidOperationException("动态验证码不正确或已过期，请重试。");
        if (sessionContext && (type.Contains("NotAuthorized") || type.Contains("UserNotFound")))
            return new InvalidOperationException("登录已过期，请重新登录。");
        if (type.Contains("NotAuthorized") || type.Contains("UserNotFound"))
            return new InvalidOperationException("邮箱或密码不正确，请核对后重试。");
        return new InvalidOperationException(
            $"登录失败（{type.Split('#').LastOrDefault() ?? "未知错误"}），请稍后重试。");
    }

    // ---------- SRP ----------
    private static readonly BigInteger BigN = BigInteger.Parse(
        "0FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD1" +
        "29024E088A67CC74020BBEA63B139B22514A08798E3404DD" +
        "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245" +
        "E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
        "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3D" +
        "C2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F" +
        "83655D23DCA3AD961C62F356208552BB9ED529077096966D" +
        "670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B" +
        "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9" +
        "DE2BCBF6955817183995497CEA956AE515D2261898FA0510" +
        "15728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64" +
        "ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7" +
        "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6B" +
        "F12FFA06D98A0864D87602733EC86A64521F2B18177B200C" +
        "BBE117577A615D6C770988C0BAD946E208E24FA074E5AB31" +
        "43DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF",
        NumberStyles.HexNumber);
    private static readonly BigInteger G = 2;
    // TrimStart('0') is load-bearing: BigInteger.ToString("x")
    // prepends a 0 when the top bit is set (N starts FF..), making
    // 769 chars; without it K hashed an extra 00 byte and every
    // SRP login failed as "wrong password" (Yi real-machine
    // 2026-12-24). Correct K starts 538282c4.
    private static readonly BigInteger K = HexBig(HexHash("00" +
        BigN.ToString("x").TrimStart('0').PadLeft(768, '0') + "02"));

    private static (BigInteger, BigInteger) SrpClientKey()
    {
        var bytes = RandomNumberGenerator.GetBytes(128);
        var smallA = new BigInteger(bytes, isUnsigned: true, isBigEndian: true) % BigN;
        var largeA = BigInteger.ModPow(G, smallA, BigN);
        return (smallA, largeA);
    }

    private static string SrpSignature(string userId, string password,
        BigInteger smallA, BigInteger largeA, string serverBHex, string saltHex,
        string secretBlockBase64, string timestamp)
    {
        var serverB = HexBig(serverBHex);
        if (Mod(serverB, BigN) == 0) throw Protocol();
        var u = HexBig(HexHash(PadHex(largeA) + PadHex(serverB)));
        if (u == 0) throw Protocol();
        var userPassHash = Sha256Hex(Encoding.UTF8.GetBytes($"{PoolName}{userId}:{password}"));
        var x = HexBig(HexHash(PadHex(saltHex) + userPassHash));
        var s = Mod(serverB - K * BigInteger.ModPow(G, x, BigN), BigN);
        s = BigInteger.ModPow(s, smallA + u * x, BigN);
        var derived = Hkdf(HexToBytes(PadHex(s)), HexToBytes(PadHex(u)));
        var message = Encoding.UTF8.GetBytes(PoolName)
            .Concat(Encoding.UTF8.GetBytes(userId))
            .Concat(Convert.FromBase64String(secretBlockBase64))
            .Concat(Encoding.UTF8.GetBytes(timestamp)).ToArray();
        using var hmac = new HMACSHA256(derived);
        return Convert.ToBase64String(hmac.ComputeHash(message));
    }

    private static BigInteger Mod(BigInteger v, BigInteger m) => ((v % m) + m) % m;
    private static BigInteger HexBig(string hex) =>
        BigInteger.Parse("0" + hex, NumberStyles.HexNumber);
    private static string PadHex(BigInteger v) =>
        PadHex(v.ToString("x").TrimStart('0'));
    private static string PadHex(string hex)
    {
        // No TrimStart: server SALT hex keeps its leading 00 bytes
        // (Kotlin padHex parity); trimming broke ~1/512 users.
        var r = hex.ToLowerInvariant();
        if (r.Length == 0) r = "00";
        if (r.Length % 2 == 1) r = "0" + r;
        else if ("89abcdef".Contains(r[0])) r = "00" + r;
        return r;
    }
    private static byte[] HexToBytes(string hex)
    {
        var clean = hex.Length % 2 == 1 ? "0" + hex : hex;
        return Convert.FromHexString(clean);
    }
    private static string Sha256Hex(byte[] bytes) =>
        Convert.ToHexString(SHA256.HashData(bytes)).ToLowerInvariant();
    private static string HexHash(string hex) => Sha256Hex(HexToBytes(hex));
    private static byte[] Hkdf(byte[] ikm, byte[] salt)
    {
        using var h1 = new HMACSHA256(salt);
        var prk = h1.ComputeHash(ikm);
        using var h2 = new HMACSHA256(prk);
        var info = Encoding.UTF8.GetBytes("Caldera Derived Key").Concat(new byte[] { 1 }).ToArray();
        return h2.ComputeHash(info)[..16];
    }

    /// <summary>Offline known-answer check (CI FLINK_SELFTEST):
    /// K must equal the Kotlin/Cognito value and PadHex must keep
    /// a server SALT leading 00. No network, no credentials.</summary>
    public static bool SrpSelfTest() =>
        K.ToString("x").TrimStart('0') ==
            "538282c4354742d7cbbde2359fcf67f9f5b3a6b08791e5011b43b8a5b66d9ee6"
        && PadHex("007f") == "007f"
        && PadHex("ff") == "00ff";

    // ---------- Portal sync ----------
    public static async Task SyncAsync(CancellationToken ct = default)
    {
        var state = AppState.Current;
        if (state.AuthKind == "sublink")
        {
            var link = LoadSubLink() ?? throw new InvalidOperationException("订阅链接不存在，请重新登录。");
            var artifact = await DownloadArtifactAsync(link, ct,
                allowAnyOrigin: true);
            ApplySubLinkArtifact(artifact);
            state.SyncState = "已同步";
            state.LastSync = DateTimeOffset.Now;
            return;
        }
        if (string.IsNullOrEmpty(state.AccessToken))
            throw new InvalidOperationException("请先登录。");
        try { await SyncPortalAsync(ct); }
        catch (SessionExpiredException)
        {
            if (string.IsNullOrEmpty(state.RefreshToken)) throw;
            await RefreshAsync(ct);
            await SyncPortalAsync(ct);
        }
        state.SyncState = "已同步";
        state.LastSync = DateTimeOffset.Now;
    }

    private sealed class SessionExpiredException : Exception
    { public SessionExpiredException() : base("登录已过期，请重新登录。") { } }

    private static async Task SyncPortalAsync(CancellationToken ct)
    {
        var state = AppState.Current;
        var token = state.AccessToken!;
        state.AccountId ??= await AccountIdAsync(token, ct);
        var entitlements = await GetAsync("/api/read/v1/me/entitlements", token, ct);
        string? usage = null;
        try { usage = await GetAsync("/api/read/v1/me/usage", token, ct); }
        catch (SessionExpiredException) { throw; }
        catch { /* plan still renders with honest usage */ }
        ApplySubscription(entitlements, usage);

        var requests = await GetAsync("/api/read/v1/me/subscription/requests", token, ct);
        var (url, planId) = ParseDelivery(requests);
        if (url == null)
        {
            planId ??= state.PlanId;
            if (planId == null) return;
            url = await GenerateSubscriptionUrlAsync(token, planId, ct);
            if (url == null) return;
        }
        var artifact = await DownloadArtifactAsync(url, ct);
        ApplyNodes(ParseNodes(artifact));
    }

    private static async Task<string> AccountIdAsync(string token, CancellationToken ct)
    {
        var body = await GetAsync("/api/read/v1/me", token, ct);
        var root = JsonDocument.Parse(body).RootElement;
        if (root.TryGetProperty("account", out var account) &&
            GetStr(account, "status") == "active")
            return GetStr(account, "id") ?? throw new SessionExpiredException();
        throw new SessionExpiredException();
    }

    private static async Task RefreshAsync(CancellationToken ct)
    {
        var state = AppState.Current;
        var response = await CognitoCallAsync("InitiateAuth", new
        {
            AuthFlow = "REFRESH_TOKEN_AUTH", ClientId = MainClientId,
            AuthParameters = new Dictionary<string, string>
            { ["REFRESH_TOKEN"] = state.RefreshToken! },
        }, ct, sessionContext: true);
        if (!response.TryGetProperty("AuthenticationResult", out var auth))
            throw LoginFailure(response, true);
        state.AccessToken = GetStr(auth, "AccessToken") ?? throw Protocol();
        state.RefreshToken = GetStr(auth, "RefreshToken") ?? state.RefreshToken;
        if (state.Email != null && state.AccountId != null)
            SaveSession(state.Email, state.AccountId, state.RefreshToken, "cognito");
    }

    private static async Task<string> GetAsync(string path, string token, CancellationToken ct)
    {
        async Task<HttpResponseMessage> Send(HttpClient client)
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, ApiOrigin + path);
            req.Headers.Accept.Add(new MediaTypeWithQualityHeaderValue("application/json"));
            req.Headers.CacheControl = new CacheControlHeaderValue { NoStore = true };
            req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeout.CancelAfter(TimeSpan.FromSeconds(20));
            return await client.SendAsync(req, timeout.Token);
        }
        HttpResponseMessage resp;
        try { resp = await Send(HttpProxy); }
        catch { try { resp = await Send(HttpDirect); }
                catch { throw new InvalidOperationException("网络连接失败，请检查网络后重试。"); } }
        using (resp)
        {
            var text = await resp.Content.ReadAsStringAsync(ct);
            if (text.Length > 262_144) throw Protocol();
            return Checked(resp, text);
        }
    }

    private static string Checked(HttpResponseMessage resp, string text)
    {
        if ((int)resp.StatusCode == 401) throw new SessionExpiredException();
        if ((int)resp.StatusCode == 429)
            throw new InvalidOperationException("操作太频繁，请稍后再试。");
        if (resp.IsSuccessStatusCode) return text;
        if ((int)resp.StatusCode >= 500)
            throw new InvalidOperationException("服务暂时不可用，请稍后重试。");
        throw Protocol();
    }

    private static async Task<string?> GenerateSubscriptionUrlAsync(
        string token, string planId, CancellationToken ct)
    {
        async Task<HttpResponseMessage> Send(HttpClient client)
        {
            using var req = new HttpRequestMessage(HttpMethod.Post,
                ApiOrigin + "/api/write/v1/me/subscription/generate");
            req.Headers.Accept.Add(new MediaTypeWithQualityHeaderValue("application/json"));
            req.Headers.CacheControl = new CacheControlHeaderValue { NoStore = true };
            req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
            req.Headers.Add("Idempotency-Key", $"desktop-{Guid.NewGuid():D}");
            req.Content = new StringContent(
                JsonSerializer.Serialize(new { planId, clientTarget = "clash" }),
                Encoding.UTF8, "application/json");
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeout.CancelAfter(TimeSpan.FromSeconds(20));
            return await client.SendAsync(req, timeout.Token);
        }
        HttpResponseMessage resp;
        try { resp = await Send(HttpProxy); }
        catch { resp = await Send(HttpDirect); }
        using (resp)
        {
            var text = Checked(resp, await resp.Content.ReadAsStringAsync(ct));
            var root = JsonDocument.Parse(text).RootElement;
            return root.TryGetProperty("request", out var r)
                ? GetStr(r, "subscriptionUrl") : null;
        }
    }

    private static async Task<string> DownloadArtifactAsync(string url,
        CancellationToken ct, bool allowAnyOrigin = false)
    {
        if (!Uri.TryCreate(url, UriKind.Absolute, out var uri) || uri.UserInfo.Length > 0)
            throw Protocol();
        var origin = $"{uri.Scheme}://{uri.Host}" + (uri.IsDefaultPort ? "" : $":{uri.Port}");
        // Account artifacts only from the portal subscription
        // origins; a user-pasted subscription link is by definition
        // any origin (allowAnyOrigin, set only on the sublink path
        // so a failed import cannot flip AuthKind early).
        if (!SubscriptionOrigins.Contains(origin) && !allowAnyOrigin)
            throw new InvalidOperationException("订阅地址不在允许范围内，已拒绝下载。");
        async Task<HttpResponseMessage> Send(HttpClient client)
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, uri);
            req.Headers.Accept.Add(new MediaTypeWithQualityHeaderValue("text/yaml"));
            req.Headers.CacheControl = new CacheControlHeaderValue { NoStore = true };
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeout.CancelAfter(TimeSpan.FromSeconds(30));
            return await client.SendAsync(req, timeout.Token);
        }
        HttpResponseMessage resp;
        try { resp = await Send(HttpProxy); }
        catch { try { resp = await Send(HttpDirect); }
                catch { throw new InvalidOperationException("网络连接失败，请检查网络后重试。"); } }
        using (resp)
        {
            var text = await resp.Content.ReadAsStringAsync(ct);
            if (text.Length > 2_097_152) throw Protocol();
            if ((int)resp.StatusCode is 401 or 403)
                throw new InvalidOperationException("订阅链接已失效，请手动同步重试或到用户中心处理。");
            if (!resp.IsSuccessStatusCode)
                throw new InvalidOperationException("服务暂时不可用，请稍后重试。");
            return text;
        }
    }

    // ---------- parsers ----------
    private static void ApplySubscription(string entitlementsBody, string? usageBody)
    {
        var state = AppState.Current;
        var root = JsonDocument.Parse(entitlementsBody).RootElement;
        if (!root.TryGetProperty("entitlements", out var rowsEl) ||
            rowsEl.ValueKind != JsonValueKind.Array)
        { state.PlanName = "套餐待确认"; state.PlanState = "待确认"; return; }
        var rows = rowsEl.EnumerateArray().ToList();
        if (rows.Count == 0)
        { state.PlanName = "暂无套餐"; state.PlanState = "—"; state.TotalGb = 0; return; }
        var now = DateTimeOffset.UtcNow;
        DateTimeOffset Until(JsonElement r) =>
            ParseDate(GetStr(r, "validUntil")) ?? DateTimeOffset.MinValue;
        var current = rows.Where(r =>
        {
            var from = ParseDate(GetStr(r, "validFrom"));
            return GetStr(r, "status") == "active" &&
                   (from == null || now >= from) && now < Until(r);
        }).OrderByDescending(Until).FirstOrDefault();
        var row = current.ValueKind == JsonValueKind.Undefined
            ? rows.OrderByDescending(Until).First() : current;
        var planId = GetStr(row, "plan");
        state.PlanId = planId;
        var label = GetStr(row, "planLabel");
        state.PlanName = label != null && label != planId ? label : PlanLabel(planId);
        var limit = GetLong(row, "trafficLimitBytes");
        var unlimited = limit == 0;
        long? used = null;
        DateTimeOffset? usageUpdated = null;
        if (usageBody != null)
        {
            var uroot = JsonDocument.Parse(usageBody).RootElement;
            if (uroot.TryGetProperty("usage", out var usageRows))
                foreach (var u in usageRows.EnumerateArray())
                    if (GetStr(u, "entitlementId") == GetStr(row, "id"))
                    {
                        used = GetLong(u, "totalBytes");
                        usageUpdated = ParseDate(GetStr(u, "lastObservedAt"));
                    }
        }
        const double gb = 1024.0 * 1024 * 1024;
        state.TotalGb = unlimited || limit == null ? 0 : limit.Value / gb;
        state.RemainingGb = unlimited || limit == null || used == null
            ? state.TotalGb : Math.Max(0, limit.Value - used.Value) / gb;
        var until = ParseDate(GetStr(row, "validUntil"));
        var from = ParseDate(GetStr(row, "validFrom"));
        state.Expiry = until?.ToString("yyyy-MM-dd") ?? "—";
        state.MaxDevices = (int)(GetLong(row, "maxDevices") ?? 0);
        state.UsageUpdated = usageUpdated?.ToString("yyyy-MM-dd") ?? "—";
        state.PlanState =
            planId == null || GetStr(row, "status") == null ? "待确认" :
            until != null && now >= until ? "已到期" :
            from != null && now < from ? "未生效" :
            GetStr(row, "status") != "active" ? "已停用" :
            !unlimited && limit > 0 && used != null && used >= limit ? "流量已用完" :
            "生效中";
    }

    private static string PlanLabel(string? planId) => planId switch
    {
        "yearly" => "年度套餐", "monthly_basic" => "基础月付",
        "monthly_plus" => "标准月付", "trial" => "7 天订阅",
        "monthly" => "月付套餐", _ => "订阅套餐",
    };

    private static (string?, string?) ParseDelivery(string body)
    {
        var root = JsonDocument.Parse(body).RootElement;
        if (!root.TryGetProperty("items", out var items)) return (null, null);
        var now = DateTimeOffset.UtcNow;
        var known = new HashSet<string> { "trial", "monthly", "monthly_basic", "monthly_plus", "yearly" };
        var eligible = items.EnumerateArray().Where(r =>
        {
            var status = GetStr(r, "status");
            if (status != null && status is not ("delivered" or "issued")) return false;
            var from = ParseDate(GetStr(r, "validFrom"));
            if (from != null && from > now) return false;
            var end = ParseDate(GetStr(r, "validUntil") ?? GetStr(r, "expiresAt"));
            return end == null || end > now;
        }).OrderByDescending(r =>
            ParseDate(GetStr(r, "validUntil") ?? GetStr(r, "expiresAt")) ?? DateTimeOffset.MinValue)
          .ToList();
        var url = eligible.Select(r => GetStr(r, "subscriptionUrl"))
            .FirstOrDefault(u => !string.IsNullOrEmpty(u));
        var plan = eligible.Concat(items.EnumerateArray())
            .Select(r => GetStr(r, "plan"))
            .FirstOrDefault(p => p != null && known.Contains(p));
        return (url, plan);
    }

    /// <summary>Display nodes only; credentials never enter
    /// NodeItem. In subscription mode nodes carry no Grant node id
    /// (local channel only, SubLinkLocal retains the raw config)
    /// and URI nodes without a #name / vmess ps names are shown
    /// under their endpoint, matching Compose.</summary>
    private static List<AppState.NodeItem> ParseNodes(string artifact,
        bool subLink = false)
    {
        var nodes = new List<AppState.NodeItem>();
        if (artifact.Length > 4_000_000) return nodes;
        var inProxies = false;
        Dictionary<string, string>? current = null;
        int? childIndent = null;
        var fields = new HashSet<string>
            { "name", "type", "server", "port", "id", "node-id", "node_id", "x-flylink-node-id" };
        void Flush()
        {
            if (current == null) return;
            var f = current; current = null;
            if (!f.TryGetValue("name", out var name) || string.IsNullOrWhiteSpace(name)) return;
            var protocol = f.GetValueOrDefault("type", "").ToLowerInvariant();
            if (protocol.Length == 0) return;
            if (IsInfoNodeName(name))
            {
                // Provider notice shaped like a node (Compose parity):
                // shown and counted, never selectable/connectable.
                nodes.Add(new AppState.NodeItem
                {
                    Id = Fingerprint(name, "info"),
                    GrantNodeId = subLink ? "" : name,
                    Region = "未知地区", Flag = "🌐",
                    Name = name, Protocol = "INFO", Info = true,
                });
                return;
            }
            var explicitId = new[] { "x-flylink-node-id", "node-id", "node_id", "id" }
                .Select(k => f.GetValueOrDefault(k)).FirstOrDefault(v => !string.IsNullOrWhiteSpace(v));
            var (region, flag, display) = RegionOf(name);
            nodes.Add(new AppState.NodeItem
            {
                Id = Fingerprint(name, protocol, f.GetValueOrDefault("server", ""),
                    f.GetValueOrDefault("port", "")),
                GrantNodeId = subLink ? "" : explicitId ?? name,
                Region = region, Flag = flag, Name = display,
                Protocol = protocol.ToUpperInvariant(),
                Host = f.GetValueOrDefault("server", ""),
                Port = int.TryParse(f.GetValueOrDefault("port", ""), out var p) ? p : 0,
            });
        }
        foreach (var raw in artifact.Split('\n'))
        {
            var line = raw.TrimEnd('\r');
            if (string.IsNullOrWhiteSpace(line) || line.TrimStart().StartsWith("#")) continue;
            var indent = line.Length - line.TrimStart().Length;
            var trimmed = line.Trim();
            if (indent == 0)
            {
                if (trimmed.StartsWith("proxies:")) { inProxies = true; continue; }
                if (inProxies) { Flush(); inProxies = false; }
                continue;
            }
            if (!inProxies) continue;
            if (trimmed.StartsWith("- ") || trimmed == "-")
            {
                Flush();
                if (nodes.Count >= 512) break;
                current = new Dictionary<string, string>();
                childIndent = null;
                var rest = trimmed[1..].Trim();
                if (rest.StartsWith("{") && rest.EndsWith("}"))
                {
                    // Flow-style proxy: - {name: X, type: vless, ...}
                    foreach (var (k, v) in FlowMapFields(rest[1..^1], fields))
                        current[k] = v;
                }
                else
                {
                    var colon = rest.IndexOf(':');
                    if (colon > 0 && fields.Contains(rest[..colon].Trim()))
                        current[rest[..colon].Trim()] = Unquote(rest[(colon + 1)..]);
                }
                continue;
            }
            if (current == null) continue;
            childIndent ??= indent;
            if (indent != childIndent) continue;
            var c = trimmed.IndexOf(':');
            if (c > 0)
            {
                var key = trimmed[..c].Trim();
                if (fields.Contains(key) && !current.ContainsKey(key))
                    current[key] = Unquote(trimmed[(c + 1)..]);
            }
        }
        Flush();
        if (nodes.Count > 0)
            return nodes.GroupBy(n => n.Id).Select(g => g.First()).ToList();
        // URI-list fallback
        foreach (var raw in artifact.Split('\n'))
        {
            var line = raw.Trim();
            var schemeEnd = line.IndexOf("://", StringComparison.Ordinal);
            if (schemeEnd <= 0) continue;
            var protocol = line[..schemeEnd].ToLowerInvariant();
            if (subLink && protocol == "vmess" &&
                SubLinkLocal.VmessDisplay(line) is { } vmess)
            {
                var vmessInfo = IsInfoNodeName(vmess.Name);
                var (vRegion, vFlag, vDisplay) = vmessInfo
                    ? ("未知地区", "🌐", vmess.Name)
                    : RegionOf(vmess.Name);
                nodes.Add(new AppState.NodeItem
                {
                    Info = vmessInfo,
                    Id = vmess.Id,
                    GrantNodeId = "",
                    Region = vRegion, Flag = vFlag, Name = vDisplay,
                    Protocol = vmessInfo ? "INFO" : "VMESS",
                    Host = vmess.Host, Port = vmess.Port,
                });
                if (nodes.Count >= 512) break;
                continue;
            }
            var hash = line.IndexOf('#');
            if (hash < 0 && !subLink) continue;
            var name = hash >= 0
                ? Uri.UnescapeDataString(line[(hash + 1)..])
                : "";
            var authority = (hash >= 0
                ? line[(schemeEnd + 3)..hash]
                : line[(schemeEnd + 3)..]).Split('?')[0];
            var at = authority.LastIndexOf('@');
            if (at >= 0) authority = authority[(at + 1)..];
            var hostPort = authority.Split('/')[0];
            var colon = hostPort.LastIndexOf(':');
            var host = colon > 0 ? hostPort[..colon].Trim('[', ']') : hostPort;
            var port = colon > 0 && int.TryParse(hostPort[(colon + 1)..], out var pp) ? pp : 0;
            if (string.IsNullOrWhiteSpace(name))
            {
                // Subscription URIs without a #name are shown under
                // their endpoint (Compose parity); account artifacts
                // keep requiring a name.
                if (!subLink || host.Length == 0) continue;
                name = port > 0 ? $"{host}:{port}" : host;
            }
            var isInfo = IsInfoNodeName(name);
            var (region, flag, display) = isInfo ? ("未知地区", "🌐", name) : RegionOf(name);
            nodes.Add(new AppState.NodeItem
            {
                Info = isInfo,
                Id = Fingerprint(name, protocol, authority),
                GrantNodeId = subLink ? "" : name,
                Region = region, Flag = flag, Name = display,
                Protocol = isInfo ? "INFO" : protocol.ToUpperInvariant(), Host = host, Port = port,
            });
            if (nodes.Count >= 512) break;
        }
        return nodes.GroupBy(n => n.Id).Select(g => g.First()).ToList();
    }

    private static bool IsInfoNodeName(string name) =>
        Regex.IsMatch(name,
            "(剩余流量|已用流量|总流量|流量|套餐到期|到期时间|过期时间|到期|官网|网址|客服|重置)\\s*[:：]|(?i)\\b(?:remaining\\s+traffic|traffic|expire|expiry|expiration|website)\\s*[:：]");

    /// <summary>Display fields from a flow map body
    /// (name: X, type: vless, ...): split on commas outside
    /// quotes/nesting, keep only the display field set. Ported
    /// from PortalParsers.flowMapFields.</summary>
    private static Dictionary<string, string> FlowMapFields(
        string text, HashSet<string> fields)
    {
        var output = new Dictionary<string, string>();
        var depth = 0;
        var inSingle = false;
        var inDouble = false;
        var start = 0;
        void Emit(int end)
        {
            var part = text[start..end];
            var colon = part.IndexOf(':');
            if (colon > 0)
            {
                var key = part[..colon].Trim().Trim('"', '\'');
                if (fields.Contains(key) && !output.ContainsKey(key))
                    output[key] = Unquote(part[(colon + 1)..]);
            }
        }
        for (var i = 0; i < text.Length; i++)
        {
            var c = text[i];
            if (inSingle)
            {
                if (c == '\'') inSingle = false;
            }
            else if (inDouble)
            {
                if (c == '"' && (i == 0 || text[i - 1] != '\\'))
                    inDouble = false;
            }
            else if (c == '\'') inSingle = true;
            else if (c == '"') inDouble = true;
            else if (c is '{' or '[') depth++;
            else if (c is '}' or ']') depth--;
            else if (c == ',' && depth == 0)
            {
                Emit(i);
                start = i + 1;
            }
        }
        Emit(text.Length);
        return output;
    }

    private static string Unquote(string raw)
    {
        var v = raw.Trim();
        if (!v.StartsWith("\"") && !v.StartsWith("'"))
        {
            var hash = v.IndexOf(" #", StringComparison.Ordinal);
            if (hash >= 0) v = v[..hash].Trim();
        }
        if (v.Length >= 2 && v[0] == '"' && v[^1] == '"')
        {
            // YAML double-quoted escapes, in order (the raw-side
            // parser in SubLinkLocal does the same, so display and
            // raw names stay identical).
            var sb = new StringBuilder();
            for (var i = 1; i < v.Length - 1; i++)
            {
                if (v[i] == '\\' && i + 1 < v.Length - 1)
                {
                    var next = v[++i];
                    sb.Append(next switch
                    {
                        'n' => '\n',
                        't' => '\t',
                        _ => next,
                    });
                }
                else sb.Append(v[i]);
            }
            return sb.ToString();
        }
        if (v.Length >= 2 && v[0] == '\'' && v[^1] == '\'')
            return v[1..^1].Replace("''", "'");
        return v;
    }

    private static string Fingerprint(params string[] parts)
    {
        var hash = 0xcbf29ce484222325UL;
        foreach (var part in parts)
        {
            foreach (var ch in part) { hash ^= ch; hash *= 0x100000001b3UL; }
            hash ^= 0x1f; hash *= 0x100000001b3UL;
        }
        return "node-" + hash.ToString("x16");
    }

    private static (string, string, string) RegionOf(string name)
    {
        var map = new (string[] Keys, string Region, string Flag)[]
        {
            (new[]{"日本","东京","大阪","JP","Japan","Tokyo"}, "日本", "🇯🇵"),
            (new[]{"新加坡","SG","Singapore"}, "新加坡", "🇸🇬"),
            (new[]{"香港","HK","Hong Kong"}, "中国香港", "🇭🇰"),
            (new[]{"台湾","台北","TW","Taiwan","Taipei"}, "台湾", "🇹🇼"),
            (new[]{"韩国","首尔","KR","Korea","Seoul"}, "韩国", "🇰🇷"),
            (new[]{"美国","洛杉矶","US","USA","America","Los Angeles"}, "美国", "🇺🇸"),
            (new[]{"澳门","MO","Macau","Macao"}, "澳门", "🇲🇴"),
            (new[]{"英国","伦敦","UK","London"}, "英国", "🇬🇧"),
            (new[]{"德国","法兰克福","DE","Germany"}, "德国", "🇩🇪"),
            (new[]{"加拿大","CA","Canada"}, "加拿大", "🇨🇦"),
            (new[]{"澳大利亚","澳洲","AU","Australia","Sydney"}, "澳大利亚", "🇦🇺"),
        };
        foreach (var (keys, region, flag) in map)
            if (keys.Any(k => name.Contains(k, StringComparison.OrdinalIgnoreCase)))
            {
                var display = name;
                foreach (var k in keys)
                    display = Regex.Replace(display, Regex.Escape(k), "",
                        RegexOptions.IgnoreCase);
                display = Regex.Replace(display, @"^[\s\-·|/]+|[\s\-·|/]+$", "").Trim();
                return (region, flag, display.Length > 0 ? display : name);
            }
        return ("未知地区", "🌐", name);
    }

    private static void ApplyNodes(List<AppState.NodeItem> nodes)
    {
        var state = AppState.Current;
        state.Nodes.Clear();
        state.Nodes.AddRange(nodes);
        var selected = nodes.FirstOrDefault(n =>
                !n.Info && n.Id == SettingsStore.Current.SelectedNodeId)
            ?? nodes.FirstOrDefault(n => !n.Info);
        if (selected != null)
        {
            state.SelectedNodeId = selected.Id;
            state.SelectedNodeName = selected.Name;
            state.SelectedProtocol = selected.Protocol.ToLowerInvariant();
        }
        else
        {
            state.SelectedNodeId = "";
            state.SelectedNodeName = "自动推荐";
            state.SelectedProtocol = "";
        }
    }

    /// <summary>
    /// Apply one fetched subscription artifact: decode the
    /// base64-wrapped form, parse display nodes, retain the
    /// whitelist-filtered raw proxies in memory (SubLinkLocal) and
    /// publish the node list. A link with no nodes, or only
    /// unsupported/info nodes, fails plainly and leaves the
    /// previous identity's nodes and retained credentials untouched
    /// (Compose syncSubLinkLocked keepExisting / ALL_UNSUPPORTED).
    /// </summary>
    private static void ApplySubLinkArtifact(string artifact)
    {
        var decoded = SubLinkLocal.DecodeArtifact(artifact);
        var nodes = ParseNodes(decoded, subLink: true);
        var (connectable, extra) = SubLinkLocal.TryRetain(decoded, nodes);
        if (nodes.Count == 0 && extra.Count == 0)
            throw new InvalidOperationException(
                "这个链接里没有解析出节点，请确认是 Clash 或通用订阅链接。");
        if (connectable == 0)
            throw new InvalidOperationException(
                "订阅里的节点协议暂不支持，暂时不能连接。");
        nodes.AddRange(extra);
        ApplyNodes(nodes);
    }

    // ---------- subscription link ----------
    public static async Task LoginWithSubLinkAsync(string url, CancellationToken ct = default)
    {
        // Compose validateSubLinkUrl parity: https only, http
        // solely for loopback test subscriptions. A stored http
        // link from an older build still syncs; only import is
        // gated. Identity state flips only after the artifact
        // actually produced connectable nodes, so a failed import
        // keeps the previous identity and stored link working.
        if (!Uri.TryCreate(url.Trim(), UriKind.Absolute, out var uri) ||
            !(uri.Scheme == "https" ||
              uri.Scheme == "http" && uri.IsLoopback))
            throw new InvalidOperationException("订阅链接格式不正确。");
        var artifact = await DownloadArtifactAsync(url.Trim(), ct,
            allowAnyOrigin: true);
        ApplySubLinkArtifact(artifact);
        SaveSubLink(url.Trim(), active: true);
        var state = AppState.Current;
        state.AuthKind = "sublink";
        state.Email = "订阅链接";
        state.AccessToken = null;
        state.RefreshToken = null;
        state.AccountId = null;
        state.PlanId = null;
        state.PlanName = "暂无套餐";
        state.PlanState = "—";
        state.TotalGb = 0;
        state.RemainingGb = 0;
        state.Expiry = "—";
        state.SyncState = "已同步";
        state.LastSync = DateTimeOffset.Now;
    }

    // ---------- session restore / sign out ----------
    public static async Task<bool> RestoreAsync(CancellationToken ct = default)
    {
        if (IsLoggedOut()) return false;
        var sub = LoadSubLinkRecord();
        if (sub is { Active: true })
        {
            AppState.Current.AuthKind = "sublink";
            AppState.Current.Email = "订阅链接";
            return true;
        }
        var session = LoadSession();
        if (session == null) return false;
        AppState.Current.Email = session.Email;
        AppState.Current.AccountId = session.AccountId;
        AppState.Current.RefreshToken = session.RefreshToken;
        AppState.Current.AuthKind = session.AuthKind;
        // Web-kind refresh tokens belong to the desktop-login endpoint,
        // never Cognito; until that flow is ported, ask for re-login.
        if (session.AuthKind != "cognito") return false;
        try
        {
            await RefreshAsync(ct);
            SubLinkLocal.Clear();
            return true;
        }
        catch { return false; }
    }

    public static void SignOut()
    {
        try { File.WriteAllText(MarkerFile, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds().ToString()); }
        catch { }
        DeleteQuiet(SessionFile);
        SetSubLinkActive(false);
        SubLinkLocal.Clear();
        var s = AppState.Current;
        s.Email = null; s.AccessToken = null; s.RefreshToken = null; s.AccountId = null;
        s.Nodes.Clear(); s.SyncState = "未同步"; s.LastSync = null;
        s.SelectedNodeId = ""; s.SelectedNodeName = "自动推荐";
        s.SelectedProtocol = "";
        s.PlanName = "暂无套餐"; s.PlanState = "—"; s.TotalGb = 0; s.RemainingGb = 0;
    }

    // ---------- DPAPI store (same dir/entropy/files as Compose) ----------
    private static string StoreDir
    {
        get
        {
            var appData = Environment.GetEnvironmentVariable("APPDATA");
            return !string.IsNullOrEmpty(appData)
                ? Path.Combine(appData, "FlyLink")
                : Path.Combine(Environment.GetFolderPath(
                    Environment.SpecialFolder.UserProfile), ".flylink");
        }
    }
    private static string SessionFile => Path.Combine(StoreDir, "session.dpapi");
    private static string SubLinkFile => Path.Combine(StoreDir, "sub-link.dpapi");
    private static string MarkerFile => Path.Combine(StoreDir, "logged-out.marker");
    private static readonly byte[] Entropy =
        Encoding.UTF8.GetBytes("FlyLinkDesktop secure store v1");

    private sealed record StoredSession(string Email, string AccountId,
        string RefreshToken, string AuthKind);
    private sealed record StoredSubLink(string Url, bool Active);

    private static void SaveSession(string email, string accountId, string refresh, string kind)
    {
        WriteEncrypted(SessionFile, JsonSerializer.Serialize(new
        {
            v = 2, email, accountId, refreshToken = refresh,
            savedAtEpochMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
            rememberMe = true, authKind = kind,
        }));
        DeleteQuiet(MarkerFile);
    }

    private static StoredSession? LoadSession()
    {
        var text = ReadDecrypted(SessionFile);
        if (text == null) return null;
        try
        {
            var root = JsonDocument.Parse(text).RootElement;
            var email = GetStr(root, "email");
            var accountId = GetStr(root, "accountId");
            var refresh = GetStr(root, "refreshToken");
            if (email == null || accountId == null || refresh == null) return null;
            var version = GetLong(root, "v") ?? 1;
            var kind = version == 1 ? "cognito" : GetStr(root, "authKind");
            if (kind is not ("cognito" or "web")) return null;
            return new StoredSession(email, accountId, refresh, kind);
        }
        catch { return null; }
    }

    private static void SaveSubLink(string url, bool active) =>
        WriteEncrypted(SubLinkFile, JsonSerializer.Serialize(new
        {
            v = 1, url,
            savedAtEpochMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(), active,
        }));

    private static StoredSubLink? LoadSubLinkRecord()
    {
        var text = ReadDecrypted(SubLinkFile);
        if (text == null) return null;
        try
        {
            var root = JsonDocument.Parse(text).RootElement;
            var url = GetStr(root, "url");
            if (url == null) return null;
            var active = root.TryGetProperty("active", out var a) &&
                         a.ValueKind == JsonValueKind.True;
            return new StoredSubLink(url, active);
        }
        catch { return null; }
    }

    private static string? LoadSubLink() => LoadSubLinkRecord()?.Url;

    private static void SetSubLinkActive(bool active)
    {
        var record = LoadSubLinkRecord();
        if (record != null) SaveSubLink(record.Url, active);
    }

    private static bool IsLoggedOut() => File.Exists(MarkerFile);

    private static void WriteEncrypted(string file, string text)
    {
        Directory.CreateDirectory(StoreDir);
        var blob = Dpapi(Encoding.UTF8.GetBytes(text), protect: true);
        var tmp = file + ".tmp";
        File.WriteAllBytes(tmp, blob);
        File.Move(tmp, file, overwrite: true);
    }

    private static string? ReadDecrypted(string file)
    {
        try
        {
            if (!File.Exists(file)) return null;
            return Encoding.UTF8.GetString(Dpapi(File.ReadAllBytes(file), protect: false));
        }
        catch { return null; }
    }

    private static void DeleteQuiet(string file)
    {
        try { File.Delete(file); } catch { }
        try { File.Delete(file + ".tmp"); } catch { }
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct DataBlob { public int cbData; public IntPtr pbData; }

    [DllImport("crypt32.dll", CharSet = CharSet.Unicode)]
    private static extern bool CryptProtectData(ref DataBlob dataIn, string? description,
        ref DataBlob entropy, IntPtr reserved, IntPtr prompt, uint flags, ref DataBlob dataOut);
    [DllImport("crypt32.dll", CharSet = CharSet.Unicode)]
    private static extern bool CryptUnprotectData(ref DataBlob dataIn, IntPtr description,
        ref DataBlob entropy, IntPtr reserved, IntPtr prompt, uint flags, ref DataBlob dataOut);
    [DllImport("kernel32.dll")]
    private static extern IntPtr LocalFree(IntPtr memory);

    private static byte[] Dpapi(byte[] input, bool protect)
    {
        var inPtr = Marshal.AllocHGlobal(Math.Max(1, input.Length));
        var entropyPtr = Marshal.AllocHGlobal(Entropy.Length);
        try
        {
            Marshal.Copy(input, 0, inPtr, input.Length);
            Marshal.Copy(Entropy, 0, entropyPtr, Entropy.Length);
            var inBlob = new DataBlob { cbData = input.Length, pbData = inPtr };
            var entropyBlob = new DataBlob { cbData = Entropy.Length, pbData = entropyPtr };
            var outBlob = new DataBlob();
            var ok = protect
                ? CryptProtectData(ref inBlob, "FlyLink session", ref entropyBlob,
                    IntPtr.Zero, IntPtr.Zero, 0x1, ref outBlob)
                : CryptUnprotectData(ref inBlob, IntPtr.Zero, ref entropyBlob,
                    IntPtr.Zero, IntPtr.Zero, 0x1, ref outBlob);
            if (!ok) throw new InvalidOperationException("安全存储不可用。");
            try
            {
                var result = new byte[outBlob.cbData];
                Marshal.Copy(outBlob.pbData, result, 0, outBlob.cbData);
                return result;
            }
            finally { LocalFree(outBlob.pbData); }
        }
        finally { Marshal.FreeHGlobal(inPtr); Marshal.FreeHGlobal(entropyPtr); }
    }

    // ---------- json helpers ----------
    private static string? GetStr(JsonElement root, string name) =>
        root.ValueKind == JsonValueKind.Object && root.TryGetProperty(name, out var v) &&
        v.ValueKind == JsonValueKind.String && !string.IsNullOrWhiteSpace(v.GetString())
            ? v.GetString() : null;

    private static long? GetLong(JsonElement root, string name) =>
        root.ValueKind == JsonValueKind.Object && root.TryGetProperty(name, out var v) &&
        v.ValueKind == JsonValueKind.Number && v.TryGetInt64(out var n) ? n : null;

    private static DateTimeOffset? ParseDate(string? text) =>
        text != null && DateTimeOffset.TryParse(text, CultureInfo.InvariantCulture,
            DateTimeStyles.AssumeUniversal, out var value) ? value : null;
}
