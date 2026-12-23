using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Text;

namespace FlinkVPN.WinUI.Services;

/// <summary>Real latency probe: parallel race of direct TCP and
/// system-proxy CONNECT (mirrors NodeLatencyProbe.kt multi-path;
/// bound-interface path is a later refinement). Results under 3 ms
/// are local answers and rejected, never shown as fake 1 ms.</summary>
public static class LatencyProbe
{
    public static async Task ProbeAllAsync(IEnumerable<AppState.NodeItem> nodes,
        CancellationToken ct = default)
    {
        using var sem = new SemaphoreSlim(8);
        var tasks = nodes.Select(async node =>
        {
            await sem.WaitAsync(ct);
            try { node.Latency = await ProbeOneAsync(node, ct); }
            catch { node.Latency = "超时"; }
            finally { sem.Release(); }
        });
        await Task.WhenAll(tasks);
    }

    private static async Task<string> ProbeOneAsync(AppState.NodeItem node, CancellationToken ct)
    {
        if (string.IsNullOrEmpty(node.Host) || node.Port <= 0) return "—";
        var attempts = new List<Task<long?>>
        {
            DirectTcpAsync(node.Host, node.Port, ct),
            ProxyConnectAsync(node.Host, node.Port, ct),
        };
        while (attempts.Count > 0)
        {
            var done = await Task.WhenAny(attempts);
            attempts.Remove(done);
            var ms = await done;
            if (ms is >= 3) return $"{ms} ms";
        }
        return "超时";
    }

    private static async Task<long?> DirectTcpAsync(string host, int port, CancellationToken ct)
    {
        try
        {
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeout.CancelAfter(TimeSpan.FromSeconds(5));
            var sw = Stopwatch.StartNew();
            using var client = new TcpClient();
            await client.ConnectAsync(host, port, timeout.Token);
            sw.Stop();
            return sw.ElapsedMilliseconds;
        }
        catch { return null; }
    }

    private static async Task<long?> ProxyConnectAsync(string host, int port, CancellationToken ct)
    {
        try
        {
            var proxy = WebRequest.DefaultWebProxy?.GetProxy(new Uri($"https://{host}:{port}"));
            if (proxy == null || proxy.Host == host) return null;
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeout.CancelAfter(TimeSpan.FromSeconds(5));
            var sw = Stopwatch.StartNew();
            using var client = new TcpClient();
            await client.ConnectAsync(proxy.Host, proxy.Port, timeout.Token);
            var stream = client.GetStream();
            var req = Encoding.ASCII.GetBytes(
                $"CONNECT {host}:{port} HTTP/1.1\r\nHost: {host}:{port}\r\n\r\n");
            await stream.WriteAsync(req, timeout.Token);
            var buf = new byte[1024];
            var read = await stream.ReadAsync(buf, timeout.Token);
            sw.Stop();
            var resp = Encoding.ASCII.GetString(buf, 0, read);
            return resp.Contains(" 200") ? sw.ElapsedMilliseconds : null;
        }
        catch { return null; }
    }
}
