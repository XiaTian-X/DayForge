# 陪伴角色二期调研记录

2026-12-02 取样于一期草案 PR 的 `7be76eac`。下文引用该快照已收录的早期设备记录，各次实测保留各自的版本和构建条件。二期关心的是用户在等待、继续点另一项、返回原任务时，能否认出伙伴正在陪谁、事情进行到了哪一步。[一期草案 PR #407](https://github.com/XiaTian-X/DayForge/pull/407) · [一期验收矩阵](2026-11-30-companion-acceptance-matrix.md)

## 一期在手机上看到了什么

Mi 6（Android 15）上，`f81ef793` 的近发布四档对照使用真实 Worker，每档两笔计数。以下分别列出完整档的两笔，时间从各自触摸请求起算，最后一列单从本机提交起算。[运行 8d8a4681 的原表和帧记录](2026-11-30-companion-delivery.md#当前可复核的候选)

| 输入 | 原入口首次报告忙碌 | 原卡首次观察到反馈 | 确认本机事务提交 | 提交后原卡首次观察到可信已存 |
|---|---:|---:|---:|---:|
| 第一笔 | 15.2 ms | 70 ms | 3.367 s | 35 ms |
| 第二笔 | 14.5 ms | 56 ms | 4.548 s | 40 ms |

首触后 96 ms，第二项已获准。两笔提交和可信结果均超过原 500 / 700 ms 参考线。记录给出了事务结束和第一次观察到反馈的时间，缺少每笔取得写锁的时间，也没有参与者报告体感。用这两笔可以编排“两项都在办、先后结算”的试用场景，无法估计平均等待或归因于美术。[一期设备记录](2026-11-30-companion-delivery.md#当前可复核的候选)

另一组普通覆盖构建的 13 项产品旅程中，手动停止一次，从按下到 SQLite 提交用时 2.224 s，首页完成卡在 6.729 s 时首次被观察到。自然倒计时活动满 60 s 后又过了 3.281 s 才提交，最终记录活动时长 60,000 ms。到点、停止请求、最终保存分别有自己的证据。横屏和分屏另有实际触点记录，失焦或空间不足时伙伴会让出位置。一次一分钟旅程仍留有几十分钟守候、人工读屏及隔日偏好的问题。[运行 ce71c177 的原记录](2026-11-30-companion-acceptance-matrix.md#修复候选的首个-29-项实测) · [真机横屏与分屏](2026-11-30-companion-delivery.md#系统实际给出的横屏与分屏)

## 源码和素材给到的边界

| 已有能力 | 二期要补的设计证据 |
|---|---|
| 首页与目标页从可展示的活动会话取得 `timer_focus` / `timer_pause`。宿主先取当前反馈对应的姿势，符合条件时回落到计时姿势。内置小熊猫当前将运行、暂停都画为同一待机图，r2 小猫则有两张专图。短句有独立的阅读期限，正在写入和等待读取计数等阶段单独处理。[内置姿势映射](../../android/app/src/main/java/com/dayforge/ui/companion/CompanionArt.kt) · [首页](../../android/app/src/main/java/com/dayforge/ui/screens/dashboard/DashboardScreen.kt) · [目标页](../../android/app/src/main/java/com/dayforge/ui/screens/nested/NestedScreen.kt) · [宿主](../../android/app/src/main/java/com/dayforge/ui/companion/CompanionHost.kt) | 用实际时间走过短句消退、跨卡插入和原会话暂停，逐次检查守候动作、可查询状态和恢复位置。当前材料不足以认定所有长操作都曾出现中断。 |
| 伙伴绑定页面访问及原操作。两笔计数可各自保留原位事实。轻点角色已有“移动伙伴”功能，拖动与点空白摆放均有明确含义。[页面反馈](../../android/app/src/main/java/com/dayforge/ui/companion/CompanionVisit.kt) · [摆放交互](../designs/2026-11-30-floating-companion-ux.md) | 试验中单列“想知道它在等什么”和“想把它挪开”两个任务，检查免拖动入口、焦点及按键归属。动作插曲结束时要按最新会话判断该守候、休息还是收尾。 |
| 已核对小猫 r2 的清单。它有抱册、落笔、举爪、托腮四张基础姿势，另有计数点记、计时守候、暂停休息。v1 只声明基础姿势，个性包独立搭配。解析器严格校验字段和格式版本。[两代样包与回退](../designs/2026-11-30-check-in-companion.md#3-两份可以自由搭配的样包) · [实际解析器](../../android/app/src/main/java/com/dayforge/data/companion/CompanionPack.kt) | 这些图提供了角色轮廓、笔和册子的动作词汇。清单没有循环分镜、被打断时的接续帧或成长皮肤。先拿现有静态姿势做对照，新增创作能否被识别须另外验证。 |

## 哪些进度能解释成长

- **父目标。** 有期限时的“第 X 天 / 共 Y 天”数的是自创建起经过的日期。当天子项的完成情况和父目标最终结果另有含义。父目标卡显示经过半程，无法据此判断任务已经完成一半。试用成长表现时必须让用户看得到是哪几个子项、哪个日期或哪项结果提供了依据。[目标窗口的字段口径](../DESIGN.md#目标窗口)
- **有限挑战。** 计划、活动和挑战轮次共同限定范围。已有读模型区分当天参与、达标日期、连续天数和本轮累计进度。计数少量增加可能尚未达标，刚开始计时也没有产生一段已保存的时长。换轮、撤销、改计划后的展示需以可核验的新读数为准。缺少同范围证明或分母时，无法从动画播放、打开次数、分钟流逝补出成长。[既有进度读取](../../android/app/src/main/java/com/dayforge/domain/service/HabitStatusCalculator.kt) · [轮次合同](../../android/app/src/main/java/com/dayforge/domain/model/ChallengeRoundContract.kt) · [计时终态观察](../../android/app/src/main/java/com/dayforge/ui/companion/CompanionTimerObservation.kt)
- **第七天是专门案例。** 一期只为满足明确证据的普通重复打卡领取本机展示资格，受账户、习惯和轮次约束。它可以作为重复发布的反例，现有资格不能泛用于计数、计时或新的成长档位。[第七天领取条件](../DESIGN.md#状态反馈和可访问性)

## 外部依据怎样用于设计

| 一手资料给出的结果 | 在 DayForge 可检验的推论 |
|---|---|
| Bailey 等让受试者执行六类网页任务，中途插入另一任务会拖慢原任务，影响因任务而异。[受控中断实验](https://experts.illinois.edu/en/publications/measuring-the-effects-of-interruptions-on-task-performance-in-the/) | 专注中将可选问候留给用户主动查询。另测从记水返回计时所需时间及认错来源次数。该实验没有给出伙伴动作的最佳间隔。 |
| Android 将可量化的实际进度与不确定等待分开呈现，明确建议逐秒倒计时等频繁变化内容避开实时播报区。W3C 将无需移动焦点即可获知状态与可自行停下非必要动效列为设计要求。“超过五秒”适用于自动开始且与其他内容并行的移动等情形。[Android 进度](https://developer.android.com/develop/ui/compose/components/progress) · [Compose 语义](https://developer.android.com/develop/ui/compose/accessibility/semantics) · [W3C 状态消息](https://www.w3.org/WAI/WCAG22/Understanding/status-messages.html) · [W3C 暂停、停止与隐藏](https://www.w3.org/WAI/WCAG22/Understanding/pause-stop-hide.html) | 未知等待给来源和状态。对可核证的进度给实际单位。试用静态守候和可停动效时保留相同的查询能力，实听 TalkBack。Web 准则在这里用作原生产品设计参照。 |
| Lasseter 将动作的视觉组织（staging）表述为让意图一眼可读，强调姿态、剪影和同一时刻的注意中心。这是动画创作经验。[原文 §2.4](https://courses.cs.washington.edu/courses/cse458/24au/resources/lasseter.pdf) | 固定猫、册子、画幅和脚下落点，分别用“坐在沙漏旁守候”“在垫上蜷卧暂停”“动一颗算盘珠”做无声辨认。尾尖和耳朵动作若让人误判状态就减掉，再看文字和姿态配合的效果。 |
| Harkin 等汇总 138 项随机分配研究（19,951 人），促进进度监控的干预对目标达成的平均效应为 d+ = 0.40，95% CI [0.32, 0.48]。Bickmore 等在长期运动辅导代理实验中观察到，多样化行为增加互动，运动步数没有随之上升。[进度监控研究](https://eprints.whiterose.ac.uk/id/eprint/91437/) · [长期代理实验 §4.4](https://pmc.ncbi.nlm.nih.gov/articles/PMC3035950/) | 给成长附上可复核的目标与原单位，分别观察完成原任务、解释成长缘由和喜欢角色。现有研究没有验证猫的外观分级、某一阈值或提醒频率。 |

## 留给第一轮试用的问题

1. 让同一人交替体验一期静态守候与候选动作，保持事实文案、角色尺寸、任务和等待条件一致。长等待中只在指定时刻让参与者指出“哪件事还在办、能否继续操作”。记录误认已存、重复提交、主动查询失败和找回原任务的耗时。单列自动化观测与使用者回答。
2. 让用户在计时中记水、暂停、输入指标，再回到原页。观察能否分辨“刚记好水”和“这段专注已保存”、移动伙伴是否误触业务。用减少动效、大字与 TalkBack 重做，记录自动播报次数和焦点落点。
3. 展示父目标经过半程但子项尚未完成、同日计数增加但未达标、挑战重启三个例子。请参与者解释小猫随哪一项变化、为什么、下一步还差什么，再询问隔日是否愿保留该表现。分别保留错误答案和正确答案对应的画面，用于调整动作及文案。
