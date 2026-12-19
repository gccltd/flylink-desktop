# Wintun 建卡实机取证方案（POC-TUN-WIN-01 前置探针）

目标：在 Yi PC 隔离环境取得适配器创建/销毁、残留清零证据；不改生产
路由/DNS、不影响现有 Mihomo/Tailscale 适配器。

## 探针设计（windows/wintun-probe）

- 只做三件事：`WintunCreateAdapter("FlyLinkProbe","FlyLink",nil)` →
  `WintunGetAdapterLUID` 打印 → `WintunCloseAdapter`。
- 不启 session、不设 IP、不加路由、不改 DNS：无流量影响面。
- 需管理员权限 + 官方 wintun.dll（`WINTUN_DLL` 环境变量或 exe 同目录）。
  驱动 wintun.sys 由 wintun.dll 首次调用时安装（若缺失）；Yi PC 上
  2026-12-19 只读核查：`C:\Windows\System32\drivers\wintun.sys` 已存在
  （Mihomo 在用），探针不引入新驱动。
- dll 缺失退出码 3，与建卡失败（1）区分，不把缺 dll 写成建卡失败或
  通过。dll 来源只认官方 wintun.net 发行包并核 SHA-256 后使用；
  不从不明镜像取 dll 进 Yi PC。

## 取证步骤（实机）

1. 前置快照：`Get-NetAdapter` 全表 + `route print` 摘要 +
   `Get-DnsClientServerAddress` 摘要，存档。
2. 运行探针（可设 `FLYLINK_PROBE_HOLD_MS` 保持数秒以便中途快照）：
   记录 stdout（created name/luid、closed）与退出码。
3. 中途快照（hold 期间）：`Get-NetAdapter` 应多出 FlyLinkProbe 一行，
   其余适配器状态不变；路由/DNS 与前置一致。
4. 后置快照：探针退出后 `Get-NetAdapter` 与前置逐行一致，
   FlyLinkProbe 残留为 0；路由/DNS 不变。
5. 清理：删除探针 exe/dll 临时文件（隔离目录整目录可删）；
   不卸载 wintun.sys（Mihomo 在用，非本探针引入）。

## 判定与边界

- 通过 = 创建成功（LUID 非 0）+ 中途可见 + 关闭后残留 0 + 路由/DNS
  前后一致。
- 本探针只证建卡/销毁，不证 session 收发、路由/DNS 事务、Kill
  Switch、WFP、睡眠唤醒、卸载残留；那些是后续阶段，不得混称。
- CI 只编译探针（GOOS=windows 交叉构建），永不在 CI 运行建卡。
