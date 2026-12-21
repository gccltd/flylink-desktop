# Named Pipe 九项台账（POC-IPC-WIN-01 / WINDOWS-POC-GATE §1.1）

调用链：Compose Desktop JVM 进程 → `NamedPipeTransport`
（RandomAccessFile 打开 `\\.\pipe\flylink-engine-v1`，2026-12-18 Yi PC
已证路径的正式化）→ `windows/helper` flylink-engine（CreateNamedPipeW
+ SDDL DACL）。桥接层即 JVM 文件 API，无 JNA/FFM；版本：Kotlin 2.3.10 /
Compose Multiplatform 1.11.1 / JDK 17 / Go helper（go.mod 1.23）。

状态口径：代码落地 + 自动化测试 ≠ 实机九项全过。下表逐项写清落点与
证据等级；未证项不宣称。

| # | 项 | 落点 | 证据 | 未证/缺口 |
|---|---|---|---|---|
| 1 | 连接（hello/会话/白名单往返/失败不假连） | EngineIpcClient.connect + helper dispatch；UI 状态只认回执 | commonTest；Win CI 真管道集成测；Yi PC 实机（本轮记录见 PR） | — |
| 2 | 双向身份 | 客户端验 hello 回执 service=flylink-engine+协议版本，冒充管道拒；helper 收集客户端 PID/SID/会话/完整性/映像/创建时间，SID 绑定恒强制，完整矩阵 Authorize() 纯逻辑+单测 | commonTest 冒充拒；Go 单测矩阵；真管道日志含双侧 PID/SID | 映像签名/Authenticode 收集未做（签名是发布门）；完整矩阵强制需 FLYLINK_REQUIRE_CLIENT_IDENTITY=1 + 签名构建，dev 模式只强制 SID 绑定并逐连接打日志 |
| 3 | ACL/SID | PipeSDDL：拒 NU/AN、放行 SY+目标用户 SID、PIPE_REJECT_REMOTE_CLIENTS；ValidateSDDL 拒 Everyone/AuthUsers/Users | Go 单测；真管道以该 SDDL 建管（日志回读 sddl）；2026-12-19 Yi PC 实证：SSH 会话令牌含 NETWORK 组（whoami /groups），被 NU 拒 ACE 挡住自家客户端——真实交互 UI 令牌为 INTERACTIVE 不受影响；dev/CI 用 FLYLINK_PIPE_ALLOW_NETWORK_LOGON=1 显式放宽并打日志，生产 Service 不得设置 | 其他用户/低完整性/未授权组实机全拒未逐项演练（需第二账号/低完整性进程样本） |
| 4 | 请求 ID | 客户端 e<epoch>-<seq> 唯一、响应 id/type/session 三重对应校验；helper (epoch,id) 去重返回首结果 | commonTest 唯一/错配拒；Go 单测去重 | 并发乱序：客户端单飞设计（同一连接一个在途请求），并发多连接未演练 |
| 5 | 超时 | 分类型有界超时；超时关通道+会话失效，迟到帧随通道丢弃 | commonTest 超时失效；传输层 Future 硬界 | 实机慢 helper 迟到帧演练未做 |
| 6 | 断连重连 | 断开 bump epoch、服务端新会话；旧会话帧重连后 IPC_UNAUTHORIZED | commonTest + Go 单测 + 真管道重连会话轮换 | JVM 崩溃/Service 重启后重鉴权实机演练未做（Service 本体未建） |
| 7 | 版本 | hello 协商 supported 含 v1；v≠1 帧双侧拒 | commonTest + Go 单测 | 合同降级路径未设计（v2 不存在） |
| 8 | 非法命令 | 白名单（含 helper.provision*）外/畸形/超长/path·command·cmd·url·executable·shell 键双侧拒、无副作用；provision 未知字段（issuer/keys 夹带）整单拒 | commonTest（非法帧不进管道）+ Go 单测 | — |
| 9 | 重放 | 同会话重复 id 返回首结果不重执行；重连后捕获帧会话不符拒；重复响应 id 客户端拒 | commonTest + Go 单测 | Service 重启后重放（Service 未建）；engine.start 执行计数恒 0（引擎未接） |

## 诚实状态边界

- engine.start：无 Grant → GRANT_INVALID；helper 未配置
  Grant/引擎 → GRANT_NOT_CONFIGURED；Grant 验签不过 → 对应拒绝
  类别；全过且隧道/事务成功才回 CONNECTED。helper 永不报告模拟
  CONNECTED，UI 永不显示假已连接。见 `docs/HELPER-SESSION.md`。
- helper 当前是用户态进程形态，不是 Windows Service；Service
  安装/卸载、日常零 UAC、崩溃自恢复、受限令牌/AppContainer、WFP
  均未做，不得宣称。
- 日常连接/断开零 UAC：当前形态不触发 UAC（同用户管道），但这不
  等于 Service 形态已证。
