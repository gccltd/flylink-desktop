# 路由 / DNS / Kill Switch 事务（nettx）

状态：事务核心 + Windows 路由/DNS 后端已落地
（`windows/helper/internal/nettx`，IP Helper API）；Kill Switch 的
WFP 后端未做，`EnableKillSwitch` 明确报错、Apply 回滚，不假装
受保护。`engine.start` 仍拒绝 `ENGINE_NOT_READY`（Grant/引擎
session 未接），后端目前只由隔离探针 `cmd/nettx-probe` 调用，
验证前不得宣称可连接。

## 为什么先做事务核心

改路由/DNS/防火墙是桌面 VPN 最容易把用户机器弄断网的部分：
顺序错、回滚不全、进程崩溃后残留，都会让用户断网且自救困难。
所以先把顺序、回滚、崩溃恢复做成可测的纯逻辑，再接真实 OS 操作。

## 顺序（Apply）

1. **端点旁路主机路由**：服务器 IP 的 /32（或 /128）经原网关/原网卡。
   没有它，隧道会把自己的端点流量也送进隧道，自我黑洞。计划校验
   强制：隧道路由覆盖默认路由时旁路路由必填、必须是端点主机路由、
   且不能走隧道网卡。
2. **隧道路由**：分段默认路由 `0.0.0.0/1` + `128.0.0.0/1`
   （双栈时加 `::/1` + `8000::/1`），经 TUN 网卡。分段默认不覆盖
   系统原默认路由，拆除时不影响原路由表。
3. **DNS**：在 TUN 网卡上设置 DNS 服务器，记录原值以便精确恢复。
   端点解析必须在事务之前完成，事务内不做 DNS 解析。
4. **Kill Switch 最后启用**：fail-closed 防火墙，且必须放行端点，
   否则会切断它要保护的隧道（校验强制）。

## 回滚与拆除（Revert）

严格逆序：先关 Kill Switch（拆除流量不被拦）→ 恢复 DNS →
删隧道路由 → 最后删旁路路由。任一步失败，Apply 自动逆序回滚
已完成步骤；Revert 可重复调用（幂等）。

## 崩溃恢复（Journal + Recover）

每步执行**之前**先把计划与已应用步骤写入日志文件（JSON、原子
写、0600）。helper 崩溃或被杀后，下次启动必须先调用 `Recover`
按日志逆序拆除，再接受 `engine.start`，避免路由/DNS/Kill Switch
残留。日志损坏时 Recover 报错拒绝猜测，不静默放行。

已知边界：若恰好在 SetDNS 成功、日志落盘之前崩溃，原 DNS 值
未记录，恢复时会把 DNS 清空（回到 DHCP 自动），不断网但不精确
恢复；后端接线时应评估先读原值再写入的顺序优化。

## Backend 接口与 Windows 实现

真实 OS 操作收敛在 `nettx.Backend` 接口后，每项必须可重试
（重复添加相同路由、删除不存在路由、重复关 Kill Switch 均为成功），
因为回滚与崩溃恢复会重放结果未知的步骤。Windows 实现
（`backend_windows.go`）：

- 路由：IP Helper API `CreateIpForwardEntry2` /
  `DeleteIpForwardEntry2` / `GetIpForwardEntry2`（已存在/不存在
  分别按成功处理）；结构体布局与 netioapi.h 对齐并有尺寸单测。
- DNS：`GetInterfaceDnsSettings` / `SetInterfaceDnsSettings`
  （GUID 由接口索引转换；空列表恢复 DHCP；接口已消失时按已清除
  处理，崩溃恢复不被残留日志卡死）。
- Kill Switch：**未实现**。Windows 防火墙 block 规则优先于 allow，
  表达不了「全拦只放端点」，必须走 WFP 动态会话过滤器（进程退出
  自动清除，与日志恢复互备）；在此之前 `EnableKillSwitch` 返回
  `ErrKillSwitchUnsupported` 触发回滚。

## 隔离探针（nettx-probe）

`windows/helper/cmd/nettx-probe` 三种模式：`apply`（建卡→设
10.255.0.2/30→事务应用→逐条路由与 DNS 读回验证→短时持有→
拆除→残留零+日志清除）、`crash`（应用后挂起供强杀）、
`recover`（无卡按日志恢复）。端点默认文档地址 203.0.113.1、
Kill Switch 关；分段默认路由在持有期间会短暂捕获互联网流量进
无 session 的适配器，只在隔离窗口运行，不装 Service、不动生产。
验证通过前 UI 状态只认 helper 回执，不模拟已连接。
