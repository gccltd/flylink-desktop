import SwiftUI
import AppKit

@main
struct FlinkVPNMacMain {
    static func main() {
        let args = CommandLine.arguments
        if args.contains("--srp-selftest") {
            print("SRP_SELFTEST", SRP.selfTest() ? "PASS" : "FAIL")
            exit(SRP.selfTest() ? 0 : 3)
        }
        if let i = args.firstIndex(of: "--render-shots"), i + 1 < args.count {
            let dir = args[i + 1]
            Task { @MainActor in RenderShots.run(dir: dir); exit(0) }
            RunLoop.main.run()
            return
        }
        if let i = args.firstIndex(of: "--snapshot"), i + 1 < args.count {
            let dir = args[i + 1]
            Task { @MainActor in Snapshot.run(dir: dir); exit(0) }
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
                .preferredColorScheme(.light)
                .foregroundStyle(Color(red: 0.12, green: 0.14, blue: 0.18))
                .onAppear { state.restore() }
        }
        .windowStyle(.hiddenTitleBar)
        MenuBarExtra {
            MenuBarView().environmentObject(state).environmentObject(engine).preferredColorScheme(.light).foregroundStyle(Color(red: 0.12, green: 0.14, blue: 0.18))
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


func resourceImage(_ name: String) -> NSImage? {
    if let url = Bundle.main.resourceURL?.appendingPathComponent(name),
       let img = NSImage(contentsOf: url) { return img }
    let local = FileManager.default.homeDirectoryForCurrentUser
        .appendingPathComponent("Library/Application Support/FlinkVPN/\(name)")
    return NSImage(contentsOf: local)
}
func openURL(_ s: String) { if let u = URL(string: s) { NSWorkspace.shared.open(u) } }

/// Colored rounded chip icon like Windows home cards.
struct ChipIcon: View {
    var icon: String; var color: Color
    var body: some View {
        Image(systemName: icon).font(.system(size: 13, weight: .semibold))
            .foregroundStyle(color).frame(width: 28, height: 28)
            .background(color.opacity(0.13), in: RoundedRectangle(cornerRadius: 8))
    }
}
struct CardTitle: View {
    var title: String; var icon: String; var color: Color
    var body: some View {
        HStack(spacing: 8) { ChipIcon(icon: icon, color: color)
            Text(title).font(.headline) }
    }
}
/// Press feedback for every button (Windows hover/pressed parity):
/// slight shrink + fade while pressed, animated.
struct PressStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed ? 0.97 : 1)
            .opacity(configuration.isPressed ? 0.85 : 1)
            .animation(.easeOut(duration: 0.12), value: configuration.isPressed)
    }
}
/// Hover feedback: light-blue wash + pointing-hand cursor.
struct HoverHighlight: ViewModifier {
    var corner: CGFloat = 12
    @State private var hover = false
    func body(content: Content) -> some View {
        content
            .overlay(RoundedRectangle(cornerRadius: corner)
                .fill(Color.blue.opacity(hover ? 0.07 : 0)))
            .onHover { h in
                hover = h
                if h { NSCursor.pointingHand.push() } else { NSCursor.pop() }
            }
            .animation(.easeOut(duration: 0.12), value: hover)
    }
}
extension View {
    func hoverHighlight(corner: CGFloat = 12) -> some View {
        modifier(HoverHighlight(corner: corner))
    }
}
/// Custom segmented control (Windows pill style; also renders in shots).
struct SegControl: View {
    var options: [String]; @Binding var selection: Int
    var body: some View {
        HStack(spacing: 2) {
            ForEach(options.indices, id: \.self) { i in
                Button { withAnimation(.spring(response: 0.28, dampingFraction: 0.8)) { selection = i } } label: {
                    VStack(spacing: 3) {
                        Text(options[i]).font(.callout.weight(selection == i ? .semibold : .regular))
                            .foregroundStyle(selection == i ? Color.primary : Color.secondary)
                        Capsule().fill(selection == i ? Color.blue : Color.clear)
                            .frame(width: 22, height: 3)
                    }
                    .frame(maxWidth: .infinity).padding(.vertical, 6)
                    .background(selection == i ? Color.white.opacity(0.85) : Color.clear,
                                in: RoundedRectangle(cornerRadius: 9))
                }.buttonStyle(PressStyle())
            }
        }
        .padding(3)
        .background(Color.gray.opacity(0.10), in: RoundedRectangle(cornerRadius: 11))
    }
}
/// Custom switch matching Windows toggle.
struct FlinkToggle: View {
    @Binding var isOn: Bool
    var body: some View {
        Button { withAnimation(.spring(response: 0.28, dampingFraction: 0.75)) { isOn.toggle() } } label: {
            ZStack(alignment: isOn ? .trailing : .leading) {
                Capsule().fill(isOn ? Color.blue : Color.gray.opacity(0.45))
                    .frame(width: 46, height: 26)
                Circle().fill(Color.white).frame(width: 20, height: 20).padding(3)
            }
        }.buttonStyle(PressStyle())
    }
}
struct FlinkProgress: View {
    var fraction: Double?
    var body: some View {
        GeometryReader { g in
            ZStack(alignment: .leading) {
                Capsule().fill(Color.gray.opacity(0.18))
                Capsule().fill(Color.blue)
                    .frame(width: g.size.width * CGFloat(min(1, max(0, fraction ?? 0))))
            }
        }.frame(height: 5)
    }
}
struct PrimaryButton: View {
    var title: String; var disabled = false; var action: () -> Void
    var body: some View {
        Button(action: action) {
            Text(title).font(.headline).foregroundStyle(.white)
                .frame(maxWidth: .infinity).padding(.vertical, 11)
                .background(disabled ? Color.gray.opacity(0.5)
                                     : Color(red: 0.10, green: 0.42, blue: 1.0),
                            in: RoundedRectangle(cornerRadius: 11))
        }.buttonStyle(PressStyle()).disabled(disabled)
    }
}

struct PillButton: View {
    var title: String; var destructive = false; var disabled = false; var action: () -> Void
    var body: some View {
        Button(action: action) {
            Text(title).font(.callout.weight(.medium))
                .foregroundStyle(destructive ? Color.red : Color(red: 0.12, green: 0.14, blue: 0.18))
                .padding(.horizontal, 14).padding(.vertical, 7)
                .background(Color.white.opacity(0.85), in: Capsule())
                .overlay(Capsule().stroke(Color.gray.opacity(0.22)))
        }.buttonStyle(PressStyle()).disabled(disabled).opacity(disabled ? 0.5 : 1)
    }
}

/// Circular flag chip parsed from node name (region keyword or flag emoji).
struct FlagChip: View {
    var nodeName: String; var size: CGFloat = 40
    var flag: String {
        let map: [(String, String)] = [
            ("日本", "🇯🇵"), ("东京", "🇯🇵"), ("大阪", "🇯🇵"),
            ("新加坡", "🇸🇬"), ("香港", "🇭🇰"), ("台湾", "🇹🇼"), ("台北", "🇹🇼"),
            ("韩国", "🇰🇷"), ("首尔", "🇰🇷"), ("美国", "🇺🇸"), ("洛杉矶", "🇺🇸"),
            ("澳门", "🇲🇴"), ("英国", "🇬🇧"), ("伦敦", "🇬🇧"), ("德国", "🇩🇪"),
            ("法国", "🇫🇷"), ("加拿大", "🇨🇦"), ("澳大利亚", "🇦🇺"), ("悉尼", "🇦🇺"),
            ("荷兰", "🇳🇱"), ("印度", "🇮🇳"), ("泰国", "🇹🇭"), ("越南", "🇻🇳"),
            ("马来西亚", "🇲🇾"), ("菲律宾", "🇵🇭"), ("印尼", "🇮🇩"), ("俄罗斯", "🇷🇺"),
            ("土耳其", "🇹🇷"), ("巴西", "🇧🇷"), ("墨西哥", "🇲🇽"), ("西班牙", "🇪🇸"),
            ("意大利", "🇮🇹"), ("瑞士", "🇨🇭"), ("瑞典", "🇸🇪"), ("波兰", "🇵🇱"),
        ]
        for (k, v) in map where nodeName.contains(k) { return v }
        for ch in nodeName.unicodeScalars where (0x1F1E6...0x1F1FF).contains(ch.value) {
            return String(nodeName.prefix(2))
        }
        return "🌐"
    }
    var body: some View {
        Text(flag).font(.system(size: size * 0.62))
            .frame(width: size, height: size)
            .background(Color.white.opacity(0.8), in: Circle())
            .overlay(Circle().stroke(Color.gray.opacity(0.18)))
            .clipShape(Circle())
    }
}


/// GitHub octocat, same vector path as Windows (SF Symbol cat needs macOS 14).
struct GitHubMark: Shape {
    func path(in rect: CGRect) -> Path {
        // Cubic segments pre-parsed from the Windows XAML path data
        // (24x24 viewBox): (c1x,c1y,c2x,c2y,x,y) absolute, start (12,0.297)
        let segs: [(Double,Double,Double,Double,Double,Double)] = [
            (5.370,0.297,0.000,5.670,0.000,12.297),(0.000,17.600,3.438,22.097,8.205,23.682),
            (8.805,23.795,9.025,23.424,9.025,23.105),(9.025,22.820,9.015,22.065,9.010,21.065),
            (5.672,21.789,4.968,19.455,4.968,19.455),(4.422,18.070,3.633,17.700,3.633,17.700),
            (2.546,16.956,3.717,16.971,3.717,16.971),(4.922,17.055,5.555,18.207,5.555,18.207),
            (6.625,20.042,8.364,19.512,9.050,19.205),(9.158,18.429,9.467,17.900,9.810,17.600),
            (7.145,17.300,4.344,16.268,4.344,11.670),(4.344,10.360,4.809,9.290,5.579,8.450),
            (5.444,8.147,5.039,6.927,5.684,5.274),(5.684,5.274,6.689,4.952,8.984,6.504),
            (9.944,6.237,10.964,6.105,11.984,6.099),(13.004,6.105,14.024,6.237,14.984,6.504),
            (17.264,4.952,18.269,5.274,18.269,5.274),(18.914,6.927,18.509,8.147,18.389,8.450),
            (19.154,9.290,19.619,10.360,19.619,11.670),(19.619,16.280,16.814,17.295,14.144,17.590),
            (14.564,17.950,14.954,18.686,14.954,19.810),(14.954,21.416,14.939,22.706,14.939,23.096),
            (14.939,23.411,15.149,23.786,15.764,23.666),(20.565,22.092,24.000,17.592,24.000,12.297),
            (24.000,5.670,18.627,0.297,12.000,0.297),
        ]
        let sx = rect.width / 24, sy = rect.height / 24
        func pt(_ x: Double, _ y: Double) -> CGPoint {
            CGPoint(x: rect.minX + x * sx, y: rect.minY + y * sy)
        }
        var path = Path()
        path.move(to: pt(12, 0.297))
        for sg in segs {
            path.addCurve(to: pt(sg.4, sg.5), control1: pt(sg.0, sg.1), control2: pt(sg.2, sg.3))
        }
        path.closeSubpath()
        return path
    }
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
            .background(ZStack { RoundedRectangle(cornerRadius: 18).fill(.ultraThinMaterial); RoundedRectangle(cornerRadius: 18).fill(Color.white.opacity(0.45)) })
            .overlay(
                RoundedRectangle(cornerRadius: 18)
                    .stroke(LinearGradient(colors: [.white.opacity(0.75), .white.opacity(0.12)],
                                           startPoint: .top, endPoint: .bottom), lineWidth: 1))
    }
}

struct GlassBackground: View {
    var body: some View {
        ZStack {
            LinearGradient(colors: [Color(red: 0.88, green: 0.93, blue: 1.0),
                                    Color(red: 0.96, green: 0.98, blue: 1.0), .white],
                           startPoint: .topLeading, endPoint: .bottomTrailing)
            RadialGradient(colors: [Color.blue.opacity(0.16), .clear],
                           center: .topLeading, startRadius: 0, endRadius: 520)
            RadialGradient(colors: [Color.cyan.opacity(0.12), .clear],
                           center: .topTrailing, startRadius: 0, endRadius: 460)
            RadialGradient(colors: [Color.blue.opacity(0.08), .clear],
                           center: .bottomTrailing, startRadius: 0, endRadius: 420)
        }
        .ignoresSafeArea()
    }
}

/// Top-right shell logos. Windows order: home F→Telegram→GitHub,
/// login Telegram→F(官网)→GitHub. Always in the outer shell
/// strip at the window corner, never inside the content panel.
struct SocialLogos: View {
    enum Order { case home, login }
    var order: Order = .home
    private var fButton: some View {
        Button { openURL(order == .home ? "https://web.flinkvpn.com"
                                        : "https://flinkvpn.com") } label: {
            if let logo = logoImage() {
                Image(nsImage: logo).resizable().frame(width: 24, height: 24)
            }
        }.buttonStyle(PressStyle())
            .help(order == .home ? "打开用户中心" : "官网")
            .hoverHighlight(corner: 12)
    }
    private var telegramButton: some View {
        Button { openURL("https://t.me/flyline_vpn_bot") } label: {
            Image(systemName: "paperplane.fill").font(.system(size: 13))
                .foregroundStyle(.white).frame(width: 26, height: 26)
                .background(Color(red: 0.15, green: 0.62, blue: 0.92), in: Circle())
        }.buttonStyle(PressStyle()).help("Telegram").hoverHighlight(corner: 13)
    }
    private var githubButton: some View {
        Button { openURL("https://github.com/gccltd/flylink-desktop") } label: {
            GitHubMark().fill(Color(red: 0.09, green: 0.09, blue: 0.09))
                .frame(width: 24, height: 24)
        }.buttonStyle(PressStyle()).help("GitHub").hoverHighlight(corner: 12)
    }
    var body: some View {
        HStack(spacing: 14) {
            if order == .home {
                fButton; telegramButton; githubButton
            } else {
                telegramButton; fButton; githubButton
            }
        }
    }
}


/// Rounded top-leading corner only (Windows login form panel;
/// UnevenRoundedRectangle is not in the macOS 13 SDK here).
struct TopLeadingRounded: Shape {
    var radius: CGFloat = 16
    func path(in rect: CGRect) -> Path {
        var path = Path()
        path.move(to: CGPoint(x: rect.minX, y: rect.minY + radius))
        path.addQuadCurve(to: CGPoint(x: rect.minX + radius, y: rect.minY),
                          control: CGPoint(x: rect.minX, y: rect.minY))
        path.addLine(to: CGPoint(x: rect.maxX, y: rect.minY))
        path.addLine(to: CGPoint(x: rect.maxX, y: rect.maxY))
        path.addLine(to: CGPoint(x: rect.minX, y: rect.maxY))
        path.closeSubpath()
        return path
    }
}

struct ContentView: View {
    @EnvironmentObject var state: AppState
    @EnvironmentObject var engine: Engine
    @State var page: Page = .home
    var forceLogin = false
    var body: some View {
        // 未登录:整窗登录区,不进侧栏+内容面板(与 Windows 一致)。
        if !state.isSignedIn || forceLogin {
            ZStack {
                GlassBackground()
                LoginView()
            }
        } else {
        HStack(spacing: 0) {
            sidebar
                .frame(width: 216)
                .background(LinearGradient(colors: [Color(red: 0.94, green: 0.97, blue: 1.0), .white],
                                           startPoint: .top, endPoint: .bottom))
                .overlay(alignment: .trailing) {
                    Rectangle().fill(Color.white.opacity(0.35)).frame(width: 1)
                }
            // Two-part shell like Windows: outer shell + rounded
            // content panel inset. The F/Telegram/GitHub logos sit
            // in the shell strip at the window's top-right corner,
            // OUTSIDE/above the content panel (Yi 2026-12-24:
            // 右上角 logo 放到界面右上角,不放内容区).
            VStack(spacing: 0) {
                shellTopBar
                ZStack {
                    GlassBackground()
                    Group {
                        switch page {
                        case .home: HomeView(goNodes: { page = .nodes })
                        case .nodes: NodesView()
                        case .account: AccountView()
                        case .settings: SettingsView()
                        }
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity,
                           alignment: .topLeading)
                }
                .clipShape(RoundedRectangle(cornerRadius: 16))
                .overlay(RoundedRectangle(cornerRadius: 16)
                    .stroke(Color.white.opacity(0.65), lineWidth: 1))
                .overlay(alignment: .topTrailing) {
                    statusCapsule.padding(.top, 16).padding(.trailing, 22)
                }
                .padding(.trailing, 10).padding(.bottom, 10)
            }
            .background(Color(red: 0.90, green: 0.94, blue: 1.0))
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
            .padding(.horizontal, 20).padding(.top, 52).padding(.bottom, 16) // logo 在红绿灯(关闭/缩放)按钮下方
            ForEach(Page.allCases) { p in
                Button { page = p } label: {
                    HStack(spacing: 10) {
                        Image(systemName: p.icon).frame(width: 20)
                        Text(p.rawValue).font(.body.weight(page == p ? .semibold : .regular))
                        Spacer()
                    }
                    .foregroundStyle(page == p ? Color.blue : Color.primary)
                    .padding(.horizontal, 12).padding(.vertical, 9)
                    .background(page == p ? Color.blue.opacity(0.14) : .clear,
                                in: Capsule())
                    .hoverHighlight(corner: 20)
                }
                .buttonStyle(PressStyle())
                .padding(.horizontal, 10)
            }
            Spacer()
            // Bottom account block like Windows (avatar + plan + email + buy/renew)
            HStack(alignment: .top, spacing: 10) {
                ZStack {
                    Circle().fill(LinearGradient(colors: [.blue, Color(red: 0.35, green: 0.3, blue: 1)],
                                                 startPoint: .topLeading, endPoint: .bottomTrailing))
                        .frame(width: 38, height: 38)
                    Text("F").font(.headline.bold()).foregroundStyle(.white)
                }
                VStack(alignment: .leading, spacing: 1) {
                    Text(state.planName.isEmpty ? (state.isSignedIn ? "订阅套餐" : "未登录") : state.planName)
                        .font(.subheadline.bold()).lineLimit(1)
                    Text(state.email ?? "登录后同步套餐").font(.caption)
                        .foregroundStyle(.secondary).lineLimit(1)
                    Button("购买/续费套餐 ›") { openURL("https://web.flinkvpn.com/#portal=marketplace") }
                        .buttonStyle(PressStyle()).font(.caption.bold()).foregroundStyle(.blue)
                    HStack(spacing: 5) {
                        Circle().fill(engine.connected ? .green : .gray).frame(width: 7, height: 7)
                        Text(engine.connected ? "已连接" : "未连接").font(.caption2).foregroundStyle(.secondary)
                        Text("· 版本 0.2.2").font(.caption2).foregroundStyle(.secondary)
                    }
                }
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 14).padding(.bottom, 16)
        }
    }

    /// Shell strip at the window top-right (outside content panel).
    private var shellTopBar: some View {
        HStack(spacing: 14) {
            Spacer()
            SocialLogos(order: .home)
        }
        .padding(.trailing, 18).frame(height: 46)
    }

    private var statusCapsule: some View {
        Group {
            if engine.connected, let since = engine.connectedSince {
                TimelineView(.periodic(from: .now, by: 1)) { _ in
                    HStack(spacing: 6) {
                        Circle().fill(Color.green).frame(width: 8, height: 8)
                        Text("已连接 \(elapsed(since))").font(.caption.bold())
                    }
                    .padding(.horizontal, 12).padding(.vertical, 6)
                    .background(.ultraThinMaterial, in: Capsule())
                    .overlay(Capsule().stroke(Color.white.opacity(0.6)))
                }
            } else {
                HStack(spacing: 6) {
                    Circle().fill(Color.gray).frame(width: 8, height: 8)
                    Text(engine.connecting ? "连接中…" : "未连接").font(.caption.bold())
                }
                .padding(.horizontal, 12).padding(.vertical, 6)
                .background(.ultraThinMaterial, in: Capsule())
                .overlay(Capsule().stroke(Color.white.opacity(0.6)))
            }
        }
    }

    private func elapsed(_ since: Date) -> String {
        let s = Int(Date().timeIntervalSince(since))
        return String(format: "%02d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
    }
}

/// Login, Windows LoginPage parity: left shield panel, right
/// form panel below a shell strip whose Telegram/F/GitHub logos
/// sit at the window's top-right corner (outside the form).
/// Tabs 账号登录/订阅链接; account form is email + password +
/// 记住我/忘记密码, TOTP 双重验证 field appears only when the
/// server asks (SOFTWARE_TOKEN_MFA), then 登录 / 恢复登录 /
/// 通过 FlinkVPN 登录 (web) / 注册 / 帮助·条款·隐私.
struct LoginView: View {
    @EnvironmentObject var state: AppState
    @State private var tab = 0            // 0 account, 1 sublink
    @State private var email = ""
    @State private var password = ""
    @State private var showPassword = false
    @State private var remember = true
    @State private var totpCode = ""
    @State private var subLink = ""
    var body: some View {
        HStack(spacing: 0) {
            // Left shield panel like Windows login
            VStack(alignment: .leading, spacing: 14) {
                HStack(spacing: 9) {
                    if let logo = logoImage() {
                        Image(nsImage: logo).resizable().frame(width: 36, height: 36)
                    }
                    Text("FlinkVPN").font(.title3.bold()).italic()
                        .foregroundStyle(Color(red: 0, green: 0.43, blue: 1))
                }
                Spacer()
                Text("安全连接，").font(.system(size: 32, weight: .regular))
                    + Text("隐私优先。").font(.system(size: 32, weight: .regular))
                        .foregroundColor(Color(red: 0.10, green: 0.42, blue: 1))
                Text("登录后即可查看套餐、选择节点。").foregroundStyle(.secondary)
                if let shield = resourceImage("shield.png") {
                    Image(nsImage: shield).resizable().scaledToFit()
                        .frame(maxWidth: 340)
                }
                Spacer()
            }
            .padding(.top, 56).padding(.horizontal, 36).padding(.bottom, 32)
            .frame(width: 400) // logo 在红绿灯按钮下方
            // Right: shell strip (logos at window top-right) + form panel
            VStack(spacing: 0) {
                HStack(spacing: 14) {
                    Spacer()
                    SocialLogos(order: .login)
                }
                .padding(.trailing, 18).frame(height: 46)
                ScrollView {
                    form
                        .frame(maxWidth: 420, alignment: .leading)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(.horizontal, 48).padding(.vertical, 18)
                }
                .background(Color.white.opacity(0.72))
                .clipShape(TopLeadingRounded(radius: 16))
                .overlay(TopLeadingRounded(radius: 16)
                    .stroke(Color.white.opacity(0.65), lineWidth: 1))
            }
        }
    }

    private var form: some View {
        VStack(alignment: .leading, spacing: 12) {
            SegControl(options: ["账号登录", "订阅链接"], selection: $tab)
            Text("欢迎回来").font(.system(size: 30, weight: .regular))
                .padding(.top, 4)
            Text(tab == 0 ? "使用邮箱和密码登录 FlinkVPN"
                          : "粘贴订阅链接即可使用")
                .foregroundStyle(.secondary)
            if tab == 0 {
                fieldLabel("电子邮箱")
                loginField(icon: "envelope") {
                    TextField("邮箱", text: $email)
                        .textFieldStyle(.plain)
                        .autocorrectionDisabled()
                }
                fieldLabel("密码")
                loginField(icon: "lock") {
                    Group {
                        if showPassword {
                            TextField("请输入密码", text: $password)
                        } else {
                            SecureField("请输入密码", text: $password)
                        }
                    }
                    .textFieldStyle(.plain)
                    Button { showPassword.toggle() } label: {
                        Image(systemName: showPassword ? "eye.slash" : "eye")
                            .foregroundStyle(.secondary)
                    }.buttonStyle(PressStyle())
                        .help(showPassword ? "隐藏密码" : "显示密码")
                }
                HStack {
                    Button { remember.toggle() } label: {
                        HStack(spacing: 7) {
                            ZStack {
                                RoundedRectangle(cornerRadius: 5)
                                    .fill(remember
                                          ? Color(red: 0.10, green: 0.42, blue: 1)
                                          : Color.white)
                                    .frame(width: 20, height: 20)
                                    .overlay(RoundedRectangle(cornerRadius: 5)
                                        .stroke(Color.gray.opacity(0.4)))
                                if remember {
                                    Image(systemName: "checkmark")
                                        .font(.system(size: 11, weight: .bold))
                                        .foregroundStyle(.white)
                                }
                            }
                            Text("记住我")
                        }
                    }.buttonStyle(PressStyle()).hoverHighlight(corner: 8)
                    Spacer()
                    Button("忘记密码？") { openURL("https://web.flinkvpn.com/") }
                        .buttonStyle(PressStyle()).foregroundStyle(.blue)
                        .hoverHighlight(corner: 8)
                }
                .font(.callout)
                if state.totpRequired {
                    fieldLabel("双重验证")
                    loginField(icon: "number") {
                        TextField("6 位验证码", text: $totpCode)
                            .textFieldStyle(.plain)
                            .autocorrectionDisabled()
                    }
                    Text("输入验证器应用上的 6 位动态验证码。")
                        .font(.caption).foregroundStyle(.secondary)
                }
            } else {
                fieldLabel("订阅链接")
                loginField(icon: "link") {
                    TextField("粘贴订阅链接", text: $subLink)
                        .textFieldStyle(.plain)
                        .autocorrectionDisabled()
                }
                Text("链接仅保存在本机（Keychain 加密）。")
                    .font(.caption).foregroundStyle(.secondary)
            }
            PrimaryButton(
                title: state.busy ?? (tab == 1 ? "使用订阅链接  →"
                    : state.totpRequired ? "验证并登录  →" : "登录  →"),
                // Windows parity: button stays blue; empty fields
                // are reported on click, not by greying the button.
                disabled: state.busy != nil) {
                Task {
                    if tab == 1 {
                        await state.loginWithSubLink(subLink)
                    } else if state.totpRequired {
                        await state.submitTotp(code: totpCode)
                    } else {
                        await state.loginWithEmail(email: email,
                                                   password: password,
                                                   remember: remember)
                    }
                }
            }
            .onSubmit { /* Return in a field submits like the button */ }
            if let notice = state.notice {
                Text(notice).font(.callout).foregroundStyle(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            Button("恢复登录") { state.restore() }
                .buttonStyle(PressStyle()).foregroundStyle(.blue)
                .font(.callout).hoverHighlight(corner: 8)
            Button {
                Task { await state.loginWithWeb() }
            } label: {
                HStack(spacing: 10) {
                    if let logo = logoImage() {
                        Image(nsImage: logo).resizable().frame(width: 22, height: 22)
                    }
                    Text(state.busy == "等待浏览器确认…"
                         ? "等待浏览器确认…请在用户中心点确认"
                         : "通过 FlinkVPN 登录")
                        .font(.body)
                }
                .frame(maxWidth: .infinity).padding(.vertical, 10)
                .background(Color.white.opacity(0.85), in: Capsule())
                .overlay(Capsule().stroke(
                    Color(red: 0.56, green: 0.72, blue: 1), lineWidth: 1))
            }
            .buttonStyle(PressStyle()).disabled(state.busy != nil)
            .hoverHighlight(corner: 24)
            HStack(spacing: 6) {
                Spacer()
                Text("还没有账户？").foregroundStyle(.secondary)
                Button("立即注册") {
                    openURL("https://web.flinkvpn.com/web/register/")
                }.buttonStyle(PressStyle()).foregroundStyle(.blue)
                    .hoverHighlight(corner: 8)
                Spacer()
            }
            .font(.callout)
            HStack(spacing: 10) {
                Spacer()
                Button("帮助中心") { openURL("https://flinkvpn.com/use") }
                Text("|").foregroundStyle(.secondary)
                Button("服务条款") { openURL("https://flinkvpn.com/terms") }
                Text("|").foregroundStyle(.secondary)
                Button("隐私政策") { openURL("https://flinkvpn.com/privacy") }
                Spacer()
            }
            .buttonStyle(PressStyle()).font(.callout)
            .foregroundStyle(.secondary)
        }
    }

    private func fieldLabel(_ text: String) -> some View {
        Text(text).font(.callout)
    }
    private func loginField<Content: View>(
        icon: String, @ViewBuilder content: () -> Content) -> some View {
        HStack(spacing: 10) {
            Image(systemName: icon).foregroundStyle(.secondary)
                .frame(width: 18)
            content()
        }
        .padding(.horizontal, 14).frame(height: 46)
        .background(Color.white.opacity(0.9),
                    in: RoundedRectangle(cornerRadius: 9))
        .overlay(RoundedRectangle(cornerRadius: 9)
            .stroke(Color.gray.opacity(0.28), lineWidth: 1))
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
            VStack(alignment: .leading, spacing: 12) {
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
                        FlagChip(nodeName: state.selectedNode)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(state.selectedNode.isEmpty ? "未选择节点" : state.selectedNode)
                                .font(.headline).lineLimit(1)
                            Text(selected.map { "\($0.protocolName.lowercased()) · 已选择" } ?? "登录并同步订阅后显示")
                                .font(.caption).foregroundStyle(.secondary)
                        }
                        Spacer()
                        HStack(spacing: 6) {
                            signalBars(delay: selected?.delayMs)
                            Text(selected?.delayMs.map { "\($0) ms" } ?? "—")
                                .font(.caption).foregroundStyle(.secondary)
                        }
                        .padding(.horizontal, 10).padding(.vertical, 6)
                        .background(Color.gray.opacity(0.10), in: Capsule())
                        Button("切换节点 ›") { goNodes() }.buttonStyle(PressStyle()).foregroundStyle(.blue).bold()
                    }
                }
                HStack(spacing: 14) {
                    speedCard(title: "下载速度", icon: "arrow.down", color: .blue,
                              speed: engine.downSpeed, total: engine.downTotal, history: engine.downHistory)
                    speedCard(title: "上传速度", icon: "arrow.up", color: .purple,
                              speed: engine.upSpeed, total: engine.upTotal, history: engine.upHistory)
                    GlassCard {
                        VStack(alignment: .leading, spacing: 8) {
                            CardTitle(title: "连接信息", icon: "shield", color: .green)
                            row("协议", selected?.protocolName ?? "—"); Divider()
                            row("延迟", selected?.delayMs.map { "\($0) ms" } ?? "—"); Divider()
                            HStack {
                                Text("剩余").foregroundStyle(.secondary); Spacer()
                                Text(state.remainingText.isEmpty ? "—" : state.remainingText)
                                    .bold().foregroundStyle(.blue)
                                if !state.usageText.isEmpty {
                                    Text("/ \(state.usageText.split(separator: "/").last?.trimmingCharacters(in: .whitespaces) ?? "")")
                                        .foregroundStyle(.secondary)
                                }
                            }
                            FlinkProgress(fraction: state.usageFraction)
                        }
                    }
                }
                .frame(height: 152)
                HStack(spacing: 14) {
                    GlassCard {
                        VStack(alignment: .leading, spacing: 6) {
                            CardTitle(title: "出口 IP", icon: "globe", color: .blue)
                            HStack {
                                Text(engine.exitIP).font(.title3.bold())
                                if engine.connected {
                                    Button { Task { await engine.fetchExitIP() } } label: {
                                        Image(systemName: "arrow.clockwise")
                                    }.buttonStyle(PressStyle())
                                }
                            }
                            Text(engine.connected ? "当前真实出口" : "连接后显示真实出口")
                                .font(.caption).foregroundStyle(.secondary)
                        }
                    }
                    GlassCard {
                        VStack(alignment: .leading, spacing: 8) {
                            CardTitle(title: "分流模式", icon: "square.stack.3d.up", color: .indigo)
                            SegControl(options: ["全局模式", "规则模式", "自动分流"],
                                       selection: Binding(get: { engine.mode },
                                                          set: { engine.setMode($0) }))
                            Text(engine.mode == 0 ? "全部流量走节点" : (engine.mode == 1 ? "按规则匹配，首条命中的规则生效" : "自动选择每条连接的走向"))
                                .font(.caption).foregroundStyle(.secondary)
                        }
                    }
                    GlassCard {
                        HStack {
                            VStack(alignment: .leading, spacing: 4) {
                                CardTitle(title: "自动重连", icon: "info.circle", color: .blue)
                                Text("启动后自动连接").font(.caption).foregroundStyle(.secondary)
                                Text(autoReconnect ? "当前：已开启" : "当前：未开启").font(.caption).foregroundStyle(.secondary)
                            }
                            Spacer()
                            FlinkToggle(isOn: $autoReconnect)
                        }
                    }
                }
                .frame(height: 110)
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
                .frame(width: 204, height: 204)
                .scaleEffect(breathing ? 1.10 : 0.94)
                .opacity(breathing ? 0.45 : 0.9)
                .animation(.easeInOut(duration: 1.4).repeatForever(autoreverses: true), value: breathing)
            Circle().stroke((on ? Color.green : Color.blue).opacity(0.35),
                            style: StrokeStyle(lineWidth: 1, dash: [4, 6]))
                .frame(width: 172, height: 172)
            Button {
                Task { on ? await engine.disconnect() : await engine.connect() }
            } label: {
                VStack(spacing: 2) {
                    Image(systemName: "power").font(.system(size: 44, weight: .semibold))
                    Text(engine.connecting ? "连接中…" : (on ? "已连接" : "点击连接"))
                        .font(.caption.bold())
                }
                .foregroundStyle(.white)
                .frame(width: 122, height: 122)
                .background(LinearGradient(colors: on ? [.green, Color(red: 0.05, green: 0.65, blue: 0.35)]
                                                   : [.blue, Color(red: 0.1, green: 0.45, blue: 1)],
                                           startPoint: .top, endPoint: .bottom), in: Circle())
                .overlay(Circle().stroke(Color.white.opacity(0.55), lineWidth: 1))
            }
            .buttonStyle(PressStyle())
            .disabled(engine.connecting)
        }
        .frame(maxWidth: .infinity).frame(height: 196)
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
                CardTitle(title: title, icon: icon, color: color)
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
                Text("\(title == "下载速度" ? "总下载" : "总上传") \(state.fmtBytes(total))").font(.caption).foregroundStyle(.secondary)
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
                    Text("节点选择").font(.largeTitle.bold())
                    Text("\(state.nodes.count) 个节点 · \(state.syncState)").foregroundStyle(.secondary)
                }
                Spacer()
                PillButton(title: probing ? "测速中…" : "刷新延迟", disabled: probing) { probeAll() }
                PillButton(title: state.syncState == "同步中…" ? "同步中…" : "同步", disabled: state.syncState == "同步中…") {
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
                                    FlagChip(nodeName: node.name, size: 36)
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
                                .hoverHighlight(corner: 14)
                            }
                            .buttonStyle(PressStyle())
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
    private let entries: [(String, String, String, String)] = [
        ("购买与续费", "套餐管理及服务续费", "cart", "marketplace"),
        ("礼品卡", "兑换和管理礼品卡", "gift", "giftcard"),
        ("钱包充值", "账户余额管理", "wallet.pass", "wallet"),
        ("邀请好友", "邀请奖励与推广", "person.2", "invite"),
        ("我的订单", "查看历史订单和支付记录", "doc.text", "orders"),
        ("账户安全", "登录和安全设置", "lock.shield", "security"),
    ]
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                Text("账户中心").font(.largeTitle.bold())
                Text("管理您的账户信息、套餐和服务").foregroundStyle(.secondary)
                GlassCard {
                    VStack(alignment: .leading, spacing: 10) {
                        HStack(spacing: 12) {
                            ZStack {
                                Circle().fill(LinearGradient(colors: [.blue, Color(red: 0.35, green: 0.3, blue: 1)],
                                                             startPoint: .topLeading, endPoint: .bottomTrailing))
                                    .frame(width: 48, height: 48)
                                Text("F").font(.title3.bold()).foregroundStyle(.white)
                            }
                            VStack(alignment: .leading, spacing: 2) {
                                Text(state.email ?? "未登录").font(.headline)
                                Text(state.authKind == "sublink" ? "订阅链接登录" : "个人账户")
                                    .font(.caption).foregroundStyle(.secondary)
                            }
                            Spacer()
                            Text(state.syncState).font(.caption).foregroundStyle(.secondary)
                            PillButton(title: state.syncState == "同步中…" ? "同步中…" : "同步", disabled: state.syncState == "同步中…") {
                                Task {
                                    if state.authKind == "sublink",
                                       let link = state.keychainGet("sublink") { await state.syncSubLink(link) }
                                    else { await state.syncPortal() }
                                }
                            }
                        }
                        Divider()
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text("我的套餐").font(.caption).foregroundStyle(.secondary)
                                Text(state.planName.isEmpty ? "—" : state.planName).font(.headline)
                            }
                            Spacer()
                            VStack(alignment: .trailing, spacing: 2) {
                                Text(state.remainingText.isEmpty ? "—" : state.remainingText)
                                    .font(.title3.bold()).foregroundStyle(.blue)
                                Text("剩余可用流量\(state.usageText.isEmpty ? "" : " / 总流量 \(state.usageText.split(separator: "/").last?.trimmingCharacters(in: .whitespaces) ?? "")")")
                                    .font(.caption).foregroundStyle(.secondary)
                            }
                        }
                        FlinkProgress(fraction: state.usageFraction)
                        HStack {
                            Text("剩余比例").foregroundStyle(.secondary); Spacer()
                            Text(state.usageFraction.map { "\(Int($0 * 100))%" } ?? "—")
                        }.font(.callout)
                    }
                }
                HStack {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("网页服务").font(.headline)
                        Text("将在默认浏览器中打开").font(.caption).foregroundStyle(.secondary)
                    }
                    Spacer()
                }
                LazyVGrid(columns: [GridItem(.flexible()), GridItem(.flexible())], spacing: 12) {
                    ForEach(entries, id: \.0) { e in
                        Button { openURL("https://web.flinkvpn.com/#portal=\(e.3)") } label: {
                            HStack(spacing: 10) {
                                ChipIcon(icon: e.2, color: .blue)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(e.0).font(.body.bold()).foregroundStyle(.primary)
                                    Text(e.1).font(.caption).foregroundStyle(.secondary)
                                }
                                Spacer()
                                Text("↗").foregroundStyle(.secondary)
                            }
                            .padding(14)
                            .background(ZStack { RoundedRectangle(cornerRadius: 14).fill(.ultraThinMaterial)
                                                 RoundedRectangle(cornerRadius: 14).fill(Color.white.opacity(0.45)) })
                            .overlay(RoundedRectangle(cornerRadius: 14).stroke(Color.white.opacity(0.6)))
                            .hoverHighlight(corner: 14)
                        }.buttonStyle(PressStyle())
                    }
                }
                GlassCard {
                    HStack {
                        VStack(alignment: .leading, spacing: 2) {
                            Text("账户服务状态").font(.headline)
                            Text("数据同步 · \(state.syncState)").font(.caption).foregroundStyle(.secondary)
                        }
                        Spacer()
                        PillButton(title: "退出登录", destructive: true) { state.signOut() }
                    }
                }
            }.padding(24)
        }
    }
}

struct SettingsView: View {
    @EnvironmentObject var engine: Engine
    @AppStorage("autoConnect") private var autoConnect = false
    @AppStorage("closeToMenuBar") private var closeToMenuBar = true
    @AppStorage("syncInterval") private var syncInterval = 0
    @State private var updateText = "检查更新"
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                HStack {
                    Text("系统设置").font(.largeTitle.bold())
                    Spacer()
                    Text("● 自动保存到本机").font(.caption).foregroundStyle(.secondary)
                        .padding(.horizontal, 12).padding(.vertical, 6)
                        .background(.ultraThinMaterial, in: Capsule())
                        .overlay(Capsule().stroke(Color.white.opacity(0.6)))
                }
                Text("通用").font(.headline)
                GlassCard {
                    VStack(spacing: 12) {
                        settingRow(icon: "power", title: "启动后自动连接",
                                   sub: "打开 FlinkVPN 后自动连接已保存节点。") {
                            HStack(spacing: 8) {
                                Text(autoConnect ? "已开启" : "已关闭").foregroundStyle(.secondary)
                                FlinkToggle(isOn: $autoConnect)
                            }
                        }
                        Divider()
                        settingRow(icon: "macwindow", title: "关闭窗口时",
                                   sub: "保留在菜单栏可快速打开和连接。") {
                            SegControl(options: ["保留菜单栏", "退出应用"],
                                       selection: Binding(get: { closeToMenuBar ? 0 : 1 },
                                                          set: { closeToMenuBar = $0 == 0 }))
                                .frame(width: 220)
                        }
                    }
                }
                Text("连接").font(.headline)
                GlassCard {
                    VStack(spacing: 12) {
                        settingRow(icon: "arrow.triangle.2.circlepath", title: "订阅自动同步",
                                   sub: "按间隔自动同步订阅与套餐；节点页可随时手动刷新。") {
                            SegControl(options: ["30 分钟", "6 小时", "24 小时"],
                                       selection: $syncInterval).frame(width: 260)
                        }
                        Divider()
                        settingRow(icon: "shield", title: "引擎",
                                   sub: "连接时系统会弹出管理员授权，用于启动 TUN 引擎。") {
                            Text(engine.engineInstalled ? "Mihomo 已安装" : "未安装")
                                .foregroundStyle(engine.engineInstalled ? .green : .red)
                        }
                    }
                }
                Text("外观与语言").font(.headline)
                GlassCard {
                    VStack(spacing: 12) {
                        settingRow(icon: "circle.lefthalf.filled", title: "应用主题", sub: nil) {
                            Text("跟随系统").foregroundStyle(.secondary)
                        }
                        Divider()
                        settingRow(icon: "character", title: "界面语言", sub: nil) {
                            Text("简体中文").foregroundStyle(.secondary)
                        }
                        Divider()
                        settingRow(icon: "arrow.down.circle", title: "版本 0.2.2 · Mac 原生版", sub: nil) {
                            PillButton(title: updateText) { checkUpdate() }
                        }
                    }
                }
            }.padding(24)
        }
    }
    private func settingRow<Accessory: View>(icon: String, title: String, sub: String?,
                                             @ViewBuilder accessory: () -> Accessory) -> some View {
        HStack(spacing: 12) {
            ChipIcon(icon: icon, color: .blue)
            VStack(alignment: .leading, spacing: 2) {
                Text(title)
                if let sub { Text(sub).font(.caption).foregroundStyle(.secondary) }
            }
            Spacer()
            accessory()
        }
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

/// Menu-bar popup: vertical card like Windows tray.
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
                Text("FlinkVPN").font(.headline)
                Spacer()
                Button { openURL("https://web.flinkvpn.com") } label: {
                    Image(systemName: "gearshape").foregroundStyle(.secondary)
                }.buttonStyle(PressStyle())
            }
            // Big power + status + timer
            VStack(spacing: 8) {
                Button {
                    Task { engine.connected ? await engine.disconnect() : await engine.connect() }
                } label: {
                    Image(systemName: "power").font(.system(size: 30, weight: .semibold))
                        .foregroundStyle(.white).frame(width: 76, height: 76)
                        .background(LinearGradient(colors: engine.connected
                            ? [.green, Color(red: 0.05, green: 0.65, blue: 0.35)]
                            : [.blue, Color(red: 0.1, green: 0.45, blue: 1)],
                            startPoint: .top, endPoint: .bottom), in: Circle())
                        .overlay(Circle().stroke(Color.white.opacity(0.55)))
                }.buttonStyle(PressStyle()).disabled(engine.connecting)
                if engine.connected, let since = engine.connectedSince {
                    TimelineView(.periodic(from: .now, by: 1)) { _ in
                        Text("已连接 \(elapsedText(since))").font(.headline).foregroundStyle(.green)
                    }
                } else {
                    Text(engine.connecting ? "连接中…" : "未连接").font(.headline)
                        .foregroundStyle(.secondary)
                }
            }.frame(maxWidth: .infinity)
            Divider()
            if state.isSignedIn {
                HStack(spacing: 10) {
                    FlagChip(nodeName: state.selectedNode, size: 34)
                    VStack(alignment: .leading, spacing: 1) {
                        Text(state.selectedNode.isEmpty ? "未选择节点" : state.selectedNode)
                            .lineLimit(1)
                        Text("已选择节点").font(.caption).foregroundStyle(.secondary)
                    }
                    Spacer()
                    if let d = state.nodes.first(where: { $0.name == state.selectedNode })?.delayMs {
                        Text("\(d) ms").font(.caption).foregroundStyle(.secondary)
                    }
                    Text("›").foregroundStyle(.secondary)
                }
                if engine.connected {
                    HStack {
                        Text("出口 \(engine.exitIP)").font(.caption).foregroundStyle(.secondary)
                        Spacer()
                        Text("↓ \(state.fmtBytes(engine.downSpeed))/s  ↑ \(state.fmtBytes(engine.upSpeed))/s")
                            .font(.caption).foregroundStyle(.secondary)
                    }
                }
                VStack(alignment: .leading, spacing: 6) {
                    HStack {
                        Text("剩余流量").font(.caption).foregroundStyle(.secondary)
                        Spacer()
                        Text(state.remainingText.isEmpty ? "—" : state.remainingText)
                            .font(.caption.bold()).foregroundStyle(.blue)
                    }
                    FlinkProgress(fraction: state.usageFraction)
                }
                SegControl(options: ["全局", "规则", "自动"],
                           selection: Binding(get: { engine.mode },
                                              set: { engine.setMode($0) }))
            } else {
                Text("未登录，打开主界面登录后连接。").font(.callout).foregroundStyle(.secondary)
            }
            Divider()
            HStack {
                PillButton(title: "打开主窗口") {
                    NSApp.activate(ignoringOtherApps: true)
                    openWindow(id: "main")
                }
                Spacer()
                PillButton(title: "退出") { NSApplication.shared.terminate(nil) }
            }
        }
        .padding(16).frame(width: 300)
        .background(ZStack { GlassBackground() })
    }
    private func elapsedText(_ since: Date) -> String {
        let s = Int(Date().timeIntervalSince(since))
        return String(format: "%02d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
    }
}

enum RenderShots {
    @MainActor static func run(dir: String) {
        try? FileManager.default.createDirectory(atPath: dir, withIntermediateDirectories: true)
        let state = AppState.shared; let engine = Engine.shared
        let pages: [(String, AnyView)] = [
            ("mac-login", AnyView(LoginView().environmentObject(state)
                .frame(width: 1020, height: 700).background(GlassBackground()))),
            ("mac-home", AnyView(HomeView(goNodes: {}).environmentObject(state).environmentObject(engine)
                .frame(width: 780, height: 700).background(GlassBackground()))),
            ("mac-nodes", AnyView(NodesView().environmentObject(state).environmentObject(engine)
                .frame(width: 780, height: 700).background(GlassBackground()))),
            ("mac-account", AnyView(AccountView().environmentObject(state)
                .frame(width: 780, height: 700).background(GlassBackground()))),
            ("mac-settings", AnyView(SettingsView().environmentObject(engine)
                .frame(width: 780, height: 700).background(GlassBackground()))),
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

/// Real-window snapshots (own window bitmap, no screen-recording
/// permission needed). Fixture data is screenshot-only, labelled as such.
enum Snapshot {
    @MainActor static func run(dir: String) {
        try? FileManager.default.createDirectory(atPath: dir, withIntermediateDirectories: true)
        let app = NSApplication.shared
        app.setActivationPolicy(.regular)
        let state = AppState.shared; let engine = Engine.shared
        // Fixture for layout comparison only (same spirit as Windows shots)
        state.email = "fixture@example.com"; state.authKind = "web"
        state.planName = "订阅套餐"; state.syncState = "已同步"
        state.nodes = [
            NodeItem(id: "jp", name: "日本 · 东京 01", protocolName: "VLESS", host: "", port: 0, info: false, delayMs: 68),
            NodeItem(id: "sg", name: "新加坡 01", protocolName: "VLESS", host: "", port: 0, info: false, delayMs: 92),
            NodeItem(id: "hk", name: "中国香港 01", protocolName: "HY2", host: "", port: 0, info: false, delayMs: 45),
            NodeItem(id: "kr", name: "韩国 · 首尔 01", protocolName: "TUIC", host: "", port: 0, info: false, delayMs: 110),
            NodeItem(id: "us", name: "美国 · 洛杉矶 01", protocolName: "VLESS", host: "", port: 0, info: false, delayMs: 168),
        ]
        state.selectedNode = "日本 · 东京 01"
        state.usageText = "23.29 GB / 93.13 GB"
        state.remainingText = "69.84 GB"; state.usageFraction = 0.75
        let pages: [(String, Page, Bool)] = [
            ("mac-login", .home, true), ("mac-login-totp", .home, true),
            ("mac-home", .home, false),
            ("mac-nodes", .nodes, false), ("mac-account", .account, false),
            ("mac-settings", .settings, false),
        ]
        for (name, page, login) in pages {
            state.totpRequired = (name == "mac-login-totp")
            let view = ContentView(page: page, forceLogin: login)
                .environmentObject(state).environmentObject(engine)
                .frame(width: 1120, height: 744).preferredColorScheme(.light)
                .foregroundStyle(Color(red: 0.12, green: 0.14, blue: 0.18))
            let host = NSHostingView(rootView: view)
            host.frame = NSRect(x: 0, y: 0, width: 1120, height: 744)
            let win = NSWindow(contentRect: host.frame, styleMask: [.titled],
                               backing: .buffered, defer: false)
            win.contentView = host
            win.orderFront(nil)
            RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.6))
            host.layoutSubtreeIfNeeded()
            if let rep = host.bitmapImageRepForCachingDisplay(in: host.bounds) {
                host.cacheDisplay(in: host.bounds, to: rep)
                if let png = rep.representation(using: .png, properties: [:]) {
                    try? png.write(to: URL(fileURLWithPath: "\(dir)/\(name).png"))
                    print("wrote \(name).png")
                }
            } else { print("FAILED \(name)") }
            win.orderOut(nil)
        }
        // Menu-bar popup snapshot
        let menu = MenuBarView().environmentObject(state).environmentObject(engine).preferredColorScheme(.light).foregroundStyle(Color(red: 0.12, green: 0.14, blue: 0.18)).foregroundStyle(Color(red: 0.12, green: 0.14, blue: 0.18))
        let host = NSHostingView(rootView: menu)
        host.frame = NSRect(x: 0, y: 0, width: 300, height: 520)
        let win = NSWindow(contentRect: host.frame, styleMask: [.titled],
                           backing: .buffered, defer: false)
        win.contentView = host; win.orderFront(nil)
        RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.6))
        host.layoutSubtreeIfNeeded()
        if let rep = host.bitmapImageRepForCachingDisplay(in: host.bounds) {
            host.cacheDisplay(in: host.bounds, to: rep)
            if let png = rep.representation(using: .png, properties: [:]) {
                try? png.write(to: URL(fileURLWithPath: "\(dir)/mac-menubar.png"))
                print("wrote mac-menubar.png")
            }
        }
        win.orderOut(nil)
    }
}
