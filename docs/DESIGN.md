# Android 界面设计与功能基线

Android 保留习惯、目标、指标、我的四个主入口，以及已确认的手机与平板布局。界面调整覆盖卡片、详情、编辑和设置。先核对原有入口、可见条件和操作结果，包括尚不完善的功能。新增快捷方式复用原 ViewModel 和领域用例，保留原有权限、草稿和确认步骤。

| 用户要做什么 | 实际入口 | 设计与业务依据 |
| --- | --- | --- |
| 打卡、计数、计时或处理一次性事项 | [习惯首页](../android/app/src/main/java/com/dayforge/ui/screens/dashboard/DashboardScreen.kt) · [宽屏看板](../android/app/src/main/java/com/dayforge/ui/screens/dashboard/KanbanLayout.kt) | [筛选与执行时间窗口](#筛选与执行时间窗口) · [一次性事项与外观 D-011](DECISIONS.md#d-011-一次性事项与外观重构边界) · [重新挑战 D-018](DECISIONS.md#d-018-重新挑战与未结算计时) |
| 同时查看多个目标，直接操作子习惯 | [目标页](../android/app/src/main/java/com/dayforge/ui/screens/nested/NestedScreen.kt) · [父目标卡片](../android/app/src/main/java/com/dayforge/ui/components/ParentHabitCard.kt) | [单父节点 D-003](DECISIONS.md#d-003-单父节点) · [新建目标草稿 D-009](DECISIONS.md#d-009-目标创建草稿) |
| 记录数值、查看趋势和历史 | [指标列表](../android/app/src/main/java/com/dayforge/ui/screens/metrics/MetricsScreen.kt) · [指标详情](../android/app/src/main/java/com/dayforge/ui/screens/metricdetail/MetricDetailScreen.kt) | [指标显示、记录与关联](#指标显示记录与关联) · [完成后待填指标](ARCHITECTURE.md#android-计时结束后的本机待办) |
| 查看今日进度，管理账户、同步和外观 | [我的](../android/app/src/main/java/com/dayforge/ui/screens/profile/ProfileScreen.kt) · [设置](../android/app/src/main/java/com/dayforge/ui/screens/settings/SettingsScreen.kt) | [首发登记 D-026](DECISIONS.md#d-026-首发协议手机登记与开发数据) · [权限合同](API_SECURITY.md) · [外观契约](APPEARANCE_CONTRACT.md) |

**已确认的设计。** 沿用 [Gemini 手机界面及回归修复](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/reviews/2026-09-23-gemini-ui-regressions.md#基线与范围)的卡片、细线进度和指标详情。长期进度同时显示实际完成数和目标数，进度条到顶仍显示真实计数。计时文字省略“已暂停”后缀，暂停状态和恢复操作仍须可辨认。

**验收边界。** 用户确认过上述手机效果，原记录未覆盖完整平板、大字体、全部主题和真人 TalkBack 验收。打卡伙伴一期的[设备记录和豁免](reviews/2026-11-30-companion-delivery.md#一期当前结论)单列低 API 真机、真实平板及真人体验。伙伴功能以主线已接入的一期为基线，二期设计或试演不计入已交付功能。[界面验收](#原型实施与验收边界) · [待人工验证的场景](testing/manual.md) · [首发业务验收矩阵](reviews/2026-12-06-first-release-business-gates.md)

## 必须保留的能力

[主导航](../android/app/src/main/java/com/dayforge/ui/navigation/HabitNavGraph.kt)将主标签切换与详情导航分开。返回时保留原上下文、筛选和仍有效的草稿。未替换的辅助页继续可达，未安排在今日的习惯仍可管理。页面接入时按以下清单核对操作和结果。

### 筛选与执行时间窗口

| 习惯页筛选 | 应显示的内容 |
| --- | --- |
| 全部 | 保留输入集合，活跃、当日可执行且未完成的习惯优先 |
| 时间窗口 | 已设最佳执行时间、未失败且未结束的对象。计数习惯还须有明确的当日规则。按时间、完成情况和待填指标等排序，非执行日靠后 |
| 可打卡 | 排除目标和已结束项，保留可继续录入的正计数，以及计时或一次性事项的待填指标入口。写入时重新核验权限 |
| 已结束 | 失败或达到长期目标且已停用。仅手动停用不足以进入此筛选 |

[筛选逻辑](../android/app/src/main/java/com/dayforge/ui/screens/dashboard/DashboardHabitListBuilder.kt)与[宽屏看板分列](../android/app/src/main/java/com/dayforge/ui/screens/dashboard/KanbanLayout.kt)分别核对。筛选选择会保存，列表随时间刷新。空筛选结果要与账户没有数据区分。

最佳执行时间用于排序，窗口外仍按原业务条件判断能否操作。[打卡窗口](../android/app/src/main/java/com/dayforge/domain/service/TimeWindowMatcher.kt)为前后各 15 分钟，计时按目标分钟数计算。[计数时段](../android/app/src/main/java/com/dayforge/domain/service/CountingSlotCalculator.kt)从最佳时间起，按 07:00–23:00 的 16 小时除以目标次数计算间隔，最晚到 23:00。保留当前时段和等待下一时段的提示。

### 习惯配置、执行和回顾

| 功能 | 保留的操作和回归重点 |
| --- | --- |
| [创建](../android/app/src/main/java/com/dayforge/ui/screens/createhabit/CreateHabitScreen.kt)与[编辑](../android/app/src/main/java/com/dayforge/ui/screens/edithabit/EditHabitScreen.kt) | 预设、名称、说明、打卡、正倒计数、正倒计时、图标、颜色、独立习惯或归属一个顶层目标、多指标关联。保留类型、周期、执行日、已有记录及运行中计时的编辑限制 |
| 计划 | 每日、每周指定日、每月指定日、自定义间隔、每日目标、可选长期次数、严格或宽松模式、最佳时间。保存失败保留输入，不能部分写入 |
| 打卡和计数 | 打卡、撤销和指标后续录入各自可达。计数显示已记录或剩余量，正计数达标后仍可继续。核对[当天目标 D-017](DECISIONS.md#d-017-计数每日目标快照)、[防连点 D-023](DECISIONS.md#d-023-计数防短时重复点击)与撤销对象 |
| 正倒计时 | 开始、暂停、恢复、停止、取消及重开后的状态可辨认。仅由[完整状态机](DECISIONS.md#d-005-计时完整性)产生结果。核对跨日、重试、每次停止的本机待办和[跨设备恢复](SYNC_PROTOCOL.md#跨设备计时恢复) |
| [临时任务入口](../android/app/src/main/java/com/dayforge/ui/screens/createtemptask/CreateTempTaskScreen.kt) | 首发按[一次性事项](APPEARANCE_CONTRACT.md#1-一次性事项)处理。仅打卡，完成后保留，可跨日撤销、再次完成或显式删除。按完成策略识别，普通习惯不能选事项专属图标角色 |
| [详情与回顾](../android/app/src/main/java/com/dayforge/ui/screens/habitdetail/HabitDetailScreen.kt) | 保留启停、符合条件的单习惯提醒、当前和最佳连续天数、长期进度或活跃度、完成日历、关联指标和删除确认。区分当日有记录、当日达标、累计达标天数与启用状态 |
| 长期进度 | 严格模式保留断签失败判定，达标后可结束或继续。首发重新挑战须确认，开启新轮次并保留旧事实、指标和关联。运行或暂停的计时须先正常结束或取消 |

### 目标窗口

- 多个父卡分别展开或折叠，保留层级连接线和子项直接打卡、计数、计时及指标入口。进入父卡详情与展开子项是两个动作。父目标不能直接打卡。
- [目标列表](../android/app/src/main/java/com/dayforge/ui/screens/nested/NestedHabitTreeBuilder.kt)中有期限的目标显示“第 X 天 / 共 Y 天”，从创建日算起，含当天。分别呈现时间进度、今天子项完成情况和目标结果。子项完成或习惯达标不能自动判定父目标成功。
- [新目标](../android/app/src/main/java/com/dayforge/ui/screens/creategoal/CreateGoalScreen.kt)的子项在保存前均为草稿，取消不落库。提交时目标、子项、指标关联与待同步操作一起保存或回滚。已有目标新增子项沿用直接保存流程。删除父目标时明确选择级联删除或保留子项并解除归属。
- 回归时核对列表和详情的计数连续天数、子项长期进度与原始记录。仅凭 `goalSuccess` 的展示和同步映射不能断定已有完整的本地结果设置流程。

### 指标显示、记录与关联

- 手机保留多指标卡片展开、趋势和录入，宽屏保留紧凑网格。显示名称、最近值、记录时间、单位、精度和目标方向。无记录时仍可查看已配置的增大、减小、区间目标或无目标状态。
- [趋势图](../android/app/src/main/java/com/dayforge/ui/components/TrendChart.kt)保留“每日平均”“每日总计”“所有记录”，分别按天取算术平均、按天求和、按每笔真实时间显示。7 天和 30 天独立切换。聚合方式写入指标配置，换页和同步后复核。
- 创建和编辑时校验单位、精度和上下界。详情保留独立录入、备注、历史、添加或解除习惯关联及删除确认。习惯卡片的指标展开、完成后的弹窗和计时停止后的待填记录分别核验。关闭表单不撤销原业务操作。

### 我的、设置及账户辅助流程

| 设置与入口 | 保留的能力 |
| --- | --- |
| 我的 | 今日已完成数、总数、进度和设置入口。统计沿用[领域规则](../android/app/src/main/java/com/dayforge/data/model/HabitWithStats.kt)，一次性事项不计入今日习惯总数 |
| [登录](../android/app/src/main/java/com/dayforge/ui/screens/login/LoginScreen.kt)与账户 | 局域网与可选外网 HTTPS 地址、服务器设置保存和重置、预期实例 UUID、本人确认登记、首次同步、旧本地数据隔离。保留登录状态和退出前同步或直接退出确认 |
| 同步与恢复 | 服务器、连接状态、最近同步、立即同步、主编辑设备、结构权限、拒绝和冲突处理、计时命令与[服务器恢复](DEPLOYMENT.md#家庭手机设置)。网络连通、本机已存、待同步、服务端确认和素材传输分别显示 |
| [配置导入导出](../android/app/src/main/java/com/dayforge/ui/screens/settings/SettingsConfigV2Workflow.kt) | 保留文件选择、范围预览、替换前删除统计及确认、活动计时检查、进度、失败恢复和成功反馈。取消选文件不写业务数据 |
| 语言、提醒与[权限](../android/app/src/main/java/com/dayforge/ui/screens/permission/PermissionScreen.kt) | 语言选择、全局提醒开关、通知权限、精确闹钟和系统设置引导。分别显示系统授权与业务开关 |
| [API 令牌](../android/app/src/main/java/com/dayforge/ui/screens/token/TokenScreen.kt) | 本人选择来源、指标和期限后签发仅追加授权，密钥仅显示一次。保留列表、按稳定身份撤销及错误处理。[D-025](DECISIONS.md#d-025-交互账户与外部追加分权) |
| [管理员](../android/app/src/main/java/com/dayforge/ui/screens/admin/AdminScreen.kt) | 按权限管理用户、新建、启停、重置密码。跨账户令牌只能查看和撤销，不能代发 |

[配置包](APPEARANCE_CONTRACT.md#4-配置包与同步)携带习惯、目标、指标、关联和选定的外观内容，不含打卡历史、计时会话、指标记录或同步队列。事项导入后使用新身份且未完成。替换导入会影响原对象及历史，确认前须说明后果。完整备份和恢复见[部署规范](DEPLOYMENT.md#恢复)。

### 主题、图标和伙伴设置

- [设备主题](ARCHITECTURE.md#完整主题与共享外观)保留跟随系统、浅深模式、两套主题选择、OLED、卡片配色、管理及完整 `dayforge.theme` 导入导出。预览取消或应用失败保留原设置，删除使用中的主题须有明确替代方案。
- [图标库](../android/app/src/main/java/com/dayforge/ui/screens/settings/IconLibraryScreen.kt)与主题分别选择，不以 emoji 为业务图标。ZIP 包先验证再预览明暗效果、用途、模板着色、原彩和角色映射。安装、选包、账户默认与本机覆盖分别处理。切换账户撤下原目录、预览和图片。
- 仅使用契约允许的[静态 SVG](SVG_PROFILE.md) 和 [PNG](PNG_PROFILE.md)。缺图时保留原引用并显示占位，换包时不替换固定素材，不删除仍被引用的文件。安装收据只证明本机状态。[素材与图标包](APPEARANCE_CONTRACT.md#2-图标引用与包)
- [打卡伙伴设置](../android/app/src/main/java/com/dayforge/ui/screens/settings/companion/CompanionSettingsScreen.kt)独立管理形象和个性，试演使用合成数据。保留完整、简洁和关闭选择。只有业务可靠提交后才能显示成功，伙伴关闭时仍须保留必要提示和操作。

## 状态、反馈和可访问性

打卡、计数与计时共用伙伴的跨页范围、主线接入、分批交付和真机验收见[一期实施规划](designs/2026-11-30-companion-delivery-plan.md)。姿势、双包样例与旧开关兼容见[交互与包格式设计](designs/2026-11-30-check-in-companion.md)。首页计数小熊猫是升级兼容基线。统一伙伴的实施状态、设备及各批次结果见[一期交付记录](reviews/2026-11-30-companion-delivery.md)。

打卡伙伴二期从首页和目标页的持续问询、交错回执与计时归位开始。[二期体验范围](DECISIONS.md#d-028-打卡伙伴二期体验范围)包括可关闭的低频自主动作、小猫与小熊猫各自的六种性格演出，以及跨挑战保留的纪念、装扮和经历。统一接口后的实现边界与验收顺序见[二期实施清单](designs/2026-12-03-companion-phase-two-implementation.md)。动作与对话见[长操作中的陪伴](designs/2026-12-02-companion-phase-two.md)，父目标与挑战的分段、撤销和重开规则见[角色成长设计](designs/2026-12-02-companion-growth.md)。

已认证的旧 v4 账户可沿用首页计数小熊猫的设备开关。服务器及 epoch 同时缺失，或两者都非空但账户、服务器、epoch 中有旧版非 UUID 标识时，只使用设备偏好和内置图。绑定半缺、空字符串、认证或读取失败均不启用此入口。个人包库仍要求账户、服务器和 epoch 三者均为规范 UUID。

普通重复打卡的第七天提示只在原操作的两次同范围读取都证实前六个业务日期连续达标，且当日从空变为原提交的唯一一笔时发布。计算复用已校验的日期集合或年度位图；计数、计时和缺少该证明的旧记录保留自身的保存反馈。应用在业务提交后，按本机账户、服务器、同步 epoch、习惯和轮次，领取原事实业务日期的展示资格。同一范围只保留最近已展示日期；每个账户库至多保留 512 个范围，满额时省略新范围的里程碑。重复访问、重登和当日撤销后重新打卡不会重复展示。内置第七天附句沿用中英文激励小组件的对应档位。

- 名称/文字与图标共同传递含义，不单靠颜色区分错误、达标、暂停或待同步。
- 主操作有文字或可访问名称；手势、长按只能作为快捷方式。点击区与相邻动作不重叠。
- 完成后的反馈和撤销入口不能因立即重排消失；正计数达标与计时结束不能共用一个笼统禁用规则。
- 空数据、筛选无结果、加载中、加载失败、被删除/无权访问、离线待同步分别呈现；错误不能伪装成空列表。
- 整体页面状态与局部保存/上传状态分开。一次错误由适当的局部提示或明确对话框处理，重进设置不重复消费旧错误事件。
- 深浅主题、纯黑、长中英文、系统大字体、键盘、窄屏和窗口 Insets 均需验证；不可通过截断关键数值/单位解决布局问题。
- 尊重减少动效偏好；动画不触发业务命令，不掩盖保存状态。

## 原型、实施与验收边界

1. **核对入口。** 按[开发规范](DEVELOPMENT.md)核对目标版本，为每个受影响页面标明原入口、显示条件、动作、新入口和回归用例。先评审手机与平板布局和主要流程，再接入现有实现。视觉调整不能改变账户归属、时间、计时、同步或数据契约。
2. **检查可用窗口。** 按实际窗口的 dp/sp 和系统栏占用检查首屏。手机避免标题和按钮挤占内容。宽度达 600 dp 时保留可横向访问的四列看板（待完成、已完成、已结束、全部）、双列目标和最小列宽 280 dp 的指标网格。分别核对横竖屏、分屏、短窗口、键盘、字体、触摸范围和读屏。
3. **走完用户流程。** 逐项覆盖正常、空、加载、离线、未同步、无权操作、失败恢复、取消草稿及破坏性确认。保留原校验与失败后的输入，避免用旧回调操作新账户。小组件继续复用共享外观和业务接口，保留现有布局与操作。AI 制图、家庭任务发布和小组件视觉改版另行处理。
4. **记录证据。** 原型仅用合成数据，不连接业务服务。按[测试规范](TESTING.md)在授权真机验证，浏览器、构建和 lint 各记自己的结果。人工体验由用户按可合并的操作步骤验收，按版本、设备和实际覆盖范围记录结果与未验项。本文不授权清库、重建或改写迁移。

<a name="交接摘要先读本节"></a>

## 历史交接与原型

[#160](https://github.com/XiaTian-X/DayForge/issues/160) 和 [#161](https://github.com/XiaTian-X/DayForge/issues/161) 的早期交接、未采纳的布局与配色建议、合成数据原型测量均保留在[原版完整记录](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/DESIGN.md#L1-L344)。接手时按现行决策和目标版本核对，避免沿用旧浏览器尺寸、原型占位页或当时的分支进度。
