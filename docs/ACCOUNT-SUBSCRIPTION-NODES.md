# Phase 6：Windows 账户、订阅及节点接入

> 整合说明：本分支已与另一条线整合为 Draft，见
> `docs/WINDOWS-UI-ACCOUNT-INTEGRATION.md`；下文为原分支记录，
> 与整合后行为冲突处以整合说明为准。

独立 Draft（分支 `feat/windows-account-subscription`），不合并、不部署、
不发布。与 PR #6（UI 概念稿，`feat/windows-ui-concept`）互不触碰：
本分支只从 `main` 出发，UI 是功能面最小实现，等 UI 线验收后合流。

## API 核查结论（2026-12-19，只读）

核查对象：`FlyLink-com/proxy-gateway-minimal`（后端读代理白名单）、
`gccltd/flylink-web-portal`（Portal）、`gccltd/gccwebos-mobile`、
`FlyLink-com/gccwebos-android`（原生客户端）。结论：账户体系可真接，
无需新后端接口。

| 能力 | 真实接口 | 证据 |
|---|---|---|
| 登录 | Cognito（ap-northeast-1 池）：bootstrap 客户端 `USER_PASSWORD_AUTH` 首登（令牌丢弃）→ 主客户端 SRP；`SOFTWARE_TOKEN_MFA` 挑战 | Portal `portal-cognito-auth.ts`、Android `CognitoAuth.kt` 两处一致 |
| 登录确认 | `GET /api/read/v1/me`（Bearer access token），`account.status=active` | Portal `cognitoSessionFromToken`、Android `sessionResponse` |
| 订阅 | `GET /api/read/v1/me/entitlements` + `GET /api/read/v1/me/usage`，按 `entitlementId` 关联用量 | Portal `fetchCurrentState` |
| 节点交付 | `GET /api/read/v1/me/subscription/requests` 取已存 `subscriptionUrl`；无则 `POST /api/write/v1/me/subscription/generate {planId, clientTarget:"clash"}` 生成 | Android `FormalBackend` / `PortalTransport` |
| 节点列表 | 下载订阅产物（仅 `sub.flinkvpn.com` / `sub.gccwebos.com`），解析 Clash YAML `proxies:` | Android `SafeProxyConfig`（支持 ss/vless/hysteria2/tuic） |
| API 源 | `https://portal.gccwebos.com`（原生客户端源） | Android `productionRepository` |
| 商业入口 | `https://web.flinkvpn.com/#portal=marketplace|wallet|orders|redeem|referrals`，注册 `/web/register/` | Portal `portal-browser-session.ts` VIEWS、`portal-entry.ts` |
| 退出 | **无已验证的原生服务端注销端点**，退出为本地清理 | Android `PortalRepository` 明确注明 |

订阅字段口径与 Portal 一致：`plan`（monthly_basic=基础月付、
monthly_plus=标准月付、yearly=年度套餐、trial=7 天订阅）、`status`、
`validFrom/validUntil`、`trafficLimitBytes`（0=不限量）、`maxDevices`；
用量 `totalBytes/lastObservedAt`，无用量行 = 暂无数据（不显示为 0）。

## 已实现

- 邮箱密码登录（SRP，密码不落盘、不进日志/UI 状态，提交后清空输入框）、
  TOTP 动态验证码、登录状态恢复（refresh token 续期 + `/me` 确认）、
  会话过期（401 刷新重试一次，失败清存储并明示“登录已过期”）、退出
  （本地清理：存储、节点偏好、内存缓存全清，在途同步以代际计数作废）、
  记住登录开关（关 = 不持久化任何令牌）。
- 安全存储：Windows DPAPI（`CryptProtectData`，当前用户范围、禁止 UI、
  应用熵）经 JNA 调用 crypt32，密文落 `%APPDATA%\FlyLink\*.dpapi`，
  原子写；损坏/异用户密文 fail-closed 删除。非 Windows 无明文兜底：
  内存会话 + UI 明示“安全存储接入中，重启需重新登录”。
- 真实订阅：套餐名/状态（生效/到期/耗尽/停用/未生效/暂无）/总/已用/
  剩余/有效期/用量更新时间/设备数/同步状态与上次同步时间；无套餐、
  过期、耗尽均诚实呈现。
- 真实节点：获取/展示/搜索（名称/协议）/选择/记忆（稳定指纹，跨排序
  不失效）/失效处理（记住的节点消失时明示并切到可用节点）/手动同步/
  收藏/最近使用；服务通知节点与不支持协议不可选并标注；无示例节点。
- 商业入口跳转 Portal：购买/续费、充值、订单、礼品卡、邀请；
  注册/忘记密码 P1 走 Portal 链接。
- 日志脱敏工具（Bearer/凭据键值/已知密钥）+ 账户代码不记录请求体。

## 未实现 / 未证（不得混称）

- 未用真实账号跑通生产登录/订阅/节点（需 Yi 本人账号实测；CI 只证
  编译与逻辑测试）。SRP 数学与 Android 同源移植，但未经生产验证。
- DPAPI 未在 Yi PC 实机验证；Windows CI runner 跑真实往返测试，
  非 Windows 上该测试跳过（跳过不是证据）。
- macOS Keychain 未接（内存会话诚实降级）。
- 选节点不等于连接：引擎授权（BE-GRANT-01）与配置下发是后续阶段，
  连接状态仍只认 helper 回执，不模拟已连接。
- 注册/邮箱验证/忘记密码未做原生流程，走 Portal（P1）。
- 服务端注销不存在，退出只清本机；refresh token 在服务端仍有效至
  过期（30 天），与 Android 现行行为一致。
- 延迟测速、节点地区图标等属 UI 线（PR #6）范围，本分支未做。

## 测试

- `shared-core` commonTest：订阅状态机、用量关联、交付选择、Clash/
  URI 节点解析、选择失效对账、搜索、会话/偏好序列化（无密码字段）、
  脱敏、日期/流量格式化、Portal 深链。
- `app` desktopTest：控制器登录/记住开关/TOTP/退出清理/过期恢复/
  网络失败保留会话/401 刷新重试/账号切换清偏好/无套餐空状态；
  DPAPI 往返（Windows 真跑）与损坏密文 fail-closed。
