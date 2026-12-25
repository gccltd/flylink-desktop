import SwiftUI

/// Interface language + app theme (Yi 2026-12-25: 设置里界面
/// 语言只有一种、应用主题只有跟随系统;要中英双语可切换,
/// 主题浅色/深色/跟随系统三选).
///
/// One observable object injected at both scene roots (main
/// window + menu-bar popup): switching in Settings re-renders
/// the whole tree immediately, and both choices persist in
/// UserDefaults across launches. Default language 简体中文,
/// default theme 跟随系统 (Windows parity: system/zh defaults).
enum AppLanguage: String, CaseIterable {
    case zh, en
}

enum AppThemePref: String, CaseIterable {
    case light, dark, system
    /// nil = follow the system appearance.
    var colorScheme: ColorScheme? {
        switch self {
        case .light: return .light
        case .dark: return .dark
        case .system: return nil
        }
    }
}

final class AppearanceSettings: ObservableObject {
    static let shared = AppearanceSettings()
    @Published var language: AppLanguage {
        didSet { UserDefaults.standard.set(language.rawValue,
                                           forKey: "appLanguage") }
    }
    @Published var theme: AppThemePref {
        didSet { UserDefaults.standard.set(theme.rawValue,
                                           forKey: "appTheme") }
    }
    private init() {
        language = AppLanguage(
            rawValue: UserDefaults.standard.string(forKey: "appLanguage") ?? "")
            ?? .zh
        theme = AppThemePref(
            rawValue: UserDefaults.standard.string(forKey: "appTheme") ?? "")
            ?? .system
    }
    var isEnglish: Bool { language == .en }
}

/// Pick the string for the current interface language. Views
/// re-render on switch because ContentView/MenuBarView observe
/// AppearanceSettings and recreate their child trees.
func tr(_ zh: String, _ en: String) -> String {
    AppearanceSettings.shared.isEnglish ? en : zh
}

/// Translate a canonical Chinese state/message string at display
/// time. AppState/Engine keep Chinese canonical values (code
/// compares syncState/planState/busy against them), so only the
/// rendered text is localized. Unknown strings (server plan
/// names, node names, raw errors) pass through unchanged.
func localized(_ zh: String) -> String {
    guard AppearanceSettings.shared.isEnglish else { return zh }
    if let en = localizedExact[zh] { return en }
    for (pattern, template) in localizedPatterns {
        if let regex = try? NSRegularExpression(pattern: pattern) {
            let range = NSRange(zh.startIndex..., in: zh)
            if regex.firstMatch(in: zh, range: range) != nil {
                return regex.stringByReplacingMatches(
                    in: zh, range: range, withTemplate: template)
            }
        }
    }
    for (prefix, en) in localizedPrefixes where zh.hasPrefix(prefix) {
        return en + String(zh.dropFirst(prefix.count))
    }
    return zh
}

private let localizedExact: [String: String] = [
    // sync / plan state
    "未同步": "Not synced",
    "同步中…": "Syncing…",
    "已同步": "Synced",
    "已同步（暂无订阅）": "Synced (no subscription)",
    "同步失败": "Sync failed",
    "登录已过期": "Session expired",
    "生效中": "Active",
    "已到期": "Expired",
    "未生效": "Not yet active",
    "已停用": "Disabled",
    "流量已用完": "Data used up",
    "待确认": "Pending",
    "暂无套餐": "No plan",
    "订阅套餐": "Subscription plan",
    "年度套餐": "Yearly plan",
    "基础月付": "Basic monthly",
    "标准月付": "Standard monthly",
    "月付套餐": "Monthly plan",
    "7 天订阅": "7-day subscription",
    "不限流量": "Unlimited data",
    "订阅链接": "Subscription link",
    // busy / notice / errors
    "正在登录…": "Signing in…",
    "正在验证…": "Verifying…",
    "正在验证订阅链接…": "Verifying subscription link…",
    "等待浏览器确认…": "Waiting for browser confirmation…",
    "正在连接…": "Connecting…",
    "正在断开…": "Disconnecting…",
    "已断开": "Disconnected",
    "未连接": "Not connected",
    "获取中…": "Loading…",
    "获取失败，点重试": "Failed to load. Tap to retry",
    "请填写邮箱和密码。": "Enter your email and password.",
    "请输入 6 位验证码。": "Enter the 6-digit code.",
    "请输入验证器上的 6 位验证码。":
        "Enter the 6-digit code from your authenticator app.",
    "请输入 https 订阅链接。": "Enter an https subscription link.",
    "订阅链接里没有可用节点，请核对链接。":
        "No usable nodes in this subscription link. Check the link.",
    "请先点选一个节点，再使用。": "Select a node first.",
    "节点已保存，连接时生效。": "Node saved. It applies when you connect.",
    "节点已保存，重新连接后生效。":
        "Node saved. It applies after you reconnect.",
    "模式已保存，下次连接生效。":
        "Mode saved. It applies on the next connection.",
    "规则已保存，连接时生效。": "Rules saved. They apply when you connect.",
    "规则已保存，下次连接生效。":
        "Rules saved. They apply on the next connection.",
    "暂无节点，请先同步订阅。": "No nodes yet. Sync your subscription first.",
    "请先登录并同步节点，再连接。":
        "Sign in and sync nodes before connecting.",
    "登录已过期，请重新登录。": "Your session has expired. Sign in again.",
    "操作太频繁，请稍后再试。": "Too many attempts. Try again later.",
    "网页登录暂未开启，请先用订阅链接登录。":
        "Web sign-in is not available yet. Use a subscription link.",
    "服务器返回了无法识别的数据，请稍后重试。":
        "The server returned unrecognized data. Try again later.",
    "登录失败，请核对邮箱和密码后重试。":
        "Sign-in failed. Check your email and password and try again.",
    "动态验证码不正确，请核对后重试。":
        "Incorrect verification code. Check it and try again.",
    "动态验证码不正确或已过期，请重试。":
        "The verification code is incorrect or expired. Try again.",
    "网络连接失败，请检查网络后重试。":
        "Network connection failed. Check your network and try again.",
    "邮箱尚未验证，请先在用户中心完成注册验证。":
        "This email is not verified yet. Finish registration in the user center first.",
    "邮箱或密码不正确，请核对后重试。":
        "Incorrect email or password. Check them and try again.",
    "未知错误": "Unknown error",
    "正在等待网页登录确认，请先在浏览器完成或取消。":
        "Waiting for web sign-in confirmation. Finish in the browser or cancel.",
    "无法打开浏览器，请检查默认浏览器后重试。":
        "Could not open the browser. Check your default browser and try again.",
    "请在浏览器打开的用户中心确认登录，确认后自动回到这里（5 分钟内有效）。":
        "Confirm sign-in in the user center opened in your browser; you will return here automatically (valid for 5 minutes).",
    "网页登录失败，请重试。": "Web sign-in failed. Try again.",
    "同步失败，请重试。": "Sync failed. Try again.",
    "订阅同步失败。": "Subscription sync failed.",
    "本机登录回调监听失败，请重试。":
        "Local sign-in callback listener failed. Try again.",
    "已取消网页登录。": "Web sign-in cancelled.",
    "网页登录等待超时（5 分钟），请重新点“通过 FlinkVPN 登录”。":
        "Web sign-in timed out (5 minutes). Tap \"Sign in with FlinkVPN\" again.",
    "网页登录回调异常，请重新登录。":
        "Web sign-in callback error. Sign in again.",
    "网页登录回调校验失败，请重新登录。":
        "Web sign-in callback verification failed. Sign in again.",
    "引擎未安装：包内缺少 Mihomo，请重新安装完整版。":
        "Engine not installed: Mihomo is missing from the package. Reinstall the full version.",
    "引擎配置写入失败。": "Failed to write the engine configuration.",
    "未授权管理员权限，引擎无法启动 TUN。":
        "Administrator permission was not granted, so the engine cannot start TUN.",
    "引擎启动超时，请查看日志后重试。":
        "Engine start timed out. Check the log and try again.",
    "无法运行引擎校验": "Could not run engine validation",
    "分流规则有问题，当前未连接：国内 IP 段规则需要 GeoIP 数据，暂不可开启，请在节点页管理规则里关闭后重试。(SPLIT_RULES_INVALID)":
        "Split rules are invalid; not connected: the China IP range rule needs GeoIP data and cannot be enabled yet. Turn it off under Manage rules on the Nodes page and try again. (SPLIT_RULES_INVALID)",
    // settings update check
    "检查更新": "Check for updates",
    "检查中…": "Checking…",
    "已是最新版本": "You're on the latest version",
    "检查失败，点重试": "Check failed. Tap to retry",
]

private let localizedPrefixes: [(String, String)] = [
    ("已在使用此节点：", "Already using this node: "),
    ("已连接 ", "Connected to "),
    ("发现新版本 ", "New version available: "),
    ("引擎配置校验失败：", "Engine configuration validation failed: "),
    ("引擎启动超时：", "Engine start timed out: "),
]

private let localizedPatterns: [(String, String)] = [
    ("^请求失败（(.+)），请稍后重试。$",
     "Request failed ($1). Try again later."),
    ("^同步失败（(.+)）。$", "Sync failed ($1)."),
    ("^登录失败（(.+)），请稍后重试。$",
     "Sign-in failed ($1). Try again later."),
    ("^订阅下载失败（(.+)），链接可能已失效。$",
     "Subscription download failed ($1). The link may have expired."),
    ("^订阅链接登录成功，已同步 (\\d+) 个节点。$",
     "Signed in with subscription link. Synced $1 nodes."),
]

/// Region column display name (node names themselves are server
/// data and stay as-is; only the derived region label localizes).
func localizedRegion(_ zh: String) -> String {
    guard AppearanceSettings.shared.isEnglish else { return zh }
    return [
        "日本": "Japan", "新加坡": "Singapore", "中国香港": "Hong Kong, China",
        "中国台湾": "Taiwan, China", "韩国": "South Korea",
        "美国": "United States", "中国澳门": "Macao, China",
        "英国": "United Kingdom", "德国": "Germany", "法国": "France",
        "加拿大": "Canada", "澳大利亚": "Australia", "荷兰": "Netherlands",
        "印度": "India", "泰国": "Thailand", "越南": "Vietnam",
        "马来西亚": "Malaysia", "菲律宾": "Philippines",
        "印度尼西亚": "Indonesia", "俄罗斯": "Russia", "土耳其": "Türkiye",
        "巴西": "Brazil", "墨西哥": "Mexico", "西班牙": "Spain",
        "意大利": "Italy", "瑞士": "Switzerland", "瑞典": "Sweden",
        "波兰": "Poland", "其他": "Other",
    ][zh] ?? zh
}
