# FlyLink Desktop

Cross-platform desktop client for FlyLink (Windows + macOS), built on
Kotlin Multiplatform + Compose Multiplatform with a shared core and a
separate privileged engine helper.

## Status

Architecture frozen (R1.2.2). This repository currently hosts the
isolated technical POCs and their CI:

- `poc/shared-kmp` — POC-SHARED-KMP-01: `jvmSharedMain` intermediate
  source set inherited by Android + desktop JVM targets.
- `poc/shared-cmp` — POC-SHARED-CMP-01: Compose Multiplatform 1.11.1
  on Kotlin 2.3.10, desktop + Android host tests.
- `poc/engine-helper` — pure-Go desktop engine helper/supervisor
  (IPC contract, lifecycle, Windows security checks).
- `contracts-poc` — Connection Grant / secure-store / net-protect
  contract test harness (Node).

CI runs on Linux, Windows and macOS runners. Note: Wintun adapter
creation, WFP rules and macOS NetworkExtension/PacketTunnel cannot be
exercised on hosted CI runners and require real-device verification.

## License

Not yet declared. Commercial distribution is blocked pending license
review (including the Mihomo core's GPL obligations).
