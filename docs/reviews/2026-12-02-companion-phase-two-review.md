# 打卡伙伴二期独立设计复审

2026-12-02。三名未参与原稿的审阅者分别检查长操作交互、目标与挑战成长、证据与验收方法。复审对象是二期 `4afa9a04`，对照一期草案 PR #407 的 `7be76eac`、项目计时与挑战决策、Mi 6 交付记录。发现按用户实际可触发的操作复核，两份设计已就地修订。结论为**可进入分镜和只读试演**。长时体验、Android 行为和发布验收仍需实际结果。[修订后的交互方案](../designs/2026-12-02-companion-phase-two.md) · [修订后的成长方案](../designs/2026-12-02-companion-growth.md) · [一期观测与外部研究](2026-12-02-companion-phase-two-research.md)

## 长操作与角色动作

| 原稿遇到的反例 | 核实依据与修订 |
|---|---|
| **把暂时拿不到的普通打卡结果当成计数回执。** 首页按下打卡后可以已提交、后读仍在等待。用户点已完成行撤销，又走另一个入口。猜测新增或撤销会让角色做错动作。 | 普通打卡的带类型结果要等后读返回。通用的提交后读异常没有行为类型。二期必须分别接原打卡、撤销、计数，能证明哪一项才说哪一项，类型未明保留核实入口。A 普通慢写又点 B 的计数时，原页必须能继续问 A。[打卡写入与后读](../../android/app/src/main/java/com/dayforge/domain/service/CheckInService.kt) · [异常所含信息](../../android/app/src/main/java/com/dayforge/domain/service/CommittedActionRefresh.kt) · [首页原入口](../../android/app/src/main/java/com/dayforge/ui/screens/dashboard/DashboardViewModel.kt) |
| **控制已派发，被误认为一直在执行。** 页面和通知都请求暂停，服务可能拒绝过期请求。另一个次序是 A 自动结束时，用户正在询问 B。 | 派发服务指令只能确认已请求。只凭同一会话可核实的状态改变姿势。自动终态继承 A 的来源，不能取走 B 的回答和焦点。分开记录仍在途的操作与当前响应的对象，并验证拒绝后没有新状态帧、B 慢写期间 A 真实到期两例。[控制派发](../../android/app/src/main/java/com/dayforge/domain/service/TimerManager.kt) · [服务核验](../../android/app/src/main/java/com/dayforge/domain/service/TimerService.kt) · [终态交付](../../android/app/src/main/java/com/dayforge/ui/companion/CompanionTimerObservation.kt) · [一期单一当前操作](../../android/app/src/main/java/com/dayforge/ui/companion/CompanionVisit.kt) |
| **看得到卡片却点不到询问。** 大字号下卡片只剩标题，或同一对象出现在两个看板列。若读屏正在读最后一项时它结清，直接撤下列表也会丢焦点。 | 按询问控件实际可达性给页级入口，保留同一窗口。来源标识区分同名对象，看板实例决定哪个入口回应。期满只读一次可证结果，收起后有稳定的焦点落点。切号立即清掉旧账户内容。实听下一次滑动或双击落在哪一项。[可见区域与卡实例](../../android/app/src/main/java/com/dayforge/ui/companion/CompanionPlacement.kt) · [前台许可及原待办弹窗](../../android/app/src/main/java/com/dayforge/ui/companion/CompanionHost.kt) |
| **合法旧包会被美术门槛淘汰。** 缺少计时专姿的包对运行、暂停都可用待机图。解码下一张时保留上一帧也可能让慢写看起来已经保存。 | 新绘的专姿检验轮廓辨认。旧包检验同一角色、正确文字和可操作性。试验中阻塞同一角色换姿解码，检查上一笔挥手不会留到下一笔待核实。现有个性包继续使用已定义的口吻与短句。[姿势回退表](../../android/app/src/main/java/com/dayforge/data/companion/CompanionPack.kt) · [图片绘制](../../android/app/src/main/java/com/dayforge/ui/companion/CompanionArt.kt) |

## 目标与挑战成长

| 原稿遇到的反例 | 核实依据与修订 |
|---|---|
| **缺一项，看起来反而全部完成。** A 已完成，计时子项 B 的计划更新导致本次读取为空。已有列表可暂将 B 算作不可打卡，得出 1/1。把 B 换成已完成的 C，还可能在分母不变时换掉成员。 | 伙伴显示“今日全齐”或“无合资格子项”前，须能核实同一日的完整资格集合。读取不齐只保留已有业务反馈。即便新数字可信，强调某笔动作还要能核对成员集合和该子项的实际变化。没有这份只读证据时允许降级。[子项汇总及读取为空分支](../../android/app/src/main/java/com/dayforge/ui/screens/nested/NestedHabitTreeBuilder.kt) · [父项读模型](../../android/app/src/main/java/com/dayforge/ui/screens/nested/NestedViewModel.kt) |
| **刚保存的未必是推动书签的那一笔。** 今天记了第一杯，同时同步补齐昨天的第八杯，本轮升到 2/4。两个事实可以属于同一习惯、同一轮。 | 本地这一笔给真实保存反馈，当前书签可静态升到 2/4。只有原命令的日期或 Stop 的实际日分摊因本笔达标，且贡献足以跨线，才能为本笔演里程碑。补入一分钟计时真实结算后书签前进、重复 Stop 静默的正例，与跨午夜两日均未满一分钟成对验证。[命令回执](../../android/app/src/main/java/com/dayforge/data/repository/CountCommandReceipt.kt) · [计时达标日期](../../android/app/src/main/java/com/dayforge/domain/model/TimerHistory.kt) |
| **原卡上做不了原稿写的操作。** 正倒计数共用「打卡」按钮，倒计数归零后显示已完成。达标后选择继续仍处于活动状态，也不能由此直接走停用后的重启入口。 | 正计数继续新增、倒计数归零从真实卡执行。撤回数值在命令用例验证，同页撤销重跨则走普通打卡。分别用两个挑战验证继续至 5/4，以及确认完成后合法同日重启至 0/4。[实际按钮分支](../../android/app/src/main/java/com/dayforge/ui/components/CompletionButton.kt) · [达标决定写入](../../android/app/src/main/java/com/dayforge/data/repository/HabitRepository.kt) · [挑战重启规则](../DECISIONS.md#d-018-重新挑战与未结算计时) |

## 验收能回答的问题

原稿会同时改变角色、档位和查询入口。现在让同一只小熊猫在完整档分别做静态应答和短动作。首次无提示试用在演示入口前进行，另走有指令的中断旅程。导入猫和简洁档单列兼容性。成长试用保持数字、文案和任务难度一致，仅改变是否有页签，以实际查找错误、回到任务的时间和本人理由判断帮助程度。次日偏好单独记录。[一期真人试用方法](2026-11-30-companion-acceptance-matrix.md) · [二期调研依据](2026-12-02-companion-phase-two-research.md)

对新入口单测询问到正确应答、抢占到正确姿势及下一次合法业务输入。首先验证局部探针确实能看到一次主动回应，再观测静候时是否因每秒计时产生额外绘制、读取或播报。整窗帧数无法区分这两类工作。截图只证明采样时已经可见，TalkBack 的实听独立记录。原 100／500／700 毫秒继续作为一期打卡和计数的参考线。[一期实测与参考线](2026-11-30-companion-delivery.md#当前可复核的候选) · [项目测试规约](../TESTING.md)

以上反例验证了文本与现有接口的关系。修订稿已由相应审阅者回读。业务数据、计时状态机、协议和运行时代码沿用一期。25 分钟真机旅程、真人 TalkBack、次日意愿以及页签对找回进度的帮助均待实施后验收。

## 交错记录与开放性格的增量复审

本节另以 `19ab7b17` 为冻结稿，覆盖上次复审后新增的交错分镜和性格规范（含 `96a343ef`）。三名未参与这两次设计的审阅者分别查核操作时序、本机选择与包兼容、角色分镜与试演方法。以下结论来自一期源码、冻结稿和纸面反例，均已改入对应的设计。[交互规则](../designs/2026-12-02-companion-phase-two.md#计时中插记一笔或连点两个习惯) · [性格与验收规则](../designs/2026-12-02-companion-personality.md)

| 发现与能触发它的操作 | 修订后的判定 |
|---|---|
| A 拉伸先新增，喝水还在等，用户又撤销 A。若只看前两笔都拿过新增回执，或只看在途列表为空，会错误擦汗。第三笔加入的时刻原本也不明确。 | 同一访问内按原操作跟踪组员，包括后续准入的撤销。组员有失败、未知、撤销或无变化，即使已经移交问题入口，也取消本组收尾。第三笔在结清前加入则等它自己的结果，结清后至出画前才有新输入就舍弃旧尾拍。计数的早期已存文字与可拨珠的最终按钮结果分别验证。[原操作与回执](../../android/app/src/main/java/com/dayforge/ui/companion/CompanionVisit.kt) · [首页独立撤销入口](../../android/app/src/main/java/com/dayforge/ui/screens/dashboard/DashboardViewModel.kt) |
| A 先点、B 后点，B 的来源核验却先通过。另一次，用户问 A 时 B 提前返回，或两笔同帧返回。若角色跟随最新回调，可能抢走问询或继续把已存的 A 说成正在记录。 | 只有获准的原输入参与回应，先后顺序用用户输入的顺序。B 的结果只更新 B 卡。A 自己结果到达就更新 A 的答复。保住焦点，错过的旧拨珠不补演。分别反转准入、回执顺序，检查事实和命中。[首页来源核验](../../android/app/src/main/java/com/dayforge/ui/screens/dashboard/DashboardViewModel.kt) · [原访问的当前角色](../../android/app/src/main/java/com/dayforge/ui/companion/CompanionVisit.kt) |
| 一期个性引用为空表示内置安静。若让多种内置性格共用空引用，重启后选中的性格会丢失。无附句也可能被一期默认的“收到”填回去。换成没有书签的造型仍可能说找书签的台词。 | 新内置性格使用稳定身份，旧空引用、未曾选用、已安装实例分别处理。显式静默与缺译有不同结果，依赖道具的台词与动作一起回退。在设置试搭、正式页面和新进程分别核验，同名导入包仍是原安装实例。[一期选择存储](../../android/app/src/main/java/com/dayforge/data/companion/CompanionFiles.kt) · [一期试搭](../../android/app/src/main/java/com/dayforge/ui/screens/settings/companion/CompanionTrial.kt) · [正式气泡](../../android/app/src/main/java/com/dayforge/ui/companion/CompanionHost.kt) |
| 原作者卡要求每种性格都写一句话，寡言角色却允许全程静默。只隐去性格名，参与者也可以看台词答对。成功场景若接受“收尾零次或一次”，从来不会擦汗的实现也能通过。 | 作者可选择无声、无道具和无额外尾拍，以第六种设定做纸面反向试写。动作单独辨认和真实卡片上的事实判断分开。用明确选择擦汗的毛躁款做正例，在全新增、无遮挡、无打断时应恰好一次，之后分别按计时运行或暂停归位。有未决或失败项时不得以全组成功收尾。[作者卡与试演对照](../designs/2026-12-02-companion-personality.md#试演与验收) |

三名审阅者分别回读了对应修订。交错时序的反例已得出一致结果，双包兼容和性格辨认有了可执行的对照。修订后的规则可进入只读试演。多内置性格的保存与重启、跨卡实际操作、减动效、TalkBack 实听和首次看到汗珠时的真实理解，均是后续验收项。本次复审没有把上述行为记为已在 Android 实现或通过。

## 在上一轮修订上复查遗漏

本轮以 `5c096c4a` 为基线，三位新审阅者独立查核交错操作与计时、设置与素材、无障碍与角色试演。以下补的是上轮正例的对照条件。修订仅涉及设计、验收和复审记录。

| 新发现的场景 | 修订与核验依据 |
|---|---|
| 正在问 B，A 倒计时达标，原服务需要打开目标窗口。 | 伙伴本身不能抢 B 的焦点。原业务需要用户决定时，窗口照常接管，遮挡期间取消伙伴播报，返回只读 B 当前状态。用无目标窗口和需要目标决定两组分别验收。此处的指标交付随 Stop 来源与档位而异。完整或简洁档自动到期时先留具名待办，用户主动打开才有表单。外部 Stop 走原资格路由。详见[实际窗口对照](../designs/2026-12-02-companion-field-scenarios.md#用户眼中的目标挑战和待处理项)。一天的计时配置从一分钟改到五分钟时，原 Stop 仍可保存 60 秒，当日挑战按发布的 300 秒门槛计算。两者分开检查。[原窗口路由](../../android/app/src/main/java/com/dayforge/domain/service/TimerService.kt) · [真实配置变更与目标窗用例](../../android/app/src/androidTest/java/com/dayforge/domain/service/TimerServicePersistenceTest.kt) · [成长算例](../designs/2026-12-02-companion-growth.md#验收场景) |
| A 已经本地新增，本页先收到其他设备对该原事实的撤销，再收到 B 的结果。 | 对 A 的准确撤销更新现态并取消整组成功尾拍，B 仍可确认已存。撤销其他对象、或 A 只滚出视口时，不能把 A 标为已撤销。核对已发布的事实身份，不以角色查询或改写业务。[回执的证明范围](../../android/app/src/main/java/com/dayforge/data/repository/CountCommandReceipt.kt) · [按目标事实核对撤销](../../android/app/src/main/java/com/dayforge/data/repository/CountTrustAck.kt) |
| 试搭页已经显示新选猫的名称，两个槽的素材却在不同时间返回。 | 一期设置在得到候选前可能传入空值，预览又用空值画内置图或补默认句。试搭须逐槽区分选中内置、读取中、就绪、确定损坏。另用无笔形象配仓内旧个性包，确认应用掌握的找笔动作会回退、许可的中英文作者原句仅在真实新增后可显示。[试搭取材](../../android/app/src/main/java/com/dayforge/ui/screens/settings/companion/CompanionSettingsScreen.kt) · [试演渲染](../../android/app/src/main/java/com/dayforge/ui/screens/settings/companion/CompanionTrial.kt) · [真实包附句](../designs/examples/check-in-companion-v2/playful-r2.json) |
| 已用「安静」，正在试搭「毛躁」，此刻有两个关闭入口。 | 独立「为当前账户关闭」保留安静，草稿选关闭再应用则保存毛躁和关闭档。分别重启、显式开启，检查原账户两槽与旧设备开关。[设置操作](../../android/app/src/main/java/com/dayforge/ui/screens/settings/companion/CompanionSettingsViewModel.kt) · [两条提交路径](../../android/app/src/main/java/com/dayforge/data/companion/CompanionFiles.kt) |
| 没有在途任务，已结算的 2/4 挑战在大字窄窗中问不到。另一次，慢保存期间，读屏用户想再听一次相同答复。 | 静态进度在原卡提供可见、可聚焦的备选动作，保留原业务导航。每次独立的主动询问能再读一次当前事实，被动重绘、秒跳不追加播报。这两种情形分别验收。[长操作的具名入口与验收](../designs/2026-12-02-companion-phase-two.md#长操作如何持续回应) |
| 五种性格只换名字和台词，仍可能通过原来的汗珠、松肩理解题。 | 用同一造型和业务时序，去掉名称与台词并交替首见顺序，直接比较“从容”与“毛躁”两套表演。记录参与者的自由描述，包括“看不出差别”。两版均复用同一画面不能据此声称性格表演可辨。[性格试演对照](../designs/2026-12-02-companion-personality.md#试演与验收) |

审阅者已按各自反例回读修订稿。纸面核对可以判断这些分支的预期是否明确。真机窗口交接、试搭首帧、TalkBack 实听和性格盲辨仍待实际执行。

## 把异常放回真实使用流程

本轮在 `54e9a7eb` 上由三位新审阅者分别沿日期与计时、长等待与恢复、真实窗口与设置走查。处置和验收收在[真实使用旅程与应对](../designs/2026-12-02-companion-field-scenarios.md)，供分镜、Android 实施和真人试用直接选用。以下两项也修正了之前的验收预期。

- **自动到期后的指标路由。** 完整、简洁档中，符合条件的目标决定可以接管原窗口。对于非外部来源的 Stop，处理完决定后只留具名待办，点它才打开指标表单。外部 Stop 的原路由可能直接开窗。完整档验主动问 B，简洁档验查看 B 的原卡。[实际分派](../../android/app/src/main/java/com/dayforge/widget/checkin/GoalCompletionActivity.kt)
- **相似名称与名称复用。** 当前习惯表要求名称唯一。两个不同对象同时显示时用合法的近似长名称；同一个习惯显示在多个列时按原卡实例回应；删除或改名后新对象复用旧名时按各自 UUID 判定。导入个性包仍保留同名包对照。[本地名称约束](../../android/app/src/main/java/com/dayforge/data/local/entity/HabitEntity.kt) · [合并时的唯一约束](../SYNC_PROTOCOL.md)

新旅程用正反两支区分容易混淆的结果。例如昨天的本机回执和今天的卡片、登记后中断和已写后中断、小组件切换时旧段被取消和已保存、父目标从 1/2 变为 1/1 和变为 2/2。分批顺序优先业务事实、归属和原按钮，再做长队列和窗口交互，最后检验真人理解。已有原业务测试仅是夹具或基线，二期实屏、真实 25 分钟、跨进程／跨设备和读屏均按实际运行单独登记。
