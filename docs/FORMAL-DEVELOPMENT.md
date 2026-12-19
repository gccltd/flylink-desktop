# FlyLink Desktop 正式开发（2026-12-19 启动）

Yi 于 2026-12-19 批准推进桌面正式开发，并放行处理本仓库克隆。
批准解锁正式工程与 Windows MVP 开发；不解锁商业分发、许可证结论、
代码签名、Apple entitlement、Grant 后端上线、改 Android 或动生产。

## 模块布局

- `app/` — 正式 Compose Multiplatform 应用（common UI 状态提升、
  desktop 入口与 Named Pipe 传输/控制器、Android host 编译目标保持
  与移动端基线一致）。
- `shared-core/` — Shared Core 落点：连接状态机、IPC 合同与客户端、
  账号/订阅/节点/API 模型。抽取清单见 `docs/SHARED-CORE-EXTRACTION.md`；
  Android 迁移单独审批，不动 Android 本体。
- `windows/helper/` — 正式 flylink-engine（Go Named Pipe 服务端）。
- `windows/wintun-probe/` — Wintun 建卡隔离探针。
- `macos/` — macOS Swift Native Host 正式落点（后于 Windows MVP）。
- `poc/`、`contracts-poc/` — 隔离 POC 与合同测试台，保留为证据与
  回归基线，不作为正式代码直接转正。

## 顺序（不跳门）

1. 工程地基与 CI 基线（已合并 PR #1）：正式骨架、状态机、UI 外壳、
   三平台 CI。
2. 本轮：Compose UI 真实调用 Named Pipe（九项落代码/测试，台账
   `docs/NAMED-PIPE-NINE-ITEMS.md`）+ Shared Core 第一批抽取 +
   Wintun 建卡探针与取证方案（`docs/WINTUN-PROBE.md`）。
3. Windows MVP 后续：Service/权限隔离（Service 形态已落地，CI 在
   Windows runner 真跑 install/start/status/stop/uninstall；Yi PC
   实机安装未做、不擅自装）→ 路由/DNS/Kill Switch 事务（事务核心
   nettx 已落地：计划校验/顺序/回滚/崩溃恢复日志，见
   docs/NET-TX.md；真实 Windows 后端未接线、engine.start 仍拒绝）→
   DPAPI/CNG 正式 Store → 托盘/最小 UI
   → MSI（签名证书到位后，签名只留接口/配置形状）。
4. macOS：Swift Native Host + PacketTunnel 实测、Keychain、菜单栏；
   entitlement 未获批前不承诺分发。
5. 发布门：BE-GRANT-01、许可证/SBOM、Windows 签名、Apple 账号与
   entitlement。阻塞商业分发，不阻塞隔离开发。

## 已证 / 未证（不得混称）

已证（2026-12-18 Yi PC 实机）：phase2-win 真编真测、desktop-helper、
DPAPI、CNG ECDSA P-256、Job Object、Named Pipe + JVM 客户端。
本轮新增证据以 PR 的 CI 与实机记录为准（真管道集成测、Yi PC 记录）。
未证：Service 在 Yi PC 实机安装运行、受限令牌/AppContainer、WFP、
睡眠唤醒、卸载残留、安装包构建/签名、
商业分发。CI 绿不等于实机网络已证；UI 状态只认 helper 回执，
禁止模拟已连接。
