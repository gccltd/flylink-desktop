# 桌面客户端隔离后端开关（2026-12-20，Yi 批准）

> 依据 lucky 真机窗口报告（2026-12-20）：G2 不过——客户端登录/权益/
> 节点/grant 注册签发全写死生产、无隔离 origin 配置；helper
> grant-keys 覆盖 MSI 未接线；客户端 node_id 为本地 FNV 指纹，后端
> 按 server id/name 匹配恒 `NODE_NOT_ENTITLED`。本轮在统一整合版
> Draft PR #16 分支补齐三项，仍 Draft：未合并、未部署、未发布、
> 未在 lucky/Yi PC 安装。
>
> 追加（2026-12-20，Yi 放行）：隔离登录接线。后端隔离专用登录
> （proxy-gateway-minimal #1157 Draft，`POST /api/desktop/iso-login`，
> 仅隔离模式可用）已完成，客户端隔离模式登录改走 iso-login
> 测试账号，不再碰生产 Cognito（此前未设隔离 Cognito 时仍走
> 生产池的口径作废）。生产模式 Cognito 路径不变。

## 1. 客户端隔离 origin 开关

默认生产不变。隔离必须显式开启，配置只来自进程环境变量（启动前
设置，改后重启客户端）：

```powershell
$env:FLYLINK_ISOLATED_BACKEND = "1"
# 隔离后端 origin（示例为本地隔离实例端口，以实际实例为准）
$env:FLYLINK_ISOLATED_API_ORIGIN = "http://127.0.0.1:18787"
# 可选：订阅产物 origin（缺省 = API origin）
$env:FLYLINK_ISOLATED_SUBSCRIPTION_ORIGIN = "http://127.0.0.1:18787"
# 可选：隔离 Portal（缺省阻断 Portal 跳转，绝不打开生产 Portal）
$env:FLYLINK_ISOLATED_PORTAL_WEB_ORIGIN = "https://iso-web.gccwebos.com"
# 注意：不要设置任何 FLYLINK_ISOLATED_COGNITO_* —— 隔离登录走
# iso-login 测试账号，带 Cognito 变量会被 fail-closed 拒绝。
& "$env:ProgramFiles\FlyLink\FlyLink.exe"
```

自有子域形态：`FLYLINK_ISOLATED_API_ORIGIN=https://iso.gccwebos.com`。

覆盖面（同一开关、同一 origin 口径）：

| 面 | 隔离指向 |
|---|---|
| 登录 | 隔离后端 `POST /api/desktop/iso-login`（隔离测试用户名+密码，1 小时 token，无 refresh）；绝不走生产 Cognito，无 TOTP/注册/找回入口 |
| 权益/节点 | `PortalApi` → 隔离 API origin；路径用 Worker 直挂的 `/v1/me*`（生产 relay 的 `/api/read/v1/*`、`/api/write/v1/*` 在隔离 origin 上 404，2026-12-20 本地实例实测） |
| 订阅白名单 | 只允许隔离 origin（API + 可选订阅 origin）；生产 `sub.*` 被拒，http loopback 允许 |
| grant 注册/签发 | `GrantBackend`（`/api/desktop/devices/register`、`/api/desktop/grants`）→ 隔离 API origin |
| Portal 跳转 | 隔离 Portal origin；未配置则阻断并明说，不打开生产 Portal |
| 会话/设备缓存 | 按后端命名空间隔离（`FlyLink-isolated-<hash>` 目录、`device-isolated-<hash>.properties`），生产 refresh token / device_id 不进隔离后端，反之亦然；iso 会话不记住登录，重启/到期重新登录 |

校验与 fail-closed：

- origin 只允许 http(s) loopback 或 https FlyLink 自有域名
  （`*.flinkvpn.com` / `*.gccwebos.com`），无账号、无路径；与
  helper grant-keys 的 `ValidateKeysURL` 同口径。
- 出现任一 `FLYLINK_ISOLATED_*` 但没开 `FLYLINK_ISOLATED_BACKEND=1`、
  开了开关没给 API origin、origin 不合规、或带任何
  `FLYLINK_ISOLATED_COGNITO_*`（隔离登录只有 iso-login 一条路，
  不静默忽略）：客户端照常打开但**阻止登录与连接**，界面横幅 +
  日志明说原因，**绝不静默回退生产**。
- iso-login 失败口径：错用户名/错密码同为「隔离用户名或密码
  不正确」（后端 401 不可区分）；后端未开隔离登录（503）明说
  「隔离后端未开启隔离登录」，不误报账密错误。登录成功后同一
  Bearer token 走权益/节点（`/v1/me*`、订阅 generate）与
  grant 设备注册/签发（`/api/desktop/devices/register`、
  `/api/desktop/grants`），全部在隔离 origin 上。
- 隔离模式界面顶部常驻黄色横幅「隔离模式：后端 <origin>（非生产…）」，
  窗口标题/托盘带「（隔离模式）」，启动日志打
  `backend=ISOLATED api=... login=iso-login grantKeys=... namespace=...`。
  生产模式无横幅、标题不变。

## 2. node_id 口径（与后端 #1157 对齐）

后端 #1157 解析：`server.id == node_id || server.name == node_id`，
且先过 `isId` 形状 `^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$`。

- 本地选择记忆指纹（`NodeItem.id`，FNV）只在本机用，**永不发送**。
- 线上 `node_id` = `NodeItem.grantNodeId`：订阅产物带显式稳定 id
  （`x-flylink-node-id` / `node-id` / `node_id` / `id` 直接子键）
  时优先用它；否则用产物 name 原文（须过 isId，此时与
  `server.name` 匹配）。意图哈希与设备证明都用这个值。
- name 含中文/空格/emoji 等过不了 isId、产物又无稳定 id 时，
  `grantNodeId=null`：点连接在注册/provision/申请 Grant 之前就
  fail-closed，大白话说明该节点暂无法用于连接授权，不再发出必被
  `NODE_NOT_ENTITLED` 的请求。后端回 `NODE_NOT_ENTITLED` 也已映射
  大白话。
- 剩余后端缺口（不在本仓）：生产产物 name 是
  `subscriptionDisplayName` 别名时可能 ≠ `server.name`，且中文名过
  不了 isId——产物需带稳定 server id（客户端已优先读取），或后端
  放宽 isId 并按别名匹配。隔离窗口 seed 节点用 ASCII name
  （如 `iso-jp-01`）即可走通 name 口径。

## 3. MSI / helper grant-keys 接线

```powershell
msiexec /i FlyLink-0.1.0.msi /quiet `
  FLYLINK_GRANT_KEYS_URL=http://127.0.0.1:18787/api/desktop/grant-keys
```

- 公开 MSI 属性 `FLYLINK_GRANT_KEYS_URL`（Secure）→ immediate
  action 写 CustomActionData → deferred elevated action（
  `InstallServices` 后、`StartServices` 前）跑 helper
  `service apply-grant-keys-url "<url>"`。
- helper 先用既有 `provision.ValidateKeysURL` 校验（https 自有
  域名或 http loopback、路径固定 `/api/desktop/grant-keys`），
  通过才合并写入 `HKLM\SYSTEM\CurrentControlSet\Services\
  FlyLinkEngine` 的 `Environment` 多字符串（保留其它条目）；
  不合规直接安装失败回滚。不给属性 = 不写，helper 用生产
  grant-keys origin。
- 升级不带属性 = 旧服务先移除、覆盖随之清除，回到生产 origin。
  手动清除：`flylink-engine.exe service apply-grant-keys-url --clear`
  （管理员；服务重启后生效）。
- 客户端隔离 origin 与 MSI grant-keys 必须指向同一隔离后端：
  grant-keys URL = `$FLYLINK_ISOLATED_API_ORIGIN/api/desktop/grant-keys`。
  两边不一致时 helper 钉扎的钥与签发钥对不上，连接 fail-closed。
- 切换生产↔隔离时 helper provision 会按新 grant-keys 重新钉扎；
  若隔离钥与生产钥同 `key_id` 不同公钥点，钉扎连续性会拒绝
  （`PROVISION_KEY_PIN_MISMATCH`），需清 helper state 后重 provision。

## CI 证据（exact head）

- shared-core 单测：生产默认不变（不用 iso-login）、loopback/
  自有子域隔离（iso-login + 无 Cognito 身份）、隔离 Cognito 变量
  拒绝、未开开关/部分配置 fail-closed、非法 origin 拒绝、
  grantNodeId 口径与产物解析（含嵌套 id 不误认）。
- app 单测：隔离横幅、Portal 阻断、配置错误阻断登录；iso-login
  网关（本地 HTTP 服务：请求形状/1 小时 token/401 不可区分/503
  明说/畸形响应拒绝/生产配置拒绝发送/无 refresh 无 TOTP）；
  隔离登录全流程（iso token 进权益同步与 Grant 取 token、不记住
  登录、restore 不复活旧会话）。
- Go 单测：`apply-grant-keys-url` 参数解析、Environment 合并/清除。
- Windows MSI job：带 loopback 属性安装 → 服务 Environment 含
  `FLYLINK_GRANT_KEYS_URL=...` 且服务 running；升级不带属性 →
  覆盖清除；带 `https://evil.example/...` 安装 → 失败回滚、
  服务不残留。

## 未做 / 仍需窗口前置

隔离节点服务端启动与出口验证、Clash TUN 共存定版、lucky 本地
人配合、真机窗口 iso-login→权益/节点→grant 注册签发→真连全链
——仍按窗口报告清单另行备齐后重核再开窗。本轮未安装 lucky、
未真连、Kill Switch 未开、未改 Yi 账号节点。
