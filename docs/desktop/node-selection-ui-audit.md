# FlyLink Desktop 节点选择模块审计

> 审计基线：`main` / `fb5ae03`（PR #24/#25 后）。目标设计稿：FlinkVPN-Windows-Concept `07-Nodes.png`（1120×744）。
> 结论：节点数据、搜索、收藏、最近、选择记忆、订阅同步、连接调用链均为真实业务，不是 mock；缺口是表格化视觉与底部确认语义，且概念图暗示的健康状态/排序没有真实数据源，照抄会造假。

## 入口与组件

- 左导航「节点选择」`App.kt` SideNav；首页节点卡「切换节点」次入口；托盘无节点入口；无 Ctrl+F。
- `Screen.Nodes`，`FlyLinkApp` 回调上提 `onSync/onSelectNode/onToggleFavorite`；搜索词/页签 `remember` 上提，不持久化、不随登出重置。
- `NodesScreen`（App.kt）无子组件拆分：标题+同步、搜索框、三页签胶囊+静态「默认排序」、纵向 Card 列表（名称 ● 前缀、协议副行、☆/★、「选择」按钮）。整行不可点，无 LazyColumn（节点上限 512）。
- `NodeFlagChip` 只在首页用，按节点名地区词手绘旗帜，识别不了给地球仪；节点页无国旗。

## 数据模型与来源

真实模型 `NodeItem`（shared-core `AccountModels.kt`）：`id/name/protocol/supported/info/grantNodeId`，`selectable = supported && !info`。

- name：订阅 Clash YAML `proxies[].name` 或 URI `#fragment`，唯一展示名，地区只能从名字读。
- protocol：YAML type / URI scheme，小写；supported = 协议 ∈ {ss,vless,hysteria2,tuic}，只是协议支持，不是节点健康。
- info：名称命中服务通知正则，可见不可选不可收藏。
- id：本地 FNV-1a 指纹，仅本地，绝不发后端。
- grantNodeId：产物显式稳定 id 优先，否则原样 name，过后端 id 正则否则 null；连接 wire node_id，null 时 fail-closed。
- 没有的字段：国家/地区/城市、可用状态/健康、延迟、负载、来源、server/port 展示。禁止伪造。
- `domain/Models.kt` 的 `Node(region,source,enabled)` 是生产零引用的平行死模型，不要基于它改造。
- `NodePrefs`：accountId/selectedNodeId/selectedNodeName/favoriteIds(≤64)/recentIds(≤8)，JSON v1。
- `AccountUiState`：nodes/nodePrefs/subscription/syncing/error/notice 不可变快照。

## 搜索 / 收藏 / 最近 / 排序

- 搜索 `filterNodes`（shared-core，已测）：trim+lowercase 子串匹配 name/protocol；先页签后搜索；地区搜索只在地区词出现在名字里时有效；无清除、无 Ctrl+F。
- 收藏：星 → `AccountController.toggleFavorite` → `withFavoriteToggled` → DPAPI 落盘 `%APPDATA%\FlyLink\node-prefs.dpapi`。仅 selectable 可点星；收藏页签为服务器顺序；第 65 个静默吞掉；保存失败静默吞掉。
- 最近：仅手动点「选择」时 `withSelection` 前置去重 ≤8；自动兜底与连接成功不进最近。语义是「最近选择」不是「最近使用」。
- 排序：UI 无排序功能，「默认排序」是静态文字。实际顺序：全部/收藏=服务器顺序，最近=最近选择顺序，搜索保序。延迟/负载排序无数据禁止假排；名称/协议/收藏优先可本地真实实现。

## 同步与选择状态

- 同步触发：登录后自动、首页/节点页/账户页手动；无定时、进页不同步、连接不同步。单线程 executor 串行，代际防旧结果回写，401 刷新重试一次。
- 两阶段诚实设计必须保留：套餐不可用清节点并对账剪枝；节点拉取失败同套餐保留旧列表、套餐变更清旧；成功 `reconcileNodePrefs` 对账（选中消失明示切 vless 优先兜底）。
- 选择单一真源 `nodePrefs.selectedNodeId`，点选择立即提交落盘+进最近，无草稿态；`grantNodeId==null` 仍可选中，连接才报错，行内无预警。

## 连接调用链

选节点不触发连接。连接链：Main intentProvider（点击时刻读最新 account）→ `EngineController.onButtonClick`（Connected→断开，Connecting/Disconnecting→忽略，其余→连接）→ Named Pipe hello/status → token/nodeId 缺失 fail-closed → 设备注册/provision/Challenge/Grant → 配置投影分块+SHA → engine.start 仅 CONNECTED 回执 → Connected。断开仅 DISCONNECTED 回执。

诚实漏洞：已连接时改选另一节点，首页按 selectedNode 误标新节点「已连接节点」，引擎仍连旧节点；无 connectedNodeId 快照区分已选/已连接。改造须一并修。

## Win/Mac 边界

- 节点 UI、模型/解析/搜索/对账/状态机：commonMain + shared-core，Win/Mac 共用，勿按 OS 分叉；不改 Android。
- 账号控制器/Portal/托盘：desktopMain JVM 共用；安全存储仅 Windows DPAPI，Mac 内存降级；连接引擎 Windows 专属，Mac 连接禁用明示，节点浏览/选择/收藏可用。

## 可复用 / 需调整 / 需新增

- 复用：NodeItem/NodePrefs、filterNodes、reconcileNodePrefs、解析器、PortalApi.nodes、同步两阶段、NodeFlagChip、FlinkColors、DPAPI、Grant 链、中英 tr()。
- 调整：卡片→表格（表头/分隔/选中浅蓝/单选圈/协议大写/国旗）、LazyColumn、页签下划线、整行可点（星拦截）、状态列诚实映射（可连接/不可连接/不支持/服务通知，不得把 selectable 标健康「可用」）、底部确认引入待确认选择、排序下拉本地真实排序、最近语义、connectedNodeId 快照。
- 新增（另行立项）：健康/延迟真实数据源、地区字段、Mac Keychain/PacketTunnel、节点页交互测试。

## 回归风险

误标已连接、假状态回潮、选择语义变更全链、 对账剪枝勿保留旧节点、grantNodeId 与指纹混淆、持久化静默失败、同步并发竞态、512 节点性能、测试缺口（交互/已连接切换/排序）、不改 Android、隔离命名空间、中英双写。
