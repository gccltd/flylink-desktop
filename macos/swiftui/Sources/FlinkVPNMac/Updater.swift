import Foundation
import AppKit
import CryptoKit

/// App version, single source of truth: the bundle's
/// CFBundleShortVersionString (written by ci/build-app.sh from the
/// release tag). Never hardcode a version string in the UI or in
/// User-Agent headers: every release used to need hand-editing
/// five literals, and any miss makes the app misreport its own
/// version and the update check compare against a stale number.
enum AppVersion {
    static var current: String {
        (Bundle.main.infoDictionary?["CFBundleShortVersionString"]
            as? String) ?? "0.0.0"
    }

    /// Numeric dotted-version compare ("v0.2.10" > "0.2.9").
    /// Missing components count as 0; non-numeric suffixes ignored.
    static func compare(_ a: String, _ b: String) -> ComparisonResult {
        func parts(_ s: String) -> [Int] {
            var t = s.trimmingCharacters(in: .whitespaces)
            if t.hasPrefix("v") || t.hasPrefix("V") { t.removeFirst() }
            return t.split(separator: ".").map {
                Int($0.prefix(while: { $0.isNumber })) ?? 0
            }
        }
        let pa = parts(a), pb = parts(b)
        for i in 0..<max(pa.count, pb.count) {
            let x = i < pa.count ? pa[i] : 0
            let y = i < pb.count ? pb[i] : 0
            if x != y { return x < y ? .orderedAscending : .orderedDescending }
        }
        return .orderedSame
    }

    /// Strict dotted-numeric version ("0.2.4"); anything else from
    /// the release tag (suffixes, path tricks) is rejected before
    /// it is interpolated into asset names or cache paths.
    static func isValidVersion(_ v: String) -> Bool {
        !v.isEmpty && v.split(separator: ".", omittingEmptySubsequences: false)
            .allSatisfy { !$0.isEmpty && $0.allSatisfy(\.isNumber) }
    }

    /// "v0.2.4" -> "0.2.4" (asset names carry no v prefix).
    static func bare(_ tag: String) -> String {
        var t = tag.trimmingCharacters(in: .whitespaces)
        if t.hasPrefix("v") || t.hasPrefix("V") { t.removeFirst() }
        return t
    }
}

/// In-app update chain (Yi 2026-12-25: "检查更新发现新版本无法完成
/// 后续的安装" -- the old checkUpdate only relabelled the button).
/// Full path: check the official-site manifest first
/// (https://flinkvpn.com/version.json; direct api.github.com
/// access is unreliable for many users) with GitHub latest
/// release as fallback -> semantic compare ->
/// download FlinkVPN-mac-<ver>.zip + .sha256 from the release
/// assets (browser_download_url, never a guessed URL) with real
/// byte progress -> CryptoKit SHA-256 verify against the checksum
/// file -> ditto unzip into ~/Library/Caches/FlinkVPN/ -> verify
/// bundle id / version / executable -> strip quarantine (ad-hoc
/// signed, not notarized) -> detached helper script swaps the app
/// bundle after this process exits, rolls back on failure, and
/// relaunches. Every failure stops with a plain-language reason,
/// a retry, and a manual-download fallback; no fake progress.
@MainActor
final class AppUpdater: ObservableObject {
    static let shared = AppUpdater()

    enum Phase {
        case idle
        case checking
        case upToDate
        case available(version: String)
        case downloading(version: String, percent: Int)
        case verifying(version: String)
        case ready(version: String)
        case installing(version: String)
        case failed(zh: String, en: String, retryDownload: Bool,
                    retryInstall: Bool = false)
    }
    @Published private(set) var phase: Phase = .idle

    private struct Release {
        var version: String          // bare, e.g. "0.2.4"
        var zipURL: URL
        var zipName: String
        var zipSize: Int64
        // Website manifest carries the zip sha256 directly;
        // GitHub path fetches the .sha256 asset instead. Either
        // way the downloaded zip must match before unpacking.
        var zipSha256: String?
        var shaURL: URL?
    }
    private var release: Release?
    private var preparedApp: URL?    // verified new .app in cache
    private var busy = false

    private var cacheRoot: URL {
        let base = FileManager.default.urls(
            for: .cachesDirectory, in: .userDomainMask)[0]
        return base.appendingPathComponent("FlinkVPN", isDirectory: true)
    }

    // MARK: - Check

    private var autoCheckStarted = false

    /// Auto-check: on launch, then every 6 hours (v0.2.7).
    /// Opening Settings also checks once (checkOnSettingsOpen).
    /// Auto checks never disturb an update already found,
    /// downloading, verified or installing.
    func startAutoCheck() {
        guard !autoCheckStarted else { return }
        autoCheckStarted = true
        Task { @MainActor in
            while true {
                check(auto: true)
                try? await Task.sleep(
                    nanoseconds: 6 * 60 * 60 * 1_000_000_000)
            }
        }
    }

    func checkOnSettingsOpen() { check(auto: true) }

    func check(auto: Bool = false) {
        guard !busy else { return }
        if auto {
            switch phase {
            case .available, .downloading, .verifying, .ready,
                 .installing:
                return
            case .failed(_, _, let retryDownload, let retryInstall)
                    where retryDownload || retryInstall:
                return  // keep the download/install retry state
            case .idle, .checking, .upToDate, .failed:
                break
            }
        }
        busy = true
        phase = .checking
        Task {
            defer { busy = false }
            do {
                let latest = try await fetchLatest()
                // Compare versions before demanding Mac assets: in
                // the release window the Windows build can land
                // first, and an already-current Mac must read as
                // up to date, not as a failed check.
                guard AppVersion.compare(latest.version,
                                         AppVersion.current)
                        == .orderedDescending else {
                    release = nil
                    phase = .upToDate
                    return
                }
                guard let rel = latest.release else {
                    throw UpdateError(
                        zh: "新版本 v\(latest.version) 还没有准备好 Mac 安装包，请稍后再试，或到官网手动下载。",
                        en: "Version v\(latest.version) has no Mac package yet. Try later, or download manually from the website.")
                }
                release = rel
                phase = .available(version: rel.version)
            } catch let e as UpdateError {
                phase = .failed(zh: e.zh, en: e.en, retryDownload: false)
            } catch {
                phase = .failed(
                    zh: "检查更新失败，请检查网络后重试。",
                    en: "Update check failed. Check your connection and retry.",
                    retryDownload: false)
            }
        }
    }

    private struct Latest {
        var version: String
        var release: Release?   // nil until Mac assets are present
    }

    /// Website manifest first, GitHub second, 10s each; the
    /// first source that answers decides. Both failing throws
    /// with both reasons, so the UI shows 检查失败，点击重试
    /// -- never "already the latest".
    private func fetchLatest() async throws -> Latest {
        do {
            let data = try await fetchMetadata(
                "https://flinkvpn.com/version.json")
            return try Self.parseWebsiteManifest(
                data, currentVersion: AppVersion.current)
        } catch let websiteError as UpdateError {
            do {
                let data = try await fetchMetadata(
                    "https://api.github.com/repos/gccltd/flylink-desktop/releases/latest")
                return try Self.parseGitHubRelease(
                    data, currentVersion: AppVersion.current)
            } catch let githubError as UpdateError {
                throw UpdateError(
                    zh: "检查失败，点击重试。官网：\(websiteError.zh) GitHub：\(githubError.zh)",
                    en: "Check failed, tap to retry. Website: \(websiteError.en) GitHub: \(githubError.en)")
            }
        }
    }

    private func fetchMetadata(_ urlString: String) async throws -> Data {
        var req = URLRequest(url: URL(string: urlString)!)
        req.setValue("FlinkVPN/\(AppVersion.current)",
                     forHTTPHeaderField: "User-Agent")
        req.setValue("application/json", forHTTPHeaderField: "Accept")
        req.timeoutInterval = 10
        let data: Data, resp: URLResponse
        do {
            (data, resp) = try await URLSession.shared.data(for: req)
        } catch {
            throw UpdateError(
                zh: "无法连接或连接超时。",
                en: "Could not connect, or the connection timed out.")
        }
        guard (resp as? HTTPURLResponse)?.statusCode == 200 else {
            let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
            throw UpdateError(
                zh: "服务器返回 \(code)。",
                en: "The server returned \(code).")
        }
        return data
    }

    /// Parse the official-site manifest (schemaVersion 1).
    /// Throws on any schema/asset problem so the caller falls
    /// back to GitHub; a newer version without a usable Mac
    /// asset is a failure, not "up to date" (an equal/older
    /// version is up to date regardless of assets).
    private static func parseWebsiteManifest(_ data: Data,
                                     currentVersion: String)
        throws -> Latest {
        let bad = UpdateError(
            zh: "版本信息格式不对。",
            en: "The version info was not in the expected format.")
        guard let obj = (try? JSONSerialization.jsonObject(with: data))
                as? [String: Any],
              (obj["schemaVersion"] as? NSNumber)?.intValue == 1,
              obj["product"] as? String == "flinkvpn-desktop",
              let rawVersion = obj["version"] as? String else {
            throw bad
        }
        let version = AppVersion.bare(rawVersion)
        guard AppVersion.isValidVersion(version) else { throw bad }
        guard AppVersion.compare(version, currentVersion)
                == .orderedDescending else {
            return Latest(version: version, release: nil)
        }
        guard let assets = obj["assets"] as? [String: Any],
              let mac = assets["macZip"] as? [String: Any],
              let name = mac["name"] as? String,
              name == "FlinkVPN-mac-\(version).zip",
              let urlStr = mac["url"] as? String,
              let url = URL(string: urlStr),
              isAllowedDownloadURL(url) else {
            throw UpdateError(
                zh: "新版本 v\(version) 还没有准备好 Mac 安装包。",
                en: "Version v\(version) has no Mac package yet.")
        }
        let sha = (mac["sha256"] as? String)?.lowercased()
        let shaURL = (mac["sha256Url"] as? String)
            .flatMap { URL(string: $0) }
            .flatMap { isAllowedDownloadURL($0) ? $0 : nil }
        guard (sha.map(isSha256) ?? false) || shaURL != nil else {
            throw UpdateError(
                zh: "新版本的校验信息不完整，为安全起见已停止。",
                en: "The new version's checksum info is incomplete, so it was stopped for safety.")
        }
        return Latest(version: version,
                      release: Release(
                        version: version, zipURL: url,
                        zipName: name,
                        zipSize: (mac["size"] as? NSNumber)?
                            .int64Value ?? 0,
                        zipSha256: sha.flatMap {
                            isSha256($0) ? $0 : nil },
                        shaURL: shaURL))
    }

    private static func isSha256(_ value: String) -> Bool {
        value.count == 64 && value.allSatisfy { $0.isHexDigit }
    }

    /// Parse a GitHub latest-release response (the fallback
    /// source). Compare versions before demanding Mac assets:
    /// in the release window the Windows build can land first,
    /// and an already-current Mac must read as up to date, not
    /// as a failed check.
    private static func parseGitHubRelease(_ data: Data,
                                   currentVersion: String)
        throws -> Latest {
        guard let obj = (try? JSONSerialization.jsonObject(with: data))
                as? [String: Any],
              let tag = obj["tag_name"] as? String else {
            throw UpdateError(
                zh: "服务器没有返回版本信息。",
                en: "No version info from the server.")
        }
        let version = AppVersion.bare(tag)
        guard AppVersion.isValidVersion(version) else {
            throw UpdateError(
                zh: "服务器返回的版本号不合规。",
                en: "The server returned an invalid version number.")
        }
        let zipName = "FlinkVPN-mac-\(version).zip"
        let shaName = "FlinkVPN-mac-\(version).sha256"
        var zip: (URL, Int64)?, sha: URL?
        for asset in (obj["assets"] as? [[String: Any]]) ?? [] {
            guard let name = asset["name"] as? String,
                  let urlStr = asset["browser_download_url"] as? String,
                  let url = URL(string: urlStr) else { continue }
            if name == zipName {
                zip = (url, (asset["size"] as? NSNumber)?.int64Value ?? 0)
            } else if name == shaName {
                sha = url
            }
        }
        guard let zip, let sha else {
            return Latest(version: version, release: nil)
        }
        // Asset URLs come from the API response; only ever
        // download from GitHub or the official site over https.
        guard isAllowedDownloadURL(zip.0),
              isAllowedDownloadURL(sha) else {
            throw UpdateError(
                zh: "下载地址不合规，为安全起见已停止。",
                en: "The download address is not trusted, so it was stopped for safety.")
        }
        return Latest(version: version,
                      release: Release(version: version, zipURL: zip.0,
                                       zipName: zipName, zipSize: zip.1,
                                       zipSha256: nil, shaURL: sha))
    }

    static func isAllowedDownloadURL(_ url: URL) -> Bool {
        guard url.scheme == "https", let host = url.host?.lowercased()
        else { return false }
        return host == "github.com"
            || host.hasSuffix(".githubusercontent.com")
            || host == "flinkvpn.com"
            || host.hasSuffix(".flinkvpn.com")
    }

    // MARK: - Download + verify + unpack

    func downloadAndPrepare() {
        guard !busy, let rel = release else { return }
        // Fail fast before downloading ~45 MB if we cannot swap the
        // bundle in place (e.g. /Applications without permission).
        if let problem = installLocationProblem() {
            phase = .failed(zh: problem.0, en: problem.1,
                            retryDownload: true)
            return
        }
        busy = true
        phase = .downloading(version: rel.version, percent: 0)
        Task {
            defer { busy = false }
            do {
                let app = try await prepare(rel)
                preparedApp = app
                phase = .ready(version: rel.version)
            } catch let e as UpdateError {
                phase = .failed(zh: e.zh, en: e.en, retryDownload: true)
            } catch {
                phase = .failed(
                    zh: "下载更新失败，请检查网络后重试。",
                    en: "Download failed. Check your connection and retry.",
                    retryDownload: true)
            }
        }
    }

    private func prepare(_ rel: Release) async throws -> URL {
        let fm = FileManager.default
        let dir = cacheRoot.appendingPathComponent(
            "update-\(rel.version)", isDirectory: true)
        try? fm.removeItem(at: dir)
        try fm.createDirectory(at: dir, withIntermediateDirectories: true)

        // Expected zip sha256: directly from the website
        // manifest when present, else the .sha256 checksum
        // asset ("<sha256>  <file name>" lines; we need the
        // zip line). No expected digest = no install.
        let expected: String
        if let direct = rel.zipSha256 {
            expected = direct
        } else if let shaURL = rel.shaURL {
            var shaReq = URLRequest(url: shaURL)
            shaReq.setValue("FlinkVPN/\(AppVersion.current)",
                            forHTTPHeaderField: "User-Agent")
            shaReq.timeoutInterval = 30
            let (shaData, shaResp) = try await URLSession.shared
                .data(for: shaReq)
            guard (shaResp as? HTTPURLResponse)?.statusCode == 200,
                  let shaText = String(data: shaData, encoding: .utf8),
                  let parsed = Self.parseChecksum(shaText,
                                                  fileName: rel.zipName)
            else {
                throw UpdateError(
                    zh: "拿不到新版本的校验文件，为安全起见已停止安装，请重试。",
                    en: "Could not get the checksum file, so installation was stopped for safety. Please retry.")
            }
            expected = parsed
        } else {
            throw UpdateError(
                zh: "拿不到新版本的校验信息，为安全起见已停止安装，请重试。",
                en: "Could not get the checksum info, so installation was stopped for safety. Please retry.")
        }

        // Zip download with real byte progress.
        let zipDest = dir.appendingPathComponent(rel.zipName)
        try await download(rel.zipURL, to: zipDest,
                           expectedSize: rel.zipSize,
                           version: rel.version)

        phase = .verifying(version: rel.version)
        let actual = try Self.sha256Hex(ofFile: zipDest)
        guard actual == expected else {
            throw UpdateError(
                zh: "下载的安装包校验不通过（可能下载损坏），已停止安装，请重试。",
                en: "The downloaded package failed verification (possibly corrupted). Installation stopped; please retry.")
        }

        // Unpack. ditto preserves the bundle exactly as packaged
        // (zip top level is FlinkVPN.app/).
        let extractDir = dir.appendingPathComponent(
            "extracted", isDirectory: true)
        try fm.createDirectory(at: extractDir,
                               withIntermediateDirectories: true)
        let ditto = await Self.runProcess(
            "/usr/bin/ditto",
            ["-x", "-k", zipDest.path, extractDir.path])
        guard ditto == 0 else {
            throw UpdateError(
                zh: "安装包解压失败，已停止安装，请重试。",
                en: "Could not unpack the update package. Installation stopped; please retry.")
        }
        let newApp = extractDir.appendingPathComponent("FlinkVPN.app")
        try Self.verifyBundle(newApp, version: rel.version)

        // Ad-hoc signed, not notarized: a quarantined bundle would
        // be blocked by Gatekeeper on relaunch. URLSession does
        // not set quarantine, but strip it if present. Absence is
        // fine, so the exit status is ignored.
        _ = await Self.runProcess(
            "/usr/bin/xattr",
            ["-dr", "com.apple.quarantine", newApp.path])
        return newApp
    }

    private static func parseChecksum(_ text: String,
                                      fileName: String) -> String? {
        for line in text.split(separator: "\n") {
            let parts = line.split(whereSeparator: { $0 == " " || $0 == "\t" })
            guard parts.count >= 2 else { continue }
            let name = parts[1].hasPrefix("*")
                ? String(parts[1].dropFirst()) : String(parts[1])
            if name == fileName {
                return parts[0].lowercased()
            }
        }
        return nil
    }

    private static func sha256Hex(ofFile url: URL) throws -> String {
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        var hasher = SHA256()
        while true {
            let chunk = handle.readData(ofLength: 1 << 20)
            if chunk.isEmpty { break }
            hasher.update(data: chunk)
        }
        return hasher.finalize().map { String(format: "%02x", $0) }.joined()
    }

    private static func verifyBundle(_ app: URL, version: String) throws {
        let fm = FileManager.default
        let bad = UpdateError(
            zh: "下载的安装包内容不对（不是预期的 FlinkVPN 新版本），已停止安装。",
            en: "The downloaded package is not the expected FlinkVPN version. Installation stopped.")
        guard let bundle = Bundle(url: app),
              bundle.bundleIdentifier == "com.flinkvpn.desktop",
              (bundle.infoDictionary?["CFBundleShortVersionString"]
                  as? String) == version else { throw bad }
        let exe = app.appendingPathComponent("Contents/MacOS/FlinkVPN")
        guard fm.isExecutableFile(atPath: exe.path) else { throw bad }
    }

    // MARK: - Install (helper swap + relaunch)

    func installAndRelaunch() {
        guard !busy, let rel = release, let newApp = preparedApp else {
            return
        }
        if let problem = installLocationProblem() {
            phase = .failed(zh: problem.0, en: problem.1,
                            retryDownload: true)
            return
        }
        busy = true
        phase = .installing(version: rel.version)
        Engine.shared.updateInstalling = true
        Task {
            // Stop the engine first so no mihomo is left running
            // from the old bundle. Stopping a live engine pops the
            // admin password prompt; if the user cancels it (or
            // the kill fails) the install MUST abort -- swapping
            // the bundle under a running engine orphans it. Not
            // connected = no prompt, straight through.
            let stopped = await stopEngineForInstall()
            guard stopped else {
                busy = false
                Engine.shared.updateInstalling = false
                phase = .failed(
                    zh: "更新没有安装：连接没有断开（管理员密码框被取消，或引擎没停下来）。点「重试」会再次弹出密码框，请输入密码确认；也可以先手动断开连接再安装。",
                    en: "Update not installed: the connection is still up (the admin password prompt was cancelled, or the engine did not stop). Retry will show the password prompt again; enter your password to confirm, or disconnect manually first.",
                    retryDownload: false, retryInstall: true)
                return
            }
            do {
                try launchHelper(newApp: newApp, version: rel.version)
            } catch {
                busy = false
                Engine.shared.updateInstalling = false
                phase = .failed(
                    zh: "无法启动安装程序，更新没有安装。可以重试，或到官网手动下载。",
                    en: "Could not start the installer; nothing was installed. Retry, or download manually from the website.",
                    retryDownload: false, retryInstall: true)
                return
            }
            NSApplication.shared.terminate(nil)
        }
    }

    /// True when it is safe to swap the bundle: no engine process
    /// remains. A connect still in flight is cancelled and waited
    /// out first, so it cannot bring the engine up after the
    /// disconnect (its own checkpoints also abort it). Waiting is
    /// bounded: a connect stuck on its admin prompt for 90s fails
    /// the install as retryable instead of hanging forever.
    private func stopEngineForInstall() async -> Bool {
        if Engine.shared.connecting {
            Engine.shared.cancelPendingConnect()
            for _ in 0..<180 where Engine.shared.connecting {
                try? await Task.sleep(nanoseconds: 500_000_000)
            }
            if Engine.shared.connecting { return false }
        }
        guard Engine.shared.connected
                || Engine.shared.engineProcessPresent else {
            return true
        }
        return await Engine.shared.disconnect()
    }

    /// nil when the current bundle can be swapped in place.
    private func installLocationProblem() -> (String, String)? {
        let bundleURL = Bundle.main.bundleURL
        guard bundleURL.pathExtension == "app" else {
            return ("当前运行的不是正式安装的 FlinkVPN，无法自动更新。请到官网下载最新版手动安装。",
                    "This is not an installed copy of FlinkVPN, so it cannot update itself. Please download the latest version from the website.")
        }
        let parent = bundleURL.deletingLastPathComponent()
        guard FileManager.default.isWritableFile(atPath: parent.path) else {
            return ("FlinkVPN 所在文件夹没有写入权限，无法自动安装新版本。请到官网下载最新版，手动拖进应用程序文件夹覆盖。",
                    "The folder containing FlinkVPN is not writable, so the update cannot install itself. Please download the latest version from the website and replace the app manually.")
        }
        return nil
    }

    private func launchHelper(newApp: URL, version: String) throws {
        let fm = FileManager.default
        let oldApp = Bundle.main.bundleURL
        let cacheDir = cacheRoot.appendingPathComponent(
            "update-\(version)", isDirectory: true)
        try fm.createDirectory(at: cacheRoot,
                               withIntermediateDirectories: true)
        let logURL = cacheRoot.appendingPathComponent("update.log")
        let scriptURL = cacheDir.appendingPathComponent("install.sh")
        try Self.helperScript.write(to: scriptURL, atomically: true,
                                    encoding: .utf8)
        try fm.setAttributes([.posixPermissions: 0o755],
                             ofItemAtPath: scriptURL.path)
        let proc = Process()
        proc.executableURL = URL(fileURLWithPath: "/bin/sh")
        proc.arguments = [scriptURL.path,
                          String(ProcessInfo.processInfo.processIdentifier),
                          oldApp.path, newApp.path,
                          cacheDir.path, logURL.path]
        proc.standardInput = FileHandle.nullDevice
        proc.standardOutput = FileHandle.nullDevice
        proc.standardError = FileHandle.nullDevice
        // Not waited on: when this app terminates the helper is
        // reparented to launchd and finishes the swap + relaunch.
        try proc.run()
    }

    /// Swap script. Args: $1 old PID, $2 old app, $3 new app,
    /// $4 cache dir to clean, $5 log file. Keeps one backup
    /// (FlinkVPN.app.bak-<timestamp>) next to the app; on any
    /// failure after the old bundle was moved, the backup is put
    /// back and relaunched, so the user is never left app-less.
    private static let helperScript = """
        #!/bin/sh
        PID="$1"; OLD="$2"; NEW="$3"; CACHE="$4"; LOG="$5"
        exec >>"$LOG" 2>&1
        echo "=== FlinkVPN update helper $(date) pid=$PID"
        echo "old=$OLD new=$NEW"
        i=0
        while kill -0 "$PID" 2>/dev/null; do
          i=$((i+1))
          if [ "$i" -gt 120 ]; then
            echo "old app did not exit in 60s, giving up"
            exit 1
          fi
          sleep 0.5
        done
        if [ ! -d "$NEW" ]; then
          echo "new app missing at $NEW"
          open "$OLD" || echo "relaunch of old app failed"
          exit 1
        fi
        for b in "$OLD".bak-*; do
          [ -e "$b" ] && rm -rf "$b"
        done
        BACKUP="$OLD.bak-$(date +%Y%m%d%H%M%S)"
        if [ -d "$OLD" ]; then
          if ! mv "$OLD" "$BACKUP"; then
            echo "cannot move old app aside"
            open "$OLD" || echo "relaunch of old app failed"
            exit 1
          fi
        else
          BACKUP=""
        fi
        if ! mv "$NEW" "$OLD"; then
          echo "cannot move new app into place, rolling back"
          rm -rf "$OLD"
          if [ -n "$BACKUP" ]; then mv "$BACKUP" "$OLD"; fi
          open "$OLD" || echo "relaunch of old app failed"
          exit 1
        fi
        xattr -dr com.apple.quarantine "$OLD" 2>/dev/null
        if open "$OLD"; then
          echo "update installed; backup kept at $BACKUP"
          rm -rf "$CACHE"
          rm -f "$0"
          exit 0
        fi
        # New bundle would not launch: never leave the user with a
        # broken app. Remove it, put the backup back, relaunch the
        # old version. Cache is kept (only cleared on success) so
        # the package and this log survive for a retry.
        echo "new app failed to open, rolling back to backup"
        rm -rf "$OLD"
        if [ -n "$BACKUP" ] && [ -d "$BACKUP" ]; then
          if mv "$BACKUP" "$OLD"; then
            echo "backup restored at $OLD"
            open "$OLD" || echo "relaunch of restored old app failed"
          else
            echo "cannot restore backup from $BACKUP"
          fi
        else
          echo "no backup available to restore"
        fi
        exit 1
        """

    // MARK: - Plumbing

    private func download(_ url: URL, to dest: URL,
                          expectedSize: Int64,
                          version: String) async throws {
        var req = URLRequest(url: url)
        req.setValue("FlinkVPN/\(AppVersion.current)",
                     forHTTPHeaderField: "User-Agent")
        req.timeoutInterval = 60
        let delegate = DownloadDelegate(dest: dest,
                                        expectedSize: expectedSize)
        let config = URLSessionConfiguration.default
        config.timeoutIntervalForResource = 900
        let session = URLSession(configuration: config,
                                 delegate: delegate, delegateQueue: nil)
        delegate.onProgress = { [weak self] percent in
            Task { @MainActor in
                guard let self,
                      case .downloading = self.phase else { return }
                self.phase = .downloading(version: version,
                                          percent: percent)
            }
        }
        defer { session.finishTasksAndInvalidate() }
        try await withCheckedThrowingContinuation {
            (cont: CheckedContinuation<Void, Error>) in
            delegate.continuation = cont
            session.downloadTask(with: req).resume()
        }
    }

    private static func runProcess(_ path: String,
                                   _ args: [String]) async -> Int32 {
        await Task.detached {
            let proc = Process()
            proc.executableURL = URL(fileURLWithPath: path)
            proc.arguments = args
            proc.standardInput = FileHandle.nullDevice
            proc.standardOutput = FileHandle.nullDevice
            proc.standardError = FileHandle.nullDevice
            do { try proc.run() } catch { return -1 }
            proc.waitUntilExit()
            return proc.terminationStatus
        }.value
    }
}

extension AppUpdater {
    /// Offline logic checks (--updater-selftest): version compare,
    /// checksum-file parsing, helper script shell syntax.
    static func selfTest() -> Bool {
        var ok = true
        func expect(_ cond: Bool, _ name: String) {
            if !cond { ok = false; print("UPDATER_SELFTEST FAIL", name) }
        }
        expect(AppVersion.compare("v0.2.4", "0.2.4") == .orderedSame,
               "equal")
        expect(AppVersion.compare("0.2.10", "0.2.9") == .orderedDescending,
               "numeric-not-lexical")
        expect(AppVersion.compare("0.2.3", "0.2.4") == .orderedAscending,
               "older")
        expect(AppVersion.compare("0.3", "0.2.9") == .orderedDescending,
               "missing-component")
        expect(AppVersion.bare("v0.2.4") == "0.2.4", "bare")
        expect(AppVersion.isValidVersion("0.2.4"), "version-ok")
        expect(!AppVersion.isValidVersion("0.2.4-beta"), "version-suffix")
        expect(!AppVersion.isValidVersion("../0.2.4"), "version-path")
        expect(!AppVersion.isValidVersion("0..4"), "version-empty-part")
        expect(!AppVersion.isValidVersion(""), "version-empty")
        expect(isAllowedDownloadURL(URL(string:
            "https://github.com/gccltd/flylink-desktop/releases/download/v0.2.4/FlinkVPN-mac-0.2.4.zip")!),
            "url-github")
        expect(isAllowedDownloadURL(URL(string:
            "https://objects.githubusercontent.com/x")!),
            "url-githubusercontent")
        expect(!isAllowedDownloadURL(URL(string:
            "http://github.com/x")!), "url-http")
        expect(!isAllowedDownloadURL(URL(string:
            "https://github.com.evil.example/x")!), "url-lookalike")
        expect(!isAllowedDownloadURL(URL(string:
            "https://evilgithubusercontent.com/x")!), "url-suffix-trick")
        let sums = """
            1f021c1f  FlinkVPN-mac-0.2.4.zip
            a3698874  FlinkVPN-mac-0.2.4.dmg
            """
        expect(parseChecksum(sums, fileName: "FlinkVPN-mac-0.2.4.zip")
               == "1f021c1f", "checksum-zip-line")
        expect(parseChecksum(sums, fileName: "FlinkVPN-mac-9.9.9.zip")
               == nil, "checksum-missing")
        // Helper script must at least parse as sh.
        let tmp = FileManager.default.temporaryDirectory
            .appendingPathComponent("flinkvpn-helper-selftest.sh")
        if (try? helperScript.write(to: tmp, atomically: true,
                                    encoding: .utf8)) != nil {
            let proc = Process()
            proc.executableURL = URL(fileURLWithPath: "/bin/sh")
            proc.arguments = ["-n", tmp.path]
            proc.standardOutput = FileHandle.nullDevice
            proc.standardError = FileHandle.nullDevice
            if (try? proc.run()) != nil {
                proc.waitUntilExit()
                expect(proc.terminationStatus == 0, "helper-syntax")
            } else { expect(false, "helper-syntax-run") }
            try? FileManager.default.removeItem(at: tmp)
        } else { expect(false, "helper-write") }
        expect(helperSwapCase(openSucceeds: true), "helper-open-ok")
        expect(helperSwapCase(openSucceeds: false),
               "helper-open-fail-rollback")
        return ok
    }

    /// Run the real helper script against throwaway bundles with a
    /// stub `open` first in PATH. Success: new bundle in place,
    /// one backup kept, cache cleared. Open failure: new bundle
    /// removed, backup restored in place, cache kept.
    private static func helperSwapCase(openSucceeds: Bool) -> Bool {
        let fm = FileManager.default
        let root = fm.temporaryDirectory.appendingPathComponent(
            "flinkvpn-helper-case-\(UUID().uuidString)", isDirectory: true)
        defer { try? fm.removeItem(at: root) }
        let oldApp = root.appendingPathComponent("FlinkVPN.app")
        let cache = root.appendingPathComponent("cache", isDirectory: true)
        let newApp = cache.appendingPathComponent("FlinkVPN.app")
        let stubBin = root.appendingPathComponent("bin", isDirectory: true)
        func marker(_ app: URL, _ text: String) -> Bool {
            (try? fm.createDirectory(at: app,
                                     withIntermediateDirectories: true)) != nil
                && (try? text.write(
                    to: app.appendingPathComponent("marker"),
                    atomically: true, encoding: .utf8)) != nil
        }
        guard marker(oldApp, "old"), marker(newApp, "new"),
              (try? fm.createDirectory(at: stubBin,
                                       withIntermediateDirectories: true)) != nil
        else { return false }
        let stub = stubBin.appendingPathComponent("open")
        guard (try? "#!/bin/sh\nexit \(openSucceeds ? 0 : 1)\n".write(
                to: stub, atomically: true, encoding: .utf8)) != nil,
              (try? fm.setAttributes([.posixPermissions: 0o755],
                                     ofItemAtPath: stub.path)) != nil
        else { return false }
        let script = cache.appendingPathComponent("install.sh")
        guard (try? helperScript.write(to: script, atomically: true,
                                       encoding: .utf8)) != nil
        else { return false }
        // A reaped child's pid is dead, so the helper proceeds.
        let dead = Process()
        dead.executableURL = URL(fileURLWithPath: "/usr/bin/true")
        guard (try? dead.run()) != nil else { return false }
        dead.waitUntilExit()
        let proc = Process()
        proc.executableURL = URL(fileURLWithPath: "/bin/sh")
        proc.arguments = [script.path, String(dead.processIdentifier),
                          oldApp.path, newApp.path, cache.path,
                          root.appendingPathComponent("update.log").path]
        var env = ProcessInfo.processInfo.environment
        env["PATH"] = stubBin.path + ":" + (env["PATH"] ?? "/usr/bin:/bin")
        proc.environment = env
        proc.standardOutput = FileHandle.nullDevice
        proc.standardError = FileHandle.nullDevice
        guard (try? proc.run()) != nil else { return false }
        proc.waitUntilExit()
        let markerText = try? String(
            contentsOf: oldApp.appendingPathComponent("marker"),
            encoding: .utf8)
        let backups = ((try? fm.contentsOfDirectory(atPath: root.path)) ?? [])
            .filter { $0.hasPrefix("FlinkVPN.app.bak-") }
        if openSucceeds {
            return proc.terminationStatus == 0
                && markerText == "new"
                && backups.count == 1
                && !fm.fileExists(atPath: cache.path)
        }
        return proc.terminationStatus != 0
            && markerText == "old"
            && backups.isEmpty
            && fm.fileExists(atPath: cache.path)
    }
}

private struct UpdateError: Error {
    var zh: String
    var en: String
}

/// URLSession download delegate: real byte progress, and the temp
/// file is moved to its destination inside didFinishDownloadingTo
/// (the system deletes it as soon as that callback returns).
private final class DownloadDelegate: NSObject, URLSessionDownloadDelegate {
    let dest: URL
    let expectedSize: Int64
    var onProgress: ((Int) -> Void)?
    var continuation: CheckedContinuation<Void, Error>?
    private var lastPercent = -1
    private var moved = false

    init(dest: URL, expectedSize: Int64) {
        self.dest = dest
        self.expectedSize = expectedSize
    }

    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask,
                    didWriteData bytesWritten: Int64,
                    totalBytesWritten: Int64,
                    totalBytesExpectedToWrite: Int64) {
        let total = totalBytesExpectedToWrite > 0
            ? totalBytesExpectedToWrite : expectedSize
        guard total > 0 else { return }
        let percent = min(100, Int(totalBytesWritten * 100 / total))
        if percent != lastPercent {
            lastPercent = percent
            onProgress?(percent)
        }
    }

    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask,
                    didFinishDownloadingTo location: URL) {
        if let http = downloadTask.response as? HTTPURLResponse,
           http.statusCode != 200 {
            finish(.failure(UpdateError(
                zh: "下载更新失败（服务器返回 \(http.statusCode)），请重试。",
                en: "Download failed (server returned \(http.statusCode)). Please retry.")))
            return
        }
        do {
            try? FileManager.default.removeItem(at: dest)
            try FileManager.default.moveItem(at: location, to: dest)
            moved = true
        } catch {
            finish(.failure(UpdateError(
                zh: "下载的更新保存失败，请重试。",
                en: "Could not save the downloaded update. Please retry.")))
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask,
                    didCompleteWithError error: Error?) {
        if let error {
            finish(.failure(error))
        } else if moved {
            finish(.success(()))
        } else {
            finish(.failure(UpdateError(
                zh: "下载更新失败，请检查网络后重试。",
                en: "Download failed. Check your connection and retry.")))
        }
    }

    private func finish(_ result: Result<Void, Error>) {
        guard let cont = continuation else { return }
        continuation = nil
        cont.resume(with: result)
    }
}
