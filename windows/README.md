# Windows helper / service（正式落点）

正式 Windows 特权引擎（Named Pipe IPC、Wintun、路由/DNS/Kill Switch
事务、DPAPI/CNG Store、Service 权限隔离）落在此目录。

## 现状（2026-12-19 本轮）

- `helper/` — 正式 flylink-engine（Go）：真 Named Pipe 服务端
  （CreateNamedPipeW + SDDL DACL 只放行 SYSTEM 与目标用户 SID、
  PIPE_REJECT_REMOTE_CLIENTS）、客户端身份收集（PID/SID/会话/完整性/
  映像/创建时间，SID 绑定恒强制）、IPC-01 分发（hello 服务端会话、
  白名单、去重/重放、配置分块上传 SHA 校验）。引擎未接：
  engine.start 无 Grant 拒 GRANT_INVALID、有 Grant 拒
  ENGINE_NOT_READY，状态恒诚实 DISCONNECTED，永不模拟已连接。
  当前是用户态进程形态，不是 Windows Service；Service 安装/卸载、
  受限令牌/AppContainer、WFP、DPAPI/CNG 正式 Store 未做。
- `wintun-probe/` — Wintun 建卡/销毁隔离探针（不启 session、不设 IP、
  不动路由/DNS）。取证方案见 `docs/WINTUN-PROBE.md`。
- Compose UI 已真实调用 Named Pipe（app desktopMain
  NamedPipeTransport + EngineController），状态只认 helper 回执。
  九项逐项台账见 `docs/NAMED-PIPE-NINE-ITEMS.md`。
- `poc/engine-helper` 保留为证据/回归基线；正式代码为评审后重写
  采纳，不直接转正 POC 文件。

## 下一步

Wintun 建卡实机证据 → Service/权限隔离 → 路由/DNS/Kill Switch 事务
→ DPAPI/CNG 正式 Store → 托盘/最小 UI → MSI（签名证书到位后；
签名只留配置形状，不实际签名分发）。
