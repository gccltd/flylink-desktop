# 分流设置（Split Routing）— 后端规则引擎

状态：**后端引擎已落地，UI 未动、未接线。** 概念图
`workspace/flinkvpn-split-concept-20261221/`（分流设置页：全局模式 /
规则模式 / 自动分流 + 规则列表）仍待 Yi 确认；确认前不改任何界面，
也不改变现有连接行为（`ConnectIntent.mode` 仍为 `"default"`）。

## 落地了什么

| 层 | 位置 | 内容 |
|---|---|---|
| 规则引擎 | `shared-core/.../routing/`（Kotlin common） | 模式语义、默认规则集、校验/归一化、首命中评估、Mihomo 投影、设置 JSON 编解码 |
| 入站校验 | `windows/helper/internal/routing/`（Go） | helper 解析投影时校验 `engineConfig` 的 `rules:` 块与可选 `splitMode` 字段，坏规则在消费 Grant **之前**以 `CONFIG_PROJECTION_INVALID` 拒绝 |
| 状态回执 | helper `Status.splitMode` | 投影带了模式时回执可见（纯观测，执法靠 rules 本身） |

## 三种模式语义

- **全局模式 `global`**：全部流量走节点。投影为单条 `MATCH,PROXY`。
  故意不用 Mihomo 原生 `mode: global`——它走 GLOBAL 选择器，默认
  选中可能是 DIRECT，会静默直连泄漏；`mode: rule` + 显式 MATCH
  不会漂移。局域网流量在全局模式下也进隧道（与概念图「全部流量
  走节点」一致）；节点端点本身的旁路主机路由是路由层事务，不受
  规则影响。
- **规则模式 `rule`**：只按用户规则列表顺序首命中，未命中走兜底
  （默认走节点，概念图「其余流量（兜底）」行）。列表原样尊重，
  包括关掉局域网直连行。默认列表即概念图五行的原子展开：国内
  域名/服务直连、Google·YouTube·ChatGPT 走节点、局域网直连、
  国内 IP 段（GeoIP 行默认关，见下）、兜底走节点。
- **自动分流 `auto`（推荐）**：国内直连、国外代理，自动判断。
  顺序：① 局域网/私有网段永远直连（安全层，用户覆盖规则不能把
  局域网送进隧道；要精确控制用规则模式）② 用户启用的规则作
  覆盖层（如强制某国内站走节点）③ 内置国内直连集（`*.cn` +
  微信/QQ、支付宝、淘宝/天猫、京东、百度、B站、抖音等主要国内
  服务后缀）④ 兜底（默认走节点）。

旧连接意图模式 `"default"` 读作 `auto`；未知模式一律拒绝，不猜。

## 为什么内置集不用 GeoIP/GeoSite

MSI 里目前**没有**随包 GeoIP/GeoSite 数据文件。Mihomo 在连接时
自己下载数据文件要穿过正在建立的隧道、且写进每会话临时 home
（断开即删），是鸡生蛋式失败。所以内置集是零数据文件版
（后缀 + 私有网段）；投影层把 GeoIP/GeoSite 规则视为需要数据：
数据未就位时启用这类规则会在投影时明确报错
（`GEO_DATA_UNAVAILABLE`），而不是连接时才炸。将来随包数据
就位后，`ProjectionOptions.geoDataAvailable=true` 即自动在自动
模式叠加 `GEOSITE,cn,DIRECT` + `GEOIP,CN,DIRECT,no-resolve`，
规则列表里默认关着的「国内 IP 段」行也可打开。

同理，应用级分流（`PROCESS-NAME`，如 `WeChat.exe`）引擎已支持，
投影会自动带 `find-process-mode: always`；概念图「微信·支付宝·
淘宝」行默认用域名后缀实现（不依赖进程识别）。是否要做应用级
分流入口，待 Yi 确认概念图时定。

## Mihomo 投影契约（后端下发 engineConfig 时须遵守）

1. 节点须能以目标名到达：默认组名 `PROXY`（定义同名 proxy-group
   或在投影时传真实组名）；`DIRECT` 是 Mihomo 内置直连。
2. 片段恒为 `mode: rule` + `rules:`，`MATCH` 恒为最后一条；
   IP 类规则带 `no-resolve`（不为判规则先做 DNS 查询泄漏/卡顿）。
3. helper 入站校验：无 `rules:` 块的旧投影照常放行（向后兼容）；
   有块则逐行校验类型/目标/CIDR/域名，且非原生 global 时必须以
   MATCH 结尾——截断的投影不能静默落到 Mihomo 隐含 DIRECT。
   逻辑规则（AND/OR/NOT）只做形状校验，避免误拒后端合法配置。
4. 投影 JSON 新增可选字段 `"splitMode":"global|rule|auto"`，
   旧投影不带也合法；带错值拒绝。

## 还没接的线（下一步，需拍板）

1. **规则怎么进投影**：今天 `engineConfig` 由后端
   （proxy-gateway-minimal）下发，`config_hash` 绑定的是
   `nodeId|mode` 意图哈希。两条路二选一，需后端契约决策：
   a) 客户端把模式+规则随 Grant 申请上送、后端投影（规则列表
      会暴露用户关注的服务，有隐私面）；b) 客户端本地把规则合并
      进投影、哈希契约改为覆盖规则字节。后端引擎两种都已备好
      （编解码 + 投影 + 校验），接线等契约与 UI 一起定。
2. **UI**：概念图确认后按图做分流设置页，读写
   `SplitSettings`（编解码已备），模式切换即时生效需配合
   「不断开连接」的引擎热更新设计（Mihomo controller 改规则或
   重连策略），本轮未做。
3. **真机验证**：本轮只有单测（shared-core 23 项 + Go 校验
   测试）与 CI；国内直连/国外代理的真实流量走向、DNS 行为
   （直连域名用哪台 DNS 解析）须在 lucky 隔离环境实测后才算数，
   CI 绿 ≠ 真机证明。

## 规则模型速览

匹配类型：`DOMAIN` / `DOMAIN-SUFFIX` / `DOMAIN-KEYWORD` /
`IP-CIDR`（v4/v6，投影自动分 `IP-CIDR6`）/ `GEOIP` / `GEOSITE` /
`PROCESS-NAME`；动作 `DIRECT` / `PROXY`；每条带 id、标签、启用
开关。校验即注入边界：逗号/引号/控制字符/路径形进程名等一律
拒绝；上限 200 条。评估器 `decideRoute` 与投影共用同一份组合
规则，未来「当前走向」预览与实际下发配置不会各说各话。
