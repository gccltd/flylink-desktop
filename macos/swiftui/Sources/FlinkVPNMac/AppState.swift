import Foundation
import CryptoKit
import Security
import AppKit

struct NodeItem: Identifiable, Equatable {
    var id: String; var name: String; var protocolName: String
    var host: String; var port: Int; var info: Bool
    var delayMs: Int? = nil
}

@MainActor
final class AppState: ObservableObject {
    static let shared = AppState()
    @Published var email: String? = nil
    @Published var authKind: String = ""        // cognito | web | sublink
    @Published var totpRequired = false         // MFA challenge pending
    @Published var nodes: [NodeItem] = []
    @Published var selectedNode: String = ""
    @Published var planName: String = ""
    @Published var usageText: String = ""
    @Published var usageFraction: Double? = nil  // remaining fraction 0...1
    @Published var remainingText: String = ""
    @Published var trafficText: String = ""  // "remaining / total", tray popup like Windows
    @Published var syncState: String = "未同步"
    @Published var planState: String = "—"
    @Published var expiryText: String = "—"
    @Published var maxDevices: Int = 0
    @Published var usageUpdatedText: String = "—"
    @Published var lastSyncText: String = ""
    /// Unread message-notification count for the F-mark red
    /// dot. Nil = unknown (not signed in, subscription-link
    /// sign-in, never queried, or credential truly expired):
    /// no dot, and the tooltip names no number. Memory only,
    /// never persisted; cleared on sign-out/identity switch.
    @Published var unreadCount: Int? = nil
    private var unreadPollTask: Task<Void, Never>? = nil
    /// Token whose credential proved truly expired (401/403):
    /// polling stops for it instead of re-presenting a dead
    /// token every 5 minutes. A new sign-in re-arms the query.
    private var unreadAuthDeadToken: String? = nil
    // Top capsule toast: auto-dismisses after 4s (Yi 12-24:
    // 首页顶部弹窗常驻不消失). Every assignment reschedules;
    // clearing cancels. Previously nothing ever cleared it.
    @Published var notice: String? = nil {
        didSet {
            noticeTimer?.cancel(); noticeTimer = nil
            guard notice != nil else { return }
            noticeTimer = Task { @MainActor [weak self] in
                try? await Task.sleep(nanoseconds: 4_000_000_000)
                guard !Task.isCancelled else { return }
                self?.notice = nil
            }
        }
    }
    private var noticeTimer: Task<Void, Never>? = nil
    @Published var busy: String? = nil
    @Published var webWaiting = false   // browser confirm pending
    private var webListener: LoopbackListener? = nil
    var accessToken: String? = nil
    var refreshToken: String? = nil
    private var totpSession: String? = nil
    private var totpUsername: String? = nil
    private var totpRemember = true
    var accountId: String? = nil
    var artifactYAML: String? = nil   // retained subscription config (0600 file too)
    var isSignedIn: Bool { email != nil || authKind == "sublink" }

    private let apiOrigin = "https://portal.gccwebos.com"
    private let portalWeb = "https://web.flinkvpn.com"

    // MARK: Keychain
    func keychainSet(_ key: String, _ value: String?) {
        let q: [String: Any] = [kSecClass as String: kSecClassGenericPassword,
                                kSecAttrService as String: "com.flinkvpn.desktop",
                                kSecAttrAccount as String: key]
        SecItemDelete(q as CFDictionary)
        guard let value, let data = value.data(using: .utf8) else { return }
        var add = q; add[kSecValueData as String] = data
        SecItemAdd(add as CFDictionary, nil)
    }
    func keychainGet(_ key: String) -> String? {
        let q: [String: Any] = [kSecClass as String: kSecClassGenericPassword,
                                kSecAttrService as String: "com.flinkvpn.desktop",
                                kSecAttrAccount as String: key,
                                kSecReturnData as String: true]
        var out: AnyObject?
        guard SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess,
              let data = out as? Data else { return nil }
        return String(data: data, encoding: .utf8)
    }

    private var supportDir: URL {
        let d = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("FlinkVPN", isDirectory: true)
        try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
        return d
    }
    func saveArtifact(_ yaml: String) {
        artifactYAML = yaml
        let f = supportDir.appendingPathComponent("subscription.yaml")
        try? yaml.write(to: f, atomically: true, encoding: .utf8)
        try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: f.path)
    }
    func loadArtifact() -> String? {
        if let artifactYAML { return artifactYAML }
        let f = supportDir.appendingPathComponent("subscription.yaml")
        artifactYAML = try? String(contentsOf: f, encoding: .utf8)
        return artifactYAML
    }

    func restore() {
        if let link = keychainGet("sublink"), !link.isEmpty {
            authKind = "sublink"; email = "订阅链接"
            stopUnreadPolling()
            Task { await syncSubLink(link) }
            return
        }
        if let refresh = keychainGet("cognito-refresh"), let mail = keychainGet("email") {
            refreshToken = refresh; email = mail; authKind = "cognito"
            accountId = keychainGet("account-id")
            Task { await refreshCognitoAndSync() }
            return
        }
        if let refresh = keychainGet("web-refresh"), let mail = keychainGet("email") {
            refreshToken = refresh; email = mail; authKind = "web"
            accountId = keychainGet("account-id")
            Task { await refreshWebAndSync() }
        }
    }

    func signOut() {
        stopUnreadPolling()
        if authKind == "web", let refreshToken {
            Task { _ = try? await desktopLoginPost("/desktop-login/revoke", ["refreshToken": refreshToken]) }
        }
        email = nil; authKind = ""; nodes = []; selectedNode = ""
        accessToken = nil; refreshToken = nil; accountId = nil
        totpRequired = false; totpSession = nil; totpUsername = nil
        planName = ""; usageText = ""; usageFraction = nil; remainingText = ""; trafficText = ""; syncState = "未同步"; planState = "—"; expiryText = "—"; maxDevices = 0; usageUpdatedText = "—"; lastSyncText = ""
        for k in ["web-refresh", "cognito-refresh", "email", "account-id", "sublink"] {
            keychainSet(k, nil)
        }
        try? FileManager.default.removeItem(at: supportDir.appendingPathComponent("subscription.yaml"))
        artifactYAML = nil
    }

    // MARK: HTTP helpers
    private func jsonPost(_ url: String, _ body: [String: Any], token: String? = nil) async throws -> [String: Any] {
        var req = URLRequest(url: URL(string: url)!)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.setValue("no-store", forHTTPHeaderField: "Cache-Control")
        if let token { req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization") }
        req.httpBody = try JSONSerialization.data(withJSONObject: body)
        req.timeoutInterval = 25
        let (data, resp) = try await URLSession.shared.data(for: req)
        let status = (resp as? HTTPURLResponse)?.statusCode ?? 0
        let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] ?? [:]
        if status == 503 { throw Err("网页登录暂未开启，请先用订阅链接登录。") }
        if status == 429 { throw Err("操作太频繁，请稍后再试。") }
        if !(200..<300).contains(status) { throw Err("请求失败（\(status)），请稍后重试。") }
        return obj
    }
    private func jsonGet(_ path: String, token: String) async throws -> [String: Any] {
        var req = URLRequest(url: URL(string: apiOrigin + path)!)
        req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        req.setValue("no-store", forHTTPHeaderField: "Cache-Control")
        req.timeoutInterval = 25
        let (data, resp) = try await URLSession.shared.data(for: req)
        let status = (resp as? HTTPURLResponse)?.statusCode ?? 0
        if status == 401 || status == 403 { throw Err("登录已过期，请重新登录。") }
        if !(200..<300).contains(status) { throw Err("同步失败（\(status)）。") }
        return (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] ?? [:]
    }
    struct Err: LocalizedError { var errorDescription: String?; init(_ s: String) { errorDescription = s } }

    private func desktopLoginPost(_ suffix: String, _ body: [String: Any]) async throws -> [String: Any] {
        try await jsonPost(apiOrigin + "/api/write/v1" + suffix, body)
    }

    // MARK: Email/password login (Cognito SRP, Windows parity)
    /// Same flow as Windows AccountSync.LoginAsync: bootstrap
    /// USER_PASSWORD_AUTH (result ignored, SRP decides), then
    /// USER_SRP_AUTH -> PASSWORD_VERIFIER, then either signed
    /// in or a SOFTWARE_TOKEN_MFA (TOTP 验证码) challenge.
    /// Passwords/tokens are never logged or stored plaintext;
    /// only the refresh token goes to Keychain when 记住我.
    func loginWithEmail(email rawEmail: String, password: String,
                        remember: Bool) async {
        let mail = rawEmail.trimmingCharacters(in: .whitespacesAndNewlines)
        guard mail.contains("@"), !password.isEmpty else {
            notice = "请填写邮箱和密码。"; return
        }
        busy = "正在登录…"; notice = nil
        defer { busy = nil }
        do {
            _ = try? await cognitoCall("InitiateAuth", [
                "AuthFlow": "USER_PASSWORD_AUTH",
                "ClientId": SRP.bootstrapClientId,
                "AuthParameters": ["USERNAME": mail, "PASSWORD": password],
            ])
            let (smallA, largeA) = SRP.clientKey()
            let initiate = try await cognitoCall("InitiateAuth", [
                "AuthFlow": "USER_SRP_AUTH",
                "ClientId": SRP.mainClientId,
                "AuthParameters": ["USERNAME": mail,
                                   "SRP_A": largeA.hexString],
            ])
            guard initiate["ChallengeName"] as? String == "PASSWORD_VERIFIER",
                  let parms = initiate["ChallengeParameters"] as? [String: Any],
                  let userId = parms["USER_ID_FOR_SRP"] as? String,
                  let secretBlock = parms["SECRET_BLOCK"] as? String,
                  let serverB = parms["SRP_B"] as? String,
                  let salt = parms["SALT"] as? String else {
                throw cognitoFailure(initiate)
            }
            let fmt = DateFormatter()
            fmt.locale = Locale(identifier: "en_US")
            fmt.timeZone = TimeZone(identifier: "UTC")
            fmt.dateFormat = "EEE MMM d HH:mm:ss 'UTC' yyyy"
            let timestamp = fmt.string(from: Date())
            guard let signature = SRP.signature(
                userId: userId, password: password, smallA: smallA,
                largeA: largeA, serverBHex: serverB, saltHex: salt,
                secretBlockBase64: secretBlock, timestamp: timestamp) else {
                throw Err("服务器返回了无法识别的数据，请稍后重试。")
            }
            let response = try await cognitoCall("RespondToAuthChallenge", [
                "ChallengeName": "PASSWORD_VERIFIER",
                "ClientId": SRP.mainClientId,
                "ChallengeResponses": [
                    "USERNAME": userId,
                    "PASSWORD_CLAIM_SECRET_BLOCK": secretBlock,
                    "PASSWORD_CLAIM_SIGNATURE": signature,
                    "TIMESTAMP": timestamp,
                ],
            ])
            try await cognitoOutcome(response, email: mail, remember: remember)
        } catch {
            notice = (error as? LocalizedError)?.errorDescription
                ?? "登录失败，请核对邮箱和密码后重试。"
        }
    }

    func submitTotp(code rawCode: String) async {
        let code = rawCode.trimmingCharacters(in: .whitespaces)
        guard let session = totpSession, let username = totpUsername else {
            totpRequired = false; return
        }
        guard code.count == 6, code.allSatisfy(\.isNumber) else {
            notice = "请输入 6 位验证码。"; return
        }
        busy = "正在验证…"; notice = nil
        defer { busy = nil }
        do {
            let response = try await cognitoCall("RespondToAuthChallenge", [
                "ChallengeName": "SOFTWARE_TOKEN_MFA",
                "ClientId": SRP.mainClientId,
                "Session": session,
                "ChallengeResponses": ["USERNAME": username,
                                       "SOFTWARE_TOKEN_MFA_CODE": code],
            ])
            try await cognitoOutcome(response, email: username,
                                     remember: totpRemember)
            if totpRequired {
                notice = "动态验证码不正确，请核对后重试。"
            }
        } catch {
            notice = (error as? LocalizedError)?.errorDescription
                ?? "动态验证码不正确或已过期，请重试。"
        }
    }

    private func cognitoOutcome(_ response: [String: Any], email mail: String,
                                remember: Bool) async throws {
        if let auth = response["AuthenticationResult"] as? [String: Any],
           let access = auth["AccessToken"] as? String {
            let refresh = auth["RefreshToken"] as? String
            // Verify account before committing identity (Windows
            // AccountIdAsync): /me must report an active account.
            let me = try await jsonGet("/api/read/v1/me", token: access)
            guard let account = me["account"] as? [String: Any],
                  account["status"] as? String == "active",
                  let acct = account["id"] as? String else {
                throw Err("登录已过期，请重新登录。")
            }
            accessToken = access; refreshToken = refresh
            email = mail; accountId = acct; authKind = "cognito"
            totpRequired = false; totpSession = nil; totpUsername = nil
            keychainSet("sublink", nil); keychainSet("web-refresh", nil)
            if remember, let refresh {
                keychainSet("cognito-refresh", refresh)
                keychainSet("email", mail); keychainSet("account-id", acct)
            } else {
                keychainSet("cognito-refresh", nil)
                keychainSet("email", nil); keychainSet("account-id", nil)
            }
            notice = nil // 同步静默,不弹胶囊(Yi)
            resetUnreadForNewIdentity()
            await syncPortal()
            return
        }
        if response["ChallengeName"] as? String == "SOFTWARE_TOKEN_MFA",
           let session = response["Session"] as? String, !session.isEmpty {
            totpSession = session; totpUsername = mail
            totpRemember = remember; totpRequired = true
            notice = "请输入验证器上的 6 位验证码。"
            return
        }
        throw cognitoFailure(response)
    }

    private func refreshCognitoAndSync() async {
        guard let refreshToken else { return }
        do {
            let response = try await cognitoCall("InitiateAuth", [
                "AuthFlow": "REFRESH_TOKEN_AUTH",
                "ClientId": SRP.mainClientId,
                "AuthParameters": ["REFRESH_TOKEN": refreshToken],
            ], sessionContext: true)
            guard let auth = response["AuthenticationResult"] as? [String: Any],
                  let access = auth["AccessToken"] as? String else {
                throw Err("登录已过期，请重新登录。")
            }
            accessToken = access
            if let newRefresh = auth["RefreshToken"] as? String {
                self.refreshToken = newRefresh
                keychainSet("cognito-refresh", newRefresh)
            }
            resetUnreadForNewIdentity()
            await syncPortal()
        } catch {
            syncState = "登录已过期"
            notice = "登录已过期，请重新登录。"
            email = nil; authKind = ""
            stopUnreadPolling()
        }
    }

    private func cognitoCall(_ action: String, _ body: [String: Any],
                             sessionContext: Bool = false) async throws -> [String: Any] {
        var req = URLRequest(url: URL(string: SRP.cognitoEndpoint)!)
        req.httpMethod = "POST"
        req.setValue("AWSCognitoIdentityProviderService.\(action)",
                     forHTTPHeaderField: "X-Amz-Target")
        req.setValue("application/x-amz-json-1.1",
                     forHTTPHeaderField: "Content-Type")
        req.setValue("no-store", forHTTPHeaderField: "Cache-Control")
        req.httpBody = try JSONSerialization.data(withJSONObject: body)
        req.timeoutInterval = 25
        let data: Data; let resp: URLResponse
        do { (data, resp) = try await URLSession.shared.data(for: req) }
        catch { throw Err("网络连接失败，请检查网络后重试。") }
        let status = (resp as? HTTPURLResponse)?.statusCode ?? 0
        let obj = (try? JSONSerialization.jsonObject(with: data))
            as? [String: Any] ?? [:]
        if !(200..<300).contains(status) {
            throw cognitoFailure(obj, sessionContext: sessionContext)
        }
        return obj
    }

    /// Error wording mirrors Windows LoginFailure.
    private func cognitoFailure(_ root: [String: Any],
                                sessionContext: Bool = false) -> Err {
        let type = root["__type"] as? String ?? ""
        if type.contains("TooManyRequests") || type.contains("LimitExceeded")
            || type.contains("TooManyFailedAttempts") {
            return Err("操作太频繁，请稍后再试。")
        }
        if type.contains("UserNotConfirmed") {
            return Err("邮箱尚未验证，请先在用户中心完成注册验证。")
        }
        if type.contains("CodeMismatch") || type.contains("ExpiredCode") {
            return Err("动态验证码不正确或已过期，请重试。")
        }
        if sessionContext
            && (type.contains("NotAuthorized") || type.contains("UserNotFound")) {
            return Err("登录已过期，请重新登录。")
        }
        if type.contains("NotAuthorized") || type.contains("UserNotFound") {
            return Err("邮箱或密码不正确，请核对后重试。")
        }
        let short = type.split(separator: "#").last.map(String.init) ?? "未知错误"
        return Err("登录失败（\(short)），请稍后重试。")
    }

    // MARK: Web login (PKCE loopback, same contract as Windows)
    func cancelWebLogin() {
        webListener?.cancel()
    }

    func loginWithWeb() async {
        guard !webWaiting else {
            notice = "正在等待网页登录确认，请先在浏览器完成或取消。"
            return
        }
        busy = "等待浏览器确认…"; notice = nil; webWaiting = true
        defer { busy = nil; webWaiting = false; webListener = nil }
        do {
            let state = b64url(Data((0..<32).map { _ in UInt8.random(in: 0...255) }))
            let verifier = b64url(Data((0..<32).map { _ in UInt8.random(in: 0...255) }))
            let challenge = b64url(Data(SHA256.hash(data: Data(verifier.utf8))))
            let listener = try LoopbackListener()
            webListener = listener
            let url = "\(portalWeb)/#portal=desktop-login&state=\(state)&challenge=\(challenge)&port=\(listener.port)"
            guard let target = URL(string: url),
                  NSWorkspace.shared.open(target) else {
                throw Err("无法打开浏览器，请检查默认浏览器后重试。")
            }
            notice = "请在浏览器打开的用户中心确认登录，确认后自动回到这里（5 分钟内有效）。"
            let code = try await listener.waitCallback(expectedState: state)
            let root = try await desktopLoginPost("/desktop-login/redeem",
                ["code": code, "codeVerifier": verifier, "state": state])
            guard let access = root["accessToken"] as? String,
                  let refresh = root["refreshToken"] as? String,
                  let mail = root["email"] as? String, mail.contains("@"),
                  let acct = root["accountId"] as? String else {
                throw Err("服务器返回了无法识别的数据，请稍后重试。")
            }
            accessToken = access; refreshToken = refresh; email = mail
            accountId = acct; authKind = "web"
            keychainSet("web-refresh", refresh); keychainSet("email", mail)
            keychainSet("account-id", acct); keychainSet("sublink", nil)
            keychainSet("cognito-refresh", nil)
            notice = nil // 同步静默,不弹胶囊(Yi)
            resetUnreadForNewIdentity()
            await syncPortal()
        } catch {
            notice = (error as? LocalizedError)?.errorDescription ?? "网页登录失败，请重试。"
        }
    }

    private func refreshWebAndSync() async {
        guard let refreshToken else { return }
        do {
            let root = try await desktopLoginPost("/desktop-login/refresh", ["refreshToken": refreshToken])
            guard let access = root["accessToken"] as? String else { throw Err("登录已过期，请重新登录。") }
            accessToken = access
            if let newRefresh = root["refreshToken"] as? String {
                self.refreshToken = newRefresh; keychainSet("web-refresh", newRefresh)
            }
            resetUnreadForNewIdentity()
            await syncPortal()
        } catch {
            syncState = "登录已过期"
            notice = "登录已过期，请重新登录。"
            email = nil; authKind = ""
            stopUnreadPolling()
        }
    }

    // MARK: Message notifications (unread count)
    // Contract (frozen 2026-12-28): GET
    // /api/read/v1/me/notifications/unread-count
    //   ?platform=macos&appVersion=<current version>
    // -> { "unreadCount": <int> }. Bearer fldt_ (web login)
    // and Cognito access tokens are both accepted.
    // Best-effort only: a failed query keeps this session's
    // last count and never surfaces UI; 401/403 alone clears
    // the dot and stops polling (no 登录过期 popup from here).

    nonisolated static func unreadCountPath(version: String) -> String {
        // Same escaping as Windows Uri.EscapeDataString:
        // only RFC 3986 unreserved characters pass through,
        // so a version containing & or = can never split
        // into extra query parameters (.urlQueryAllowed
        // would leave both unescaped).
        let unreserved = CharacterSet(charactersIn:
            "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
            + "abcdefghijklmnopqrstuvwxyz0123456789-_.~")
        let escaped = version.addingPercentEncoding(
            withAllowedCharacters: unreserved) ?? version
        return "/api/read/v1/me/notifications/unread-count"
            + "?platform=macos&appVersion=\(escaped)"
    }

    /// Parse {unreadCount}; nil on any other shape (missing,
    /// non-integer, negative, bool) so a malformed reply
    /// keeps the last known count instead of faking one.
    nonisolated static func parseUnreadCount(_ obj: [String: Any]) -> Int? {
        guard let value = obj["unreadCount"] as? NSNumber,
              String(cString: value.objCType) != "c" else { return nil }
        let d = value.doubleValue
        // Int32 bound, matching Windows TryGetInt32: a
        // Double(Int.max) bound would admit 9223372036854775808
        // (Int.max rounded up) and Int(d) would trap.
        guard d >= 0, d == d.rounded(), d <= Double(Int32.max)
        else { return nil }
        return Int(d)
    }

    /// New identity committed (login / cold-start restore):
    /// drop the previous identity's count and query at once,
    /// then every 5 minutes.
    private func resetUnreadForNewIdentity() {
        unreadCount = nil
        unreadAuthDeadToken = nil
        startUnreadPolling()
    }

    private func stopUnreadPolling() {
        unreadPollTask?.cancel()
        unreadPollTask = nil
        unreadCount = nil
        unreadAuthDeadToken = nil
    }

    private func startUnreadPolling() {
        unreadPollTask?.cancel()
        unreadPollTask = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                guard let self else { return }
                await self.refreshUnreadCount()
                // Truly expired credential: stop polling
                // instead of re-presenting the dead token.
                if self.unreadAuthDeadToken != nil,
                   self.unreadAuthDeadToken == self.accessToken {
                    return
                }
                try? await Task.sleep(
                    nanoseconds: 5 * 60 * 1_000_000_000)
            }
        }
    }

    /// One unread query. Never throws, never shows UI.
    /// Not signed in / subscription-link: no query, dot dark.
    /// Transient failure (network, 5xx, malformed body,
    /// backend not deployed yet): last count stands.
    /// 401/403 (jsonGet's 登录已过期): swallowed here alone —
    /// dot off, polling stops, no popup.
    func refreshUnreadCount() async {
        guard authKind != "sublink", let token = accessToken,
              !token.isEmpty else {
            unreadCount = nil
            return
        }
        if unreadAuthDeadToken == token { return }
        do {
            let obj = try await jsonGet(
                Self.unreadCountPath(version: AppVersion.current),
                token: token)
            // Identity may have switched while in flight:
            // only the standing token's count may land.
            guard accessToken == token, authKind != "sublink"
            else { return }
            if let count = Self.parseUnreadCount(obj) {
                unreadCount = count
            }
            // Malformed body: keep the last count.
        } catch let e as Err
            where e.errorDescription == "登录已过期，请重新登录。" {
            guard accessToken == token else { return }
            unreadCount = nil
            unreadAuthDeadToken = token
        } catch {
            // Transient: last count stands, next tick retries.
        }
    }

    /// Offline unread checks (rides --updater-selftest, the
    /// CI-run entry): parsing accepts only a non-negative
    /// integer count; the path carries platform + version.
    nonisolated static func unreadSelfTest() -> Bool {
        parseUnreadCount(["unreadCount": 3]) == 3
            && parseUnreadCount(["unreadCount": 0]) == 0
            && parseUnreadCount(["unreadCount": -1]) == nil
            && parseUnreadCount(["unreadCount": 1.5]) == nil
            && parseUnreadCount(["unreadCount": "3"]) == nil
            && parseUnreadCount(["unreadCount": true]) == nil
            && parseUnreadCount([:]) == nil
            && parseUnreadCount(["unreadCount": 2_147_483_647])
                == 2_147_483_647
            && parseUnreadCount(["unreadCount": 2_147_483_648])
                == nil
            && parseUnreadCount(
                ["unreadCount": 9_223_372_036_854_775_808.0])
                == nil
            && unreadCountPath(version: "0.2.11")
                == "/api/read/v1/me/notifications/unread-count"
                    + "?platform=macos&appVersion=0.2.11"
            && unreadCountPath(version: "0.2.11 beta")
                .hasSuffix("appVersion=0.2.11%20beta")
            && unreadCountPath(version: "0.2.11&x=1")
                .hasSuffix("appVersion=0.2.11%26x%3D1")
            && unreadCountPath(version: "0.2.11+build/1")
                .hasSuffix("appVersion=0.2.11%2Bbuild%2F1")
    }

    // MARK: Portal sync (entitlements/usage/subscription -> nodes)
    func syncPortal() async {
        guard let token = accessToken else { return }
        syncState = "同步中…"
        do {
            let ent = try await jsonGet("/api/read/v1/me/entitlements", token: token)
            let usage = try? await jsonGet("/api/read/v1/me/usage", token: token)
            applyEntitlements(ent, usage: usage)
            let requests = try await jsonGet("/api/read/v1/me/subscription/requests", token: token)
            var subURL = findSubscriptionURL(requests)
            if subURL == nil, let planId = findPlanId(ent) {
                let gen = try await jsonPost(apiOrigin + "/api/write/v1/me/subscription/generate",
                                             ["planId": planId], token: token)
                subURL = gen["subscriptionUrl"] as? String
            }
            guard let subURL else { syncState = "已同步（暂无订阅）"; markSynced(); return }
            let yaml = try await downloadArtifact(subURL)
            applyArtifact(yaml)
            syncState = "已同步"; markSynced()
        } catch {
            syncState = "同步失败"
            notice = (error as? LocalizedError)?.errorDescription ?? "同步失败，请重试。"
        }
    }

    private func markSynced() {
        let f = DateFormatter(); f.dateFormat = "yyyy-MM-dd HH:mm"
        lastSyncText = f.string(from: Date())
    }
    /// Windows AccountSync.ApplySubscription port: real field names
    /// entitlements[].{plan,planLabel,trafficLimitBytes,validFrom,
    /// validUntil,maxDevices,status,id} + usage[].{entitlementId,
    /// totalBytes,lastObservedAt}. (Mac previously guessed
    /// planName/usedBytes, which never matched -> empty account.)
    private func applyEntitlements(_ obj: [String: Any], usage: [String: Any]?) {
        func str(_ d: [String: Any], _ k: String) -> String? { d[k] as? String }
        func long(_ d: [String: Any], _ k: String) -> Double? {
            if let v = d[k] as? Double { return v }
            if let v = d[k] as? Int { return Double(v) }
            if let v = d[k] as? NSNumber { return v.doubleValue }
            return nil
        }
        func date(_ v: String?) -> Date? {
            guard let v else { return nil }
            let iso = ISO8601DateFormatter()
            iso.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
            if let d = iso.date(from: v) { return d }
            iso.formatOptions = [.withInternetDateTime]
            return iso.date(from: v)
        }
        let rows = (obj["entitlements"] as? [[String: Any]]) ?? []
        if rows.isEmpty {
            planName = "暂无套餐"; planState = "—"
            usageText = ""; remainingText = ""; trafficText = ""; usageFraction = nil
            return
        }
        let now = Date()
        func until(_ r: [String: Any]) -> Date { date(str(r, "validUntil")) ?? .distantPast }
        let current = rows.filter { r in
            let from = date(str(r, "validFrom"))
            return str(r, "status") == "active"
                && (from == nil || now >= from!) && now < until(r)
        }.sorted { until($0) > until($1) }.first
        let row = current ?? rows.sorted { until($0) > until($1) }.first!
        let planId = str(row, "plan")
        let label = str(row, "planLabel")
        planName = (label != nil && label != planId) ? label! : Self.planLabel(planId)
        let limit = long(row, "trafficLimitBytes")
        let unlimited = limit == 0
        var used: Double? = nil
        var usageUpdated: Date? = nil
        if let usageRows = usage?["usage"] as? [[String: Any]] {
            for u in usageRows where str(u, "entitlementId") == str(row, "id") {
                used = long(u, "totalBytes")
                usageUpdated = date(str(u, "lastObservedAt"))
            }
        }
        if let limit, limit > 0, !unlimited {
            let u = used ?? 0
            usageText = "\(fmtBytes(u)) / \(fmtBytes(limit))"
            remainingText = fmtBytes(max(0, limit - u))
            trafficText = "\(fmtBytes(max(0, limit - u))) / \(fmtBytes(limit))"
            usageFraction = min(1, max(0, (limit - u) / limit))
        } else {
            usageText = ""; remainingText = unlimited ? "不限流量" : ""
            trafficText = ""; usageFraction = nil
        }
        let untilDate = date(str(row, "validUntil"))
        let fromDate = date(str(row, "validFrom"))
        let df = DateFormatter(); df.dateFormat = "yyyy-MM-dd"
        expiryText = untilDate.map { df.string(from: $0) } ?? "—"
        maxDevices = Int(long(row, "maxDevices") ?? 0)
        usageUpdatedText = usageUpdated.map { df.string(from: $0) } ?? "—"
        planState = (planId == nil || str(row, "status") == nil) ? "待确认"
            : (untilDate != nil && now >= untilDate!) ? "已到期"
            : (fromDate != nil && now < fromDate!) ? "未生效"
            : str(row, "status") != "active" ? "已停用"
            : (!unlimited && (limit ?? 0) > 0 && used != nil && used! >= limit!) ? "流量已用完"
            : "生效中"
    }
    private static func planLabel(_ planId: String?) -> String {
        switch planId {
        case "yearly": return "年度套餐"
        case "monthly_basic": return "基础月付"
        case "monthly_plus": return "标准月付"
        case "trial": return "7 天订阅"
        case "monthly": return "月付套餐"
        default: return "订阅套餐"
        }
    }
    private func findPlanId(_ obj: [String: Any]) -> String? {
        let rows = (obj["entitlements"] as? [[String: Any]]) ?? []
        for r in rows {
            if let v = r["plan"] as? String { return v }
            if let v = r["planId"] as? String { return v }
        }
        return nil
    }
    private func findSubscriptionURL(_ obj: Any) -> String? {
        if let dict = obj as? [String: Any] {
            if let u = dict["subscriptionUrl"] as? String, u.hasPrefix("https://") { return u }
            for v in dict.values { if let u = findSubscriptionURL(v) { return u } }
        }
        if let arr = obj as? [Any] {
            for v in arr { if let u = findSubscriptionURL(v) { return u } }
        }
        return nil
    }

    // MARK: Subscription link login
    func loginWithSubLink(_ link: String) async {
        let trimmed = link.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.hasPrefix("https://") else { notice = "请输入 https 订阅链接。"; return }
        busy = "正在验证订阅链接…"; notice = nil
        defer { busy = nil }
        keychainSet("sublink", trimmed)
        authKind = "sublink"; email = "订阅链接"
        stopUnreadPolling()
        await syncSubLink(trimmed)
        if nodes.isEmpty { notice = "订阅链接里没有可用节点，请核对链接。" }
        else { notice = "订阅链接登录成功，已同步 \(nodes.count) 个节点。" }
    }
    func syncSubLink(_ link: String) async {
        syncState = "同步中…"
        do {
            let yaml = try await downloadArtifact(link)
            applyArtifact(yaml)
            syncState = "已同步"; markSynced()
        } catch {
            syncState = "同步失败"
            notice = (error as? LocalizedError)?.errorDescription ?? "订阅同步失败。"
        }
    }

    private func downloadArtifact(_ urlString: String) async throws -> String {
        var req = URLRequest(url: URL(string: urlString)!)
        req.setValue("ClashMeta", forHTTPHeaderField: "User-Agent")
        req.timeoutInterval = 30
        let (data, resp) = try await URLSession.shared.data(for: req)
        let status = (resp as? HTTPURLResponse)?.statusCode ?? 0
        guard (200..<300).contains(status), data.count < 4_000_000,
              var text = String(data: data, encoding: .utf8) else {
            throw Err("订阅下载失败（\(status)），链接可能已失效。")
        }
        if !text.contains("proxies:") {
            // base64-wrapped artifact
            let cleaned = text.filter { !$0.isWhitespace }
            if let decoded = Data(base64Encoded: cleaned),
               let s = String(data: decoded, encoding: .utf8) { text = s }
        }
        return text
    }

    func applyArtifact(_ yaml: String) {
        saveArtifact(yaml)
        nodes = Self.parseNodes(yaml)
        if !nodes.contains(where: { $0.name == selectedNode }) {
            selectedNode = nodes.first(where: { !$0.info })?.name ?? ""
        }
    }

    static func parseNodes(_ yaml: String) -> [NodeItem] {
        var result: [NodeItem] = []
        var inProxies = false
        var current: [String: String]? = nil
        func flush() {
            guard let f = current, let name = f["name"], !name.isEmpty,
                  let type = f["type"], !type.isEmpty else { current = nil; return }
            let info = name.contains("剩余") || name.contains("到期") || name.contains("过期")
                || name.lowercased().contains("expire") || name.lowercased().contains("traffic")
            result.append(NodeItem(id: name + "|" + type, name: name,
                                   protocolName: type.uppercased(),
                                   host: f["server"] ?? "", port: Int(f["port"] ?? "") ?? 0,
                                   info: info))
            current = nil
        }
        for raw in yaml.split(separator: "\n", omittingEmptySubsequences: false) {
            let line = String(raw)
            let trimmed = line.trimmingCharacters(in: .whitespaces)
            if trimmed.isEmpty || trimmed.hasPrefix("#") { continue }
            let indent = line.count - line.drop(while: { $0 == " " }).count
            if indent == 0 {
                if trimmed.hasPrefix("proxies:") { inProxies = true; continue }
                if inProxies { flush(); inProxies = false }
                continue
            }
            guard inProxies else { continue }
            if trimmed.hasPrefix("- ") || trimmed == "-" {
                flush()
                if result.count >= 512 { break }
                current = [:]
                let rest = String(trimmed.dropFirst(1)).trimmingCharacters(in: .whitespaces)
                if rest.hasPrefix("{"), rest.hasSuffix("}") {
                    for pair in rest.dropFirst().dropLast().split(separator: ",") {
                        let kv = pair.split(separator: ":", maxSplits: 1)
                        if kv.count == 2 {
                            current?[kv[0].trimmingCharacters(in: .whitespaces)] =
                                unquote(String(kv[1]))
                        }
                    }
                } else if let c = rest.firstIndex(of: ":") {
                    current?[String(rest[..<c]).trimmingCharacters(in: .whitespaces)] =
                        unquote(String(rest[rest.index(after: c)...]))
                }
                continue
            }
            if let c = trimmed.firstIndex(of: ":") {
                let key = String(trimmed[..<c]).trimmingCharacters(in: .whitespaces)
                if ["name", "type", "server", "port"].contains(key), current?[key] == nil {
                    current?[key] = unquote(String(trimmed[trimmed.index(after: c)...]))
                }
            }
        }
        flush()
        var seen = Set<String>()
        return result.filter { seen.insert($0.id).inserted }
    }
    private static func unquote(_ s: String) -> String {
        var v = s.trimmingCharacters(in: .whitespaces)
        if (v.hasPrefix("\"") && v.hasSuffix("\"")) || (v.hasPrefix("'") && v.hasSuffix("'")) {
            v = String(v.dropFirst().dropLast())
        }
        return v
    }

    func fmtBytes(_ v: Double) -> String {
        let units = ["B", "KB", "MB", "GB", "TB"]
        var x = v; var i = 0
        while x >= 1024 && i < units.count - 1 { x /= 1024; i += 1 }
        return String(format: i == 0 ? "%.0f %@" : "%.1f %@", x, units[i])
    }
    private func b64url(_ data: Data) -> String {
        data.base64EncodedString().replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }
}

// MARK: Loopback callback listener (POSIX socket, single use)
final class LoopbackListener {
    private var fd: Int32 = -1
    var port: Int = 0
    private(set) var cancelled = false
    /// Unblock a pending accept() (Windows CancelWebLogin parity).
    func cancel() {
        cancelled = true
        // Wake the blocked accept() with a self-connect; closing
        // a listening fd from another thread does not reliably
        // unblock accept() on macOS.
        let probe = socket(AF_INET, SOCK_STREAM, 0)
        if probe >= 0 {
            var addr = sockaddr_in()
            addr.sin_family = sa_family_t(AF_INET)
            addr.sin_port = UInt16(port).bigEndian
            addr.sin_addr.s_addr = inet_addr("127.0.0.1")
            _ = withUnsafePointer(to: &addr) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    connect(probe, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
                }
            }
            close(probe)
        }
    }
    init() throws {
        fd = socket(AF_INET, SOCK_STREAM, 0)
        guard fd >= 0 else { throw AppState.Err("本机登录回调监听失败，请重试。") }
        var addr = sockaddr_in()
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = 0
        addr.sin_addr.s_addr = inet_addr("127.0.0.1")
        let ok = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard ok == 0, listen(fd, 4) == 0 else {
            close(fd); throw AppState.Err("本机登录回调监听失败，请重试。")
        }
        var bound = sockaddr_in(); var len = socklen_t(MemoryLayout<sockaddr_in>.size)
        withUnsafeMutablePointer(to: &bound) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { getsockname(fd, $0, &len) }
        }
        port = Int(UInt16(bigEndian: bound.sin_port))
    }
    func waitCallback(expectedState: String) async throws -> String {
        let fd = self.fd
        return try await Task.detached(priority: .userInitiated) {
            defer { close(fd) }
            var tv = timeval(tv_sec: 300, tv_usec: 0)
            setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
            var stray = 0
            while true {
                let client = accept(fd, nil, nil)
                if client < 0 {
                    if self.cancelled { throw AppState.Err("已取消网页登录。") }
                    throw AppState.Err("网页登录等待超时（5 分钟），请重新点“通过 FlinkVPN 登录”。")
                }
                if self.cancelled {
                    close(client)
                    throw AppState.Err("已取消网页登录。")
                }
                var buf = [UInt8](repeating: 0, count: 8192)
                let n = recv(client, &buf, buf.count, 0)
                let text = n > 0 ? String(bytes: buf[0..<n], encoding: .utf8) ?? "" : ""
                let firstLine = text.split(separator: "\r\n").first.map(String.init) ?? ""
                let parts = firstLine.split(separator: " ")
                let target = parts.count > 1 ? String(parts[1]) : ""
                func respond(_ status: String, _ body: String) {
                    let resp = "HTTP/1.1 \(status)\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: \(body.utf8.count)\r\nConnection: close\r\n\r\n\(body)"
                    _ = resp.withCString { send(client, $0, strlen($0), 0) }
                    close(client)
                }
                guard target.hasPrefix("/callback") else {
                    stray += 1
                    respond("404 Not Found", "<html><body>Not found</body></html>")
                    if stray > 8 { throw AppState.Err("网页登录回调异常，请重新登录。") }
                    continue
                }
                let query = target.split(separator: "?", maxSplits: 1).last.map(String.init) ?? ""
                var params: [String: String] = [:]
                for pair in query.split(separator: "&") {
                    let kv = pair.split(separator: "=", maxSplits: 1)
                    if kv.count == 2 {
                        params[String(kv[0])] = String(kv[1]).removingPercentEncoding ?? String(kv[1])
                    }
                }
                guard params["state"] == expectedState, let code = params["code"],
                      !code.isEmpty, code.count <= 512 else {
                    respond("400 Bad Request", "<html><body>登录校验失败，请回到 FlinkVPN 重试。</body></html>")
                    throw AppState.Err("网页登录回调校验失败，请重新登录。")
                }
                respond("200 OK", "<html><body style=\"font-family:sans-serif;text-align:center;padding-top:80px\"><h2>登录成功</h2><p>可以关闭此页面，回到 FlinkVPN。</p></body></html>")
                return code
            }
        }.value
    }
}

/// Loopback callback self-test (--weblogin-selftest): correct
/// state returns the code, wrong state is rejected, cancel
/// unblocks the wait, and a default https handler exists.
/// No browser is opened and no production call is made.
enum WebLoginSelfTest {
    static func run() async -> Bool {
        func hit(_ port: Int, _ path: String) {
            Task.detached {
                try? await Task.sleep(nanoseconds: 200_000_000)
                _ = try? await URLSession.shared.data(
                    from: URL(string: "http://127.0.0.1:\(port)\(path)")!)
            }
        }
        do {
            let l1 = try LoopbackListener()
            hit(l1.port, "/callback?code=selftest-code&state=st1")
            let code = try await l1.waitCallback(expectedState: "st1")
            guard code == "selftest-code" else { return false }
            let l2 = try LoopbackListener()
            hit(l2.port, "/callback?code=x&state=wrong")
            do {
                _ = try await l2.waitCallback(expectedState: "st2")
                return false
            } catch { /* rejected as expected */ }
            let l3 = try LoopbackListener()
            Task.detached {
                try? await Task.sleep(nanoseconds: 200_000_000)
                l3.cancel()
            }
            do {
                _ = try await l3.waitCallback(expectedState: "st3")
                return false
            } catch let e as AppState.Err {
                guard e.errorDescription == "已取消网页登录。" else { return false }
            }
            guard NSWorkspace.shared.urlForApplication(
                toOpen: URL(string: "https://web.flinkvpn.com/")!) != nil
            else { return false }
            return true
        } catch { return false }
    }
}
