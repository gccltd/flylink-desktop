import SwiftUI
import AppKit

@main
struct FlinkVPNMacMain {
    static func main() {
        let args = CommandLine.arguments
        if args.contains("--weblogin-selftest") {
            Task {
                let ok = await WebLoginSelfTest.run()
                print("WEBLOGIN_SELFTEST", ok ? "PASS" : "FAIL")
                exit(ok ? 0 : 3)
            }
            RunLoop.main.run()
            return
        }
        if args.contains("--notice-selftest") {
            Task { @MainActor in
                AppState.shared.notice = "selftest"
                try? await Task.sleep(nanoseconds: 4_600_000_000)
                print("NOTICE_SELFTEST",
                      AppState.shared.notice == nil ? "PASS" : "FAIL")
                exit(AppState.shared.notice == nil ? 0 : 3)
            }
            RunLoop.main.run()
            return
        }
        if args.contains("--appearance-selftest") {
            let a = AppearanceSettings.shared
            let origLang = a.language, origTheme = a.theme
            a.language = .en; a.theme = .dark
            let ok = UserDefaults.standard.string(forKey: "appLanguage") == "en"
                && UserDefaults.standard.string(forKey: "appTheme") == "dark"
                && a.theme.colorScheme == .dark
                && tr("设置", "Settings") == "Settings"
                && localized("已同步") == "Synced"
                && localized("请求失败（500），请稍后重试。")
                    == "Request failed (500). Try again later."
                && localizedRegion("日本") == "Japan"
            a.language = .zh; a.theme = .system
            let ok2 = tr("设置", "Settings") == "设置"
                && a.theme.colorScheme == nil
            a.language = origLang; a.theme = origTheme
            print("APPEARANCE_SELFTEST", ok && ok2 ? "PASS" : "FAIL")
            exit(ok && ok2 ? 0 : 3)
        }
        if args.contains("--updater-selftest") {
            let ok = AppUpdater.selfTest() && AppState.unreadSelfTest()
            print("UPDATER_SELFTEST", ok ? "PASS" : "FAIL")
            exit(ok ? 0 : 3)
        }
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
    @StateObject private var appearance = AppearanceSettings.shared
    var body: some Scene {
        WindowGroup("FlinkVPN", id: "main") {
            ContentView()
                .environmentObject(state).environmentObject(engine)
                .environmentObject(appearance)
                .frame(minWidth: 1020, minHeight: 700)
                .preferredColorScheme(appearance.theme.colorScheme)
                .foregroundStyle(Color.primary)
                .onAppear { state.restore(); AppUpdater.shared.startAutoCheck() }
        }
        .windowStyle(.hiddenTitleBar)
        MenuBarExtra {
            MenuBarView().environmentObject(state).environmentObject(engine).environmentObject(appearance).preferredColorScheme(appearance.theme.colorScheme).foregroundStyle(Color.primary)
        } label: {
            // Menu-bar icon: brand F (18pt, menu-bar height) as a
            // monochrome template image, green dot when connected.
            ZStack(alignment: .bottomTrailing) {
                // Dedicated menu-bar asset (Yi 12-25: 证明图 F
                // 被拉细长; Mac 菜单栏同 Windows 托盘, 规范是
                // 单色模板图标): MenuBarIconTemplate.png is the
                // original F silhouette tight-cropped from
                // logo.png at its true proportions (227x213,
                // ratio 1.066; see ci/make-menubar-icon.py),
                // filling ~90% of a square canvas so it stays
                // bold at 18pt. Template rendering lets macOS
                // draw it black on light menu bars and white on
                // dark ones, matching the neighbouring system
                // icons (Yi decided monochrome). aspectRatio(.fit)
                // locks the proportions
                // -- the mark can never stretch again. The
                // connected state stays a separate small green
                // dot that does not cover the F. Fallback is
                // the original logo, also aspect-fit, never a
                // typeset letter.
                if let icon = menuBarIconImage() {
                    // No explicit foregroundStyle: template
                    // tinting must come from the menu bar itself
                    // (pure black/white like the system icons;
                    // Color.primary rendered grey on dark bars
                    // in the 2026-12-25 on-Mac render check).
                    Image(nsImage: icon).resizable()
                        .renderingMode(.template)
                        .interpolation(.high)
                        .aspectRatio(contentMode: .fit)
                        .frame(width: 18, height: 18)
                } else if let logo = logoImage() {
                    Image(nsImage: logo).resizable()
                        .renderingMode(.original)
                        .interpolation(.high)
                        .aspectRatio(contentMode: .fit)
                        .frame(width: 18, height: 18)
                }
                if engine.connected {
                    Circle().fill(Color.green).frame(width: 6, height: 6)
                        .overlay(Circle().stroke(Color.white, lineWidth: 1))
                        .offset(x: 2, y: 2)
                }
            }
            .frame(width: 20, height: 20)
        }
        .menuBarExtraStyle(.window)
    }
}

enum Page: String, CaseIterable, Identifiable {
    case home = "首页", nodes = "节点", account = "账户", settings = "设置"
    var id: String { rawValue }
    var title: String {
        switch self {
        case .home: return tr("首页", "Home")
        case .nodes: return tr("节点", "Nodes")
        case .account: return tr("账户", "Account")
        case .settings: return tr("设置", "Settings")
        }
    }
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


/// Menu-bar F as a template image: macOS recolors it black/white
/// for light/dark menu bars. Returns nil if the asset is missing
/// (caller falls back to the original colour logo, aspect-fit).
func menuBarIconImage() -> NSImage? {
    guard let img = resourceImage("MenuBarIconTemplate.png") else { return nil }
    img.isTemplate = true
    return img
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
            .scaleEffect(configuration.isPressed ? 0.95 : 1)
            .opacity(configuration.isPressed ? 0.80 : 1)
            .animation(.easeOut(duration: 0.10), value: configuration.isPressed)
    }
}
/// Primary capsule (使用此节点 etc.): unmistakable press --
/// shrink + darken + shadow collapse (Yi 12-24: 点下去反馈差).
struct PrimaryPressStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed ? 0.93 : 1)
            .brightness(configuration.isPressed ? -0.14 : 0)
            .shadow(color: Color.blue.opacity(configuration.isPressed ? 0.05 : 0.30),
                    radius: configuration.isPressed ? 2 : 8,
                    y: configuration.isPressed ? 1 : 3)
            .animation(.spring(response: 0.22, dampingFraction: 0.65),
                       value: configuration.isPressed)
    }
}
/// Power button: deep shrink + glow flare while pressed so a
/// click can never feel like nothing happened (Yi 12-24).
struct PowerPressStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed ? 0.90 : 1)
            .brightness(configuration.isPressed ? 0.10 : 0)
            .shadow(color: Color.blue.opacity(configuration.isPressed ? 0.55 : 0.18),
                    radius: configuration.isPressed ? 26 : 10)
            .animation(.spring(response: 0.24, dampingFraction: 0.60),
                       value: configuration.isPressed)
    }
}
/// Hover feedback: light-blue wash + pointing-hand cursor.
struct HoverHighlight: ViewModifier {
    var corner: CGFloat = 12
    @State private var hover = false
    func body(content: Content) -> some View {
        content
            // Hit-testing off: the wash must never swallow the
            // click meant for the button underneath (web-login
            // button looked alive but never opened the browser).
            .overlay(RoundedRectangle(cornerRadius: corner)
                .fill(Color.blue.opacity(hover ? 0.07 : 0))
                .allowsHitTesting(false))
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
    @Environment(\.colorScheme) private var colorScheme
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
                    .background {
                        if selection == i {
                            RoundedRectangle(cornerRadius: 9)
                                .fill(Color.white.opacity(
                                    colorScheme == .dark ? 0.18 : 0.55))
                                .overlay(RoundedRectangle(cornerRadius: 9)
                                    .stroke(Color.white.opacity(
                                        colorScheme == .dark ? 0.22 : 0.75)))
                        }
                    }
                }.buttonStyle(PressStyle())
            }
        }
        .padding(3)
        .background(Color.blue.opacity(0.08), in: RoundedRectangle(cornerRadius: 11))
        .overlay(RoundedRectangle(cornerRadius: 11)
            .stroke(Color.white.opacity(
                colorScheme == .dark ? 0.14 : 0.45)).allowsHitTesting(false))
    }
}
/// Custom switch matching Windows toggle.
struct FlinkToggle: View {
    @Binding var isOn: Bool
    var onColor: Color = .blue
    var body: some View {
        Button { withAnimation(.spring(response: 0.28, dampingFraction: 0.75)) { isOn.toggle() } } label: {
            ZStack(alignment: isOn ? .trailing : .leading) {
                Capsule().fill(isOn ? onColor : Color.gray.opacity(0.45))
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
                .foregroundStyle(destructive ? Color.red : Color.primary)
                .padding(.horizontal, 14).padding(.vertical, 7)
                .liquidGlassCapsule()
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
        // Flag emoji may sit mid-name ("[3P] HK 1 | 🇭🇰 Hong Kong"):
        // take the regional-indicator pair wherever it is, not the
        // first two characters (that rendered "[3" on real nodes).
        let scalars = Array(nodeName.unicodeScalars)
        for i in scalars.indices where (0x1F1E6...0x1F1FF).contains(scalars[i].value) {
            if i + 1 < scalars.count,
               (0x1F1E6...0x1F1FF).contains(scalars[i + 1].value) {
                var s = ""; s.unicodeScalars.append(scalars[i])
                s.unicodeScalars.append(scalars[i + 1]); return s
            }
        }
        // English / code names from third-party nodes.
        let en: [(String, String)] = [
            ("Hong Kong", "🇭🇰"), ("Korea", "🇰🇷"), ("Malaysia", "🇲🇾"),
            ("Japan", "🇯🇵"), ("Tokyo", "🇯🇵"), ("Singapore", "🇸🇬"),
            ("Taiwan", "🇹🇼"), ("United States", "🇺🇸"), ("America", "🇺🇸"),
            ("US-", "🇺🇸"), ("HK ", "🇭🇰"), ("KR ", "🇰🇷"), ("JP ", "🇯🇵"),
            ("SG ", "🇸🇬"), ("TW ", "🇹🇼"), ("MY ", "🇲🇾"),
        ]
        for (k, v) in en where nodeName.contains(k) { return v }
        return "🌐"
    }
    var body: some View {
        Text(flag).font(.system(size: size * 0.62))
            .frame(width: size, height: size)
            .liquidGlassCircle()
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

/// 莹白透明模糊液态玻璃 (Yi 2026-12-24: 内容区卡片不许是白色
/// 灰度实心背景板,主体内容要莹白透明模糊液态). One shared
/// surface for EVERY card-like surface (home six cards, nodes
/// toolbar/bottom bar/rules drawer, account, settings, login
/// panel/fields, menu-bar popup) so no page drifts back to a
/// solid plate. Recipe, macOS 13-safe (no system Liquid Glass
/// API before macOS 26):
///   1. .ultraThinMaterial -- the thinnest vibrancy material,
///      real backdrop blur; .regularMaterial + a 0.72 white
///      wash (the old recipe) composited to an opaque white/
///      grey plate and hid the colour blobs underneath.
///   2. A faint milky-white gradient (莹白) so the surface
///      still reads white-glass, not bare blur.
///   3. A specular top sheen + gradient hairline border
///      (bright top edge, soft bottom edge) for the liquid rim.
///   4. One very soft blue-grey shadow for lift; no hard or
///      rough drop shadow.
struct LiquidGlass<S: Shape>: ViewModifier {
    @Environment(\.colorScheme) private var colorScheme
    var shape: S
    /// 1 = standard card; >1 for surfaces over a dimmed scrim
    /// (rules drawer) that need a touch more milk for legibility.
    var strength: Double = 1
    var shadow = true
    func body(content: Content) -> some View {
        content
            .background(ZStack {
                // Translucent milky base. NOTE: .ultraThinMaterial
                // rendered near-opaque white over in-window
                // content on macOS 13 (Yi: 白色灰度背景板), so
                // the glass is built from translucent layers
                // over the pre-blurred colour blobs instead --
                // guaranteed see-through in the real window and
                // in snapshots alike.
                if colorScheme == .dark {
                    // Dark glass: deep navy milk, faint sheen --
                    // same liquid recipe, no grey plate, text
                    // stays readable on the dark shell ambience.
                    shape.fill(Color(red: 0.10, green: 0.14, blue: 0.24)
                        .opacity(0.55 * strength))
                    shape.fill(LinearGradient(stops: [
                        .init(color: .white.opacity(0.10 * strength), location: 0),
                        .init(color: .white.opacity(0.03 * strength), location: 0.45),
                        .init(color: Color(red: 0.20, green: 0.35, blue: 0.65)
                                .opacity(0.14 * strength), location: 1),
                    ], startPoint: .top, endPoint: .bottom))
                    shape.fill(LinearGradient(
                        colors: [.white.opacity(0.07 * strength), .clear],
                        startPoint: .top, endPoint: .center))
                } else {
                    shape.fill(Color.white.opacity(0.20 * strength))
                    shape.fill(LinearGradient(stops: [
                        .init(color: .white.opacity(0.22 * strength), location: 0),
                        .init(color: .white.opacity(0.08 * strength), location: 0.45),
                        .init(color: Color(red: 0.85, green: 0.92, blue: 1)
                                .opacity(0.12 * strength), location: 1),
                    ], startPoint: .top, endPoint: .bottom))
                    // Specular sheen pooling at the top edge.
                    shape.fill(LinearGradient(
                        colors: [.white.opacity(0.18 * strength), .clear],
                        startPoint: .top, endPoint: .center))
                }
            })
            .overlay(shape.stroke(LinearGradient(
                colors: colorScheme == .dark
                    ? [.white.opacity(0.28), .white.opacity(0.08)]
                    : [.white.opacity(0.90), .white.opacity(0.28)],
                startPoint: .top, endPoint: .bottom), lineWidth: 1)
                .allowsHitTesting(false))
            .shadow(color: shadow
                        ? (colorScheme == .dark
                            ? Color.black.opacity(0.35)
                            : Color(red: 0.25, green: 0.45, blue: 0.85).opacity(0.10))
                        : .clear,
                    radius: 12, y: 4)
    }
}
extension View {
    func liquidGlass(cornerRadius: CGFloat = 18, strength: Double = 1,
                     shadow: Bool = true) -> some View {
        modifier(LiquidGlass(shape: RoundedRectangle(cornerRadius: cornerRadius),
                             strength: strength, shadow: shadow))
    }
    func liquidGlassCapsule(strength: Double = 1, shadow: Bool = false) -> some View {
        modifier(LiquidGlass(shape: Capsule(), strength: strength, shadow: shadow))
    }
    func liquidGlassCircle(strength: Double = 1) -> some View {
        modifier(LiquidGlass(shape: Circle(), strength: strength, shadow: false))
    }
}

struct GlassCard<Content: View>: View {
    var fillHeight = false
    @ViewBuilder var content: Content
    var body: some View {
        content
            // Windows card padding 18,10; Mac SF line heights run
            // taller, so 18/12 and no fixed card heights that clip.
            .padding(.horizontal, 18).padding(.vertical, 12)
            .frame(maxWidth: .infinity,
                   maxHeight: fillHeight ? .infinity : nil,
                   alignment: .topLeading)
            .liquidGlass(cornerRadius: 12)
    }
}

/// Whole-window shell ambience ONLY (Yi 2026-12-24: 内容区被
/// 做成了两层卡片,要里面的、不需要蓝色区域). There is no
/// outer blue content panel/frame any more: nav and content sit
/// on this one pale Coins ambience (light-blue gradient + very
/// soft glows), and the only surfaces are the inner milky
/// liquid-glass cards / integrated page. Glows stay faint so
/// no blue region reads as a second card behind the inner one.
struct ShellBackground: View {
    @Environment(\.colorScheme) private var colorScheme
    var body: some View {
        ZStack {
            if colorScheme == .dark {
                LinearGradient(colors: [Color(red: 0.04, green: 0.07, blue: 0.15),
                                        Color(red: 0.06, green: 0.10, blue: 0.20),
                                        Color(red: 0.05, green: 0.08, blue: 0.17)],
                               startPoint: .topLeading, endPoint: .bottomTrailing)
                RadialGradient(colors: [Color.blue.opacity(0.28), .clear],
                               center: .topLeading, startRadius: 0, endRadius: 560)
                RadialGradient(colors: [Color.cyan.opacity(0.16), .clear],
                               center: .topTrailing, startRadius: 0, endRadius: 500)
                RadialGradient(colors: [Color.indigo.opacity(0.22), .clear],
                               center: .bottomTrailing, startRadius: 0, endRadius: 460)
                RadialGradient(colors: [Color(red: 0.20, green: 0.85, blue: 0.75)
                                            .opacity(0.10), .clear],
                               center: .bottomLeading, startRadius: 0, endRadius: 420)
            } else {
                LinearGradient(colors: [Color(red: 0.87, green: 0.92, blue: 1.0),
                                        Color(red: 0.94, green: 0.97, blue: 1.0),
                                        Color(red: 0.89, green: 0.94, blue: 1.0)],
                               startPoint: .topLeading, endPoint: .bottomTrailing)
                RadialGradient(colors: [Color.blue.opacity(0.16), .clear],
                               center: .topLeading, startRadius: 0, endRadius: 560)
                RadialGradient(colors: [Color.cyan.opacity(0.13), .clear],
                               center: .topTrailing, startRadius: 0, endRadius: 500)
                RadialGradient(colors: [Color.indigo.opacity(0.10), .clear],
                               center: .bottomTrailing, startRadius: 0, endRadius: 460)
                RadialGradient(colors: [Color(red: 0.20, green: 0.85, blue: 0.75)
                                            .opacity(0.10), .clear],
                               center: .bottomLeading, startRadius: 0, endRadius: 420)
            }
        }
        .ignoresSafeArea()
        .allowsHitTesting(false)
    }
}

/// Top-right shell logos. Windows order: home F→Telegram→GitHub,
/// login Telegram→F(官网)→GitHub. Always in the outer shell
/// strip at the window corner, never inside the content panel.
struct SocialLogos: View {
    enum Order { case home, login }
    var order: Order = .home
    @ObservedObject private var state = AppState.shared
    /// Home F mark = message notifications (Windows parity):
    /// red dot when the real unread count is > 0, click
    /// deep-links to the portal notifications page, hover
    /// names the count only when one is known. Login-page F
    /// stays the website entry: no dot, no count.
    private var homeUnread: Int? {
        order == .home && state.authKind != "sublink"
            ? state.unreadCount : nil
    }
    private var fButton: some View {
        Button { openURL(order == .home
                            ? "https://web.flinkvpn.com/#portal=notifications"
                            : "https://flinkvpn.com") } label: {
            ZStack(alignment: .topTrailing) {
                if let logo = logoImage() {
                    Image(nsImage: logo).resizable()
                        .frame(width: 24, height: 24)
                }
                if let unread = homeUnread, unread > 0 {
                    Circle().fill(Color(red: 0.90, green: 0.28,
                                        blue: 0.30))
                        .frame(width: 9, height: 9)
                        .overlay(Circle().stroke(.white,
                                                 lineWidth: 1.5))
                        .offset(x: 3, y: -3)
                }
            }
        }.buttonStyle(PressStyle())
            .help(order == .home
                ? (homeUnread ?? 0) > 0
                    ? tr("消息通知（\(homeUnread!) 条未读）",
                         "Notifications (\(homeUnread!) unread)")
                    : tr("消息通知", "Notifications")
                : tr("官网", "Website"))
            .hoverHighlight(corner: 12)
    }
    private var telegramButton: some View {
        Button { openURL("https://t.me/flyline_vpn_bot") } label: {
            Image(systemName: "paperplane.fill").font(.system(size: 13))
                .foregroundStyle(.white).frame(width: 26, height: 26)
                .background(Color(red: 0.15, green: 0.62, blue: 0.92), in: Circle())
        }.buttonStyle(PressStyle()).help("Telegram").hoverHighlight(corner: 13)
    }
    @Environment(\.colorScheme) private var colorScheme
    private var githubButton: some View {
        Button { openURL("https://github.com/gccltd/flylink-desktop") } label: {
            GitHubMark().fill(colorScheme == .dark
                ? Color.white.opacity(0.92)
                : Color(red: 0.09, green: 0.09, blue: 0.09))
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
    @EnvironmentObject var appearance: AppearanceSettings
    @Environment(\.colorScheme) private var colorScheme
    @State var page: Page = .home
    @Namespace private var navNS
    var forceLogin = false
    var body: some View {
        // 未登录:整窗登录区,不进侧栏+内容面板(与 Windows 一致)。
        if !state.isSignedIn || forceLogin {
            ZStack {
                ShellBackground()
                LoginView()
            }
            .ignoresSafeArea(.container, edges: .top)
        } else {
        // Navigation pane (208pt) + content on ONE pale shell
        // ambience. No outer blue content panel (Yi 2026-12-24:
        // 要里面的、不需要蓝色区域); each page's inner glass
        // surface is the single card layer. The shell strip
        // above the content carries the top-right logos.
        HStack(spacing: 0) {
            sidebar
                .frame(width: 208)
            // F/Telegram/GitHub logos sit in the shell strip at
            // the window's top-right corner, above the content
            // (Yi 2026-12-24: 右上角 logo 放到界面右上角).
            VStack(spacing: 0) {
                shellTopBar
                // No outer blue panel: the page's own inner
                // glass surface is the only card layer, sitting
                // directly on the pale shell ambience.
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
                .id(page)
                .transition(.opacity.combined(with: .move(edge: .trailing)))
            }
        }
        .background(ShellBackground())
        // hiddenTitleBar still insets content by the titlebar
        // safe area (~28pt), pushing nav/logo/content down vs
        // Windows (logo top 16, panel top 44). Yi 2026-12-24:
        // 导航区域和 logo 需要上移. Ignore it and place
        // explicitly: logo top 34 (just below traffic lights),
        // shell strip 44, panel top 44 like Windows.
        .ignoresSafeArea(.container, edges: .top)
        .onReceive(NotificationCenter.default.publisher(
            for: Notification.Name("FlinkOpenPage"))) { note in
            if let raw = note.object as? String, let p = Page(rawValue: raw) {
                withAnimation(.spring(response: 0.32, dampingFraction: 0.85)) { page = p }
            }
        }
        }
    }
    private var sidebar: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 9) {
                if let logo = logoImage() {
                    Image(nsImage: logo).resizable().frame(width: 34, height: 34)
                }
                VStack(alignment: .leading, spacing: 0) {
                    Text("FlinkVPN").font(.title3.bold())
                    Text("Fast. Secure. Free.").font(.caption).foregroundStyle(.secondary)
                }
            }
            .padding(.horizontal, 20).padding(.top, 34).padding(.bottom, 14) // logo 紧贴红绿灯下方(Win 顶16,Mac 灯占~28)
            ForEach(Page.allCases) { p in
                Button { withAnimation(.spring(response: 0.32, dampingFraction: 0.85)) { page = p } } label: {
                    HStack(spacing: 10) {
                        Image(systemName: p.icon).frame(width: 20)
                        Text(p.title).font(.body.weight(page == p ? .semibold : .regular))
                        Spacer()
                    }
                    .foregroundStyle(page == p ? Color.blue : Color.primary)
                    .padding(.horizontal, 12)
                    .frame(maxWidth: .infinity, minHeight: 44)
                    .contentShape(Capsule())
                    .background {
                        if page == p {
                            Capsule().fill(Color.white.opacity(
                                    colorScheme == .dark ? 0.10 : 0.38))
                                .overlay(Capsule().fill(Color.blue.opacity(0.16)))
                                .overlay(Capsule().fill(LinearGradient(
                                    colors: [.white.opacity(0.30), .clear],
                                    startPoint: .top, endPoint: .center)))
                                .overlay(Capsule().stroke(LinearGradient(
                                    colors: [.white.opacity(0.85), .white.opacity(0.25)],
                                    startPoint: .top, endPoint: .bottom)))
                                .matchedGeometryEffect(id: "navPill", in: navNS)
                        }
                    }
                    .hoverHighlight(corner: 20)
                }
                .buttonStyle(PressStyle())
                .padding(.horizontal, 12).padding(.vertical, 3)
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
                    Text(state.planName.isEmpty ? (state.isSignedIn ? tr("订阅套餐", "Subscription plan") : tr("未登录", "Not signed in")) : localized(state.planName))
                        .font(.subheadline.bold()).lineLimit(1)
                    Text(state.email.map(localized) ?? tr("登录后同步套餐", "Sign in to sync your plan")).font(.caption)
                        .foregroundStyle(.secondary).lineLimit(1)
                    Button(tr("购买/续费套餐 ›", "Buy / renew plan ›")) { openURL("https://web.flinkvpn.com/#portal=marketplace") }
                        .buttonStyle(PressStyle()).font(.caption.bold()).foregroundStyle(.blue)
                    HStack(spacing: 5) {
                        Circle().fill(engine.connected ? .green : .gray).frame(width: 7, height: 7)
                        Text(engine.connected ? tr("已连接", "Connected") : tr("未连接", "Not connected")).font(.caption2).foregroundStyle(.secondary)
                        Text(tr("· 版本 \(AppVersion.current)",
                                "· v\(AppVersion.current)"))
                            .font(.caption2).foregroundStyle(.secondary)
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
        .padding(.trailing, 18).frame(height: 36) // 内容区上距缩小(Yi)
    }

    private var statusCapsule: some View {
        Group {
            if engine.connected, let since = engine.connectedSince {
                TimelineView(.periodic(from: .now, by: 1)) { _ in
                    HStack(spacing: 6) {
                        Circle().fill(Color.green).frame(width: 8, height: 8)
                        Text("\(tr("已连接", "Connected")) \(elapsed(since))").font(.caption.bold())
                    }
                    .padding(.horizontal, 12).padding(.vertical, 6)
                    .liquidGlassCapsule()
                }
            } else {
                HStack(spacing: 6) {
                    Circle().fill(Color.gray).frame(width: 8, height: 8)
                    Text(engine.connecting ? tr("连接中…", "Connecting…") : tr("未连接", "Not connected")).font(.caption.bold())
                }
                .padding(.horizontal, 12).padding(.vertical, 6)
                .liquidGlassCapsule()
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
    @EnvironmentObject var appearance: AppearanceSettings
    @Environment(\.colorScheme) private var colorScheme
    @State private var tab = 0            // 0 account, 1 sublink
    @State private var email = ""
    @State private var password = ""
    @State private var showPassword = false
    @State private var remember = true
    @State private var totpCode = ""
    @State private var subLink = ""
    private var english: Bool { appearance.isEnglish }
    private func t(_ zh: String, _ en: String) -> String { tr(zh, en) }
    var body: some View {
        // Windows LoginPage grid is 1.05* / 1* (left ~51%).
        GeometryReader { geo in
        HStack(spacing: 0) {
            // Left shield panel like Windows login: brand top-left
            // (below the traffic lights), slogan + shield centred
            // in the left half.
            VStack(spacing: 14) {
                HStack(spacing: 9) {
                    if let logo = logoImage() {
                        Image(nsImage: logo).resizable().frame(width: 28, height: 28)
                    }
                    Text("FlinkVPN").font(.title3.bold()).italic()
                        .foregroundStyle(Color(red: 0, green: 0.43, blue: 1))
                    Spacer()
                }
                Spacer()
                HStack(spacing: 0) {
                    Text(t("安全连接，", "Secure connection, "))
                        .font(.system(size: 34, weight: .regular))
                    Text(t("隐私优先。", "privacy first."))
                        .font(.system(size: 34, weight: .regular))
                        .foregroundColor(Color(red: 0.10, green: 0.42, blue: 1))
                }
                Text(t("登录后即可查看套餐、选择节点。",
                       "Sign in to view your plan and choose a node."))
                    .font(.system(size: 15)).foregroundStyle(.secondary)
                if let shield = resourceImage("shield.png") {
                    Image(nsImage: shield).resizable().scaledToFit()
                        .frame(maxWidth: 500, maxHeight: 333)
                        .padding(.top, 16)
                        // Shield asset is a feathered light oval:
                        // soften it in dark so it reads as a glow,
                        // not a white slab.
                        .opacity(colorScheme == .dark ? 0.82 : 1)
                        .saturation(colorScheme == .dark ? 1.15 : 1)
                }
                Spacer()
            }
            .padding(.top, 34).padding(.horizontal, 36).padding(.bottom, 28)
            .frame(width: geo.size.width * 1.05 / 2.05)
            // Right: shell strip (logos at window top-right) + form panel
            VStack(spacing: 0) {
                HStack(spacing: 14) {
                    Spacer()
                    SocialLogos(order: .login)
                }
                .padding(.trailing, 18).frame(height: 36)
                ScrollView {
                    form
                        .frame(maxWidth: 420, alignment: .leading)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .frame(minHeight: max(0, geo.size.height - 36 - 26),
                               alignment: .top)
                        .padding(.horizontal, max(24, min(63, (geo.size.width * 1.0 / 2.05 - 420) / 2)))
                        .padding(.top, 10).padding(.bottom, 16)
                }
                .modifier(LiquidGlass(shape: TopLeadingRounded(radius: 10),
                                      strength: 1.15, shadow: false))
            }
        }
        }
    }

    private var form: some View {
        VStack(alignment: .leading, spacing: 9) {
          Group {
            // Windows: globe + EN above the tabs, right aligned.
            HStack {
                Spacer()
                Button { appearance.language = english ? .zh : .en } label: {
                    HStack(spacing: 6) {
                        Image(systemName: "globe")
                        Text(english ? "中文" : "EN")
                    }.font(.callout)
                }.buttonStyle(PressStyle()).hoverHighlight(corner: 8)
                    .help(english ? "切换中文" : "Switch to English")
            }
            SegControl(options: english ? ["Account", "Subscription link"]
                                        : ["账号登录", "订阅链接"],
                       selection: $tab)
            Text(english ? "Welcome back" : "欢迎回来")
                .font(.system(size: 32, weight: .regular))
                .padding(.top, 6)
            Text(tab == 0 ? t("使用邮箱和密码登录 FlinkVPN", "Sign in with email and password")
                          : t("粘贴订阅链接即可使用", "Paste a subscription link"))
                .foregroundStyle(.secondary)
          }
            if tab == 0 {
                fieldLabel(t("电子邮箱", "Email"))
                loginField(icon: "envelope") {
                    TextField(t("邮箱", "Email"), text: $email)
                        .textFieldStyle(.plain)
                        .autocorrectionDisabled()
                }
                fieldLabel(t("密码", "Password"))
                loginField(icon: "lock") {
                    Group {
                        if showPassword {
                            TextField(t("请输入密码", "Password"), text: $password)
                        } else {
                            SecureField(t("请输入密码", "Password"), text: $password)
                        }
                    }
                    .textFieldStyle(.plain)
                    Button { showPassword.toggle() } label: {
                        Image(systemName: showPassword ? "eye.slash" : "eye")
                            .foregroundStyle(.secondary)
                    }.buttonStyle(PressStyle())
                        .help(showPassword ? t("隐藏密码", "Hide password") : t("显示密码", "Show password"))
                }
                HStack {
                    Button { remember.toggle() } label: {
                        HStack(spacing: 7) {
                            ZStack {
                                RoundedRectangle(cornerRadius: 5)
                                    .fill(remember
                                          ? Color(red: 0.10, green: 0.42, blue: 1)
                                          : Color.white.opacity(
                                        colorScheme == .dark ? 0.14 : 0.45))
                                    .frame(width: 20, height: 20)
                                    .overlay(RoundedRectangle(cornerRadius: 5)
                                        .stroke(Color.gray.opacity(0.4)))
                                if remember {
                                    Image(systemName: "checkmark")
                                        .font(.system(size: 11, weight: .bold))
                                        .foregroundStyle(.white)
                                }
                            }
                            Text(t("记住我", "Remember me"))
                        }
                    }.buttonStyle(PressStyle()).hoverHighlight(corner: 8)
                    Spacer()
                    Button(t("忘记密码？", "Forgot password?")) { openURL("https://web.flinkvpn.com/") }
                        .buttonStyle(PressStyle()).foregroundStyle(.blue)
                        .hoverHighlight(corner: 8)
                }
                .font(.callout)
                if state.totpRequired {
                    fieldLabel(t("双重验证", "Two-factor verification"))
                    loginField(icon: "number") {
                        TextField(t("6 位验证码", "6-digit code"), text: $totpCode)
                            .textFieldStyle(.plain)
                            .autocorrectionDisabled()
                    }
                    Text(t("输入验证器应用上的 6 位动态验证码。", "Enter the 6-digit code from your authenticator app."))
                        .font(.caption).foregroundStyle(.secondary)
                }
            } else {
                fieldLabel(t("订阅链接", "Subscription link"))
                loginField(icon: "link") {
                    TextField(t("粘贴订阅链接", "Paste subscription link"), text: $subLink)
                        .textFieldStyle(.plain)
                        .autocorrectionDisabled()
                }
                Text(t("链接仅保存在本机（Keychain 加密）。", "The link is stored only on this Mac (Keychain encrypted)."))
                    .font(.caption).foregroundStyle(.secondary)
            }
            PrimaryButton(
                title: state.busy.map(localized) ?? (tab == 1
                    ? t("使用订阅链接  →", "Use subscription link  →")
                    : state.totpRequired
                        ? t("验证并登录  →", "Verify and sign in  →")
                        : t("登录  →", "Sign in  →")),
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
                Text(localized(notice)).font(.callout).foregroundStyle(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            Button(t("恢复登录", "Restore sign-in")) { state.restore() }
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
                         ? t("等待浏览器确认…请在用户中心点确认",
                             "Waiting for confirmation… confirm in the user center")
                         : t("通过 FlinkVPN 登录", "Sign in with FlinkVPN"))
                        .font(.body)
                }
                .frame(maxWidth: .infinity).padding(.vertical, 10)
                .liquidGlassCapsule(strength: 1.15)
                .overlay(Capsule().stroke(
                    Color(red: 0.56, green: 0.72, blue: 1).opacity(0.65), lineWidth: 1)
                    .allowsHitTesting(false))
            }
            .buttonStyle(PressStyle()).disabled(state.busy != nil)
            .hoverHighlight(corner: 24)
            if state.webWaiting {
                HStack {
                    Spacer()
                    Button(t("取消网页登录", "Cancel web sign-in")) { state.cancelWebLogin() }
                        .buttonStyle(PressStyle()).foregroundStyle(.blue)
                        .font(.callout).hoverHighlight(corner: 8)
                    Spacer()
                }
            }
            Spacer(minLength: 12)
          Group {
            HStack(spacing: 6) {
                Spacer()
                Text(t("还没有账户？", "No account yet?")).foregroundStyle(.secondary)
                Button(t("立即注册", "Register")) {
                    openURL("https://web.flinkvpn.com/web/register/")
                }.buttonStyle(PressStyle()).foregroundStyle(.blue)
                    .hoverHighlight(corner: 8)
                Spacer()
            }
            .font(.callout)
            HStack(spacing: 10) {
                Spacer()
                Button(t("帮助中心", "Help")) { openURL("https://flinkvpn.com/use") }
                Text("|").foregroundStyle(.secondary)
                Button(t("服务条款", "Terms")) { openURL("https://flinkvpn.com/terms") }
                Text("|").foregroundStyle(.secondary)
                Button(t("隐私政策", "Privacy")) { openURL("https://flinkvpn.com/privacy") }
                Spacer()
            }
            .buttonStyle(PressStyle()).font(.callout)
            .foregroundStyle(.secondary)
          }
        }
    }

    private func fieldLabel(_ text: String) -> some View {
        Text(text).font(.callout)
    }
    private func loginField<Content: View>(
        icon: String, @ViewBuilder content: () -> Content) -> some View {
        HStack(spacing: 10) {
            Image(systemName: icon)
                .foregroundStyle(Color(red: 0.10, green: 0.42, blue: 1))
                .frame(width: 18)
            content()
        }
        .padding(.horizontal, 14).frame(height: 46)
        // Input wells must read as input space (Yi 12-24:
        // 输入区和背景太接近看不到): much more solid milky
        // white than the shell, blue-grey hairline, soft inner
        // top shade -- still liquid, clearly a field.
        .background(
            RoundedRectangle(cornerRadius: 9)
                .fill(LinearGradient(
                    colors: colorScheme == .dark
                        ? [Color(red: 0.10, green: 0.15, blue: 0.26).opacity(0.92),
                           Color(red: 0.08, green: 0.12, blue: 0.22).opacity(0.88)]
                        : [Color.white.opacity(0.88),
                           Color(red: 0.94, green: 0.97, blue: 1).opacity(0.82)],
                    startPoint: .top, endPoint: .bottom))
                .overlay(RoundedRectangle(cornerRadius: 9)
                    .stroke(Color(red: 0.45, green: 0.62, blue: 0.92).opacity(0.55),
                            lineWidth: 1.2)
                    .allowsHitTesting(false))
                .overlay(
                    LinearGradient(colors: [Color(red: 0.30, green: 0.45, blue: 0.75).opacity(0.14), .clear],
                                   startPoint: .top, endPoint: .center)
                        .clipShape(RoundedRectangle(cornerRadius: 9))
                        .allowsHitTesting(false))
                .shadow(color: Color(red: 0.25, green: 0.45, blue: 0.85).opacity(0.10),
                        radius: 5, y: 2))
    }
}

struct HomeView: View {
    @EnvironmentObject var state: AppState
    @EnvironmentObject var engine: Engine
    var goNodes: () -> Void
    @State private var breathing = false
    @State private var powerPulse = false
    @AppStorage("autoReconnect") private var autoReconnect = true
    var selected: NodeItem? { state.nodes.first { $0.name == state.selectedNode } }
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                HStack(alignment: .top) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(tr("首页", "Home")).font(.system(size: 27, weight: .semibold))
                        Text(tr("安全、快速、稳定地连接全球网络", "Secure, fast, stable access to the global network"))
                            .font(.system(size: 13)).foregroundStyle(.secondary)
                    }
                    Spacer()
                    homeStatusCapsule
                }
                powerButton
                // Node bar + six cards shifted down again (Yi
                // 12-24 23:42: 位置再降低一些) -- +20 gap under
                // the power area; ScrollView + bottom margin keep
                // the last row unclipped with breathing room.
                Color.clear.frame(height: 20)
                GlassCard {
                    HStack(spacing: 12) {
                        FlagChip(nodeName: state.selectedNode, size: 44)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(state.selectedNode.isEmpty ? tr("自动推荐", "Auto (recommended)") : state.selectedNode)
                                .font(.system(size: 17, weight: .semibold)).lineLimit(1)
                            Text(selected.map { "\($0.protocolName.lowercased()) · \(tr("已选择", "selected"))" } ?? tr("登录并同步订阅后显示", "Shown after sign-in and sync"))
                                .font(.caption).foregroundStyle(.secondary)
                        }
                        Spacer()
                        HStack(spacing: 6) {
                            signalBars(delay: selected?.delayMs)
                            Text(selected?.delayMs.map { "\($0) ms" } ?? "—")
                                .font(.caption).foregroundStyle(.secondary)
                        }
                        .padding(.horizontal, 10).padding(.vertical, 6)
                        .liquidGlassCapsule()
                        Button(tr("切换节点 ›", "Switch node ›")) { goNodes() }.buttonStyle(PressStyle()).foregroundStyle(.blue).bold()
                        Button { goNodes() } label: {
                            Image(systemName: "chevron.right")
                                .font(.system(size: 13, weight: .semibold))
                                .foregroundStyle(.secondary)
                                .frame(width: 34, height: 34)
                                .liquidGlassCircle()
                        }.buttonStyle(PressStyle()).help(tr("切换节点", "Switch node"))
                    }
                }
                .padding(.top, 20)
                HStack(spacing: 14) {
                    speedCard(title: tr("下载速度", "Download"), icon: "arrow.down", color: .blue,
                              speed: engine.downSpeed, total: engine.downTotal, history: engine.downHistory)
                    speedCard(title: tr("上传速度", "Upload"), icon: "arrow.up", color: .purple,
                              speed: engine.upSpeed, total: engine.upTotal, history: engine.upHistory)
                    GlassCard(fillHeight: true) {
                        VStack(alignment: .leading, spacing: 5) {
                            CardTitle(title: tr("连接信息", "Connection"), icon: "shield", color: .green)
                            row(tr("协议", "Protocol"), selected?.protocolName ?? "—"); Divider()
                            row(tr("延迟", "Latency"), selected?.delayMs.map { "\($0) ms" } ?? "—"); Divider()
                            HStack {
                                Text(tr("剩余", "Remaining")).foregroundStyle(.secondary); Spacer()
                                Text(state.remainingText.isEmpty ? "—" : localized(state.remainingText))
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
                .frame(height: 132)
                GeometryReader { rowGeo in
                HStack(spacing: 14) {
                    GlassCard(fillHeight: true) {
                        VStack(alignment: .leading, spacing: 6) {
                            CardTitle(title: tr("出口 IP", "Exit IP"), icon: "globe", color: .blue)
                            HStack {
                                Text(localized(engine.exitIP)).font(.title3.bold())
                                if engine.connected {
                                    Button { Task { await engine.fetchExitIP() } } label: {
                                        Image(systemName: "arrow.clockwise")
                                    }.buttonStyle(PressStyle())
                                }
                            }
                            Text(engine.connected ? tr("当前真实出口", "Current exit") : tr("连接后显示真实出口", "Shown after connecting"))
                                .font(.caption).foregroundStyle(.secondary)
                        }
                    }
                    .frame(width: (rowGeo.size.width - 28) / 3.2)
                    GlassCard(fillHeight: true) {
                        VStack(alignment: .leading, spacing: 8) {
                            CardTitle(title: tr("分流模式", "Split mode"), icon: "square.stack.3d.up", color: .indigo)
                            SegControl(options: [tr("全局模式", "Global"), tr("规则模式", "Rules"), tr("自动分流", "Auto")],
                                       selection: Binding(get: { engine.mode },
                                                          set: { engine.setMode($0) }))
                            // No caption line (Yi 12-24: 去掉「自动选择
                            // 每条连接的走向」,下排三卡高度对齐).
                        }
                    }
                    .frame(width: (rowGeo.size.width - 28) * 1.2 / 3.2)
                    GlassCard(fillHeight: true) {
                        HStack {
                            VStack(alignment: .leading, spacing: 4) {
                                CardTitle(title: tr("自动重连", "Auto-reconnect"), icon: "info.circle", color: .blue)
                                Text(tr("启动后自动连接", "Connect on launch")).font(.caption).foregroundStyle(.secondary)
                                Text(autoReconnect ? tr("当前：已开启", "Currently on") : tr("当前：未开启", "Currently off")).font(.caption).foregroundStyle(.secondary)
                            }
                            Spacer()
                            FlinkToggle(isOn: $autoReconnect)
                        }
                    }
                    .frame(width: (rowGeo.size.width - 28) / 3.2)
                }
                }
                .frame(height: 104)
            }
            .padding(.horizontal, 32).padding(.top, 20).padding(.bottom, 16)
        }
        // Notice is a top-centre toast overlay (Windows), not a
        // layout row -- in-flow it pushed the six cards off-panel.
        .overlay(alignment: .top) {
            if let notice = state.notice {
                Text(localized(notice)).font(.callout)
                    .padding(.horizontal, 16).padding(.vertical, 9)
                    .liquidGlassCapsule(shadow: true)
                    .padding(.top, 14)
            }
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
    private var homeStatusCapsule: some View {
        HStack(spacing: 8) {
            Circle().fill(engine.connected ? Color.green : Color.gray)
                .frame(width: 10, height: 10)
            Text(engine.connected ? tr("已连接", "Connected")
                 : engine.connecting ? tr("连接中…", "Connecting…")
                 : engine.disconnecting ? tr("断开中…", "Disconnecting…")
                 : tr("未连接", "Not connected"))
                .font(.system(size: 14, weight: .semibold))
            if engine.connected, let since = engine.connectedSince {
                TimelineView(.periodic(from: .now, by: 1)) { _ in
                    Text(elapsedText(since)).font(.system(size: 14))
                        .foregroundStyle(.secondary)
                }
            }
        }
        .padding(.horizontal, 16).padding(.vertical, 8)
        .liquidGlassCapsule()
    }
    private func elapsedText(_ since: Date) -> String {
        let s = Int(Date().timeIntervalSince(since))
        return String(format: "%02d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
    }
    private var powerButton: some View {
        let on = engine.connected
        let busy = engine.connecting || engine.disconnecting
        let halo = busy ? Color(red: 0.98, green: 0.60, blue: 0.10)
            : on ? Color(red: 0.07, green: 0.73, blue: 0.51)
                 : Color(red: 0.08, green: 0.42, blue: 1)
        return ZStack {
            // Breathing halo: two soft radial glows (no hard disc
            // edge), outer slower/wider, inner tighter; dashed
            // orbit ring counter-phases. Blue idle, green connected.
            Circle().fill(RadialGradient(
                colors: [halo.opacity(0.28), halo.opacity(0.10), .clear],
                center: .center, startRadius: 40, endRadius: 132))
                .frame(width: 212, height: 212)
                .scaleEffect(breathing ? 1.08 : 0.96)
                .opacity(breathing ? 0.65 : 1)
                .animation(.easeInOut(duration: 2.2).repeatForever(autoreverses: true), value: breathing)
            Circle().fill(RadialGradient(
                colors: [halo.opacity(0.34), halo.opacity(0.12), .clear],
                center: .center, startRadius: 30, endRadius: 92))
                .frame(width: 150, height: 150)
                .scaleEffect(breathing ? 0.97 : 1.06)
                .opacity(breathing ? 1 : 0.7)
                .animation(.easeInOut(duration: 1.6).repeatForever(autoreverses: true), value: breathing)
            Circle().stroke(halo.opacity(busy ? 0.75 : 0.35),
                            style: StrokeStyle(lineWidth: busy ? 2.5 : 1, dash: [4, 6]))
                .frame(width: 132, height: 132)
                .rotationEffect(.degrees(breathing ? 180 : -180))
                .animation(busy
                    ? .linear(duration: 1.1).repeatForever(autoreverses: false)
                    : .easeInOut(duration: 3.2).repeatForever(autoreverses: true),
                    value: breathing)
            // Click pulse ring: expands + fades on every tap.
            Circle().stroke(halo.opacity(powerPulse ? 0 : 0.65), lineWidth: 3)
                .frame(width: 108, height: 108)
                .scaleEffect(powerPulse ? 1.55 : 1)
                .allowsHitTesting(false)
            Button {
                // Immediate feedback before any async work: pulse
                // ring + status toast, so the tap is never 无感
                // even when connect then fails a guard (Yi 12-24).
                powerPulse = false
                withAnimation(.easeOut(duration: 0.55)) { powerPulse = true }
                state.notice = on ? "正在断开…" : "正在连接…"
                Task { if on { await engine.disconnect() } else { await engine.connect() } }
            } label: {
                ZStack {
                    Image(systemName: "power")
                        .font(.system(size: 46, weight: .light))
                        .foregroundStyle(.white)
                        .opacity(busy ? 0.45 : 1)
                    if busy {
                        TimelineView(.animation) { ctx in
                            Circle().trim(from: 0.15, to: 0.85)
                                .stroke(Color.white,
                                        style: StrokeStyle(lineWidth: 4, lineCap: .round))
                                .frame(width: 62, height: 62)
                                .rotationEffect(.degrees(
                                    ctx.date.timeIntervalSinceReferenceDate
                                        .truncatingRemainder(dividingBy: 1) * 360))
                        }
                    }
                }
                .frame(width: 104, height: 104)
                .background(LinearGradient(
                    colors: busy ? [Color(red: 0.98, green: 0.62, blue: 0.12),
                                    Color(red: 0.94, green: 0.45, blue: 0.05)]
                        : on ? [.green, Color(red: 0.05, green: 0.65, blue: 0.35)]
                             : [.blue, Color(red: 0.1, green: 0.45, blue: 1)],
                    startPoint: .top, endPoint: .bottom), in: Circle())
                .overlay(Circle().stroke(Color.white.opacity(0.55), lineWidth: 1))
                .contentShape(Circle())
            }
            .buttonStyle(PowerPressStyle())
            .disabled(busy)
            .help(on ? tr("断开连接", "Disconnect") : tr("连接", "Connect"))
        }
        .frame(maxWidth: .infinity).frame(height: 152)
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
        GlassCard(fillHeight: true) {
            VStack(alignment: .leading, spacing: 6) {
                CardTitle(title: title, icon: icon, color: color)
                HStack(alignment: .firstTextBaseline, spacing: 4) {
                    Text(speedText(speed).0).font(.system(size: 28, weight: .bold))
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
                .frame(height: 30)
                Text("\(title == tr("下载速度", "Download") ? tr("总下载", "Total down") : tr("总上传", "Total up")) \(state.fmtBytes(total))").font(.caption).foregroundStyle(.secondary)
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
    @Environment(\.colorScheme) private var colorScheme
    @State private var probing = false
    @State private var probeToast: String? = nil
    @State private var sort = 0
    @State private var showSort = false          // 0 default 1 latency 2 name
    @State var showRules = false
    @State var draft: [SplitRule] = []
    @State private var pendingNode: String = ""
    @State private var savedFlash = false
    @State private var refreshing = false
    @State private var spin = false

    private var visibleNodes: [NodeItem] {
        switch sort {
        case 1: return state.nodes.sorted {
            ($0.delayMs ?? Int.max) < ($1.delayMs ?? Int.max) }
        case 2: return state.nodes.sorted { $0.name < $1.name }
        default: return state.nodes
        }
    }
    private var chosen: String {
        pendingNode.isEmpty ? state.selectedNode : pendingNode
    }
    private func flashSaved() {
        withAnimation(.spring(response: 0.25, dampingFraction: 0.6)) {
            savedFlash = true
        }
        Task { @MainActor in
            try? await Task.sleep(nanoseconds: 1_600_000_000)
            withAnimation(.easeOut(duration: 0.25)) { savedFlash = false }
        }
    }

    var body: some View {
        ZStack(alignment: .trailing) {
            VStack(alignment: .leading, spacing: 0) {
                // Title row: 节点选择 共N个 + gauge/refresh capsule
                HStack(spacing: 12) {
                    Text(tr("节点选择", "Nodes")).font(.system(size: 26))
                    Text(tr("共 \(state.nodes.filter { !$0.info }.count) 个",
                            "\(state.nodes.filter { !$0.info }.count) nodes"))
                        .font(.system(size: 13)).foregroundStyle(.secondary)
                        .padding(.top, 6)
                    Spacer()
                    HStack(spacing: 6) {
                        // Big hit areas + spinning/pulsing icons +
                        // toast: never 无感 (Yi 12-24).
                        Button { probeAll() } label: {
                            ZStack {
                                if probing {
                                    Circle().stroke(Color.blue.opacity(0.25), lineWidth: 2)
                                        .frame(width: 30, height: 30)
                                    Circle().trim(from: 0, to: 0.3)
                                        .stroke(Color.blue, style: StrokeStyle(lineWidth: 2, lineCap: .round))
                                        .frame(width: 30, height: 30)
                                        .rotationEffect(.degrees(spin ? 360 : 0))
                                        .animation(.linear(duration: 0.8).repeatForever(autoreverses: false), value: spin)
                                }
                                Image(systemName: "speedometer")
                                    .font(.system(size: 19, weight: probing ? .bold : .regular))
                                    .foregroundStyle(probing ? .blue : .secondary)
                                    .scaleEffect(probing ? 1.12 : 1)
                            }
                            .frame(width: 38, height: 38).contentShape(Rectangle())
                        }.buttonStyle(PrimaryPressStyle()).disabled(probing)
                            .help(tr("测延迟", "Test latency")).hoverHighlight(corner: 10)
                        Button { refresh() } label: {
                            Image(systemName: "arrow.clockwise")
                                .font(.system(size: 18, weight: .semibold))
                                .foregroundStyle(refreshing ? .blue : .secondary)
                                .rotationEffect(.degrees(refreshing && spin ? 360 : 0))
                                .animation(refreshing
                                    ? .linear(duration: 0.8).repeatForever(autoreverses: false)
                                    : .default, value: spin)
                                .frame(width: 38, height: 38).contentShape(Rectangle())
                        }.buttonStyle(PrimaryPressStyle())
                            .disabled(refreshing || state.syncState == "同步中…")
                            .help(tr("同步/刷新节点", "Sync / refresh nodes")).hoverHighlight(corner: 10)
                    }
                    .padding(.horizontal, 16).padding(.vertical, 9)
                    .liquidGlassCapsule()
                }
                // Toolbar: 全部节点 | 全局/规则/自动分流 | 排序 | 管理规则
                HStack(spacing: 24) {
                    VStack(spacing: 8) {
                        Text(tr("全部节点", "All nodes")).font(.system(size: 16))
                            .foregroundStyle(.blue)
                        Capsule().fill(Color.blue).frame(height: 3)
                    }
                    .fixedSize()
                    ModeSegmented(selection: Binding(
                        get: { engine.mode },
                        set: { engine.setMode($0)
                               state.notice = "模式已保存，下次连接生效。" }))
                    Spacer()
                    Button { showSort.toggle() } label: {
                        HStack(spacing: 10) {
                            Text([tr("默认排序", "Default"), tr("延迟优先", "Latency"), tr("名称排序", "Name")][sort])
                                .font(.system(size: 15))
                            Image(systemName: "chevron.down")
                                .font(.system(size: 11)).foregroundStyle(.secondary)
                        }
                        .padding(.horizontal, 10).padding(.vertical, 7)
                        .hoverHighlight(corner: 9)
                    }
                    .buttonStyle(PressStyle())
                    .popover(isPresented: $showSort, arrowEdge: .bottom) {
                        VStack(alignment: .leading, spacing: 2) {
                            ForEach([tr("默认排序", "Default"), tr("延迟优先", "Latency"), tr("名称排序", "Name")].indices,
                                    id: \.self) { i in
                                Button {
                                    sort = i; showSort = false
                                } label: {
                                    HStack {
                                        Text([tr("默认排序", "Default"), tr("延迟优先", "Latency"), tr("名称排序", "Name")][i])
                                        Spacer()
                                        if sort == i {
                                            Image(systemName: "checkmark")
                                                .foregroundStyle(.blue)
                                        }
                                    }
                                    .padding(.horizontal, 12).padding(.vertical, 8)
                                    .frame(width: 168, alignment: .leading)
                                    .background(sort == i
                                                ? Color.blue.opacity(0.10) : .clear,
                                                in: RoundedRectangle(cornerRadius: 8))
                                    .hoverHighlight(corner: 8)
                                }.buttonStyle(PressStyle())
                            }
                        }
                        .padding(6)
                    }
                    Button {
                        draft = SplitRules.load()
                        withAnimation(.easeOut(duration: 0.22)) { showRules = true }
                    } label: {
                        HStack(spacing: 6) {
                            Image(systemName: "slider.horizontal.3")
                            Text(tr("管理规则", "Manage rules"))
                            Image(systemName: "chevron.right")
                                .font(.system(size: 11, weight: .semibold))
                        }
                        .font(.system(size: 15)).foregroundStyle(.blue)
                        .padding(.horizontal, 8).padding(.vertical, 7)
                        .hoverHighlight(corner: 9)
                    }.buttonStyle(PressStyle())
                }
                .padding(.top, 28).padding(.bottom, 22)
                // Table header 地区/节点名称/协议/延迟 (1.1/1.6/1/0.7)
                GeometryReader { geo in
                    let usable = max(geo.size.width - 44, 0)
                    HStack(spacing: 0) {
                        Text(tr("地区", "Region")).frame(width: usable * 1.1 / 4.4,
                                          alignment: .leading)
                        Text(tr("节点名称", "Node")).frame(width: usable * 1.6 / 4.4,
                                              alignment: .leading)
                        Text(tr("协议", "Protocol")).frame(width: usable * 1.0 / 4.4,
                                          alignment: .leading)
                        Text(tr("延迟", "Latency")).frame(width: usable * 0.7 / 4.4,
                                          alignment: .leading)
                    }
                    .font(.system(size: 14)).foregroundStyle(.secondary)
                    .padding(.horizontal, 22)
                    // Explicit full-size frame: GeometryReader
                    // children default to top-leading, which stuck
                    // header/row text to the top edge (Yi 12-24).
                    .frame(width: geo.size.width, height: geo.size.height,
                           alignment: .leading)
                    .liquidGlass(cornerRadius: 8, strength: 0.7, shadow: false)
                }
                // Header row 46 -> 36 (Yi 12-24: 这部分区域也降低行高).
                .frame(height: 36).padding(.bottom, 8)
                if state.nodes.isEmpty {
                    GlassCard { Text(tr("暂无节点，请先同步订阅。", "No nodes yet. Sync your subscription first."))
                        .foregroundStyle(.secondary) }
                        .padding(.top, 14)
                    Spacer()
                } else {
                    ScrollView {
                        LazyVStack(spacing: 0) {
                            ForEach(visibleNodes) { node in
                                nodeRow(node)
                                Divider().padding(.horizontal, 22)
                            }
                        }
                    }
                }
                // Bottom saved bar: slim capsule (Yi 12-24: 两侧
                // 圆角胶囊、高度约原来的三分之一、注意裁切;
                // then 36pt read too thin, so 46pt with a ~33pt
                // capsule button inside, flag/text vertically
                // centred, nothing clipped).
                HStack(spacing: 12) {
                    RectFlag(nodeName: chosen)
                    Text(tr("已保存", "Saved")).font(.system(size: 13))
                        .foregroundStyle(.secondary)
                    Text(chosen.isEmpty ? tr("自动推荐", "Auto (recommended)") : chosen)
                        .font(.system(size: 15)).lineLimit(1)
                    Spacer()
                    Button {
                        // Every tap answers visibly (Yi 12-24:
                        // 点不动没反应). Root cause was the notice
                        // toast only rendering on Home, so saving
                        // here changed nothing on screen.
                        if chosen.isEmpty {
                            state.notice = "请先点选一个节点，再使用。"
                        } else if chosen == state.selectedNode && pendingNode.isEmpty {
                            state.notice = "已在使用此节点：\(chosen)"
                            flashSaved()
                        } else {
                            state.selectedNode = chosen
                            pendingNode = ""
                            state.notice = engine.connected
                                ? "节点已保存，重新连接后生效。"
                                : "节点已保存，连接时生效。"
                            flashSaved()
                        }
                    } label: {
                        HStack(spacing: 6) {
                            if savedFlash {
                                Image(systemName: "checkmark")
                                    .font(.system(size: 13, weight: .bold))
                            }
                            Text(savedFlash ? tr("已保存", "Saved") : tr("使用此节点", "Use this node"))
                        }
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(.white)
                        .padding(.horizontal, 26).padding(.vertical, 8)
                        .background(savedFlash
                            ? Color(red: 0.07, green: 0.68, blue: 0.45)
                            : Color(red: 0.08, green: 0.36, blue: 1),
                            in: Capsule())
                        .contentShape(Capsule())
                    }
                    .buttonStyle(PrimaryPressStyle())
                    .hoverHighlight(corner: 16)
                }
                .padding(.leading, 18).padding(.trailing, 6)
                .frame(height: 46)
                .liquidGlassCapsule()
                .padding(.top, 14)
            }
            .padding(.horizontal, 40).padding(.top, 32).padding(.bottom, 28)

            if showRules {
                // Frosted-glass scrim (Yi 12-24: 背景模糊磨砂):
                // real backdrop blur material + pale-blue tint,
                // drawer itself stays milky translucent liquid.
                Rectangle()
                    .fill(colorScheme == .dark
                          ? Color.black.opacity(0.28)
                          : Color.white.opacity(0.22))
                    .background(.ultraThinMaterial)
                    .overlay(Color(red: 0.35, green: 0.55, blue: 0.95)
                        .opacity(colorScheme == .dark ? 0.06 : 0.10))
                    .ignoresSafeArea()
                    .onTapGesture {
                        withAnimation(.easeOut(duration: 0.2)) { showRules = false }
                    }
                    .transition(.opacity)
                rulesDrawer
                    .transition(.move(edge: .trailing))
            }
            // Notice toast on THIS page too -- without it the
            // 使用此节点 save confirmation was invisible here.
            if let notice = state.notice {
                HStack(spacing: 8) {
                    Image(systemName: "checkmark.circle.fill")
                        .foregroundStyle(.green)
                    Text(localized(notice)).font(.callout.weight(.medium))
                }
                .padding(.horizontal, 16).padding(.vertical, 9)
                .liquidGlassCapsule(strength: 1.2, shadow: true)
                .frame(maxWidth: .infinity, maxHeight: .infinity,
                       alignment: .top)
                .padding(.top, 14)
                .transition(.move(edge: .top).combined(with: .opacity))
                .allowsHitTesting(false)
            }
            // Latency-refresh capsule popup (top-centre toast).
            if let probeToast {
                HStack(spacing: 8) {
                    if probing {
                        ProgressView().controlSize(.small)
                    } else {
                        Image(systemName: "checkmark.circle.fill")
                            .foregroundStyle(.green)
                    }
                    Text(localized(probeToast)).font(.callout.weight(.medium))
                }
                .padding(.horizontal, 16).padding(.vertical, 9)
                .liquidGlassCapsule(strength: 1.2, shadow: true)
                .frame(maxWidth: .infinity, maxHeight: .infinity,
                       alignment: .top)
                .padding(.top, 14)
                .transition(.move(edge: .top).combined(with: .opacity))
                .allowsHitTesting(false)
            }
        }
    }

    private func nodeRow(_ node: NodeItem) -> some View {
        let selected = chosen == node.name
        return Button {
            if !node.info { pendingNode = node.name }
        } label: {
            GeometryReader { geo in
                let usable = max(geo.size.width - 44, 0)
                HStack(spacing: 0) {
                    HStack(spacing: 12) {
                        RectFlag(nodeName: node.name)
                        Text(region(of: node.name))
                            .font(.system(size: 16)).lineLimit(1)
                    }
                    .frame(width: usable * 1.1 / 4.4, alignment: .leading)
                    HStack(spacing: 10) {
                        Text(node.name)
                            .font(.system(size: 16,
                                          weight: selected ? .semibold : .regular))
                            .foregroundStyle(selected ? .blue : .primary)
                            .lineLimit(1).truncationMode(.middle)
                        if state.selectedNode == node.name {
                            Text(tr("已保存", "Saved")).font(.system(size: 11))
                                .foregroundStyle(.blue)
                                .padding(.horizontal, 7).padding(.vertical, 2)
                                .overlay(RoundedRectangle(cornerRadius: 6)
                                    .stroke(Color.blue.opacity(0.5))
                                    .allowsHitTesting(false))
                        }
                    }
                    .frame(width: usable * 1.6 / 4.4, alignment: .leading)
                    Text(node.info ? tr("提示信息", "Info") : node.protocolName)
                        .font(.system(size: 15))
                        .frame(width: usable * 1.0 / 4.4, alignment: .leading)
                    Text(node.delayMs.map { "\($0) ms" } ?? "—")
                        .font(.system(size: 15))
                        .foregroundStyle(delayColor(node.delayMs))
                        .frame(width: usable * 0.7 / 4.4, alignment: .leading)
                }
                .padding(.horizontal, 22)
                // Vertically centre the whole row: GeometryReader
                // children default to top-leading, so flag/text
                // stuck to the row above (Yi 12-24).
                .frame(width: geo.size.width, height: geo.size.height,
                       alignment: .leading)
            }
            // Row height 60 -> 50 (Yi 12-24: 节点栏降低些高度);
            // text stays vertically centred via the frame above.
            .frame(height: 50)
            .background(selected ? Color.blue.opacity(0.08) : Color.clear,
                        in: RoundedRectangle(cornerRadius: 12))
            .overlay(alignment: .leading) {
                if selected {
                    Capsule().fill(Color.blue).frame(width: 3)
                        .padding(.vertical, 6)
                }
            }
            .hoverHighlight(corner: 12)
        }
        .buttonStyle(PressStyle())
        .disabled(node.info)
    }

    // MARK: Rules drawer (Windows SplitRuleDrawer parity)
    private var rulesDrawer: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 10) {
                Image(systemName: "slider.horizontal.3")
                    .foregroundStyle(.blue).font(.system(size: 20, weight: .semibold))
                Text(tr("分流规则", "Split rules")).font(.system(size: 24))
                Spacer()
                Button {
                    withAnimation(.easeOut(duration: 0.2)) { showRules = false }
                } label: {
                    Image(systemName: "xmark").foregroundStyle(.secondary)
                        .frame(width: 32, height: 32)
                        .hoverHighlight(corner: 9)
                }.buttonStyle(PressStyle()).help(tr("关闭", "Close"))
            }
            Text(tr("按顺序匹配，首条命中的规则生效。", "Matched in order; the first matching rule wins."))
                .foregroundStyle(.secondary).padding(.top, 10)
            Divider().padding(.vertical, 14)
            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    ForEach(Array(SplitRules.groups(draft).enumerated()),
                            id: \.element.id) { idx, group in
                        ruleGroupRow(idx + 1, group)
                        Divider()
                    }
                    HStack(alignment: .top, spacing: 8) {
                        Text("\(SplitRules.groups(draft).count + 1)")
                            .foregroundStyle(.blue)
                            .frame(width: 28, height: 28)
                            .background(Color.blue.opacity(0.08), in: Circle())
                        VStack(alignment: .leading, spacing: 4) {
                            Text(tr("其余流量（兜底）", "All other traffic (fallback)")).font(.system(size: 17, weight: .semibold))
                            Text(tr("未命中以上规则的流量", "Traffic matching none of the rules above"))
                                .font(.callout).foregroundStyle(.secondary)
                        }
                    }
                    .padding(.vertical, 20)
                    HStack(spacing: 8) {
                        Image(systemName: "info.circle").foregroundStyle(.blue)
                        Text(tr("自动分流也会优先使用已启用的规则。", "Auto mode also prefers enabled rules first."))
                            .font(.callout).foregroundStyle(.secondary)
                    }
                }
            }
            HStack(spacing: 14) {
                Spacer()
                Button(tr("取消", "Cancel")) {
                    withAnimation(.easeOut(duration: 0.2)) { showRules = false }
                }
                .buttonStyle(PressStyle()).font(.system(size: 15))
                .padding(.horizontal, 44).padding(.vertical, 13)
                .overlay(RoundedRectangle(cornerRadius: 10)
                    .stroke(Color.gray.opacity(0.45)).allowsHitTesting(false))
                .hoverHighlight(corner: 10)
                Button(tr("保存规则", "Save rules")) {
                    SplitRules.save(draft)
                    withAnimation(.easeOut(duration: 0.2)) { showRules = false }
                    state.notice = engine.connected
                        ? "规则已保存，下次连接生效。"
                        : "规则已保存，连接时生效。"
                }
                .buttonStyle(PressStyle()).font(.system(size: 15))
                .foregroundStyle(.white)
                .padding(.horizontal, 44).padding(.vertical, 13)
                .background(Color(red: 0.08, green: 0.36, blue: 1),
                            in: RoundedRectangle(cornerRadius: 10))
                .hoverHighlight(corner: 10)
            }
            .padding(.top, 14)
        }
        .padding(30)
        .frame(width: 468)
        .frame(maxHeight: .infinity)
        .foregroundStyle(Color.primary)
        .liquidGlass(cornerRadius: 14, strength: 1.5)
        .padding(12)
    }

    private func ruleGroupRow(_ index: Int, _ group: SplitRules.RuleGroup) -> some View {
        let meta: (String, String, String) = {
            switch group.id {
            case "domestic": return (tr("国内域名与服务", "China domains & services"),
                                     tr("微信、支付宝、淘宝等", "WeChat, Alipay, Taobao, etc."),
                                     tr("\(group.ruleIds.count) 条规则", "\(group.ruleIds.count) rules"))
            case "proxy-services": return ("Google · YouTube · ChatGPT",
                                           tr("国外常用服务", "Common overseas services"),
                                           tr("\(group.ruleIds.count) 条规则", "\(group.ruleIds.count) rules"))
            case "lan": return (tr("局域网", "Local network"),
                                tr("本机与局域网设备", "This Mac and LAN devices"),
                                tr("\(group.ruleIds.count) 个网段", "\(group.ruleIds.count) subnets"))
            case "geoip-cn": return (tr("国内 IP 段", "China IP ranges"),
                                     tr("需 GeoIP 数据，暂不可开启", "Needs GeoIP data; cannot enable yet"),
                                     tr("\(group.ruleIds.count) 条规则", "\(group.ruleIds.count) rules"))
            default: return (tr("自定义规则", "Custom rules"),
                             tr("手动添加的规则", "Manually added rules"),
                             tr("\(group.ruleIds.count) 条规则", "\(group.ruleIds.count) rules"))
            }
        }()
        return HStack(alignment: .top, spacing: 12) {
            Text("\(index)").foregroundStyle(.blue)
                .frame(width: 28, height: 28)
                .background(Color.blue.opacity(0.08), in: Circle())
            VStack(alignment: .leading, spacing: 5) {
                Text(meta.0).font(.system(size: 17, weight: .semibold))
                    .lineLimit(1)
                Text(meta.1).font(.callout).foregroundStyle(.secondary)
                HStack(spacing: 10) {
                    Text(group.action == "direct" ? tr("直连", "Direct") : tr("走节点", "Via node"))
                        .font(.caption.bold())
                        .foregroundStyle(group.action == "direct" ? .green : .blue)
                        .padding(.horizontal, 8).padding(.vertical, 3)
                        .background((group.action == "direct"
                                     ? Color.green : Color.blue).opacity(0.10),
                                    in: RoundedRectangle(cornerRadius: 6))
                    Text(meta.2).font(.callout).foregroundStyle(.secondary)
                }
            }
            Spacer()
            FlinkToggle(isOn: Binding(
                get: { SplitRules.groups(draft)
                    .first(where: { $0.id == group.id })?.enabled ?? false },
                set: { SplitRules.setGroupEnabled(&draft, groupId: group.id,
                                                   enabled: $0) }),
                        onColor: Color(red: 0.36, green: 0.42, blue: 0.51))
                .disabled(!group.canTurnOn && !group.enabled)
                .opacity(!group.canTurnOn && !group.enabled ? 0.45 : 1)
        }
        .padding(.vertical, 20)
    }

    private func region(of name: String) -> String {
        let map = ["日本": "日本", "东京": "日本", "大阪": "日本",
                   "新加坡": "新加坡", "香港": "中国香港", "台湾": "中国台湾",
                   "台北": "中国台湾", "韩国": "韩国", "首尔": "韩国",
                   "美国": "美国", "洛杉矶": "美国", "澳门": "中国澳门",
                   "英国": "英国", "伦敦": "英国", "德国": "德国",
                   "法国": "法国", "加拿大": "加拿大", "澳大利亚": "澳大利亚",
                   "悉尼": "澳大利亚", "荷兰": "荷兰", "印度": "印度",
                   "泰国": "泰国", "越南": "越南", "马来西亚": "马来西亚",
                   "菲律宾": "菲律宾", "印尼": "印度尼西亚",
                   "俄罗斯": "俄罗斯", "土耳其": "土耳其", "巴西": "巴西",
                   "墨西哥": "墨西哥", "西班牙": "西班牙", "意大利": "意大利",
                   "瑞士": "瑞士", "瑞典": "瑞典", "波兰": "波兰"]
        for (k, v) in map where name.contains(k) { return localizedRegion(v) }
        let en = ["Hong Kong": "中国香港", "Korea": "韩国",
                  "Malaysia": "马来西亚", "Japan": "日本", "Tokyo": "日本",
                  "Singapore": "新加坡", "Taiwan": "中国台湾",
                  "United States": "美国", "America": "美国"]
        for (k, v) in en where name.contains(k) { return localizedRegion(v) }
        if name.contains("US-") { return localizedRegion("美国") }
        return localizedRegion("其他")
    }
    private func delayColor(_ d: Int?) -> Color {
        guard let d else { return .secondary }
        return d < 120 ? .green : (d < 300 ? .orange : .red)
    }
    private func refresh() {
        guard !refreshing else { return }
        refreshing = true; spin = true
        withAnimation(.spring(response: 0.3, dampingFraction: 0.85)) {
            probeToast = tr("正在同步节点…", "Syncing nodes…")
        }
        Task { @MainActor in
            if state.authKind == "sublink",
               let link = state.keychainGet("sublink") {
                await state.syncSubLink(link)
            } else { await state.syncPortal() }
            refreshing = false
            let ok = state.syncState.hasPrefix("已同步")
            withAnimation {
                probeToast = ok
                    ? tr("同步完成（\(state.nodes.filter { !$0.info }.count) 个节点）",
                         "Sync complete (\(state.nodes.filter { !$0.info }.count) nodes)")
                    : tr("同步未完成：\(localized(state.syncState))",
                         "Sync incomplete: \(localized(state.syncState))")
            }
            try? await Task.sleep(nanoseconds: 2_200_000_000)
            withAnimation { probeToast = nil }
        }
    }
    private func probeAll() {
        guard !probing else { return }
        let total = state.nodes.filter { !$0.info }.count
        if total == 0 {
            state.notice = "暂无节点，请先同步订阅。"
            return
        }
        probing = true; spin = true
        var done = 0
        withAnimation(.spring(response: 0.3, dampingFraction: 0.85)) {
            probeToast = tr("正在刷新延迟… 0/\(total)", "Refreshing latency… 0/\(total)")
        }
        Task {
            for node in state.nodes where !node.info {
                if let d = await engine.probeDelay(node: node),
                   let i = state.nodes.firstIndex(where: { $0.name == node.name }) {
                    state.nodes[i].delayMs = d
                }
                done += 1
                probeToast = tr("正在刷新延迟… \(done)/\(total)", "Refreshing latency… \(done)/\(total)")
            }
            probing = false
            withAnimation { probeToast = tr("延迟测试完成（\(total) 个节点）", "Latency test complete (\(total) nodes)") }
            try? await Task.sleep(nanoseconds: 2_000_000_000)
            withAnimation { probeToast = nil }
        }
    }
}

/// Rectangular flag chip like Windows node rows (42x30).
struct RectFlag: View {
    var nodeName: String
    var body: some View {
        Text(FlagChip(nodeName: nodeName).flag)
            .font(.system(size: 20))
            .frame(width: 36, height: 26)
            .liquidGlass(cornerRadius: 6, shadow: false)
            .clipShape(RoundedRectangle(cornerRadius: 6))
    }
}

/// Mode segmented with blue sliding fill (Windows ModeTrack:
/// three fixed 88pt segments (fits 1020pt min window), selected = brand blue, white text).
struct ModeSegmented: View {
    @Binding var selection: Int
    private var options: [String] { [tr("全局", "Global"), tr("规则", "Rules"), tr("自动分流", "Auto")] }
    var body: some View {
        ZStack(alignment: .leading) {
            Capsule().fill(Color.blue)
                .frame(width: 88, height: 38)
                .offset(x: CGFloat(selection) * 90 + 4)
                .animation(.spring(response: 0.32, dampingFraction: 0.72),
                           value: selection)
            HStack(spacing: 2) {
                ForEach(options.indices, id: \.self) { i in
                    Button {
                        withAnimation(.spring(response: 0.32,
                                              dampingFraction: 0.72)) {
                            selection = i
                        }
                    } label: {
                        Text(options[i])
                            .font(.system(size: 15))
                            .foregroundStyle(selection == i ? .white : .primary)
                            .frame(width: 88, height: 38)
                            .hoverHighlight(corner: 19)
                    }.buttonStyle(PressStyle())
                }
            }
            .padding(4)
        }
        .background(Color.blue.opacity(0.06), in: Capsule())
    }
}

/// 一体化整面 (Yi 2026-12-24: 账户中心和设置不要拆成一张张
/// 卡片): ONE liquid-glass surface filling the content panel,
/// sections inside separated by hairlines -- the Windows
/// account/settings layout (白底一体化整面+分区), in this
/// round's 莹白透明模糊液态 material instead of solid white.
/// Home keeps its six cards; only account/settings use this.
struct IntegratedPage<Content: View>: View {
    @ViewBuilder var content: Content
    var body: some View {
        GeometryReader { geo in
            ScrollView {
                content
                    .padding(28)
                    .frame(maxWidth: .infinity,
                           minHeight: max(0, geo.size.height - 36),
                           alignment: .topLeading)
                    .liquidGlass(cornerRadius: 12, strength: 1.35)
                    .padding(18)
            }
        }
    }
}

struct AccountView: View {
    @EnvironmentObject var state: AppState
    private var entries: [(String, String, String, String)] { [
        (tr("购买与续费", "Buy & renew"),
         tr("套餐管理及服务续费", "Plan management and renewal"), "cart", "marketplace"),
        (tr("礼品卡", "Gift cards"),
         tr("兑换和管理礼品卡", "Redeem and manage gift cards"), "gift", "giftcard"),
        (tr("钱包充值", "Wallet top-up"),
         tr("账户余额管理", "Account balance"), "wallet.pass", "wallet"),
        (tr("邀请好友", "Invite friends"),
         tr("邀请奖励与推广", "Invite rewards"), "person.2", "invite"),
        (tr("我的订单", "My orders"),
         tr("查看历史订单和支付记录", "Order and payment history"), "doc.text", "orders"),
        (tr("账户安全", "Account security"),
         tr("登录和安全设置", "Sign-in and security settings"), "lock.shield", "security"),
    ] }
    var body: some View {
        IntegratedPage {
            VStack(alignment: .leading, spacing: 0) {
                HStack(alignment: .top) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(tr("账户中心", "Account")).font(.largeTitle.bold())
                        Text(tr("管理您的账户信息、套餐和服务", "Manage your account, plan and services")).foregroundStyle(.secondary)
                    }
                    Spacer()
                    Button(tr("退出登录", "Sign out")) { state.signOut() }
                        .buttonStyle(PressStyle()).foregroundStyle(.secondary)
                        .hoverHighlight(corner: 8)
                }
                // 账户分区
                HStack(spacing: 14) {
                    ZStack {
                        Circle().fill(LinearGradient(colors: [.blue, Color(red: 0.35, green: 0.3, blue: 1)],
                                                     startPoint: .topLeading, endPoint: .bottomTrailing))
                            .frame(width: 54, height: 54)
                        Text("F").font(.title2.bold()).foregroundStyle(.white)
                    }
                    VStack(alignment: .leading, spacing: 2) {
                        HStack(spacing: 8) {
                            Text(state.email.map(localized) ?? tr("未登录", "Not signed in")).font(.headline)
                            Text(localized(state.syncState)).font(.caption.bold())
                                .foregroundStyle(.green)
                                .padding(.horizontal, 9).padding(.vertical, 2)
                                .background(Color.green.opacity(0.12), in: Capsule())
                        }
                        Text(state.authKind == "sublink" ? tr("订阅链接登录", "Subscription link sign-in") : tr("个人账户", "Personal account"))
                            .font(.caption).foregroundStyle(.secondary)
                        if !state.lastSyncText.isEmpty {
                            Text(tr("最近同步：\(state.lastSyncText)", "Last synced: \(state.lastSyncText)"))
                                .font(.caption).foregroundStyle(.secondary)
                        }
                    }
                    Spacer()
                    PillButton(title: state.syncState == "同步中…" ? tr("同步中…", "Syncing…") : tr("同步", "Sync"), disabled: state.syncState == "同步中…") {
                        Task {
                            if state.authKind == "sublink",
                               let link = state.keychainGet("sublink") { await state.syncSubLink(link) }
                            else { await state.syncPortal() }
                        }
                    }
                }
                .padding(.vertical, 18)
                Divider()
                // 套餐分区
                HStack(spacing: 10) {
                    Text(tr("我的套餐", "My plan")).font(.title3.bold())
                    Text(localized(state.planState)).font(.caption.bold())
                        .foregroundStyle(state.planState == "生效中" ? .green : .orange)
                        .padding(.horizontal, 9).padding(.vertical, 2)
                        .background((state.planState == "生效中" ? Color.green : Color.orange)
                            .opacity(0.12), in: Capsule())
                    Spacer()
                    Text(localized(state.planName)).font(.callout).foregroundStyle(.secondary)
                }
                .padding(.top, 18)
                HStack(alignment: .center, spacing: 28) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(state.remainingText.isEmpty ? "—" : localized(state.remainingText))
                            .font(.system(size: 32, weight: .semibold)).foregroundStyle(.blue)
                        Text(tr("剩余可用流量", "Data remaining") + (state.usageText.isEmpty ? "" : tr(" / 总流量 ", " / total ") + (state.usageText.split(separator: "/").last?.trimmingCharacters(in: .whitespaces) ?? "")))
                            .font(.caption).foregroundStyle(.secondary)
                    }
                    VStack(alignment: .leading, spacing: 6) {
                        HStack {
                            Text(tr("剩余比例", "Remaining")).foregroundStyle(.secondary); Spacer()
                            Text(state.usageFraction.map { "\(Int($0 * 100))%" } ?? "—")
                        }.font(.callout)
                        FlinkProgress(fraction: state.usageFraction)
                    }
                    .frame(maxWidth: .infinity)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(state.expiryText).font(.headline)
                        Text(tr("套餐到期时间", "Plan expiry")).font(.caption).foregroundStyle(.secondary)
                    }
                    Button { openURL("https://web.flinkvpn.com/#portal=marketplace") } label: {
                        Text(tr("购买与续费 ›", "Buy & renew ›")).font(.headline).foregroundStyle(.white)
                            .padding(.horizontal, 24).padding(.vertical, 12)
                            .background(Color(red: 0.08, green: 0.36, blue: 1),
                                        in: Capsule())
                    }.buttonStyle(PressStyle()).hoverHighlight(corner: 22)
                }
                .padding(.vertical, 14)
                Text(tr("最多设备：\(state.maxDevices) 台 · 用量更新：\(state.usageUpdatedText)",
                        "Max devices: \(state.maxDevices) · Usage updated: \(state.usageUpdatedText)"))
                    .font(.caption).foregroundStyle(.secondary)
                Divider().padding(.top, 18)
                // 网页服务分区:入口是整面内的行,不是卡片
                HStack {
                    Text(tr("网页服务", "Web services")).font(.title3.bold())
                    Spacer()
                    Text(tr("将在默认浏览器中打开", "Opens in your default browser")).font(.caption).foregroundStyle(.secondary)
                }
                .padding(.top, 18).padding(.bottom, 6)
                LazyVGrid(columns: [GridItem(.flexible(), spacing: 36),
                                    GridItem(.flexible(), spacing: 36)],
                          spacing: 0) {
                    ForEach(entries, id: \.0) { e in
                        Button { openURL("https://web.flinkvpn.com/#portal=\(e.3)") } label: {
                            HStack(spacing: 12) {
                                ChipIcon(icon: e.2, color: .blue)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(e.0).font(.body.bold()).foregroundStyle(.primary)
                                    Text(e.1).font(.caption).foregroundStyle(.secondary)
                                }
                                Spacer()
                                Text("↗").foregroundStyle(.secondary)
                            }
                            .padding(.vertical, 13)
                            .overlay(alignment: .bottom) { Divider() }
                            .hoverHighlight(corner: 10)
                        }.buttonStyle(PressStyle())
                    }
                }
                // 底部状态分区
                HStack(spacing: 0) {
                    HStack(spacing: 10) {
                        ChipIcon(icon: "shield", color: .green)
                        Text(tr("账户服务状态", "Account status")).font(.body.bold())
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    Divider().frame(height: 34)
                    HStack(spacing: 10) {
                        ChipIcon(icon: "arrow.triangle.2.circlepath", color: .blue)
                        VStack(alignment: .leading, spacing: 1) {
                            Text(tr("数据同步", "Data sync")).font(.body.bold())
                            Text(localized(state.syncState)).font(.caption).foregroundStyle(.secondary)
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.leading, 24)
                    Divider().frame(height: 34)
                    HStack(spacing: 10) {
                        ChipIcon(icon: "laptopcomputer.and.iphone", color: .blue)
                        VStack(alignment: .leading, spacing: 1) {
                            Text(tr("设备管理", "Devices")).font(.body.bold())
                            Text(tr("设备上限 \(state.maxDevices) 台", "Up to \(state.maxDevices) devices"))
                                .font(.caption).foregroundStyle(.secondary)
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.leading, 24)
                }
                .padding(.top, 20)
            }
        }
    }
}

struct SettingsView: View {
    @EnvironmentObject var engine: Engine
    @EnvironmentObject var appearance: AppearanceSettings
    @AppStorage("autoConnect") private var autoConnect = false
    @AppStorage("closeToMenuBar") private var closeToMenuBar = true
    @AppStorage("syncInterval") private var syncInterval = 0
    @ObservedObject private var updater = AppUpdater.shared
    var body: some View {
        IntegratedPage {
            VStack(alignment: .leading, spacing: 0) {
                HStack {
                    Text(tr("系统设置", "Settings")).font(.largeTitle.bold())
                    Spacer()
                    Text(tr("● 自动保存到本机", "● Saved automatically")).font(.caption).foregroundStyle(.secondary)
                        .padding(.horizontal, 12).padding(.vertical, 6)
                        .liquidGlassCapsule()
                }
                Text(tr("通用", "General")).font(.headline).padding(.top, 24).padding(.bottom, 4)
                settingRow(icon: "power",
                           title: tr("启动后自动连接", "Connect on launch"),
                           sub: tr("打开 FlinkVPN 后自动连接已保存节点。",
                                   "Connect to the saved node when FlinkVPN opens.")) {
                    HStack(spacing: 8) {
                        Text(autoConnect ? tr("已开启", "On") : tr("已关闭", "Off")).foregroundStyle(.secondary)
                        FlinkToggle(isOn: $autoConnect)
                    }
                }
                .padding(.vertical, 14)
                Divider()
                settingRow(icon: "macwindow",
                           title: tr("关闭窗口时", "When closing the window"),
                           sub: tr("保留在菜单栏可快速打开和连接。",
                                   "Keep in the menu bar for quick access.")) {
                    SegControl(options: [tr("保留菜单栏", "Menu bar"), tr("退出应用", "Quit")],
                               selection: Binding(get: { closeToMenuBar ? 0 : 1 },
                                                  set: { closeToMenuBar = $0 == 0 }))
                        .frame(width: 220)
                }
                .padding(.vertical, 14)
                Group {
                Text(tr("连接", "Connection")).font(.headline).padding(.top, 24).padding(.bottom, 4)
                settingRow(icon: "arrow.triangle.2.circlepath",
                           title: tr("订阅自动同步", "Auto-sync subscription"),
                           sub: tr("按间隔自动同步订阅与套餐；节点页可随时手动刷新。",
                                   "Sync subscription and plan on an interval; refresh anytime on Nodes.")) {
                    SegControl(options: [tr("30 分钟", "30 min"), tr("6 小时", "6 hours"), tr("24 小时", "24 hours")],
                               selection: $syncInterval).frame(width: 260)
                }
                .padding(.vertical, 14)
                Divider()
                settingRow(icon: "shield", title: tr("引擎", "Engine"),
                           sub: tr("连接时系统会弹出管理员授权，用于启动 TUN 引擎。",
                                   "macOS asks for administrator permission to start the TUN engine when connecting.")) {
                    Text(engine.engineInstalled
                         ? tr("Mihomo 已安装", "Mihomo installed")
                         : tr("未安装", "Not installed"))
                        .foregroundStyle(engine.engineInstalled ? .green : .red)
                }
                .padding(.vertical, 14)
                Text(tr("外观与语言", "Appearance & language"))
                    .font(.headline).padding(.top, 24).padding(.bottom, 4)
                settingRow(icon: "circle.lefthalf.filled",
                           title: tr("应用主题", "App theme"), sub: nil) {
                    SegControl(
                        options: [tr("浅色", "Light"), tr("深色", "Dark"),
                                  tr("跟随系统", "System")],
                        selection: Binding(
                            get: { AppThemePref.allCases
                                .firstIndex(of: appearance.theme) ?? 2 },
                            set: { appearance.theme =
                                AppThemePref.allCases[$0] }))
                        .frame(width: 300)
                }
                .padding(.vertical, 14)
                Divider()
                settingRow(icon: "character",
                           title: tr("界面语言", "Interface language"),
                           sub: nil) {
                    SegControl(
                        options: ["简体中文", "English"],
                        selection: Binding(
                            get: { appearance.language == .en ? 1 : 0 },
                            set: { appearance.language = $0 == 1 ? .en : .zh }))
                        .frame(width: 220)
                }
                .padding(.vertical, 14)
                Divider()
                settingRow(icon: "arrow.down.circle",
                           title: tr("版本 \(AppVersion.current) · Mac 原生版",
                                     "Version \(AppVersion.current) · Native Mac app"),
                           sub: updateStatusText) {
                    HStack(spacing: 8) {
                        if updateShowsManual {
                            PillButton(title: tr("手动下载",
                                                 "Manual download")) {
                                openURL("https://flinkvpn.com")
                            }
                        }
                        PillButton(title: updateButtonTitle,
                                   disabled: updateButtonDisabled) {
                            updateButtonAction()
                        }
                    }
                }
                .padding(.vertical, 14)
                }
            }
        }
        // Opening Settings checks once (v0.2.7); auto-check
        // rules keep it from disturbing an update in flight.
        .onAppear { updater.checkOnSettingsOpen() }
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
    // Update row is driven by AppUpdater's phase: check ->
    // download (real percent) -> verify -> restart & install.
    // Failures show a plain-language reason plus manual download.
    private var updateButtonTitle: String {
        switch updater.phase {
        case .idle: return tr("检查更新", "Check for updates")
        case .checking: return tr("检查中…", "Checking…")
        case .upToDate: return tr("已是最新版本", "You're on the latest version")
        case .available(let v):
            return tr("下载并安装 v\(v)", "Download & install v\(v)")
        case .downloading(_, let percent):
            return tr("下载中 \(percent)%", "Downloading \(percent)%")
        case .verifying: return tr("校验中…", "Verifying…")
        case .ready: return tr("重启并安装", "Restart & install")
        case .installing: return tr("正在重启…", "Restarting…")
        case .failed(_, _, let retryDownload, let retryInstall):
            // Check failure (not download/install): say so, and
            // that tapping retries -- never "latest version".
            if !retryDownload && !retryInstall {
                return tr("检查失败，点击重试",
                          "Check failed, tap to retry")
            }
            return tr("重试", "Retry")
        }
    }
    private var updateButtonDisabled: Bool {
        switch updater.phase {
        case .checking, .downloading, .verifying, .installing:
            return true
        default: return false
        }
    }
    private var updateShowsManual: Bool {
        if case .failed = updater.phase { return true }
        return false
    }
    private var updateStatusText: String? {
        switch updater.phase {
        case .available(let v):
            return tr("发现新版本 v\(v)，点右侧按钮下载安装。",
                      "Version v\(v) is available. Use the button to download and install it.")
        case .downloading(let v, _):
            return tr("正在下载 v\(v)，请不要关闭应用。",
                      "Downloading v\(v). Please keep the app open.")
        case .verifying(let v):
            return tr("正在校验 v\(v) 安装包…",
                      "Verifying the v\(v) package…")
        case .ready(let v):
            return tr("v\(v) 已下载并校验通过，点「重启并安装」完成更新。如果当前已连接，安装时会先断开连接并弹出管理员密码框，请输入密码确认；未连接则不会弹框。",
                      "v\(v) is downloaded and verified. Choose Restart & install to finish. If you are connected, it disconnects first and shows an admin password prompt — enter your password to confirm. No prompt appears when disconnected.")
        case .installing(let v):
            return tr("正在安装 v\(v)…如弹出管理员密码框，请输入密码确认。",
                      "Installing v\(v)… If an admin password prompt appears, enter your password to confirm.")
        case .failed(let zh, let en, _, _):
            return tr(zh, en)
        default:
            return nil
        }
    }
    private func updateButtonAction() {
        switch updater.phase {
        case .idle, .upToDate:
            updater.check()
        case .available:
            updater.downloadAndPrepare()
        case .ready:
            updater.installAndRelaunch()
        case .failed(_, _, let retryDownload, let retryInstall):
            if retryInstall { updater.installAndRelaunch() }
            else if retryDownload { updater.downloadAndPrepare() }
            else { updater.check() }
        case .checking, .downloading, .verifying, .installing:
            break
        }
    }
}

/// Menu-bar popup: vertical card like Windows tray.
/// Menu-bar popup, 1:1 with the Windows tray popup
/// (TrayPopupWindow.xaml, Yi 2026-12-24 "Windows与Mac弹窗一致"):
/// 360 wide, padding 24/18, header logo+gear+ellipsis, divider,
/// 104 power with ring, status 24 + duration below, node card,
/// remaining-traffic row + bar, divider, 打开主窗口 / 退出.
/// No split-mode segment, exit-IP or speed row here -- Windows
/// popup has none; those live on the home page.
struct MenuBarView: View {
    @EnvironmentObject var state: AppState
    @EnvironmentObject var engine: Engine
    @EnvironmentObject var appearance: AppearanceSettings
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.openWindow) private var openWindow
    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 6) {
                if let logo = logoImage() {
                    Image(nsImage: logo).resizable().frame(width: 22, height: 22)
                }
                Text("FlinkVPN").font(.system(size: 18, weight: .semibold).italic())
                    .foregroundStyle(LinearGradient(
                        colors: [Color(red: 0, green: 0.66, blue: 1),
                                 Color(red: 0, green: 0.43, blue: 1),
                                 Color(red: 0.43, green: 0, blue: 1)],
                        startPoint: .leading, endPoint: .trailing))
                Spacer()
                Button { openMain(page: .settings) } label: {
                    Image(systemName: "gearshape").font(.system(size: 17))
                        .foregroundStyle(.secondary).padding(6)
                }.buttonStyle(PressStyle())
                Button { openMain(page: nil) } label: {
                    Image(systemName: "ellipsis").font(.system(size: 17))
                        .foregroundStyle(.secondary).padding(6)
                }.buttonStyle(PressStyle())
            }
            Divider()
            Button {
                state.notice = engine.connected ? "正在断开…" : "正在连接…"
                Task { if engine.connected { await engine.disconnect() } else { await engine.connect() } }
            } label: {
                ZStack {
                    Image(systemName: "power").font(.system(size: 36, weight: .light))
                        .opacity(engine.connecting || engine.disconnecting ? 0.45 : 1)
                    if engine.connecting || engine.disconnecting {
                        TimelineView(.animation) { ctx in
                            Circle().trim(from: 0.15, to: 0.85)
                                .stroke(Color.white,
                                        style: StrokeStyle(lineWidth: 3, lineCap: .round))
                                .frame(width: 48, height: 48)
                                .rotationEffect(.degrees(
                                    ctx.date.timeIntervalSinceReferenceDate
                                        .truncatingRemainder(dividingBy: 1) * 360))
                        }
                    }
                }
                    .foregroundStyle(.white).frame(width: 88, height: 88)
                    .background(engine.connected
                        ? Color(red: 0.07, green: 0.73, blue: 0.51)   // #12B981
                        : Color(red: 0.08, green: 0.36, blue: 1),      // #155CFF
                        in: Circle())
                    .overlay(Circle().stroke(
                        engine.connected
                            ? Color(red: 0.85, green: 0.96, blue: 0.91)
                            : Color(red: 0.85, green: 0.91, blue: 1), lineWidth: 6))
            }.buttonStyle(PowerPressStyle())
                .disabled(engine.connecting || engine.disconnecting)
                .frame(maxWidth: .infinity)
            VStack(spacing: 2) {
                HStack(spacing: 8) {
                    if engine.connected {
                        Image(systemName: "checkmark.shield")
                            .font(.system(size: 20))
                            .foregroundStyle(Color(red: 0.05, green: 0.62, blue: 0.43))
                    }
                    Text(engine.connected ? tr("已连接", "Connected")
                         : engine.connecting ? tr("连接中…", "Connecting…")
                         : engine.disconnecting ? tr("断开中…", "Disconnecting…")
                         : tr("未连接", "Not connected"))
                        .font(.system(size: 20))
                        .foregroundStyle(engine.connected
                            ? Color(red: 0.05, green: 0.62, blue: 0.43)
                            : Color.primary)
                }
                if engine.connected, let since = engine.connectedSince {
                    TimelineView(.periodic(from: .now, by: 1)) { _ in
                        Text(elapsedText(since)).font(.system(size: 13))
                            .foregroundStyle(.secondary)
                    }
                }
            }.frame(maxWidth: .infinity)
            Button { openMain(page: .nodes) } label: {
                HStack(spacing: 12) {
                    FlagChip(nodeName: state.selectedNode, size: 40)
                    VStack(alignment: .leading, spacing: 1) {
                        Text(state.selectedNode.isEmpty ? tr("自动推荐", "Auto (recommended)") : state.selectedNode)
                            .font(.system(size: 15)).lineLimit(1)
                        Text(engine.connected ? tr("已连接节点", "Connected node") : tr("已选择节点", "Selected node"))
                            .font(.system(size: 12)).foregroundStyle(.secondary)
                    }
                    Spacer()
                    Image(systemName: "chevron.right").font(.system(size: 16))
                        .foregroundStyle(.secondary)
                }
                .padding(.horizontal, 14).padding(.vertical, 10)
                .liquidGlass(cornerRadius: 12)
            }.buttonStyle(PressStyle())
            VStack(alignment: .leading, spacing: 6) {
                Text(tr("分流模式", "Split mode")).font(.system(size: 13)).foregroundStyle(.secondary)
                SegControl(options: [tr("全局模式", "Global"), tr("规则模式", "Rules"), tr("自动分流", "Auto")],
                           selection: Binding(get: { engine.mode },
                                              set: { engine.setMode($0) }))
                Text(engine.mode == 0
                     ? tr("全部流量走节点", "All traffic via the node")
                     : engine.mode == 1
                         ? tr("按规则匹配，首条命中的规则生效",
                              "First matching rule wins")
                         : tr("自动选择每条连接的走向",
                              "Automatically routes each connection"))
                    .font(.system(size: 12)).foregroundStyle(.secondary)
            }
            HStack {
                Text(tr("剩余流量", "Data remaining")).font(.system(size: 13)).foregroundStyle(.secondary)
                Spacer()
                Text(state.trafficText.isEmpty ? "—" : localized(state.trafficText))
                    .font(.system(size: 13))
            }
            FlinkProgress(fraction: state.usageFraction)
            Divider()
            HStack {
                Button { openMain(page: nil) } label: {
                    HStack(spacing: 8) {
                        Image(systemName: "display").font(.system(size: 17))
                        Text(tr("打开主窗口", "Open main window"))
                    }.padding(4)
                }.buttonStyle(PressStyle())
                Spacer()
                Button { NSApplication.shared.terminate(nil) } label: {
                    HStack(spacing: 8) {
                        Image(systemName: "rectangle.portrait.and.arrow.right")
                            .font(.system(size: 17))
                        Text(tr("退出", "Quit"))
                    }.padding(4)
                }.buttonStyle(PressStyle())
            }
        }
        .padding(.horizontal, 20).padding(.vertical, 14).frame(width: 320)
        // 莹白透明模糊液态 popup on the same pale shell
        // ambience; the glass node card is the only card layer.
        .background(ZStack {
            LinearGradient(colors: colorScheme == .dark
                                ? [Color(red: 0.05, green: 0.08, blue: 0.17),
                                   Color(red: 0.07, green: 0.11, blue: 0.22)]
                                : [Color(red: 0.80, green: 0.89, blue: 1),
                                   Color(red: 0.90, green: 0.95, blue: 1)],
                           startPoint: .topLeading, endPoint: .bottomTrailing)
            RadialGradient(colors: [Color.blue.opacity(0.16), .clear],
                           center: .center, startRadius: 0, endRadius: 190)
                .frame(width: 380, height: 380).offset(x: -110, y: -160)
            RadialGradient(colors: [Color.cyan.opacity(0.13), .clear],
                           center: .center, startRadius: 0, endRadius: 180)
                .frame(width: 360, height: 360).offset(x: 120, y: 180)
        })
    }
    private func openMain(page: Page?) {
        NSApp.activate(ignoringOtherApps: true)
        openWindow(id: "main")
        if let page {
            NotificationCenter.default.post(
                name: Notification.Name("FlinkOpenPage"), object: page.rawValue)
        }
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
                .environmentObject(AppearanceSettings.shared)
                .frame(width: 1020, height: 700).background(ShellBackground()))),
            ("mac-home", AnyView(HomeView(goNodes: {}).environmentObject(state).environmentObject(engine)
                .frame(width: 780, height: 700).background(ShellBackground()))),
            ("mac-nodes", AnyView(NodesView().environmentObject(state).environmentObject(engine)
                .frame(width: 780, height: 700).background(ShellBackground()))),
            ("mac-account", AnyView(AccountView().environmentObject(state)
                .frame(width: 780, height: 700).background(ShellBackground()))),
            ("mac-settings", AnyView(SettingsView().environmentObject(engine)
                .environmentObject(AppearanceSettings.shared)
                .frame(width: 780, height: 700).background(ShellBackground()))),
            ("mac-menubar", AnyView(MenuBarView().environmentObject(state).environmentObject(engine)
                .environmentObject(AppearanceSettings.shared))),
        ]
        for (name, view) in pages {
            let renderer = ImageRenderer(content: view
                .preferredColorScheme(
                    AppearanceSettings.shared.theme.colorScheme)
                .foregroundStyle(Color.primary))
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
        state.remainingText = "69.84 GB"; state.trafficText = "69.84 GB / 200.00 GB"; state.usageFraction = 0.75
        state.planState = "生效中"; state.expiryText = "2027-01-31"; state.maxDevices = 5; state.usageUpdatedText = "2026-12-24"; state.lastSyncText = "2026-12-24 07:30"
        // Appearance variants (Yi 2026-12-25 language/theme):
        // baseline zh/light, plus English and dark pages.
        // Original persisted choices are restored at the end
        // so a snapshot run never changes the user's settings.
        let appearance = AppearanceSettings.shared
        let origLang = appearance.language, origTheme = appearance.theme
        defer { appearance.language = origLang; appearance.theme = origTheme }
        let pages: [(String, Page, Bool, AppLanguage, AppThemePref)] = [
            ("mac-login", .home, true, .zh, .light),
            ("mac-login-totp", .home, true, .zh, .light),
            ("mac-home", .home, false, .zh, .light),
            ("mac-home-connecting", .home, false, .zh, .light),
            ("mac-nodes", .nodes, false, .zh, .light),
            ("mac-nodes-saved", .nodes, false, .zh, .light),
            ("mac-nodes-rules", .nodes, false, .zh, .light),
            ("mac-account", .account, false, .zh, .light),
            ("mac-settings", .settings, false, .zh, .light),
            ("mac-login-en", .home, true, .en, .light),
            ("mac-home-en", .home, false, .en, .light),
            ("mac-nodes-en", .nodes, false, .en, .light),
            ("mac-account-en", .account, false, .en, .light),
            ("mac-settings-en", .settings, false, .en, .light),
            ("mac-login-dark", .home, true, .zh, .dark),
            ("mac-home-dark", .home, false, .zh, .dark),
            ("mac-nodes-dark", .nodes, false, .zh, .dark),
            ("mac-account-dark", .account, false, .zh, .dark),
            ("mac-settings-dark", .settings, false, .zh, .dark),
            ("mac-settings-en-dark", .settings, false, .en, .dark),
            ("mac-nodes-rules-en-dark", .nodes, false, .en, .dark),
        ]
        for (name, page, login, lang, theme) in pages {
            appearance.language = lang; appearance.theme = theme
            state.totpRequired = (name == "mac-login-totp")
            engine.connecting = (name == "mac-home-connecting")
            state.notice = name == "mac-home-connecting" ? "正在连接…"
                : name == "mac-nodes-saved" ? "节点已保存，连接时生效。" : nil
            let view = name.hasPrefix("mac-nodes-rules")
                ? AnyView(NodesView(showRules: true, draft: SplitRules.defaultRules())
                    .environmentObject(state).environmentObject(engine)
                    .environmentObject(appearance)
                    .frame(width: 912, height: 744)
                    .preferredColorScheme(theme.colorScheme)
                    .foregroundStyle(Color.primary)
                    .background(ShellBackground()))
                : AnyView(ContentView(page: page, forceLogin: login)
                .environmentObject(state).environmentObject(engine)
                .environmentObject(appearance)
                .frame(width: 1120, height: 744)
                .preferredColorScheme(theme.colorScheme)
                .foregroundStyle(Color.primary))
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
        // Menu-bar popup snapshot (zh/light, then en/dark)
        for (name, lang, theme) in [("mac-menubar", AppLanguage.zh, AppThemePref.light),
                                    ("mac-menubar-en-dark", .en, .dark)] {
            appearance.language = lang; appearance.theme = theme
            let menu = MenuBarView().environmentObject(state)
                .environmentObject(engine).environmentObject(appearance)
                .preferredColorScheme(theme.colorScheme)
                .foregroundStyle(Color.primary)
            let host = NSHostingView(rootView: menu)
            host.frame = NSRect(x: 0, y: 0, width: 360, height: 560)
            let win = NSWindow(contentRect: host.frame, styleMask: [.titled],
                               backing: .buffered, defer: false)
            win.contentView = host; win.orderFront(nil)
            RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.6))
            host.layoutSubtreeIfNeeded()
            if let rep = host.bitmapImageRepForCachingDisplay(in: host.bounds) {
                host.cacheDisplay(in: host.bounds, to: rep)
                if let png = rep.representation(using: .png, properties: [:]) {
                    try? png.write(to: URL(fileURLWithPath: "\(dir)/\(name).png"))
                    print("wrote \(name).png")
                }
            }
            win.orderOut(nil)
        }
    }
}
