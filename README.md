# FlyLink Desktop

Cross-platform desktop client for FlyLink (Windows + macOS), built on
Kotlin Multiplatform + Compose Multiplatform with a shared core and a
separate privileged engine helper.

## Status

Formal development started 2026-12-19 (approved by Yi). Architecture
baseline R1.2.2. See `docs/FORMAL-DEVELOPMENT.md` for module layout,
order of work, and what is proven vs not proven.

- `app/` — formal Compose Multiplatform app: shared UI shell, connection
  state machine, desktop entry point, native packaging (MSI test package built in CI;
  see `docs/MSI-TEST-PACKAGE.md`; public installers remain a
  signing/license release gate).
- `windows/` — formal Windows helper/service landing zone.
- `macos/` — formal macOS Swift Native Host landing zone.
- `poc/shared-kmp` — POC-SHARED-KMP-01 (evidence/regression baseline).
- `poc/shared-cmp` — POC-SHARED-CMP-01 (evidence/regression baseline).
- `poc/engine-helper` — pure-Go engine helper POC (real-machine verified
  parts listed in docs; adoption into `windows/` requires formal review).
- `contracts-poc` — Connection Grant / secure-store / net-protect
  contract test harness (Node).

CI runs the formal app plus POC baselines on Linux, Windows and macOS
runners. Note: Wintun adapter creation, WFP rules and macOS
NetworkExtension/PacketTunnel cannot be exercised on hosted CI runners
and require real-device verification. CI green is not real-device proof.
The UI keeps an honest disconnected state until the engine IPC is wired;
it never simulates a live connection.

## License

Not yet declared. Commercial distribution is blocked pending license
review (including the Mihomo core's GPL obligations).
