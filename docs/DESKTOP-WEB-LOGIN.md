# Desktop 网页登录回跳（在用户中心登录）

契约：2026-12-22 三仓契约（后端 / Portal / 桌面）。本仓只实现桌面端；
后端与 Portal 各自的 PR 合并、部署与 flag 开启都需 Yi 单独点头，
本 PR 不合并、不部署、不开 flag。

## 流程

1. 登录页点「在用户中心登录」：桌面生成 `state`（32B base64url）与
   PKCE verifier/challenge（S256），在 `127.0.0.1` 临时端口起
   loopback 监听（仅 `/callback`，5 分钟超时，单次，可取消），
   打开浏览器到
   `{portalWebOrigin}/#portal=desktop-login&state=..&challenge=..&port=..`。
2. Portal 未登录先走现有登录（保留参数），已登录显示确认页
   （账号邮箱 + 警告），用户点确认才调后端建一次性码，再跳
   `http://127.0.0.1:{port}/callback?code=..&state=..`。
3. 桌面校验 `state`（常量时间比较），回浏览器一个静态成功页
   （无脚本、无外链、不回显参数），关监听，然后
   `POST /api/write/v1/desktop-login/redeem {code, codeVerifier, state}`
   兑换后端自有桌面会话：access `fldt_<43 b64url>` 15 分钟、
   refresh `fldtr_<43 b64url>` 30 天轮换。**不传、不存任何
   Cognito token。**
4. 兑换后用 access 调 `/me` 确认账号一致，再走既有
   `finishSignIn`；`authKind=web` 随 refresh 一起存 DPAPI
   （`StoredSession` v2；v1 记录解码默认 `cognito`），记住登录
   默认开，与网页登录一致。

## 续期与退出

- 续期按 `authKind` 分发：`web` 走
  `POST /api/write/v1/desktop-login/refresh {refreshToken}` 轮换新对
  （旧 refresh 重用由后端撤销整个会话并 401，桌面落「登录已过期」）；
  `cognito` 走原 Cognito `REFRESH_TOKEN_AUTH`。两种 refresh
  绝不串发到对方端点。
- 退出：本地清理照旧，之后尽力
  `POST /api/write/v1/desktop-login/revoke {refreshToken}`
  （失败不挡本地退出）。账号切换、取消后迟到的兑换成功也会
  尽力撤销那个无人认领的会话。
- 密码变更 / 网页退出**不**自动撤销桌面会话：控制手段是 30 天
  上限、桌面退出撤销与 refresh 重用检测。

## 安全边界

- code / state / verifier / token 不进日志、不进 UI 状态；
  code 只经 loopback URL 走一次，state/challenge 只在 Portal
  URL 的 hash 里（Portal 入页即清址）。
- loopback 只绑 `127.0.0.1`、临时端口；state 不符或缺 code
  立即失败并关监听；无关路径 404 且不终止等待（有上限）。
- redeem/refresh/revoke 不带 Authorization、不带 cookie，
  body 里的码/refresh 本身就是凭据；响应 token 形状
  （`fldt_`/`fldtr_` + 43 位、access TTL）校验不过直接拒绝。
- 后端 flag `DESKTOP_WEB_LOGIN_ENABLED` 默认关：关时 redeem
  返回 503，桌面明示「网页登录暂未开启，请先用邮箱和密码登录」。
- 隔离模式（isolated）不启用网页登录：按钮不出现，控制器与
  网关双重拦截，绝不指向生产 Portal。

## 验收

- 单测：PKCE/state 形状与 Portal URL、loopback 成功/错 state/
  超时/取消、redeem/refresh/revoke 形状与无 Bearer、flag 关
  503 与 401 映射、隔离拒绝发送、控制器网页登录落
  `authKind=web`、恢复只走 web 续期、退出撤销、取消后迟到
  兑换撤销、`StoredSession` v1 兼容与 v2 round-trip。
- 截图：CI `DesktopRenderTest` 的 `login-web-waiting` 用例
  （等待浏览器确认态）随 ui-shots artifact 上传。
- 真机（合并/部署/开 flag 后，Yi 点头）：lucky 装包点网页登录
  → 浏览器确认 → 回桌面已登录、重启恢复、退出后 refresh 失效。
