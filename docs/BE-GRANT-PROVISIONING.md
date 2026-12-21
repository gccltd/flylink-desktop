# BE-GRANT-01 配置下发（helper provisioning）

> 整合 PR（#12 修复 + #13 客户端串联 + #14 helper 会话/#8 KS 门 +
> 本下发）。全部 Draft：未合并、未部署、未在 lucky 安装、未改
> 生产/路由/DNS、未改 Yi 账号节点。合同依据 contract v1
> （issuer `flylink-desktop-grant`、audience `windows` 单认、
> TTL 300s、21 字段、`expires_at_ms`）。

## 问题

#14 的 helper 靠环境变量拿 issuer/公钥文件/device_id/Mihomo/
Wintun 路径，客户端注册拿到 device_id 后没有任何路径写进
helper，装上即 `GRANT_NOT_CONFIGURED`；且客户端先要 Challenge
再注册，未配置时 Challenge 先被拒、注册永远走不到（死锁）。

## 下发路径（定版实现）

```text
点连接
→ hello+status（hello 回执带 provisioned 标志）
→ 设备注册（无缓存 device_id 时）：CNG 设备钥证明 → 后端
  POST /api/desktop/devices/register → {device_id, device_key_id}
  （客户端核对 device_key_id == sha256(x.y) 才接受）
→ helper.provisionChallenge（Named Pipe，SID 绑定会话内）：
  helper 发一次性 UUID + 32B nonce，expires_at_ms，180s
→ 客户端以设备私钥签 provision 证明（9 字段 canonical：
  v/purpose/platform/audience/device_id/device_key_id/
  challenge_id/challenge_nonce/issued_at_ms）
→ helper.provision {deviceId, deviceKeyId, devicePublicKeyX/Y,
  challengeId, challengeNonce, issuedAtMs, proofSignature}
  helper 侧校验：形状、device_key_id==sha256(x.y)、证明验签、
  Challenge 一次性（成败都消费）、issued_at ±5 分钟窗
→ helper 自己 HTTPS 拉 GET /api/desktop/grant-keys
  （固定 origin https://portal.gccwebos.com，TLS 为信任锚；
  重定向跨 host/降级拒绝，响应 64KiB 上限，严格字段）
→ 校验公钥集：issuer/audience 必须等于编译进 helper 的合同
  常量、1–8 把、P-256 在曲线上、status active/retired、
  至少一把 active 在有效窗、黑名单与发布集不交
→ 钉扎连续性：已钉扎 key_id 换公钥点 → 整集拒绝
  PROVISION_KEY_PIN_MISMATCH，旧状态不变
→ 先应用（换 verifier；CONNECTED/CONNECTING 中拒绝
  PROVISION_BUSY_CONNECTED；epoch 地板跨换钥保留），再原子
  持久化到 state dir/provision.json（0600，temp+rename）；
  持久化失败回滚应用，内存与磁盘不分叉
→ 回执 {provisioned, deviceId, keyIds, keySetHash, keysStale,
  mihomoPresent/Sha256/PinOk, wintunPresent/Sha256/PinOk, state}
→ grant.challenge（UUID session/challenge + 32B nonce +
  expires_at_ms）→ 申请 Grant → 分块递投影 → engine.start
```

每次连接都重新 provision：公钥轮换（新 active 加入、retired
过渡、blacklisted 摘除）与设备重绑无需重装；helper 重启从
`provision.json` 恢复，不靠环境变量。拉取失败但已有钉扎集时
用钉扎集继续并报 `keysStale=true`（Grant 申请本身仍需后端
在线）；无钉扎集时 fail-closed `PROVISION_KEYS_UNAVAILABLE`。
拉到但不合规的公钥集（issuer/audience 不符等）整集拒绝，不
静默回退钉扎集——那是合同漂移或 origin 异常信号。

## 安全边界

- **客户端不下发信任根**：issuer/audience/config_version 是
  helper 编译常量；公钥集由 helper 直连固定 origin 拉取，
  不经客户端转发。同用户进程即使能连管道（DACL 只放行目标
  SID+SYSTEM、拒 NETWORK/ANONYMOUS、拒远程客户端；生产
  Service 另开 `FLYLINK_REQUIRE_CLIENT_IDENTITY=1` 映像/签名
  矩阵），也无法塞入自签公钥伪造 Grant/配置。IPC 对
  provision 载荷严格未知字段拒绝（issuer/keys 夹带整单拒），
  通用守卫另拒 path/command/url/executable/shell 键。
- **device_id 绑定注册结果**：证明须由 device_key_id 对应
  私钥签出；伪造 device_id/钥对本身无用——Grant 仍须后端
  为已注册设备签发且 device_id/device_key_id 逐字一致
  （验签第 7 步）。换账号/换钥重绑只在未连接时接受并记日志
  （rebind 标志）；残余风险是同用户进程在身份矩阵未启用时
  可重绑/拒绝服务，不能伪造授权或配置。
- **Mihomo/Wintun 只认受控路径**：不经 IPC 下发。helper 按
  安装目录（`FLYLINK_INSTALL_DIR`，缺省 helper exe 同目录）
  固定文件名解析 `mihomo.exe` / `wintun.dll`；环境覆盖必须
  绝对路径、固定 basename、且在安装目录之内，否则启动拒绝。
  SHA-256 钉（`FLYLINK_MIHOMO_SHA256`/`FLYLINK_WINTUN_SHA256`）
  在每次启动/加载前校验；provisionStatus 只报存在性+哈希+
  钉是否吻合，不报客户端可控路径。二进制分发与 GPL 许可证
  仍是发布门，本轮不进仓、不分发。
- **环境变量降级为安装姿态 + 隔离 bootstrap**：issuer/keys
  文件/device 的 env 只在无持久化状态时作隔离测试 bootstrap，
  不写入 Service 注册表 Environment；生产 Service 必须走
  provision。`FLYLINK_GRANT_KEYS_URL` 仅安装者可设，校验为
  https FlyLink 域名或 http loopback（隔离后端），路径固定
  `/api/desktop/grant-keys`。
  MSI 接线（2026-12-20）：安装属性 `FLYLINK_GRANT_KEYS_URL=<url>`
  经 deferred elevated custom action 跑 helper
  `service apply-grant-keys-url`，校验后写入 FlyLinkEngine 服务
  Environment（StartServices 前）；不合规安装失败回滚，不给属性
  不写（生产 origin），升级不带属性清除覆盖。详见
  `docs/ISOLATED-BACKEND.md`。
- grant-keys 为公开接口（只发布公钥半边+黑名单 id）：客户端
  不把 access token 交给 helper；私钥永不出现在响应/日志。

## 错误类别（IPC）

`PROVISION_INVALID` / `PROVISION_PROOF_INVALID` /
`PROVISION_CHALLENGE_INVALID` / `PROVISION_KEYS_UNAVAILABLE` /
`PROVISION_KEYSET_INVALID` / `PROVISION_KEY_PIN_MISMATCH` /
`PROVISION_BUSY_CONNECTED` / `PROVISION_STORE_FAILED`。
客户端映射：keys 不可达 → 授权被拒（离线大白话）；旧 helper
无此类型 → 引擎服务未启动类（版本过旧）；其余 → 引擎服务
未启动类（授权配置未完成）。永不模拟已连接。

## 隔离验证（本轮证据）

- Go 单测：provision 钉扎/轮换/黑名单/离线回退/证明重放/
  URL 策略/loopback 拉取+跨 host 重定向拒绝；IPC 端到端
  合成账号/节点/测试钥：未配置拒绝 → provision → UUID
  Challenge+`expires_at_ms` → 21 字段 Grant 验签 → 假引擎
  CONNECTED → 连接中 reprovision 拒绝 → stop 无残留；
  受控路径任意执行拒绝。
- 后端 #1157：幂等重放投影哈希一致才返回（非确定性投影
  503）、轮换后以原 kid 重签，9 项测试。
- 未证：真实节点投影生成与归属校验、Mihomo 分发/许可证、
  Wintun 真机流量、连接中失效通道、lucky 实机（只隔离目录
  跑测试、不安装）、生产钥托管与 migration 上生产。
