# BE-GRANT-01 桌面客户端串联（M2）

> 原 PR #13 已与 #12/#14 整合为单一整合分支（Draft）。
> Yi 2026-12-19 20:15 PST 拍板 10 项全按推荐（ES256、签发随附配置
> 投影、设备上限同池、离线 fail-closed、软件钥登记等级 D6 等）。
> 合同 v1 已定版；配置下发见 `docs/BE-GRANT-PROVISIONING.md`。

## 连接链（EngineController 状态机）

```text
点连接
→ hello+status 查引擎服务（不在 → 「引擎服务未启动」，不提示换节点）
→ 已 CONNECTED 回执 → 采纳为已连接（按钮变断开）
→ 设备注册（无缓存时）→ helper.provision 下发注册结果
  （设备钥证明；helper 自拉 grant-keys 钉扎，见 provisioning 文档）
→ grant.challenge 向 helper 要 Challenge（UUID 三 ID +
  expires_at_ms，客户端校验 UUID 形状/32 字节 nonce/未过期，
  ch-/sess- 旧式 ID 判服务版本过旧）
→ 设备钥（CNG P-256 不可导出，TPM 优先、软件钥登记 grade）签名
  设备证明 → 后端申请 Grant + 配置投影
  （拒绝透传大白话：到期/耗尽/设备超限/未注册/账号停用/登录失效/
    离线 fail-closed；未注册自动重注册一次并换新 Challenge 重试）
→ 配置投影分块经 Named Pipe 递 helper（config.begin/chunk/commit，
  SHA-256 由 helper 校验；本地副本递交后立即清零）
→ engine.start(Grant + challenge_id/nonce)
→ 只有 CONNECTED 回执才显示已连接；无回执/拒绝/超时回滚未连接，
  并按三类说明：引擎服务未启动 / 授权被拒 / 节点故障
断开 → engine.stop → 等 DISCONNECTED 回执才显示未连接 → 清本地副本
换节点再连接 = 新 Challenge + 新 Grant + 新幂等键（每次连接都是）
```

## 设备钥

- Windows CNG（ncrypt.dll，JNA）：`Microsoft Platform Crypto
  Provider`（TPM）优先，失败回退软件钥并以 `key_grade=software`
  登记（D6）；`ECDSA_P256`，Export Policy=0 不可导出，持久化名
  `FlyLink-DeviceKey-v1`，签名在 CNG 内完成（ES256 原始 r||s）。
- 注册证明 9 字段全覆盖签名（v/platform/audience/alg/key_grade/
  public_key_x/public_key_y/client_nonce/issued_at_ms）。
- `device_id` 不是凭证：每次申请 Grant 都带设备私钥签名，证明绑定
  device_id + Challenge 三 ID + config_hash + node/mode + 幂等键。
- device_id 缓存于 `~/.flylink/device.properties`（含钥指纹，换钥
  自动重注册）；Grant 原文不缓存、不进日志、不进 toString；配置
  投影只在内存 ByteArray，递交后清零，不落盘明文。

## 后端接口（合同 v1）

| 接口 | 请求要点 | 响应 |
|---|---|---|
| `POST /api/desktop/devices/register` | 登录 Bearer + 公钥 JWK + key_grade + 9 字段证明签名 | `{device_id}` |
| `POST /api/desktop/grants` | Bearer + Idempotency-Key + device_id + Challenge 三 ID + config_hash + node_id/mode + 设备证明签名 | `{grant, config_projection(base64), expires_at_ms}` |

- 读响应兼容 snake_case/camelCase；错误体 `{error:{code}}` 或
  `{code}`，已知码映射大白话，未知码保留原码不猜。
- node_id 口径（2026-12-20 与后端 #1157 对齐）：发送订阅产物
  显式稳定 id 或过 isId 的 name 原文（`NodeItem.grantNodeId`），
  本地 FNV 选择指纹永不发送；无可用标识的节点连接前 fail-closed。
  隔离 origin 开关见 `docs/ISOLATED-BACKEND.md`。
- 请求 `config_hash` 为连接意图哈希（node+mode）；Grant 内
  `config_hash` 为投影确切字节 SHA-256，helper 自算核对。

## helper 侧（整合后）

- Challenge 保留 #14 实现：UUID session/challenge + 32 字节
  nonce + `expires_at_ms`；#13 自带 `ch-`/`sess-` 实现已删除
  （后端 isUuid 必拒）。
- `engine.start` 携带 challenge_id/nonce 仅兼容，helper 忽略并
  内部消费自己的 Challenge（九步验签第 6 步）。
- `config.abort` 同时清 staged 副本（断开/回滚清理）。
- 配置下发 `helper.provision*` 见 BE-GRANT-PROVISIONING.md。

## 整合说明

整合分支同时含 #12（账号稳定修复）、#13（本客户端串联）、
#14（helper 会话，含 #8 KS 门）。唯一同文件冲突
`windows/helper/internal/ipc/ipc.go`(+test) 按 #14 解决；
#11 MSI 线并行未动其分支。

## 未证项

- 未对真实后端联调：后端仍隔离签发（#1157 Draft，未部署），
  真实节点投影/归属校验未做。
- CNG 设备钥未在 lucky 真机验证（Windows CI 跑 create/sign/verify/
  delete；TPM 在 lucky 上是否可用、grade 登记结果待实机）。
- 真实流量未证：Mihomo 分发/许可证、Wintun 真机、Kill Switch
  真机启用、连接中失效通道不在本轮；都不会假装已连接。
- 未改 Yi 账号/节点选择；桌面 GUI/真机只在 lucky。
