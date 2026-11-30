# Android 打卡伙伴一期实施与验收

## 实施范围

本分支从 `fe2e5819` 开始，按[一期规划](../designs/2026-11-30-companion-delivery-plan.md)交付。用户选择 Mi 6 作为唯一真机。2026-11-30 实施中补充确认了计时指标的数据规则。每次真实停止都有本机独立凭据，可以逐段填写或跳过；旧版本仅有习惯级待填标记的，先核对历史，再由用户明确关闭提示或发起新录入。新凭据只用于原本机账户及副本的后续处理，业务时间、计时状态机和同步协议沿用原合同。[计时与凭据](../ARCHITECTURE.md) · [跨进程验收](../PROCESS_RECOVERY_TESTING.md)

批次按完整测试类记录。历史基线不能证明新功能通过。设备为 Mi 6、Android 15、API 35、物理分辨率 1080 × 1920。只操作隔离测试包。低 API 和真实平板没有对应设备；手机上的横屏或受控宽布局分别记录。

## 在设备上试搭

从“我的 → 设置 → 打卡伙伴”进入。用“选择形象 ZIP”打开[小猫记录员](../designs/examples/check-in-companion-v2/cat-clerk-r2.zip)，用“选择个性 JSON”打开[小小感叹号](../designs/examples/check-in-companion-v2/playful-r2.json)。两栏可独立选择内置素材或其他已安装版本。在“用示例习惯试演”里切换打卡、计数和计时，查看角色动作和说话方式。试演使用虚构记录。

分别点两栏的“安装此版本”，选好完整、简洁或关闭，再点“应用到当前账户”。重进页面可以核对当前搭配。完整档可在首页与层级目标页的安全区域拖放角色。切到详情、指标或设置时，角色随当前任务安静停靠。要单独关闭本账户，使用“为当前账户关闭”。

## 测试批次

| 源码与范围 | 当前证据 |
|---|---|
| `7705fff3`，首页计数回执时机、页面离开与旧开关，完整 `CountButtonCommandPhysicalTest` 和 `SettingsThemeIntegrationTest` | 首次冷构建运行 `439bc39c76694a9089e8c57bdda3f914` 触及构建 1200 秒上限。该次未进入真机用例。复跑前明确设定构建预算 3600 秒，真机批次 2700 秒、普通单项 150 秒。新运行 `63deb37694d94dac977a8b7f7983d7d1` 在同一源码完成 14/14 项（0 失败、0 错误、0 跳过，XML 200.057 秒，SHA-256 `07ee80ed6a9086bb129f8a4581164c2ea4968ce53ac697e2ee174724446d7787`），构建 10 分 22 秒，connected 4 分 13 秒；新增两种故障均从原恢复面板核实原命令、事实和 outbox。 |
| `8c2c4fed`，签名迁移与双包库 | 首次 `ef3bd701ab7946d5ac0a7622ace1f6d5` 在 lint 停止，未执行设备用例。修复离线双语打包、英语复数与未引用资源，保持原 lint 基线。验证快照 `0122420f` 的运行 `332f245057a24027a4c57f433d38430c` 在 Mi 6 通过两个完整类 15/15（XML 61.243 秒、0 失败／错误／跳过，SHA-256 `7bc7c71c72843658cae35cceaa9a237fb58496958a9ecae26f0eb95cd2226027`）。不包含新增的 19→21 直接回滚、旧 APK 已绑定主根跨版本重放或七日里程碑。 |
| `fc8280fd`，升级、旧副本与计时，12 个完整类 | Mi 6 定向门禁失败。78 项中 72 通过、6 失败，0 错误、0 跳过。详见下节。 |
| 三类业务、两个达标决定与指标、包设置与账号隔离、Room 迁移和进程恢复 | 分别核对实际 APK、设备、完整类、SQL 事实及同步义务、恢复时的原命令。各批次完成后记录结果。 |
| 视觉及用户体验 | 区分真实触点和实际屏幕、Compose 语义、测试内合成反馈、独立真人体验。首次绘制、人工读屏与隔日偏好均需各自证据。 |

内置激励资源实查为中英文各 12 条、六个连胜阶段。第七天的两句仅在原事实和同轮读结果证明本次跨过节点时使用。

各完整类的设备、预算和专用配置见[Mi 6 验收顺序与容量](2026-11-30-companion-acceptance-matrix.md)。

## 2026-11-30 · 升级、旧副本和计时定向门禁

冻结源码 `fc8280fdd0635c845be73f18e617edebb3fc833c`，运行 `905d92f5131a4c8e84051cf4f09c2472`。设备报告为 `MI 6 - 15`。本次按完整类发现并执行 78 项，9 类全部通过、3 类有失败。XML 套件耗时 1585.204 秒，各方法耗时相加为 1581.226 秒。构建阶段的 lint、debug、deviceTest 与 androidTest APK 任务成功，用时 7 分 58 秒。connected 阶段用时 26 分 59 秒，以 6 项失败退出。构建与定向门禁各自预设 3600 秒上限，普通单项 150 秒；具体用例内原有的等待条件仍按原值判定。

| 完整测试类 | 通过 | 失败 | 方法耗时合计（秒） |
|---|---:|---:|---:|
| `CountCommandInitialRootTest` | 6 | 0 | 36.242 |
| `CountCommandMigrationFailureTest` | 3 | 0 | 22.259 |
| `CountCommandMigrationTest` | 6 | 0 | 28.680 |
| `CountCommandSchemaBridgeTest` | 7 | 0 | 48.518 |
| `CountTrustMigrationTest` | 7 | 0 | 40.712 |
| `TimerMetricStopDirectUpgradeTest` | 2 | 0 | 11.359 |
| `TimerMetricStopTrustMigrationTest` | 5 | 0 | 26.062 |
| `CountCommandGcTest` | 3 | 0 | 38.911 |
| `LegacyTimerGoalReviewTest` | 2 | 2 | 15.696 |
| `NextReplicaV18RecoveryCompatibilityTest` | 8 | 1 | 693.546 |
| `TimerCompletionFollowUpTest` | 12 | 0 | 152.446 |
| `TimerServicePersistenceTest` | 11 | 3 | 466.795 |
| 合计 | 72 | 6 | 1581.226 |

### 六项原始失败

以下行号对应本次冻结源码。两个等待超时均发生在各自用例的等待条件内；门禁执行到了第 78 项。

| 测试类及方法 | 耗时（秒） | XML 与逐例日志所见 |
|---|---:|---|
| `LegacyTimerGoalReviewTest.aMetricOnlyStopDoesNotAcquireAGoalAfterThePlanChanges` | 3.162 | 读取旧 Stop 的指标偏好时，`PreferencesManager.kt:358` 调用 `StableHabitBinding.capture`，非 UUID 账户在 `StableHabitBinding.kt:19` 触发 `IllegalArgumentException`。 |
| `LegacyTimerGoalReviewTest.aRecoveredGoalRequiresAnExplicitCurrentEditorAndOpensOnlyItsOwnMetric` | 4.626 | 同一稳定身份校验失败，调用链也经过 `PreferencesManager.kt:358`。该结果没有验证达标后的指标表单。 |
| `NextReplicaV18RecoveryCompatibilityTest.missingAlteredExtraOwnedSchemaWrongIdentityAndOtherVersionsNeverQualify` | 7.620 | `NextReplicaV18RecoveryCompatibilityTest.kt:579` 期望可投影版本集合为 `{18,19}`，实际为 `{20,19,18}`。 |
| `TimerServicePersistenceTest.typedCountupKeepsBirthPolicyAfterConfigEditPauseServiceRecoveryAndOldNotification` | 87.324 | 指标保存先报 `OBJECT_WRITE_CHANGED_RELOAD_REQUIRED`。错误处理在无 Looper 的线程显示 Toast，最终在 `LinkedMetricCoordinator.kt:1027` 抛出 `NullPointerException`。 |
| `TimerServicePersistenceTest.recoveredTypedCountdownPublishesOriginalGoalBeforeExplicitMetricsAndRejectsItsLateIntent` | 17.320 | 点目标确认后，在 `TimerServicePersistenceTest.kt:907` 等待指标表单标题，5000 ms 内未观察到。日志记录到目标与指标 Activity 的生命周期。 |
| `TimerServicePersistenceTest.runningRecoveryAndStaleCommandsCannotCreateASecondSession` | 19.772 | XML 报 `TimeoutCancellationException`，15000 ms 等待未满足。此前错误习惯 ID 的 PAUSE 在 `NextTimerWriter.kt:416` 被拒绝。异常栈未给出具体等待调用行。 |

### 原件与清理

以下证据路径均相对于冻结工作树 `df-160-companion-mi6/`。

- 预算、构建、设备发现、安装、connected 及包清理日志位于 `android/app/build/reports/dayforge-device/905d92f5131a4c8e84051cf4f09c2472/`。`build.log` 的 SHA-256 为 `d21d1471f72b8e4731182896d4f2f1315462d3a807febfb32b6ab69f37da2122`，`targeted.log` 为 `f75421c229a553367916591cfdcb48a61c19c5b28d58d228b950c39c8e555f32`。
- 原 XML 为 `android/app/build/outputs/androidTest-results/connected/deviceTest/TEST-MI 6 - 15-_app-.xml`，SHA-256 为 `0348cc855eeb488e3788bb260dfb229d8d1ae8c920d21cc2bb3d9c7385ff12a5`。原始输出的相邻 `MI 6 - 15/` 目录按类名和方法名保存逐例 logcat。运行目录的 `failed-results/` 已另存同哈希 XML 和六份失败用例的完整 logcat，可在重新构建后核对。
- 冻结树中本次 `app-deviceTest.apk` SHA-256 为 `325f1bf6b024f84efa5dbef99afc621eb92449bb0e73d7931c3f73328cc12bc1`，`app-deviceTest-androidTest.apk` 为 `8c8bb2c3b84c464f7101b6ae06faf5bd4a2288586922d7cd07ea8f9b96623741`。
- 起始两项包查询均为空，两次安装和发现后的两次卸载均记录 `Success`。收尾执行强制停止，`final-packages-testbed.log` 与 `final-packages-tests.log` 均为空，对应隔离包 `com.dayforge.testbed`、`com.dayforge.testbed.test` 已不在设备上。本次结果不包含修订代码的复验。

### 修复后的原类复验及跨进程续办

2026-12-01，冻结源码 `f84f3577` 在同一 Mi 6 重跑上述 12 个完整类，并加入完整 `CountDisplayHandoffTest`。运行 `420ba8d701bc4cfe85025ddd91b3de71` 通过 84/84 项，无错误、失败或跳过，XML 1652.442 秒，SHA-256 `9d643e218b4a57521f2b821543ed03fb656ad89bd743e095e93f1b8b3794c614`。此前六个失败方法均已在该候选通过。普通单项及用例内先前的 5 秒、15 秒条件沿用原限值。运行目录的 `verified-apks/` 保存了与报告摘要一致的两包。

随后用这对 APK 重新安装到隔离包。专用运行 `c38107b1-1d9c-41e8-a5aa-831a05016d74` 先在 PID 26509 完成同一习惯的两次真实 Stop。一次带着原指标写入和 outbox 留下待清理状态，另一次仍待填写。PID 26571 重新打开同一数据库与密钥，恢复前者时沿用原记录，后者可以独立填写相同的值。两阶段分别返回 `PREPARED`、`RECOVERED` 与 `INSTRUMENTATION_CODE: -1`，宿主在 52.73 秒内完成两包清理并核实卸载。两套原件在 `df-160-check-in-companion-build/android/app/build/reports/dayforge-device/` 下的 `420ba8d701bc4cfe85025ddd91b3de71/` 和 `c38107b11d9c41e8a5aa831a05016d74/`。

## 已绑定旧设备的覆盖安装

2026-11-30 用同一 Mi 6 安装 `fe2e5819` 的 v20 应用及测试包，运行真实计数，在事务已提交、结果尚未返回时终止隔离包原进程。随后覆盖安装 `f107fd84` 的 v21 两包，保留原数据库、偏好及 Keystore。运行 `d79a97a8-b64b-4548-8346-f28347cd7ebc` 的旧版原摘要与新版投影摘要均为 `9f0397ed5876fa3e750aa7255ebd996913342b3c97d9e4a049bfcc89162eb016`。原命令恢复后，首次读取汇总在 `COUNT_SUMMARY_ENTERED` 返回 `COUNT_DISPLAY_HANDOFF_CHANGED`，本次升级验收未通过。完整输入、原进程中断证明及新版输出在构建工作树 `df-160-check-in-companion-build/android/app/build/reports/dayforge-device/bound-count-v20-v21-f107fd84-20261130155333/`。

第一次汇总发现了两个先后发生的操作：准备阶段成功重签旧版摘要，展示交接随后检查准备期间是否有写入。修订 `b15b474a` 在发生重签时重新从只读阶段认证。原先用于识别意外写入、取消和 DDL 的校验仍然执行。APK 替换也可能先启动接收器进程，修订后的专用宿主在启动恢复前终止隔离包进程并核实退出，以便比对真实恢复 PID。

2026-12-01 的复验 `4497f3b0-0614-4e98-90e3-44b5a841a3ee` 完成。Mi 6 从 `fe2e5819` 的真实 v20 文件覆盖到 `f84f3577`；旧 PID 24238，新 PID 24457。升级前与 v21 投影的原生存储摘要均为 `1a5702dfeeb05cc720ddc74455c7d08efb4e5d3af548812bec1f47cf7a67e48f`，第二次恢复保留原命令、原事实、原 outbox 和处于待交付阶段的原结果。专用宿主返回 `PASSED_BOUND_V20_UPGRADE`。新应用、测试 APK SHA-256 分别为 `ee30a4ba80dafe5e22761f02029b8033fce8229ffa1c4654196224c14cad469b`、`b264e58644a54a9aa88f596df784922688a37594e03aa82a0b422dda5d6487f2`。原件在 `df-160-check-in-companion-build/android/app/build/reports/dayforge-device/bound-count-v20-v21-f84f3577-20261201-0027/`。逐 Stop 指标的跨 PID 续办使用另一条专用验收。

## v20 只有习惯级待填标记的计时提醒

Mi 6 运行 `bea22ed27996481bb8ef2872411b1995` 在候选 `70e451ea` 通过 4 个完整类、29/29 项，零失败、错误和跳过。XML 253.822 秒，SHA-256 `e891736f14e87fa34de0e6215a32421d07733c0a0fbd438378d8c3c65735fe5b`。其中 `LegacyTimerHintUpgradeTest` 从 v20 Room 文件及原 DataStore 键格式经正式 Provider 升级。隔日的旧标记可按习惯名核对，界面仅显示相关历史；用户明确清除后，原业务行和 outbox 保持不变。切到另一账户再切回，旧入口和旧确认均失效。升级后同一习惯的两次新 Stop 可分别处理，即使数值相同也保留各自的来源与记录。

本批用的是实际旧持久格式夹具与真实核对菜单。上文的两版 APK 覆盖安装验的是旧 COUNT，跨进程运行验的是新版逐 Stop 的已填／未填状态。原件在 `df-160-companion-mi6/android/app/build/reports/dayforge-device/bea22ed27996481bb8ef2872411b1995/`。

## 2026-12-01 · 账户设置、打卡与页面操作

冻结源码 `8ed51af8`，运行 `203d87556109448b95007070a4d40e99`。Mi 6 执行 12 个完整类共 79 项，74 项通过，5 项失败，无跳过或错误。构建 9 分 25 秒，connected 21 分 3 秒，原 XML 1227.666 秒。原 XML 的 SHA-256 为 `b9bbeee1b9e24bb4593a5fb9edda3abe57faf0124b514cf590707bb3bb345e5a`。完整结果、五份失败 logcat、四档各自的原始观察与两张截图已复制到同一运行目录的 `failed-results/` 与 `additional/`。逐件摘要在 `ordinary-artifact-index.json`，最终两项隔离包查询均为空。

本次失败涉及折叠父项后等待子卡退出、独立指标已存后的页面交付、原主题编辑保存、同名主题两修订的选择，以及伙伴试演后的账户关闭与重开。四档两卡操作、双目标协调及包库各自的结果按原 XML 复核；受修订影响的完整类在新候选另行复验。

### 加入真实跨页旅程、大字号及修复后的设置

`70e451ea` 在同一 Mi 6 执行 15 个完整类 97 项，运行 `35fba036a2fb4c1dbf4723918d32b5cf`。91 项通过、6 项失败，无错误或跳过。XML 1285.281 秒，SHA-256 `fa7603e4c4a03e3e3e489c803b8de146c4d4fd3502c554909975a0846468e496`。六项涉及首次通过底栏进入“我的”、极窄屏展开具名菜单、指标提交后确认文案的可读时长、旧设备开关的可见状态、同名主题修订显示、伙伴设置的实际双包选择器往返。普通四档的 4 项均通过，均已使用实际系统栏与底部导航。完整档截图确认角色与气泡位于系统栏下方，两张卡的按钮和数值均可见。该次贯穿用例在首次导航就停止，未计为跨页打卡成功。

这次修改重新验证了父卡折叠动画完成后仍能具名找回原子项。独立指标的失败进一步定位到待交付文案优先显示时，伙伴的阅读倒计时已经启动。修订 `999b7c03` 从回执文字实际可见时计时。完整原 XML、失败日志、普通四档的八张原图和阶段观测都在同一运行目录；`companion-archive.json` 列出文件及 SHA-256。

## 普通覆盖构建的四档计数实屏

Mi 6 运行 `203d87556109448b95007070a4d40e99` 使用 `8ed51af8`、`deviceTest` 和隔离 Widget。完整 `CompanionCountComparisonTest` 四项通过，XML 合计 164.731 秒。每档的 A（Journey COUNT）与 B（Other COUNT）各有四条初始历史。两次点击都经原卡准入，各新增一条事实和一条 outbox，且能与本次命令回执匹配。下一张卡在第一笔提交前已接受点击。四档最终截图均能看到 A 的 1/1 与 B 的 1/7。

下表按 A/B 顺序列原始观测，首反馈来自“处理中”语义。首屏从数据已经准备好的页面打开算起，第二项准入从 A 的原触摸算起。

| 档位 | 首屏两按钮可用（秒） | 首反馈 A/B（毫秒） | 输入至原生提交 A/B（秒） | 提交至已存语义 A/B（秒） | 输入至已存语义 A/B（秒） | B 准入（毫秒） |
|---|---:|---:|---:|---:|---:|---:|
| 原设备小熊猫 | 7.895 | 265.0 / 232.0 | 11.235 / 7.973 | 7.180 / 9.083 | 18.414 / 17.056 | 514.3 |
| 账户简洁 | 4.630 | 124.6 / 112.8 | 6.501 / 8.718 | 8.487 / 6.755 | 14.988 / 15.474 | 234.3 |
| 账户完整 | 4.144 | 107.2 / 122.1 | 6.193 / 8.293 | 8.149 / 6.407 | 14.342 / 14.700 | 322.6 |
| 账户关闭 | 4.007 | 106.6 / 108.1 | 6.167 / 8.371 | 8.278 / 6.623 | 14.445 / 14.993 | 179.6 |

八笔观测全部超过 100 / 500 / 700 毫秒的首反馈、提交与结果参考线。完整档拖动跨过原按钮，松手未写事实、未导航；随后两次真实点按各生效一次。该拖动收集 51 个有期限的窗口帧，1 个用时 40.792 毫秒、期限 20.667 毫秒，全窗口回调丢失 0。每档只有一轮，覆盖插桩和截图采集属于本次配置。比较不同展示档位的发布性能仍需无覆盖近发布旅程；实际角色首帧时间与真人判断均无观测。

目视核对四档的八张原 PNG：旧档在 B 按钮旁写字、保存后挥手，简洁和关闭均无角色，完整档的具名气泡与两卡读数一致。完整档的两张图也显示熊猫头部与系统状态栏图标相交。此前测试 Activity 直接铺满窗口；主应用的 `DayForgeWindow` 使用真实安全区和底部导航的内边距限定整个业务内容与伙伴宿主。修订后的四档共用生产窗口及底部导航，实测窗口坐标并核对完整档的角色、气泡、卡片名称、原按钮和底栏边界。应分别重跑完整普通四档与近发布四档，新截图同原证据分别保留。[实屏命令与验收口径](../TESTING.md#mi-6-伙伴四档实屏对照)

原件位于冻结树 `df-160-companion-mi6/android/app/build/reports/dayforge-device/203d87556109448b95007070a4d40e99/`。四份 `observation.json` 与八张 PNG 在 `additional/connected/MI 6 - 15/companion-comparison/`，索引 `ordinary-artifact-index.json` 的 SHA-256 为 `32c290a130e14f27b75adc89fd6b697b0f71446401538306b6d2eb72d08c1c7e`。同批 XML SHA-256 为 `b9bbeee1b9e24bb4593a5fb9edda3abe57faf0124b514cf590707bb3bb345e5a`；本节只核算四项计数对照。

## 同源近发布四档与可见等待

Mi 6 候选 `70e451ea` 运行 `08c0ee5fefbc42b5b9d5c8d1c79535e5`。使用同源的生产窗口、实际触屏事件、真实 Widget Worker 和关闭覆盖的近发布构建，四个完整场景 4/4 通过，XML 95.757 秒。下面各格依原输入顺序列出两笔原始样本，单位毫秒，数值四舍五入。首反馈与最终结果均来自真实窗口上首次采到的语义，截图另作像素核对。

| 档位 | 触摸到首反馈 | 触摸到原生提交 | 提交到最终保存反馈 | 触摸到最终保存反馈 | 第一项触摸到第二项准入 |
|---|---:|---:|---:|---:|---:|
| 原设备熊猫 | 96 / 66 | 5026 / 3507 | 3183 / 4080 | 8210 / 7587 | 173 |
| 简洁 | 58 / 65 | 3221 / 4481 | 4030 / 3067 | 7251 / 7548 | 107 |
| 完整 | 40 / 60 | 3557 / 4847 | 3915 / 2938 | 7471 / 7785 | 113 |
| 关闭 | 36 / 43 | 3588 / 5123 | 4634 / 3490 | 8223 / 8614 | 62 |

八笔首反馈均在 100 毫秒参考线内，本地事务和最终保存反馈分别超出 500 和 700 毫秒参考线。四档各有两笔真实新增、各自原命令与两份 outbox，第二项均在第一笔最终结果出现前被接纳。每档各一对合成习惯，真实人的主观等待、误判和次日选择仍需单独观察。

在完整档实际拖动期间，窗口收到 53 个有期限的帧，1 个超过应用期限（42.15 毫秒，对应期限 20.67 毫秒），全窗丢回调 0。按拖动标记和测试包进程查 Perfetto，53 个目标 surface 帧均为 Late Present，其中 1 个标为 App Deadline Missed，52 个标为 Buffer Stuffing。两种计数的观察层次不同，不能据此宣布其余 52 帧都按时上屏。终帧原图已核对角色、气泡、系统栏及底部导航的位置。

原 XML SHA-256 为 `b37a9126f488eb4820f444fdc90a9e16b6db2773f94bec8ce12d248b8bdee41c`，Perfetto 轨迹为 `aa8896200042a817f43f294a08f6368618fb6863517e600fa4657ddf2019b380`。完整数据在 `df-160-companion-mi6/android/app/build/reports/dayforge-device/08c0ee5fefbc42b5b9d5c8d1c79535e5/`，含两包摘要、四份 observation、实际窗口截图、原 trace 和 `drag-frames.csv`。后续优化单列真实本机回执首次可见时间，保留这组原终点作为对照。

## 相邻存储和历史版本回归

R1 在 `70e451ea` 完成 27 个完整类 124/124 项，覆盖历代 Room 迁移、旧 COUNT 签名锚点和原账本接续。run `52b697bea2074359bc0b5f5126874f0a` 的 XML 用时 667.032 秒，SHA-256 `3576cee95d97cc5d9be2512bc6542bc83302cd0b161413fb594b51e8f4622d44`。运行使用同一台 Mi 6，零失败、错误和跳过，保留原 45 分钟设备容量。

| 后续完整批次 | 候选与设备结果 | 原件 |
|---|---|---|
| R2 · 旧会话及计数交付义务 | `06c24b60`，9 个完整类，39/39 项通过，XML 885.951 秒 | run `fa518ce0b04f4c318545b4565e89a698`，XML SHA-256 `992fb52bbd6280976f0296abf915202cd70c0ba7790f8d30f8887ffdfe444ab2` |

增加旧提醒具名入口后，`70e451ea` 也以通过 29 项门禁的同一 APK 完成两项专用复验。跨进程运行 `88780e5e-075c-4204-a796-f52546efec9d` 的 PID 依次为 31714、31774，双阶段成功且清理完成，合计 54.734 秒。真实已绑定 v20 源再次通过覆盖升级，前后摘要均为 `2512929960f31ac60c61bbe0eb62396cc593072c98394b2d30e923ffcdc1d78d`。两套原件分别在同一设备工作树 reports/dayforge-device 下的 `88780e5e075c4204a796f52546efec9d/` 和 `bound-count-v20-v21-70e451ea-20261201-0143/`。

## 修复后的设置、指标和可读性

Mi 6 普通候选 `852fddc8` 在 `92fb02ff54db46d39fceea8996f3f80d` 执行 9 个完整类共 90 项，89 项通过、1 项失败、零错误、零跳过。XML 541.054 秒，SHA-256 `cbe66818a10cb80532f0bde54edcdebd83dfc69a62e374727b12e97df791d051`。确认独立指标的原待办、最终具名文案、本次 12.5 与历史最新值 24.0；极窄应用窗口的中英文两倍字号菜单可点；旧设备开关与同名主题精确修订正常生效。伙伴设置完整类实际点两槽安装、组合应用、关闭和重开；该类以系统选择器注册表提供受控选件，两次 URI 打开、校验、安装及持久化走正式路径。

同一批的跨页旅程已通过原底部导航，应用两包、启动真实计时并完成首页计数，在目标父项展开后寻找子项失败。旧夹具直接滚动 LazyColumn；子项实际在父项内部异步展现。修订 `f54c285e` 绑定原父子 UUID，等待正式展开偏好与具名子项可见，再向原按钮发送真实触摸。保留原 12 秒窗口和 150 秒单项上限，后续以新运行结果判断完整旅程。原件在 `df-160-check-in-companion-build/android/app/build/reports/dayforge-device/92fb02ff54db46d39fceea8996f3f80d/`。

## 原命令回执提前显示后的同机结果

`f54c285e` 的普通四档与近发布四档均逐项通过。普通同批 run `78d6c2e97e8843508b2455e81340b99a` 完整结果为 83 项中 75 通过、8 失败，XML 705.469 秒。八项失败包括四个日历消费者用例、撤销测试重用旧的习惯行、贯穿夹具对后台返回的观察，以及首页／目标页在作出必要目标决定前检查指标表单。具名原卡的中间状态在完整与简洁两档都分别观察到两次，旧设备熊猫和关闭档均未出现。

近发布 run `5db2a2f502f745c7b41dc39aa77ca52f` 在同一台 Mi 6 使用真实 Worker，4/4 项，XML 97.108 秒。保留原生提交、最终进度、无重复写入和原触点断言，并新增“本机保存事实最早在原卡被观察到”的独立端点。数值按一对原触点先后列出，单位毫秒。末列从第一次触摸起算。

| 档位 | 首反馈 | 触摸到本机提交 | 提交到首个已保存事实 | 触摸到首个已保存事实 | 触摸到最终结果 | 第二项准入 |
|---|---:|---:|---:|---:|---:|---:|
| 原设备熊猫 | 102 / 69 | 5088 / 3560 | 3121 / 4071 | 8209 / 7631 | 8209 / 7631 | 201 |
| 简洁 | 63 / 50 | 3281 / 4626 | 52 / 32 | 3334 / 4658 | 7817 / 8155 | 120 |
| 完整 | 46 / 53 | 3486 / 4661 | 65 / 57 | 3550 / 4718 | 7665 / 8024 | 104 |
| 关闭 | 53 / 39 | 3376 / 4820 | 4063 / 3001 | 7439 / 7820 | 7439 / 7820 | 74 |

完整档两张原卡的本机保存反馈分别比同一次输入的最终结果早 4.11 秒、3.31 秒。该文案仅使用原写入返回且已通过事务结束核验的结果，展示后仍按原规则读取进度和交付。四档各有两笔新事实及两条原 outbox。物理手势期间 54 帧中 1 帧耗时 39.82 毫秒、期限 20.67 毫秒；窗口回调丢失 0。Perfetto 的目标 surface 有 54 个 Late Present，其中 53 个为 Buffer Stuffing，1 个为 App Deadline Missed。这里的改进是用户能尽早收到可信的本机反馈；500 毫秒提交和 700 毫秒最终结果参考线仍未达到。

原件在 `df-160-check-in-companion-build/android/app/build/reports/dayforge-device/5db2a2f502f745c7b41dc39aa77ca52f/`。XML SHA-256 为 `59d18e8ac9c8c491d4c6eddf9c91a48016b9b012e83834d86ebf7fcbe50cd346`，轨迹为 `7e2f1884dc89efdbb40c375f373920c32abecf110731dc808d0afe21857221f1`。

## 日历消费者的既有超时

Mi 6 上原始 `main@fe2e5819` 的已签名 v20 应用和测试 APK 也重现 `CalendarConsumerRefreshTest` 的四个 5 秒超时。该对照重新安装隔离包，先发现 4 项，再在同一 instrumentation 中实际执行全类，4 项均以状态码 -2 结束。诊断运行 62.42 秒，原输出在 `df-160-companion-mi6/android/app/build/reports/dayforge-device/3bf22241dc0841fdbc7ae8e2791174c3/`。该目录保存源版本、双 APK 摘要、安装与卸载证明及原生输出。

候选 `06c24b60` 的正式定向 run `76971cdb4eba4f30a3babd552ee72589` 同样 0/4 通过。XML 53.931 秒，SHA-256 `e78b8c977f695fcf1b3c26759ea00b5a2e77136941a37efa3438932bebac37ef`。到原有 5 秒期限时，首页、目标层级和个人页都尚未首次发布，且没有读取错误。详情页在两项已读到数量 6，另两项仍在加载。候选四项都已进入首页投影与目标页组合读取，首页持账户锁 2193–5125 毫秒，其余读取已排队等待 3585–5051 毫秒。旧版也有相同期限失败，结论限于同机的既有并发首读超时。保留四项失败和原门槛。

## 双习惯后续与真实 Worker

`06c24b60` 的普通 run `a389925dce4c410a93a1e9d1ffe5f508` 在 Mi 6 执行 6 个完整类 54 项，53 通过、1 失败。XML 474.078 秒，SHA-256 `c67a3b28372a41c741ab3cdc8a9a72549357d90a624e469ec9d5c301e635cfa0`。逐命令新增、撤销、触底与历史重放的真实仓库类已全部通过。首页原列表退出后选择继续，原习惯的原指标表单仍可填；层级原列表退出后选择结束，原对象归档，显式邀请仍可打开，输入 7.5 后 Room 只有一条该项记录。双习惯两种达标顺序和原按钮的轮次校验也在该批通过。

贯穿用例已实际恢复原 Activity 的草稿 12、进入子项详情和指标页、取消新搭配并回到原计时，在同一计时会话达到一分钟后停止，Room 返回真实终态。最终首页截图当时只显示目标、水杯及阅读，阅读卡上有“已完成”，计时卡因排序移出视口。用例因未观察到指定计时卡的可见终态而失败，后续的完整终态断言没有执行。截图与 journey.json 位于该运行目录的 `additional/`。修订 `e516bf06` 用原习惯 UUID 定位手机列表中的同一张卡。

C25 单列以 `debug-real`、关覆盖率、真实 Widget Worker 执行原完整 `RealWidgetRefreshLifecycleTest`。在 Mi 6 的同一 instrumentation PID 9959 按 a→b→c 完成 3/3 项，XML 15.901 秒，SHA-256 `a4c3ba2240f0ea9a9496eca77a1baa0259c1402a28ceb88bfaf5b64522e140a8`。该专项的 APK、发现、真实 PID、逐例日志和清理在 `df-160-check-in-companion-build/android/app/build/reports/dayforge-device/6accc1d68b104a4cb5149a72006202fb/`。它独立于普通固定分片的完整发现和覆盖率校准。

## 计数存储回归与同机旧版对照

R3 在 `e516bf06` 执行 15 个完整类，77 项中 62 通过、15 失败，零错误、零跳过。运行 `488739b97394447788b08848a6ddc627` 的 XML 用时 866.205 秒，SHA-256 为 `160454315d92f40e9256a3a41d52842b8ce94d277a9770426ec6a3a42b2a6836`。13 项共用的 GC 夹具用 v21 全部表结构核验已签名的 v20 主根。夹具修订 `2fe9ee41` 逐个核实 6 个新增对象后再比对 v20 的原行、签名与锚点。另 1 项恢复用例留有待交付的原计数；`aa5c7c33` 先验证该命令会阻止恢复阶段，再以同一回执完成正式交付，验证活跃恢复阶段仍能推迟 GC。两项修订均保留原业务防护。

第 15 项 `CountDisplayFormalBatchTest` 要求一次读取 SQLite schema，候选观察到两次。将未修改的 `main@fe2e5819` v20 双 APK 装回同一 Mi 6，完整类在 35.81 秒内重现相同行号、同一断言及实测次数（期望 1、实测 2）。诊断 run `70fb4d72b9774fa0aaea3e30052bcdb2` 的 `baseline-native.log` SHA-256 为 `09058af9080f66f110432553f964f7d030eb6128c979357e72bbb9d485d2e15f`；保留原扫描上限和该项失败。

R4 在 `aa5c7c33` 执行 12 个完整类。真机发现 85 项，83 通过、2 失败，零错误、零跳过。run `1bcdb4c7b88a4026b1b078d2ce2380aa` 的 XML 用时 987.545 秒，SHA-256 为 `5ebeca7eed78eed219774d559bb2eea9f54d588b2e7026859f7532adbfc9367a`。容量用例给 SQLite 的 schema 行增加隐藏字段，v21 在按原合同返回 `SYNC_REPLICA_V19_VIEW_INVALID` 之前抛出了通用异常。`cacb47f5` 对旧行及六个新增对象共用既有五列形状校验，在原例中分别测试旧触发器和新计时表，保持容量上限和签名校验。另一个失败为 `G0RecoveredPendingScreenTest`，旧输入方式在冷重开屏“打开编辑”的首次 DOWN 返回失败，后续直接同步与账本断言未执行。

## 真实触摸的异常收尾

`e516bf06` 的 run `321eb9fbcdd84852997305c10aa3dfbd` 运行四档对照及贯穿旅程，5 项中 2 通过。完整档的合成拖动 DOWN 获准后，Android 拒绝后续 MOVE。关闭档和贯穿旅程随后在原触点被系统以“同一虚拟指针已按下”拒绝。重新安装隔离包后，单独贯穿的 run `7b380f34364d455985867cbf493075b1` 在业务操作前重现这项拒绝。两份原始 XML 的 SHA-256 分别为 `59e427c9fc5b4f64734f56864e7bc1c23e80c35dba169156d8fa621cbada8df6` 和 `fe0adef36bc0b49d4ee14aee5f7ded3c4ea4e8f0e9730acd7cee26105b884924`。测试修订 `6849c157` 对自己已获准且未结束的输入尝试同一手势取消，保留最初的错误。此次失败没有产生新的跨页终态证据。

在 Mi 6 上单独恢复测试产生的虚拟输入后，聚焦的隔离包空白窗口实际接到一个手指的 DOWN、UP，身份、坐标、时间与触点一致。run `c248d8ec75b248faa243ad90760031d3` 的同期系统输入日志没有一致性错误，隔离包均卸载。随后重新运行原应用窗口的真实业务入口。在 `aa5c7c33` 的 run `70661573547244a7b38cc1b43a9d61ee`，手势异常收尾的独立回归通过；贯穿用例在首页首次启动计时处仍被原 UiAutomation 输入返回值拒绝，原窗口没有该次触摸回执，事务观察器也没有收到该次开始命令的提交。此时应用仍拥有焦点。两项 XML 用时 58.094 秒，SHA-256 为 `ede7977c78cc98efa2b257fb149b149bf87feb02fe26f556cf2c2fb4709f5028`。后续真实业务验收仍以原窗口实际接到触摸、原事务提交及真实画面为准。

## 四次真实业务触摸及原计数命令终态

在 `cacb47f5` 的 run `4a40f54bb3a14e7c956bb0211a2a22c8`，已应用自选形象和个性。开始自习、倒计数、目标内打卡和最后停止自习共四对 DOWN/UP，每个样本均由原业务窗口按原坐标处理恰好一次。目标指标表单的草稿经前后台切换后成功保存，退出设置试搭后自习仍是原会话。停止后的原计时卡已真实显示完成。记录中可逐笔找到 TIMER、COUNT、CHECK、METRICS、TIMER 五个原生提交。

随后核对计数命令时，原用例要求 `DELIVERED`，实际为 `CLOSED`，因此该次贯穿仍失败。Mi 6 的 3 项共 2 通过、1 失败，XML 129.055 秒，SHA-256 为 `6b2d7d69284906b1ff1664e16f0e3bf11e404c6b110fb2950ae285064174f807`。该场景的倒计数没有关联指标，阅读的指标来自另一笔 CHECK。按原协议，计数在保存事实后复核原提示规则，无后续时应关闭本次提示义务。修订 `b17bde29` 要求验证同一命令从准备、保存、交付待复核到关闭的各次事务状态、原请求与唯一事实，并在原计时卡显示完成时立即截图。后续运行按这套完整断言独立计数。

## 原卡消失后仍能读到回执

`cacb47f5` 在 Mi 6 的 run `8811f721f1a14c68b3aebaf3994acbbb` 通过全部 8 个完整类、86/86 项，零失败、零错误、零跳过。XML 755.537 秒，SHA-256 为 `9bbaa59765b11f13c559174499617ad17b58304ee89509ad4719534f24d3e5fc`。普通四档（旧设备熊猫、简洁、完整、关闭）各自完成两次原业务输入及最后的业务核对。

简洁档通过真实筛选菜单选“仅可打卡”，点原 CHECK。用例控制一次绘制顺序，使真实筛选先移除刚完成的习惯，另一项仍可打卡。固定顶栏只提供一个带原习惯名的礼貌读屏节点；切回“全部”可见原完成状态，Room 只含一条原事实与其唯一 outbox。首页来源被筛掉或目标父项收起后，用户还可从具名问题入口重读；只有原账户、原习惯、原轮次在同一页面访问内成功发布那次明确请求的结果，才结清原问题。无关读取、旧代次、页面撤销和原行缺失均不能替用户关闭。该批核对了应用的读屏语义，人工 TalkBack 使用体验单列。
