# MSI 自签名测试包（2026-12-19）

Yi 批准本线：CI 真构建 MSI 测试包。**这不是公开发布**：不合并即不算
上线，artifact 只作测试证据短期保留，不分发、不装到 Yi PC、不装到
lucky。许可证/SBOM 与 CA 签发代码签名证书仍是公开发布门。

## 本轮做了什么

- `app/build.gradle.kts` 打包配置：per-machine 安装（Program Files，
  app 要和 LocalSystem Service 对话，二进制不能放用户可写目录）、
  开始菜单组 `FlyLink`、桌面快捷方式、安装目录可选、固定
  `upgradeUuid = ae643e6f-8ce9-45ab-b282-5650b74d3bc3`（永不更换，
  换了就变成并排安装而不是原地升级）。
- 版本号可覆盖：默认 `0.1.0`，
  `./gradlew :app:packageMsi -Pflylink.packageVersion=0.1.1`
  供 CI 证明原地升级。
- CI 新 job `windows-msi`（windows-latest runner）：
  1. 构建 Go helper，暂存到 `app/resources/windows-x64/flylink-engine.exe`
     （经 `appResourcesRootDir` 捆进 MSI 的 app resources；二进制不入库）。
  2. `:app:packageMsi` 真构建 MSI（jpackage + WiX v3）。
  3. 签名接口（见下）：有 CI secret 才签，没有就明确跳过并写进 summary。
  4. 记录 MSI 文件名/大小/SHA-256，上传短期 artifact（7 天）。
  5. 只在 CI runner 上验证：静默安装 → 核 `FlyLink.exe` 与捆绑的
     `flylink-engine.exe` 落地、核 MSI **没有**注册 `FlyLinkEngine`
     Service → 构建 0.1.1 MSI 原地升级并核注册表 DisplayVersion →
     静默卸载并核 `FlyLink.exe` 已移除。安装/升级/卸载日志另传 artifact。

## 签名（接口已备，secret 待 Yi 拍板）

自签名证书已存 1Password gccltd.co 库 Secure Note
「FlyLink Desktop Code Signing (self-signed)」，CN=FlinkVPN Desktop
Code Signing，指纹 `DD8FF7A83D71D59C9BB393DF0596D550AF157BFB`，
到期 2029-12-19。PFX 与随机密码为 concealed 字段，值绝不进仓库、
日志或聊天。

CI 签名步骤只认两个 GitHub Actions secret（本轮**未创建**，等 Yi
拍板是否建、以及由谁在 lucky 屏幕前完成 1Password 授权取出后注入）：

- `FLYLINK_SIGNING_PFX_BASE64`：PFX 文件的 base64
- `FLYLINK_SIGNING_PFX_PASSWORD`：PFX 密码

secret 在位时 CI 用 signtool（SHA256 + 时间戳）签 MSI，并核
Authenticode 签名证书指纹必须等于上面指纹，不等即失败；PFX 只落
runner 临时文件、签完即删。secret 不在位时步骤明确打印
`SIGNING-SKIPPED`，MSI 为未签名测试包。

已知限制（如实）：

- 自签名 = SmartScreen 仍会警告「未知发布者」，只适合内部测试；
  公开发布必须换 CA 签发证书（OV/EV 或 Azure Trusted Signing 等）。
- 本轮只签 MSI 本体；MSI 内的 `FlyLink.exe` 与 `flylink-engine.exe`
  尚未单独签名（jpackage app image 签名是后续单独一步）。
- 升级验证用的 0.1.1 MSI 不签名（只验升级机制）。

## 开机启动 / 托盘 / Service 落点（只写设计，本轮不启用）

本轮 MSI **不**注册 Service、**不**写开机启动、**不**装托盘，
不在任何机器上启用/安装 Service，不改路由/DNS。后续落点设计：

- **Service**：`flylink-engine.exe` 已随 MSI 捆绑在 app resources。
  正式安装时由提权步骤执行既有动词
  `flylink-engine.exe service install`（LocalSystem、开机自启、崩溃
  自动重启，见 `windows/README.md`），卸载时先 `service stop` +
  `service uninstall` 再删文件。jpackage/Compose 的 MSI 没有原生
  Service 注册支持，这一步需要 WiX 自定义动作或独立提权安装器，
  单独评审、单独放行，不在本轮偷做。
- **开机启动（UI）**：UI 默认不自启；后续如需「登录后启动并最小化到
  托盘」，走当前用户 `HKCU\...\Run` 或开始菜单 Startup 快捷方式，
  由用户在设置里开关，安装器不默认写入。
- **托盘**：Compose Desktop `Tray` 落在 app desktopMain，与窗口关闭
  行为（关窗最小化到托盘 vs 退出）一起做，属 UI 线（PR #6 方向），
  本轮不碰 UI 代码。

## 未证 / 不得混称

- CI runner 安装/升级/卸载通过 ≠ Yi PC 实机通过；未装 Yi PC/lucky。
- MSI 构建成功 ≠ 可分发：许可证/SBOM、CA 证书、Service 注册、
  Wintun/WFP 实机、睡眠唤醒、卸载残留（注册表/日志/驱动）均未证。
- 引擎仍诚实 DISCONNECTED；装上 MSI 不等于能连 VPN。

## 整合版 UI 入包（2026-12-19 第三线，Draft）

本分支 = PR #10 整合版（概念 UI + 账户/订阅/节点，head `798e010`）
合并 PR #9 MSI 打包（head `03b9db8`），单独 Draft PR，不合并、
不部署、不发布。MSI 内 app 即 #10 整合版，不再是旧骨架 UI；
CI 装后核安装目录 jar 内的整合版标记
（`AccountController`/`DpapiSecureSessionStore`/`HttpPortalApi` 类 +
`art/shield.jpg` 等概念图资源），缺一即失败。artifact 名
`flylink-msi-test-integrated-ui-0.1.0`，保留 7 天，测试包。

Service：CI 新增用**安装目录里的捆绑 helper**真跑
`service install → start → status=running → stop → uninstall`
并核 SCM 无残留。**缺口如实**：MSI 本身仍不会在安装时自动注册
`FlyLinkEngine`（jpackage 无原生 Service 注册，需 WiX 自定义动作
或独立提权安装步骤，单独评审放行）；CI 证明的是捆绑二进制与动词
在安装位置可用，不等于用户装完自动有服务。lucky 真机安装须 Yi
另行点头，本轮只 CI；禁止在 Yi PC 安装/弹窗。

Kill Switch（PR #8）本轮**不纳入**：#8 WFP 后端尚未真机验证，
启用会阻断 100.64/10 覆盖网远程控制通道、无本地移除路径时有
失联风险；保持独立 Draft、默认不启用，待隔离真机窗口验证后再
决定是否随包。引擎仍诚实 `ENGINE_NOT_READY`/DISCONNECTED，
装上整合版 MSI 不等于能连 VPN（BE-GRANT-01 + 引擎会话未通）。
自签名仍是测试签名，SmartScreen 会警告未知发布者。

## 运行时模块 P0 修复 + 安装后启动验收（2026-12-19 独立验收后）

独立验收发现：MSI 内置 Java Runtime 只有 7 个模块，缺
`java.net.http`；账户系统（`HttpsCognitoAuthGateway`/`HttpPortalApi`，
在主窗口创建前初始化）依赖 `HttpClient`，装后首次启动会
`NoClassDefFoundError`。CI 当时只验安装/升级/卸载，所以全绿漏过。

修复与防再犯：

- `app/build.gradle.kts` 的 `nativeDistributions` 增加
  `modules("java.net.http")`。源码导入审计：其余 JDK 导入都在
  `java.base`/`java.desktop`，无 `java.sql`/`javax.*` 业务依赖
  （`javax.crypto` 在 `java.base`）。
- CI 新增 `windows/ci/Test-InstalledApp.ps1`（安装后、升级后各跑
  一次）：核运行时模块含 `java.net.http`；用 `jdeps` 审计全部
  app jar 的模块依赖必须是运行时镜像子集（仅 PKCS#11/smartcard
  两个反射可选模块白名单并注明理由），再缺任何模块 CI 直接失败；
  用 `windows/ci/CheckDesktopModules.java` 在打包模块集下解析
  账户/Portal 类；真启动安装目录 `FlyLink.exe`，核 `FlinkVPN`
  主窗口出现、保持响应、关窗正常退出（runner 预置
  `minimizeToTray=false`，产品默认仍是隐藏到托盘）。

仍存缺口：MSI 安装时仍不自动注册 `FlyLinkEngine` Service；
`FlyLink.exe`/`flylink-engine.exe` 本体未签名（只有 MSI 自签名）；
本包未包含 #12 账户稳定性修复、#13 连接逻辑、#8 Kill Switch；
lucky 真机安装仍须 Yi 另行点头，本轮不在 lucky 安装。

## 统一整合版（2026-12-20，Draft）

#15（BE-GRANT 整合）+ #11（MSI 整合 UI）合成统一版，四件落地：

1. **统一构建**：单一分支含账户修复、连接串联、引擎会话、
   Kill Switch 门（默认关）与 MSI 启动验收。
2. **Mihomo/Wintun 随包钉哈希**：`release/mihomo-pin.json`
   （v1.19.35 amd64-v1）与 `release/wintun-pin.json`（0.14.1）
   为评审清单，CI 按清单下载并双验 zip/内层哈希，改名进
   `Engine/`；helper 编译进同一钉值且 fail-closed（无钉/不符
   拒绝执行，状态如实报）。`licenses/` 随包 GPL-3.0 全文、
   Wintun 许可证、THIRD_PARTY_NOTICES 与 SPDX SBOM。内部测试包；
   对外分发前仍须对应源码镜像（GPL 6(d)）等发布门。
3. **MSI 自动注册 Service**：改自有 WiX MSI
   （`windows/ci/Build-Msi.ps1` 收割 app image），
   `ServiceInstall` 注册 FlyLinkEngine（LocalSystem、开机自启、
   崩溃重启），`ServiceControl` 安装启动、卸载停+移除；
   MajorUpgrade 原地升级（upgradeUuid 不变）。CI 验证安装后
   服务已注册且运行、升级后仍运行、卸载后无残留。
   Kill Switch 安装不启用，门保持关。
4. **程序本体签名**：CI 用既有自签名证书签 `FlyLink.exe` 与
   `flylink-engine.exe`（app image 阶段）及 MSI 本体，核指纹；
   Mihomo 不重签名（保官方哈希）。自签名仍触发 SmartScreen
   警告，正式发布需 CA/Azure 签名。

未证：lucky/Yi PC 实机安装与真流量、对应源码镜像、正式签名。
全部 Draft，不合并、不部署、不发布、不安装到真机。
