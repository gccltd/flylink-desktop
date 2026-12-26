using System.Collections.Concurrent;
using System.Diagnostics;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using Microsoft.Win32;

namespace FlinkVPN.WinUI.Services;

/// <summary>
/// Real node latency probe, C# port of the Compose shell's
/// NodeLatencyProbe + PhysicalDirectProbe (v0.1.15 multi-path race,
/// the shape Yi measured all-normal). Nothing here estimates:
///
/// - TCP protocols: time to complete a TCP handshake to the node
///   port; the socket closes immediately, no proxy bytes, no
///   credential.
/// - QUIC protocols (hysteria2 / tuic): a QUIC long-header packet
///   with a reserved version is sent over UDP; a QUIC server
///   answers Version Negotiation echoing our connection IDs and
///   the round trip is the latency. Silence = honest timeout.
///
/// Every real path races in parallel and the first genuine
/// handshake wins; the reported ms is that attempt's own elapsed:
///   1. physical-interface-bound direct (source bind +
///      IP_UNICAST_IF / IPV6_UNICAST_IF egress force, bypasses TUN)
///   2. plain system-route socket to the resolved IP
///   3. system-route by hostname (TCP) / hostname QUIC (UDP)
///   4. CONNECT / SOCKS5 through the Windows system proxy (TCP)
/// DNS merges bound direct UDP and multi-provider DoH in parallel,
/// DoH answers first, so one poisoned source cannot sink the
/// probe. While a TUN is active an ordinary-route answer under
/// 3 ms is the local stack answering, not the node: it is
/// rejected inside the race, never shown as a fake 1 ms.
/// Only public unicast addresses are probed (LAN-scan guard);
/// endpoints are memory-only and never logged.
/// </summary>
public static class LatencyProbe
{
    private static string Tr(string zh, string en) => SettingsStore.Tr(zh, en);

    private const int AttemptBudgetMs = 5000;
    private const int RaceBudgetMs = 7000;
    private const int ResolveBudgetMs = 4000;
    private const long LocalAnswerThresholdMs = 3;

    private static readonly HashSet<string> UdpProtocols =
        new(StringComparer.OrdinalIgnoreCase) { "hysteria2", "hy2", "tuic" };

    private static readonly string[] DohProviders =
    {
        "https://1.1.1.1/dns-query",
        "https://8.8.8.8/dns-query",
        "https://dns.alidns.com/dns-query",
        "https://doh.pub/dns-query",
    };

    private static readonly string[] DirectDnsServers =
        { "223.5.5.5", "1.1.1.1", "8.8.8.8" };

    private static readonly string[] TunKeywords =
    {
        "tun", "tap", "wintun", "wireguard", "clash", "mihomo", "meta",
        "tailscale", "zerotier", "openvpn", "vpn", "flylink", "virtual",
        "vmware", "virtualbox", "hyper-v", "vethernet", "docker",
        "loopback", "pseudo", "teredo", "isatap", "6to4", "bluetooth",
        "utun", "ppp", "wg-", "sing-box", "singbox",
    };

    private static readonly ConcurrentDictionary<string,
        (DateTimeOffset Expires, List<IPAddress> Addrs)> DnsCache = new();

    private enum Fail { None, Timeout, Refused, Dns, Proxy, NoDirectPath, LocalAnswer, Unreachable }

    private readonly record struct Result(long? Ms, Fail Fail)
    {
        public static Result Ok(long ms) => new(Math.Max(1, ms), Fail.None);
        public static Result Bad(Fail f) => new(null, f);
        public int Rank => Fail switch
        {
            Fail.Refused => 5,
            Fail.Dns => 4,
            Fail.Timeout => 3,
            Fail.Proxy => 3,
            Fail.NoDirectPath => 2,
            Fail.LocalAnswer => 2,
            _ => 1,
        };
    }

    /// <summary>
    /// Probe every selectable node, filling each row live:
    /// 测试中 while its probe runs, then the measured ms or the
    /// honest failure （超时/拒绝/DNS失败/不可达/无地址）.
    /// <paramref name="onProgress"/> reports (done, total) after
    /// each node so the page can show 进行中反馈 instead of a
    /// silent disabled button. Concurrency is capped at 4 and
    /// every blocking attempt runs on a dedicated LongRunning
    /// thread: the previous shape (8 nodes x ~14 attempts, all
    /// blocking pool threads in GetResult) starved the thread
    /// pool, so results could take minutes to appear and the
    /// page looked dead. A hard per-node cap guarantees the
    /// whole run finishes even if one path hangs.
    /// </summary>
    public static async Task<(int Ok, int Failed, int Total)> ProbeAllAsync(
        IEnumerable<AppState.NodeItem> nodes,
        Action<int, int>? onProgress = null,
        CancellationToken ct = default)
    {
        var targets = nodes.Where(n => !n.Info).ToList();
        var done = 0;
        var ok = 0;
        using var sem = new SemaphoreSlim(4);
        var tasks = targets.Select(async node =>
        {
            await sem.WaitAsync(ct);
            try
            {
                node.Latency = Tr("测试中", "Testing");
                string result;
                try
                {
                    result = await ProbeOneAsync(node, ct)
                        .WaitAsync(TimeSpan.FromSeconds(15), ct);
                }
                catch (TimeoutException) { result = Tr("超时", "Timed out"); }
                catch { result = Tr("超时", "Timed out"); }
                node.Latency = result;
                if (result.EndsWith(" ms")) Interlocked.Increment(ref ok);
            }
            finally
            {
                sem.Release();
                onProgress?.Invoke(Interlocked.Increment(ref done),
                    targets.Count);
            }
        });
        await Task.WhenAll(tasks);
        return (ok, targets.Count - ok, targets.Count);
    }

    /// <summary>Probe one node (home latency capsule): real
    /// measured ms into node.Latency, honest failure text
    /// otherwise, 15s hard cap like ProbeAll.</summary>
    public static async Task<string> ProbeNodeAsync(
        AppState.NodeItem node, CancellationToken ct = default)
    {
        string result;
        try
        {
            result = await ProbeOneAsync(node, ct)
                .WaitAsync(TimeSpan.FromSeconds(15), ct);
        }
        catch { result = Tr("超时", "Timed out"); }
        node.Latency = result;
        return result;
    }

    /// <summary>Blocking probe attempts get dedicated threads so
    /// they cannot starve the thread pool that the async
    /// continuations and DNS harvest depend on.</summary>
    private static Task<T> RunBlocking<T>(Func<T> work) =>
        Task.Factory.StartNew(work, CancellationToken.None,
            TaskCreationOptions.LongRunning, TaskScheduler.Default);

    private static async Task<string> ProbeOneAsync(AppState.NodeItem node,
        CancellationToken ct)
    {
        if (string.IsNullOrEmpty(node.Host) || node.Port <= 0) return Tr("无地址", "No address");
        if (IsNonPublicLiteral(node.Host)) return Tr("不可达", "Unreachable");
        var tunnelActive = TunnelActive();
        var addresses = (await ResolveMergedAsync(node.Host, ct))
            .Where(IsPublicUnicast)
            .OrderBy(a => a.AddressFamily == AddressFamily.InterNetworkV6)
            .Take(4).ToList();
        var udp = UdpProtocols.Contains(node.Protocol ?? "");
        var attempts = new List<Task<Result>>();
        foreach (var address in addresses)
        {
            var addr = address;
            attempts.Add(RunBlocking(() => udp
                ? BoundQuic(addr, node.Port)
                : BoundTcp(addr, node.Port)));
            attempts.Add(RunBlocking(() => RejectLocalAnswer(
                udp ? QuicTo(addr, node.Port) : TcpTo(addr, node.Port),
                tunnelActive)));
        }
        if (udp)
        {
            attempts.Add(RunBlocking(() => RejectLocalAnswer(
                QuicHost(node.Host, node.Port), tunnelActive)));
        }
        else
        {
            attempts.Add(RunBlocking(() => TcpHost(node.Host, node.Port)));
            attempts.Add(RunBlocking(() =>
                TcpViaSystemProxy(node.Host, node.Port)));
        }
        var result = await RaceAsync(attempts, ct);
        return result.Ms is { } ms ? $"{ms} ms" : result.Fail switch
        {
            Fail.Refused => Tr("拒绝", "Refused"),
            Fail.Dns => Tr("DNS失败", "DNS failed"),
            Fail.NoDirectPath or Fail.Unreachable => Tr("不可达", "Unreachable"),
            _ => Tr("超时", "Timed out"),
        };
    }

    private static async Task<Result> RaceAsync(List<Task<Result>> attempts,
        CancellationToken ct)
    {
        if (attempts.Count == 0) return Result.Bad(Fail.Dns);
        using var deadline = CancellationTokenSource.CreateLinkedTokenSource(ct);
        deadline.CancelAfter(RaceBudgetMs);
        var pending = new List<Task<Result>>(attempts);
        Result? best = null;
        while (pending.Count > 0)
        {
            Task<Result> done;
            try
            {
                done = await Task.WhenAny(pending).WaitAsync(deadline.Token);
            }
            catch (OperationCanceledException)
            {
                return best ?? Result.Bad(Fail.Timeout);
            }
            pending.Remove(done);
            Result result;
            try { result = await done; }
            catch { continue; }
            if (result.Ms != null) return result;
            if (best == null || result.Rank > best.Value.Rank) best = result;
        }
        return best ?? Result.Bad(Fail.Unreachable);
    }

    private static Result RejectLocalAnswer(Result result, bool tunnelActive) =>
        result.Ms is { } ms && tunnelActive && ms < LocalAnswerThresholdMs
            ? Result.Bad(Fail.LocalAnswer)
            : result;

    // ---------- physical interface selection ----------

    private sealed record Physical(IPAddress? V4, IPAddress? V6,
        int V4Index, int V6Index)
    {
        public IPAddress? LocalFor(IPAddress target) =>
            target.AddressFamily == AddressFamily.InterNetworkV6
                ? V6 ?? V4 : V4 ?? V6;
        public int IndexFor(IPAddress target) =>
            target.AddressFamily == AddressFamily.InterNetworkV6
                ? V6Index : V4Index;
    }

    private static List<NetworkInterface> Interfaces()
    {
        try { return NetworkInterface.GetAllNetworkInterfaces().ToList(); }
        catch { return new List<NetworkInterface>(); }
    }

    private static string Label(NetworkInterface ni) =>
        (ni.Name + " " + ni.Description).ToLowerInvariant();

    private static bool TunnelActive() => Interfaces().Any(ni =>
        ni.OperationalStatus == OperationalStatus.Up &&
        ni.NetworkInterfaceType != NetworkInterfaceType.Loopback &&
        ni.GetIPProperties().UnicastAddresses.Any(u =>
            !IPAddress.IsLoopback(u.Address)) &&
        TunKeywords.Any(k => Label(ni).Contains(k)));

    private static List<Physical> PhysicalInterfaces()
    {
        var scored = new List<(int Score, Physical P)>();
        foreach (var ni in Interfaces())
        {
            if (ni.OperationalStatus != OperationalStatus.Up) continue;
            if (ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
            var label = Label(ni);
            if (TunKeywords.Any(k => label.Contains(k))) continue;
            var props = ni.GetIPProperties();
            IPAddress? v4 = null, v6 = null;
            foreach (var u in props.UnicastAddresses)
            {
                var a = u.Address;
                if (IPAddress.IsLoopback(a) || a.IsIPv6LinkLocal ||
                    a.IsIPv6Multicast) continue;
                if (a.AddressFamily == AddressFamily.InterNetwork &&
                    !a.ToString().StartsWith("169.254.")) v4 ??= a;
                if (a.AddressFamily == AddressFamily.InterNetworkV6 &&
                    !a.IsIPv6SiteLocal) v6 ??= a;
            }
            if (v4 == null && v6 == null) continue;
            int v4Index = 0, v6Index = 0;
            try { v4Index = props.GetIPv4Properties()?.Index ?? 0; } catch { }
            try { v6Index = props.GetIPv6Properties()?.Index ?? 0; } catch { }
            var score = 0;
            if (v4 != null) score += 20;
            if (ni.SupportsMulticast) score += 10;
            try { if (props.GetIPv4Properties()?.Mtu >= 1400) score += 10; } catch { }
            if (new[] { "ethernet", "wi-fi", "wifi", "wlan", "以太网", "无线" }
                .Any(k => label.Contains(k))) score += 50;
            if (Regex.IsMatch(ni.Name.ToLowerInvariant(), @"^(en|eth|wlan|wl)\d"))
                score += 20;
            scored.Add((score, new Physical(v4, v6, v4Index, v6Index)));
        }
        return scored.OrderByDescending(s => s.Score)
            .Select(s => s.P).Take(3).ToList();
    }

    /// <summary>Source-bind + IP_UNICAST_IF egress force. False =
    /// no bound direct path for this attempt.</summary>
    private static bool BindPhysical(Socket socket, Physical physical,
        IPAddress target)
    {
        var local = physical.LocalFor(target);
        if (local == null ||
            local.AddressFamily != target.AddressFamily) return false;
        try
        {
            var index = physical.IndexFor(target);
            if (index > 0)
            {
                // IP_UNICAST_IF = 31 (IPv4 index in network byte
                // order), IPV6_UNICAST_IF = 31 (host byte order).
                var v6 = target.AddressFamily == AddressFamily.InterNetworkV6;
                var bytes = v6
                    ? BitConverter.GetBytes(index)
                    : new[]
                    {
                        (byte)(index >> 24), (byte)(index >> 16),
                        (byte)(index >> 8), (byte)index,
                    };
                socket.SetSocketOption(
                    v6 ? SocketOptionLevel.IPv6 : SocketOptionLevel.IP,
                    (SocketOptionName)31, bytes);
            }
            socket.Bind(new IPEndPoint(local, 0));
            return true;
        }
        catch { return false; }
    }

    // ---------- bound paths ----------

    private static Result BoundTcp(IPAddress target, int port)
    {
        var physicals = PhysicalInterfaces();
        if (physicals.Count == 0) return Result.Bad(Fail.NoDirectPath);
        var tasks = physicals.Select(p => RunBlocking(() =>
        {
            var sw = Stopwatch.StartNew();
            try
            {
                using var socket = new Socket(target.AddressFamily,
                    SocketType.Stream, ProtocolType.Tcp);
                if (!BindPhysical(socket, p, target))
                    return Result.Bad(Fail.NoDirectPath);
                using var timeout = new CancellationTokenSource(AttemptBudgetMs);
                socket.ConnectAsync(new IPEndPoint(target, port), timeout.Token)
                    .AsTask().GetAwaiter().GetResult();
                sw.Stop();
                return Result.Ok(sw.ElapsedMilliseconds);
            }
            catch (SocketException ex) when (
                ex.SocketErrorCode == SocketError.ConnectionRefused)
            { return Result.Bad(Fail.Refused); }
            catch (OperationCanceledException)
            { return Result.Bad(Fail.Timeout); }
            catch { return Result.Bad(Fail.Unreachable); }
        })).ToList();
        return RaceSync(tasks);
    }

    private static Result BoundQuic(IPAddress target, int port)
    {
        var physicals = PhysicalInterfaces();
        if (physicals.Count == 0) return Result.Bad(Fail.NoDirectPath);
        var tasks = physicals.Select(p => RunBlocking(() =>
        {
            var sw = Stopwatch.StartNew();
            try
            {
                using var socket = new Socket(target.AddressFamily,
                    SocketType.Dgram, ProtocolType.Udp);
                if (!BindPhysical(socket, p, target))
                    return Result.Bad(Fail.NoDirectPath);
                socket.Connect(new IPEndPoint(target, port));
                var ms = QuicExchange(socket, sw);
                return ms is { } v ? Result.Ok(v) : Result.Bad(Fail.Timeout);
            }
            catch { return Result.Bad(Fail.Unreachable); }
        })).ToList();
        return RaceSync(tasks);
    }

    private static Result RaceSync(List<Task<Result>> tasks)
    {
        var pending = new List<Task<Result>>(tasks);
        Result? best = null;
        var deadline = DateTimeOffset.UtcNow.AddMilliseconds(RaceBudgetMs);
        while (pending.Count > 0 && DateTimeOffset.UtcNow < deadline)
        {
            var done = Task.WhenAny(pending).GetAwaiter().GetResult();
            pending.Remove(done);
            Result result;
            try { result = done.GetAwaiter().GetResult(); }
            catch { continue; }
            if (result.Ms != null) return result;
            if (best == null || result.Rank > best.Value.Rank) best = result;
        }
        return best ?? Result.Bad(Fail.Timeout);
    }

    // ---------- ordinary paths ----------

    private static Result TcpTo(IPAddress target, int port)
    {
        var sw = Stopwatch.StartNew();
        try
        {
            using var socket = new Socket(target.AddressFamily,
                SocketType.Stream, ProtocolType.Tcp);
            using var timeout = new CancellationTokenSource(AttemptBudgetMs);
            socket.ConnectAsync(new IPEndPoint(target, port), timeout.Token)
                .AsTask().GetAwaiter().GetResult();
            sw.Stop();
            return Result.Ok(sw.ElapsedMilliseconds);
        }
        catch (SocketException ex) when (
            ex.SocketErrorCode == SocketError.ConnectionRefused)
        { return Result.Bad(Fail.Refused); }
        catch (OperationCanceledException) { return Result.Bad(Fail.Timeout); }
        catch { return Result.Bad(Fail.Unreachable); }
    }

    private static Result TcpHost(string host, int port)
    {
        var sw = Stopwatch.StartNew();
        try
        {
            using var client = new TcpClient();
            using var timeout = new CancellationTokenSource(AttemptBudgetMs);
            client.ConnectAsync(host, port, timeout.Token)
                .AsTask().GetAwaiter().GetResult();
            sw.Stop();
            return sw.ElapsedMilliseconds < LocalAnswerThresholdMs
                ? Result.Bad(Fail.LocalAnswer)
                : Result.Ok(sw.ElapsedMilliseconds);
        }
        catch (SocketException ex) when (
            ex.SocketErrorCode == SocketError.HostNotFound ||
            ex.SocketErrorCode == SocketError.NoData)
        { return Result.Bad(Fail.Dns); }
        catch (SocketException ex) when (
            ex.SocketErrorCode == SocketError.ConnectionRefused)
        { return Result.Bad(Fail.Refused); }
        catch (OperationCanceledException) { return Result.Bad(Fail.Timeout); }
        catch { return Result.Bad(Fail.Unreachable); }
    }

    private static Result QuicTo(IPAddress target, int port)
    {
        var sw = Stopwatch.StartNew();
        try
        {
            using var socket = new Socket(target.AddressFamily,
                SocketType.Dgram, ProtocolType.Udp);
            socket.Connect(new IPEndPoint(target, port));
            var ms = QuicExchange(socket, sw);
            return ms is { } v ? Result.Ok(v) : Result.Bad(Fail.Timeout);
        }
        catch { return Result.Bad(Fail.Unreachable); }
    }

    private static Result QuicHost(string host, int port)
    {
        var sw = Stopwatch.StartNew();
        try
        {
            using var udp = new UdpClient();
            udp.Connect(host, port);
            var ms = QuicExchange(udp.Client, sw);
            return ms is { } v ? Result.Ok(v) : Result.Bad(Fail.Timeout);
        }
        catch (SocketException ex) when (
            ex.SocketErrorCode == SocketError.HostNotFound)
        { return Result.Bad(Fail.Dns); }
        catch { return Result.Bad(Fail.Unreachable); }
    }

    private static long? QuicExchange(Socket socket, Stopwatch sw)
    {
        var dcid = RandomNumberGenerator.GetBytes(8);
        var scid = RandomNumberGenerator.GetBytes(8);
        var packet = QuicVersionProbePacket(dcid, scid);
        var buffer = new byte[2048];
        var deadline = sw.ElapsedMilliseconds + AttemptBudgetMs;
        while (sw.ElapsedMilliseconds < deadline)
        {
            socket.Send(packet);
            var slice = (int)Math.Clamp(
                deadline - sw.ElapsedMilliseconds, 1, 150);
            socket.ReceiveTimeout = slice;
            try
            {
                var read = socket.Receive(buffer);
                if (IsVersionNegotiation(buffer, read, dcid, scid))
                    return sw.ElapsedMilliseconds;
            }
            catch (SocketException ex) when (
                ex.SocketErrorCode == SocketError.TimedOut ||
                ex.SocketErrorCode == SocketError.WouldBlock)
            { }
        }
        return null;
    }

    private static byte[] QuicVersionProbePacket(byte[] dcid, byte[] scid)
    {
        var packet = new byte[1200];
        var i = 0;
        packet[i++] = 0xC0;
        for (var k = 0; k < 4; k++) packet[i++] = 0x0A;
        packet[i++] = (byte)dcid.Length;
        dcid.CopyTo(packet, i); i += dcid.Length;
        packet[i++] = (byte)scid.Length;
        scid.CopyTo(packet, i); i += scid.Length;
        packet[i++] = 0;
        var payloadLength = packet.Length - i - 2;
        packet[i++] = (byte)(0x40 | (payloadLength >> 8));
        packet[i++] = (byte)(payloadLength & 0xFF);
        return packet;
    }

    private static bool IsVersionNegotiation(byte[] data, int length,
        byte[] dcid, byte[] scid)
    {
        if (length < 7) return false;
        if ((data[0] & 0x80) == 0) return false;
        if (data[1] != 0 || data[2] != 0 || data[3] != 0 || data[4] != 0)
            return false;
        var i = 5;
        var replyDcidLength = data[i++];
        if (i + replyDcidLength >= length) return false;
        if (!data.AsSpan(i, replyDcidLength).SequenceEqual(scid)) return false;
        i += replyDcidLength;
        var replyScidLength = data[i++];
        if (i + replyScidLength > length) return false;
        return data.AsSpan(i, replyScidLength).SequenceEqual(dcid);
    }

    // ---------- system proxy path ----------

    private sealed record ProxyEndpoint(string Host, int Port, bool Socks);

    private static ProxyEndpoint? SystemProxy()
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(
                @"Software\Microsoft\Windows\CurrentVersion\Internet Settings");
            if (key?.GetValue("ProxyEnable") is not int enabled || enabled == 0)
                return null;
            var server = key.GetValue("ProxyServer") as string;
            if (string.IsNullOrWhiteSpace(server)) return null;
            foreach (var part in server.Split(';'))
            {
                var entry = part.Trim();
                var socks = false;
                if (entry.StartsWith("socks=", StringComparison.OrdinalIgnoreCase))
                { socks = true; entry = entry[6..]; }
                else if (entry.Contains('='))
                {
                    var kv = entry.Split('=', 2);
                    if (!kv[0].Equals("http", StringComparison.OrdinalIgnoreCase) &&
                        !kv[0].Equals("https", StringComparison.OrdinalIgnoreCase))
                        continue;
                    entry = kv[1];
                }
                var colon = entry.LastIndexOf(':');
                if (colon <= 0) continue;
                var host = entry[..colon].Trim('[', ']');
                if (int.TryParse(entry[(colon + 1)..], out var port) && port > 0)
                    return new ProxyEndpoint(host, port, socks);
            }
        }
        catch { }
        return null;
    }

    private static Result TcpViaSystemProxy(string host, int port)
    {
        var proxy = SystemProxy();
        if (proxy == null) return Result.Bad(Fail.Proxy);
        var sw = Stopwatch.StartNew();
        try
        {
            using var client = new TcpClient();
            using var timeout = new CancellationTokenSource(3000);
            client.ConnectAsync(proxy.Host, proxy.Port, timeout.Token)
                .AsTask().GetAwaiter().GetResult();
            var stream = client.GetStream();
            stream.ReadTimeout = 6000;
            stream.WriteTimeout = 6000;
            var ok = proxy.Socks
                ? Socks5Connect(stream, host, port)
                : HttpConnect(stream, host, port);
            if (!ok) return Result.Bad(Fail.Proxy);
            sw.Stop();
            return sw.ElapsedMilliseconds < LocalAnswerThresholdMs
                ? Result.Bad(Fail.LocalAnswer)
                : Result.Ok(sw.ElapsedMilliseconds);
        }
        catch (OperationCanceledException) { return Result.Bad(Fail.Timeout); }
        catch { return Result.Bad(Fail.Proxy); }
    }

    private static bool HttpConnect(NetworkStream stream, string host, int port)
    {
        var req = Encoding.ASCII.GetBytes(
            $"CONNECT {host}:{port} HTTP/1.1\r\nHost: {host}:{port}\r\n\r\n");
        stream.Write(req, 0, req.Length);
        var head = new byte[256];
        var read = 0;
        while (read < head.Length)
        {
            var n = stream.Read(head, read, head.Length - read);
            if (n <= 0) break;
            read += n;
            if (Encoding.ASCII.GetString(head, 0, read).Contains("\r\n\r\n"))
                break;
        }
        return Encoding.ASCII.GetString(head, 0, read).Contains(" 200");
    }

    private static bool Socks5Connect(NetworkStream stream, string host, int port)
    {
        stream.Write(new byte[] { 0x05, 0x01, 0x00 }, 0, 3);
        var greeting = new byte[2];
        if (!ReadFully(stream, greeting)) return false;
        if (greeting[0] != 0x05 || greeting[1] != 0x00) return false;
        var hostBytes = Encoding.ASCII.GetBytes(host);
        if (hostBytes.Length is 0 or > 255) return false;
        var req = new List<byte> { 0x05, 0x01, 0x00, 0x03, (byte)hostBytes.Length };
        req.AddRange(hostBytes);
        req.Add((byte)(port >> 8));
        req.Add((byte)port);
        stream.Write(req.ToArray(), 0, req.Count);
        var head = new byte[4];
        if (!ReadFully(stream, head)) return false;
        if (head[0] != 0x05 || head[1] != 0x00) return false;
        int addrLen;
        switch (head[3])
        {
            case 0x01: addrLen = 4; break;
            case 0x04: addrLen = 16; break;
            case 0x03:
                var lenByte = new byte[1];
                if (!ReadFully(stream, lenByte)) return false;
                addrLen = lenByte[0];
                break;
            default: return false;
        }
        return ReadFully(stream, new byte[addrLen + 2]);
    }

    private static bool ReadFully(NetworkStream stream, byte[] buffer)
    {
        var read = 0;
        while (read < buffer.Length)
        {
            var n = stream.Read(buffer, read, buffer.Length - read);
            if (n <= 0) return false;
            read += n;
        }
        return true;
    }

    // ---------- DNS ----------

    private static async Task<List<IPAddress>> ResolveMergedAsync(
        string host, CancellationToken ct)
    {
        if (LiteralPublic(host) is { } literal) return new() { literal };
        if (DnsCache.TryGetValue(host, out var cached) &&
            cached.Expires > DateTimeOffset.UtcNow)
            return cached.Addrs;
        var direct = RunBlocking(() => ResolveDirectUdp(host));
        var doh = DohProviders.Select(p =>
            RunBlocking(() => ResolveViaDoh(host, p))).ToList();
        var sw = Stopwatch.StartNew();
        var dohFound = new List<IPAddress>();
        var directFound = new List<IPAddress>();
        var harvested = new HashSet<Task<List<IPAddress>>>();
        while (sw.ElapsedMilliseconds < ResolveBudgetMs)
        {
            foreach (var f in doh.Where(f => f.IsCompleted && harvested.Add(f)))
            {
                try { dohFound.AddRange(await f); } catch { }
            }
            if (direct.IsCompleted && harvested.Add(direct))
            {
                try { directFound = await direct; } catch { }
            }
            if (dohFound.Count > 0 && sw.ElapsedMilliseconds >= 1200) break;
            if (doh.All(f => f.IsCompleted) && direct.IsCompleted) break;
            await Task.Delay(10, ct);
        }
        foreach (var f in doh.Where(f => f.IsCompleted && harvested.Add(f)))
        {
            try { dohFound.AddRange(await f); } catch { }
        }
        if (direct.IsCompleted && harvested.Add(direct))
        {
            try { directFound = await direct; } catch { }
        }
        var merged = dohFound.Concat(directFound).Distinct().ToList();
        if (merged.Count > 0)
            DnsCache[host] = (DateTimeOffset.UtcNow.AddMinutes(5), merged);
        return merged;
    }

    private static List<IPAddress> ResolveViaDoh(string host, string provider)
    {
        foreach (var useProxy in new[] { true, false })
        {
            try
            {
                using var handler = new HttpClientHandler { UseProxy = useProxy };
                using var client = new HttpClient(handler)
                {
                    Timeout = TimeSpan.FromSeconds(3),
                };
                using var req = new HttpRequestMessage(HttpMethod.Get,
                    provider + "?name=" + Uri.EscapeDataString(host) + "&type=A");
                req.Headers.Accept.ParseAdd("application/dns-json");
                using var resp = client.Send(req);
                if (!resp.IsSuccessStatusCode) continue;
                var body = resp.Content.ReadAsStringAsync()
                    .GetAwaiter().GetResult();
                using var doc = JsonDocument.Parse(body);
                var found = new List<IPAddress>();
                if (doc.RootElement.TryGetProperty("Answer", out var answers))
                    foreach (var answer in answers.EnumerateArray())
                        if (answer.TryGetProperty("data", out var data) &&
                            IPAddress.TryParse(data.GetString(), out var ip) &&
                            ip.AddressFamily == AddressFamily.InterNetwork)
                            found.Add(ip);
                if (found.Count > 0) return found.Distinct().ToList();
            }
            catch { }
        }
        return new List<IPAddress>();
    }

    private static List<IPAddress> ResolveDirectUdp(string host)
    {
        var query = BuildDnsQuery(host, 1);
        if (query == null) return new List<IPAddress>();
        var physicals = PhysicalInterfaces();
        if (physicals.Count == 0) return new List<IPAddress>();
        var tasks = new List<Task<List<IPAddress>>>();
        foreach (var physical in physicals)
        foreach (var serverText in DirectDnsServers)
        {
            var p = physical;
            var server = IPAddress.Parse(serverText);
            tasks.Add(RunBlocking(() =>
            {
                try
                {
                    using var socket = new Socket(AddressFamily.InterNetwork,
                        SocketType.Dgram, ProtocolType.Udp);
                    if (!BindPhysical(socket, p, server))
                        return new List<IPAddress>();
                    socket.Connect(new IPEndPoint(server, 53));
                    socket.Send(query);
                    socket.ReceiveTimeout = 900;
                    var buffer = new byte[2048];
                    var read = socket.Receive(buffer);
                    return ParseDnsAnswers(
                            buffer.AsSpan(0, read).ToArray(), 1)
                        .Where(IsPublicUnicast).ToList();
                }
                catch { return new List<IPAddress>(); }
            }));
        }
        var deadline = DateTimeOffset.UtcNow.AddMilliseconds(900);
        var pending = new List<Task<List<IPAddress>>>(tasks);
        while (pending.Count > 0 && DateTimeOffset.UtcNow < deadline)
        {
            var done = Task.WhenAny(pending).GetAwaiter().GetResult();
            pending.Remove(done);
            try
            {
                var found = done.GetAwaiter().GetResult();
                if (found.Count > 0) return found;
            }
            catch { }
        }
        return new List<IPAddress>();
    }

    private static byte[]? BuildDnsQuery(string host, int type)
    {
        var labels = host.Trim().TrimEnd('.').Split('.');
        if (labels.Any(l => l.Length is 0 or > 63 || l.Any(c => c > 127)))
            return null;
        var outBytes = new List<byte>();
        void U16(int v) { outBytes.Add((byte)(v >> 8)); outBytes.Add((byte)v); }
        U16(RandomNumberGenerator.GetInt32(0x10000));
        U16(0x0100); U16(1); U16(0); U16(0); U16(0);
        foreach (var label in labels)
        {
            outBytes.Add((byte)label.Length);
            outBytes.AddRange(Encoding.ASCII.GetBytes(label));
        }
        outBytes.Add(0); U16(type); U16(1);
        return outBytes.ToArray();
    }

    private static List<IPAddress> ParseDnsAnswers(byte[] data, int type)
    {
        var found = new List<IPAddress>();
        if (data.Length < 12) return found;
        int U16(int off) => (data[off] << 8) | data[off + 1];
        var qd = U16(4);
        var an = U16(6);
        var off = 12;
        int SkipName(int start)
        {
            var i = start;
            while (i < data.Length)
            {
                var len = data[i];
                if (len == 0) return i + 1;
                if ((len & 0xC0) == 0xC0) return i + 2;
                i += 1 + len;
            }
            return -1;
        }
        for (var q = 0; q < qd; q++)
        {
            off = SkipName(off);
            if (off < 0 || off + 4 > data.Length) return found;
            off += 4;
        }
        for (var a = 0; a < an; a++)
        {
            off = SkipName(off);
            if (off < 0 || off + 10 > data.Length) return found;
            var rtype = U16(off);
            var rdlen = U16(off + 8);
            var rdata = off + 10;
            if (rdata + rdlen > data.Length) return found;
            if (rtype == type && rdlen is 4 or 16)
                found.Add(new IPAddress(data.AsSpan(rdata, rdlen)));
            off = rdata + rdlen;
        }
        return found;
    }

    // ---------- address policy ----------

    private static IPAddress? LiteralPublic(string host)
    {
        var h = host.Trim().Trim('[', ']');
        var isV4 = Regex.IsMatch(h, @"^\d{1,3}(\.\d{1,3}){3}$");
        var isV6 = h.Contains(':') &&
            h.All(c => char.IsDigit(c) || "abcdefABCDEF:.".Contains(c));
        if (!isV4 && !isV6) return null;
        return IPAddress.TryParse(h, out var ip) && IsPublicUnicast(ip)
            ? ip : null;
    }

    private static bool IsNonPublicLiteral(string host)
    {
        var h = host.Trim().Trim('[', ']');
        var isV4 = Regex.IsMatch(h, @"^\d{1,3}(\.\d{1,3}){3}$");
        var isV6 = h.Contains(':') &&
            h.All(c => char.IsDigit(c) || "abcdefABCDEF:.".Contains(c));
        if (!isV4 && !isV6) return false;
        return !IPAddress.TryParse(h, out var ip) || !IsPublicUnicast(ip);
    }

    private static bool IsPublicUnicast(IPAddress address)
    {
        var b = address.GetAddressBytes();
        if (address.AddressFamily == AddressFamily.InterNetwork)
        {
            int a = b[0], c = b[1], d = b[2];
            return !(a == 0 || a == 10 || a == 127 ||
                (a == 100 && c is >= 64 and <= 127) ||
                (a == 169 && c == 254) ||
                (a == 172 && c is >= 16 and <= 31) ||
                (a == 192 && c == 168) ||
                (a == 192 && c == 0 && d <= 2) ||
                (a == 198 && (c == 18 || c == 19)) ||
                (a == 198 && c == 51 && d == 100) ||
                (a == 203 && c == 0 && d == 113) ||
                a >= 224);
        }
        return (b[0] & 0xE0) == 0x20;
    }
}
