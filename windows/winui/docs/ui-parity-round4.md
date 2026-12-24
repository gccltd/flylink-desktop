# FlinkVPN .NET 壳 PR #98 — UI 对比审查第 4 轮

基准：现生产 Compose 截图；对象：CI run 51406753793 夹具截图。
并排图：docs/screenshots-round4/{login,home,nodes,account,settings}.png

## 本轮修复（上一轮剩余差异）
- 登录盾牌素材：接入仓内原素材 shield.jpg（3D 盾牌 F），左栏 sky.jpg 背景。
- GitHub 真标：octocat 路径与 Compose GitHubIcon 同源，黑标白底不再是代码框近似。
- 背景波纹：主窗底部 sky-wave 波纹条（sky.jpg 裁切），登录左栏整图波纹。
- 节点已保存徽章+选中蓝字：行内徽章（已保存蓝描边/服务通知灰），选中名蓝字半粗。
- 开关样式：石板色大开关，状态文字在开关左侧（Compose 同款）。
- INFO 行计数：服务通知行保留展示并计数（共 8 个），不可选不可连接；解析与 Compose 同规则。
- 排序控件：文字式（⇅ 默认排序，无盒装边框），管理规则带图标。

## 内存（CI 探针，run 51406753793）
- 私有内存 45.9MB（目标 100MB 内，已达）。
- 工作集 136.3MB（含 WASDK 自带运行时共享页）；试过 R2R/堆封顶 32MB/去 Mica/波纹条，工作集未降到 100 内，不冒充达标。
- 关窗到托盘时 GC + EmptyWorkingSet 归还常驻页。
- 下一杠杆：WASDK framework-dependent + bootstrap，或 publish trimming，需真机验证安装链。

## 未证（真机项）
托盘定位/DPI、延迟真机数值、MSI 覆盖升级与自动启动、Grant 真连接、更新胶囊真安装、任务管理器内存读数。
