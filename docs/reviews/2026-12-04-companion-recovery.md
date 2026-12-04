# 打卡伙伴一期 · 全量中断后的 Mi 6 复验

## 为什么还要单独验证这些操作

[12 月 4 日结束的原全量](2026-11-30-companion-delivery.md#防误撤销候选的正式全量)在两处崩溃，另一片大量用例被清理保护拦住。仅看总数无法回答用户能否保存第一笔指标，也无法判断旧计时提醒在升级后能不能继续单独处理。

按[一期规划](../designs/2026-11-30-companion-delivery-plan.md#六验收矩阵与完成条件)点名的完整类、三类打卡和后续、双包、账户、停靠、跨页以及升级入口选取 57 类、437 个方法。这个范围用于定位用户旅程中的缺口。发布仍按仓库正式全量、近发布表现及各自专项判断。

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

## 五项失败各自说明了什么

**第一笔指标可能触发图表异常。** 在 `IndependentMetricConsumerPhysicalTest` 的迟到交付场景，Vico 报告空曲线异常。原组件只在有数据时显示图表，却会在空窗口向仍存活的数据源提交一条零点曲线。稍后首次显示图表、订阅上一次提交的模型时，就可能失败。详情页和展开的指标卡共用这段代码。日志没有证明记录丢失，也没有测出用户遇到异常的概率。

修订后，窗口为空时只显示空态，退出该次图表和数据源。出现数据时用同一份非空点集构图并格式化横轴。窗口保持非空时仍沿用原数据源。测试检查了首点像素、追加记录、仅有两周前的历史时切换 7 天与 30 天，以及清空所有记录。时间窗口、分组和业务写入规则沿用原实现。

**两个小数场景的测试输入与期望冲突。** `IndependentMetricOpaquePhysicalTest` 建立的是零位小数的指标，输入 12.5 后却期望它保存一位小数。首例实际读回 12.0 和 7.5。另一例有三行，找不到预期的另一笔 12.5。修订明确把本测试的公斤指标设为一位小数，确认表单里真正可编辑的值为 12.5，继续核对原值、权限、原请求和过期操作。整数输入仍使用原规则。

**两个小组件场景混用了操作入口。** 缓存的 Glance 计数回调无法区分新点击和重复派发。原业务会要求刷新。旧用例直接期望数量变化。复验分别核对旧回调拒绝写入、请求刷新，以及用户拿到新展示后从实际计数任务新增和撤销的结果。普通计数撤销须对应原 UUID。倒计数的减号仍按原进度规则处理。测试调度器收到刷新请求只能证明派发，系统实际提示另验。

## 两次崩溃的处理范围

设置导入保留了原 Compose 调度。短进程两次通过，仍需在长分片观察。另一处崩溃涉及测试自己的独占冷读。两个相关完整类共用已有的单线程 Room 执行器，让 Room 的异步刷新在外层事务退出后运行。每次重开仍取当次数据库和读取许可。新增检查覆盖真实还原后再开库、事务内通知尚未送达、事务成功结束后通知恰好一次和原持久内容不变。其他线程仍须被拒绝。关闭或排空失败时原清理保护继续生效。正式应用没有采用这个测试执行器。

## 原候选中三组恢复证据的边界

- 升级用真实旧格式文件。两个新停止分别跳过和填写，旧提醒仍可核对。填写值即使与历史相同也要产生独立记录和一次待同步请求。切换账户再回来，旧查看和旧确认都不能复用。签名 APK 覆盖升级和跨进程续办另有各自记录。
- 旧会话同进程复验中，原来超时的方法准备、业务、清理分别用时 28.889、109.918、2.186 秒。随后同一进程可以开库并恢复调度。它不能证明长分片当时的清理已完成。
- 14 项计时后紧接两项家庭旅程。第一场在准备完成后读取的两个队列没有旧 ID，第二场承接了第一场三个已终结的 ID。两场分别核对五个、三个请求的确认，四次真实 Worker 返回成功。暂扣的确认在 B 打卡期间申请，实际确认事务在 B 提交后才开始。保留结果的一张画面中仍同时可见处理状态和已保存说明，不能据此确认整页已空闲。

## 修订候选

`56c2131331dc9e5f2996e06036e7db91810bf638` 的生产变更仅在[趋势图](../../android/app/src/main/java/com/dayforge/ui/components/TrendChart.kt)。其余修订在仪器侧。普通应用、仪器的实装 SHA-256 分别为 `ac98e6cfcd0ff4519577732ef01c4b61ee4b5f6c5f4b12707729c581b012a686` 和 `1a17a19b74a1bf9ecd986af936235ddfdde5296de6953f6aef697a38e6e885c3`。

| 复验 | 结果 | PID | run | XML SHA-256 |
|---|---:|---:|---|---|
| 趋势图、指标详情和输入 | 71/71 | 28346 | `c97a080319704552b6afcf55406591b6` | `d029326f5a685b345459529edfef10ce0c34cb1aa3f64505ce8d6138d6714a39` |
| 小组件回调与真实任务 | 15/15 | 29844 | `7a80d1829ac842318efc7009d0ba5b75` | `7f791f857964c201ce03121ae261bc7ef0557a93b2ad41f47858bb723a7eb33f` |
| 冷读、证书输入及相邻类 | **44/50** | 30982 | `6af62abbdd1b4cdfa80d7b5241bd2d33` | `f10c365c0402a967a7e2c4a69f1a969f31332ca5cb26a2ea4be3b22d29d721f2` |

原五个失败方法在前两批中全部通过。原迟到交付方法实际运行 26.826 秒。新增的首点、曲线及空窗口画面检查通过。另把同一份新仪器配回原应用，原生发现并执行完整 `ChartAppearanceTest`，也通过 7/7。该对照没有复现旧异常。首次发现异常的是带真实保存和迟到交付的另一方法。代码修订消除了向数据源提交空曲线的路径，画面对照本身不足以估算异常频率。原生对照 run `16214af3bb594c8d946670a2d6db17f3`，逐项原输出摘要 `b8c4a5ef4ed7b26a148a272936b373abbeed08570bdde6c04c0d2d6d800c6a62`。

原第 1 片的崩溃方法运行 5.441 秒后通过。真实通知、异线程拒绝和还原后的新方法均通过，进程报告了全部 50 项。六项失败都在 `G0FrozenDomainInputs` 核对固定表集合时报告 `G0_CHECKPOINT_TABLES`。旧清单相对 v20 已少九张表，v21 另有逐次停止表。故意增加额外表的拒绝用例也会遇到这个错误，不能只凭错误码把原因归给新增的一张表。原规则、失败和未走到的后续断言都保留。

## 复验入口

在对应提交和已授权的 Mi 6 上，从仓库根执行 `./tools/verify android-targeted`，每次传下方一行所列的全部完整类名。先按最新同机时长和未测部分重新估算。此次构建上限 3,600 秒，普通单项参数仍为 150,000 毫秒，方法已有的显式时限保持。首次三批的整批上限依次为 2,700、3,600、2,700 秒。各批结束后核对 XML、实际测试进程和两包释放。任何一个定向退出值都不能替代正式全量。

```text
com.dayforge.ui.components.ChartAppearanceTest com.dayforge.ui.components.LinkedMetricInputsTest com.dayforge.ui.components.MetricCardTest com.dayforge.ui.components.TrendChartTest com.dayforge.ui.screens.metricdetail.IndependentMetricConsumerPhysicalTest com.dayforge.ui.screens.metricdetail.IndependentMetricOpaquePhysicalTest com.dayforge.ui.screens.metricdetail.MetricDetailReadLifecycleTest com.dayforge.ui.screens.metricdetail.MetricDetailScreenTest com.dayforge.util.FiniteNumericInputTest com.dayforge.util.NumericInputUtilsTest
com.dayforge.widget.checkin.CheckInActionCallbackTest com.dayforge.widget.checkin.CountWidgetTaskEntryTest
com.dayforge.data.repository.G0ColdNativeReadBoundaryTest com.dayforge.data.repository.G0CountBlockNodeSourceTest com.dayforge.data.repository.G0CountBusinessBlockCodecTest com.dayforge.data.repository.G0CountBusinessBlockSafetyTest com.dayforge.data.repository.G0CountCertificateInputTest
```
