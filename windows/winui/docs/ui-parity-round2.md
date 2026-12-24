# FlinkVPN Desktop .NET 壳 PR #98 — UI 对比审查第 2 轮

对比基准：现生产 Compose 截图（flinkvpn-account-v0114/after/ 五页+托盘）、账户概念图、WinUI 概念图。
对比对象：CI artifact 截图（run 51396331547 改前 / 本轮 run 改后）。
证据口径：截图=CI RenderTargetBitmap 夹具渲染；构建=CI Windows MSBuild；真机项单列，未验证不宣称。

## 逐页差异清单与修复状态

### 全局
- 导航选中态：Compose 浅蓝胶囊+蓝字蓝图标；.NET 灰矩形+黑字+左竖条。→ 已修：NavigationViewItem 选中资源浅蓝底/蓝前景、去指示条、圆角 20 胶囊。
- 节点图标：Compose 地球；.NET 旧 glyph 不像。→ 已修 E774 地球。
- 右上 Telegram/F/GitHub：Compose 彩色圆标；.NET 线框纸飞机/F/{}。→ 已修：蓝圆白纸飞机、黑圆白代码标（GitHub 八爪猫真标未做，仍是近似）。
- 背景：Compose 天空渐变+左下波纹；.NET 平淡蓝渐变。→ 部分：渐变保留，波纹未做（真机/美术项）。

### 登录
- 左侧 3D 盾牌 F：.NET 扁平 F 方块。→ 部分修：加盾牌轮廓+内嵌 F 块，仍非 3D 素材（需美术素材）。
- 输入框缺邮箱/锁图标、EN 缺地球图标。→ 已修。
- 标题字重不均、恢复登录链接缺失。→ 未修（恢复登录入口需确认现行 Compose 是否保留该状态）。
- 通过 FlinkVPN 登录按钮 F 标志为纯文字。→ 未修（需 logo 素材）。

### 首页
- 点阵世界地图+轨道点缺失（只有椭圆）。→ 已修：静态点阵地图+轨道节点（粗网格，非 Atlas 动效）。
- 电源按钮偏小、扁平。→ 已修：212px 渐变+光环边框，已连接绿渐变。
- 未连接多出下载/上传/延迟行（Compose 无）。→ 已修：移除。
- 已连接状态：Compose 绿字+本次连接时长；.NET 黑字+流量已加密。→ 已修：绿字+真实观察时长。
- 底部节点旗帜显示 JP 字母（Windows 不渲染国旗 emoji）。→ 已修：代码矢量 FlagChip。
- 剩余流量数字未突出。→ 已修：蓝色大号数字。

### 节点
- 国旗全是字母。→ 已修 FlagChip（JP/SG/HK/TW/US/KR/MO 精细绘制，其余 34 国条纹/十字）。
- 选中行灰底、行间无分隔。→ 已修：浅蓝选中+分隔线+圆角。
- 选中节点名蓝色+已保存徽章（行内）缺失。→ 未修（ListView 模板选中态着色需转换器，下轮）。
- 排序控件盒装 vs Compose 文字式；管理规则图标缺。→ 未修（小项）。
- 计数 7 vs Compose 8（INFO 服务通知行被过滤）。→ 未修：需确认节点解析是否应保留 INFO 行展示。

### 账户
- 底部状态条（账户服务状态/数据同步/设备管理）整段缺失。→ 已修，真实数据填充（同步状态、设备上限，不造绑定数）。
- 礼品卡图标是点赞手、钱包图标像银行。→ 已修：手绘礼盒/钱包线条图标。
- 内容溢出截断。→ 已修：压缩间距，底栏进首屏（待改后截图确认）。

### 设置
- 界面语言行被截。→ 已修：压缩行高/段距（待改后截图确认）。
- 开关样式：Compose 石板色大开关+已关闭在左；.NET 小灰开关+文字在右。→ 未修（WinUI ToggleSwitch 原生样式，定制模板下轮评估）。
- 下载更新胶囊在底部。→ 已接真流程（见下）。

### 托盘弹窗
- 缺盾牌+连接时长、国旗字母。→ 已修。
- 右键无菜单（直接开主窗）。→ 已修：原生右键菜单（打开主窗口/连接-断开/系统设置/退出）；左键保留已批准的弹窗行为。

## 补齐项证据（代码级，CI 构建验证；真机未验）
- 延迟探针：LatencyProbe.cs 全量移植 Compose v0.1.15 多路竞速——物理网卡选择（排除 TUN/虚拟）、IP_UNICAST_IF/IPV6_UNICAST_IF 绑定（真 IfIndex）、系统路由 IP/主机名、系统代理 CONNECT/SOCKS5（含 socks= 解析）、hy2/tuic QUIC Version Negotiation UDP 探针、绑定 UDP DNS + 四家 DoH 并行 DoH 优先、已连接 TUN 下 <3ms 本地应答拒绝、公网单播守卫、真实数值不造假。
- 托盘：Shell_NotifyIcon 本体（已有）+ 右键原生菜单（本轮）+ 关窗隐藏（已有）。
- MSI：CI 复用 windows/ci/Build-Msi.ps1（UpgradeCode 不变、LaunchFlyLinkGui 安装后启动主界面、引擎服务同包），草稿 MSI 产出（prev run 已产出，本轮待确认）。
- 更新胶囊：设置页胶囊真流程——查 Release MSI 资产→下载进度上胶囊→SHA-256 对发布摘要→Authenticode（Valid 或未受信链+指纹白名单 DD8F…7BFB）→msiexec；任一校验失败删包不装。
- Grant 连接链 / 登录 DPAPI / 账户同步 / 节点列表：上一轮已接（GrantConnect/AccountSync 含 Cognito SRP、TOTP、订阅链接、DPAPI 同目录同熵），本轮未改；真账号未验。

## 剩余真机项（需 lucky 实机，Yi PC 不弹窗）
- 内存实测：目标界面 100MB 内（CI 有 working-set 探针读数，真机为准）。
- 托盘图标真机：左键弹窗定位、右键菜单、关窗隐藏、200% DPI。
- 延迟真机数值：Yi 网络下各节点真实 ms、已连接+Kill Switch 场景、hy2/tuic UDP。
- MSI 安装：覆盖升级（UpgradeCode）、安装后自动启动、引擎服务注册、卸载。
- Grant 真连接、登录/同步真账号、节点列表真数据。
- 更新胶囊真下载安装（需真 Release）。
