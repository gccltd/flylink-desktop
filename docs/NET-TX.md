# 路由 / DNS / Kill Switch 事务（nettx）

状态：事务核心 + Windows 路由/DNS 后端 + WFP Kill Switch 后端已落地
（`windows/helper/internal/nettx`），engine session 已接入
（`internal/engine`，见 `docs/HELPER-SESSION.md`）：验签通过后按
旁路→隧道路由→DNS→Kill Switch 顺序 Apply、断开逆序 Revert。
Kill Switch 默认门关、尚未在实机启用验证过（见文末已证/未证
边界），验证前不得宣称已受 Kill Switch 保护。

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

Kill Switch 与日志互备：WFP 对象在动态 session 里，进程退出即被
BFE 自动删除，所以崩溃后新进程 `Recover` 时 `DisableKillSwitch`
无 session 可关、按成功处理，日志只驱动路由/DNS 拆除；同进程内
恢复则显式删过滤器/sublayer/provider 并关 session。

已知边界：若恰好在 SetDNS 成功、日志落盘之前崩溃，原 DNS 值
未记录，恢复时会把 DNS 清空（回到 DHCP 自动），不断网但不精确
恢复；后端接线时应评估先读原值再写入的顺序优化。

## Backend 接口与 Windows 实现

真实 OS 操作收敛在 `nettx.Backend` 接口后，每项必须可重试
（重复添加相同路由、删除不存在路由、重复关 Kill Switch 均为成功），
因为回滚与崩溃恢复会重放结果未知的步骤。Windows 实现：

- 路由（`backend_windows.go`）：IP Helper API
  `CreateIpForwardEntry2` / `DeleteIpForwardEntry2` /
  `GetIpForwardEntry2`（已存在/不存在分别按成功处理）；结构体
  布局与 netioapi.h 对齐并有尺寸单测。
- DNS（同上）：`GetInterfaceDnsSettings` /
  `SetInterfaceDnsSettings`（GUID 由接口索引转换；空列表恢复
  DHCP；接口已消失时按已清除处理，崩溃恢复不被残留日志卡死）。
- Kill Switch（`wfp_windows.go`，仅 windows/amd64；其它架构
  `ErrKillSwitchUnsupported` 失败关闭）：WFP 动态 session
  （`FWPM_SESSION_FLAG_DYNAMIC`）+ 固定 GUID 的 provider/sublayer
  （sublayer 权重 0xFFFF）+ ALE_AUTH_CONNECT_V4/V6 过滤器，全部在
  一个 WFP 事务里添加（失败 abort、无半成品）。Windows 防火墙
  block 规则优先于 allow，表达不了「全拦只放端点」；WFP 同
  sublayer 内按权重仲裁，高权重 permit 真正压过低权重 block。
  过滤器带 `CLEAR_ACTION_RIGHT`，本 sublayer 的决定对 ALE 出站
  授权为最终决定、不被低 sublayer（如防火墙规则）否决；入站与
  传输层不受影响。结构体布局与 fwpmtypes.h 对齐并有尺寸/偏移
  单测；规则计划是纯逻辑（`killswitch.go`），Linux CI 可测构造
  与校验，Windows CI 只编译+跑布局/翻译单测，**不在 CI 启用**。

### Kill Switch 规则（权重高→低，UINT8 权重区间 0–15）

| 权重 | 规则 | 理由 |
|---|---|---|
| 15 | permit 端点 /32（/128） | 隧道自身加密流量走物理网卡，只放主机路由、不放任何更宽公网段 |
| 14 | permit TUN 网卡（LUID，双栈） | 已被路由进隧道的流量；TUN 不承载的族永不匹配、仍被 block-all 覆盖 |
| 13 | permit 回环 127.0.0.0/8、::1/128 | 本机 IPC，不出机器 |
| 12 | permit DHCP（UDP 68→67、546→547） | 物理网卡续租；不放行租约到期、端点旁路路由随之失效 |
| 12 | permit NDP（ICMPv6 → fe80::/10、ff02::/16） | IPv6 邻居发现/路由请求，保 v6 端点可达（内核 NDP 可能不走 ALE，显式放行是双保险） |
| 11 | block DNS（UDP/TCP 53、853，双栈） | 堵 LAN DNS 泄漏：经 TUN（14）/回环（13）/端点（15）的 DNS 已先命中 permit，落到这里的是隧道外 DNS。非标准端口 DNS 与 443 上的 DoH 无法在此区分，仍受 block-all/LAN 约束 |
| 10 | permit LAN（仅 AllowLAN） | RFC1918、169.254/16、组播 224/4、广播、fe80::/10、fc00::/7、ff00::/8，保打印机/发现类流量；**不含 100.64/10**（CGNAT/overlay 不是 LAN，远程控制通道会被拦，见探针警告） |
| 0 | block 全部（双栈、无条件） | fail-closed；端点是 v4 时 v6 也不漏 |

启用前置条件（`BuildKillSwitchRules` 校验，失败即 Apply 回滚）：
开关已启用、端点是可用地址（非回环/组播/未指定）、`TunIfIndex > 0`
（没有 TUN 放行会把隧道数据面一起拦掉）。重复以相同配置启用按
成功处理；已启用时换配置启用报错且旧保护保持。拆除逐条删
过滤器→sublayer→provider→关 session；关 session 成功即权威拆除
（动态对象全删），失败才保留状态与日志待重试。
`KillSwitchResidue()` 按固定 GUID 向 BFE 查 provider/sublayer
是否残留，查不清时报错、不报干净。若固定 GUID 已被其它进程的
session 占用，启用会在事务里失败并回滚（不接管、不删除别人的
对象），先用残留检查定位。启用瞬间 BFE 会对已有出站连接做 ALE
重授权，不匹配 permit 的既有连接会被终止——这是 kill switch 的
预期行为，接线时 UI 须如实呈现。

## 隔离探针（nettx-probe）

`windows/helper/cmd/nettx-probe` 三种模式：`apply`（建卡→设
10.255.0.2/30→事务应用→逐条路由与 DNS 读回验证→短时持有→
拆除→残留零+日志清除）、`crash`（应用后挂起供强杀）、
`recover`（无卡按日志恢复）。端点默认文档地址 203.0.113.1、
Kill Switch 默认关，`FLYLINK_NETTX_KILL_SWITCH=1` 才启用并核对
应用时 session 在位、拆除/恢复后 BFE 残留零。分段默认路由在
持有期间会短暂捕获互联网流量进无 session 的适配器，Kill
Switch 持有期间更会拦掉除端点/TUN/回环/DHCP/LAN 外的出站
（含 100.64/10 overlay 远程控制通道），只在隔离窗口、且有本地
拆除路径时运行，不装 Service、不动生产。CI 只构建探针、从不
运行。验证通过前 UI 状态只认 helper 回执，不模拟已连接。

## 已证 / 未证边界（Kill Switch）

已证（CI + 本地）：规则计划构造/校验单测（Linux 可跑）、WFP
结构体尺寸/偏移与规则→FWPM_FILTER0 翻译单测（Windows CI 跑）、
windows/amd64 交叉 vet/build、事务顺序/回滚/日志恢复既有单测。

未证：从未在实机启用过 WFP 过滤器——BFE 是否接受全部过滤器、
真实流量是否按权重仲裁（端点通、隧道通、其余断、DNS 不漏）、
强杀进程后动态对象是否清零、与 Windows 防火墙/杀软 sublayer 的
相互作用，均待隔离实机探针（文档地址端点、事后残留清零并核对
路由/DNS/默认路由不变）后才能宣称。入站方向（ALE_AUTH_RECV_ACCEPT）
不在本开关范围；engine session 接入不等于 Kill Switch 已真机
验证，本后端仍不构成「已受保护」证据。
