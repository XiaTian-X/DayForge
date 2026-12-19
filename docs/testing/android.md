# Android 执行与预算

[按风险选择范围](../TESTING.md#按风险选择验证范围) · [模块规则](../../android/AGENTS.md) · [配置与构建任务](../../android/app/build.gradle.kts)

使用 JDK 17 和 Android SDK。仅操作已获得授权的隔离测试包 `com.dayforge.testbed` 及其测试 APK。不要清除开发版或正式安装。先将环境变量 `ANDROID_SERIAL` 设为已授权真机的序列号。

后续所有 Android 测试统一使用已连接并授权的真机。不得下载、创建或运行模拟器、AVD 或系统镜像；
不得以 JVM/Robolectric 执行替代真机测试。没有可用真机时停止 Android 测试执行，明确记录未验证。
构建、静态审查以及此前的本地单测结果均不代表当前真机测试通过。

真机入口为 `./tools/verify android`，默认要求唯一已授权真机；
`adb` 的未连接、未授权、多设备歧义及 QEMU/AVD 均导致失败。使用 `deviceTest` 构建和
`com.dayforge.testbed` 包，执行本批 instrumentation 测试并输出覆盖率，结束后测试工具卸载测试包。
`./tools/verify all` 也要求真机。构建与测试均沿用锁定依赖，不下载系统镜像。

历史 `src/test` 测试已全部审查并迁入 `src/androidTest`，旧 JVM/Robolectric 依赖、资源映射和变体已移除。
构建配置拒绝 `src/test*` 中的 Kotlin/Java 源文件，防止新增测试落入无人执行的目录；所有 Android 用例仍由真机入口运行。

纯算法也在 instrumentation 中执行；参数化展开数须与静态方法数区分。Retrofit 请求预期直接使用仓库样例，
不能用被测 DTO 自己编解码生成唯一预期；网络边界只采集请求，断言回到测试协程执行。

## 启动前

- 先核实完整类及方法身份、预期命令耗时、设备性能、冷构建和准备/清理余量。已有数据时以同机同配置近期观测为依据，常规按历史耗时 1.5 倍加至少 3 分钟估算。预计到达总限时，按完整类拆批；单一完整类需要更大总限时须在开始前明确设置。
- 定向批次可在启动前设置 `DAYFORGE_TARGETED_TIMEOUT_SECONDS`（2700–10800 秒）。冷构建单列 `DAYFORGE_BUILD_TIMEOUT_SECONDS`（1200–3600 秒）。脚本在开始前固定预算，保留原 `targeted-budget.json` 与 `build-budget.json`。CI 外层截止、原单项限制和取消/失败反例仍然适用。
- 等待优先使用进程事件。按预计剩余时间调整检查间隔，接近截止或进入明确故障时再缩短。记录进程启动、阶段变化、失败、超时风险和实际退出；持续保留日志，避免重复全量扫描。中断后先查进程与正式终态。无可用终态的批次登记为未完成。
- 完整核对发现/执行身份、去重归属、源与 APK、结果 XML、覆盖率及实际清理。不同设备、配置和源码的结果分开记账；原失败保留。普通测试、真实进程终止、双机计数与指标九阶段、计时五阶段、Launcher/真实 Worker、近发布交互、CI 及 NAS 均有独立完成条件。[普通与专用配置核算](android-profile-ledger.md) · [进程恢复与双机准入](../PROCESS_RECOVERY_TESTING.md)

全局文件锁保证本机不同 worktree 的 Android 验证不并行；各 Gradle 调用使用独立 single-use daemon，
取消/超时终止并等待本次包装进程，随后仅 force-stop/卸载两个精确 testbed 包，再释放锁。
不得使用全局 Gradle stop、杀无关进程、清除正式 App 或从失败运行遗留文件拼出成功。
后端全量 pytest 和根工具测试也会验证同一跨 worktree 文件锁；在同一主机上不得与 Android
门禁并行，否则验证入口探针会因真实锁被占用而失败。联合验证按 `tools/verify all` 的
后端→Android 顺序执行，不能关闭锁或跳过探针规避互斥。
外部 Gradle 属性/环境注入 instrumentation 参数会被拒绝，本地 `android-build` 不发现/安装/执行测试。
工具回归使用临时生成物、伪命令边界和真实短命子进程验证顺序、缺批/漏项/重复、旧结果排除、
覆盖率缺失/损坏、APK 改变、过滤注入、链接目录拒绝、超时 join 与锁重用；这些不是 Android 行为测试。
运行器依据：[AndroidJUnitRunner 分批文档](https://developer.android.com/training/testing/instrumented-tests/androidx-test-libraries/runner)
及 [log-only 定义](https://github.com/android/android-test/blob/main/runner/android_junit_runner/java/androidx/test/runner/AndroidJUnitRunner.java)。

## 按完整类验证

日常定向真机入口按完整类选择，不接受方法、包、通配符或外部参数注入：

```bash
ANDROID_SERIAL="$ANDROID_SERIAL" ./tools/verify android-targeted \
  com.dayforge.data.repository.NextCoreRequestStoreTest
```

一次可显式选择多个相关类。入口复用构建/lint、真机与跨 worktree 锁、独立 testbed、官方
`log=true` 发现、普通方法与双层批次上限和进程取消收尾。每个选定类必须发现实际用例，
包含参数化展开；真正执行使用同一类集合与 `log=false`，新鲜 XML 身份必须与发现集合完全相等。
缺项、额外项、重复、跳过、失败、无效耗时、缺失/空覆盖率、APK 改变或清理失败均拒绝通过。
定向结果保存为独立 `targeted.json`，注明选择范围、身份、APK/发现/XML/覆盖率输入 SHA-256；
不执行全局覆盖率校准，不生成 `complete.json`，不声称全量通过。选择错误不得静默退回全量。
这是对完整类的显式验证，不是用过滤隐藏全量门禁中的失败。

## 完整验证与补片

全量门禁保留为关键集成/阶段收尾入口：

```bash
ANDROID_SERIAL="$ANDROID_SERIAL" ./tools/verify android
```

入口通过 `tools/run_android_tests.py` 执行一次 `lintDebug`、`assembleDebug`、`assembleDeviceTest`、
`assembleDeviceTestAndroidTest`；安装隔离 testbed APK 后，以官方运行器 `log=true` 在真机发现完整
用例身份（包括参数化展开），这一步不是行为测试通过。随后使用官方 `numShards=3` / `shardIndex=0,1,2`
顺序执行三次 `connectedDeviceTestAndroidTest`，显式 `log=false`，不使用类、包或其他用例过滤。
各批结束即保存 XML 和独立 `.ec`，核对三批身份并集与发现清单完全相等且无重复，才将三份新覆盖率
输入送入原 `createDeviceTestCoverageReport`。此时排除该报告任务的 connected 依赖，避免再跑一批；
不是跳过尚未执行的测试。真实测试和统计校准均须成功，且 testbed 清理完成后才写入 `complete.json`。

每次运行证据保留在 `android/app/build/reports/dayforge-device/<本次随机身份>/`：发现日志、三批
Gradle 日志/原始 XML/覆盖率文件和成功清单；成功清单记录 APK、报告与输入 SHA-256 和完整发现身份。
旧生成报告与覆盖率目录会移入该次 `prior-*`，不作为当前证据，也不递归删除用户文件。
原 `android/app/build/outputs/androidTest-results/connected/deviceTest/` 为单批暂存，结束后移走；覆盖率报告位于
`android/app/build/reports/coverage/androidTest/deviceTest/connected/`。
`tools/check_android_results.py` 拒绝缺失/空报告、失败、错误、跳过、统计错配、缺失/重复用例身份，以及
缺失/负数/非有限耗时（中断 XML 可能把未完成用例写成负数而没有 failure）。独立检查单批 XML 不证明
完整发现或覆盖率新鲜；完整验收必须经统一入口检查全部批次。任何批失败立即停止，不自动重试部分用例。
`tools/check_android_coverage.py` 要求输入校验、指标仓库和计时服务三个实际执行的应用类均有
非零源代码行覆盖，防止“测试执行了，但插桩没有记录”的报告被当作可靠统计。
这只是统计校准，不是百分比达标，也不能代替异常路径断言。

### 显式固定分片补充验证

完整运行因夹具问题中止时，先保留原失败、修复并验证受影响的完整类；剩余未执行分片可用
`ANDROID_SERIAL="$ANDROID_SERIAL" ./tools/verify android-shards 1 2` 补齐。索引从0开始，
仅接受原三片中的一片或两片，不接受重复、方法过滤、类过滤或更改分片数量。
原 `android` / `all` 仍执行完整三片及覆盖校准，不能用此入口替换完整门禁。

补充入口重新构建、核对APK、从真机runner发现完整集合及全部三片分配，再执行明确选择的
分片；逐片执行身份必须等于其新发现集合。只启动所选用例需要的自有临时后端，保留原
180分钟/片、150秒/普通方法及已批准例外、串行锁、警告门禁和testbed/后端清理。
旧XML或覆盖文件不参与本次判定。成功仅生成 `partial.json`，记录未执行片与新覆盖输入；
不生成 `complete.json`、不执行完整覆盖校准、不宣称全量绿色。组合审查须保留各次源码、
原失败、修正范围及尚未验证项，不能自动将不同运行拼成一次全量通过。

## 本地与托管构建

本地 `./tools/verify android-build` 运行下面两行中的四项构建和 lint 任务，不单独校验 release 清单。
[托管 CI](../../.github/workflows/ci.yml) 由[构建脚本](../../.github/scripts/hosted_android_build.py)分配任务。PR 按路径决定是否触发。触发时两项必须成功，最终由 `android` 汇总。合入主分支后的 push 执行两项。构建成功及按路径跳过均不代表真机通过。

| CI 任务 | Gradle 任务 | 构建／步骤／作业上限（分钟） |
| --- | --- | --- |
| `app` | `lintDebug`、`assembleDebug`、`processReleaseMainManifest` | 30／35／40 |
| `instrumentation` | `assembleDeviceTest`、`assembleDeviceTestAndroidTest` | 60／65／70 |

`app` 还核对正式版清单、桌面启动入口和包名。默认 JVM 堆见 [Gradle 配置](../../android/gradle.properties)，仅托管测试 APK 编译另设 Kotlin 堆。两个作业分别检查编译告警、输出摘要并保留日志。遇到中断，先查最后任务、进程收尾、内存和 GC 采样。保留原始失败，不能用一次重跑代替定位。

Android lint 使用官方 `android/app/lint-baseline.xml` 记录已有问题，并将所有未进入基线的
warning 提升为 error。Kotlin、javac 与 Android 资源编译警告由
`android/compiler-warning-budget.json` 按“类型、规范化消息、最大数量”登记，
`./tools/verify android` 会拒绝未知警告和数量增长。编译任务可能命中缓存，因此只有干净、
完整重编译后观察到的减少才可以用于下调预算；主机 SDK/命令行工具不匹配之类的环境提示
不属于代码警告预算。

纯编译配置变化先核对实际属性、根检查及精确 head 的托管冷编译；
不因堆参数变化重跑未改业务矩阵，不沿用先前真机/全量结果声称当前行为已验收。
CI 的 build/lint/告警结果与测试结果分开记录，原失败继续保留；一次成功不证明不存在
编译器泄漏或所有容量问题。后续受影响业务、联合/阶段收尾仍执行既定门禁。
`AndroidGradlePluginVersion` 和 `GradleDependency` 依赖实时仓库元数据，同一提交在不同缓存中
会产生不同结果，因此不进入 lint 门禁；锁定版本的升级必须通过独立的工具链/依赖审查 PR，
不能据此忽略编译、运行时弃用或其他静态分析问题。

Room schema、计时、后台任务或 Android 平台行为变化时还需要相应 instrumentation/真机测试。仅含 TODO、没有断言或没有执行路径的测试不计为有效覆盖。

## 特定方法的预算与业务条件

以测试方法的实际注解与内部断言为准，不能把专项余量用于同类其他方法。真实恢复的材料续行与对应界面等待可用 90 秒，其他阶段 60 秒，整段旅程 300 秒。`RealBackendMaterialJointTest.realConfigReplacementKeepsAppearanceDefinitionsButUsesNewIdentitiesAndActualBusinessAcks` 的 300 秒仅适用于该项联合旅程。记录各段单调耗时和素材重放，保留准备成本、关键断言及 HTTP 时限。再次超时须查明原因。

2026-12-06 经机主逐项批准，`RealBackendJointTest` 的正计时、倒计时及混合目标指标三项完整旅程在 JUnit 方法上设为 180 秒。计数与必要指标、一次性事项两项仍使用 runner 默认 150 秒。两台手机各用同一对新 APK 完整执行五项并核对原始报告，再进入同账户双机验收。原 150 秒样本分别保留 Mi 6 的 3/5 与 K60 Ultra 的 5/5。Worker 的 90 秒、双机设备每阶段 150 秒、宿主每阶段 180 秒继续执行。产品响应目标只作观察。[五项实测基线](../reviews/2026-12-06-first-release-business-gates.md#13235849-的完整五项与原计时边界)

**详情页的历史计时。** 2026-12-07 为 Mi 6（`Build.DEVICE=sagit`、`Build.MODEL=MI 6`）的两处详情操作增加了 6.5 秒参考值，分别是 `NextBusinessWorkflowTest` 的 `local_count` 和 `OneTimeWorkflowTest` 的 `after_original_undo`。原 5 秒参考值对所有机型保留。这些数值都只记录。必须实际取得写权限后才能发起计数，看到撤销结果后才能继续核对。命令拒绝、关闭失败、条件未满足或观察窗口用尽仍须报告。单项防挂死时限不变。

**2026-12-15 配置替换验证。** 直接发送的单方法与连续七阶段必须分别完成。单方法用三项旧活动替换为六项新活动，覆盖删除和创建数量不同的情况。保留角色图标、固定素材、目标、指标、关联任务以及全部真实删除前驱。阶段 0 至 5 各有 1、4、1、2、6、1 笔。七阶段继续用完整六项替换六项，各阶段为 1、7、1、2、6、1 笔，六笔活动连续分两组验证。两种路径均核对越序拒绝、逐笔实际发送与接纳、冷开原回执、发送端重放和后继组队列。单方法含准备在内仍限 150 秒，七阶段各限 150 秒且全类含清理限 930 秒。此前同规模单方法在冷重放时的截断保留原判。

**G0 短计数竞争。** 原鉴权与联合鉴权两组均须重现原生事务已经结束、内存证明尚未推进的窗口。锁外直接观察必须拒绝旧版本，真实发送响应和下一次写入须等待版本同步，重新核对入口、提交前与响应后的凭据。检查完整排空、冷重开及重放后的原生记录。不得用纯延迟观察替代上述结果。

**2026-12-15 单项防挂死时限。** 经机主确认，仅将 `NextStructuralCausalStoreTest.oneTransactionCapturesThirtyTwoOrderedOriginsWithoutGuessingIntermediateProjection` 从 180 秒、`ReplicaRecoveryUiIntegrationTest.explicitUiArchiveConsentAndForwardCompletionUseTheCanonicalProductionChain` 从 150 秒调整至各 300 秒。保留全部 32 次真实发送与接纳、31 条替换关系及空队列核对。恢复界面仍保留内部 140 秒等待、归档与确认步骤和全部业务断言。其他时限不变。[原始截断记录](../reviews/2026-12-15-k60-full-recheck.md)继续保留。

**同日计数的真实历史准备。** `G0RecurringActionCostTest` 的 80 条历史场景按 30、20、15、15 笔分段准备，使用同一数据库、账户、安装、时区和业务日。每段独立限时 900 秒。每笔经原服务写入、接纳和重放，段间核对原始来源、接纳记录、已有事实和空队列。后续 20 次真实操作及冷重开共用原方法的 900 秒防挂死上限。准备和实测合计最多 75 分钟，另计初始建库和清理。与旧版单个 900 秒的范围不同，报告须列出各段与完整旅程，不能仅引用方法体的时间。8 条历史场景的准备、20 次操作及冷重开仍在同一个 900 秒方法内。任何一段中断都不能宣称已完成。

## 计时失败与交付顺序

严格计时失败读取的受影响矩阵包括完整 `StrictTimerFailureTest`、`DurationDayAllocatorTest`、
`TimerTransitionDaoTest`、`CapturedDayStatisticsTest` 和 `NestedViewModelTest`。
`StrictTimerFailureTest` 使用真实文件 Room 验证跨午夜待结算不写完成/分摊/outbox、暂停不计时、
确定的更早/更晚断签优先、捕获时区/DST/绝对时限上界、损坏片段拒绝、冷重开、正常 stop/cancel
以及 App/小组件共同判定；不修改手机时钟，不冒充完整计时服务或新轮次同步验收。
实际会话资格仍由原服务及开始规则测试覆盖；只读待结算上界不是完成阈值证明。

**同请求与前序 ACK 分开验收。** 首页和目标页分别保留当前计数及两项关联指标的真实请求、接纳、重放和时间线。前台交付可能早于同请求 ACK，该时间关系单独记载。另用已提交、已发送且与前台习惯无关联的前序请求制造后台负载。按请求身份核对原生事务，必须在计数与指标各自的提交后交付窗口内实际取得数据库资源。等待锁、同步函数开始或人为推迟页面均不能作为重叠证据。旧样本保持当时判定。
