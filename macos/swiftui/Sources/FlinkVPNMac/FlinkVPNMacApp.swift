import SwiftUI
import AppKit

@main
struct FlinkVPNMacMain {
    static func main() {
        let args = CommandLine.arguments
        if let i = args.firstIndex(of: "--render-shots"), i + 1 < args.count {
            let dir = args[i + 1]
            Task { @MainActor in RenderShots.run(dir: dir); exit(0) }
            RunLoop.main.run()
            return
        }
        FlinkVPNApp.main()
    }
}

struct FlinkVPNApp: App {
    @StateObject private var state = AppState.shared
    @StateObject private var engine = Engine.shared
    var body: some Scene {
        WindowGroup("FlinkVPN", id: "main") {
            ContentView()
                .environmentObject(state).environmentObject(engine)
                .frame(minWidth: 1020, minHeight: 700)
                .onAppear { state.restore() }
        }
        .windowStyle(.hiddenTitleBar)
        MenuBarExtra {
            MenuBarView().environmentObject(state).environmentObject(engine)
        } label: {
            Image(systemName: engine.connected ? "shield.fill" : "shield.lefthalf.filled")
        }
        .menuBarExtraStyle(.window)
    }
}

enum Page: String, CaseIterable, Identifiable {
    case home = "首页", nodes = "节点", account = "账户", settings = "设置"
    var id: String { rawValue }
    var icon: String {
        switch self {
        case .home: return "house"; case .nodes: return "globe"
        case .account: return "person.crop.circle"; case .settings: return "gearshape"
        }
    }
}

func logoImage() -> NSImage? {
    if let url = Bundle.main.resourceURL?.appendingPathComponent("logo.png"),
       let img = NSImage(contentsOf: url) { return img }
    let local = FileManager.default.homeDirectoryForCurrentUser
        .appendingPathComponent("Library/Application Support/FlinkVPN/logo.png")
    return NSImage(contentsOf: local)
}

/// Liquid-glass simulation for macOS 13 (no system Liquid Glass API
/// before macOS 26): vibrancy material + specular top highlight +
/// hairline border, no drop shadow (matches Windows concept).
struct GlassCard<Content: View>: View {
    @ViewBuilder var content: Content
    var body: some View {
        content
            .padding(16)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 18))
            .overlay(
                RoundedRectangle(cornerRadius: 18)
                    .stroke(LinearGradient(colors: [.white.opacity(0.75), .white.opacity(0.12)],
                                           startPoint: .top, endPoint: .bottom), lineWidth: 1))
    }
}

struct GlassBackground: View {
    var body: some View {
        ZStack {
            LinearGradient(colors: [Color(red: 0.82, green: 0.89, blue: 1.0),
                                    Color(red: 0.94, green: 0.97, blue: 1.0), .white],
                           startPoint: .topLeading, endPoint: .bottomTrailing)
            Circle().fill(Color.blue.opacity(0.20)).frame(width: 460, height: 460)
                .blur(radius: 90).offset(x: -260, y: -220)
            Circle().fill(Color.purple.opacity(0.14)).frame(width: 420, height: 420)
                .blur(radius: 100).offset(x: 330, y: 240)
            Circle().fill(Color.cyan.opacity(0.16)).frame(width: 340, height: 340)
                .blur(radius: 80).offset(x: 120, y: -260)
        }
        .ignoresSafeArea()
    }
}

struct ContentView: View {
    @EnvironmentObject var state: AppState
    @EnvironmentObject var engine: Engine
    @State private var page: Page = .home
    var body: some View {
        HStack(spacing: 0) {
            sidebar
                .frame(width: 216)
                .background(.ultraThinMaterial)
                .overlay(alignment: .trailing) {
                    Rectangle().fill(Color.white.opacity(0.35)).frame(width: 1)
                }
            // Two-part shell like Windows: outer shell + rounded
            // content panel inset, content never cut by window edge.
            ZStack {
                Color(red: 0.90, green: 0.94, blue: 1.0).ignoresSafeArea()
                ZStack {
                    GlassBackground()
                    VStack(spacing: 0) {
                        topBar
                        Group {
                        if !state.isSignedIn && page != .settings {
                            LoginView()
                        } else {
                            switch page {
                            case .home: HomeView(goNodes: { page = .nodes })
                            case .nodes: NodesView()
                            case .account: AccountView()
                            case .settings: SettingsView()
                            }
                        }
                        }
                    }
                }
                .clipShape(RoundedRectangle(cornerRadius: 16))
                .overlay(RoundedRectangle(cornerRadius: 16)
                    .stroke(Color.white.opacity(0.65), lineWidth: 1))
                .padding(.top, 10).padding(.trailing, 10).padding(.bottom, 10)
            }
        }
    }
    private var sidebar: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 9) {
                if let logo = logoImage() {
                    Image(nsImage: logo).resizable().frame(width: 38, height: 38)
                }
                VStack(alignment: .leading, spacing: 0) {
                    Text("FlinkVPN").font(.title3.bold())
                    Text("Fast. Secure. Free.").font(.caption).foregroundStyle(.secondary)
                }
            }
            .padding(.horizontal, 14).padding(.top, 40).padding(.bottom, 16)
            ForEach(Page.allCases) { p in
                Button { page = p } label: {
                    HStack(spacing: 10) {
                        Image(systemName: p.icon).frame(width: 20)
                        Text(p.rawValue).font(.body.weight(page == p ? .semibold : .regular))
                        Spacer()
                    }
                    .padding(.horizontal, 12).padding(.vertical, 9)
                    .background(page == p ? Color.blue.opacity(0.16) : .clear,
                                in: RoundedRectangle(cornerRadius: 10))
                    .overlay(RoundedRectangle(cornerRadius: 10)
                        .stroke(page == p ? Color.white.opacity(0.55) : .clear, lineWidth: 1))
                }
                .buttonStyle(.plain)
                .padding(.horizontal, 10)
            }
            Spacer()
            GlassCard {
                VStack(alignment: .leading, spacing: 5) {
                    HStack(spacing: 7) {
                        Circle().fill(engine.connected ? .green : .gray).frame(width: 9, height: 9)
                        Text(engine.connected ? "已连接" : "未连接").font(.subheadline.bold())
                    }
                    Text(state.email ?? "未登录").font(.caption).foregroundStyle(.secondary)
                        .lineLimit(1)
                    if !state.planName.isEmpty {
                        Text(state.planName).font(.caption).foregroundStyle(.secondary)
                    }
                    Text("版本 0.2.2").font(.caption2).foregroundStyle(.secondary)
                }
            }
            .padding(12)
        }
    }
    private var topBar: some View {
        HStack {
            Spacer()
            if engine.connected, let since = engine.connectedSince {
                TimelineView(.periodic(from: .now, by: 1)) { _ in
                    Text("● 已连接 \(elapsed(since))")
                        .font(.caption.bold()).foregroundStyle(.green)
                        .padding(.horizontal, 12).padding(.vertical, 6)
                        .background(.ultraThinMaterial, in: Capsule())
                        .overlay(Capsule().stroke(Color.white.opacity(0.6)))
                }
            }
        }
        .padding(.horizontal, 22).padding(.top, 14).frame(height: 44)
    }
    private func elapsed(_ since: Date) -> String {
        let s = Int(Date().timeIntervalSince(since))
        return String(format: "%02d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
    }
}

struct LoginView: View {
    @EnvironmentObject var state: AppState
    @State private var subLink = ""
    @State private var tab = 0
    var body: some View {
        VStack(spacing: 18) {
            Spacer()
            if let logo = logoImage() {
                Image(nsImage: logo).resizable().frame(width: 84, height: 84)
            }
            Text("登录 FlinkVPN").font(.largeTitle.bold())
            Text("安全、快速、稳定地连接全球网络").foregroundStyle(.secondary)
            GlassCard {
                VStack(spacing: 14) {
                    Picker("", selection: $tab) {
                        Text("网页登录").tag(0); Text("订阅链接").tag(1)
                    }.pickerStyle(.segmented).labelsHidden()
                    if tab == 0 {
                        Text("在浏览器确认登录，完成后自动回到应用。")
                            .font(.callout).foregroundStyle(.secondary)
                        Button {
                            Task { await state.loginWithWeb() }
                        } label: {
                            Text(state.busy ?? "通过 FlinkVPN 登录")
                                .font(.headline).frame(maxWidth: .infinity).padding(.vertical, 6)
                        }
                        .buttonStyle(.borderedProminent).controlSize(.large)
                        .disabled(state.busy != nil)
                    } else {
                        TextField("粘贴 https 订阅链接", text: $subLink)
                            .textFieldStyle(.roundedBorder)
                        Button {
                            Task { await state.loginWithSubLink(subLink) }
                        } label: {
                            Text(state.busy ?? "使用订阅链接登录")
                                .font(.headline).frame(maxWidth: .infinity).padding(.vertical, 6)
                        }
                        .buttonStyle(.borderedProminent).controlSize(.large)
                        .disabled(state.busy != nil || subLink.isEmpty)
                    }
                    if let notice = state.notice {
                        Text(notice).font(.callout).foregroundStyle(.secondary)
                            .multilineTextAlignment(.center)
                    }
                }
            }
            .frame(width: 420)
            Spacer()
        }
        .padding(24)
    }
}

struct HomeView: View {
    @EnvironmentObject var state: AppState
    @EnvironmentObject var engine: Engine
    var goNodes: () -> Void
    @State private var breathing = false
    @AppStorage("autoReconnect") private var autoReconnect = true
    var selected: NodeItem? { state.nodes.first { $0.name == state.selectedNode } }
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                Text("首页").font(.largeTitle.bold())
                Text("安全、快速、稳定地连接全球网络").foregroundStyle(.secondary)
                if let notice = state.notice {
                    Text(notice).font(.callout)
                        .padding(.horizontal, 14).padding(.vertical, 8)
                        .background(.ultraThinMaterial, in: Capsule())
                        .overlay(Capsule().stroke(Color.white.opacity(0.6)))
                }
                powerButton
                GlassCard {
                    HStack(spacing: 12) {
                        Image(systemName: "globe").font(.title2).foregroundStyle(.blue)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(state.selectedNode.isEmpty ? "未选择节点" : state.selectedNode)
                                .font(.headline).lineLimit(1)
                            Text(selected?.protocolName ?? "—").font(.caption).foregroundStyle(.secondary)
                        }
                        Spacer()
                        signalBars(delay: selected?.delayMs)
                        Text(selected?.delayMs.map { "\($0) ms" } ?? "— ms").foregroundStyle(.secondary)
                        Button("切换节点 ›") { goNodes() }.buttonStyle(.plain).foregroundStyle(.blue)
                    }
                }
                HStack(spacing: 14) {
                    speedCard(title: "下载速度", icon: "arrow.down", color: .blue,
                              speed: engine.downSpeed, total: engine.downTotal, history: engine.downHistory)
                    speedCard(title: "上传速度", icon: "arrow.up", color: .purple,
                              speed: engine.upSpeed, total: engine.upTotal, history: engine.upHistory)
                    GlassCard {
                        VStack(alignment: .leading, spacing: 8) {
                            Label("连接信息", systemImage: "shield").font(.headline)
                            row("协议", selected?.protocolName ?? "—"); Divider()
                            row("延迟", selected?.delayMs.map { "\($0) ms" } ?? "—"); Divider()
                            row("剩余流量", state.usageText.isEmpty ? "—" : state.usageText)
                        }
                    }
                }
                .frame(height: 168)
                HStack(spacing: 14) {
                    GlassCard {
                        VStack(alignment: .leading, spacing: 6) {
                            Label("出口 IP", systemImage: "globe").font(.headline)
                            HStack {
                                Text(engine.exitIP).font(.title3.bold())
                                if engine.connected {
                                    Button { Task { await engine.fetchExitIP() } } label: {
                                        Image(systemName: "arrow.clockwise")
                                    }.buttonStyle(.plain)
                                }
                            }
                            Text(engine.connected ? "当前真实出口" : "连接后显示真实出口")
                                .font(.caption).foregroundStyle(.secondary)
                        }
                    }
                    GlassCard {
                        VStack(alignment: .leading, spacing: 8) {
                            Label("分流模式", systemImage: "arrow.triangle.branch").font(.headline)
                            Picker("", selection: Binding(get: { engine.mode },
                                                          set: { engine.setMode($0) })) {
                                Text("全局模式").tag(0); Text("规则模式").tag(1); Text("自动分流").tag(2)
                            }.pickerStyle(.segmented).labelsHidden()
                            Text(engine.mode == 0 ? "全部流量走节点" : "国内直连，国外走节点")
                                .font(.caption).foregroundStyle(.secondary)
                        }
                    }
                    GlassCard {
                        HStack {
                            VStack(alignment: .leading, spacing: 4) {
                                Label("自动重连", systemImage: "info.circle").font(.headline)
                                Text("断线后自动恢复连接").font(.caption).foregroundStyle(.secondary)
                            }
                            Spacer()
                            Toggle("", isOn: $autoReconnect).labelsHidden()
                        }
                    }
                }
                .frame(height: 118)
            }
            .padding(24)
        }
        .onAppear {
            breathing = true
            if let node = selected, node.delayMs == nil {
                Task {
                    if let d = await engine.probeDelay(node: node),
                       let i = state.nodes.firstIndex(where: { $0.name == node.name }) {
                        state.nodes[i].delayMs = d
                    }
                }
            }
        }
    }
    private var powerButton: some View {
        let on = engine.connected
        return ZStack {
            Circle().fill((on ? Color.green : Color.blue).opacity(0.20))
                .frame(width: 236, height: 236)
                .scaleEffect(breathing ? 1.10 : 0.94)
                .opacity(breathing ? 0.45 : 0.9)
                .animation(.easeInOut(duration: 1.4).repeatForever(autoreverses: true), value: breathing)
            Circle().stroke((on ? Color.green : Color.blue).opacity(0.35),
                            style: StrokeStyle(lineWidth: 1, dash: [4, 6]))
                .frame(width: 196, height: 196)
            Button {
                Task { on ? await engine.disconnect() : await engine.connect() }
            } label: {
                VStack(spacing: 2) {
                    Image(systemName: "power").font(.system(size: 50, weight: .semibold))
                    Text(engine.connecting ? "连接中…" : (on ? "已连接" : "点击连接"))
                        .font(.caption.bold())
                }
                .foregroundStyle(.white)
                .frame(width: 142, height: 142)
                .background(LinearGradient(colors: on ? [.green, Color(red: 0.05, green: 0.65, blue: 0.35)]
                                                   : [.blue, Color(red: 0.1, green: 0.45, blue: 1)],
                                           startPoint: .top, endPoint: .bottom), in: Circle())
                .overlay(Circle().stroke(Color.white.opacity(0.55), lineWidth: 1))
            }
            .buttonStyle(.plain)
            .disabled(engine.connecting)
        }
        .frame(maxWidth: .infinity).frame(height: 252)
    }
    private func signalBars(delay: Int?) -> some View {
        let level = delay == nil ? 0 : (delay! < 120 ? 3 : (delay! < 300 ? 2 : 1))
        return HStack(alignment: .bottom, spacing: 2) {
            ForEach(1...3, id: \.self) { i in
                RoundedRectangle(cornerRadius: 1)
                    .fill(i <= level ? (level == 3 ? Color.green : .orange) : Color.gray.opacity(0.3))
                    .frame(width: 4, height: CGFloat(5 + i * 4))
            }
        }
    }
    private func speedCard(title: String, icon: String, color: Color,
                           speed: Double, total: Double, history: [Double]) -> some View {
        GlassCard {
            VStack(alignment: .leading, spacing: 8) {
                Label(title, systemImage: icon).font(.headline).foregroundStyle(color)
                HStack(alignment: .firstTextBaseline, spacing: 4) {
                    Text(speedText(speed).0).font(.system(size: 30, weight: .bold))
                    Text(speedText(speed).1).foregroundStyle(.secondary)
                }
                GeometryReader { geo in
                    let maxV = max(history.max() ?? 1, 1)
                    Path { p in
                        guard history.count > 1 else {
                            p.move(to: CGPoint(x: 0, y: geo.size.height - 2))
                            p.addLine(to: CGPoint(x: geo.size.width, y: geo.size.height - 2))
                            return
                        }
                        for (i, v) in history.enumerated() {
                            let x = geo.size.width * CGFloat(i) / CGFloat(max(history.count - 1, 1))
                            let y = geo.size.height - CGFloat(v / maxV) * (geo.size.height - 4) - 2
                            if i == 0 { p.move(to: CGPoint(x: x, y: y)) }
                            else { p.addLine(to: CGPoint(x: x, y: y)) }
                        }
                    }
                    .stroke(color, style: StrokeStyle(lineWidth: 2, lineJoin: .round))
                }
                .frame(height: 38)
                Text("总计 \(state.fmtBytes(total))").font(.caption).foregroundStyle(.secondary)
            }
        }
    }
    private func speedText(_ v: Double) -> (String, String) {
        let units = ["B/s", "KB/s", "MB/s", "GB/s"]
        var x = v; var i = 0
        while x >= 1024 && i < units.count - 1 { x /= 1024; i += 1 }
        return (String(format: i == 0 ? "%.0f" : "%.1f", x), units[i])
    }
    private func row(_ k: String, _ v: String) -> some View {
        HStack { Text(k).foregroundStyle(.secondary); Spacer(); Text(v).lineLimit(1) }
    }
}

struct NodesView: View {
    @EnvironmentObject var state: AppState
    @EnvironmentObject var engine: Engine
    @State private var probing = false
    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text("节点").font(.largeTitle.bold())
                    Text("\(state.nodes.count) 个节点 · \(state.syncState)").foregroundStyle(.secondary)
                }
                Spacer()
                Button(probing ? "测速中…" : "刷新延迟") { probeAll() }.disabled(probing)
                Button("同步") {
                    Task {
                        if state.authKind == "sublink",
                           let link = state.keychainGet("sublink") { await state.syncSubLink(link) }
                        else { await state.syncPortal() }
                    }
                }
            }
            if state.nodes.isEmpty {
                GlassCard { Text("暂无节点，请先同步订阅。").foregroundStyle(.secondary) }
            } else {
                ScrollView {
                    LazyVStack(spacing: 8) {
                        ForEach(state.nodes) { node in
                            Button {
                                if !node.info { state.selectedNode = node.name }
                            } label: {
                                HStack(spacing: 12) {
                                    Image(systemName: "globe").foregroundStyle(.blue)
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(node.name).font(.body.weight(
                                            state.selectedNode == node.name ? .bold : .regular))
                                            .lineLimit(1)
                                        Text(node.info ? "提示信息" : node.protocolName)
                                            .font(.caption).foregroundStyle(.secondary)
                                    }
                                    Spacer()
                                    Text(node.delayMs.map { "\($0) ms" } ?? "— ms")
                                        .foregroundStyle(delayColor(node.delayMs))
                                    if state.selectedNode == node.name {
                                        Image(systemName: "checkmark.circle.fill").foregroundStyle(.blue)
                                    }
                                }
                                .padding(.horizontal, 14).padding(.vertical, 10)
                                .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 14))
                                .overlay(RoundedRectangle(cornerRadius: 14).stroke(
                                    state.selectedNode == node.name ? Color.blue.opacity(0.55)
                                                                    : Color.white.opacity(0.4)))
                            }
                            .buttonStyle(.plain)
                            .disabled(node.info)
                        }
                    }
                }
            }
            Spacer()
        }
        .padding(24)
    }
    private func delayColor(_ d: Int?) -> Color {
        guard let d else { return .secondary }
        return d < 120 ? .green : (d < 300 ? .orange : .red)
    }
    private func probeAll() {
        probing = true
        Task {
            for node in state.nodes where !node.info {
                if let d = await engine.probeDelay(node: node),
                   let i = state.nodes.firstIndex(where: { $0.name == node.name }) {
                    state.nodes[i].delayMs = d
                }
            }
            probing = false
        }
    }
}

struct AccountView: View {
    @EnvironmentObject var state: AppState
    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text("账户").font(.largeTitle.bold())
            GlassCard {
                VStack(alignment: .leading, spacing: 8) {
                    HStack(spacing: 12) {
                        Image(systemName: "person.crop.circle.fill")
                            .font(.system(size: 40)).foregroundStyle(.blue)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(state.email ?? "未登录").font(.headline)
                            Text(state.authKind == "sublink" ? "订阅链接登录" : "网页登录")
                                .font(.caption).foregroundStyle(.secondary)
                        }
                        Spacer()
                        Text(state.syncState).font(.caption).foregroundStyle(.secondary)
                    }
                    Divider()
                    if !state.planName.isEmpty {
                        HStack { Text("套餐").foregroundStyle(.secondary); Spacer(); Text(state.planName) }
                    }
                    if !state.usageText.isEmpty {
                        HStack { Text("流量").foregroundStyle(.secondary); Spacer(); Text(state.usageText) }
                    }
                    HStack {
                        Button("购买/续费套餐") {
                            NSWorkspace.shared.open(URL(string: "https://web.flinkvpn.com")!)
                        }
                        Button("同步") {
                            Task {
                                if state.authKind == "sublink",
                                   let link = state.keychainGet("sublink") { await state.syncSubLink(link) }
                                else { await state.syncPortal() }
                            }
                        }
                        Spacer()
                        Button("退出登录", role: .destructive) { state.signOut() }
                    }
                }
            }
            Spacer()
        }.padding(24)
    }
}

struct SettingsView: View {
    @EnvironmentObject var engine: Engine
    @AppStorage("autoConnect") private var autoConnect = false
    @AppStorage("closeToMenuBar") private var closeToMenuBar = true
    @State private var updateText = "检查更新"
    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text("系统设置").font(.largeTitle.bold())
            GlassCard {
                VStack(spacing: 12) {
                    Toggle("启动后自动连接", isOn: $autoConnect)
                    Divider()
                    Toggle("关闭窗口时保留在菜单栏", isOn: $closeToMenuBar)
                    Divider()
                    HStack {
                        Text("引擎")
                        Spacer()
                        Text(engine.engineInstalled ? "Mihomo 已安装" : "未安装")
                            .foregroundStyle(engine.engineInstalled ? .green : .red)
                    }
                    Divider()
                    HStack {
                        Text("版本 0.2.2 · Mac 原生版")
                        Spacer()
                        Button(updateText) { checkUpdate() }
                    }
                }
            }
            Text("连接时系统会弹出管理员授权，用于启动 TUN 引擎。")
                .font(.caption).foregroundStyle(.secondary)
            Spacer()
        }.padding(24)
    }
    private func checkUpdate() {
        updateText = "检查中…"
        Task {
            var req = URLRequest(url: URL(string:
                "https://api.github.com/repos/gccltd/flylink-desktop/releases/latest")!)
            req.setValue("FlinkVPN/0.2.2", forHTTPHeaderField: "User-Agent")
            if let (data, _) = try? await URLSession.shared.data(for: req),
               let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
               let tag = obj["tag_name"] as? String {
                updateText = tag == "v0.2.2" ? "已是最新版本" : "发现新版本 \(tag)"
            } else { updateText = "检查失败，点重试" }
        }
    }
}

/// Menu-bar popup: status, node, connect switch, open main window.
struct MenuBarView: View {
    @EnvironmentObject var state: AppState
    @EnvironmentObject var engine: Engine
    @Environment(\.openWindow) private var openWindow
    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 9) {
                if let logo = logoImage() {
                    Image(nsImage: logo).resizable().frame(width: 30, height: 30)
                }
                VStack(alignment: .leading, spacing: 1) {
                    Text("FlinkVPN").font(.headline)
                    HStack(spacing: 5) {
                        Circle().fill(engine.connected ? .green : .gray).frame(width: 8, height: 8)
                        Text(engine.connected ? "已连接" : "未连接").font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }
                Spacer()
                Button {
                    Task { engine.connected ? await engine.disconnect() : await engine.connect() }
                } label: {
                    Image(systemName: "power").font(.title3.bold())
                        .foregroundStyle(.white)
                        .frame(width: 40, height: 40)
                        .background(engine.connected ? Color.green : Color.blue, in: Circle())
                }
                .buttonStyle(.plain).disabled(engine.connecting)
            }
            Divider()
            if state.isSignedIn {
                HStack {
                    Image(systemName: "globe").foregroundStyle(.blue)
                    Text(state.selectedNode.isEmpty ? "未选择节点" : state.selectedNode)
                        .lineLimit(1)
                    Spacer()
                    if let d = state.nodes.first(where: { $0.name == state.selectedNode })?.delayMs {
                        Text("\(d) ms").foregroundStyle(.secondary)
                    }
                }
                if engine.connected {
                    HStack {
                        Text("出口 \(engine.exitIP)").font(.caption).foregroundStyle(.secondary)
                        Spacer()
                        Text("↓ \(state.fmtBytes(engine.downSpeed))/s  ↑ \(state.fmtBytes(engine.upSpeed))/s")
                            .font(.caption).foregroundStyle(.secondary)
                    }
                }
                Picker("", selection: Binding(get: { engine.mode },
                                              set: { engine.setMode($0) })) {
                    Text("全局").tag(0); Text("规则").tag(1); Text("自动").tag(2)
                }.pickerStyle(.segmented).labelsHidden()
            } else {
                Text("未登录，打开主界面登录后连接。").font(.callout).foregroundStyle(.secondary)
            }
            Divider()
            HStack {
                Button("打开主界面") {
                    NSApp.activate(ignoringOtherApps: true)
                    openWindow(id: "main")
                }
                Spacer()
                Button("退出") { NSApplication.shared.terminate(nil) }
            }
        }
        .padding(16).frame(width: 300)
        .background(.ultraThinMaterial)
    }
}

enum RenderShots {
    @MainActor static func run(dir: String) {
        try? FileManager.default.createDirectory(atPath: dir, withIntermediateDirectories: true)
        let state = AppState.shared; let engine = Engine.shared
        let pages: [(String, AnyView)] = [
            ("mac-login", AnyView(LoginView().environmentObject(state)
                .frame(width: 900, height: 700).background(GlassBackground()))),
            ("mac-menubar", AnyView(MenuBarView().environmentObject(state).environmentObject(engine))),
        ]
        for (name, view) in pages {
            let renderer = ImageRenderer(content: view)
            renderer.scale = 2
            if let image = renderer.nsImage, let tiff = image.tiffRepresentation,
               let rep = NSBitmapImageRep(data: tiff),
               let png = rep.representation(using: .png, properties: [:]) {
                try? png.write(to: URL(fileURLWithPath: "\(dir)/\(name).png"))
                print("wrote \(name).png")
            } else { print("FAILED \(name)") }
        }
    }
}
