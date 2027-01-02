<div align="center">

<img src="app/icon/flinkvpn-source-favicon.svg" width="80" alt="FlinkVPN logo" />

# FlinkVPN Desktop

**Connect. Secure. Simplify.**

FlinkVPN 桌面客户端 · Windows / macOS 已发布

### [⬇ 下载 Windows 版 v0.2.11](https://github.com/gccltd/flylink-desktop/releases/download/v0.2.11/FlinkVPN-0.2.11.msi)

[全部版本](https://github.com/gccltd/flylink-desktop/releases) ·
[官网](https://flinkvpn.com) ·
[用户中心](https://portal.flinkvpn.com) ·
[English](README.en.md)

[![Release](https://img.shields.io/github/v/release/gccltd/flylink-desktop)](https://github.com/gccltd/flylink-desktop/releases/latest)

> 项目状态：Windows v0.2.11 已发布下载；正式账号可连接正式节点（生产签发已开通）；
> macOS v0.2.11 已发布（私签未公证）。项目许可证尚未正式声明，商业分发待许可证审查。

</div>

![FlinkVPN 连接首页（界面演示，CI 渲染图，非正式连接实拍）](docs/images/home.png)

*上图为界面演示（CI 渲染），「已连接」为演示状态，不代表正式连接已开通。*

**产品介绍 | [核心功能](#核心功能) | [下载客户端](#下载客户端) | [系统要求](#系统要求) | [开发构建](#开发构建)**

---

## 核心功能

### 连接管理
一键连接、连接后电源呼吸光晕变绿、节点真实延迟信号、下载/上传真实流量速度曲线、出口 IP、分流模式与自动重连（.NET WinUI 3 原生界面）。

### 节点管理
全部节点 / 全局 / 规则 / 自动分流，搜索、分类、排序，真实延迟测速（直连探测，不被 TUN 污染）。

![节点选择](docs/images/nodes.png)

*节点选择：分流模式、搜索分类与延迟测速。*

### 账户管理
账号密码登录、通过 FlinkVPN 网页登录回跳、订阅链接导入；账户中心白底一体化，套餐、用量、礼品卡等入口直达网页版。

### 系统管理
开机自启、Kill Switch、主题跟随系统 / 浅色 / 深色、字体标准 / 大字两档、托盘左键打开 / 右键快捷弹窗、每日自动检查更新。

![系统设置](docs/images/settings.png)

*系统设置：开机自启、Kill Switch 与主题字体。*

## 下载客户端

| 平台 | 状态 | 下载 |
| --- | --- | --- |
| Windows 10 / 11 x64 | v0.2.11 已发布 | [FlinkVPN-0.2.11.msi](https://github.com/gccltd/flylink-desktop/releases/download/v0.2.11/FlinkVPN-0.2.11.msi)（含 `.sha256` 校验文件，见 [Release](https://github.com/gccltd/flylink-desktop/releases/tag/v0.2.11)） |
| macOS 13+（Intel / Apple 芯片） | v0.2.11 已发布（私签未公证、无 PacketTunnel、entitlement 未获批） | [FlinkVPN-mac-0.2.11.dmg](https://github.com/gccltd/flylink-desktop/releases/download/v0.2.11/FlinkVPN-mac-0.2.11.dmg)（含 `.sha256`，见 [Release](https://github.com/gccltd/flylink-desktop/releases/tag/v0.2.11)） |

官网下载区同步提供入口，实际文件由 GitHub Release 提供：<https://flinkvpn.com>

> 当前 Windows 包为自签名，SmartScreen 可能提示「未知发布者」；
> 正式 OV 代码签名证书办理中，下一版起换正式签名。
> 正式账号可连接正式节点（生产签发已开通），开通前可登录、看节点、测延迟。

### 自动更新

应用启动与每天自动检查更新。检测到新版本时左下角出现更新提示，静默下载并校验 SHA-256 与签名后自动升级，用户数据与登录态保留；无新版不弹窗。

开发者细节（SHA-256、Authenticode、签名指纹白名单双认、失败删除下载件）见 [docs/RELEASE.md](docs/RELEASE.md)。

## 系统要求

- Windows 10 / 11（64 位），管理员权限安装引擎服务
- FlinkVPN 账号或有效订阅链接
- macOS 13 及以上（Intel / Apple 芯片通用包）

## 开发构建

Kotlin Multiplatform + Compose Multiplatform，共享核心加独立特权引擎 helper。

```bash
./gradlew :app:run          # 运行桌面应用
./gradlew :app:desktopTest  # 测试
```

- 架构与模块：[docs/FORMAL-DEVELOPMENT.md](docs/FORMAL-DEVELOPMENT.md)（注：该文档为较早阶段状态，平台发布状态以本页为准）
- 发版流程：[docs/RELEASE.md](docs/RELEASE.md)（打 `vX.Y.Z` tag 触发 GitHub Actions 构建、签名、打包 MSI 并发布 Release）
- CI 覆盖 Linux / Windows / macOS；Wintun、WFP 与 macOS NetworkExtension 需真机验证，CI 绿不等于真机证明。

## 许可证

本项目许可证尚未正式声明，商业分发待许可证审查完成，不应视为已具备开源许可证或商业分发授权。
随包第三方组件许可证见 `release/licenses/` 与 `THIRD-PARTY-NOTICES.md`（含 Mihomo GPL-3.0、Wintun、Lucide、Noto Sans SC OFL）。
