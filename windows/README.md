# Windows helper / service（正式落点）

正式 Windows 特权引擎（Named Pipe IPC、Wintun、路由/DNS/Kill Switch
事务、DPAPI/CNG Store、Service 权限隔离）落在此目录。

现状：`poc/engine-helper`（Go）已在 Yi PC 实机验证 helper 运行、
DPAPI、CNG、Job Object、Named Pipe + JVM 客户端；Wintun 建卡尚无
可核验证据。POC 代码采纳进正式目录前须经正式评审（IPC 合同九项、
SDDL、受限令牌/AppContainer、WFP、卸载残留），不直接转正。

下一步：Compose UI 真实调用 Named Pipe 九项验收，然后 Wintun 建卡
实机取证（隔离环境、清理残留、不改生产路由/DNS）。
