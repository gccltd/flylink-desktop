# FlinkVPN .NET 壳 PR #98 — UI 对比审查第 5 轮

基准：现生产 Compose 截图；对象：CI run 51409574437 夹具截图。
并排图：docs/screenshots-round5/{login,home,nodes,account,settings}.png

## 逐页剩余差异与本轮清项
- 全局：Telegram 图标由发送字形（像播放三角）换纸飞机路径；导航宽 216→208；底部波纹条加深并透出导航底色（复拍仍偏淡，剩余差异）；页脚邮箱截断修复（字号/省略）。
- 登录：补「恢复登录」入口并接 RestoreAsync 真会话恢复；补右上 Telegram/F/GitHub 三标。剩余：盾牌素材矩形接缝（需透明底美术素材）、通过 FlinkVPN 登录按钮 F 标志仍纯文字、右栏无卡片边框（WinUI 原生观感取舍）。
- 首页：点阵加密（每格 4 点）、加两条倾斜轨道椭圆、电源钮 212→224。剩余：点阵大陆轮廓仍粗网格，不及 Compose Atlas 精细地图与动效（静态为内存取舍）。
- 节点：选中行补左侧蓝条。剩余：测延迟图标字形与 Compose Gauge 不完全一致、旗帜精细度。
- 账户：与 Compose 基本对齐（非卡片、六入口、底栏真实数据）。剩余：图标线条风格、进度条粗细。
- 设置：版本文案去「（.NET 壳）」。剩余：下载更新胶囊在首屏（Compose 需滚动），属 WinUI 紧凑布局差异。

## 内存变体实测（CI run 51408086517）
- 基线 self-contained：工作集 146.3MB、私有提交 54.9MB。
- WASDK framework-dependent：winget 装 Microsoft.WindowsAppRuntime.1.7 成功、构建成功、应用真启动，工作集 146.2MB、私有 53.3MB，发布体积 115.0MB。工作集无收益，且安装链要额外链入约 60MB 运行时安装器（提权、失败面），不采用。
- PublishTrimmed partial：构建成功、首页截图真渲染，工作集 147.0MB、私有 55.9MB，体积 172.2MB。无收益且有反射裁剪风险，不采用。
- 结论：工作集含 WASDK/.NET 共享页，两条杠杆都降不到 100 内；私有提交约 54MB 已在 100 内。任务管理器「内存」列为私有工作集口径：CI run 51411868582 性能计数器 Working Set - Private 实测 41.8MB，100MB 内（CI 软件渲染，真机读数仍需确认）。
- 安装链：保持 self-contained 单 MSI（UpgradeCode 不变、引擎服务同包、安装后启动），草稿 MSI 103.0MB 产出；覆盖升级真机未验。

## 未证（真机项）
托盘定位/DPI、延迟真机数值、MSI 覆盖升级与自动启动、Grant 真连接、更新胶囊真安装、任务管理器内存读数（私有工作集口径）。
