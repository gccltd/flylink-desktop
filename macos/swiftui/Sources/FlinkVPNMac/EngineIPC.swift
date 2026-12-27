import Foundation

/// Client half of the existing engine IPC contract (IPC-01), ported from
/// windows/winui EngineIpcClient.cs. Wire shape must not change here:
/// NDJSON frames, 64 KiB cap, hello must present service "flylink-engine"
/// + protocol v1, same command whitelist and forbidden keys.
/// Transport on macOS will be a Unix domain socket served by the future
/// PacketTunnel / helper process; until the Apple entitlement lands there
/// is no server, so connect() honestly reports .unavailable instead of
/// faking a connected state.
enum EngineIPC {
    static let protocolVersion = 1
    static let maxMessageBytes = 64 * 1024
    static let serviceName = "flylink-engine"
    static let socketPath = "/tmp/flylink-engine-v1.sock"

    static let whitelist: Set<String> = [
        "ipc.hello", "config.begin", "config.chunk", "config.commit",
        "config.abort", "grant.challenge", "engine.start", "engine.stop",
        "engine.startLocal", "engine.status", "engine.subscribe",
        "engine.diagnostics", "engine.traffic", "helper.provisionChallenge",
        "helper.provision", "helper.provisionStatus",
        "helper.update", "helper.updateStatus",
        "helper.clearReconnectMarker",
    ]

    static let forbiddenKeys: Set<String> = [
        "path", "command", "cmd", "url", "executable", "shell",
    ]

    enum State: Equatable {
        case unavailable(String)
        case connected(sessionId: String)
    }

    /// Encode one NDJSON request frame, enforcing whitelist/forbidden keys
    /// and the 64 KiB cap exactly like the Windows client.
    static func encodeRequest(id: Int, type: String, payload: [String: Any]) throws -> Data {
        guard whitelist.contains(type) else {
            throw NSError(domain: "EngineIPC", code: 1,
                          userInfo: [NSLocalizedDescriptionKey: "command not whitelisted: \(type)"])
        }
        for key in payload.keys where forbiddenKeys.contains(key) {
            throw NSError(domain: "EngineIPC", code: 2,
                          userInfo: [NSLocalizedDescriptionKey: "forbidden key: \(key)"])
        }
        let frame: [String: Any] = ["id": id, "type": type, "payload": payload]
        var data = try JSONSerialization.data(withJSONObject: frame)
        data.append(0x0A)
        guard data.count <= maxMessageBytes else {
            throw NSError(domain: "EngineIPC", code: 3,
                          userInfo: [NSLocalizedDescriptionKey: "frame exceeds 64 KiB cap"])
        }
        return data
    }

    /// Probe the helper socket. No server ships yet (PacketTunnel
    /// entitlement pending), so this returns .unavailable with the reason.
    static func probe() -> State {
        guard FileManager.default.fileExists(atPath: socketPath) else {
            return .unavailable("Mac 引擎未接入（PacketTunnel 权限未获批）")
        }
        return .unavailable("引擎 socket 存在但握手未实现")
    }
}
