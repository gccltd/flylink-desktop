# FlinkVPN .NET WinUI 3 shell (Draft)

New Windows shell decided by Yi on 2026-12-23. It does **not** replace
the production Compose shell yet; both live side by side until the
.NET shell passes the full acceptance chain.

## Why

- Compose Desktop GUI measured 839 MB on Yi's machine; WinUI 3 native
  shell target is <= 100 MB UI working set.
- Fluent / Mica / NavigationView are native system material, no
  hand-drawn simulation.
- Engine service, Mihomo core, Grant chain and cloud APIs are
  unchanged: this is a shell swap, not a rewrite.

## Contract inventory (existing, reused as-is)

| Layer | Contract | Source of truth |
|---|---|---|
| GUI <-> engine service | Named Pipe `flylink-engine-v1`, NDJSON, 64 KiB cap, hello identity `flylink-engine` v1, whitelist + per-type timeouts | `shared-core/.../ipc/EngineIpc.kt`, `EngineIpcClient.kt`, `windows/helper` |
| Connect chain | `grant.challenge` -> `config.begin/chunk/commit` -> `engine.start`; `engine.stop`, `engine.status` | `EngineController.kt`, `GrantBackend.kt` |
| Cloud | Portal account/plan/traffic/nodes; `agent-control.flinkvpn.com` Grant | `PortalApi.kt`, `BackendConfig.kt` |
| Auth | Cognito + web login + DPAPI session store | `CognitoAuth.kt`, `DesktopWebLogin.kt`, `DpapiSecureStore.kt` |
| Update | GitHub Releases + fingerprint-whitelist MSI capsule | `UpdateChecker.kt` |

## Wired in this Draft

- Five pages: login / home / nodes / account / settings, Fluent +
  Mica, NavigationView, account page per 2026-12-23 non-card spec.
- IPC client ported 1:1 (`Services/EngineIpcClient.cs`): hello,
  `engine.status`, `engine.stop` are live against the real helper.
- Close-to-tray window behavior; tray icon itself TODO (native Shell_NotifyIcon, H.NotifyIcon dropped after XamlCompiler crash in CI).
- Update check skeleton (GitHub Releases latest).

## Not wired yet (honest list)

- Grant connect chain (`engine.start`), config projection upload.
- Login (Cognito / web login / subscription link) + DPAPI store.
- Portal sync: account, plan, traffic, node list, latency probe.
- Auto-update download/verify/install capsule; MSI packaging.
- Split routing UI, i18n, font-size setting persistence.

Nothing here fakes data: unwired states say so in the UI.

## Build

```powershell
dotnet build windows/winui/FlinkVPN.WinUI/FlinkVPN.WinUI.csproj -c Release -p:Platform=x64
```

CI: `.github/workflows/winui-shell.yml` (Windows build + render
screenshot artifact).
