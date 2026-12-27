import Foundation
import AppKit

/// Mac engine: bundled Mihomo (darwin, same pinned version as Windows)
/// in TUN mode. PacketTunnel entitlement is not yet granted, so the
/// engine is started with administrator authorization (system prompt)
/// instead of a NetworkExtension. Config is generated locally from the
/// retained subscription artifact; credentials never leave this Mac.
@MainActor
final class Engine: ObservableObject {
    static let shared = Engine()
    @Published var connected = false
    @Published var connecting = false
    @Published var disconnecting = false
    @Published var connectedSince: Date? = nil
    @Published var downSpeed: Double = 0
    @Published var upSpeed: Double = 0
    @Published var downTotal: Double = 0
    @Published var upTotal: Double = 0
    @Published var downHistory: [Double] = []
    @Published var upHistory: [Double] = []
    @Published var exitIP: String = "未连接"
    // 0 global 1 rule 2 auto; Windows default is auto.
    @Published var mode: Int = UserDefaults.standard.object(forKey: "splitMode") == nil
        ? 2 : UserDefaults.standard.integer(forKey: "splitMode")
    private var pollTask: Task<Void, Never>? = nil
    /// Bumped by disconnect()/cancelPendingConnect() so an in-flight
    /// connect() aborts at its next checkpoint instead of bringing
    /// the engine up after a disconnect (update-install race).
    private var connectGeneration = 0
    /// Set by the updater while an install is in flight: connect()
    /// refuses to start the engine from a bundle being swapped.
    var updateInstalling = false
    private let controller = "http://127.0.0.1:19090"
    private let secret = "flinkvpn-mac-local"

    var supportDir: URL {
        let d = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("FlinkVPN", isDirectory: true)
        try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
        return d
    }
    var engineBinary: URL? {
        if let res = Bundle.main.resourceURL {
            let bundled = res.appendingPathComponent("mihomo")
            if FileManager.default.isExecutableFile(atPath: bundled.path) { return bundled }
        }
        let local = supportDir.appendingPathComponent("mihomo")
        return FileManager.default.isExecutableFile(atPath: local.path) ? local : nil
    }
    var engineInstalled: Bool { engineBinary != nil }

    func setMode(_ m: Int) {
        mode = m
        UserDefaults.standard.set(m, forKey: "splitMode")
        if connected {
            Task { await applyModeToRunning() }
        }
    }
    private func applyModeToRunning() async {
        // Keep the running engine in rule mode (see
        // buildConfig): the baked rules already express the
        // selected split mode; native global would bypass them.
        let name = "rule"
        var req = URLRequest(url: URL(string: controller + "/configs")!)
        req.httpMethod = "PATCH"
        req.setValue("Bearer \(secret)", forHTTPHeaderField: "Authorization")
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = try? JSONSerialization.data(withJSONObject: ["mode": name])
        _ = try? await URLSession.shared.data(for: req)
    }

    /// Build mihomo config: subscription proxies + TUN + DNS + rules.
    /// DNS block mirrors the backend/Windows projection (#1185):
    /// respect-rules routes the foreign DoH nameservers through
    /// the node (direct dial is unreachable from CN networks and
    /// kills UDP/QUIC local resolution), proxy-server-nameserver
    /// is the #DIRECT domestic bootstrap respect-rules requires,
    /// DIRECT domains resolve via domestic direct-nameserver,
    /// and intranet names get an empty NOERROR locally. No
    /// fallback/fallback-filter: the old domain-form fallback
    /// needed bootstrap resolution of its own and diverged from
    /// every other projection.
    func buildConfig(artifact: String, selectedNode: String) -> String? {
        guard let proxiesRange = artifact.range(of: "\nproxies:") ?? (artifact.hasPrefix("proxies:") ? artifact.startIndex..<artifact.index(artifact.startIndex, offsetBy: 8) : nil)
        else { return nil }
        // Extract proxies section until next top-level key.
        let after = artifact[proxiesRange.lowerBound...]
        var proxiesLines: [String] = []
        var started = false
        for line in after.split(separator: "\n", omittingEmptySubsequences: false) {
            let s = String(line)
            if s.hasPrefix("proxies:") { started = true; proxiesLines.append(s); continue }
            if started {
                let indent = s.count - s.drop(while: { $0 == " " }).count
                if indent == 0 && !s.trimmingCharacters(in: .whitespaces).isEmpty { break }
                proxiesLines.append(s)
            }
        }
        guard proxiesLines.count > 1 else { return nil }
        // Always mode: rule with explicit rules (global is a
        // single MATCH,PROXY): Mihomo's native global selector
        // would bypass the rules respect-rules matches DoH
        // dials against, same contract as Windows/backend.
        let modeName = "rule"
        let node = selectedNode.replacingOccurrences(of: "\"", with: "")
        let composed = (try? SplitRules.composeLines(
            mode: mode, rules: SplitRules.load())) ?? ["MATCH,PROXY"]
        let rules = composed.map { "  - \($0)" }.joined(separator: "\n")
        return """
        mixed-port: 17890
        allow-lan: false
        mode: \(modeName)
        log-level: warning
        ipv6: false
        external-controller: 127.0.0.1:19090
        secret: \(secret)
        tun:
          enable: true
          stack: system
          auto-route: true
          auto-detect-interface: true
          dns-hijack:
            - any:53
        dns:
          enable: true
          listen: 127.0.0.1:15353
          enhanced-mode: fake-ip
          fake-ip-range: 198.18.0.1/16
          respect-rules: true
          proxy-server-nameserver:
            - 'https://223.5.5.5/dns-query#DIRECT'
            - '119.29.29.29#DIRECT'
          default-nameserver:
            - 1.1.1.1
            - 8.8.8.8
          nameserver:
            - https://1.1.1.1/dns-query
            - https://8.8.8.8/dns-query
          direct-nameserver:
            - 223.5.5.5
            - 119.29.29.29
          direct-nameserver-follow-policy: true
          fake-ip-filter:
            - '+.lan'
            - '+.local'
            - '+.home.arpa'
          nameserver-policy:
            '+.lan':
              - rcode://success
            '+.local':
              - rcode://success
            '+.home.arpa':
              - rcode://success
        \(proxiesLines.joined(separator: "\n"))
        proxy-groups:
          - name: PROXY
            type: select
            proxies:
              - "\(node)"
        rules:
        \(rules)
        """
    }

    func connect() async {
        let state = AppState.shared
        guard !connecting, !connected else { return }
        guard !updateInstalling else {
            state.notice = "正在安装更新，安装完成重启后再连接。"
            return
        }
        let generation = connectGeneration
        guard let binary = engineBinary else {
            state.notice = "引擎未安装：包内缺少 Mihomo，请重新安装完整版。"
            return
        }
        guard let artifact = state.loadArtifact(), !state.selectedNode.isEmpty,
              let config = buildConfig(artifact: artifact, selectedNode: state.selectedNode) else {
            state.notice = "请先登录并同步节点，再连接。"
            return
        }
        connecting = true
        defer { connecting = false }
        let dir = supportDir
        let configFile = dir.appendingPathComponent("engine.yaml")
        do {
            try config.write(to: configFile, atomically: true, encoding: .utf8)
            try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: configFile.path)
        } catch {
            state.notice = "引擎配置写入失败。"
            return
        }
        // Preflight: validate config as the user before asking for
        // admin, so a bad config fails fast with mihomo's own error
        // instead of a silent timeout after the password prompt.
        let validationError = await validateConfig(binary: binary, dir: dir, configFile: configFile)
        guard generation == connectGeneration else { return }
        if let err = validationError {
            state.notice = "引擎配置校验失败：\(err)"
            return
        }
        // Start as root for TUN via administrator authorization prompt.
        let log = dir.appendingPathComponent("engine.log").path
        let pidFile = dir.appendingPathComponent("engine.pid").path
        let cmd = "'\(binary.path)' -d '\(dir.path)' -f '\(configFile.path)' > '\(log)' 2>&1 & echo $! > '\(pidFile)'"
        let ok = await runAdmin(cmd)
        guard generation == connectGeneration else {
            // Disconnect/update cancelled us while the admin prompt
            // was up; if the engine did start, stop it again so it
            // is not left running behind the caller's back.
            if ok { _ = await stopEngine() }
            return
        }
        guard ok else {
            state.notice = "未授权管理员权限，引擎无法启动 TUN。"
            return
        }
        // Wait for controller.
        for _ in 0..<60 {
            if generation != connectGeneration {
                _ = await stopEngine()
                return
            }
            if await controllerAlive() {
                connected = true
                connectedSince = Date()
                exitIP = "获取中…"
                state.notice = "已连接 \(state.selectedNode)"
                startPolling()
                Task { await fetchExitIP() }
                return
            }
            try? await Task.sleep(nanoseconds: 500_000_000)
        }
        let tail = (try? String(contentsOfFile: log, encoding: .utf8))?
            .split(separator: "\n").last.map(String.init) ?? ""
        state.notice = tail.isEmpty
            ? "引擎启动超时，请查看日志后重试。"
            : "引擎启动超时：\(tail.suffix(120))"
        _ = await stopEngine()
    }

    /// Ask an in-flight connect() to abort at its next checkpoint.
    /// Does not wait; callers that must be sure the engine is down
    /// (updater) wait for `connecting` to clear, then disconnect().
    func cancelPendingConnect() {
        connectGeneration += 1
    }

    /// True when a live engine process is recorded in the pid file,
    /// whether or not this app instance considers itself connected
    /// (e.g. a connect that was cancelled after the engine started).
    var engineProcessPresent: Bool {
        guard let pid = recordedEnginePID() else { return false }
        return kill(pid, 0) == 0 || errno == EPERM
    }

    private func recordedEnginePID() -> pid_t? {
        let pidFile = supportDir.appendingPathComponent("engine.pid").path
        guard let text = try? String(contentsOfFile: pidFile, encoding: .utf8),
              let pid = pid_t(text.trimmingCharacters(
                  in: .whitespacesAndNewlines)), pid > 1 else { return nil }
        return pid
    }

    /// Returns true only when the engine is confirmed stopped (or
    /// was never running). False means the admin prompt was
    /// cancelled or the kill failed and the engine may still be
    /// running; connected state is left untouched in that case so
    /// the UI does not claim a disconnect that never happened.
    /// Existing UI callers ignore the result, as before.
    @discardableResult
    func disconnect() async -> Bool {
        connectGeneration += 1
        disconnecting = true
        defer { disconnecting = false }
        let stopped = await stopEngine()
        guard stopped else {
            AppState.shared.notice =
                "未授权管理员权限，引擎没有停下来，仍在运行。"
            return false
        }
        connected = false
        connectedSince = nil
        downSpeed = 0; upSpeed = 0; exitIP = "未连接"
        pollTask?.cancel(); pollTask = nil
        AppState.shared.notice = "已断开"
        return true
    }

    private func validateConfig(binary: URL, dir: URL, configFile: URL) async -> String? {
        await Task.detached {
            let proc = Process()
            proc.executableURL = binary
            proc.arguments = ["-t", "-d", dir.path, "-f", configFile.path]
            let pipe = Pipe(); proc.standardOutput = pipe; proc.standardError = pipe
            do { try proc.run() } catch { return "无法运行引擎校验" }
            proc.waitUntilExit()
            if proc.terminationStatus == 0 { return nil }
            let out = String(data: pipe.fileHandleForReading.readDataToEndOfFile(),
                             encoding: .utf8) ?? ""
            return String(out.split(separator: "\n").last ?? "未知错误").suffix(120).description
        }.value
    }

    /// True when no engine process remains. No recorded/live pid
    /// means nothing to kill and NO admin prompt is shown (the
    /// not-connected update path must stay prompt-free). A live
    /// pid needs the admin prompt; cancelling it, or the process
    /// surviving the kill, returns false.
    @discardableResult
    private func stopEngine() async -> Bool {
        let pidFile = supportDir.appendingPathComponent("engine.pid").path
        guard let pid = recordedEnginePID() else {
            // Missing/garbage pid file: nothing we can or need to
            // kill. Clear a garbage file so it cannot wedge later
            // stops; it is user-owned, no prompt needed.
            try? FileManager.default.removeItem(atPath: pidFile)
            return true
        }
        guard kill(pid, 0) == 0 || errno == EPERM else {
            try? FileManager.default.removeItem(atPath: pidFile)
            return true
        }
        let authorized = await runAdmin(
            "kill \(pid) 2>/dev/null; sleep 1; kill -9 \(pid) 2>/dev/null; rm -f '\(pidFile)'")
        guard authorized else { return false }
        return !(kill(pid, 0) == 0 || errno == EPERM)
    }

    private func runAdmin(_ shell: String) async -> Bool {
        await Task.detached {
            let script = "do shell script \"\(shell.replacingOccurrences(of: "\"", with: "\\\""))\" with administrator privileges"
            var error: NSDictionary?
            let apple = NSAppleScript(source: script)
            apple?.executeAndReturnError(&error)
            return error == nil
        }.value
    }

    private func controllerAlive() async -> Bool {
        var req = URLRequest(url: URL(string: controller + "/version")!)
        req.setValue("Bearer \(secret)", forHTTPHeaderField: "Authorization")
        req.timeoutInterval = 2
        guard let (_, resp) = try? await URLSession.shared.data(for: req) else { return false }
        return (resp as? HTTPURLResponse)?.statusCode == 200
    }

    private func startPolling() {
        pollTask?.cancel()
        pollTask = Task { [weak self] in
            var lastDown: Double = 0, lastUp: Double = 0, first = true
            while !Task.isCancelled {
                guard let self, self.connected else { break }
                if let totals = await self.fetchTotals() {
                    if !first {
                        self.downSpeed = max(0, totals.down - lastDown)
                        self.upSpeed = max(0, totals.up - lastUp)
                        self.downHistory = Array((self.downHistory + [self.downSpeed]).suffix(60))
                        self.upHistory = Array((self.upHistory + [self.upSpeed]).suffix(60))
                    }
                    first = false
                    lastDown = totals.down; lastUp = totals.up
                    self.downTotal = totals.down; self.upTotal = totals.up
                }
                try? await Task.sleep(nanoseconds: 1_000_000_000)
            }
        }
    }
    private func fetchTotals() async -> (down: Double, up: Double)? {
        var req = URLRequest(url: URL(string: controller + "/connections")!)
        req.setValue("Bearer \(secret)", forHTTPHeaderField: "Authorization")
        req.timeoutInterval = 2
        guard let (data, _) = try? await URLSession.shared.data(for: req),
              let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let down = obj["downloadTotal"] as? Double ?? (obj["downloadTotal"] as? Int).map(Double.init),
              let up = obj["uploadTotal"] as? Double ?? (obj["uploadTotal"] as? Int).map(Double.init)
        else { return nil }
        return (down, up)
    }

    func fetchExitIP() async {
        for endpoint in ["https://api.ipify.org", "https://ifconfig.me/ip", "https://icanhazip.com"] {
            var req = URLRequest(url: URL(string: endpoint)!)
            req.timeoutInterval = 8
            req.setValue("FlinkVPN/\(AppVersion.current)",
                         forHTTPHeaderField: "User-Agent")
            if let (data, resp) = try? await URLSession.shared.data(for: req),
               (resp as? HTTPURLResponse)?.statusCode == 200,
               let text = String(data: data, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines),
               text.split(separator: ".").count == 4 {
                exitIP = text
                return
            }
        }
        if connected { exitIP = "获取失败，点重试" }
    }

    /// Real delay probe through the running engine controller;
    /// before connect, TCP connect timing to the node endpoint.
    func probeDelay(node: NodeItem) async -> Int? {
        if connected {
            let encoded = node.name.addingPercentEncoding(withAllowedCharacters: .urlPathAllowed) ?? node.name
            var req = URLRequest(url: URL(string: "\(controller)/proxies/\(encoded)/delay?timeout=5000&url=https://www.gstatic.com/generate_204")!)
            req.setValue("Bearer \(secret)", forHTTPHeaderField: "Authorization")
            req.timeoutInterval = 6
            if let (data, _) = try? await URLSession.shared.data(for: req),
               let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
               let delay = obj["delay"] as? Int { return delay }
            return nil
        }
        guard !node.host.isEmpty, node.port > 0 else { return nil }
        return await Task.detached {
            let start = Date()
            let fd = socket(AF_INET, SOCK_STREAM, 0)
            guard fd >= 0 else { return nil }
            defer { close(fd) }
            var tv = timeval(tv_sec: 5, tv_usec: 0)
            setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
            var hints = addrinfo(ai_flags: 0, ai_family: AF_INET, ai_socktype: SOCK_STREAM,
                                 ai_protocol: 0, ai_addrlen: 0, ai_canonname: nil,
                                 ai_addr: nil, ai_next: nil)
            var res: UnsafeMutablePointer<addrinfo>?
            guard getaddrinfo(node.host, String(node.port), &hints, &res) == 0, let first = res else { return nil }
            defer { freeaddrinfo(res) }
            guard Darwin.connect(fd, first.pointee.ai_addr, first.pointee.ai_addrlen) == 0 else { return nil }
            return Int(Date().timeIntervalSince(start) * 1000)
        }.value
    }
}
