<div align="center">

<img src="app/icon/flinkvpn-source-favicon.svg" width="80" alt="FlinkVPN logo" />

# FlinkVPN Desktop

**Connect. Secure. Simplify.**

Desktop client for FlinkVPN · Windows / macOS released

### [⬇ Download for Windows v0.2.10](https://github.com/gccltd/flylink-desktop/releases/download/v0.2.10/FlinkVPN-0.2.10.msi)

[All releases](https://github.com/gccltd/flylink-desktop/releases) ·
[Website](https://flinkvpn.com) ·
[Portal](https://portal.flinkvpn.com) ·
[中文](README.md)

[![Release](https://img.shields.io/github/v/release/gccltd/flylink-desktop)](https://github.com/gccltd/flylink-desktop/releases/latest)

> Status: Windows v0.2.10 is available for download; a production
> account can connect to production nodes (production grant is
> open); macOS v0.2.10 is released (ad-hoc signed, not notarized). Project license not yet declared;
> commercial distribution is pending license review.

</div>

![FlinkVPN home (UI demo, CI render, not a production connection)](docs/images/home.png)

*UI demo rendered in CI; the "connected" state is illustrative and does not mean production connection is enabled.*

**Overview | [Features](#features) | [Download](#download) | [Requirements](#requirements) | [Development](#development)**

---

## Features

### Connection
One-tap connect with a breathing power halo that turns green when connected, real node latency, live download/upload traffic charts, exit IP, split routing and auto-reconnect (.NET WinUI 3 native UI).

### Nodes
All nodes / global / rule / auto split routing, search, categories, sorting, and real latency testing (direct probes, unaffected by TUN).

![Node selection](docs/images/nodes.png)

*Node selection: routing modes, search, categories, latency.*

### Account
Password sign-in, web-login handoff, subscription-link import; account center with plan, usage, and gift-card entries to the web portal.

### System
Launch at login, Kill Switch, system/light/dark themes, standard/large font sizes, tray shortcuts, daily update checks.

![Settings](docs/images/settings.png)

*Settings: launch at login, Kill Switch, theme and font.*

## Download

| Platform | Status | Download |
| --- | --- | --- |
| Windows 10 / 11 x64 | v0.2.10 released | [FlinkVPN-0.2.10.msi](https://github.com/gccltd/flylink-desktop/releases/download/v0.2.10/FlinkVPN-0.2.10.msi) (with `.sha256`, see [Release](https://github.com/gccltd/flylink-desktop/releases/tag/v0.2.10)) |
| macOS 13+ (Intel / Apple silicon) | v0.2.10 released (ad-hoc signed, not notarized, no PacketTunnel, entitlement not yet granted) | [FlinkVPN-mac-0.2.10.dmg](https://github.com/gccltd/flylink-desktop/releases/download/v0.2.10/FlinkVPN-mac-0.2.10.dmg) (with `.sha256`, see [Release](https://github.com/gccltd/flylink-desktop/releases/tag/v0.2.10)) |

The website download section links here; files are served by GitHub Releases: <https://flinkvpn.com>

> The current Windows build is self-signed, so SmartScreen may warn
> about an unknown publisher; a formal OV code-signing certificate
> is in progress. Formal accounts can connect to formal nodes (production issuance enabled).

### Auto-update

The app checks on launch and daily. An update prompt appears only when a newer version exists; it downloads silently, verifies SHA-256 and signature, then upgrades automatically, preserving user data.

Developer details (SHA-256, Authenticode, signer-fingerprint allowlist, failure cleanup) live in [docs/RELEASE.md](docs/RELEASE.md).

## Requirements

- Windows 10 / 11 (64-bit), admin rights to install the engine service
- A FlinkVPN account or a valid subscription link
- macOS 13 or later (universal Intel / Apple silicon)

## Development

Kotlin Multiplatform + Compose Multiplatform: shared core plus a separate privileged engine helper.

```bash
./gradlew :app:run          # run the desktop app
./gradlew :app:desktopTest  # tests
```

- Architecture: [docs/FORMAL-DEVELOPMENT.md](docs/FORMAL-DEVELOPMENT.md) (earlier-stage status; this page is authoritative for platform release state)
- Release process: [docs/RELEASE.md](docs/RELEASE.md)
- CI covers Linux / Windows / macOS; Wintun, WFP, and macOS NetworkExtension need real-device verification — green CI is not device proof.

## License

Project license not yet declared; commercial distribution is pending license review. This should not be read as an open-source license or commercial distribution grant.
Bundled third-party licenses live in `release/licenses/` and `THIRD-PARTY-NOTICES.md` (Mihomo GPL-3.0, Wintun, Lucide, Noto Sans SC OFL).
