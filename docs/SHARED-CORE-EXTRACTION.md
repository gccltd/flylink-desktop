# Shared Core 抽取清单与第一批抽取（2026-12-19）

架构基线 R1.2.2 推荐三仓（gccwebos-android 保持、flylink-shared-core
唯一权威、flylink-desktop 组合根）。正式开发第一批先在 desktop 仓内建
`:shared-core` KMP 模块作为落点与验证场；独立仓拆分、Android 迁移均
单独审批，不在本批范围、不动 Android 本体。

## 第一批已抽取（本轮代码）

| 模块 | 落点 | 来源 | 平台依赖 | 测试 |
|---|---|---|---|---|
| 连接状态机 | `shared-core/.../ConnectionState.kt` | app 外壳（无行为变更迁移） | 无 | commonTest 全量保留 |
| IPC 合同（Envelope/白名单/超时/错误码） | `shared-core/.../ipc/EngineIpc.kt` | 04-ipc-contracts + POC contract 模型评审采纳 | 无 | commonTest |
| IPC 客户端（hello/身份/请求ID/超时/重连/版本/非法/重放） | `shared-core/.../ipc/EngineIpcClient.kt` | 新增正式实现 | 传输接口注入（Win Named Pipe 在 app desktopMain） | commonTest 假传输逐项 + Win 真管道集成测 |
| JSON 编解码（有界） | `shared-core/.../ipc/Json.kt` | 新增（不引序列化框架） | 无 | 往返/畸形/超长 |
| 账号模型（脱敏邮箱） | `shared-core/.../domain/Models.kt` | 门户/Admin 概念形状 | 无 | commonTest |
| 订阅模型（剩余/用量比/可用判定） | 同上 | 同上（不硬编码套餐价目，价目是服务端数据） | 无 | commonTest |
| 节点模型与默认选择（启用+vless 优先+自有优先） | 同上 | Admin/订阅既有口径 | 无 | commonTest |
| API 错误与大白话文案 | 同上 | 门户错误码形状 | 无 | commonTest |

构建目标：desktop JVM + Android host（与移动端基线一致的编译目标，
仅证明可编译/可测，不等于 Android 已迁移）。CI 三平台跑
`:shared-core:desktopTest :shared-core:testAndroidHostTest`。

## 后续批次清单（未抽，逐项标注）

| 模块 | 来源 | 平台依赖 | 前置/风险 |
|---|---|---|---|
| 账号 API 客户端（登录/注册/邮箱验证） | 门户/移动端 API 形状 | HTTP 客户端选型、令牌存储（Win DPAPI/CNG、mac Keychain、Android Keystore 各自实现） | 令牌存储接口先行；不碰 Android 本体 |
| 订阅/订单/礼品卡 API | 门户 | 同上 | 支付链路不在桌面首版范围，单独裁决 |
| 节点订阅拉取与解析（自有+三方） | 控制面订阅格式 | 解析纯逻辑可共享；计量口径：三方不计量（既有裁决） | 订阅格式合同先冻结 |
| 连接 Grant 客户端 | contracts/connection-grant-v1 | 设备密钥（CNG/Keychain） | BE-GRANT-01 BLOCKED，测试桩不等于服务端授权 |
| 引擎配置投影（桌面 TUN 配置校验） | poc winsec ValidateDesktopTunConfig | 无（纯校验） | 随 engine.start 接入时采纳评审 |
| 更新/版本检查 | 新增 | 平台安装器差异 | 签名/分发门之后 |

## Android 非回归要求

- 本批及后续桌面抽取不修改 gccwebos-android 任何业务/UI/VPN
  Service/JNI/Gradle/CI/签名发布。
- Android 迁移（S-18）单独审批；迁移时以 shared-core commonTest 为
  行为基线，Android 侧须有自己的回归证据，不以桌面 CI 代替。
- shared-core 禁止引入 Android/Windows/macOS API；平台能力一律接口
  注入（传输、令牌存储、设备密钥）。
