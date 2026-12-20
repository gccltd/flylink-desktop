# BE-GRANT-01 桌面客户端串联（M2）

> 基线：PR #10 head `798e010`。本分支单独 Draft，不改 #6–#10 本身。
> Yi 2026-12-19 20:15 PST 拍板 10 项全按推荐（ES256、签发随附配置
> 投影、设备上限同池、离线 fail-closed、软件钥登记等级 D6 等）。
> 后端合同（子线 1）定版前按方案接口开发；对接点集中在
> `grant/GrantBackend.kt` 与 `grant/GrantModels.kt` 的
> CONTRACT-ALIGN 标注处，合同文件出现后只对齐字段名/错误码。

## 连接链（EngineController 状态机）

```text
点连接
→ hello+status 查引擎服务（不在 → 「引擎服务未启动」，不提示换节点）
→ 已 CONNECTED 回执 → 采纳为已连接（按钮变断开）
→ grant.challenge 向 helper 要 Challenge（CSPRNG 三 ID，客户端校验
  nonce 为 32 字节，旧确定性序号 nonce 判服务版本过旧）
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

## 后端接口（方案定版前形状，CONTRACT-ALIGN）

| 接口 | 请求要点 | 响应 |
|---|---|---|
| `POST /api/desktop/devices/register` | 登录 Bearer + 公钥 JWK + key_grade + 9 字段证明签名 | `{device_id}` |
| `POST /api/desktop/grants` | Bearer + Idempotency-Key + device_id + Challenge 三 ID + config_hash + node_id/mode + 设备证明签名 | `{grant, config_projection(base64), expires_at_ms}` |

- 读响应兼容 snake_case/camelCase；错误体 `{error:{code}}` 或
  `{code}`，已知码映射大白话，未知码保留原码不猜。
- `config_hash` 现为连接意图哈希（node+mode）。若合同定版为投影
  字节哈希，须由后端随 Grant 返回投影哈希供 helper 校验——客户端
  在收到投影前算不出投影哈希（见 GrantModels 标注）。

## helper 侧（同 PR，连接链文件）

- `grant.challenge` 重写：CSPRNG 三 ID（session_id/challenge_id/
  32 字节 challenge_nonce）+ `expires_at_ms`（2 分钟），内存登记。
- `engine.start`  presented challenge 一次性消费：不符/已消费 →
  `CHALLENGE_INVALID`，过期 → `CHALLENGE_EXPIRED`。Grant 九步验签
  仍属 M3，本 PR 不冒充已验签；引擎未接时仍诚实
  `ENGINE_NOT_READY`，绝不模拟 CONNECTED。
- `config.abort` 同时清 staged 副本（断开/回滚清理）。

## 并行线冲突标注

- 第一线（#10 的 11 项异常）：本 PR 只在 `AccountController.kt`
  加了一个只读 token 出口 `accessTokenForDesktopGrant()`（纯新增）；
  未改 `App.kt`（其默认 note 旧文案留待第一线/合并时统一）、
  `ConnectionState.kt`、`AccountModels.kt`、`DpapiSecureStore.kt`。
- 第三线（MSI 接新 UI）：本 PR 未改 MSI/打包文件；`Main.kt` 接线
  与第三线同文件时以本 PR 的 Grant 接线为准合并。
- 合并顺序建议：#10 为基线 → 第一线异常修复 → 本 PR（M2）→
  第三线 MSI（#11）→ #8/#9 按方案依次并入，#6/#7 关闭。

## 未证项

- 后端合同未定版：字段名/错误码/投影哈希口径待子线 1 文件对齐，
  未对真实/隔离后端联调。
- CNG 设备钥未在 lucky 真机验证（Windows CI 跑 create/sign/verify/
  delete；TPM 在 lucky 上是否可用、grade 登记结果待实机）。
- helper 仍 `ENGINE_NOT_READY`：真实隧道（M3）、路由/DNS/Kill
  Switch（M4）、MSI 注册 Service（M5）不在本 PR；lucky 上点连接
  的预期结果是走到授权/递交后以「节点故障：引擎尚未就绪」回滚，
  或在后端未上线时以「授权被拒」呈现——都不会假装已连接。
- 未改 Yi 账号/节点选择；桌面 GUI/真机只在 lucky。
