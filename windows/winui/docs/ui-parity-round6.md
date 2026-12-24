# FlinkVPN .NET 壳 PR #98 — UI 对比审查第 6 轮

基准：现生产 Compose 截图（左）；对象：CI 夹具截图（右）。
并排图：docs/screenshots-round6/{login,home,nodes,account,settings,tray}.png
（托盘无 Compose 并排基准，单独附 CI 图。）

## 本轮已修（对照第 5 轮剩余差异）
- 登录盾牌接缝：shield.jpg 矩形硬边 → shield.png 羽化透明边（椭圆+四边渐隐），
  边缘融进天空背景，并排图确认矩形边消失。
- 首页 Atlas：64×18 粗网格点阵 → 按 Compose HomeAtlasGeometry 离线预渲染
  atlas.png（大陆多边形 2.1° 采样 2988 点、中心淡出、三条倾斜轨道+五颗流星
  t=8s 静帧、三层底部波纹）。大陆轮廓与 Compose 同源同精细度；一张静态图
  替代上千个 Ellipse 元素，内存不升反降。取舍：静态帧，无流星/波纹动画
  （内存口径，Compose 有动效）。
- 底部波纹偏淡：sky-wave.jpg → sky-wave.png，蓝调加深饱和、白底转透明、
  顶部羽化融进天空渐变，导航底波纹明显可见且无矩形边。
- 图标风格统一：新增 LucideIcon 控件，路径数据与 Compose FlinkIcons.kt
  同源（24 网格、2 单位圆头描边）。账户六入口/底栏、设置七行、节点
  Gauge 测延迟+刷新+管理规则、首页同步/电源、登录邮箱/密码/语言/帮助、
  托盘齿轮/省略/电源/盾牌/监视器/退出全部换线条图标；导航四项换 Lucide
  单色位图（选中态自动染蓝）。Segoe 填充字形全站清零。
- F 标志真标：新增 BrandMark 控件，手绘双路径+青→蓝→紫渐变，与 Compose
  BrandMark 同源。导航/登录左上/右上官网钮/「通过 FlinkVPN 登录」胶囊/
  托盘全部由纯文字 F 换真标，FlinkVPN 字标同步渐变斜体。
- 进度条：新增 RemainingBar，按 Compose RemainingBar 规格（8dp 圆角轨道
  #E7ECF3、填充 #286CF6→#72A9FF 渐变），首页/账户 8、托盘 7；
  原 WinUI ProgressBar 发丝线消失。
- 节点旗帜：加顶部光泽渐变+圆角发丝描边，方角裁切不再戳出边框。

## 内存（CI 探针，私有工作集口径）
- 第 5 轮：私有工作集 41.8MB。
- 第 6 轮 CI run 51422010707（head 9620387，winui-shell success，
  六页截图+草稿 MSI 103,527,084 字节）：私有工作集 37.1MB、
  私有提交 50.1MB、工作集 144.7MB。100MB 口径内且较第 5 轮下降，
  未回退（Atlas 一张静态图替代上千 Ellipse 元素）。

## 剩余差异 / 取舍
- Atlas 为静态帧：流星不移动、波纹不动（Compose 20fps 动效），内存取舍。
- 登录右栏无卡片边框、设置下载更新胶囊首屏可见：WinUI 紧凑布局取舍（同第 5 轮）。
- 字体渲染：WinUI 系统字体与 Compose 字重/字距仍有细微差别（标题更粗）。
- 旗帜为代码矢量近似，与 Compose 同法；个别小国旗细节仍简化。

## 未证（真机项，未冒充）
托盘定位/DPI、延迟真机数值、MSI 覆盖升级与自动启动、Grant 真连接、
更新胶囊真安装、任务管理器内存读数（私有工作集口径，CI 软件渲染数仅参考）。
生产 Compose/引擎/服务端/Android 未动；PR 保持 Draft 未合并。
