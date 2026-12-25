# macOS Native Host（正式落点）

正式 macOS 宿主（Swift Native Host + PacketTunnel、Keychain、菜单栏）
落在此目录，后于 Windows MVP。

现状：架构 R1.2.2 已定 Swift Native Host + Compose UI、Envelope 唯一
Wire Schema；PacketTunnel packetFlow 未实测，Apple entitlement 未获批。
entitlement 与签名到位前不承诺分发，不假装完成。

## DMG 测试包（正式化第一批 C）

CI `macos-dmg` job 在 macOS runner 上用 Compose Desktop
`packageDmg` 真出 DMG（`app/build.gradle.kts` 的 `macOS` 块：
bundleID `com.flinkvpn.desktop`、最低系统 11.0），并把随包
licenses/SBOM 校验进包：

- `macos/ci/stage-licenses.sh`：把 `release/licenses/` 的
  GPL-3.0 / Wintun / Lucide（ISC+MIT）/ Noto Sans SC OFL /
  THIRD_PARTY_NOTICES 暂存到 `app/resources/macos-<arch>/licenses/`，
  生成 SPDX 2.3 `sbom.spdx.json`（清单如实只列随包的 Lucide 图标
  与 Noto 字体；GPL/Wintun 文本为通知完整性随包，Windows 的
  Mihomo/Wintun 二进制不进 macOS 包），生成后回读校验。
- `macos/ci/verify-bundle.sh`：校验 .app 可执行文件、bundleID，
  且包内 licenses 与 `release/licenses/` 逐字节一致、SBOM 可解析。
  CI 对 app image 与 DMG 内挂载出的 .app 各验一遍。
- DMG 作为 7 天测试 artifact 上传，不是公开发布。

诚实边界：本批不做 Developer ID CA 签名、不做公证
（notarization），Gatekeeper 首次打开会警告；包内没有
PacketTunnel/引擎，不能当可用的 macOS VPN 客户端分发。
Windows MSI 同批补齐 Lucide/Noto 随包（`windows/ci/Stage-Engine.ps1`
暂存 + SBOM 条目 + CI 安装后校验清单）。

## SwiftUI 原生壳（macos/swiftui，2026-12-24）

Yi 定 Mac 用原生：SwiftUI 四页（首页/节点/账户/设置）+ 菜单栏，
通用包 arm64+x86_64，最低 macOS 13（2018 Intel 老 Mac 可装验 UI）。
2026-12-24 补齐：随包 Mihomo darwin v1.19.35（与 Windows 同钉版，
双架构哈希校验后 lipo 通用包）TUN 引擎、网页 PKCE 登录+订阅链接
登录（Keychain 存会话）、门户同步节点/套餐/用量、节点页/账户页/
设置页、菜单栏弹窗（状态/节点/开关/分流）、液态玻璃模拟
（macOS 13 无系统 Liquid Glass API，vibrancy+高光描边）、
外壳+圆角内容面板、左上原版 logo 与原版应用图标。
诚实边界：PacketTunnel entitlement 未获批，TUN 靠管理员授权启动
引擎（系统弹密码）；账号模式 Grant 设备密钥签发未移植，现走订阅
配置直连；邮箱密码 SRP 未移植。CI `macos-swiftui.yml` 出 .app
zip+dmg（ad-hoc 签名，未公证，Gatekeeper 首次打开会警告）。

菜单栏 F 图标（2026-12-25）：Mac 菜单栏对应 Windows 托盘，
规范是单色模板图标，Yi 已定单色版。专用资产由
`macos/swiftui/ci/make-menubar-icon.py` 从原版 `logo.png`
（256×256）按 alpha bbox (13,17)-(240,230) 紧裁 F 本体
（227×213，宽高比 1.066）后等比缩放生成（72×72，F 占画布
宽 90.3%、比例偏差 0.01%）：`MenuBarIconTemplate.png` 为
原版 alpha 通道的纯黑剪影，代码标 `isTemplate` + template
渲染，系统自动浅色菜单栏黑、深色菜单栏白。禁止
排版字母、禁止 AI 生成、禁止非等比拉伸。代码
`MenuBarExtra` label 用模板资产 +
`.aspectRatio(contentMode: .fit)` 锁比例（18pt），连接状态
保留单独绿色小圆点不遮 F，fallback 为原版 logo 同样
aspect-fit；Dock AppIcon 与导航 logo 不动。
