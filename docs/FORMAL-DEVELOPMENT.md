# FlyLink Desktop 正式开发（2026-12-19 启动）

Yi 于 2026-12-19 批准推进桌面正式开发，并放行处理本仓库克隆。
批准解锁正式工程与 Windows MVP 开发；不解锁商业分发、许可证结论、
代码签名、Apple entitlement、Grant 后端上线、改 Android 或动生产。

## 模块布局

- `app/` — 正式 Compose Multiplatform 应用（common UI + 连接状态机，
  desktop 入口，Android host 编译目标保持与移动端基线一致）。
- `windows/` — Windows helper/service 正式落点（见目录内 README，
  POC 采纳须经评审，不直接转正）。
- `macos/` — macOS Swift Native Host 正式落点（后于 Windows MVP）。
- `poc/`、`contracts-poc/` — 隔离 POC 与合同测试台，保留为证据与
  回归基线，不作为正式代码直接转正。

## 顺序（不跳门）

1. 工程地基与 CI 基线（本轮）：正式骨架、状态机、UI 外壳、三平台 CI。
2. Shared Core 抽取：账号/订阅/节点/API/连接状态机平台无关逻辑；
   Android 迁移单独审批，不阻塞桌面。
3. Windows MVP：Compose UI 真实调用 Named Pipe 九项 → Wintun 建卡
   实机证据 → Service/权限隔离 → 路由/DNS/Kill Switch 事务 →
   DPAPI/CNG 正式 Store → 托盘/最小 UI → MSI（签名证书到位后）。
4. macOS：Swift Native Host + PacketTunnel 实测、Keychain、菜单栏；
   entitlement 未获批前不承诺分发。
5. 发布门：BE-GRANT-01、许可证/SBOM、Windows 签名、Apple 账号与
   entitlement。阻塞商业分发，不阻塞隔离开发。

## 已证 / 未证（不得混称）

已证（2026-12-18 Yi PC 实机）：phase2-win 真编真测、desktop-helper、
DPAPI、CNG ECDSA P-256、Job Object、Named Pipe + JVM 客户端。
未证：Wintun 建卡、Compose UI 本体实机运行、受限令牌/AppContainer、
WFP、Service/零 UAC、睡眠唤醒、卸载残留。CI 绿不等于实机网络已证；
UI 在引擎接入前保持诚实未连接状态，禁止模拟已连接。
