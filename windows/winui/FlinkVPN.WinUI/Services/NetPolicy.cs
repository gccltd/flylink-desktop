using System.Net.Sockets;
using System.Security.Authentication;

namespace FlinkVPN.WinUI.Services;

/// <summary>Shared network-failure policy (v0.2.10 hardening).
///
/// The load-bearing rule: a credential-bearing request (rotating
/// refresh token, one-time web-login code, SRP challenge response)
/// may be re-sent on the direct leg ONLY when the proxy leg
/// provably never delivered it. The backend treats presentation
/// of a rotated-out refresh token as reuse and revokes the whole
/// desktop session (no grace window, no idempotency), so a proxy
/// leg that merely timed out -- the request may well have reached
/// the server and rotated the token -- must never be followed by
/// a direct-leg resubmission of the same credential.
///
/// "Provably not delivered" is deliberately narrow: DNS failure,
/// connection refused / host or network unreachable while
/// connecting, and TLS handshake failure (the credential travels
/// inside the TLS session, so a failed handshake means it was
/// never sent). Timeouts, cancellations of the leg budget,
/// connection resets and anything unclassified are ambiguous and
/// count as possibly delivered.</summary>
public static class NetPolicy
{
    public enum FailureKind
    {
        Dns, Refused, Tls, Proxy, Timeout, Unreachable, Other,
    }

    private static string Tr(string zh, string en) => SettingsStore.Tr(zh, en);

    private static IEnumerable<Exception> Chain(Exception ex)
    {
        for (var e = ex; e != null; e = e.InnerException)
            yield return e;
    }

    private static SocketError? SocketCode(Exception ex) =>
        Chain(ex).OfType<SocketException>().FirstOrDefault()?.SocketErrorCode;

    /// <summary>True only when the failure proves the request
    /// bytes never left this machine / never entered a TLS
    /// session, so re-sending the same credential on another leg
    /// cannot double-submit it.</summary>
    public static bool ProvablyNotDelivered(Exception ex)
    {
        if (Chain(ex).Any(e => e is AuthenticationException))
            return true; // TLS handshake failed: body never sent
        return SocketCode(ex) is
            SocketError.HostNotFound or
            SocketError.NoData or
            SocketError.ConnectionRefused or
            SocketError.HostUnreachable or
            SocketError.NetworkUnreachable;
    }

    /// <summary>Classify for plain-language copy. viaProxy marks
    /// failures on the system-proxy leg: a refused/unreachable
    /// proxy is reported as a proxy problem, not a server one.</summary>
    public static FailureKind Classify(Exception ex, bool viaProxy)
    {
        if (Chain(ex).Any(e => e is AuthenticationException))
            return FailureKind.Tls;
        if (ex is TimeoutException ||
            Chain(ex).Any(e => e is OperationCanceledException))
            return FailureKind.Timeout;
        return SocketCode(ex) switch
        {
            SocketError.HostNotFound or SocketError.NoData =>
                FailureKind.Dns,
            SocketError.ConnectionRefused =>
                viaProxy ? FailureKind.Proxy : FailureKind.Refused,
            SocketError.HostUnreachable or
            SocketError.NetworkUnreachable =>
                viaProxy ? FailureKind.Proxy : FailureKind.Unreachable,
            SocketError.TimedOut => FailureKind.Timeout,
            _ => viaProxy && ex is HttpRequestException
                ? FailureKind.Proxy
                : FailureKind.Other,
        };
    }

    /// <summary>Plain-language network failure, split by cause
    /// instead of one generic line (and never "login expired").</summary>
    public static string Describe(FailureKind kind) => kind switch
    {
        FailureKind.Dns => Tr(
            "网络连接失败：域名解析失败，请检查网络或 DNS 设置后重试。",
            "Network failed: name resolution (DNS) failed. Check your network or DNS settings and try again."),
        FailureKind.Refused => Tr(
            "网络连接失败：服务器拒绝了连接，请稍后重试。",
            "Network failed: the server refused the connection. Please try again later."),
        FailureKind.Tls => Tr(
            "网络连接失败：安全连接（TLS）校验未通过，请检查系统时间与网络后重试。",
            "Network failed: the secure connection (TLS) could not be verified. Check your system clock and network, then try again."),
        FailureKind.Proxy => Tr(
            "网络连接失败：系统代理不可用，请检查代理设置后重试。",
            "Network failed: the system proxy is unavailable. Check your proxy settings and try again."),
        FailureKind.Timeout => Tr(
            "网络连接失败：连接超时，请检查网络后重试。",
            "Network failed: the connection timed out. Check your network and try again."),
        FailureKind.Unreachable => Tr(
            "网络连接失败：网络不可达，请检查网络后重试。",
            "Network failed: the network is unreachable. Check your connection and try again."),
        _ => Tr(
            "网络连接失败，请检查网络后重试。",
            "Network connection failed. Check your connection and try again."),
    };

    public static InvalidOperationException Failure(
        Exception ex, bool viaProxy, string stage)
    {
        var kind = Classify(ex, viaProxy);
        DiagLog.Write(stage, kind.ToString());
        return new InvalidOperationException(Describe(kind));
    }

    /// <summary>Offline single-flight check: concurrent callers
    /// share one execution; a later caller after completion
    /// starts a fresh one.</summary>
    private static bool SingleFlightSelfTest() =>
        // Off the UI thread for the same sync-context reason as
        // AccountSync.RestoreGateSelfTest.
        Task.Run(SingleFlightSelfTestCore).GetAwaiter().GetResult();

    private static bool SingleFlightSelfTestCore()
    {
        var flight = new SingleFlight();
        var runs = 0;
        using var release = new ManualResetEventSlim(false);
        async Task Work()
        {
            Interlocked.Increment(ref runs);
            await Task.Run(() => release.Wait(
                TimeSpan.FromSeconds(10)));
        }
        var a = flight.Run(Work);
        var b = flight.Run(Work);
        var coalesced = ReferenceEquals(a, b);
        release.Set();
        Task.WaitAll(a, b);
        var c = flight.Run(Work);
        c.Wait(TimeSpan.FromSeconds(10));
        if (!coalesced || runs != 2) return false;
        // Generation-tagged flight (B1): a caller from another
        // identity generation must be told the in-flight run is
        // not theirs (so it waits and re-runs) instead of
        // sharing the old identity's result; a same-generation
        // caller still coalesces.
        var genFlight = new SingleFlight();
        var genRuns = 0;
        using var genRelease = new ManualResetEventSlim(false);
        async Task GenWork()
        {
            Interlocked.Increment(ref genRuns);
            await Task.Run(() => genRelease.Wait(
                TimeSpan.FromSeconds(10)));
        }
        var (first, firstSame) = genFlight.Run(1, GenWork);
        var (other, otherSame) = genFlight.Run(2, GenWork);
        var (same, sameSame) = genFlight.Run(1, GenWork);
        var tagged = firstSame && !otherSame && sameSame
            && ReferenceEquals(first, other)
            && ReferenceEquals(first, same) && genRuns == 1;
        genRelease.Set();
        Task.WaitAll(first, other, same);
        var (next, nextSame) = genFlight.Run(2, GenWork);
        next.Wait(TimeSpan.FromSeconds(10));
        return tagged && nextSame && genRuns == 2
            && DiagLog.Sanitize("STALE_GENERATION_DISCARDED")
                == "STALE_GENERATION_DISCARDED"
            && DiagLog.Sanitize(new string('a', 43)) == "-"
            && DiagLog.Sanitize("fldtr_" + new string('b', 43))
                == "-";
    }

    /// <summary>Offline policy checks (FLINK_SELFTEST): the
    /// not-delivered set stays narrow, timeouts/resets never
    /// qualify, and classification splits DNS/refused/TLS/proxy.</summary>
    public static bool SelfTest()
    {
        static HttpRequestException Wrap(Exception inner) =>
            new("wrap", inner);
        var refused = Wrap(new SocketException(
            (int)SocketError.ConnectionRefused));
        var dns = Wrap(new SocketException(
            (int)SocketError.HostNotFound));
        var unreachable = Wrap(new SocketException(
            (int)SocketError.NetworkUnreachable));
        var reset = Wrap(new SocketException(
            (int)SocketError.ConnectionReset));
        var tls = Wrap(new AuthenticationException("tls"));
        var budget = new OperationCanceledException();
        return ProvablyNotDelivered(refused)
            && ProvablyNotDelivered(dns)
            && ProvablyNotDelivered(unreachable)
            && ProvablyNotDelivered(tls)
            && !ProvablyNotDelivered(reset)
            && !ProvablyNotDelivered(budget)
            && !ProvablyNotDelivered(new TimeoutException())
            && !ProvablyNotDelivered(new HttpRequestException("x"))
            && Classify(dns, false) == FailureKind.Dns
            && Classify(refused, false) == FailureKind.Refused
            && Classify(refused, true) == FailureKind.Proxy
            && Classify(tls, false) == FailureKind.Tls
            && Classify(budget, false) == FailureKind.Timeout
            && Classify(unreachable, false) == FailureKind.Unreachable
            && SingleFlightSelfTest();
    }
}

/// <summary>Local stage/code diagnostics: one line per notable
/// failure (stage + code/kind only -- never tokens, codes from
/// callbacks, or request bodies), appended under
/// %APPDATA%\FlyLink\diag.log and rotated at 256 KB. Best effort:
/// logging must never fail the operation it describes.</summary>
public static class DiagLog
{
    private static readonly object Gate = new();

    private static string LogFile
    {
        get
        {
            var appData = Environment.GetEnvironmentVariable("APPDATA");
            var dir = !string.IsNullOrEmpty(appData)
                ? Path.Combine(appData, "FlyLink")
                : Path.Combine(Environment.GetFolderPath(
                    Environment.SpecialFolder.UserProfile), ".flylink");
            return Path.Combine(dir, "diag.log");
        }
    }

    public static void Write(string stage, string code)
    {
        try
        {
            // Codes are internal identifiers; strip anything that
            // could smuggle free text (or a credential) into the log.
            var safeStage = Sanitize(stage);
            var safeCode = Sanitize(code);
            lock (Gate)
            {
                var file = LogFile;
                Directory.CreateDirectory(Path.GetDirectoryName(file)!);
                if (File.Exists(file) &&
                    new FileInfo(file).Length > 256 * 1024)
                    File.Move(file, file + ".1", overwrite: true);
                File.AppendAllText(file,
                    $"{DateTimeOffset.Now:yyyy-MM-dd HH:mm:ss} {safeStage} {safeCode}\n");
            }
        }
        catch { /* diagnostics are best effort */ }
    }

    internal static string Sanitize(string value)
    {
        // Stage/code values are short internal identifiers
        // (longest in use: STALE_GENERATION_DISCARDED). Anything
        // token-shaped -- over 32 chars, or carrying characters
        // outside the identifier set -- is dropped whole rather
        // than truncated into the log, so a credential mistakenly
        // passed here cannot land even in part.
        if (value.Length is 0 or > 32 ||
            value.Any(c => !(char.IsAsciiLetterOrDigit(c)
                || c is '_' or '-' or '.')))
            return "-";
        return value;
    }
}

/// <summary>Coalesces concurrent callers onto one in-flight
/// task. The shared run is started by the first caller and is
/// not cancellable through this handle; callers that need
/// cancellation await with WaitAsync(ct) so only they detach.
/// The generation-tagged overload reports whether the flight
/// in progress belongs to the caller's identity generation:
/// a caller from a newer generation must wait for the old
/// flight to settle and then re-run for its own identity,
/// never share the old identity's outcome (B1). The work's
/// synchronous prefix runs outside the lock, so a caller that
/// re-enters the same flight cannot deadlock on it.</summary>
public sealed class SingleFlight
{
    private readonly object _lock = new();
    private Task? _flight;
    private int? _flightGeneration;

    public Task Run(Func<Task> work) => Run(null, work).Flight;

    public (Task Flight, bool SameGeneration) Run(
        int generation, Func<Task> work) =>
        Run((int?)generation, work);

    private (Task Flight, bool SameGeneration) Run(
        int? generation, Func<Task> work)
    {
        TaskCompletionSource completion;
        lock (_lock)
        {
            if (_flight is { IsCompleted: false })
                return (_flight,
                    _flightGeneration == generation);
            completion = new TaskCompletionSource(
                TaskCreationOptions.RunContinuationsAsynchronously);
            _flight = completion.Task;
            _flightGeneration = generation;
        }
        _ = RunWorkAsync(completion, work);
        return (completion.Task, true);
    }

    private static async Task RunWorkAsync(
        TaskCompletionSource completion, Func<Task> work)
    {
        try
        {
            await work();
            completion.TrySetResult();
        }
        catch (OperationCanceledException ex)
        {
            completion.TrySetCanceled(ex.CancellationToken);
        }
        catch (Exception ex)
        {
            completion.TrySetException(ex);
        }
    }
}
