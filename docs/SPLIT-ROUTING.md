# 分流设置（Split Routing）— 后端规则引擎

状态：**引擎 + 节点页 UI + 连接链已接线**（Yi 2026-12-22 确认节点页
概念图并放行实施；同日节点页升级概念图再改版面）。
节点选择页顶部紧凑分段切换（全局 / 规则 / 自动分流，自动为默认）+
同行模式说明与「管理规则」入口，规则编辑在右侧悬浮抽屉里（草稿
编辑、保存才提交、取消/Esc 放弃，分组开关 + 兜底行，真实规则组
与计数）；切换模式不展开行内区，节点列表位置/高度/滚动保持稳定。
选择经
`UiSettings.split` 持久化（`SplitSettingsCodec` JSON 存
settings.properties），连接时模式进入 `ConnectIntent.mode`
（`global|rule|auto`）→ config-intent hash、设备 proof 与后端
Grant 请求的 `mode` 字段，客户端在申请 Grant 前用本引擎校验 +
投影（坏规则/未知模式 fail-closed，不发 Grant）。已连接时切换
下次连接生效，不做热更新。**仍未证**：生产签发未开、正式节点
暂不可连接，分流真实流量走向未验；后端须按下方契约把规则 +
`splitMode` 嵌入投影（客户端不能本地改投影，Grant 的
config_hash 绑定投影字节，本地合并会使校验失败）。

## 落地了什么

| 层 | 位置 | 内容 |
|---|---|---|
| 规则引擎 | `shared-core/.../routing/`（Kotlin common） | 模式语义、默认规则集、校验/归一化、首命中评估、Mihomo 投影、设置 JSON 编解码 |
| 入站校验 | `windows/helper/internal/routing/`（Go） | helper 解析投影时校验 `engineConfig` 的 `rules:` 块与可选 `splitMode` 字段，坏规则在消费 Grant **之前**以 `CONFIG_PROJECTION_INVALID` 拒绝 |
| 状态回执 | helper `Status.splitMode` | 投影带了模式时回执可见（纯观测，执法靠 rules 本身） |
| 节点页 UI | `app/.../SplitModeUi.kt` + `App.kt` NodesScreen | 分段模式切换 + 规则抽屉（草稿/保存/取消）+ 一体化节点表 + 悬浮底栏；持久化 + 连接意图接线 |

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

## 还没接的线

1. **规则怎么进投影**：`engineConfig` 由后端
   （proxy-gateway-minimal）下发，Grant `config_hash` 是投影字节
   的 sha256（helper 重算核对），所以客户端**不能**本地把规则
   合并进投影——那会使 Grant 校验失败。现行接线是模式随 Grant
   申请上送（`mode` 字段 + 意图哈希 + proof），后端按模式投影
   规则并带 `splitMode`，helper 入站校验。自定义规则列表本身
   未上送（隐私面 + 后端契约未定）；规则模式的分组开关目前只
   在客户端校验/投影预览层生效，后端按模式用默认规则集投影时
   与客户端分组选择可能不一致——后端契约拍板前如实标注，不
   冒充已全链生效。
2. **热更新**：模式切换下次连接生效；「不断开连接」的引擎热
   更新（Mihomo controller 改规则或重连策略）未做。
3. **真机验证**：单测 + CI + lucky 实拍只证明界面/持久化/接线；
   国内直连/国外代理的真实流量走向、DNS 行为须在正式节点开通
   后实测，CI 绿 ≠ 真机证明。

## 规则模型速览

匹配类型：`DOMAIN` / `DOMAIN-SUFFIX` / `DOMAIN-KEYWORD` /
`IP-CIDR`（v4/v6，投影自动分 `IP-CIDR6`）/ `GEOIP` / `GEOSITE` /
`PROCESS-NAME`；动作 `DIRECT` / `PROXY`；每条带 id、标签、启用
开关。校验即注入边界：逗号/引号/控制字符/路径形进程名等一律
拒绝；上限 200 条。评估器 `decideRoute` 与投影共用同一份组合
规则，未来「当前走向」预览与实际下发配置不会各说各话。
