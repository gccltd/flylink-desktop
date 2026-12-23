<div align="center">

<img src="app/icon/flinkvpn-source-favicon.svg" width="72" alt="FlinkVPN logo" />

# FlinkVPN Desktop

**飞连 VPN 桌面客户端 · Windows / macOS**

[下载最新版 Download](https://github.com/gccltd/flylink-desktop/releases/latest) ·
[官网 Website](https://flinkvpn.com) ·
[用户中心 Portal](https://portal.flinkvpn.com)

[![Release](https://img.shields.io/github/v/release/gccltd/flylink-desktop)](https://github.com/gccltd/flylink-desktop/releases/latest)

</div>

![FlinkVPN 连接首页](docs/images/home.png)

## 简介

FlinkVPN Desktop 是飞连 VPN 的桌面客户端，Kotlin Multiplatform +
Compose Multiplatform 构建，共享核心加独立特权引擎 helper。
账号登录、网页登录回跳、订阅链接导入、节点延迟测速、
全局 / 规则 / 自动分流、托盘快捷弹窗，一处完成。

FlinkVPN Desktop is the desktop client for FlinkVPN, built with
Kotlin Multiplatform + Compose Multiplatform: a shared core plus a
separate privileged engine helper. Account sign-in, web-login
handoff, subscription-link import, node latency testing, and
global / rule / auto split routing in one app.

## 功能 Features

- **一键连接** — 中央电源按钮，Atlas 连接动效，底部节点与流量浮层
- **节点选择** — 全部节点 / 全局 / 规则 / 自动分流，搜索、分类、排序，
  真实延迟测速（直连探测，不被 TUN 污染）
- **账户中心** — 白底一体化，套餐、用量、礼品卡等入口直达网页版
- **系统设置** — 开机自启、Kill Switch、字体标准 / 大字两档、
  主题跟随系统 / 浅色 / 深色、每日自动检查更新
- **托盘** — 左键打开主窗口，右键快捷弹窗看状态、节点与剩余流量
- **登录** — 账号密码、通过 FlinkVPN 网页登录回跳、订阅链接导入

![节点选择](docs/images/nodes.png)

![系统设置](docs/images/settings.png)

## 下载 Download

最新版 **v0.1.0**（Windows MSI）：

- [FlinkVPN-0.1.0.msi](https://github.com/gccltd/flylink-desktop/releases/download/v0.1.0/FlinkVPN-0.1.0.msi)
  （含 `.sha256` 校验文件，见 [Release 页面](https://github.com/gccltd/flylink-desktop/releases/tag/v0.1.0)）
- 官网下载区同步提供入口，实际文件由 GitHub Release 提供：
  <https://flinkvpn.com>

> 当前为自签名包，Windows SmartScreen 可能提示「未知发布者」；
> 正式 OV 代码签名证书办理中，下一版起换正式签名。
> The current build is self-signed, so SmartScreen may warn about an
> unknown publisher; a formal OV code-signing certificate is in progress.

macOS 版构建已就绪（DMG + SBOM），签名公证完成后发布；
暂无 macOS Release 资产。macOS packaging is ready; a signed,
notarized build will follow.

## 自动更新 Auto-update

应用每天自动检查 GitHub Release（可在设置关闭）。有新版时，
系统设置底部出现「下载更新 vX.Y.Z」胶囊按钮；点击后下载 MSI，
先校验 SHA-256 与代码签名（正式证书或钉入的签名者指纹白名单
双认），全部通过才启动升级，任一不过删除下载件、不安装。
用户数据与登录态保留。

The app checks GitHub Releases daily (toggle in Settings). When a
new version is available, a "Download update" capsule appears;
the MSI is verified by SHA-256 and code signature before install.

## 系统要求 Requirements

- Windows 10 / 11（64 位），管理员权限安装引擎服务
- macOS 版开发中（需签名公证后发布）
- FlinkVPN 账号或有效订阅链接

## 构建 Build

```bash
# 桌面应用（Kotlin Multiplatform + Compose）
./gradlew :app:run

# 测试
./gradlew :app:desktopTest
```

发版流程见 `docs/RELEASE.md`：打 `vX.Y.Z` tag 触发 GitHub
Actions 构建、签名、打包 MSI 并发布 Release。架构与模块说明见
`docs/FORMAL-DEVELOPMENT.md`。

CI 覆盖 Linux / Windows / macOS；Wintun、WFP 与 macOS
NetworkExtension 需真机验证，CI 绿不等于真机证明。

## 许可证 License

本项目许可证尚未正式声明，商业分发待许可证审查完成。
随包第三方组件许可证见 `release/licenses/` 与
`THIRD-PARTY-NOTICES.md`（含 Mihomo GPL-3.0、Wintun、
Lucide、Noto Sans SC OFL）。

Project license not yet declared; commercial distribution is
pending license review. Bundled third-party licenses live in
`release/licenses/` and `THIRD-PARTY-NOTICES.md`.
