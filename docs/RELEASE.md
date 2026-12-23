# FlinkVPN Desktop 发版（GitHub Release）

Yi 2026-12-23 定：先指纹白名单发 Release，同时办 Certum OV 正式签名。

## 版本定版

- 首个 Release 为 **v0.1.0**：沿用仓库现有版本体系——
  `FlinkAppVersion`（App.kt）与 `packageVersion` 默认值
  （app/build.gradle.kts）均为 `0.1.0`，MSI 文件名
  `FlinkVPN-0.1.0.msi`，tag 与三者一致。
- MSI 带 `AllowSameVersionUpgrades`，同为 0.1.0 的旧测试包
  可被原地重装升级，不双装。
- 下一版起递增（如 0.1.1）：先把上面两处版本号同步改掉、
  写 `docs/release-notes/vX.Y.Z.md`，合并后打 tag
  `vX.Y.Z` 推送，Release 工作流自动构建发布。已装旧版
  的「下载更新」胶囊届时会出现。

## 应用内验签（双认）

下载 → SHA-256 对 Release 资产 digest → Authenticode 验签
→ 才启动 msiexec；任一不过删除下载件、不安装。

验签双认（`signatureAccepted`，UpdateChecker.kt）：

1. **Valid**：CA 正式证书（Certum OV 到位后）链受信任且
   哈希匹配，任何签名者可过；
2. **指纹白名单**：自签名证书链不受信任（Windows 状态为
   NotTrusted 或 UnknownError；真包在 CI runner 实测为
   UnknownError，PR #76），且签名者指纹等于钉入应用的
   `DD8FF7A83D71D59C9BB393DF0596D550AF157BFB`
   （与 CI 签名后断言的指纹同一值，到期 2029-12-19）。

`HashMismatch`（签后被篡改）即使指纹对也拒绝；
`NotSigned` / `Incompatible` / 读不到一律拒绝。正式 OV
证书到位后换 CI 签名密钥即可，应用无需改代码；白名单
届时可保留或移除，另行决定。

## 发布流程

`.github/workflows/release.yml`：推送 `vX.Y.Z` tag 触发，
Windows runner 上构建 app image → 签 FlyLink.exe /
flylink-engine.exe → WiX 打 MSI（ProductName / 快捷方式 /
卸载列表均为 FlinkVPN，UpgradeCode 不变）→ 核 MSI 元数据
→ 签 MSI → 双认规则验真包 → 生成
`FlinkVPN-X.Y.Z.msi.sha256` → 发布 GitHub Release
（MSI + 校验文件，说明取 `docs/release-notes/vX.Y.Z.md`）。

- 签名密钥只在 GitHub Actions secrets
  （`FLYLINK_SIGNING_PFX_BASE64` /
  `FLYLINK_SIGNING_PFX_PASSWORD`），不进仓库 / Release；
  Release 工作流缺密钥直接失败，绝不发未签名包。
- tag 版本与应用内版本 / packageVersion / 发布说明任一
  对不上，构建在打包前失败。
- 自签名期间 SmartScreen 可能警告「未知发布者」，发布
  说明中已明示；正式 OV 办理中。

## 红线

- 生产签发（M6）不随发版擅开，正式节点不擅连；连接
  开放以服务端签发单独放行为准。
- 不在 Yi 本人 PC 弹窗验收；lucky 装包验收走既有放行
  路径，不改道重试被系统拦截的步骤。
