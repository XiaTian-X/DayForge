# 打卡伙伴一期 · 全量中断后的 Mi 6 复验

## 为什么还要单独验证这些操作

[12 月 4 日结束的原全量](2026-11-30-companion-delivery.md#防误撤销候选的正式全量)在两处崩溃，另一片大量用例被清理保护拦住。仅看总数无法回答用户能否保存第一笔指标，也无法判断旧计时提醒在升级后能不能继续单独处理。

按[一期规划](../designs/2026-11-30-companion-delivery-plan.md#六验收矩阵与完成条件)点名的完整类、三类打卡和后续、双包、账户、停靠、跨页以及升级入口选取 57 类、437 个方法。这个范围用于定位用户旅程中的缺口。发布仍按仓库正式全量、近发布表现及各自专项判断。

**一期核心 57 类、437 项已有同一对普通安装包的完整类通过记录。** 在同一应用上更新仪器后，三个独立批次又通过 58 项。两种仪器分别列出，不能相加宣称全量通过。当前应用及复验见[填写指标时的跨帧操作](#填写指标时的跨帧操作)和[计时恢复的真实窗口](#计时恢复的真实窗口)。每次换安装包均分开记录。

## 原候选的缺口

`e379f78a` 在这个范围的正式结果为 159 通过、69 项首先遇到清理保护、209 未报告。后两组中有 143 项在正式运行前已有同双包的独立通过记录。剩下的 135 项后来都取得了独立方法结果，其中 130 项通过、5 项失败。此处只核对每个方法有没有实际运行到断言。包含失败的批次仍然失败。正式总账维持原判定。

原普通应用和仪器的实装摘要见[安装包与设置导入复验](2026-11-30-companion-delivery.md#同一对普通安装包的独立补验)。以下各批在同一台 Mi 6 分别安装相同双包。表中包含前置类和相邻控件，不能把各批数字直接相加作为去重方法数。

| 验证重点 | 结果 | 进程 | run | XML SHA-256 |
|---|---:|---:|---|---|
| 角色姿势与手势、目标决定、指标草稿、窗口和卡片 | 79/79 | 19914 | `a935a4119e8b49868aa37bbdf6200a45` | `17bac8ffa690217b629243a2dee9f58f1124419edc634f3ec39aa8f1ea85542e` |
| 两个目标的来源、旧计时、小组件及设置兼容 | 28/28 | 21441 | `20db594b76f44ee9a2573441603c13f1` | `6c6b2cf198dd720d26f4791de97b48c388621e66c3401f6d41a7c40c71cd3f6f` |
| 独立指标、计数准入、计时后续与小组件 | **42/47** | 22612 | `3bbe8c8a4bcf49cebbf97f90be37a95c` | `d6c2fbc2160d8651015eea561c8e30843f9fd9291e2c7fc6c17504ce29dfc775` |
| 旧计时提醒的单独升级 | 3/3 | 23886 | `7d072fc3e1f842f5867c8315cbd10f2e` | `88a292861b657282924391359d17a1d848cbb6e61cc25030bec41b808aeb625b` |
| 旧会话、下一次开库与真实调度器恢复 | 19/19 | 24683 | `43f79e8f9bc941379e3af5d309353e5e` | `7a25c61ab40a2560963308b6a60dc25ff55cbfffa804f6ee46525615a98ff1e0` |
| 计时持久化后继续家庭打卡 | 16/16 | 25673 | `fc1260bdabb74de29b28989f1db0bda5` | `3292dd2f004ac06dc34eb43aff10b4aabeeaacc8d7ba5021a60b2ebdbd20da2f` |

旧会话及后继开库复验中，原超时方法的准备、业务、清理分别为 28.889、109.918、2.186 秒。计时后接家庭打卡的两场旅程共核对八个原请求和四次真实 Worker 成功返回。首场的队列快照取于准备完成后，次场承接三个终态 ID。暂扣的后台确认在另一笔打卡期间申请，实际确认事务在那笔本机提交后开始。保留结果的一张画面仍同时显示处理状态和已保存说明，不能据此认定整页已空闲。

## 五项失败各自说明了什么

**第一笔指标可能触发图表异常。** 在 `IndependentMetricConsumerPhysicalTest` 的迟到交付场景，Vico 报告空曲线异常。原组件只在有数据时显示图表，却会在空窗口向仍存活的数据源提交一条零点曲线。稍后首次显示图表、订阅上一次提交的模型时，就可能失败。详情页和展开的指标卡共用这段代码。日志没有证明记录丢失，也没有测出用户遇到异常的概率。

修订后，窗口为空时只显示空态，退出该次图表和数据源。出现数据时用同一份非空点集构图并格式化横轴。窗口保持非空时仍沿用原数据源。测试检查了首点像素、追加记录、仅有两周前的历史时切换 7 天与 30 天，以及清空所有记录。时间窗口、分组和业务写入规则沿用原实现。

**两个小数场景的测试输入与期望冲突。** `IndependentMetricOpaquePhysicalTest` 建立的是零位小数的指标，输入 12.5 后却期望它保存一位小数。首例实际读回 12.0 和 7.5。另一例有三行，找不到预期的另一笔 12.5。修订明确把本测试的公斤指标设为一位小数，确认表单里真正可编辑的值为 12.5，继续核对原值、权限、原请求和过期操作。整数输入仍使用原规则。

**两个小组件场景混用了操作入口。** 缓存的 Glance 计数回调无法区分新点击和重复派发。原业务会要求刷新。旧用例直接期望数量变化。复验分别核对旧回调拒绝写入、请求刷新，以及重新取得当前展示凭据后从生产计数任务入口新增和撤销的结果。普通计数撤销须对应原 UUID。倒计数的减号仍按原进度规则处理。测试调度器收到刷新请求只能证明派发，桌面实际重绘、用户点按和系统提示另验。

## 两次崩溃的处理范围

设置导入保留了原 Compose 调度。短进程两次通过，仍需在长分片观察。另一处崩溃涉及测试自己的独占冷读。两个相关完整类共用已有的单线程 Room 执行器，让 Room 的异步刷新在外层事务退出后运行。每次重开仍取当次数据库和读取许可。新增检查覆盖真实还原后再开库、事务内通知尚未送达、事务成功结束后通知恰好一次和原持久内容不变。其他线程仍须被拒绝。关闭或排空失败时原清理保护继续生效。正式应用没有采用这个测试执行器。

## 原候选中三组恢复证据的边界

- 升级用真实旧格式文件。两个新停止分别跳过和填写，旧提醒仍可核对。填写值即使与历史相同也要产生独立记录和一次待同步请求。切换账户再回来，旧查看和旧确认都不能复用。签名 APK 覆盖升级和跨进程续办另有各自记录。
- 旧会话同进程复验中，原来超时的方法准备、业务、清理分别用时 28.889、109.918、2.186 秒。随后同一进程可以开库并恢复调度。它不能证明长分片当时的清理已完成。
- 14 项计时后紧接两项家庭旅程。第一场在准备完成后读取的两个队列没有旧 ID，第二场承接了第一场三个已终结的 ID。两场分别核对五个、三个请求的确认，四次真实 Worker 返回成功。暂扣的确认在 B 打卡期间申请，实际确认事务在 B 提交后才开始。保留结果的一张画面中仍同时可见处理状态和已保存说明，不能据此确认整页已空闲。

## 图表修订候选

`56c2131331dc9e5f2996e06036e7db91810bf638` 的生产变更仅在[趋势图](../../android/app/src/main/java/com/dayforge/ui/components/TrendChart.kt)。其余修订在仪器侧。普通应用、仪器的实装 SHA-256 分别为 `ac98e6cfcd0ff4519577732ef01c4b61ee4b5f6c5f4b12707729c581b012a686` 和 `1a17a19b74a1bf9ecd986af936235ddfdde5296de6953f6aef697a38e6e885c3`。

| 复验 | 结果 | PID | run | XML SHA-256 |
|---|---:|---:|---|---|
| 趋势图、指标详情和输入 | 71/71 | 28346 | `c97a080319704552b6afcf55406591b6` | `d029326f5a685b345459529edfef10ce0c34cb1aa3f64505ce8d6138d6714a39` |
| 小组件回调与真实任务 | 15/15 | 29844 | `7a80d1829ac842318efc7009d0ba5b75` | `7f791f857964c201ce03121ae261bc7ef0557a93b2ad41f47858bb723a7eb33f` |
| 冷读、证书输入及相邻类 | **44/50** | 30982 | `6af62abbdd1b4cdfa80d7b5241bd2d33` | `f10c365c0402a967a7e2c4a69f1a969f31332ca5cb26a2ea4be3b22d29d721f2` |

原五个失败方法在前两批中全部通过。原迟到交付方法实际运行 26.826 秒。新增的首点、曲线及空窗口画面检查通过。另把同一份新仪器配回原应用，原生发现并执行完整 `ChartAppearanceTest`，也通过 7/7。该对照没有复现旧异常。首次发现异常的是带真实保存和迟到交付的另一方法。代码修订消除了向数据源提交空曲线的路径，画面对照本身不足以估算异常频率。原生对照 run `16214af3bb594c8d946670a2d6db17f3`，逐项原输出摘要 `b8c4a5ef4ed7b26a148a272936b373abbeed08570bdde6c04c0d2d6d800c6a62`。

原第 1 片的崩溃方法运行 5.441 秒后通过。真实通知、异线程拒绝和还原后的新方法均通过，进程报告了全部 50 项。六项失败都在 `G0FrozenDomainInputs` 核对固定表集合时报告 `G0_CHECKPOINT_TABLES`。旧清单相对 v20 已少九张表，v21 另有逐次停止表。故意增加额外表的拒绝用例也会遇到这个错误，不能只凭错误码把原因归给新增的一张表。原规则、失败和未走到的后续断言都保留。

## 图表、小组件与冷读的复验入口

在对应提交和已授权的 Mi 6 上，从仓库根执行 `./tools/verify android-targeted`，每次传下方一行所列的全部完整类名。先按最新同机时长和未测部分重新估算。此次构建上限 3,600 秒，普通单项参数仍为 150,000 毫秒，方法已有的显式时限保持。首次三批的整批上限依次为 2,700、3,600、2,700 秒。各批结束后核对 XML、实际测试进程和两包释放。任何一个定向退出值都不能替代正式全量。

```text
com.dayforge.ui.components.ChartAppearanceTest com.dayforge.ui.components.LinkedMetricInputsTest com.dayforge.ui.components.MetricCardTest com.dayforge.ui.components.TrendChartTest com.dayforge.ui.screens.metricdetail.IndependentMetricConsumerPhysicalTest com.dayforge.ui.screens.metricdetail.IndependentMetricOpaquePhysicalTest com.dayforge.ui.screens.metricdetail.MetricDetailReadLifecycleTest com.dayforge.ui.screens.metricdetail.MetricDetailScreenTest com.dayforge.util.FiniteNumericInputTest com.dayforge.util.NumericInputUtilsTest
com.dayforge.widget.checkin.CheckInActionCallbackTest com.dayforge.widget.checkin.CountWidgetTaskEntryTest
com.dayforge.data.repository.G0ColdNativeReadBoundaryTest com.dayforge.data.repository.G0CountBlockNodeSourceTest com.dayforge.data.repository.G0CountBusinessBlockCodecTest com.dayforge.data.repository.G0CountBusinessBlockSafetyTest com.dayforge.data.repository.G0CountCertificateInputTest
```

## 填写指标时的跨帧操作

`56c21313` 的后续实测暴露了两个需要区分的问题。

**计时达标后第一次点填写没有打开表单。** 用户在 A 的表单输入 12，B 倒计时自动达标。A 的原窗口和草稿保留，改成 13 后已从 Room 读回。随后处理 B 的目标，返回层级页并点 B 的具名填写入口。点击已经进入处理流程，准备发布表单时却读到过期的数据库操作绑定。目标进程 2074 在 12:01:15.703 记录拒绝。11.234 秒后测试报告超时，截图仍有填写按钮，没有输入框。这次没有取得跳过及后续完整终态。逐例日志 SHA-256 为 `8955136ba1d9fe72b7bb8d152701c61f83237bf6b529257f703737dc82ca4853`。

**另一次拒绝发生在小组件用例的准备阶段。** 进程 14939 在 `CountCommandInputs.locator` 查询前发现已经结束的来源。根据最后的习惯编辑读取和没有启动界面的时序，最可能在准备父计数时就停下了。没有证据表明这一例已进入小组件表单。原日志无法确定哪次操作留下了该来源，也没有证明它和计时菜单的拒绝同因。

下表是同一版随后执行的批次。两项失败分别在贯穿旅程和指标交付批次。

| 范围 | 通过 / 报告 | 进程 | run | XML SHA-256 |
|---|---:|---:|---|---|
| 打卡回执、核实和撤销 | 58/58 | 32604 | `9b8c39ea80d94595a0bfd24c56966c1d` | `08111296ef28415aec6fe8a8ee13c990558b0b35e66110fcdedc0faf37b25474` |
| 贯穿旅程、包库和布局 | **34/35** | 2074 | `7530063b7467481e89e1bd847a5e2f87` | `2b03fe9d1dfec74161d93436b388c7b763fc89f555c485fa70b8509696d27ff0` |
| 首页、目标页和导航 | 115/115 | 6356 | `dc3e22497fef45d8ab4cf43b67574309` | `9532c84ad2df9ee9e61737e8ec27ac2c4d4c17a99f18ce131dbf88ec4ce3906c` |
| 图标、主题与设置 | 86/86 | 8102 | `b93e9402f9284d4dbe28b5536c0e8f9c` | `43e4e357872200806e4b1d21d875139acedd630d3aa94961f0a0fd2cfa2c7095` |
| 目标、姿势、手势和后续 | 86/86 | 9296 | `261cd79677004607a41cac87612b54ff` | `7dc76c39bed05c5e120053b31654ab9ba39fd80f71f076c3d392cd5643871471` |
| 指标交付和计时 | 39/39 | 10909 | `325b0a5422014ef4be6f56814f51bd10` | `b3f02d0a3da071e1bc9de28e0e3ff86a963ed4d117cbeb7757f521e2422f95b9` |
| 旧计时提醒单列 | 3/3 | 11849 | `e2ddcb9d9e5249dea065bb1863095c81` | `37f98ca994d6ec79a2a5cce9f6520eed80f3d20d73cb7a4157c51ab6e6eac094` |
| 计时后进入家庭旅程 | 16/16 | 12587 | `acb71297293041579c343275c8528c93` | `b6c27cc38564442ab72c040060f84dbe047ba0598262baf682bfc7e27b1eaf9f` |
| 指标交付后进入设置 | **26/27** | 14939 | `4c9790f093754de2981288aaf3411a79` | `36bab54ebd29cd87ebc451aa787d1f2bea5c1f36c77299e0dde9ed38d1163f4a` |

### 修订与同机对照

[计时菜单](../../android/app/src/main/java/com/dayforge/ui/components/MetricInvitationMenu.kt)及[打卡后表单](../../android/app/src/main/java/com/dayforge/ui/components/PostCheckInDialog.kt)都保留原页面或编辑器的协程作用域。在进入依赖原来源的调用前使用 Android 主调度器，使协程跨帧恢复时带回原操作的线程上下文。原仓库调度、事务、账户检查和失效拒绝继续执行。菜单从组合中移除时，原挂起读取随其取消。仅收起下拉、退后台及表单离页不在这条取消检查内。失效输入不会自动重试或转给其他来源。

| 同一仪器分别配两版应用 | 修订前 | 修订后 |
|---|---|---|
| [菜单的三个方法](../../android/app/src/androidTest/java/com/dayforge/ui/components/TimerInvitationContextTest.kt) | `56c21313` 为 2/3，跨帧后原来源变为空。移除菜单时取消、失效拒绝均通过 | `30f2c8b5` 为 3/3。另跑原跨页旅程及目标相关类 14/14，原旅程在 114.507 秒完成，保留原 12 秒等表单上限 |
| [表单的两个方法](../../android/app/src/androidTest/java/com/dayforge/ui/components/MetricDialogContextTest.kt) | `30f2c8b5` 为 0/2，编辑及提交前最后一次写回草稿的回调跨帧后原来源均变为空。后者尚未进入录入回调 | `4f2f0e8d` 为 2/2。编辑、最后一次写回和录入回调都在挂起后保有原来源。退出后复用同一个受控工作线程，线程上没有残留来源，已结束的原来源继续被拒绝 |

对照用真实 Compose 帧与数据库宿主，回调检查绑定，不写指标。旧对照读到空来源。原跨页旅程读到非空但过期的数据库操作租约，小组件准备阶段读到已结束的来源对象。三次观察分别保留。不能凭对照还原原旅程的每一次线程切换，也不能推断普通发布版的发生概率。受控工作线程的结果不能排除共享 IO 池中尚未定位的失效来源。原先失败的交付方法已在修订版的同顺序 27 项中通过，用时 53.003 秒。

- 菜单原生对照 `a7bdfa051e634fc0b51db6b9f1bda63b`，逐项输出 SHA-256 为 `527cdab89d79c55140234ffcdb7da459e7d68d3c32e43104c9d6729ec8a9768d`。
- 表单原生对照 `7d2fe98cfcad434f9ab9f67a2be672de`，逐项输出 SHA-256 为 `28800615973c0eae47f051e1be7981fffba292962957d9af74c762ba09067f9e`。

复验时先用 `./tools/verify android-targeted` 运行对应的完整类。原生对照仅在同一隔离签名、包名与接口兼容时，将修订前应用与本次测试 APK 配对。先做原生发现，再重新安装并核对设备上两个 APK 的摘要，整类执行并保存全部原始状态码。两次对照均有方法返回状态 -2，宿主校验据此退出 2。各自清理均已核实。跨页旅程使用真实停止、目标决定和指标表单，另核原请求及跳过结果。

### 仅修订菜单的版本

`30f2c8b5` 应用与仪器 SHA-256 为 `075263d066881f6b78884995f013f1f9fe744c5935978e5267333ae2cd62beae`、`abd02920a411145f94cd8122bf87dc50672be714ee1a11cd6d38f4be3737d64f`。

| 范围 | 通过 / 报告 | 进程 | run | XML SHA-256 |
|---|---:|---:|---|---|
| 计时菜单跨帧、移除与过期 | 3/3 | 16613 | `2b751a2114ae49f7a5dfa406c0b92f50` | `52057be850673f2d52eed136152f6fdd4b6c158fef59cca9740e65a63a9c9cdf` |
| 跨页旅程和目标来源 | 14/14 | 17375 | `38ec291817ad4fe4a995e992450afc7e` | `88219928c621f983a08c95ab36c51afa89a4e2df03277b804490f36d1de65f5b` |

### 同时修订菜单与表单的版本

`4f2f0e8dfc19b77bf98b2495f51b0de5ce0598d3` 应用与仪器 SHA-256 为 `944439c5324fa6607ee450b8bf08dcbda9c84aeb7b20c73945531469d88e5f94`、`bcad0b7627afd1e5dd52466d2567db55b5649357be3879fe8538c91aecf9e4ad`。

同一对安装包的通过批次合计覆盖 579 个不同方法，含下方 57 个核心类的 437 项。另有两个批次未通过。完整保留两次计时批次，因为原进程在第八项中断。下表不能代替正式全量。

| 范围 | 通过 / 报告 | 进程 | run | XML SHA-256 |
|---|---:|---:|---|---|
| 表单输入、提交和跨帧来源 | 2/2 | 19266 | `34ca6e87e10f46d583f5b233215bcee6` | `26fec91b11f9dd9950eadd4362cd4fe8f2c5521194292262cf3ec0d7001fc1bd` |
| 来源保护和指标表单 | 18/18 | 20029 | `cdf38cfd6ee148ec987dab536f66d39d` | `92d6e08b89c9dbf71743999043a89e23803eed2d6f2dd21f0ec944b11c0f7012` |
| 指标交付后进入设置 | 27/27 | 21007 | `50a8b23edec9426ba95a0cfd8bac1305` | `1e9ba895d20838d0fe8eacf6ab78ea615d3129b6c8bc8b0c5da345ce135f1341` |
| 计时菜单跨帧、移除与过期 | 3/3 | 23001 | `dff7167679e8452c9d11d8141827951a` | `bf785017a4f1b23c1d35de1efd9a118e59d4c93c2aa655b1be7d6126e62e42a4` |
| 贯穿旅程、包库和布局 | 35/35 | 23800 | `fa7c432ada7e4275bd6ad2b93c77ea64` | `c98bf28efe6cbefce5352f6d232d62204ff12d5f1d05e161a50cb86699c3d09e` |
| 打卡回执、核实和撤销 | 58/58 | 25641 | `f0e221a7f83b4fc09e87142f69e37ada` | `9bf3354630ca7555a142069f6c283d139fb0eb3d42c4e284ee41b956773665a8` |
| 首页、目标页和导航 | 115/115 | 26566 | `d2de6a0c5a0148bb8928dcf0ec782597` | `fe5c4c216ae49abc0bee11d33b493da718286d8b44f417901dd645c2f3e5e5e6` |
| 目标、姿势、手势和后续 | 72/72 | 28284 | `899c6d38be444da2955556d0970e74a1` | `6c7e53364804108ac6a756283591f50f274ee6ddd1010c100a3cfd6475cda934` |
| 指标交付和计时 | 39/39 | 29657 | `f5df7ef63e2449bda862706ef0b72ebb` | `13de9f0352800c8402e4438c9e212059e2311cb3e7d6e3e5f117d86acf21f372` |
| 旧计时提醒单列 | 3/3 | 30740 | `5a559bf793da43548650bb4f5b9af897` | `7e7d938bc8df6c1101ab42e8f1e679820576bc75c53e78f45f7a4a34ed495f04` |
| 计时后进入家庭旅程 | **7/8，另 8 未报告** | 31537 | `9095519422a94b94983f142e340fc55e` | `cbaf73aaba88601878fa7e4a0d7025b33695a5d6cbfd31c5a10f56df18f85bcd` |
| 图标、主题与设置 | 86/86 | 381 | `b380083028cc48e9a639577e9433230b` | `8251db750bae508b8286d5402640fc563d67680a8c7ff12da2341ae3e87952bb` |
| 趋势图、指标详情和输入 | 71/71 | 2951 | `78a752c8c9af4b35a104eaf8b5b27b85` | `7e3159c1946df6357309121fcd60a4aa9dddc34b3236efcb578de3d7232c26ab` |
| 小组件回调与真实任务 | 15/15 | 6238 | `f6b1f652bfd8457d9894982ae9189f42` | `98166dda505d54c0433ddff245995ade5ef6131fdf3a4b4c0be22b87975f2721` |
| 旧会话、后继开库和调度 | 19/19 | 7293 | `25d26987439c4e1f8d3aa76cfcdb6a49` | `890c92c65db8944bec24e99d6c3dc2e3455b71ddaebbcc593ed6c90aad3f3e29` |
| 计时后进入家庭旅程 | 16/16 | 8208 | `1ed2e9f6bdb04935a02a0f84107519ea` | `1a078cd3a53a35febca4e243640035679daa9ccffb6984bf4581169b66b3c7df` |
| 旧回调迁移 | **0/2** | 10702 | `7aef47dae8dc4c65833428110cdf161e` | `da4395070d8bb41adbc932125fc3eeca34919325cede3b9263835c47c1965455` |

**计时窗口销毁。** 进程 31537 在测试恢复倒计时后销毁目标窗口时发生 Compose `SlotWriter.removeGroup` 越界。线程快照显示测试已进入清理，尚未观察到指标窗口。无法确定测试为何先进入清理。首批原覆盖文件为空。相同安装包在新进程中以同一顺序完成 14 项计时和两项家庭打卡，16/16 通过。两批均保留原时限。

**旧小组件的系统提示。** 两个方法均在等包含原文的系统无障碍通知事件时触及 5 秒上限，后续的重复派发断言未执行。独立的真实计数任务验证不替代这里的可见提示判定。

### 一期核心范围的完整类

下面按同一对安装包的成功批次列出核心类。run 前缀与上表对应。括号内为该完整类的真实方法数。一个批次可能另含相邻类。只计算同一批中完整发现、实际通过且清理已核对的类。表外运行的失败和缺项保持原判定。

| run 前缀 | 核心方法 | 完整类 |
|---|---:|---|
| `cdf38cfd` | 14 | `PostCheckInDialogTest`（14） |
| `50a8b23e` | 11 | `SavedMetricDeliveryConsumerTest`（9）、`SavedMetricDeliveryReopenTest`（2） |
| `fa7c432a` | 33 | `CollapsedCheckRollbackJourneyTest`（1）、`CompanionCountComparisonTest`（4）、`CompanionLibraryTest`（12）、`CompanionNavigationJourneyTest`（3）、`CompanionRotationWindowTest`（1）、`CompanionSettingsTest`（4）、`CompanionSplitWindowTest`（1）、`TimerMetricStopDirectUpgradeTest`（2）、`TimerMetricStopTrustMigrationTest`（5） |
| `f0e221a7` | 54 | `CheckCompanionFirstReadPhysicalTest`（2）、`CheckInServiceRefreshTest`（19）、`CompanionCheckButtonTest`（2）、`CompanionCheckFactPhysicalTest`（1）、`CompanionProgressReadTest`（9）、`HabitCompletionCoordinatorTest`（21） |
| `d2de6a0c` | 101 | `CheckInMetricPromptTest`（2）、`CheckInServiceTest`（15）、`CheckProjectionConsumerTest`（6）、`CompanionAccessibleTimeoutTest`（2）、`CompanionCountLocalReceiptTest`（2）、`CompanionCountReadingCardTest`（2）、`CompanionInteractionPhysicalTest`（11）、`CompanionLargeTextWindowTest`（3）、`CountButtonCommandPhysicalTest`（16）、`DashboardViewModelTest`（20）、`EntryNavigationTest`（2）、`KanbanCompanionPlacementTest`（1）、`NestedViewModelTest`（12）、`ReplicaPresentationGateTest`（7） |
| `899c6d38` | 59 | `CompanionArtTest`（3）、`CompanionBubbleGestureTest`（2）、`CompletionPromptEpochTest`（7）、`DayForgeWindowTest`（9）、`GoalCompletionDialogTest`（1）、`HabitLifecycleCoordinatorTest`（18）、`HabitTimerCoordinatorTest`（6）、`LinkedMetricCoordinatorTest`（11）、`WidgetGoalEpochTest`（2） |
| `f5df7ef6` | 39 | `CountActionGateTest`（7）、`HabitGoalEpochIdentityTest`（3）、`LegacyTimerGoalReviewTest`（4）、`LegacyWidgetTimerClaimTest`（8）、`MetricSubmissionPhasePhysicalTest`（5）、`TimerCompletionFollowUpTest`（12） |
| `5a559bf7` | 3 | `LegacyTimerHintUpgradeTest`（3） |
| `b3800830` | 86 | `AccountIconImportTest`（35）、`IconPackArchiveTest`（21）、`SettingsThemeIntegrationTest`（8）、`ThemeCatalogRepositoryTest`（22） |
| `78a752c8` | 13 | `IndependentMetricConsumerPhysicalTest`（9）、`IndependentMetricOpaquePhysicalTest`（4） |
| `f6b1f652` | 8 | `CheckInActionCallbackTest`（8） |
| `1ed2e9f6` | 16 | `CheckHouseholdJourneyTest`（2）、`TimerServicePersistenceTest`（14） |

## 计时恢复的真实窗口

`4f2f0e8d` 之后的两轮调整只改变 Android 仪器和记录。三轮实装应用的 SHA-256 相同。上方 437 项来自原仪器的独立完整类，换仪器后另列。

### 显式排队的试验

为排查设置页组合崩溃和计时窗口销毁时的崩溃，`ec2d7063` 在设置配置类及恢复倒计时的单个方法中试用 `StandardTestDispatcher`。两处崩溃没有共同根因的实证。以下两个批次均未通过，仪器摘要为 `c1515614ab038d0103d2ee6b2f8d976e833fc7b468f3fa4da63a85006c4f4943`。

| 范围 | 通过 / 报告 | 进程 | run | XML SHA-256 |
|---|---:|---:|---|---|
| 计时后进入家庭旅程 | **15/16** | 11460 | `12d28f27339e43fe99af8d389e6b5441` | `311669a2eaa4e3767ced99519947bd1f6c0ed1402647c7863cf6cb8f88314b17` |
| 指标交付后进入设置 | **23/27** | 13854 | `6778c2a931f34872bdf29085cc1e15f8` | `12a12b16191cc5846f9538cc4fffb913a9ee0c44363307a95d03d58837a7eb57` |

计时方法已核对原停止、目标决定及后继指标资格，但点击跳过后表单未按时消失。目标进程 11460 记录到 Room 拒绝在主线程开启事务。结合当前 Compose 测试库、协程及 Room 的实现，可能是显式测试调度器与帧拦截器并存，移除其中一个后仍有主调度器。没有直接采到当次协程的完整上下文。保留 Room 原拒绝。设置配置有四项在原 5 秒内未满足条件。两项还在等导出选项，另外两项未等到测试注册器收到导入请求。没有实际交付文件，不能归因为系统文件选择器失败。已撤回这次调度试验。

### 最终的计时和设置复验

`571406ddf249e8e3200e83af48c9c0ab4b2b0acd` 保留了测试体退出前的错误记录，设置使用原调度。仪器摘要为 `4651df8e75c6899bdd3b019d26ff2ae19a051a25eb358c68639a9ef73e25246d`。

[恢复倒计时的用例](../../android/app/src/androidTest/java/com/dayforge/domain/service/TimerServicePersistenceTest.kt)在 API 29 起使用 Android 窗口帧。它从原持久开始记录恢复，由服务真正停止，必须先看到目标窗口。确认前没有提前启动同一停止的指标窗口。两次操作都核对原 Activity 和会话，再对唯一、可见、启用且有焦点的窗口中的实际控件发送触摸。跳过后在原 5 秒内同时检查该窗口销毁、所有已挂载应用窗口中都没有表单标题。随后核对跳过状态。旧请求再次打开的 Activity 确实启动，检测到目标已变化后退出。原时长和待同步队列不变。

[窗口检查](../../android/app/src/androidTest/java/com/dayforge/domain/service/TimerFollowUpWindow.kt)使用与原 Compose 检查相同的合并语义和文本匹配。输入投递到目标应用的视图。Mi 6 的日志记录了目标及指标窗口各自的按下与抬起。API 26–28 没有对应的公开窗口枚举接口，沿用原 Compose 规则、触摸和断言，未在这些版本实测。该方法用时 20.381 秒。随后同进程的两项家庭旅程记录到四次 Worker 成功。第二场的后台确认申请进入另一笔打卡的前台窗口，实际确认事务开始晚于该笔本机提交。平台帧旅程通过不能证明原测试帧环境的崩溃已经消失。

| 范围 | 通过 / 报告 | 进程 | run | XML SHA-256 |
|---|---:|---:|---|---|
| 计时后进入家庭旅程 | 16/16 | 15328 | `97de3b6361274bb7891065daa1810b92` | `199dec926a1176980418d5d571423e6924ab63cd4a73753d348d018231be1183` |
| 指标交付后进入设置 | 27/27 | 17679 | `2f955cc63b74482a978ecd9a1745fd13` | `467b701e764ab4c2112500ffb6c0396875c07661bca7bfac720e89b182e5afed` |
| 跨页旅程、图表及两组跨帧对照 | 15/15 | 20181 | `9d8408fd5687419ebaab535f603e5a62` | `9c574334ce6149e1967f5ae14aaefbb98c1a301bf353ebe9107a914576e32806` |

### 旧计数回调的独立前台对照

为了在通知超时后也能核对业务结果，另取 `4f2f0e8d` 的干净工作树，应用[前台观测补丁](../testing/companion-widget-foreground.patch)，单独提交后运行下列完整类。补丁摘要为 `6bfa5df604308cc42d3bbe3503868d2a3648475af4cc7f9557bbc4d81757ffbc`，应用后的 Android 树为 `0835cd08991e5562a7d82a76b16bcba9337c56d9`。只在该仪器对照中让隔离应用的空白窗口处于前台，收窄本次仪器订阅到本包，并展示一条独立短提示。后者不能满足原事件断言。两项各保留原 150 秒限时，含余量估 630 秒。

```sh
DAYFORGE_BUILD_TIMEOUT_SECONDS=3600 DAYFORGE_TARGETED_TIMEOUT_SECONDS=2700 \
  ./tools/verify android-targeted com.dayforge.data.repository.LegacyWidgetCallbackMigrationTest
```

Mi 6 run `f31847dd6b9b4e97ae160433e15f4a68`，PID 19354，**0/2**，XML 摘要 `fd5867438c14ed2e0a90349884675de649a8dc701cc91b6d9991f70e5f2442f4`。实装应用与仪器摘要分别为 `6fd9dccc1d185962f3a2461a98bbf6473d3eddfe01c407c66fd5f684c6725f0c`、`31177a9c8173247c9ce747a57e610495f4227972b5c3ef5a6e7c3646b35ea354`。与正式双包分别记录。

普通加一和倒计数减号的缓存参数均可按原格式读回。每例两次派发均返回，两次整库对照均未变化，刷新请求累计从 1 到 2，新增完成记录和对应出站操作均为零。两个窗口场景都核实了前台条件、关闭和订阅恢复。隔离包的通知当时关闭，无障碍处于可用状态。真实提示与独立短提示都没在各自的 5 秒内收到符合条件的事件。缺少事件不能确定用户是否看见提示，也不能归因到某个系统设置。未改系统通知设置。旧用例和本次对照都保留失败。

## 同版近发布实测

`571406dd` 在 Mi 6 上关闭覆盖采集，使用真实 Widget Worker。四档对照 run `763ebc662c5e4d6eaaff28f0c7293a7e`，PID 21575，**4/4**。XML 摘要为 `15b8411507a6627184170225185e36a352a0d3c49502cbc3af875dc63d284240`，轨迹摘要为 `12992cc275fc246b7a338724b4d270dc372a90d455277dd3ab3b5c2d208b785c`。两只隔离包及进程已清理。

每档依次给两项习惯各记一次。每笔都核到一条新增事实。下表单位为毫秒，斜线分开两笔。第二项接纳以第一笔触摸请求为起点，其余触摸耗时各自从原触点计算。界面时间是自动化首次观察的上界。

| 档位 | 首反馈 | 接纳第二项 | 触摸到本机提交 | 提交到首次已存反馈 | 触摸到后续已存语义 |
|---|---:|---:|---:|---:|---:|
| 关闭 | 38 / 46 | 63 | 3,297 / 4,737 | 4,527 / 3,464 | 7,824 / 8,200 |
| 旧设备计数 | 108 / 65 | 188 | 5,209 / 3,697 | 2,934 / 3,871 | 8,142 / 7,568 |
| 简洁 | 69 / 56 | 111 | 3,409 / 4,617 | 61 / 33 | 7,422 / 7,747 |
| 完整 | 38 / 54 | 117 | 3,265 / 4,496 | 45 / 49 | 7,105 / 7,420 |

完整档在触摸后约 3.310、4.545 秒观察到已存，比后续已存语义分别早约 3.796、2.875 秒。简洁档也能提前显示本机回执。四档均可在第一笔提交前接纳第二项。旧设备档首笔首反馈超过 100 毫秒，所有本机提交和已存反馈都超过 500、700 毫秒参考线。每档只有一组，不能归因于某个形象或推断人的等待感。

逐张检查四份候选截图。完整档小熊猫在第一张卡旁，气泡点名已保存在本机，跨到下一张卡的上边缘。截图中两张卡的打卡按钮和右下角新增入口均可见。关闭档与简洁档这张较晚截图没有角色，旧设备档可见卡片内的小熊猫。单张截图不代表首帧或整段操作。拖动窗口共记录 50 帧，1 帧超过应用期限，窗口回调未丢失。按轨迹对齐的 50 次显示均按时呈现。两种指标的含义不同。

### 同一请求的后台确认

独立的 `CountFormalVisibleJourneyTest` 仍为 **0/2**。此旅程直接挂载业务页面，没有统一伙伴宿主。两页均完成原业务终态检查，第二次触摸没有生成第二条命令，真实 Worker 成功退出。同一计数请求的后台确认和前台交付没有重叠，指标确认与交付也没有重叠。保留原重叠要求。下表以计数触摸为计数相关各列的起点，指标提交则从自己的输入起算。单位为毫秒。

| 页面 | 计数反馈截图返回 | 计数提交 | 前台窗口结束 | 对应确认事务开始 | 指标提交 |
|---|---:|---:|---:|---:|---:|
| 首页 | 164 | 3,315 | 5,110 | 9,302 | 3,445 |
| 目标页 | 142 | 2,519 | 4,253 | 11,365 | 2,270 |

已查看两页各七张阶段图及失败时补存的两张图。早期计数反馈只见小点，指标提示图仍在过渡。两页输入图均可见键盘覆盖表单下部，后续已实际录入。标为下一操作候选的两张图仍显示后续处理表单。终态图可见 1/1，无遮挡。不能用候选截图时刻证明实际首次可操作时间。

run `107b19d6303c4897b478be22e0f3cb00`，PID 22674。摘要复核保持失败，`summary.json` 的 SHA-256 为 `63365e9ed0b0c8680583c70b001dc3053e6e27f2853f1f032220ac868d4cdc5e`。两只隔离包和进程已清理。

## 新候选的正式全量

Mi 6 的原生发现 `0105d4b3986c4c659cb47d6d8770c35c` 取得 6,081 个身份。相对上一次增加七项，未移除或重分配旧方法。新增的图表、菜单和表单六项已有本次同双包实测。还原后冷读通知单独预留 150 秒。另保留三处崩溃和受中断影响的完整计时组合的时长下界。身份摘要为 `e4d79c1c2ead53437be5812f8f7d9176b68922feb93fc7b877ba1a6024658ced`。逐项估算和实际执行结果分别记账。

| 普通片 | 方法数 | 含余量估时 | 上限 |
|---|---:|---:|---:|
| 0 | 2,053 | 50,570 秒 | 51,300 秒 |
| 1 | 1,967 | 52,909 秒 | 53,100 秒 |
| 2 | 2,058 | 46,467 秒 | 47,100 秒 |

另有三项真实 Worker 必须在专用进程连续运行。构建、Worker、覆盖校准和收尾共预留 11,700 秒。正式宿主上限仍为 45 小时 20 分钟。计划摘要 `5aaef3e5bb855dd13747d44fb70991e5a766ff645e02a62c61a93975d9e44e84`。没有改变原有单项时限、业务断言或性能要求。

12 月 4 日 17:36 启动普通 run `5d27a6dfb1764b3b89ae3cd9e17a06c8`。终态尚待核对。
