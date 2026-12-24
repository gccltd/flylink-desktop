import SwiftUI
import AppKit

@main
struct FlinkVPNMacMain {
    static func main() {
        let args = CommandLine.arguments
        if let i = args.firstIndex(of: "--render-shots"), i + 1 < args.count {
            // CI screenshot mode: render each page to PNG and exit.
            let dir = args[i + 1]
            Task { @MainActor in RenderShots.run(dir: dir); exit(0) }
            RunLoop.main.run()
            return
        }
        FlinkVPNApp.main()
    }
}

struct FlinkVPNApp: App {
    var body: some Scene {
        WindowGroup("FlinkVPN") {
            ContentView()
                .frame(minWidth: 980, minHeight: 680)
        }
        .windowStyle(.titleBar)
        MenuBarExtra("FlinkVPN", systemImage: "shield.lefthalf.filled") {
            MenuBarView()
        }
        .menuBarExtraStyle(.window)
    }
}

enum Page: String, CaseIterable, Identifiable {
    case home = "首页", nodes = "节点", account = "账户", settings = "设置"
    var id: String { rawValue }
    var icon: String {
        switch self {
        case .home: return "house"
        case .nodes: return "globe"
        case .account: return "person.crop.circle"
        case .settings: return "gearshape"
        }
    }
}

struct ContentView: View {
    @State private var page: Page = .home
    var body: some View {
        NavigationSplitView {
            VStack(alignment: .leading, spacing: 4) {
                HStack(spacing: 8) {
                    Text("F").font(.system(size: 26, weight: .black, design: .rounded))
                        .foregroundStyle(.blue)
                    VStack(alignment: .leading, spacing: 0) {
                        Text("FlinkVPN").font(.title3.bold())
                        Text("Fast. Secure. Free.").font(.caption).foregroundStyle(.secondary)
                    }
                }
                .padding(.horizontal, 12).padding(.vertical, 14)
                List(Page.allCases, selection: $page) { p in
                    Label(p.rawValue, systemImage: p.icon).tag(p)
                }
                .listStyle(.sidebar)
                Spacer()
                Text("Mac 原生预览版\n引擎未接入").font(.caption).foregroundStyle(.secondary)
                    .padding(12)
            }
            .navigationSplitViewColumnWidth(min: 190, ideal: 210, max: 240)
        } detail: {
            ZStack {
                LinearGradient(colors: [Color(red: 0.93, green: 0.96, blue: 1.0), .white],
                               startPoint: .top, endPoint: .bottom)
                    .ignoresSafeArea()
                switch page {
                case .home: HomeView()
                case .nodes: NodesView()
                case .account: AccountView()
                case .settings: SettingsView()
                }
            }
        }
    }
}

struct Card<Content: View>: View {
    @ViewBuilder var content: Content
    var body: some View {
        content
            .padding(16)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 18))
            .overlay(RoundedRectangle(cornerRadius: 18).stroke(Color.blue.opacity(0.12)))
    }
}

struct HomeView: View {
    @State private var notice: String?
    @State private var breathing = false
    var body: some View { ScrollView { content } }
    var content: some View {
            VStack(alignment: .leading, spacing: 14) {
                Text("首页").font(.largeTitle.bold())
                Text("安全、快速、稳定地连接全球网络").foregroundStyle(.secondary)
                if let notice {
                    Text(notice).font(.callout)
                        .padding(.horizontal, 14).padding(.vertical, 8)
                        .background(.ultraThinMaterial, in: Capsule())
                }
                powerButton
                Card {
                    HStack {
                        Image(systemName: "globe").font(.title2)
                        VStack(alignment: .leading) {
                            Text("未选择节点").font(.headline)
                            Text("登录并同步订阅后显示").font(.caption).foregroundStyle(.secondary)
                        }
                        Spacer()
                        Text("— ms").foregroundStyle(.secondary)
                        Text("切换节点 ›").foregroundStyle(.blue)
                    }
                }
                HStack(spacing: 14) {
                    speedCard(title: "下载速度", icon: "arrow.down", color: .blue)
                    speedCard(title: "上传速度", icon: "arrow.up", color: .purple)
                    Card {
                        VStack(alignment: .leading, spacing: 8) {
                            Label("连接信息", systemImage: "shield").font(.headline)
                            row("协议", "—"); Divider()
                            row("延迟", "—"); Divider()
                            row("剩余", "—")
                            ProgressView(value: 0).tint(.blue)
                        }
                    }
                }
                HStack(spacing: 14) {
                    Card {
                        VStack(alignment: .leading, spacing: 6) {
                            Label("出口 IP", systemImage: "globe").font(.headline)
                            Text("未连接").font(.title3.bold())
                            Text("连接后显示真实出口").font(.caption).foregroundStyle(.secondary)
                        }
                    }
                    Card {
                        VStack(alignment: .leading, spacing: 8) {
                            Label("分流模式", systemImage: "arrow.triangle.branch").font(.headline)
                            Picker("", selection: .constant(2)) {
                                Text("全局模式").tag(0); Text("规则模式").tag(1); Text("自动分流").tag(2)
                            }.pickerStyle(.segmented).labelsHidden()
                        }
                    }
                    Card {
                        HStack {
                            VStack(alignment: .leading, spacing: 4) {
                                Label("自动重连", systemImage: "info.circle").font(.headline)
                                Text("启动后自动连接").font(.caption).foregroundStyle(.secondary)
                            }
                            Spacer()
                            Toggle("", isOn: .constant(true)).labelsHidden()
                        }
                    }
                }
            }
            .padding(24)
        .onAppear { breathing = true }
    }

    private var powerButton: some View {
        ZStack {
            Circle().fill(Color.blue.opacity(0.18))
                .frame(width: 210, height: 210)
                .scaleEffect(breathing ? 1.12 : 0.94)
                .opacity(breathing ? 0.35 : 0.8)
                .animation(.easeInOut(duration: 1.4).repeatForever(autoreverses: true), value: breathing)
            Circle().stroke(Color.blue.opacity(0.35), style: StrokeStyle(lineWidth: 1, dash: [4, 6]))
                .frame(width: 180, height: 180)
            Button {
                if case .unavailable(let reason) = EngineIPC.probe() { notice = reason }
            } label: {
                Image(systemName: "power")
                    .font(.system(size: 54, weight: .semibold))
                    .foregroundStyle(.white)
                    .frame(width: 138, height: 138)
                    .background(LinearGradient(colors: [.blue, Color(red: 0.1, green: 0.45, blue: 1)],
                                               startPoint: .top, endPoint: .bottom),
                                in: Circle())
            }
            .buttonStyle(.plain)
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, 8)
    }

    private func speedCard(title: String, icon: String, color: Color) -> some View {
        Card {
            VStack(alignment: .leading, spacing: 8) {
                Label(title, systemImage: icon).font(.headline).foregroundStyle(color)
                HStack(alignment: .firstTextBaseline, spacing: 4) {
                    Text("0").font(.system(size: 30, weight: .bold))
                    Text("B/s").foregroundStyle(.secondary)
                }
                Path { p in
                    p.move(to: CGPoint(x: 0, y: 34)); p.addLine(to: CGPoint(x: 220, y: 34))
                }
                .stroke(color, lineWidth: 2).frame(height: 38)
                Text("总计 0 B").font(.caption).foregroundStyle(.secondary)
            }
        }
    }

    private func row(_ k: String, _ v: String) -> some View {
        HStack { Text(k).foregroundStyle(.secondary); Spacer(); Text(v) }
    }
}

struct NodesView: View {
    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text("节点").font(.largeTitle.bold())
            Text("登录并同步订阅后显示节点列表与真实延迟。").foregroundStyle(.secondary)
            Card { Text("暂无节点数据").foregroundStyle(.secondary) }
            Spacer()
        }.padding(24).frame(maxWidth: .infinity, alignment: .leading)
    }
}

struct AccountView: View {
    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text("账户").font(.largeTitle.bold())
            Card {
                VStack(alignment: .leading, spacing: 8) {
                    Text("未登录").font(.headline)
                    Text("账号登录与订阅同步随引擎接入一并上线。").foregroundStyle(.secondary)
                }
            }
            Spacer()
        }.padding(24).frame(maxWidth: .infinity, alignment: .leading)
    }
}

struct SettingsView: View {
    @AppStorage("autoConnect") private var autoConnect = true
    @AppStorage("closeToMenuBar") private var closeToMenuBar = true
    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text("系统设置").font(.largeTitle.bold())
            Card {
                VStack(spacing: 12) {
                    Toggle("启动后自动连接", isOn: $autoConnect)
                    Divider()
                    Toggle("关闭窗口时保留在菜单栏", isOn: $closeToMenuBar)
                }
            }
            Text("版本 0.2.2 · Mac 原生预览").font(.caption).foregroundStyle(.secondary)
            Spacer()
        }.padding(24).frame(maxWidth: .infinity, alignment: .leading)
    }
}

struct MenuBarView: View {
    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Circle().fill(.gray).frame(width: 9, height: 9)
                Text("未连接").font(.headline)
            }
            Text("Mac 引擎未接入（PacketTunnel 权限未获批）")
                .font(.caption).foregroundStyle(.secondary)
            Button("退出 FlinkVPN") { NSApplication.shared.terminate(nil) }
        }
        .padding(16).frame(width: 260)
    }
}

enum RenderShots {
    @MainActor static func run(dir: String) {
        try? FileManager.default.createDirectory(atPath: dir, withIntermediateDirectories: true)
        let pages: [(String, AnyView)] = [
            ("mac-home", AnyView(HomeView().content.frame(width: 900, height: 760))),
            ("mac-menubar", AnyView(MenuBarView())),
        ]
        for (name, view) in pages {
            let renderer = ImageRenderer(content: view)
            renderer.scale = 2
            if let image = renderer.nsImage,
               let tiff = image.tiffRepresentation,
               let rep = NSBitmapImageRep(data: tiff),
               let png = rep.representation(using: .png, properties: [:]) {
                try? png.write(to: URL(fileURLWithPath: "\(dir)/\(name).png"))
                print("wrote \(name).png")
            } else {
                print("FAILED \(name)")
            }
        }
    }
}
