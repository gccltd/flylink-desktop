// swift-tools-version:5.8
import PackageDescription

// FlinkVPN macOS native shell (SwiftUI). Universal binary (arm64 + x86_64)
// is produced by ci/build-app.sh via `swift build --arch arm64 --arch x86_64`.
// Deployment target macOS 13 so the 2018 Intel test Mac can run it.
let package = Package(
    name: "FlinkVPNMac",
    platforms: [.macOS(.v13)],
    targets: [
        .executableTarget(name: "FlinkVPNMac", path: "Sources/FlinkVPNMac")
    ]
)
