using System.Globalization;
using System.Net;
using System.Net.Http.Headers;
using System.Net.Sockets;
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
    private const string PortalWebOrigin = "https://web.flinkvpn.com";
    private const string CognitoEndpoint = "https://cognito-idp.ap-northeast-1.amazonaws.com/";
    private const string PoolName = "k52Oj4Qhc";
    private const string MainClientId = "bdajqt4ifjkb5cfmlsn9emtv4";
    private const string BootstrapClientId = "2tpmd7u9phuh5bgddibtumeaps";
    private static readonly string[] SubscriptionOrigins =
        { "https://sub.flinkvpn.com", "https://sub.gccwebos.com" };

    private static string Tr(string zh, string en) => SettingsStore.Tr(zh, en);

    private static readonly HttpClient HttpProxy = new(new SocketsHttpHandler
    { AllowAutoRedirect = false, ConnectTimeout = TimeSpan.FromSeconds(15) });
    private static readonly HttpClient HttpDirect = new(new SocketsHttpHandler
    { AllowAutoRedirect = false, ConnectTimeout = TimeSpan.FromSeconds(15), UseProxy = false });

    // Yi 2026-12-23 web-login speedup: a dead system proxy is
    // remembered for 10 minutes so later calls go direct at
    // once instead of paying the proxy timeout every time; the
    // proxy leg itself is capped at 3s (was 20s).
    private static DateTimeOffset _proxyDeadUntil;
    private static bool ProxyRememberedDead =>
        DateTimeOffset.Now < _proxyDeadUntil;

    /// <summary>Proxy leg (3s cap) then direct leg.
    /// <paramref name="credential"/> requests carry a rotating
    /// refresh token / one-time code / single-use challenge
    /// response: they fall back ONLY when the proxy leg provably
    /// never delivered the request (NetPolicy). A proxy-leg
    /// timeout is ambiguous -- the server may already have
    /// rotated the token -- so resubmitting on the direct leg
    /// reads as refresh-token reuse and the backend revokes the
    /// whole session; instead the failure surfaces as a network
    /// error and the proxy is remembered dead so the NEXT attempt
    /// goes direct first. That next attempt (restore backoff,
    /// candidate switch, user retry) does re-present the same
    /// refresh token: if the timed-out leg had in fact rotated
    /// it, the session was already unusable client-side (the
    /// new token never arrived), so the re-presentation adds
    /// no practical loss; if it never arrived, the retry is
    /// what rescues the sign-in. Idempotent reads keep the
    /// always-fallback behaviour.</summary>
    private static async Task<HttpResponseMessage> SendWithFallbackAsync(
        Func<HttpClient, TimeSpan, Task<HttpResponseMessage>> send,
        CancellationToken ct, bool credential = false,
        int directSeconds = 20, string stage = "account.http")
    {
        if (!ProxyRememberedDead)
        {
            try { return await send(HttpProxy, TimeSpan.FromSeconds(3)); }
            catch (OperationCanceledException)
                when (ct.IsCancellationRequested) { throw; }
            catch (Exception ex)
            {
                _proxyDeadUntil = DateTimeOffset.Now.AddMinutes(10);
                if (credential && !NetPolicy.ProvablyNotDelivered(ex))
                    throw NetPolicy.Failure(ex, viaProxy: true, stage);
            }
        }
        try { return await send(HttpDirect, TimeSpan.FromSeconds(directSeconds)); }
        catch (OperationCanceledException)
            when (ct.IsCancellationRequested) { throw; }
        catch (Exception ex)
        {
            throw NetPolicy.Failure(ex, viaProxy: false, stage);
        }
    }

    // ---------- identity generation + restore gate ----------
    // Generation bumps on every identity switch (sign-in, sign-
    // out, web-login start, sublink import, restore start). A
    // refresh captures the generation + presented token; if
    // either changed while it was in flight its result is
    // discarded instead of overwriting the new identity or
    // resurrecting a signed-out session on disk.
    private static int _identityGeneration;
    internal static int IdentityGeneration =>
        Volatile.Read(ref _identityGeneration);
    // Serializes generation bumps against apply segments
    // (ApplyIfCurrent): an in-flight sync/refresh either
    // applies fully before the bump (the identity switch then
    // overwrites/clears it) or sees the new generation inside
    // the lock and discards -- never half-applies across a
    // sign-out/switch running on another thread. No awaits
    // happen inside this lock.
    private static readonly object IdentityGate = new();
    private static int BumpIdentityGeneration()
    {
        lock (IdentityGate)
        {
            // The previous identity's unread count must never
            // light the next identity's (or the signed-out)
            // red dot; the new identity re-queries its own.
            AppState.Current.UnreadCount = null;
            _unreadAuthDead = null;
            // A pending-unsaved rotation belongs to the old
            // identity; never let it steer the next one's
            // refresh (PR #132 review P1).
            _pendingUnsaved = null;
            return Interlocked.Increment(ref _identityGeneration);
        }
    }

    /// <summary>The identity moved on (sign-out / account
    /// switch / restore superseded) while work for the old
    /// identity was in flight; its result was discarded. A
    /// SessionExpiredException so existing dead-credential
    /// handling (TryRefresh -> false) applies, but the message
    /// says the sign-in changed, not that it expired, and
    /// restore must not retry it as a network failure (B2).</summary>
    internal sealed class StaleGenerationException
        : SessionExpiredException
    {
        public StaleGenerationException() : base(Tr(
            "登录状态已变更，请确认当前登录状态后重试。",
            "Your sign-in changed. Check your current sign-in and try again."))
        { }
    }

    internal static bool IsStaleGeneration(Exception ex) =>
        ex is StaleGenerationException;

    private static void ThrowIfStale(int generation)
    {
        if (generation != IdentityGeneration)
            throw new StaleGenerationException();
    }

    /// <summary>Run a state-writing segment only if
    /// <paramref name="generation"/> is still the standing
    /// identity, atomically against generation bumps (B1).</summary>
    private static void ApplyIfCurrent(int generation, Action apply)
    {
        lock (IdentityGate)
        {
            ThrowIfStale(generation);
            apply();
        }
    }

    // Cold-start restore gate: the GUI is clickable before the
    // saved session finishes restoring/syncing. Connect queues
    // behind this gate (showing 恢复中) instead of racing the
    // restore with a half-empty identity. Completed by default;
    // App arms it synchronously before the window activates and
    // completes it once restore+sync settle (before any
    // auto-connect, so that path never waits on itself).
    private static readonly object RestoreGateLock = new();
    private static TaskCompletionSource? _restoreGate;
    public static bool RestorePending
    {
        get { lock (RestoreGateLock) return _restoreGate != null; }
    }
    public static void BeginRestoreGate()
    {
        lock (RestoreGateLock)
            _restoreGate ??= new TaskCompletionSource(
                TaskCreationOptions.RunContinuationsAsynchronously);
    }
    public static void CompleteRestoreGate()
    {
        TaskCompletionSource? gate;
        lock (RestoreGateLock)
        {
            gate = _restoreGate;
            _restoreGate = null;
        }
        gate?.TrySetResult();
    }
    /// <summary>Queue behind an in-flight cold-start restore.
    /// Throws a plain 恢复中 message if restore does not settle
    /// within the budget, rather than connecting half-restored.</summary>
    public static async Task WaitForRestoreGateAsync(
        CancellationToken ct = default)
    {
        Task? gate;
        lock (RestoreGateLock) gate = _restoreGate?.Task;
        if (gate == null) return;
        try
        {
            await gate.WaitAsync(TimeSpan.FromSeconds(45), ct);
        }
        catch (TimeoutException)
        {
            DiagLog.Write("restore.gate", "SESSION_RESTORING");
            throw new InvalidOperationException(Tr(
                "正在恢复登录状态，请稍候再点连接。(SESSION_RESTORING)",
                "Your sign-in is still being restored. Please wait a moment, then tap Connect (SESSION_RESTORING)."));
        }
    }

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
            throw new InvalidOperationException(Tr("动态验证码不正确，请核对后重试。",
                "That two-factor code is not correct. Check it and try again."));
    }

    // ---------- web login (DesktopWebLogin.kt port) ----------
    // Contract 2026-12-22 ("通过 FlinkVPN 登录"): the browser
    // confirms at the Portal, the Portal redirects a one-time code
    // to a loopback listener on this machine, and code + PKCE
    // verifier redeem for the backend's own revocable desktop
    // session (fldt_ access 15min / fldtr_ refresh 30d rotating).
    // No Cognito token crosses on this path; code, state, verifier
    // and tokens live only in memory and are never logged. The
    // backend flag (DESKTOP_WEB_LOGIN_ENABLED) off answers 503 on
    // redeem and the UI says so plainly. The WinUI shell has no
    // isolated-backend mode, so there is no isolation gate to
    // port; if one is added, web login must be blocked there and
    // never pointed at the production Portal.
    private static readonly object WebLoginGate = new();
    private static CancellationTokenSource? _webLoginCts;
    private static TcpListener? _webLoginListener;
    private static readonly Regex WebAccessPattern =
        new("^fldt_[A-Za-z0-9_-]{43}$");
    private static readonly Regex WebRefreshPattern =
        new("^fldtr_[A-Za-z0-9_-]{43}$");

    private sealed record WebSession(string AccessToken, string RefreshToken,
        string AccountId, string Email, DateTimeOffset AccessExpiresAt);

    /// <summary>Open the Portal confirm page via
    /// <paramref name="openUrl"/> and wait for the loopback
    /// callback (5 minutes, cancellable via
    /// <see cref="CancelWebLogin"/>), then redeem and sign in
    /// with authKind=web, remembered by default like the web
    /// sign-in. Throws InvalidOperationException with a
    /// plain-language message on every failure path.</summary>
    public static async Task LoginWithWebAsync(
        Func<string, Task<bool>> openUrl, CancellationToken ct = default)
    {
        CancellationTokenSource attempt;
        lock (WebLoginGate)
        {
            if (_webLoginCts != null)
                throw new InvalidOperationException(Tr(
                    "正在等待网页登录确认，请先在浏览器完成或取消。",
                    "A web sign-in is already waiting. Finish it in the browser or cancel it first."));
            attempt = CancellationTokenSource.CreateLinkedTokenSource(ct);
            _webLoginCts = attempt;
        }
        try
        {
            // Switching identity: revoke any previous web session
            // and drop the in-memory identity before waiting
            // (Compose loginWithWeb). The stored session file is
            // untouched until the new sign-in succeeds, so a
            // failed or cancelled attempt can still restore.
            var previousKind = AppState.Current.AuthKind;
            var previousRefresh = AppState.Current.RefreshToken;
            BumpIdentityGeneration();
            ClearMemoryIdentity();
            if (previousKind == "web" && !string.IsNullOrEmpty(previousRefresh))
                _ = RevokeWebSessionQuietAsync(previousRefresh);

            // 32 random bytes each: state and verifier are both
            // 43-char base64url, inside the PKCE length window.
            var state = B64Url(RandomNumberGenerator.GetBytes(32));
            var verifier = B64Url(RandomNumberGenerator.GetBytes(32));
            var challenge = B64Url(SHA256.HashData(
                Encoding.ASCII.GetBytes(verifier)));
            var listener = new TcpListener(IPAddress.Loopback, 0);
            lock (WebLoginGate) _webLoginListener = listener;
            try
            {
                try { listener.Start(); }
                catch
                {
                    throw new InvalidOperationException(Tr(
                        "本机登录回调监听失败，请重试。",
                        "The local sign-in callback listener failed. Please try again."));
                }
                var port = ((IPEndPoint)listener.LocalEndpoint).Port;
                // State/challenge travel in the hash fragment
                // (never sent to a server; the Portal clears it
                // from the address bar on load).
                var url = $"{PortalWebOrigin}/#portal=desktop-login" +
                    $"&state={state}&challenge={challenge}&port={port}";
                bool opened;
                try { opened = await openUrl(url); }
                catch { opened = false; }
                if (!opened)
                    throw new InvalidOperationException(Tr(
                        "无法打开浏览器，请检查默认浏览器后重试。",
                        "Could not open the browser. Check your default browser and try again."));
                var code = await AwaitWebCallbackAsync(
                    listener, state, attempt.Token);
                // Callback consumed: close the listener before
                // redeeming (Kotlin awaitCode finally).
                try { listener.Stop(); } catch { }
                // Redeem and the /me check deliberately do not take
                // the attempt token (Compose generation check): a
                // cancel landing mid-redeem must still learn the
                // refresh token so the unowned session can be
                // revoked instead of lingering server-side.
                var session = await RedeemWebCodeAsync(
                    code, verifier, state, CancellationToken.None);
                if (attempt.IsCancellationRequested)
                {
                    await RevokeWebSessionQuietAsync(session.RefreshToken);
                    throw WebLoginCancelled();
                }
                var current = AppState.Current;
                current.Email = session.Email;
                current.AccessToken = session.AccessToken;
                _accessTokenExpiresAt = session.AccessExpiresAt;
                current.RefreshToken = session.RefreshToken;
                current.AuthKind = "web";
                string accountId;
                try
                {
                    accountId = await AccountIdAsync(
                        session.AccessToken, CancellationToken.None);
                }
                catch
                {
                    await RevokeWebSessionQuietAsync(session.RefreshToken);
                    ClearMemoryIdentity();
                    throw;
                }
                if (accountId != session.AccountId ||
                    attempt.IsCancellationRequested)
                {
                    await RevokeWebSessionQuietAsync(session.RefreshToken);
                    ClearMemoryIdentity();
                    throw attempt.IsCancellationRequested
                        ? WebLoginCancelled() : Protocol();
                }
                current.AccountId = accountId;
                SaveSession(session.Email, accountId,
                    session.RefreshToken, "web");
                SetSubLinkActive(false);
                SubLinkLocal.Clear();
            }
            finally
            {
                try { listener.Stop(); } catch { }
                lock (WebLoginGate)
                {
                    if (_webLoginListener == listener)
                        _webLoginListener = null;
                }
            }
        }
        catch (OperationCanceledException)
            when (attempt.IsCancellationRequested)
        {
            throw WebLoginCancelled();
        }
        finally
        {
            lock (WebLoginGate)
            {
                if (_webLoginCts == attempt) _webLoginCts = null;
            }
            attempt.Dispose();
        }
    }

    /// <summary>Cancel a waiting web-login attempt; the loopback
    /// listener closes and the wait unblocks.</summary>
    public static void CancelWebLogin()
    {
        CancellationTokenSource? cts;
        TcpListener? listener;
        lock (WebLoginGate)
        {
            cts = _webLoginCts;
            listener = _webLoginListener;
        }
        try { listener?.Stop(); } catch { }
        try { cts?.Cancel(); } catch { }
    }

    private static InvalidOperationException WebLoginCancelled() =>
        new(Tr("已取消网页登录。", "Web sign-in cancelled."));

    private static InvalidOperationException WebLoginTimeout() =>
        new(Tr("网页登录等待超时（5 分钟），请重新点“通过 FlinkVPN 登录”。",
            "Web sign-in timed out (5 minutes). Tap \"Sign in with FlinkVPN\" again."));

    private static void ClearMemoryIdentity()
    {
        var s = AppState.Current;
        s.Email = null;
        s.AccessToken = null;
        _accessTokenExpiresAt = null;
        s.RefreshToken = null;
        s.AccountId = null;
        SubLinkLocal.Clear();
        s.Nodes.Clear();
        s.SelectedNodeId = "";
        s.SelectedNodeName = Tr("自动推荐", "Auto (recommended)");
        SettingsStore.Current.SelectedNodeName = "";
        SettingsStore.Save();
        s.SelectedProtocol = "";
    }

    private static string B64Url(byte[] bytes) =>
        Convert.ToBase64String(bytes).TrimEnd('=')
            .Replace('+', '-').Replace('/', '_');

    /// <summary>Single-use loopback callback: serves only
    /// GET /callback?code=..&amp;state=.., verifies state in
    /// constant time, answers one static page (no script, no
    /// external reference, parameters never echoed), then the
    /// caller closes the listener. Wrong state or a missing code
    /// fails immediately; other paths get a plain 404 and the
    /// wait continues (a favicon probe must not kill a login),
    /// bounded by the stray cap and the 5-minute timeout.</summary>
    private static async Task<string> AwaitWebCallbackAsync(
        TcpListener listener, string expectedState, CancellationToken ct)
    {
        using var timeout =
            CancellationTokenSource.CreateLinkedTokenSource(ct);
        timeout.CancelAfter(TimeSpan.FromMinutes(5));
        var stray = 0;
        while (true)
        {
            TcpClient client;
            try
            {
                client = await listener.AcceptTcpClientAsync(timeout.Token);
            }
            catch (OperationCanceledException)
                when (ct.IsCancellationRequested)
            { throw WebLoginCancelled(); }
            catch (OperationCanceledException)
            { throw WebLoginTimeout(); }
            catch (Exception) when (ct.IsCancellationRequested)
            { throw WebLoginCancelled(); }
            catch
            {
                throw new InvalidOperationException(Tr(
                    "本机登录回调监听失败，请重试。",
                    "The local sign-in callback listener failed. Please try again."));
            }
            using (client)
            {
                (string Path, Dictionary<string, string> Params)? target;
                try
                {
                    target = await ReadCallbackTargetAsync(
                        client, timeout.Token);
                }
                catch (OperationCanceledException)
                    when (ct.IsCancellationRequested)
                { throw WebLoginCancelled(); }
                catch (OperationCanceledException)
                { throw WebLoginTimeout(); }
                if (target == null || target.Value.Path != "/callback")
                {
                    stray++;
                    await RespondCallbackAsync(client, 404,
                        WebLoginPage(success: false));
                    if (stray > 8)
                        throw new InvalidOperationException(Tr(
                            "网页登录回调异常，请重新点“通过 FlinkVPN 登录”。",
                            "The web sign-in callback was abnormal. Tap \"Sign in with FlinkVPN\" again."));
                    continue;
                }
                var parms = target.Value.Params;
                var stateOk = parms.TryGetValue("state", out var gotState) &&
                    CryptographicOperations.FixedTimeEquals(
                        Encoding.UTF8.GetBytes(gotState),
                        Encoding.UTF8.GetBytes(expectedState));
                parms.TryGetValue("code", out var code);
                if (!stateOk || string.IsNullOrWhiteSpace(code) ||
                    code.Length > 512)
                {
                    await RespondCallbackAsync(client, 400,
                        WebLoginPage(success: false));
                    throw new InvalidOperationException(Tr(
                        "网页登录回调校验失败，请重新点“通过 FlinkVPN 登录”。",
                        "The web sign-in callback failed verification. Tap \"Sign in with FlinkVPN\" again."));
                }
                await RespondCallbackAsync(client, 200,
                    WebLoginPage(success: true));
                return code;
            }
        }
    }

    private static async Task<(string Path, Dictionary<string, string> Params)?>
        ReadCallbackTargetAsync(TcpClient client, CancellationToken ct)
    {
        try
        {
            using var readTimeout =
                CancellationTokenSource.CreateLinkedTokenSource(ct);
            readTimeout.CancelAfter(TimeSpan.FromSeconds(5));
            var stream = client.GetStream();
            var buffer = new byte[8192];
            var length = 0;
            var newline = -1;
            while (length < buffer.Length && newline < 0)
            {
                var read = await stream.ReadAsync(
                    buffer.AsMemory(length, buffer.Length - length),
                    readTimeout.Token);
                if (read == 0) break;
                newline = Array.IndexOf(buffer, (byte)'\n', length, read);
                length += read;
            }
            // Request line only, length-capped; headers/body are
            // never read (the callback carries all in the query).
            if (newline < 0) return null;
            var line = Encoding.ASCII.GetString(buffer, 0, newline)
                .TrimEnd('\r');
            return ParseCallbackTarget(line);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        { throw; }
        catch
        {
            // A stray/slow client is a 404, not a failed login;
            // the overall timeout token still bounds the wait
            // because AcceptTcpClientAsync observes it next round.
            return null;
        }
    }

    /// <summary>"GET /callback?code=..&amp;state=.. HTTP/1.1"
    /// to path + decoded query params; null on anything else.</summary>
    private static (string Path, Dictionary<string, string> Params)?
        ParseCallbackTarget(string? line)
    {
        if (string.IsNullOrEmpty(line)) return null;
        var parts = line.Split(' ');
        if (parts.Length < 2 || parts[0] != "GET") return null;
        var target = parts[1];
        var queryAt = target.IndexOf('?');
        var path = queryAt >= 0 ? target[..queryAt] : target;
        var query = queryAt >= 0 ? target[(queryAt + 1)..] : "";
        var parms = new Dictionary<string, string>();
        foreach (var pair in query.Split('&'))
        {
            if (pair.Length == 0) continue;
            var eq = pair.IndexOf('=');
            var key = eq >= 0 ? pair[..eq] : pair;
            var value = eq >= 0 ? pair[(eq + 1)..] : "";
            try { parms[key] = WebUtility.UrlDecode(value); }
            catch { return null; }
        }
        return (path, parms);
    }

    private static async Task RespondCallbackAsync(
        TcpClient client, int status, string page)
    {
        try
        {
            var body = Encoding.UTF8.GetBytes(page);
            var reason = status switch
            {
                200 => "OK",
                400 => "Bad Request",
                _ => "Not Found",
            };
            var head = Encoding.ASCII.GetBytes(
                $"HTTP/1.1 {status} {reason}\r\n" +
                "Content-Type: text/html; charset=utf-8\r\n" +
                $"Content-Length: {body.Length}\r\n" +
                "Cache-Control: no-store\r\n" +
                "Content-Security-Policy: default-src 'none'\r\n" +
                "X-Content-Type-Options: nosniff\r\n" +
                "Referrer-Policy: no-referrer\r\n" +
                "Connection: close\r\n\r\n");
            var stream = client.GetStream();
            await stream.WriteAsync(head);
            await stream.WriteAsync(body);
            await stream.FlushAsync();
        }
        catch { /* browser already gone; login outcome stands */ }
    }

    // Static page: no script, no external reference, and the
    // callback parameters are never echoed back.
    private static string WebLoginPage(bool success) =>
        "<!doctype html><html lang=\"" + Tr("zh-CN", "en") +
        "\"><head><meta charset=\"utf-8\"><title>FlinkVPN</title>" +
        "</head><body><h1>" +
        (success
            ? Tr("登录成功", "Signed in")
            : Tr("登录未完成", "Sign-in not completed")) +
        "</h1><p>" +
        (success
            ? Tr("请回到 FlinkVPN 桌面客户端继续，这个页面可以关掉了。",
                "Return to the FlinkVPN desktop app to continue. You can close this page.")
            : Tr("请回到 FlinkVPN 桌面客户端，重新点“通过 FlinkVPN 登录”。",
                "Return to the FlinkVPN desktop app and tap \"Sign in with FlinkVPN\" again.")) +
        "</p></body></html>";

    private static async Task<WebSession> RedeemWebCodeAsync(
        string code, string verifier, string state, CancellationToken ct)
    {
        var root = await DesktopLoginPostAsync("/desktop-login/redeem",
            new { code, codeVerifier = verifier, state },
            Tr("网页登录已失效，请重新点“通过 FlinkVPN 登录”。",
                "This web sign-in has expired. Tap \"Sign in with FlinkVPN\" again."),
            ct);
        var accountId = GetStr(root, "accountId") ?? throw Protocol();
        var email = GetStr(root, "email");
        if (email == null || !email.Contains('@')) throw Protocol();
        var (access, refresh, expiresAt) = ParseWebTokens(root);
        return new WebSession(access, refresh, accountId, email,
            expiresAt);
    }

    /// <summary>Parse + validate a web token pair. Pure: the
    /// expiry is returned, NOT stamped into
    /// _accessTokenExpiresAt here -- a refresh/redeem result
    /// that turns out to belong to a superseded identity must
    /// not overwrite the standing identity's expiry (B2).
    /// Callers stamp it only when applying under the identity
    /// generation check.</summary>
    private static (string, string, DateTimeOffset) ParseWebTokens(
        JsonElement root)
    {
        var access = GetStr(root, "accessToken");
        var refresh = GetStr(root, "refreshToken");
        var expires = GetLong(root, "expiresInSeconds") ?? 0;
        // Contract shapes: fldt_<43 b64url> / fldtr_<43 b64url>,
        // access 15min (+ clock-skew allowance). Anything else is
        // not a desktop session this client will store or present.
        if (access == null || !WebAccessPattern.IsMatch(access) ||
            refresh == null || !WebRefreshPattern.IsMatch(refresh) ||
            expires <= 0 || expires > 20 * 60)
            throw Protocol();
        // Opaque fldt_ token: remember when it dies so the
        // connect chain can refresh before presenting it
        // (Yi 2026-12-26 login-expired on connect).
        return (access, refresh,
            DateTimeOffset.UtcNow.AddSeconds(expires));
    }

    /// <summary>Best-effort server revoke of a web session; never
    /// blocks or fails local sign-out.</summary>
    private static async Task RevokeWebSessionQuietAsync(string refreshToken)
    {
        try
        {
            await DesktopLoginPostAsync("/desktop-login/revoke",
                new { refreshToken },
                Tr("登录已过期，请重新登录。",
                    "Your sign-in has expired. Please sign in again."),
                CancellationToken.None, invalidIsSessionExpired: true);
        }
        catch { /* best-effort only */ }
    }

    /// <summary>POST /api/write/v1/desktop-login/* with no
    /// Authorization header and no cookie: the one-time code /
    /// refresh token in the body is the credential.</summary>
    private static async Task<JsonElement> DesktopLoginPostAsync(
        string suffix, object body, string invalidMessage,
        CancellationToken ct, bool invalidIsSessionExpired = false)
    {
        async Task<HttpResponseMessage> Send(HttpClient client, TimeSpan budget)
        {
            using var req = new HttpRequestMessage(HttpMethod.Post,
                ApiOrigin + "/api/write/v1" + suffix);
            req.Headers.Accept.Add(
                new MediaTypeWithQualityHeaderValue("application/json"));
            req.Headers.CacheControl =
                new CacheControlHeaderValue { NoStore = true };
            req.Content = new StringContent(
                JsonSerializer.Serialize(body),
                Encoding.UTF8, "application/json");
            using var timeout =
                CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeout.CancelAfter(budget);
            return await client.SendAsync(req, timeout.Token);
        }
        // Credential request: direct fallback only when the
        // proxy leg provably never delivered the one-time code /
        // refresh token (see SendWithFallbackAsync).
        var resp = await SendWithFallbackAsync(Send, ct,
            credential: true, stage: "desktop-login");
        using (resp)
        {
            var text = await resp.Content.ReadAsStringAsync(ct);
            if (text.Length > 65_536) throw Protocol();
            var status = (int)resp.StatusCode;
            if (status is >= 200 and < 300)
            {
                try
                {
                    return JsonDocument.Parse(text).RootElement.Clone();
                }
                catch
                {
                    return JsonDocument.Parse("{}").RootElement.Clone();
                }
            }
            // The backend deliberately does not distinguish why a
            // code/refresh was rejected; neither do we.
            if (status is 400 or 401)
            {
                if (invalidIsSessionExpired)
                    throw new SessionExpiredException();
                throw new InvalidOperationException(invalidMessage);
            }
            if (status == 429)
                throw new InvalidOperationException(Tr(
                    "操作太频繁，请稍后再试。",
                    "Too many attempts. Please try again later."));
            // Flag off (desktop_login_unavailable) or backend
            // down: say the feature is not available yet, plainly.
            if (status == 503)
                throw new InvalidOperationException(Tr(
                    "网页登录暂未开启，请先用邮箱和密码登录。",
                    "Web sign-in is not available yet. Please sign in with email and password."));
            if (status >= 500)
                throw new InvalidOperationException(Tr(
                    "服务暂时不可用，请稍后重试。",
                    "The service is temporarily unavailable. Try again later."));
            throw Protocol();
        }
    }

    private static async Task<LoginResult> OutcomeAsync(JsonElement response,
        string email, bool remember, CancellationToken ct)
    {
        if (response.TryGetProperty("AuthenticationResult", out var auth))
        {
            var access = GetStr(auth, "AccessToken") ?? throw Protocol();
            var refresh = GetStr(auth, "RefreshToken");
            var previousKind = AppState.Current.AuthKind;
            var previousRefresh = AppState.Current.RefreshToken;
            BumpIdentityGeneration();
            AppState.Current.Email = email;
            AppState.Current.AccessToken = access;
            _accessTokenExpiresAt = JwtExpiry(access);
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
            AppState.Current.SelectedNodeName = Tr("自动推荐", "Auto (recommended)");
            SettingsStore.Current.SelectedNodeName = "";
            SettingsStore.Save();
            AppState.Current.SelectedProtocol = "";
            if (previousKind == "web" &&
                !string.IsNullOrEmpty(previousRefresh) &&
                previousRefresh != refresh)
                _ = RevokeWebSessionQuietAsync(previousRefresh);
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
        async Task<HttpResponseMessage> Send(HttpClient client, TimeSpan budget)
        {
            using var req = new HttpRequestMessage(HttpMethod.Post, CognitoEndpoint);
            req.Headers.Add("X-Amz-Target", $"AWSCognitoIdentityProviderService.{action}");
            req.Headers.CacheControl = new CacheControlHeaderValue { NoStore = true };
            req.Content = new StringContent(JsonSerializer.Serialize(body),
                Encoding.UTF8, "application/x-amz-json-1.1");
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeout.CancelAfter(budget);
            return await client.SendAsync(req, timeout.Token);
        }
        // Credential request (SRP challenge response / refresh
        // token): no direct-leg resubmission after an ambiguous
        // proxy-leg failure.
        var resp = await SendWithFallbackAsync(Send, ct,
            credential: true, stage: "cognito");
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
        new(Tr("服务器返回了无法识别的数据，请稍后重试。",
            "The server returned data we could not read. Try again later."));

    private static InvalidOperationException LoginFailure(JsonElement root,
        bool sessionContext = false)
    {
        var type = GetStr(root, "__type") ?? "";
        if (type.Contains("TooManyRequests") || type.Contains("LimitExceeded") ||
            type.Contains("TooManyFailedAttempts"))
            return new InvalidOperationException(Tr("操作太频繁，请稍后再试。",
                "Too many attempts. Please try again later."));
        if (type.Contains("UserNotConfirmed"))
            return new InvalidOperationException(Tr("邮箱尚未验证，请先在用户中心完成注册验证。",
                "This email is not verified yet. Finish registration in the user center first."));
        if (type.Contains("CodeMismatch") || type.Contains("ExpiredCode"))
            return new InvalidOperationException(Tr("动态验证码不正确或已过期，请重试。",
                "That two-factor code is wrong or expired. Try again."));
        if (sessionContext && (type.Contains("NotAuthorized") || type.Contains("UserNotFound")))
            return new InvalidOperationException(Tr("登录已过期，请重新登录。",
                "Your sign-in has expired. Please sign in again."));
        if (type.Contains("NotAuthorized") || type.Contains("UserNotFound"))
            return new InvalidOperationException(Tr("邮箱或密码不正确，请核对后重试。",
                "Email or password is not correct. Check them and try again."));
        // Unknown Cognito type: log the code locally, show plain
        // language only (raw English exception names used to
        // reach the login page verbatim).
        DiagLog.Write("cognito.login",
            type.Split('#').LastOrDefault() ?? "unknown");
        return new InvalidOperationException(Tr(
            "登录失败，请稍后重试。",
            "Sign-in failed. Please try again later."));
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
        && PadHex("ff") == "00ff"
        && WebLoginSelfTest()
        && TokenFreshnessSelfTest()
        && RestoreGateSelfTest()
        && GenerationSelfTest()
        && UnreadSelfTest()
        && RefreshLockSelfTest()
        && PendingUnsavedSelfTest()
        && NetPolicy.SelfTest();

    /// <summary>Offline cross-process refresh-lock check: a
    /// second holder times out while the first holds the
    /// named mutex, and succeeds after release. Unique name
    /// so it never contends with a running app instance.</summary>
    private static bool RefreshLockSelfTest() =>
        Task.Run(RefreshLockSelfTestCore)
            .GetAwaiter().GetResult();

    private static bool RefreshLockSelfTestCore()
    {
        var name = "Local\\FlyLinkDesktop.RefreshSelfTest." +
            Guid.NewGuid().ToString("N");
        using var entered = new ManualResetEventSlim(false);
        using var release = new ManualResetEventSlim(false);
        var first = WithRefreshProcessLockAsync(
            name, TimeSpan.FromSeconds(10), async () =>
            {
                entered.Set();
                await Task.Run(() => release.Wait(
                    TimeSpan.FromSeconds(10)));
            });
        if (!entered.Wait(TimeSpan.FromSeconds(10)))
            return false;
        var timedOut = false;
        try
        {
            WithRefreshProcessLockAsync(
                name, TimeSpan.FromMilliseconds(300),
                () => Task.CompletedTask)
                .GetAwaiter().GetResult();
        }
        catch (InvalidOperationException) { timedOut = true; }
        release.Set();
        first.GetAwaiter().GetResult();
        var reacquired = false;
        WithRefreshProcessLockAsync(
            name, TimeSpan.FromSeconds(10), () =>
            {
                reacquired = true;
                return Task.CompletedTask;
            }).GetAwaiter().GetResult();
        return timedOut && reacquired;
    }

    /// <summary>Offline check for the pending-unsaved retry
    /// decision (PR #132 review P1): after a rotation whose
    /// save failed, the file still holds the OLD token; the
    /// retry must present the in-memory new token, never
    /// adopt the stored old one back (past the backend's
    /// 120s prev-grace that re-presentation revokes the
    /// session). Also pins: identity fields missing in
    /// memory must not stale-fail the pending retry, email
    /// identity compare is case-insensitive, and a third
    /// token appearing in the file (another process wrote
    /// since the failure) hands control back to the normal
    /// adopt / identity-changed rules.</summary>
    private static bool PendingUnsavedSelfTest()
    {
        var oldStored = new StoredSession(
            "User@Example.com", "acct-1", "old-token", "web");
        // Save failed: file = old, memory = new (pending).
        if (DecideStoredRefresh("new-token", oldStored,
                "user@example.com", "acct-1", "web",
                pendingToken: "new-token",
                pendingPreviousStoredToken: "old-token")
            != StoredRefreshDecision.PendingUnsavedRetry)
            return false;
        // Identity missing in memory: still the pending
        // retry, not a stale-generation dead end.
        if (DecideStoredRefresh("new-token", oldStored,
                null, null, "web",
                pendingToken: "new-token",
                pendingPreviousStoredToken: "old-token")
            != StoredRefreshDecision.PendingUnsavedRetry)
            return false;
        // No pending marker: stored rotation is adopted,
        // email case difference is the same identity.
        if (DecideStoredRefresh("old-token",
                oldStored with { RefreshToken = "rotated" },
                "USER@example.com", "acct-1", "web",
                pendingToken: null,
                pendingPreviousStoredToken: null)
            != StoredRefreshDecision.AdoptStored)
            return false;
        // No pending marker, different account: stale.
        if (DecideStoredRefresh("old-token",
                oldStored with
                {
                    RefreshToken = "rotated",
                    AccountId = "acct-2",
                },
                "user@example.com", "acct-1", "web",
                pendingToken: null,
                pendingPreviousStoredToken: null)
            != StoredRefreshDecision.IdentityChanged)
            return false;
        // Pending, but a third token landed in the file
        // since the failure (another process wrote): do
        // not steamroll it with the pending save.
        if (DecideStoredRefresh("new-token",
                oldStored with { RefreshToken = "third" },
                "user@example.com", "acct-1", "web",
                pendingToken: "new-token",
                pendingPreviousStoredToken: "old-token")
            != StoredRefreshDecision.AdoptStored)
            return false;
        if (DecideStoredRefresh("new-token",
                oldStored with
                {
                    RefreshToken = "third",
                    AccountId = "acct-2",
                },
                "user@example.com", "acct-1", "web",
                pendingToken: "new-token",
                pendingPreviousStoredToken: "old-token")
            != StoredRefreshDecision.IdentityChanged)
            return false;
        // File already holds the presented token: normal.
        return DecideStoredRefresh("new-token",
                oldStored with { RefreshToken = "new-token" },
                "user@example.com", "acct-1", "web",
                pendingToken: "new-token",
                pendingPreviousStoredToken: "old-token")
            == StoredRefreshDecision.PendingUnsavedRetry
            && DecideStoredRefresh("same",
                oldStored with { RefreshToken = "same" },
                "user@example.com", "acct-1", "web",
                pendingToken: null,
                pendingPreviousStoredToken: null)
            == StoredRefreshDecision.PresentMemory;
    }

    /// <summary>Offline restore-gate check: connect queues
    /// while the gate is armed and proceeds once it completes;
    /// an unarmed gate never blocks.</summary>
    private static bool RestoreGateSelfTest() =>
        // Off the UI thread: FLINK_SELFTEST runs on it, and a
        // synchronous Wait there starves the very continuations
        // being waited on (CI selftest-exit=3).
        Task.Run(RestoreGateSelfTestCore).GetAwaiter().GetResult();

    private static bool RestoreGateSelfTestCore()
    {
        CompleteRestoreGate();
        if (RestorePending) return false;
        BeginRestoreGate();
        if (!RestorePending) return false;
        var waiter = WaitForRestoreGateAsync();
        if (waiter.IsCompleted) return false;
        CompleteRestoreGate();
        if (!waiter.Wait(TimeSpan.FromSeconds(5))) return false;
        return !RestorePending &&
            WaitForRestoreGateAsync().IsCompleted;
    }

    /// <summary>Offline B1/B2 generation checks: a stale
    /// generation's apply segment never runs and fails as a
    /// stale-generation (session-expired family, so refresh
    /// callers see failure, not fake success); the standing
    /// generation applies; parsing web tokens does not stamp
    /// the global expiry (a discarded rotation cannot
    /// overwrite the standing identity's); restore failure
    /// classification keeps stale/rate-limit/protocol out of
    /// the network-retry bucket. Runs before any identity is
    /// established (FLINK_SELFTEST exits before restore), so
    /// bumping the generation here is inert.</summary>
    private static bool GenerationSelfTest()
    {
        var stale = IdentityGeneration;
        BumpIdentityGeneration();
        var applied = false;
        try
        {
            ApplyIfCurrent(stale, () => applied = true);
            return false; // stale apply must throw, not succeed
        }
        catch (StaleGenerationException ex)
        {
            if (applied || ex is not SessionExpiredException ||
                !IsStaleGeneration(ex) ||
                ex.Message.Contains("登录已过期") ||
                ex.Message.Contains("sign-in has expired"))
                return false;
        }
        ApplyIfCurrent(IdentityGeneration, () => applied = true);
        if (!applied) return false;
        var sentinel = DateTimeOffset.UtcNow.AddHours(1);
        _accessTokenExpiresAt = sentinel;
        var root = JsonDocument.Parse(
            "{\"accessToken\":\"fldt_" + new string('a', 43) +
            "\",\"refreshToken\":\"fldtr_" + new string('b', 43) +
            "\",\"expiresInSeconds\":900}").RootElement;
        var (_, _, expiry) = ParseWebTokens(root);
        if (_accessTokenExpiresAt != sentinel ||
            expiry <= DateTimeOffset.UtcNow.AddMinutes(14))
            return false;
        _accessTokenExpiresAt = null;
        return ClassifyRestoreFailure(
                new StaleGenerationException())
            == (RestoreFailure.Superseded, false)
            && ClassifyRestoreFailure(new InvalidOperationException(
                Tr("操作太频繁，请稍后再试。",
                    "Too many attempts. Please try again later.")))
            == (RestoreFailure.Service, false)
            && ClassifyRestoreFailure(new InvalidOperationException(
                Tr("服务暂时不可用，请稍后重试。",
                    "The service is temporarily unavailable. Try again later.")))
            == (RestoreFailure.Service, true)
            && ClassifyRestoreFailure(Protocol())
            == (RestoreFailure.Service, false)
            && ClassifyRestoreFailure(new InvalidOperationException(
                NetPolicy.Describe(NetPolicy.FailureKind.Timeout)))
            == (RestoreFailure.Network, true);
    }

    /// <summary>Offline check for connect-chain token freshness:
    /// JWT exp parsing and the refresh-early window. No network.</summary>
    private static bool TokenFreshnessSelfTest()
    {
        // {"exp":1893456000} = 2030-01-01T00:00:00Z
        var jwt = "e30.eyJleHAiOjE4OTM0NTYwMDB9.sig";
        if (JwtExpiry(jwt) !=
            DateTimeOffset.FromUnixTimeSeconds(1893456000))
            return false;
        if (JwtExpiry("fldt_opaque") != null) return false;
        if (JwtExpiry(null) != null) return false;
        var now = DateTimeOffset.FromUnixTimeSeconds(1893456000);
        return AccessTokenNeedsRefresh(null, now)
            && AccessTokenNeedsRefresh(now.AddSeconds(30), now)
            && !AccessTokenNeedsRefresh(now.AddMinutes(10), now);
    }

    /// <summary>Offline known-answer check for the web-login
    /// port: RFC 7636 S256 vector, base64url length, token
    /// shapes, callback request-line parsing. No network.</summary>
    private static bool WebLoginSelfTest()
    {
        var challenge = B64Url(SHA256.HashData(Encoding.ASCII.GetBytes(
            "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk")));
        if (challenge != "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM")
            return false;
        if (B64Url(new byte[32]).Length != 43) return false;
        if (!WebAccessPattern.IsMatch("fldt_" + new string('a', 43)))
            return false;
        if (WebAccessPattern.IsMatch("fldt_" + new string('a', 42)))
            return false;
        if (!WebRefreshPattern.IsMatch("fldtr_" + new string('-', 43)))
            return false;
        var target = ParseCallbackTarget(
            "GET /callback?code=abc&state=xyz HTTP/1.1");
        return target != null && target.Value.Path == "/callback" &&
            target.Value.Params["code"] == "abc" &&
            target.Value.Params["state"] == "xyz" &&
            ParseCallbackTarget("GET /favicon.ico HTTP/1.1")?.Path ==
                "/favicon.ico" &&
            ParseCallbackTarget("POST /callback HTTP/1.1") == null &&
            ParseCallbackTarget(null) == null;
    }

    // ---------- Portal sync ----------
    // SyncState values ("已同步"/"未同步", plus AccountPage's
    // "同步中"/"同步失败") are internal logic keys, not display
    // text: AccountPage compares SyncState == "已同步". Keep
    // them Chinese here; the display layer localizes the badge.
    // Global sync merge: timer, pages, restore and the connect
    // chain all funnel into one in-flight sync instead of racing
    // duplicate portal reads (and duplicate refreshes) against
    // each other. Same-generation callers share the outcome;
    // one caller's cancellation does not kill the shared run.
    // A caller arriving after an identity switch while the old
    // identity's sync is still in flight does NOT share that
    // result: it waits for the old flight to settle, then
    // re-runs for the standing identity (B1).
    private static readonly SingleFlight SyncFlight = new();

    public static async Task SyncAsync(CancellationToken ct = default)
    {
        for (var waits = 0; ; waits++)
        {
            var generation = IdentityGeneration;
            var (flight, sameGeneration) = SyncFlight.Run(
                generation, () => SyncCoreAsync(generation));
            if (sameGeneration)
            {
                await flight.WaitAsync(ct);
                return;
            }
            // Another identity's sync is in flight; its outcome
            // (success or failure) is not ours. Wait it out,
            // then loop to start/join the standing identity's.
            try { await flight.WaitAsync(ct); }
            catch (OperationCanceledException)
                when (ct.IsCancellationRequested) { throw; }
            catch { /* old identity's failure, not ours */ }
            if (waits >= 4) throw new StaleGenerationException();
        }
    }

    private static async Task SyncCoreAsync(int generation)
    {
        var ct = CancellationToken.None;
        var state = AppState.Current;
        ThrowIfStale(generation);
        if (state.AuthKind == "sublink")
        {
            var link = LoadSubLink() ?? throw new InvalidOperationException(Tr("订阅链接不存在，请重新登录。",
                "No subscription link is saved. Please sign in again."));
            var artifact = await DownloadArtifactAsync(link, ct,
                allowAnyOrigin: true);
            ApplyIfCurrent(generation, () =>
            {
                ApplySubLinkArtifact(artifact);
                state.SyncState = "已同步";
                state.LastSync = DateTimeOffset.Now;
            });
            return;
        }
        if (string.IsNullOrEmpty(state.AccessToken) &&
            string.IsNullOrEmpty(state.RefreshToken))
            throw new InvalidOperationException(Tr("请先登录。", "Please sign in first."));
        // Freshness before sync: presenting a dead access token
        // first and refreshing on the 401 doubled the round trips
        // and raced the connect chain's own refresh. A dead
        // refresh credential surfaces as 登录已过期 here; a
        // superseded identity surfaces as 登录状态已变更.
        if (!await EnsureAccessTokenFreshAsync(ct) ||
            string.IsNullOrEmpty(state.AccessToken))
        {
            ThrowIfStale(generation);
            throw new SessionExpiredException();
        }
        try { await SyncPortalAsync(ct, generation); }
        catch (StaleGenerationException) { throw; }
        catch (SessionExpiredException)
        {
            ThrowIfStale(generation);
            if (string.IsNullOrEmpty(state.RefreshToken)) throw;
            await RefreshAsync(ct, force: true);
            await SyncPortalAsync(ct, generation);
        }
        ApplyIfCurrent(generation, () =>
        {
            state.SyncState = "已同步";
            state.LastSync = DateTimeOffset.Now;
        });
    }

    /// <summary>True when the last successful sync is old enough
    /// that the connect chain should sync before granting
    /// (plan/node changes made elsewhere, cold start).</summary>
    public static bool SyncIsStale =>
        AppState.Current.LastSync == null ||
        DateTimeOffset.Now - AppState.Current.LastSync.Value >
            TimeSpan.FromMinutes(10) ||
        AppState.Current.Nodes.All(n => n.Info);

    internal class SessionExpiredException : Exception
    {
        public SessionExpiredException() : base(Tr("登录已过期，请重新登录。",
            "Your sign-in has expired. Please sign in again.")) { }
        protected SessionExpiredException(string message)
            : base(message) { }
    }

    /// <summary>Portal reads for one identity generation.
    /// Every write to shared state goes through ApplyIfCurrent:
    /// if the identity switched while reads were in flight,
    /// the old account's id/plan/nodes are discarded with a
    /// StaleGenerationException instead of landing on the
    /// signed-out / new account's UI (B1).</summary>
    private static async Task SyncPortalAsync(CancellationToken ct,
        int generation)
    {
        var state = AppState.Current;
        ThrowIfStale(generation);
        var token = state.AccessToken!;
        var knownAccountId = state.AccountId;
        // Parallel first sync (Yi speedup): independent reads
        // race together instead of queueing behind each other.
        var accountTask = knownAccountId == null
            ? AccountIdAsync(token, ct)
            : Task.FromResult(knownAccountId);
        var entitlementsTask = GetAsync("/api/read/v1/me/entitlements", token, ct);
        var usageTask = GetAsync("/api/read/v1/me/usage", token, ct);
        var requestsTask = GetAsync("/api/read/v1/me/subscription/requests", token, ct);
        var accountId = await accountTask;
        var entitlements = await entitlementsTask;
        string? usage = null;
        try { usage = await usageTask; }
        catch (SessionExpiredException) { throw; }
        catch { /* plan still renders with honest usage */ }
        ApplyIfCurrent(generation, () =>
        {
            state.AccountId = accountId;
            ApplySubscription(entitlements, usage);
        });

        var requests = await requestsTask;
        var (url, planId) = ParseDelivery(requests);
        if (url == null)
        {
            // The PlanId fallback must be this identity's, not
            // a successor's.
            ThrowIfStale(generation);
            planId ??= state.PlanId;
            if (planId == null) return;
            url = await GenerateSubscriptionUrlAsync(token, planId, ct);
            if (url == null) return;
        }
        var artifact = await DownloadArtifactAsync(url, ct);
        var nodes = ParseNodes(artifact);
        ApplyIfCurrent(generation, () => ApplyNodes(nodes));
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

    // Refresh single-flight across sync, restore and the
    // connect chain: refresh tokens rotate, and two concurrent
    // refreshes presenting the same token look like reuse to
    // the backend (which revokes the session). Same-generation
    // callers coalesce onto one flight and share its outcome;
    // the flight itself is not cancellable by any one caller
    // (its legs are budget-bounded), so a caller going away
    // cannot strand the others mid-rotation. A caller from a
    // newer identity waits out the old flight, then refreshes
    // its own credential instead of inheriting the old
    // identity's discard/failure (B1/B2).
    private static readonly SingleFlight RefreshFlight = new();

    private static async Task RefreshAsync(CancellationToken ct,
        bool force = false)
    {
        // The refresh is for the identity standing at call
        // time. A waiter that arrived after a switch re-runs
        // for its own (call-time) identity; if the identity
        // switches again while waiting, fail stale instead of
        // presenting the successor's credential unasked.
        var callGeneration = IdentityGeneration;
        for (var waits = 0; ; waits++)
        {
            var generation = IdentityGeneration;
            if (generation != callGeneration)
                throw new StaleGenerationException();
            var (flight, sameGeneration) = RefreshFlight.Run(
                generation,
                () => RefreshCoreAsync(generation, force));
            if (sameGeneration)
            {
                await flight.WaitAsync(ct);
                return;
            }
            try { await flight.WaitAsync(ct); }
            catch (OperationCanceledException)
                when (ct.IsCancellationRequested) { throw; }
            catch { /* old identity's outcome, not ours */ }
            if (waits >= 4) throw new StaleGenerationException();
        }
    }

    // Cross-process refresh mutex (Yi 2026-12-30 recurrence):
    // the single-flight above only serializes ONE process.
    // A self-update relaunch / watchdog can leave two desktop
    // processes sharing the same DPAPI session file; each
    // presenting the same rotating refresh token reads as
    // reuse to the backend, which revokes the whole session
    // ("登录已过期" on connect while cached account state
    // still looks fine). The named mutex serializes refresh
    // across processes, and inside it the session file is
    // re-read so a rotation the other process already landed
    // is adopted instead of re-presenting the dead token.
    // A Mutex is thread-affine and async continuations hop
    // threads, so a dedicated thread owns it for the whole
    // refresh and blocks until the work finishes.
    private const string RefreshMutexName =
        "Local\\FlyLinkDesktop.Refresh";

    // Pending-unsaved rotation (PR #132 review P1): the
    // rotation landed server-side and in memory, but saving
    // it to the DPAPI file failed, so the file still holds
    // the OLD token. Without this marker the retry's
    // session re-read sees stored != presented, adopts the
    // old token back over the new one and re-presents it:
    // inside the backend's 120s prev-grace that survives,
    // past it the re-presentation is reuse and revokes the
    // whole session -- the exact incident this PR fixes.
    // While the marker stands, a retry presenting the
    // marked token skips adoption and first re-saves the
    // in-memory token. PreviousStoredToken pins what the
    // file held at failure time: if a third token has
    // landed since (another process wrote), the marker no
    // longer steers and the normal adopt / identity rules
    // decide. Cleared on a verified save and on every
    // identity-generation bump.
    private sealed record PendingUnsavedRefresh(
        int Generation, string RefreshToken,
        string? PreviousStoredToken,
        string? Email, string? AccountId, string AuthKind);
    private static PendingUnsavedRefresh? _pendingUnsaved;

    internal enum StoredRefreshDecision
    {
        PresentMemory,
        AdoptStored,
        IdentityChanged,
        PendingUnsavedRetry,
    }

    /// <summary>Decide what the session-file re-read means
    /// for this refresh. Pure logic (self-tested offline);
    /// the caller performs the adopt / save / throw.</summary>
    private static StoredRefreshDecision DecideStoredRefresh(
        string presented, StoredSession? stored,
        string? stateEmail, string? stateAccountId,
        string stateAuthKind,
        string? pendingToken,
        string? pendingPreviousStoredToken)
    {
        if (pendingToken != null && pendingToken == presented &&
            (stored == null ||
             stored.RefreshToken == presented ||
             stored.RefreshToken == pendingPreviousStoredToken))
            return StoredRefreshDecision.PendingUnsavedRetry;
        if (stored == null ||
            stored.RefreshToken == presented)
            return StoredRefreshDecision.PresentMemory;
        // Email identity is case-insensitive; account id and
        // auth kind are exact. Missing in-memory identity
        // cannot prove sameness, so it reads as changed
        // (the pending-retry branch above is the escape for
        // the save-failed case, where identity is recovered
        // from the marker / stored record instead).
        if (!string.Equals(stored.Email, stateEmail,
                StringComparison.OrdinalIgnoreCase) ||
            stored.AccountId != stateAccountId ||
            stored.AuthKind != stateAuthKind)
            return StoredRefreshDecision.IdentityChanged;
        return StoredRefreshDecision.AdoptStored;
    }

    private static Task RefreshCoreAsync(int generation,
        bool force) =>
        WithRefreshProcessLockAsync(
            RefreshMutexName, TimeSpan.FromSeconds(60),
            () => RefreshCoreLockedAsync(generation, force));

    internal static async Task WithRefreshProcessLockAsync(
        string name, TimeSpan wait, Func<Task> work)
    {
        var done = new TaskCompletionSource(
            TaskCreationOptions.RunContinuationsAsynchronously);
        var owner = new Thread(() =>
        {
            Mutex? mutex = null;
            var acquired = false;
            try
            {
                mutex = new Mutex(false, name);
                try { acquired = mutex.WaitOne(wait); }
                catch (AbandonedMutexException)
                {
                    // Previous owner died mid-refresh (crash /
                    // killed old process): we own it now. The
                    // session re-read inside decides whether
                    // its rotation landed.
                    acquired = true;
                    DiagLog.Write("refresh",
                        "REFRESH_LOCK_ABANDONED");
                }
                if (!acquired)
                {
                    DiagLog.Write("refresh",
                        "REFRESH_LOCK_TIMEOUT");
                    done.TrySetException(
                        new InvalidOperationException(Tr(
                            "登录状态正在同步，请稍后重试。",
                            "Sign-in is syncing; please retry shortly.")));
                    return;
                }
                work().GetAwaiter().GetResult();
                done.TrySetResult();
            }
            catch (Exception ex) { done.TrySetException(ex); }
            finally
            {
                if (acquired) mutex?.ReleaseMutex();
                mutex?.Dispose();
            }
        })
        { IsBackground = true, Name = "FlinkRefreshLock" };
        owner.Start();
        await done.Task;
    }

    private static async Task RefreshCoreLockedAsync(
        int generation, bool force)
    {
        var ct = CancellationToken.None;
        var state = AppState.Current;
        ThrowIfStale(generation);
        var presented = state.RefreshToken;
        if (string.IsNullOrEmpty(presented))
            throw new SessionExpiredException();
        // Re-read the DPAPI session file under the process
        // lock: another process may have rotated (or signed
        // out / switched account) since this process loaded
        // its in-memory token. Presenting our stale copy
        // would be reuse; adopt the stored rotation instead.
        // Exception: our own pending-unsaved rotation (save
        // failed last time, file still holds the old token)
        // must NOT be adopted back over the in-memory new
        // token -- see _pendingUnsaved (PR #132 review P1).
        var stored = LoadSession();
        var pending = _pendingUnsaved;
        if (pending != null &&
            pending.Generation != generation)
        {
            _pendingUnsaved = null;
            pending = null;
        }
        var decision = DecideStoredRefresh(
            presented, stored, state.Email, state.AccountId,
            state.AuthKind,
            pending?.RefreshToken,
            pending?.PreviousStoredToken);
        if (decision !=
            StoredRefreshDecision.PendingUnsavedRetry &&
            pending != null &&
            pending.RefreshToken != presented)
            // Superseded marker (identity moved within the
            // generation, or another process wrote a third
            // token): it no longer steers this refresh.
            _pendingUnsaved = null;
        if (stored == null && IsLoggedOut())
        {
            // Signed out elsewhere (or never persisted):
            // never resurrect the session file from memory,
            // pending-unsaved or not.
            _pendingUnsaved = null;
            DiagLog.Write("refresh",
                "REFRESH_SIGNED_OUT_ELSEWHERE");
            throw new StaleGenerationException();
        }
        if (decision ==
            StoredRefreshDecision.PendingUnsavedRetry)
        {
            // Land the in-memory token first; only then may
            // freshness / rotation proceed. A repeated save
            // failure keeps the marker and fails loudly
            // WITHOUT rotating again (each extra rotation
            // widens the file/memory gap).
            DiagLog.Write("refresh",
                "REFRESH_PENDING_UNSAVED_RETRY");
            var saveEmail = state.Email ?? pending!.Email ??
                stored?.Email;
            var saveAccountId = state.AccountId ??
                pending!.AccountId ?? stored?.AccountId;
            if (saveEmail == null || saveAccountId == null)
            {
                DiagLog.Write("refresh",
                    "REFRESH_SAVE_SKIPPED_NO_IDENTITY");
                throw new InvalidOperationException(Tr(
                    "登录凭据保存失败，请重新登录。",
                    "Could not save sign-in credentials; please sign in again."));
            }
            try
            {
                SaveSession(saveEmail, saveAccountId,
                    presented, state.AuthKind);
            }
            catch (Exception ex)
            {
                DiagLog.Write("refresh",
                    "REFRESH_SAVE_FAILED_" +
                    ex.GetType().Name);
                throw new InvalidOperationException(Tr(
                    "登录凭据保存失败，请重试。",
                    "Could not save sign-in credentials; please retry."),
                    ex);
            }
            if (LoadSession()?.RefreshToken != presented)
            {
                DiagLog.Write("refresh",
                    "REFRESH_SAVE_NOT_LANDED");
                throw new InvalidOperationException(Tr(
                    "登录凭据保存失败，请重试。",
                    "Could not save sign-in credentials; please retry."));
            }
            _pendingUnsaved = null;
            DiagLog.Write("refresh",
                "REFRESH_PENDING_UNSAVED_SAVED");
            // File and memory agree again; the freshness
            // check below decides whether a rotation is
            // still needed at all.
        }
        else if (decision ==
            StoredRefreshDecision.IdentityChanged)
        {
            _pendingUnsaved = null;
            DiagLog.Write("refresh",
                "REFRESH_IDENTITY_CHANGED_ELSEWHERE");
            throw new StaleGenerationException();
        }
        else if (decision ==
            StoredRefreshDecision.AdoptStored)
        {
            _pendingUnsaved = null;
            var adopted = stored!.RefreshToken;
            ApplyIfCurrent(generation, () =>
            {
                if (state.RefreshToken != presented)
                    throw new StaleGenerationException();
                state.RefreshToken = adopted;
                // The access token paired with the old refresh
                // token is not stored; force the rotation
                // below to mint a fresh pair from the adopted
                // credential instead of trusting freshness.
                _accessTokenExpiresAt = null;
            });
            presented = adopted;
            force = true;
            DiagLog.Write("refresh",
                "REFRESH_ADOPTED_STORED_ROTATION");
        }
        // PresentMemory: stored matches (or no stored
        // session, e.g. in-memory-only sign-in -- the save
        // below re-creates the file and verifies it).
        // Freshness/generation recheck inside the flight: a
        // non-forced caller that queued behind a just-finished
        // rotation must not rotate again.
        if (!force && !string.IsNullOrEmpty(state.AccessToken) &&
            !AccessTokenNeedsRefresh(
                _accessTokenExpiresAt ?? JwtExpiry(state.AccessToken),
                DateTimeOffset.UtcNow))
        {
            ThrowIfStale(generation);
            return;
        }
        string newAccess, newRefresh;
        DateTimeOffset? newExpiry = null;
        var authKind = state.AuthKind;
        if (authKind == "web")
        {
            var root = await DesktopLoginPostAsync(
                "/desktop-login/refresh",
                new { refreshToken = presented },
                Tr("登录已过期，请重新登录。",
                    "Your sign-in has expired. Please sign in again."),
                ct, invalidIsSessionExpired: true);
            (newAccess, newRefresh, newExpiry) =
                ParseWebTokens(root);
        }
        else
        {
            var response = await CognitoCallAsync("InitiateAuth", new
            {
                AuthFlow = "REFRESH_TOKEN_AUTH", ClientId = MainClientId,
                AuthParameters = new Dictionary<string, string>
                { ["REFRESH_TOKEN"] = presented },
            }, ct, sessionContext: true);
            if (!response.TryGetProperty("AuthenticationResult", out var auth))
                throw LoginFailure(response, true);
            newAccess = GetStr(auth, "AccessToken") ?? throw Protocol();
            newRefresh = GetStr(auth, "RefreshToken") ?? presented;
            newExpiry = JwtExpiry(newAccess);
        }
        // Identity moved on while rotating (sign-out / account
        // switch): discard AND fail explicitly. Returning
        // success here made TryRefreshAccessTokenAsync report
        // a refresh that never landed (connect proceeded on a
        // dead/empty access token) and RestoreAsync report a
        // restore that never happened (B2). Applying or
        // persisting would resurrect the old session over the
        // new identity; the server-side rotation already
        // happened and the discarded pair simply dies unused.
        // The expiry is stamped only inside this apply segment,
        // so a discard cannot overwrite the standing identity's
        // expiry either.
        try
        {
            ApplyIfCurrent(generation, () =>
            {
                if (state.RefreshToken != presented)
                    throw new StaleGenerationException();
                state.AccessToken = newAccess;
                _accessTokenExpiresAt = newExpiry;
                state.RefreshToken = newRefresh;
                // Persisting the rotated pair is part of the
                // refresh, not best-effort: if the save fails
                // or silently does not land, the next process
                // (or next launch) re-presents the dead token
                // and the backend revokes the session. Fail
                // loudly instead, and mark the rotation
                // pending-unsaved so the retry re-saves the
                // in-memory token instead of adopting the
                // file's old token back (PR #132 review P1).
                // Identity fields missing in memory fall back
                // to the stored record read at refresh start:
                // it was already proven same-identity (or the
                // source of the adopted token) before rotating,
                // so saving under it cannot cross accounts --
                // and without the fallback this path could
                // never recover.
                var saveEmail = state.Email ??
                    (stored?.AuthKind == authKind
                        ? stored.Email : null);
                var saveAccountId = state.AccountId ??
                    (stored?.AuthKind == authKind
                        ? stored.AccountId : null);
                void MarkPendingUnsaved() =>
                    _pendingUnsaved = new PendingUnsavedRefresh(
                        generation, newRefresh,
                        stored?.RefreshToken,
                        saveEmail, saveAccountId, authKind);
                if (saveEmail == null || saveAccountId == null)
                {
                    MarkPendingUnsaved();
                    DiagLog.Write("refresh",
                        "REFRESH_SAVE_SKIPPED_NO_IDENTITY");
                    throw new InvalidOperationException(Tr(
                        "登录凭据保存失败，请重新登录。",
                        "Could not save sign-in credentials; please sign in again."));
                }
                try
                {
                    SaveSession(saveEmail, saveAccountId,
                        newRefresh, authKind);
                }
                catch (Exception ex)
                {
                    MarkPendingUnsaved();
                    DiagLog.Write("refresh",
                        "REFRESH_SAVE_FAILED_" +
                        ex.GetType().Name);
                    throw new InvalidOperationException(Tr(
                        "登录凭据保存失败，请重试。",
                        "Could not save sign-in credentials; please retry."),
                        ex);
                }
                if (LoadSession()?.RefreshToken != newRefresh)
                {
                    MarkPendingUnsaved();
                    DiagLog.Write("refresh",
                        "REFRESH_SAVE_NOT_LANDED");
                    throw new InvalidOperationException(Tr(
                        "登录凭据保存失败，请重试。",
                        "Could not save sign-in credentials; please retry."));
                }
                _pendingUnsaved = null;
            });
        }
        catch (StaleGenerationException)
        {
            DiagLog.Write("refresh", "STALE_GENERATION_DISCARDED");
            throw;
        }
    }

    // When the in-memory access token dies (web: expiresInSeconds
    // at issue; Cognito: JWT exp). Null = unknown, treated as
    // stale so the connect chain refreshes instead of presenting
    // a dead token (Yi 2026-12-26: app left open, access token
    // expired in memory, connect answered unauthorized while
    // account sync kept working because only sync refreshed).
    private static DateTimeOffset? _accessTokenExpiresAt;

    internal static bool AccessTokenNeedsRefresh(
        DateTimeOffset? expiresAt, DateTimeOffset now) =>
        expiresAt == null || expiresAt <= now.AddSeconds(60);

    /// <summary>Best-effort JWT exp read (no signature check;
    /// only decides whether to refresh early). Null on any
    /// non-JWT token.</summary>
    internal static DateTimeOffset? JwtExpiry(string? token)
    {
        try
        {
            var parts = token?.Split('.');
            if (parts is not { Length: 3 }) return null;
            var payload = parts[1].Replace('-', '+').Replace('_', '/');
            switch (payload.Length % 4)
            {
                case 2: payload += "=="; break;
                case 3: payload += "="; break;
                case 1: return null;
            }
            var root = JsonDocument.Parse(
                Convert.FromBase64String(payload)).RootElement;
            return root.TryGetProperty("exp", out var exp) &&
                   exp.TryGetInt64(out var seconds)
                ? DateTimeOffset.FromUnixTimeSeconds(seconds)
                : null;
        }
        catch { return null; }
    }

    /// <summary>Refresh the access token if it is expired or
    /// about to expire. Returns false only when the refresh
    /// credential itself is dead (caller then asks the user to
    /// sign in again); network/service failures throw so they
    /// are not misreported as an expired login. With no refresh
    /// token there is nothing to do and the caller proceeds
    /// with whatever token it has.</summary>
    public static async Task<bool> EnsureAccessTokenFreshAsync(
        CancellationToken ct = default)
    {
        var state = AppState.Current;
        if (string.IsNullOrEmpty(state.RefreshToken)) return true;
        var expiresAt = _accessTokenExpiresAt ??
            JwtExpiry(state.AccessToken);
        if (!string.IsNullOrEmpty(state.AccessToken) &&
            !AccessTokenNeedsRefresh(expiresAt, DateTimeOffset.UtcNow))
            return true;
        return await TryRefreshAccessTokenAsync(ct);
    }

    /// <summary>One refresh attempt for the connect chain's
    /// 401 retry. Same false/throw contract as
    /// <see cref="EnsureAccessTokenFreshAsync"/>.</summary>
    public static async Task<bool> TryRefreshAccessTokenAsync(
        CancellationToken ct = default)
    {
        if (string.IsNullOrEmpty(AppState.Current.RefreshToken))
            return false;
        try
        {
            await RefreshAsync(ct, force: true);
            return true;
        }
        catch (SessionExpiredException) { return false; }
        catch (InvalidOperationException ex) when (
            ex.Message.Contains("登录已过期") ||
            ex.Message.Contains("sign-in has expired"))
        {
            // Cognito refresh rejected: refresh credential dead.
            return false;
        }
    }

    private static async Task<string> GetAsync(string path, string token, CancellationToken ct)
    {
        async Task<HttpResponseMessage> Send(HttpClient client, TimeSpan budget)
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, ApiOrigin + path);
            req.Headers.Accept.Add(new MediaTypeWithQualityHeaderValue("application/json"));
            req.Headers.CacheControl = new CacheControlHeaderValue { NoStore = true };
            req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeout.CancelAfter(budget);
            return await client.SendAsync(req, timeout.Token);
        }
        var resp = await SendWithFallbackAsync(Send, ct);
        using (resp)
        {
            var text = await resp.Content.ReadAsStringAsync(ct);
            if (text.Length > 262_144) throw Protocol();
            return Checked(resp, text);
        }
    }

    /// <summary>Map a Portal response by its error code first,
    /// status second: only an auth code (or a bare 401) means
    /// the sign-in expired. Entitlement/account codes used to
    /// collapse into 登录已过期 whenever they arrived with a
    /// 401/403, sending users to re-login for a plan problem.</summary>
    private static string Checked(HttpResponseMessage resp, string text)
    {
        if (resp.IsSuccessStatusCode) return text;
        var status = (int)resp.StatusCode;
        string? code = null;
        try
        {
            var root = JsonDocument.Parse(text).RootElement;
            code = GetStr(root, "code") ??
                (root.TryGetProperty("error", out var err)
                    ? GetStr(err, "code") : null);
        }
        catch { /* non-JSON error body: status decides */ }
        DiagLog.Write("portal.http", code ?? $"HTTP_{status}");
        switch (code)
        {
            case "unauthorized":
            case "desktop_login_invalid":
            case "TOKEN_EXPIRED":
            case "SESSION_EXPIRED":
                throw new SessionExpiredException();
            case "ENTITLEMENT_EXPIRED":
            case "SUBSCRIPTION_EXPIRED":
            case "PLAN_EXPIRED":
                throw new InvalidOperationException(Tr(
                    "套餐未生效或已到期，请到用户中心确认套餐状态。",
                    "Your plan is not active yet or has expired. Check it in the user center."));
            case "TRAFFIC_EXHAUSTED":
            case "QUOTA_EXHAUSTED":
            case "ENTITLEMENT_EXHAUSTED":
                throw new InvalidOperationException(Tr(
                    "套餐流量已用完，请到用户中心确认。",
                    "Your plan data is used up. Check it in the user center."));
            case "ACCOUNT_DISABLED":
            case "ACCOUNT_SUSPENDED":
                throw new InvalidOperationException(Tr(
                    "账户已被停用，请联系客服确认。",
                    "This account has been disabled. Please contact support."));
            case "NODE_NOT_ENTITLED":
                throw new InvalidOperationException(Tr(
                    "当前套餐不包含这个节点，请同步后重新选择节点。",
                    "Your current plan does not include this node. Sync, then choose a node again."));
        }
        if (status == 401) throw new SessionExpiredException();
        if (status == 429)
            throw new InvalidOperationException(Tr("操作太频繁，请稍后再试。",
                "Too many attempts. Please try again later."));
        if (status >= 500)
            throw new InvalidOperationException(Tr("服务暂时不可用，请稍后重试。",
                "The service is temporarily unavailable. Try again later."));
        throw Protocol();
    }

    // ---------- message notifications (unread count) ----------
    // Contract (frozen 2026-12-28): GET
    // /api/read/v1/me/notifications/unread-count
    //   ?platform=windows&appVersion=<current version>
    // -> { "unreadCount": <int> }. Bearer fldt_ (web login) and
    // Cognito access tokens are both accepted by the backend.
    // Best-effort only: a failed query keeps this session's
    // last count and never surfaces UI; only a truly dead
    // credential clears the dot and stops polling (below).
    // The count lives in memory only, never on disk.

    /// <summary>(generation, token) whose credential proved
    /// truly expired: polling stops for that pair instead of
    /// re-presenting a dead token every 5 minutes. A new
    /// identity (generation bump) or a rotated token (sync
    /// refreshed it) re-arms the query.</summary>
    private static (int Generation, string Token)? _unreadAuthDead;

    internal static string UnreadCountPath(string version) =>
        "/api/read/v1/me/notifications/unread-count" +
        "?platform=windows&appVersion=" +
        Uri.EscapeDataString(version);

    /// <summary>Parse {unreadCount}; null on any other shape
    /// (missing, non-integer, negative) so a malformed reply
    /// keeps the last known count instead of faking one.</summary>
    internal static int? ParseUnreadCount(string body)
    {
        try
        {
            var root = JsonDocument.Parse(body).RootElement;
            if (root.ValueKind != JsonValueKind.Object ||
                !root.TryGetProperty("unreadCount", out var value) ||
                value.ValueKind != JsonValueKind.Number ||
                !value.TryGetInt32(out var count) || count < 0)
                return null;
            return count;
        }
        catch { return null; }
    }

    /// <summary>Refresh AppState.UnreadCount. Never throws and
    /// never shows UI. Not signed in / subscription-link
    /// sign-in: no query, dot stays dark. Transient failure
    /// (network, 5xx, malformed body, backend not deployed
    /// yet): last count stands. Truly expired credential
    /// (refresh dead, or 401 again after one forced refresh):
    /// count clears and polling stops for that token.</summary>
    public static async Task RefreshUnreadCountAsync(
        CancellationToken ct = default)
    {
        var generation = IdentityGeneration;
        var state = AppState.Current;
        try
        {
            if (state.AuthKind == "sublink" ||
                string.IsNullOrEmpty(state.AccessToken) &&
                string.IsNullOrEmpty(state.RefreshToken))
            {
                ApplyIfCurrent(generation,
                    () => state.UnreadCount = null);
                return;
            }
            if (_unreadAuthDead is { } dead &&
                dead.Generation == generation &&
                dead.Token == (state.AccessToken ?? ""))
                return;
            if (!await EnsureAccessTokenFreshAsync(ct) ||
                string.IsNullOrEmpty(state.AccessToken))
            {
                MarkUnreadAuthDead(generation, state);
                return;
            }
            var token = state.AccessToken;
            string body;
            try
            {
                body = await GetAsync(
                    UnreadCountPath(UpdateChecker.CurrentVersion),
                    token, ct);
            }
            catch (SessionExpiredException ex)
                when (!IsStaleGeneration(ex))
            {
                // Access token died ahead of its known expiry:
                // one forced refresh + one retry, like sync.
                // A dead refresh credential is the true-expiry
                // case: dot off, polling stops, no popup.
                if (string.IsNullOrEmpty(state.RefreshToken) ||
                    !await TryRefreshAccessTokenAsync(ct) ||
                    string.IsNullOrEmpty(state.AccessToken))
                {
                    MarkUnreadAuthDead(generation, state);
                    return;
                }
                token = state.AccessToken;
                try
                {
                    body = await GetAsync(
                        UnreadCountPath(
                            UpdateChecker.CurrentVersion),
                        token, ct);
                }
                catch (SessionExpiredException retryEx)
                    when (!IsStaleGeneration(retryEx))
                {
                    MarkUnreadAuthDead(generation, state);
                    return;
                }
            }
            if (ParseUnreadCount(body) is { } count)
                ApplyIfCurrent(generation,
                    () => state.UnreadCount = count);
            // Malformed body: keep the last count.
        }
        catch
        {
            // Stale generation, network, service, cancellation:
            // the last count (or the new identity's cleared
            // state) stands; the next 5-minute tick retries.
        }
    }

    private static void MarkUnreadAuthDead(int generation,
        AppState state)
    {
        try
        {
            ApplyIfCurrent(generation, () =>
            {
                state.UnreadCount = null;
                _unreadAuthDead =
                    (generation, state.AccessToken ?? "");
            });
        }
        catch (StaleGenerationException)
        {
            // Identity already moved on; its own query decides.
        }
    }

    /// <summary>Offline unread-count checks (FLINK_SELFTEST):
    /// parsing accepts only a non-negative integer count, and
    /// the request path carries platform + escaped version.</summary>
    private static bool UnreadSelfTest() =>
        ParseUnreadCount("{\"unreadCount\":3}") == 3
        && ParseUnreadCount("{\"unreadCount\":0}") == 0
        && ParseUnreadCount("{\"unreadCount\":-1}") == null
        && ParseUnreadCount("{\"unreadCount\":1.5}") == null
        && ParseUnreadCount("{\"unreadCount\":\"3\"}") == null
        && ParseUnreadCount("{}") == null
        && ParseUnreadCount("not json") == null
        && UnreadCountPath("0.2.11") ==
            "/api/read/v1/me/notifications/unread-count" +
            "?platform=windows&appVersion=0.2.11"
        && UnreadCountPath("0.2.11 beta").EndsWith(
            "appVersion=0.2.11%20beta");

    private static async Task<string?> GenerateSubscriptionUrlAsync(
        string token, string planId, CancellationToken ct)
    {
        // One idempotency key for both legs: minting it inside
        // Send gave the direct leg a fresh key, defeating the
        // server-side dedupe the header exists for.
        var idempotencyKey = $"desktop-{Guid.NewGuid():D}";
        async Task<HttpResponseMessage> Send(HttpClient client, TimeSpan budget)
        {
            using var req = new HttpRequestMessage(HttpMethod.Post,
                ApiOrigin + "/api/write/v1/me/subscription/generate");
            req.Headers.Accept.Add(new MediaTypeWithQualityHeaderValue("application/json"));
            req.Headers.CacheControl = new CacheControlHeaderValue { NoStore = true };
            req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
            req.Headers.Add("Idempotency-Key", idempotencyKey);
            req.Content = new StringContent(
                JsonSerializer.Serialize(new { planId, clientTarget = "clash" }),
                Encoding.UTF8, "application/json");
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeout.CancelAfter(budget);
            return await client.SendAsync(req, timeout.Token);
        }
        var resp = await SendWithFallbackAsync(Send, ct);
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
            throw new InvalidOperationException(Tr("订阅地址不在允许范围内，已拒绝下载。",
                "That subscription address is not allowed, so the download was refused."));
        async Task<HttpResponseMessage> Send(HttpClient client, TimeSpan budget)
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, uri);
            req.Headers.Accept.Add(new MediaTypeWithQualityHeaderValue("text/yaml"));
            req.Headers.CacheControl = new CacheControlHeaderValue { NoStore = true };
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeout.CancelAfter(budget);
            return await client.SendAsync(req, timeout.Token);
        }
        var resp = await SendWithFallbackAsync(Send, ct,
            directSeconds: 30);
        using (resp)
        {
            var text = await resp.Content.ReadAsStringAsync(ct);
            if (text.Length > 2_097_152) throw Protocol();
            if ((int)resp.StatusCode is 401 or 403)
                throw new InvalidOperationException(Tr("订阅链接已失效，请手动同步重试或到用户中心处理。",
                    "This subscription link no longer works. Sync again or check the user center."));
            if (!resp.IsSuccessStatusCode)
                throw new InvalidOperationException(Tr("服务暂时不可用，请稍后重试。",
                    "The service is temporarily unavailable. Try again later."));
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
        { state.PlanName = Tr("套餐待确认", "Plan to be confirmed");
          state.PlanState = Tr("待确认", "To be confirmed"); return; }
        var rows = rowsEl.EnumerateArray().ToList();
        if (rows.Count == 0)
        { state.PlanName = Tr("暂无套餐", "No plan"); state.PlanState = "—"; state.TotalGb = 0; return; }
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
        state.PlanName = label != null && label != planId &&
            !(SettingsStore.IsEnglish && IsKnownPlan(planId))
            ? label : PlanLabel(planId);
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
            planId == null || GetStr(row, "status") == null
                ? Tr("待确认", "To be confirmed") :
            until != null && now >= until ? Tr("已到期", "Expired") :
            from != null && now < from
                ? Tr("未生效", "Not yet active") :
            GetStr(row, "status") != "active"
                ? Tr("已停用", "Disabled") :
            !unlimited && limit > 0 && used != null && used >= limit
                ? Tr("流量已用完", "Data used up") :
            Tr("生效中", "Active");
    }

    private static bool IsKnownPlan(string? planId) => planId is
        "yearly" or "monthly_basic" or "monthly_plus" or "trial"
        or "monthly";

    private static string PlanLabel(string? planId) => planId switch
    {
        "yearly" => Tr("年度套餐", "Annual plan"),
        "monthly_basic" => Tr("基础月付", "Basic monthly"),
        "monthly_plus" => Tr("标准月付", "Standard monthly"),
        "trial" => Tr("7 天订阅", "7-day plan"),
        "monthly" => Tr("月付套餐", "Monthly plan"),
        _ => Tr("订阅套餐", "Subscription plan"),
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
                    Region = Tr("未知地区", "Unknown region"), Flag = "🌐",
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
                    ? (Tr("未知地区", "Unknown region"), "🌐", vmess.Name)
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
            var (region, flag, display) = isInfo
                ? (Tr("未知地区", "Unknown region"), "🌐", name)
                : RegionOf(name);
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

    // Region table ported from shared-core AccountModels
    // NODE_REGIONS / NODE_REGION_WORDS. The previous 11-entry
    // substring map never matched MY/Malaysia （马来西亚 nodes
    // showed 未知地区） and ignored the flag emoji / code token
    // the names actually carry.
    private static readonly (string Code, string Zh, string En)[] Regions =
    {
        ("HK", "中国香港", "Hong Kong"), ("TW", "台湾", "Taiwan"),
        ("JP", "日本", "Japan"), ("SG", "新加坡", "Singapore"),
        ("KR", "韩国", "South Korea"), ("US", "美国", "United States"),
        ("GB", "英国", "United Kingdom"), ("DE", "德国", "Germany"),
        ("FR", "法国", "France"), ("NL", "荷兰", "Netherlands"),
        ("CA", "加拿大", "Canada"), ("AU", "澳大利亚", "Australia"),
        ("CN", "中国", "China"), ("IN", "印度", "India"),
        ("TH", "泰国", "Thailand"), ("VN", "越南", "Vietnam"),
        ("MY", "马来西亚", "Malaysia"), ("PH", "菲律宾", "Philippines"),
        ("ID", "印度尼西亚", "Indonesia"), ("RU", "俄罗斯", "Russia"),
        ("TR", "土耳其", "Turkey"), ("AE", "阿联酋", "UAE"),
        ("IT", "意大利", "Italy"), ("ES", "西班牙", "Spain"),
        ("CH", "瑞士", "Switzerland"), ("SE", "瑞典", "Sweden"),
        ("PL", "波兰", "Poland"), ("BR", "巴西", "Brazil"),
        ("MX", "墨西哥", "Mexico"), ("NZ", "新西兰", "New Zealand"),
        ("IE", "爱尔兰", "Ireland"), ("FI", "芬兰", "Finland"),
        ("NO", "挪威", "Norway"), ("DK", "丹麦", "Denmark"),
        ("AT", "奥地利", "Austria"), ("PT", "葡萄牙", "Portugal"),
        ("GR", "希腊", "Greece"), ("IL", "以色列", "Israel"),
        ("AR", "阿根廷", "Argentina"), ("ZA", "南非", "South Africa"),
        ("MO", "澳门", "Macau"),
    };

    private static readonly (string Word, string Code)[] RegionWords =
    {
        ("中国香港", "HK"), ("香港", "HK"), ("Hong Kong", "HK"),
        ("台湾", "TW"), ("台北", "TW"), ("Taipei", "TW"),
        ("日本", "JP"), ("东京", "JP"), ("大阪", "JP"),
        ("Tokyo", "JP"), ("Osaka", "JP"),
        ("新加坡", "SG"), ("Singapore", "SG"),
        ("韩国", "KR"), ("首尔", "KR"), ("Seoul", "KR"), ("Korea", "KR"),
        ("美国", "US"), ("洛杉矶", "US"), ("纽约", "US"),
        ("Los Angeles", "US"), ("United States", "US"), ("USA", "US"),
        ("英国", "GB"), ("伦敦", "GB"), ("London", "GB"),
        ("德国", "DE"), ("法兰克福", "DE"), ("Germany", "DE"),
        ("法国", "FR"), ("巴黎", "FR"), ("France", "FR"),
        ("荷兰", "NL"), ("Netherlands", "NL"),
        ("加拿大", "CA"), ("Canada", "CA"),
        ("澳大利亚", "AU"), ("澳洲", "AU"), ("悉尼", "AU"),
        ("Sydney", "AU"), ("Australia", "AU"),
        ("印度", "IN"), ("India", "IN"),
        ("泰国", "TH"), ("曼谷", "TH"), ("Thailand", "TH"),
        ("越南", "VN"), ("Vietnam", "VN"),
        ("马来西亚", "MY"), ("Malaysia", "MY"), ("吉隆坡", "MY"),
        ("菲律宾", "PH"), ("Philippines", "PH"),
        ("印度尼西亚", "ID"), ("印尼", "ID"), ("Indonesia", "ID"),
        ("俄罗斯", "RU"), ("Russia", "RU"),
        ("土耳其", "TR"), ("Turkey", "TR"),
        ("阿联酋", "AE"), ("迪拜", "AE"), ("Dubai", "AE"),
        ("意大利", "IT"), ("Italy", "IT"),
        ("西班牙", "ES"), ("Spain", "ES"),
        ("瑞士", "CH"), ("Switzerland", "CH"),
        ("瑞典", "SE"), ("Sweden", "SE"),
        ("波兰", "PL"), ("Poland", "PL"),
        ("巴西", "BR"), ("Brazil", "BR"),
        ("墨西哥", "MX"), ("Mexico", "MX"),
        ("新西兰", "NZ"), ("New Zealand", "NZ"),
        ("爱尔兰", "IE"), ("Ireland", "IE"),
        ("芬兰", "FI"), ("Finland", "FI"),
        ("挪威", "NO"), ("Norway", "NO"),
        ("丹麦", "DK"), ("Denmark", "DK"),
        ("奥地利", "AT"), ("Austria", "AT"),
        ("葡萄牙", "PT"), ("Portugal", "PT"),
        ("希腊", "GR"), ("Greece", "GR"),
        ("以色列", "IL"), ("Israel", "IL"),
        ("阿根廷", "AR"), ("Argentina", "AR"),
        ("南非", "ZA"), ("South Africa", "ZA"),
        ("澳门", "MO"), ("Macau", "MO"), ("Macao", "MO"),
        ("中国", "CN"), ("China", "CN"),
    };

    private static string FlagEmoji(string code) =>
        string.Concat(code.Select(c =>
            char.ConvertFromUtf32(0x1F1E6 + (c - 'A'))));

    /// <summary>Region from explicit metadata in the real name
    /// only (Compose nodeRegion parity): flag emoji first, then a
    /// standalone uppercase code token (small-cap ᴍʏ folded), then
    /// a region word. Display keeps the name, minus the flag
    /// emoji and a leading prefix that only repeats the region.</summary>
    internal static (string, string, string) RegionOf(string name)
    {
        string? code = null;
        for (var i = 0; i + 3 < name.Length; i++)
        {
            if (name[i] == '\uD83C' && name[i + 2] == '\uD83C' &&
                name[i + 1] is >= '\uDDE6' and <= '\uDDFF' &&
                name[i + 3] is >= '\uDDE6' and <= '\uDDFF')
            {
                code = $"{(char)('A' + (name[i + 1] - '\uDDE6'))}" +
                       $"{(char)('A' + (name[i + 3] - '\uDDE6'))}";
                break;
            }
        }
        if (code == null)
        {
            // Fold small-cap letters (ᴍʏ, ᴋʀ) so code tokens in
            // provider names still match; display stays untouched.
            var folded = new string(name.Select(c => c switch
            {
                'ᴀ' => 'A', 'ʙ' => 'B', 'ᴄ' => 'C', 'ᴅ' => 'D',
                'ᴇ' => 'E', 'ꜰ' => 'F', 'ɢ' => 'G', 'ʜ' => 'H',
                'ɪ' => 'I', 'ᴊ' => 'J', 'ᴋ' => 'K', 'ʟ' => 'L',
                'ᴍ' => 'M', 'ɴ' => 'N', 'ᴏ' => 'O', 'ᴘ' => 'P',
                'ǫ' => 'Q', 'ʀ' => 'R', 'ꜱ' => 'S', 'ᴛ' => 'T',
                'ᴜ' => 'U', 'ᴠ' => 'V', 'ᴡ' => 'W', 'ʏ' => 'Y',
                'ᴢ' => 'Z', _ => c,
            }).ToArray());
            foreach (var token in Regex.Split(folded, "[^A-Za-z]+"))
            {
                if (token.Length != 2 || token.Any(c => c is < 'A' or > 'Z'))
                    continue;
                var hit = token == "UK" ? "GB" : token;
                if (Regions.Any(r => r.Code == hit)) { code = hit; break; }
            }
        }
        if (code == null)
            foreach (var (word, wordCode) in RegionWords)
                if (name.Contains(word, StringComparison.OrdinalIgnoreCase))
                { code = wordCode; break; }
        if (code == null)
            return (Tr("未知地区", "Unknown region"), "🌐", name);

        var region = Regions.FirstOrDefault(r => r.Code == code);
        var zh = region.Code != null ? region.Zh : code;
        // Strip flag emoji / variation selectors by hand (surrogate
        // halves never match a regex character class).
        var stripped = new System.Text.StringBuilder();
        for (var i = 0; i < name.Length; i++)
        {
            if (i + 1 < name.Length && name[i] == '\uD83C' &&
                name[i + 1] is >= '\uDDE6' and <= '\uDDFF') i++;
            else if (name[i] != '\uFE0F') stripped.Append(name[i]);
        }
        var display = stripped.ToString().Trim()
            .Trim('-', '·', '|', ' ', '_');
        // Drop a leading prefix that only repeats the region
        // ("美国 ᴜs -…" keeps the provider's own "ᴜs -…" tail).
        foreach (var prefix in new[]
                 { zh, region.En ?? "", "香港", code })
        {
            if (prefix.Length == 0) continue;
            var m = Regex.Match(display,
                "^" + Regex.Escape(prefix) + @"(?=[\s\-·|_])",
                RegexOptions.IgnoreCase);
            if (m.Success)
            {
                display = display[m.Length..]
                    .Trim('-', '·', '|', ' ', '_');
                break;
            }
        }
        return (Tr(zh, region.En ?? zh), FlagEmoji(code),
            display.Length > 0 ? display : name);
    }

    private static void ApplyNodes(List<AppState.NodeItem> nodes)
    {
        var state = AppState.Current;
        // Refresh must not wipe measured latency back to —:
        // carry results over by node id (same node, new item).
        var measured = state.Nodes
            .Where(n => n.Latency is not ("—" or "测试中" or "Testing"))
            .GroupBy(n => n.Id)
            .ToDictionary(g => g.Key, g => g.First().Latency);
        foreach (var node in nodes)
            if (measured.TryGetValue(node.Id, out var latency))
                node.Latency = latency;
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
            if (SettingsStore.Current.SelectedNodeName != selected.Name)
            {
                SettingsStore.Current.SelectedNodeName = selected.Name;
                SettingsStore.Save();
            }
        }
        else
        {
            state.SelectedNodeId = "";
            state.SelectedNodeName = Tr("自动推荐", "Auto (recommended)");
            state.SelectedProtocol = "";
            if (SettingsStore.Current.SelectedNodeName != "")
            {
                SettingsStore.Current.SelectedNodeName = "";
                SettingsStore.Save();
            }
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
            throw new InvalidOperationException(Tr(
                "这个链接里没有解析出节点，请确认是 Clash 或通用订阅链接。",
                "No nodes were found in that link. Check it is a Clash or standard subscription link."));
        if (connectable == 0)
            throw new InvalidOperationException(Tr(
                "订阅里的节点协议暂不支持，暂时不能连接。",
                "The node protocols in this subscription are not supported yet."));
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
            throw new InvalidOperationException(Tr("订阅链接格式不正确。",
                "That subscription link is not in a valid format."));
        var artifact = await DownloadArtifactAsync(url.Trim(), ct,
            allowAnyOrigin: true);
        BumpIdentityGeneration();
        ApplySubLinkArtifact(artifact);
        SaveSubLink(url.Trim(), active: true);
        var state = AppState.Current;
        state.AuthKind = "sublink";
        state.Email = Tr("订阅链接", "Subscription link");
        state.AccessToken = null;
        state.RefreshToken = null;
        state.AccountId = null;
        state.PlanId = null;
        state.PlanName = Tr("暂无套餐", "No plan");
        state.PlanState = "—";
        state.TotalGb = 0;
        state.RemainingGb = 0;
        state.Expiry = "—";
        state.SyncState = "已同步";
        state.LastSync = DateTimeOffset.Now;
    }

    // ---------- session restore / sign out ----------
    /// <summary>Why the last restore failed, so the UI can tell
    /// "network is down, sign-in kept" apart from "sign-in truly
    /// expired" instead of bouncing both to a bare login page.</summary>
    public enum RestoreFailure
    { None, NoSavedSession, Expired, Network, Service, Superseded }
    public static RestoreFailure LastRestoreFailure { get; private set; }
    public static string? LastRestoreMessage { get; private set; }

    /// <summary>Classify a restore refresh failure for retry +
    /// UI copy. A superseded identity (B2 discard) and a
    /// rate limit must not ride the network backoff: retrying
    /// the former re-presents a dead identity's credential,
    /// retrying the latter can extend the limit. A transient
    /// service-unavailable keeps the backoff; protocol garbage
    /// will not heal in 1s/3s. Everything else (DNS/refused/
    /// TLS/proxy/timeout) is Network.</summary>
    internal static (RestoreFailure Failure, bool Retryable)
        ClassifyRestoreFailure(Exception ex)
    {
        if (ex is StaleGenerationException)
            return (RestoreFailure.Superseded, false);
        var m = ex.Message;
        if (m.Contains("操作太频繁") ||
            m.Contains("Too many attempts"))
            return (RestoreFailure.Service, false);
        if (m.Contains("无法识别的数据") ||
            m.Contains("could not read"))
            return (RestoreFailure.Service, false);
        if (m.Contains("服务暂时不可用") ||
            m.Contains("temporarily unavailable") ||
            m.Contains("暂未开启") ||
            m.Contains("not available yet"))
            return (RestoreFailure.Service, true);
        return (RestoreFailure.Network, true);
    }

    public static async Task<bool> RestoreAsync(CancellationToken ct = default)
    {
        LastRestoreFailure = RestoreFailure.None;
        LastRestoreMessage = null;
        if (IsLoggedOut())
        {
            LastRestoreFailure = RestoreFailure.NoSavedSession;
            return false;
        }
        var sub = LoadSubLinkRecord();
        if (sub is { Active: true })
        {
            BumpIdentityGeneration();
            AppState.Current.AuthKind = "sublink";
            AppState.Current.Email = Tr("订阅链接", "Subscription link");
            return true;
        }
        var session = LoadSession();
        if (session == null)
        {
            LastRestoreFailure = RestoreFailure.NoSavedSession;
            return false;
        }
        var restoreGeneration = BumpIdentityGeneration();
        AppState.Current.Email = session.Email;
        AppState.Current.AccountId = session.AccountId;
        AppState.Current.RefreshToken = session.RefreshToken;
        AppState.Current.AuthKind = session.AuthKind;
        AppState.Current.AccessToken = null;
        _accessTokenExpiresAt = null;
        // Refresh dispatches by authKind: a web refresh token
        // goes only to the desktop-login endpoint, never Cognito.
        // Network failures retry with backoff (cold start often
        // beats Wi-Fi/proxy readiness); a rejected refresh
        // credential is a true expiry and does not retry, and
        // neither does a superseded identity (B2: the discard
        // is an explicit failure, never a fake restore success
        // and never a network-backoff retry).
        for (var attempt = 0; ; attempt++)
        {
            try
            {
                await RefreshAsync(ct, force: true);
                if (restoreGeneration != IdentityGeneration)
                {
                    LastRestoreFailure = RestoreFailure.Superseded;
                    LastRestoreMessage =
                        new StaleGenerationException().Message;
                    DiagLog.Write("restore", "SUPERSEDED");
                    return false;
                }
                SubLinkLocal.Clear();
                return true;
            }
            catch (StaleGenerationException ex)
            {
                LastRestoreFailure = RestoreFailure.Superseded;
                LastRestoreMessage = ex.Message;
                DiagLog.Write("restore", "SUPERSEDED");
                return false;
            }
            catch (SessionExpiredException ex)
            {
                LastRestoreFailure = RestoreFailure.Expired;
                LastRestoreMessage = ex.Message;
                DiagLog.Write("restore", "EXPIRED");
                return false;
            }
            catch (InvalidOperationException ex) when (
                ex.Message.Contains("登录已过期") ||
                ex.Message.Contains("sign-in has expired"))
            {
                LastRestoreFailure = RestoreFailure.Expired;
                LastRestoreMessage = ex.Message;
                DiagLog.Write("restore", "EXPIRED");
                return false;
            }
            catch (OperationCanceledException)
                when (ct.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception ex)
            {
                var (failure, retryable) =
                    ClassifyRestoreFailure(ex);
                LastRestoreFailure = failure;
                LastRestoreMessage = ex.Message;
                DiagLog.Write("restore",
                    failure.ToString().ToUpperInvariant());
                if (!retryable || attempt >= 2) return false;
                await Task.Delay(
                    TimeSpan.FromSeconds(attempt == 0 ? 1 : 3), ct);
            }
        }
    }

    public static void SignOut()
    {
        // Bump first: any refresh/sync still in flight for the
        // old identity discards its result instead of
        // resurrecting this session after sign-out.
        BumpIdentityGeneration();
        var kind = AppState.Current.AuthKind;
        var refresh = AppState.Current.RefreshToken;
        try { File.WriteAllText(MarkerFile, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds().ToString()); }
        catch { }
        DeleteQuiet(SessionFile);
        SetSubLinkActive(false);
        SubLinkLocal.Clear();
        var s = AppState.Current;
        s.Email = null; s.AccessToken = null; s.RefreshToken = null; s.AccountId = null;
        s.UnreadCount = null;
        _accessTokenExpiresAt = null;
        s.Nodes.Clear(); s.SyncState = "未同步"; s.LastSync = null;
        s.SelectedNodeId = ""; s.SelectedNodeName = Tr("自动推荐", "Auto (recommended)");
        SettingsStore.Current.SelectedNodeName = ""; SettingsStore.Save();
        s.SelectedProtocol = "";
        s.PlanName = Tr("暂无套餐", "No plan"); s.PlanState = "—";
        s.TotalGb = 0; s.RemainingGb = 0;
        // Local sign-out is already done; revoke is best-effort
        // and must not block it (Compose logout).
        if (kind == "web" && !string.IsNullOrEmpty(refresh))
            _ = RevokeWebSessionQuietAsync(refresh);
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
            if (!ok) throw new InvalidOperationException(Tr("安全存储不可用。",
                    "Secure storage is unavailable."));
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
