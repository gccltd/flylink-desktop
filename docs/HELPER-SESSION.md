# Windows helper 真实会话（M3+M4 骨架，BE-GRANT-01 子线 3/3）

状态：Draft，未合并、未部署、未发布。原 PR #14（基线 #8）已与
#12/#13 整合为单一整合分支，配置下发见
`docs/BE-GRANT-PROVISIONING.md`。Yi 已拍板 10 项全按推荐
（2026-12-19 20:15 PST）。

## 结论先行

`ENGINE_NOT_READY` 占位已消除。helper 现在有真实会话链：发
Challenge → 九步验签 → Mihomo 子进程（配置走 stdin）→ TUN 接口 →
路由/DNS/Kill Switch 事务（Kill Switch 最后开、最先关）→ 回执
CONNECTED；断开逆序恢复。没配 Grant/引擎时诚实拒
`GRANT_NOT_CONFIGURED`，无 Grant 拒 `GRANT_INVALID`，Grant 不过拒
对应类别，永不模拟已连接。

**本轮未证（明示）**：Kill Switch 真机启用（会挡 100.64/10 远程
通道，本轮只做代码接入 + 隔离逻辑验证，开关默认关）、休眠唤醒与
换网的真机行为、隔离节点真实流量（无测试账号/节点可用，未跑）、
Wintun 会话真机收发。已证范围见文末。

## 验签九步（`internal/grant`，ES256）

字段集与 `contracts-poc/grant-core.mjs` 的 GRANT_FIELDS 对齐（21
字段）；POC 的 EdDSA 是未定版候选，D1 定版 ES256 后本验签只认
ES256。九步任一不过即拒并回类别（IPC error code）：

| 步 | 检查 | 拒绝类别 |
|---|---|---|
| 1 | 严格解析：≤8KiB、三段、重复键/未知字段/缺字段、字段形状、schema/format | `GRANT_MALFORMED` |
| 2 | `alg=ES256`、`typ=FLGRANT`、kid 受信任且在有效窗、`key_id` 一致 | `GRANT_ALG_REJECTED` / `GRANT_UNKNOWN_KEY` |
| 3 | ES256 签名（raw r‖s、低 s、r/s 范围） | `GRANT_SIGNATURE_INVALID` |
| 4 | issuer=`flylink-desktop-grant`、audience=`windows`（单认） | `GRANT_ISSUER_MISMATCH` / `GRANT_AUDIENCE_MISMATCH` |
| 5 | 时间窗：issued≤nbf≤exp、TTL≤300s、skew 60s、未生效/过期 | `GRANT_TIME_INVALID` / `GRANT_NOT_YET_VALID` / `GRANT_EXPIRED` |
| 6 | Challenge 三元组绑定、未过期、未消费 | `GRANT_CHALLENGE_MISMATCH` / `_EXPIRED` / `_REPLAY` |
| 7 | device_id/device_key_id 与 helper 钉死设备一致 | `GRANT_DEVICE_MISMATCH` |
| 8 | config_hash = 暂存配置字节的 SHA-256（helper 自己算）、config_version | `GRANT_CONFIG_MISMATCH` |
| 9 | 三 scope epoch 不回滚、grant_id 一次性消费（原子临界区） | `GRANT_REVOKED_EPOCH` / `GRANT_CHALLENGE_REPLAY` |

- Challenge 由 helper CSPRNG 生成（session_id/challenge_id UUID +
  32B nonce，180s），`grant.challenge` 回三元组+`expires_at_ms`；
  只有最新一个有效，成功验签才消费，拒绝不烧 Challenge。
  `engine.start` 携带的 challenge_id/nonce 仅兼容接收、helper
  忽略（内部消费自己的 Challenge）。
- epoch 地板持久化到 state 目录 `grant-epochs.json`（只存数字，
  不存 Grant/配置/凭据），重启不回滚；持久化失败拒绝启动。
- 公钥集由 helper 直连固定 origin 拉 `grant-keys` 并钉扎/轮换
  （provisioning，见 BE-GRANT-PROVISIONING.md）；env 公钥文件只
  作隔离 bootstrap。audience 已收敛单认 `windows`。

## 配置投影（D2，只进内存）

暂存配置是 JSON 投影 v1，`config_hash` 覆盖其确切字节：

```json
{"version":1,"endpoint":"203.0.113.7","dns":["1.1.1.1"],
 "tun":{"name":"FlyLinkTun","mode":"engine","address4":"172.19.0.1/30","mtu":1400},
 "killSwitch":false,"allowLan":true,
 "engineConfig":"<Mihomo YAML，含 tun device=FlyLinkTun 且 auto-route: false>"}
```

- 投影先解析校验、后消费 Grant（格式错不烧 Challenge）。
- `engineConfig` 经 stdin 递给 Mihomo（`-f -`），不落盘、不进
  argv；controller 地址/密钥走 `CLASH_OVERRIDE_*` 环境变量，不进
  进程列表。暂存字节在启动成功/断开/客户端断开时清零。
- Mihomo 每会话 home 目录在 state 目录下
  （`engine-session-*`），停止时删除，崩溃残留启动时清理。
- 引擎日志经脱敏（password/uuid/token/Bearer/URL 凭据/会话密钥）
  才进 helper 日志；Grant 原文与配置永不进日志。

## Mihomo 子进程（`internal/engine/proc.go`）

- 二进制只认安装目录受控路径 `mihomo.exe`（不搜 PATH、不经 IPC
  下发；env 覆盖须在安装目录内且固定 basename），可选
  `FLYLINK_MIHOMO_SHA256` 哈希钉死，每次启动前校验。Wintun 同理
  （`wintun.dll` + `FLYLINK_WINTUN_SHA256`，加载前校验）。
- **GPL-3.0 红线**：Mihomo 二进制不进仓、不随包分发；许可证审查
  未过只许内测。内测取用须记录来源/版本/SHA-256（见下「隔离
  验证」清单），与钉死哈希一致才启动。
- 健康检查：回环随机端口 external-controller `/version` +
  每会话随机密钥（Bearer），超时/进程先死即失败回滚。
- 崩溃拉起：CONNECTED 中进程意外退出，路由/DNS/Kill Switch 保持
  （fail-closed 不裸奔），原地重启至多 2 次；适配器索引变了则重建
  事务；重启耗尽逆序全拆、状态 FAILED+类别，不留半连接。

## Wintun 数据面（`internal/wintun` + engine 模式）

两种模式，投影 `tun.mode` 选：

- `engine`（默认，真实路径）：Mihomo TUN 入站建 Wintun 卡
  （device 名钉死），helper 等接口出现、记索引、管路由/DNS/Kill
  Switch；停止后等卡消失，残留即报错。`auto-route: false` 强制
  校验，防引擎与事务双写路由表。
- `helper`：helper 自建卡+session（`WintunCreateAdapter`/
  `StartSession`/收发环/MTU 经 IP Helper `SetIpInterfaceEntry`/
  地址经 `CreateUnicastIpAddressEntry`/残卡清理
  `CleanupStaleAdapter`），包泵逻辑平台无关并单测（MTU 超限丢弃
  计数、不截断）。原版 Mihomo 无外部包流接口，无 packet sink 时
  Open 诚实拒 `TUN_MODE_UNSUPPORTED`，不假装数据面通。

## 路由/DNS/Kill Switch 接入顺序

沿用 #4/#5 事务：旁路主机路由（端点钉原网关，`GetBestRoute2`
发现）→ 分段默认路由进隧道 → DNS 指隧道 → Kill Switch（#8 WFP
规则）最后开；断开 Kill Switch 最先关 → DNS 恢复 → 路由恢复 →
停引擎 → 拆卡 → 销毁配置。任一步失败逆序回滚；journal 先写后做，
启动 `Recover` 自愈，恢复失败则 `engine.start` 拒
`RECOVERY_REQUIRED`。

**WFP 运维门**：`FLYLINK_ALLOW_KILL_SWITCH` 默认开（≠`0`），管全部
WFP——Kill Switch 与常开 DNS 防泄漏 guard。门开时 guard 每连接武装
（不受用户断网保护开关控制）；投影要求 Kill Switch 时一并武装。
`=0` 是运维紧急关停：不装任何 WFP，投影要求 Kill Switch 时整单拒
`KILL_SWITCH_NOT_ENABLED`（不烧 Challenge），guard 未武装在日志明示
且状态 `dnsGuardArmed=false`，绝不静默假装有保护。Windows 非 amd64
WFP 后端不支持：门开时连接在 WFP 步 fail-closed 回滚，须设 `=0`
才能连（明确无 DNS 防泄漏）。

## 五种恢复情形

| 情形 | 机制 | 本轮证据 |
|---|---|---|
| 正常断开 | `engine.stop` 逆序恢复 | 隔离单测：顺序断言+残留为零+journal 清 |
| 引擎崩溃 | watcher 原地重启（≤2）/耗尽全拆 FAILED | 隔离单测：重启保路由/KS、耗尽残留为零 |
| 客户端被杀 | 管道断开 → `Stop(client-disconnect)` | 隔离单测 + IPC Disconnect 接线 |
| helper 崩溃 | journal + 启动 Recover + 残留/残卡清理 | 隔离单测：journal 恢复残留为零、二次 Recover 无-op |
| 休眠唤醒 | `HandleWake` 健康+TUN 复核、网关复核 | 逻辑单测（健康会话不掉）；**真机未证** |
| 换网 | `HandleNetworkChange` 旁路路由先加后删+journal 更新 | 逻辑单测（抓到并修了 teardown 删旧旁路的 bug）；**真机未证** |

休眠/换网的 Windows 事件源（电源广播/`NotifyIpInterfaceChange`）
尚未接线到 `HandleWake`/`HandleNetworkChange`，属真机轮工作。

## helper 配置（环境变量，服务安装时白名单持久化）

`FLYLINK_GRANT_ISSUER`、`FLYLINK_GRANT_KEYS_FILE`、
`FLYLINK_DEVICE_ID`、`FLYLINK_DEVICE_KEY_ID`、
`FLYLINK_CONFIG_VERSION`（可选）、`FLYLINK_MIHOMO_PATH`、
`FLYLINK_MIHOMO_SHA256`（可选）、`FLYLINK_WINTUN_DLL`、
`FLYLINK_STATE_DIR`（默认 `%ProgramData%\FlyLinkEngine`）、
`FLYLINK_ALLOW_KILL_SWITCH`（默认开，`=0` 关全部 WFP 含 DNS guard）。配置不全时 helper 照常
答 hello/status，start 拒 `GRANT_NOT_CONFIGURED` 并在日志写明缺项。

## 隔离验证（lucky 窗口清单，本轮未执行）

只用测试账号/节点，不碰真实订阅流量；禁止 Yi PC 弹窗；Kill
Switch 本轮不启用。执行前记录 Mihomo 来源/版本/SHA-256 并钉死。

1. 备齐：隔离后端签发 + Mihomo 内测二进制（记哈希，放安装目录）
   + 官方 wintun.dll（同目录）。
2. 启 helper（控制台，Kill Switch 门关），客户端走注册 →
   provision → challenge → 申请 Grant+投影 → 分块递配置 →
   `engine.start`。
3. 验：回执 CONNECTED 后查 TUN 卡/分段路由/DNS/旁路路由；
   测试节点真实流量通（出口 IP 为测试节点）；断开后路由/DNS
   与连接前逐项一致、卡消失、state 目录无会话残留。
4. 验拒绝类：过期/错设备/错配置 Grant 各拒对应类别且网络零改动。
5. 强杀 helper 后重启：journal Recover 后残留为零。
6. 全程记录证据（命令输出+残留核对），Kill Switch/休眠/换网
   另开窗口，不在本清单内宣称。

## 已证 / 未证

已证（隔离/CI）：验签拒绝类全覆盖（23 类子测+重放/epoch/轮换/
高 s/重复键）、事务顺序与每步回滚、崩溃重启与耗尽、客户端断开、
journal 恢复残留为零、换网旁路迁移、Mihomo 子进程 stdin 配置/
健康/日志脱敏/哈希钉死（假引擎）、包泵 MTU、windows/amd64
交叉 vet/build。

未证：真实 Mihomo+Wintun 真机流量、Kill Switch 真机拦截、
休眠唤醒/换网真机、helper 模式包泵真机收发、MTU/地址 IP Helper
调用真机效果、真实节点投影与流量、连接中失效通道。
