# Windows helper / service（正式落点）

正式 Windows 特权引擎（Named Pipe IPC、Wintun、路由/DNS/Kill Switch
事务、DPAPI/CNG Store、Service 权限隔离）落在此目录。

## 现状（2026-12-19 本轮）

- `helper/` — 正式 flylink-engine（Go）：真 Named Pipe 服务端
  （CreateNamedPipeW + SDDL DACL 只放行 SYSTEM 与目标用户 SID、
  PIPE_REJECT_REMOTE_CLIENTS）、客户端身份收集（PID/SID/会话/完整性/
  映像/创建时间，SID 绑定恒强制）、IPC-01 分发（hello 服务端会话、
  白名单、去重/重放、配置分块上传 SHA 校验）。真实会话已接
  （M3+M4 骨架，见 `docs/HELPER-SESSION.md`）：Grant 九步验签
  （ES256）、Mihomo 子进程（stdin 配置、健康检查、崩溃拉起）、
  TUN、路由/DNS/Kill Switch 事务（Kill Switch 最后开最先关、
  默认门关未真机启用）；无 Grant 拒 GRANT_INVALID、未配置拒
  GRANT_NOT_CONFIGURED（provision 后 live 配置）、验签不过拒对应
  类别，永不模拟已连接。Mihomo/Wintun 只认安装目录受控路径。
  两种形态：控制台进程（开发/E2E）与 Windows Service
  `FlyLinkEngine`（LocalSystem、开机自启、崩溃自动重启）。
  固定动词 `flylink-engine service install|uninstall|start|stop|status`
  （需提权 shell，程序不自提权；Grant 配置经 helper.provision 下发
  并持久化 state 目录，见 docs/BE-GRANT-PROVISIONING.md；安装姿态
  以白名单写入服务注册表 Environment，含管道用户 SID——SYSTEM
  形态下默认用户会变 SYSTEM，必须显式持久化；dev 放宽
  FLYLINK_PIPE_ALLOW_NETWORK_LOGON 永不持久化）。SCM 启动时自动识别
  服务形态；停止信号可中断管道 accept/会话等待。管道 DACL 不因
  SYSTEM 形态放宽，仍只放行 SYSTEM + 目标用户 SID。
  受限令牌/AppContainer、DPAPI/CNG 正式 Store 未做。
  nettx 路由/DNS Windows 后端已接（IP Helper），WFP Kill Switch
  后端已接（动态 session、只放端点/TUN/回环/DHCP/NDP/可选 LAN、
  堵隧道外 DNS、其余双栈 block；未实机启用验证），隔离探针
  `helper/cmd/nettx-probe`（apply/crash/recover，Kill Switch 需
  `FLYLINK_NETTX_KILL_SWITCH=1` 才启用），见 `docs/NET-TX.md`。
- `wintun-probe/` — Wintun 建卡/销毁隔离探针（不启 session、不设 IP、
  不动路由/DNS）。取证方案见 `docs/WINTUN-PROBE.md`。
- Compose UI 已真实调用 Named Pipe（app desktopMain
  NamedPipeTransport + EngineController），状态只认 helper 回执。
  九项逐项台账见 `docs/NAMED-PIPE-NINE-ITEMS.md`。
- `poc/engine-helper` 保留为证据/回归基线；正式代码为评审后重写
  采纳，不直接转正 POC 文件。

## 下一步

路由/DNS + WFP Kill Switch 隔离实机验证 → DPAPI/CNG 正式
Store → 托盘/最小 UI。MSI 自签名测试包已落 CI
（`docs/MSI-TEST-PACKAGE.md`；统一整合版在 CI runner 安装验证并
自动注册 FlyLinkEngine Service，Kill Switch 默认关；
公开发布仍需 CA 证书）。
