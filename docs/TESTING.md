# 测试规范

当前机器凭据和跨端验证矩阵见 [API 安全审查](reviews/2026-12-05-api-security.md)。以下按日期记录的旧 Token 成功路径保留为历史证据。新合同要求同一路径拒绝机器凭据，交互 JWT 继续承担原有事务、回放和恢复断言。

## 本地命令、恢复与整链交付

以影响范围选择完整风险类。涉及数据库、权限、同步、计时或账外写入时，覆盖原完整拒绝矩阵和受影响的业务/恢复入口。真实设备只操作授权测试包。本机维护脚本测试允许使用临时目录和替身 Docker 命令，实际 Docker/NAS 环境另行验收。[命令与读模型合同](designs/2026-11-02-refactor-delivery-goal.md) · [本轮证据](reviews/refactor-verification.md)

**重构交付按实际结果判定。** 产品延迟只超出历史基线，且同次运行已完成全部功能断言时，分别记录原始测试状态、实际耗时和已证实的功能结果。若超时截断了提交、幂等、恢复或资源关闭断言，该部分仍待验证。安全检查、业务时限、测试防挂死上限及真实设备证据沿用各自合同。[交付标准](designs/2026-11-02-refactor-delivery-goal.md#怎样判断可以交付)

**启动前冻结范围与预算。** 完整三片每片上限180分钟，定向批次仍45分钟为默认总命令容量。真机测试单项上限 150 秒；已有逐项批准且在代码中固定的真实业务例外按原合同。已批准的额外整批容量只扩展其外层截止。构建、整批、单项和产品目标分别记录。后端作业上限 40 分钟。门禁对上述固定值的检查继续执行。

2026-12-06 经机主逐项批准，`RealBackendJointTest` 的正计时、倒计时及混合目标指标三项完整旅程在 JUnit 方法上设为 180 秒。计数与必要指标、一次性事项两项仍使用 runner 默认 150 秒。两台手机各用同一对新 APK 完整执行五项并核对原始报告，再进入同账户双机验收。原 150 秒样本分别保留 Mi 6 的 3/5 与 K60 Ultra 的 5/5。Worker 的 90 秒、双机设备每阶段 150 秒、宿主每阶段 180 秒及产品响应目标均按原合同验收。[五项实测基线](reviews/2026-12-06-first-release-business-gates.md#13235849-的完整五项与原计时边界)

2026-12-07 机主允许按 Mi 6 的性能适度放宽。本轮选择 6.5 秒，用于 Mi 6（`Build.DEVICE=sagit`、`Build.MODEL=MI 6`）的两处详情验收。`NextBusinessWorkflowTest` 在一次记录数量 3 后等待 `local_count`，`OneTimeWorkflowTest` 在撤销后等待 `after_original_undo`。每笔保留同一时钟区间的实际耗时、是否满足原 5 秒基线与当前门槛。Mi 6 在最长 45 秒内继续观察，满足原条件后完成该用例后续的业务核对，再判定速度。业务失败与观察超时仍须报告。K60 和其他机型沿用 5 秒，既有失败按原候选记账。

数量 3 用例在 Mi 6 上同样观测首次取得写权限及撤销结果。这两处仍按 5 秒判定。超过判定线后，只有实际取得权限才能发起计数，只有确实看到结果才能继续核对。命令拒绝、关闭失败和观察超时仍直接结束该用例，原生方法总时限为 150 秒。


**打卡伙伴 Mi 6 专项全量。** 2026-12-01 用户授权调整正式分片的整片机时与真实 Worker 配置。`f81ef793` 按冻结的 774、832、812 分钟执行。12 月 3 日的三片分别为 855、885、785 分钟。12 月 5 日换姿修订新增两项，依据 Mi 6 真实发现和逐项耗时，只有第 1 片超出原时限。当前第 0、1、2 片分别预留 855、950、785 分钟，共 43 小时 10 分。另计两份构建、真实 Worker、校准及收尾，宿主总上限 46 小时 25 分。每片开跑前仍须根据候选 APK 的实际发现校核估时。历史会话的续跑及终态复核使用与该会话一同冻结的工作树和片额。构建上限、每项业务与性能期限、原有逐项长用例特例各沿用原约定。[分片估时依据](reviews/2026-11-30-companion-acceptance-matrix.md#正式三片的实际容量与专用配置)

运行前在两个干净工作树冻结相同代码、合约及内嵌样包。先在 Mi 6 用普通覆盖 APK 获得原整套与三片身份，再对普通片的实际过滤发现逐项核对。唯一转交的 `RealWidgetRefreshLifecycleTest` 使用同源 debug-real、coverage-off、真实 WorkerFactory，在一个进程中按 a→b→c 执行三个原方法。每片的原始 XML、失败或缺失、真实进程与已安装 APK、覆盖输入和隔离后端证明单独归档。三个普通 EC 仍须经过原 AGP 覆盖率报告与校准。专项证书要求全部证据通过，既有普通全量沿用自己的配置与结果。

从普通工作树运行以下入口。指定授权 Mi 6 的 `ANDROID_SERIAL`、JDK 17 与 Android SDK，另设 `DAYFORGE_BUILD_TIMEOUT_SECONDS=3600`。预算参考取同一目录下经过设备发现与估时的 32 位 run ID。每片分别核对原预测秒数为正、向上取整分钟一致、预测在本片已批准的上限以内。更新估时或增加用例时沿用原始物理发现与真实样本，片间各用自己的余量。Worker 工作树用于独立输出该配置的 APK。启动时会输出两处证据目录。中断恢复可显式追加 `--resume` 与该次普通 run ID，先复核已执行单元的原件和设备再接续。

```sh
python3 -B -m tools.run_companion_full --worker-checkout "$WORKER_CHECKOUT" --budget-reference "$COMPANION_BUDGET_RUN"
```

专项分别核对七次 Gradle 调用的 Kotlin、Java 和 Android 资源警告。普通构建、三片真机执行、Worker 构建与执行、覆盖率报告各自使用该次源码冻结的预算。原日志缺失、与回执摘要不符、无 Gradle 终态或超出预算，均会阻止签发专项证书。并列的用例结果保留原状态。

可在宿主上对普通 run 目录执行只读复核。命令将各次结果和原日志摘要输出到标准输出。旧版计划未封存普通构建日志的摘要时，在命令末尾加 `--legacy-build-sha256` 及已独立归档的该次摘要。

```sh
python3 -B -m tools.companion_full_warnings "$COMPANION_RUN_DIRECTORY"
```

- 先核实完整类及方法身份、预期命令耗时、设备性能、冷构建和准备/清理余量。已有数据时以同机同配置近期观测为依据，常规按历史耗时 1.5 倍加至少 3 分钟估算。预计到达总限时，按完整类拆批；单一完整类需要更大总限时须在开始前明确设置。
- 定向批次可在启动前设置 `DAYFORGE_TARGETED_TIMEOUT_SECONDS`（2700–10800 秒）。冷构建单列 `DAYFORGE_BUILD_TIMEOUT_SECONDS`（1200–3600 秒）。脚本在开始前固定预算，保留原 `targeted-budget.json` 与 `build-budget.json`。CI 外层截止、原单项限制和取消/失败反例仍然适用。
- 等待优先使用进程事件。按预计剩余时间调整检查间隔，接近截止或进入明确故障时再缩短。记录进程启动、阶段变化、失败、超时风险和实际退出；持续保留日志，避免重复全量扫描。中断后先查进程与正式终态。无可用终态的批次登记为未完成。
- 完整核对发现/执行身份、去重归属、源与 APK、结果 XML、覆盖率及实际清理。不同设备、配置和源码的结果分开记账；原失败保留。普通测试、真实进程终止、两机九阶段、Launcher/真实 Worker、近发布交互、CI 及 NAS 均有独立完成条件。[普通与专用配置核算](testing/android-profile-ledger.md) · [进程恢复与双机准入](PROCESS_RECOVERY_TESTING.md)

## 打卡伙伴双包与 Room v21 的定向验证

伙伴包库和设置使用真实 v1/v2 样包。覆盖撤销文件访问后的双槽安装、跨版本混选、规范摘要、删除重装实例、A→B→A、选择器晚到、损坏关停、断点恢复与容量边界。设置测试分别核对显式账户选择和原设备级计数开关。使用已授权真机，按本节前述规则确定批次预算。

```sh
./tools/verify android-targeted \
  com.dayforge.data.companion.CompanionLibraryTest \
  com.dayforge.ui.screens.settings.companion.CompanionSettingsTest \
  com.dayforge.ui.screens.settings.SettingsThemeIntegrationTest
```

v20→21 在已有 COUNT 主根上迁移，须核对迁移前后 Room identity、全部旧表原生行与旧 DDL；从 v21 对照旧根时只剥离 `timer_metric_stops` 表、两个索引和三条冻结触发器。主根认证及其锚点使用这份精确的 v20 视图。派生 COUNT 封套另验原账户绑定、原 MAC、完整可达节点和控制代次，才可用原密钥更新封套。已有 v19→20、空库初始化、正常重开、清理、GC 和副本恢复拒绝矩阵继续按影响运行。新增的完整迁移类可单独执行。

```sh
./tools/verify android-targeted com.dayforge.data.local.TimerMetricStopTrustMigrationTest
```

复验计时测试遗留的自动同步工作时，在同一仪器进程先跑完整 `TimerServicePersistenceTest`，再跑完整 `CheckHouseholdJourneyTest`。前者用真实计时服务、Room 和 outbox 检查开始、暂停及切换，并在测试账户的调度入口记录同步唤醒。后者在原 WorkManager 执行真实 Worker，核对同步回执、实际退出与清理。进入后者前，两条自动同步队列中已有的工作必须都已终结。

旧习惯级待填标记的升级另跑 `com.dayforge.ui.metrics.LegacyTimerHintUpgradeTest` 完整类，三项各限 150 秒。该类在真机测试包内生成历史 v20 Room 文件，按原版 DataStore 键写入两个习惯的标记，再通过正式 Provider 打开 v21。验收覆盖隔日的具名入口、已有关联历史、无关联历史、明确清除前后原业务行和 outbox、A→B→A 对旧入口和清除动作的拒绝，以及两个新 Stop 各自跳过或录入后的结果。此类需保留独立 XML。旧 APK 覆盖安装的已绑定 COUNT 和逐 Stop 跨 PID 续办另有设备运行记录。[专用恢复门禁](PROCESS_RECOVERY_TESTING.md#计时指标待办跨进程续办)

伙伴包的系统点选可与普通设置回归分开核对。Mi 6 上从真实设置页打开形象 ZIP 和个性 JSON 两个按钮，在 Android 文件选择器内各选对应的测试样包。逐一检查返回后的名称与版本、安装前后的当前搭配、显式应用后重新进入设置的两个确切实例。专用测试 APK 的只读文档根可提供每份文件的真实打开次数，普通已验目标 APK 保持相同字节。实际运行的两组 APK 摘要、外置仪器补丁、原始结果与已知冷启动失败见[系统选择器验收](reviews/2026-11-30-companion-delivery.md#mi-6-系统文件选择器的真实往返)。

当次候选、实际运行范围、结果和待验项目见[伙伴一期验收记录](reviews/2026-11-30-companion-delivery.md)。

### Mi 6 伙伴四档实屏对照

同一来源分别执行功能和近发布两批。每批完整 `CompanionCountComparisonTest` 4 项，使用 API 31+ 的窗口帧期限。保持原设备开关开启，依次比较未显式选择的旧熊猫、账户简洁、内置完整、账户关闭。每例从相同两张计数卡、八条指定历史、空发送队列和未导入包开始。一次真实本地引导同步后，操作期间没有主动上传或关联指标弹窗。A、B 各触摸原按钮一次，两条命令的事务结束分别按命令 ID 与原按钮、事实和发送源对应。第二项只等原按钮可点，真实准入和最终保存均需观察。完整档另把角色拖至 A 的原按钮松手，先验证原事实与队列，再执行相同的两次点击。

从仓库根目录运行，预先设好 JDK 17、Android SDK 和授权 Mi 6 的 `ANDROID_SERIAL`。两批顺序执行。历史相邻的两项家庭旅程合计 176.514 秒，当前四项首次估 6 分钟执行，按 1.5 倍加 3 分钟留出约 12 分钟的设备预算。近期本分支冷构建超过 1200 秒，本例在启动前单列 3600 秒冷构建上限。整批 2700 秒、单项 150 秒，功能与性能分别留档。[历史预算依据](reviews/2026-11-30-companion-plan-review.md#历史数据与可移植性)

```sh
DAYFORGE_BUILD_TIMEOUT_SECONDS=3600 ./tools/verify android-targeted com.dayforge.ui.CompanionCountComparisonTest
DAYFORGE_BUILD_TIMEOUT_SECONDS=3600 python3 -m tools.run_companion_calibration
```

普通批次使用覆盖构建和隔离 Widget，保留早期反馈与最终画面的截图候选。近发布批次使用无覆盖 `releaseCalibration`、真实 Widget Worker 和内置图，关键区间只采原窗触点、准入、语义、事务与系统 trace；截图在两张原卡均发布已存后采。启动命令打印独立证据目录，保存 APK 摘要、设备、预算、发现、XML、`observation.json`、PNG 与 `comparison.pftrace`。首次双按钮可操作的起点是已准备数据后的页面打开，应用进程已启动。以 100／500／700 ms 分别对照输入至原位反馈、原生提交及必要结果，逐笔报告超标。未采到处理中状态时保留空值。语义或截图时间不能确定熊猫写字或庆祝的首个实际呈现帧。

完整档报告拖动期间窗口实际总时长与该帧期限，并列整段回调丢失数。复核系统结果时用下列查询查看该进程、该拖动切片的逐帧图层、迟呈现与归因，按应用窗口图层统计。没有匹配帧时记录未归属，不能报零卡顿。四次受控任务不能估算 P95。像素需另行查看原 PNG，首次使用者的保存判断、额外拖动及隔日是否继续使用须由独立真人试用记录。[Perfetto FrameTimeline](https://perfetto.dev/docs/data-sources/frametimeline) · [Perfetto 采集命令](https://perfetto.dev/docs/reference/perfetto-cli)

```sh
trace_processor query -f docs/testing/companion-drag-frames.sql "$RUN_DIR/comparison.pftrace"
```

## Android 测试执行约定（2026-09-20 用户决策）

后续所有 Android 测试统一使用已连接并授权的真机。不得下载、创建或运行模拟器、AVD 或系统镜像；
不得以 JVM/Robolectric 执行替代真机测试。没有可用真机时停止 Android 测试执行，明确记录未验证。
构建、静态审查以及此前的本地单测结果均不代表当前真机测试通过。

真机入口为 `ANDROID_SERIAL=<设备序列号> ./tools/verify android`，默认要求唯一已授权真机；
`adb` 的未连接、未授权、多设备歧义及 QEMU/AVD 均导致失败。使用 `deviceTest` 构建和
`com.dayforge.testbed` 包，执行本批 instrumentation 测试并输出覆盖率，结束后测试工具卸载测试包。
`./tools/verify all` 也要求真机。构建与测试均沿用锁定依赖，不下载系统镜像。

无真机的托管 CI 仅执行 `./tools/verify android-build`（编译、lint、APK 和编译警告门禁），
明确输出“真机测试未执行”；CI 绿色不代表 Android 行为验收。PR 必须记录当前变更的验证范围、
结果和未执行项；涉及 Android 行为时附对应真机结果，纯文档/工具配置变更不强制全量真机测试。
历史 `src/test` 测试已全部审查并迁入 `src/androidTest`，旧 JVM/Robolectric 依赖、资源映射和变体已移除。
构建配置拒绝 `src/test*` 中的 Kotlin/Java 源文件，防止新增测试落入无人执行的目录；所有 Android 用例仍由真机入口运行。

## 验证层级

### 整合提交精确 CI 与主分支核验（2026-10-14）

`bfb2af03c0e38adcc8ba79b3529e7e560f8fb9ab` 的 CI `38491878034` 全部通过：后端
3212通过、1条预算内开发密钥告警、2062.94秒、覆盖率95%；Android构建/lint12分25秒，
repository通过；托管双架构容器 `38491878004` 通过。本机未运行Docker。
PR #391已合并为 `d24db8b8256499c1c9eb7dd985c7eeeee5a91bf5`，实际main与候选的tree
同为 `6dfa15f89798005a933380d1255c3eef3bed5c62`，diff为空。本次未重跑未受影响的真机
全量或极端容量测试；下列原失败和修复范围保留。人工验收及默认v5启用仍未执行，
合并不代表这些门槛通过；收尾与清理状态见整合审计当前节。

### 第三固定分片收尾及指定用例容量（2026-10-14）

`170d8ed` 的CI `38416747575` repository/backend/android均通过；托管后端3212项通过，
1条预算内告警、2077.62秒、覆盖率95%，托管容器`38416747514`通过。本机未运行Docker。
真机run `b688b6d5253d4915bb5d0fc79d7266ad` 已结束：索引2的1024项为1021通过、
3失败、0错误/跳过，XML6837.448秒，connected1小时54分50秒，未触及180分钟整片上限。
原XML及逐例logcat保存于该run的`failed-results/`；XML SHA256为
`14499784cb3351b5ac643ca31faeeb89a222b7d06d7db256559a8e41b96fb0d8`。

- `CheckInWidgetConfigActivityTest`：生命周期取消在Compose规则收尾时于非Main执行，
  与原配置类失败相同；仅让已关闭Activity的effect scheduler在Main排空，保留筛选断言。
- `WidgetCleanupRecoveryTest`：无绑定刷新会发布当前账户的合法显示归属标记，原夹具
  误要求整个Preferences为空。改为精确只允许当前标记，补旧名称、数量、动作及旧标记
  样本，要求全部消失；取消传播、当前账户、绑定清除和业务数据库零变更断言保留。
- `NextStructuralCausalStoreTest`：32层完整因果链在150秒中止，31/32于148.955秒确认；
  逐层持续推进，末段约7秒/层，尚未验证第32层及最终断言。不是整批容量不足，也无
  当前证据证明卡死或业务报错。保留该失败，不凭31层通过宣称整条链成功。

两项小组件完整类共3项：首轮`da4704aaff7c418ab33ebf13f61defdd` root76通过，构建46秒
因Preferences的`to`重载产生错误Pair类型失败，未运行行为；改为显式Kotlin Pair后，
`7926a2426fda427a93c737239d54db4f` 3/3通过、无失败/错误/跳过，root76（5.803秒）、
构建/lint1分27秒、connected1分25秒、XML26.264秒，发现/APK/覆盖输入及testbed清理通过。
它只覆盖两个受影响完整类，不抹除原1024项运行的失败或冒称全量通过。

用户明确批准适当增加临界用例容量：仅32层完整因果链显式180秒，其他普通方法仍150秒；
仅真实恢复的材料续行及对应UI等待90秒，其他阶段60秒，完整旅程仍300秒。
两项原300秒旅程、完整分片180分钟/片、定向45分钟、产品/HTTP超时及全部断言保留。
容量回归核对明确注解和两层续行等待的配对；不改变测试名、分片或过滤失败。
随后只验Causal与真实恢复两个完整类，保存和小组件已通过范围不重复，结果如下。

最终run `8ac183c593c24c28bb3ff14fa9dc1db8`：Causal28项及真实恢复1项共29/29通过，
无失败/错误/跳过；root76通过（6.165秒）、构建/lint1分42秒、connected9分13秒，
XML521.823秒。32层全部确认117.068秒，完整用例118.139秒；真实恢复229.182秒，
归档43.643秒、确认41.892秒、续行57.153秒、恢复后普通同步24.162秒。源端新增指标0、
恢复端1、旧JWT/错误账户拒绝、两个后端数据库终态及清理均通过。该批产品APK与
`170d8ed`相同，SHA256为`8116144a9e5d37c41dcb7603c38e1f8b5db3bd40559c3753b1d8ece45315acb0`；
测试APK为`76462bd18ca52e6ce2d054aaec6e45cf3d30c2c0523641b708b94751bebeed7f`。
XML SHA256 `67bd2d4f51dd1c4156a11a3e1c9003b62b513b15bc603d6e1eb36dd0d6b5423d`。

组合审查核对当前真机发现2947项，原三片948/975/1024不交且并集完整；新增的StageStore
格式用例已在14项定向批次执行。三片原XML及修复完整类的身份并集没有遗漏或旧身份，
每个当前身份均有通过用例证据，原六项分片失败及各次失败仍保留。按排序后的身份二元组
使用紧凑JSON编码，并集SHA256为`c1a4645b12459e2f823c48443edb9b0d4db6224618baa2538bc0f4856f177be2`。
这是多运行组合审查，不生成或伪称一轮完整门禁的`complete.json`。相对`ac56be9`的产品
变化仅为已验证的固定哈希模式复用；后续均是夹具/容量/工具/文档修正，不重跑未受影响全量。

另用第三片真实覆盖输入作JaCoCo链路校准，不以覆盖输入替代该片的失败结果。输入
SHA256为`8baf81955f23f319fcb8d941db22c05e9b4a23bc1db02b9221146b69d7c8749e`；
同一产品APK生成报告29秒，无类ID不匹配，NumericInputUtils、MetricRepository、TimerService
三个校准项均有覆盖源码行。报告SHA256为`87bc3e3d491ddb33bc1a99b16f92ce02090e69dc72b1004202a0323b2e90ac52`，
生成前后两APK哈希不变。该步骤只证明覆盖采集/报告链有效，不承诺全覆盖或新的百分比。
剩余为保存候选后的精确CI、最终整合及main核实、清理和已列明的人工验收。

### 第二固定分片的实际失败（2026-10-13）

`af66311930e74315b0fdf4a56ca971f6` 已结束，非运行中：索引1的974项为972通过、
2失败、0错误/跳过，XML6245.571秒，connected1小时44分33秒，未触及180分钟整片上限。
索引2尚未执行，未生成成功的部分证据；不能将本次记作1998项通过。
原XML及逐例logcat保存在该run的`failed-results/`，XML SHA256为
`5abaefefd02d2cf8390fe990fb724523828002dc032e6aff1637b5060bd8c7db`。

- `RealBackendReplicaRecoveryJointTest`：归档45322ms、确认43616ms；续行在60011ms触及
  已批准的单阶段60000ms限制，总用例199.458秒，未触及300秒总预算。
  恢复后新指标普通同步未执行，测试后端终态审计因缺少该指标也失败，不能算清理审计通过。
  增加仅含栈位置的测试超时诊断，保留阶段/总时限和全部断言；尚未确认是产品性能还是夹具问题。
- `CreateHabitViewModelTest.updateName_clearsErrorMessage`：200次10ms轮询在约2秒结束；
  同片真实存储保存回归用例耗时5.045秒。改为直接等待StateFlow终态，保留10秒有界等待
  和150秒方法上限，不调整产品保存逻辑，不减少持久化、错误状态及重试断言。

只复验上述两个完整类；原首片失败及已通过的配置类6项仍保留独立范围，不重跑无关部分。
`fa6f229` 的精确CI `38401959450` repository/backend/android均通过，托管容器检查
`38401959712`通过；它们不代替本次Android行为复验或最终组合核验。

定向run `bf195537aafd4384b4f3fe218dd2a289`：两个完整类17项为16通过、1失败，
XML231.660秒，connected4分16秒；CreateHabitViewModelTest全部16项通过，原失败
方法1.249秒。真实恢复仍在续行60034ms失败（归档47596ms、确认44226ms），并非
整批或总用例容量不足。安全栈抓到`replicaDestinationAccess`解码状态时重复编译哈希正则；
不能仅凭一次栈采样认定它解释全部耗时。该run的失败XML/logcat也另存`failed-results/`。

仅将`ReplicaSwitchStage`及同文件收据/目标中的固定哈希正则预编译复用；匹配内容、
逐次反序列化及全部权限/存储/文件校验保持不变，不缓存身份或校验结果。补齐所有哈希
字段的合法小写及长度/大写/非十六进制/换行/空格/全角拒绝用例；本轮仅验StageStore
完整类及真实恢复完整类，保存测试类无需重跑。恢复60秒阶段限制及300秒总预算不变。

最终run `f2384acda03348ceab0f7771d66e546b`：StageStore14项及真实恢复1项共15/15通过，
无失败/错误/跳过；root76通过（5.522秒）、构建/lint3分1秒、connected5分27秒，
XML300.265秒。真实恢复用例242.352秒：归档46.053秒、确认44.221秒、续行59.268秒、
恢复后普通UI及新指标同步26.799秒。原服务器新指标为0、恢复端为1，旧JWT/错误账户
拒绝、素材恢复、testbed清理及自有后端终态审计均通过，已生成`targeted.json`。
XML SHA256 `81e427fe5dd40a52e2affb07945ce6e90c86aa91b5c33d1c8542b9c0d9129d7e`。
该轮通过不证明稳定性能余量：续行距离60秒仍不足1秒，保留这一风险；未抹除之前两次
超时、未提高该轮期限、不将定向结果称为全量。当时下一步只补原第三固定分片，再做
组合范围/覆盖证据审查与新精确head CI；原首片及第二片已验部分不重复全量重跑。

### 联合测试后端退出信号修正（2026-10-13）

`409facd` 的CI `38396705049` 后端为3209通过、1失败、1条预算内告警，耗时2038.72秒；
不是容量超时。失败是 `test_owned_joint_host_stops_with_terminal_proof_even_with_repeated_signals[2]`
期望退出0、实际130；repository及Android构建/lint通过，托管双架构容器检查也通过。
pytest失败后的OpenAPI检查未执行，旧 `ac56be9` 绿色不能当作本提交通过。

普通及恢复测试后端的CLI在 `serve()` 返回前恢复默认信号处理，迟到的包装进程信号可能
中断终态校验后的正常退出。[uv信号转发说明](https://docs.astral.sh/uv/concepts/projects/run/#signal-handling)
说明了包装进程的转发行为；CI未保留子进程完整日志，因此用本地确定性回归验证这个窗口，
不将一次原测试重跑成功当作修复。原两项本地通过（5.28秒）；增加返回后自发迟到信号，
旧代码两项稳定失败为143/130（4.32秒），退出0和全部终态数据断言保留。

修正仅让两个自有CLI测试后端保持其幂等停止处理器直到进程退出，不改API、产品服务、
业务状态或时限。扩展普通/恢复后端的SIGTERM/SIGINT矩阵，并保留真实恢复终态用例；
两个完整模块共5/5通过（20.82秒，1条预算内告警），三个改动文件Ruff/格式和mypy通过。
这是测试后端生命周期的定向证据，不冒称新的3212项后端全量或Linux CI已经通过。

当时运行的真机补充分片使用启动时 `ad75903` 的已加载测试后端，未重启该进程；
run `af66311930e74315b0fdf4a56ca971f6` 新发现2946项、三片948/974/1024，执行所选后两片。
实际结束结果见上节，不能由上述5项主机测试代替。

### 显式固定分片补充验证

完整运行因夹具问题中止时，先保留原失败、修复并验证受影响的完整类；剩余未执行分片可用
`ANDROID_SERIAL=<设备序列号> ./tools/verify android-shards 1 2` 补齐。索引从0开始，
仅接受原三片中的一片或两片，不接受重复、方法过滤、类过滤或更改分片数量。
原 `android` / `all` 仍执行完整三片及覆盖校准，不能用此入口替换完整门禁。

补充入口重新构建、核对APK、从真机runner发现完整集合及全部三片分配，再执行明确选择的
分片；逐片执行身份必须等于其新发现集合。只启动所选用例需要的自有临时后端，保留原
180分钟/片、150秒/普通方法及已批准例外、串行锁、警告门禁和testbed/后端清理。
旧XML或覆盖文件不参与本次判定。成功仅生成 `partial.json`，记录未执行片与新覆盖输入；
不生成 `complete.json`、不执行完整覆盖校准、不宣称全量绿色。组合审查须保留各次源码、
原失败、修正范围及尚未验证项，不能自动将不同运行拼成一次全量通过。

### 整合候选首片失败与定向修正（2026-10-13）

冻结 `ac56be9` 的 `tools/verify all`：root73通过；后端3210/3210通过（972.65秒），
覆盖率95%，1条预算内开发JWT密钥告警，Ruff/格式/mypy255文件及OpenAPI检查通过。
精确head的GitHub CI与双架构容器检查全部通过；托管后端独立3210项通过（1982.61秒）。
本机没有运行Docker。Android构建/lint无新增问题，既有lint基线仍保留。

真机发现2946项；run `2dbfc722eeda40b69c1ba470f39dfb69` 的第一片948项为947通过、
1失败、0错误/跳过，connected1小时20分33秒、XML4803.326秒。唯一失败是
`WidgetConfigurationEntryTest.allThreeActualSelectorsUseSavedOledAndBothCardStylesWithoutChangingFacts`：
Activity关闭后Compose虚拟调度器残留生命周期取消回调，测试规则收尾在非主线程执行
`removeObserver`。不是产品代码异常或容量超时；后两片和最终覆盖校准未执行，不能称全量通过。
原XML及逐例日志保存在该run的`failed-results/`，XML SHA256为
`4336ae2f78352e6f5f058d09db7311a7cc7922f06bd69309aebcca203115f070`。

仅修测试清理：Activity关闭后在Main排空原effect scheduler，保留全部像素/业务断言和时限。
完整配置类6项在 `63a2a59ab0784b83a7468c91b3e568d9` 中6/6通过，root73通过（4.208秒），
构建/lint/告警、发现集合、新覆盖输入及testbed清理通过，connected1分40秒。
生产代码未变；该定向结果不抹除原首片失败，也不替代尚未执行的两片及最终覆盖核验。

### 整合前完整门禁容量（2026-10-13，已批准）

用户确认完整三片每片上限180分钟，定向批次仍45分钟；普通用例150秒、仅两个已批准
的300秒方法、产品/HTTP超时、全部断言和固定三片发现集合保持不变。已有逐项历史耗时
在三片内仅已知部分就约55/70/75分钟；未知项不计通过，此估算只用于容量规划。
Gradle和包装进程同步区分full/targeted，直接运行默认仍为2700秒，未知档位拒绝。
根工具验证两档实际调用及容量配对，不把容量修改算作行为验证；完整候选须取得新的
三片身份并集、覆盖校准、清理和精确CI证据。不应用延期的极端SQL容量stash。

同次确认允许现有GitHub托管Docker构建与恢复验证；本机继续禁止Docker，不发布镜像、
不部署、不安装正式APK、不默认启用v5。此授权只解除整合PR的工作流阻碍，不表示验证通过。
容量首轮root73为72通过/1失败：定向档位参数误放在覆盖报告调用，执行路径守卫发现缺失。
修正参数位置后root73全部通过（4.055秒）。真实Gradle任务只读检查full=10800秒、
targeted=2700秒、未指定=2700秒；unknown按预期失败，未执行instrumentation或构建APK。
这些是容量工具验证，不是完整Android行为结果；后续冻结源码执行一次完整门禁。

### 计时完成后的目标及指标跟进（2026-10-13，分支定向验证完成）

恢复分支基于 `ba137aa` 补齐 typed TIMER 原完成声明、目标确认实际编辑事务和指标
最终写事务的完成证明；自动提示让位于达标目标，归档/转宽松后仍允许原身份的显式指标
跟进。不改计时门槛、历史、schema、默认协议或布局。新增离线/真实ACK/冷重开/原轮次/
写后失效回滚用例，以及真实Service冷恢复自动完成→目标→指标→旧Intent拒绝；仅由
测试提供合法未完成起点，由实际Service生成stop，不伪造完成结果或缩短生产时间要求。

小门禁选择四个完整类：TimerCompletionFollowUp8、TimerServicePersistence12、
LegacyWidgetTimerClaim7、LinkedMetricCoordinator3，共30项。相邻消费者留到冻结候选
的完整门禁，不先重复大定向矩阵。首次 `bdc79450d8024b5a8959f835555b37a5` 的root73
通过（4.058秒）、构建/lint3分51秒完成，但编译告警预算拒绝一个恒真条件和一个新数据类
复制可见性告警，未执行行为测试。已移除冗余条件并显式标注复制可见性，未改预算；
修正后 `319ddaf68e6c4de6924a4b300bcd3f59` 的root73（4.025秒）、构建/lint（2分6秒）
及告警门禁通过；真机30项为27通过、3失败、0错误/跳过，connected8分36秒、
XML491.825秒。Service12、legacy7、coordinator3全部通过；新增真实服务目标→指标
旅程17.948秒。三个FollowUp失败均定位于新增完成校验误要求每条命令的内层设备字段：
既有普通非start为裸命令，轮次非start的设备在外层，并非缺少原设备权限或测试夹具错误。
修正只按已有格式核验原start、外层轮次及真实传输设备，保留完整控制链/ACK/终态证明；
不重写原请求或增加null通配。失败XML及逐例日志已独立保存到该run的`failed-results/`。
随后仅重验完整FollowUp8类。`c42810c772c84a1f9cae512ac3e30712` 为7通过、1失败，
XML64.296秒，构建/lint2分4秒及告警门禁通过。唯一失败来自新测试整体比较同步前后
快照：服务端计划ACK合法更新`updatedAt`，其余字段、进度和原完成声明一致。
仅修正测试为单独断言服务端准确毫秒时间，再完整比较其余字段；保留冷重开、损坏stop
回执拒绝及数据库零写入断言，生产代码未变。失败XML/逐例日志另存本run的
`failed-results/`。既有Service等相邻结果不拼作修正后的30项整批通过；
完整候选阶段门禁仍须另行执行。

最终 `5a9ef7dc63bd47f5a8fa2564107b272a` 的完整FollowUp8/8通过，0失败/错误/跳过；
root73通过（4.742秒）、构建/lint25秒、connected1分40秒，发现集合、APK/新覆盖输入
及testbed清理门禁通过。该结果覆盖最终完成证明的离线、挑战、实际ACK/队列清空/冷重开、
归档/继续及实际指标写后凭据失效回滚；前轮真实Service旅程保持独立范围，不拼作30项
最终整批通过。生产/测试冻结后仅更新文档；未运行完整候选、精确CI或人工验收。
XML SHA256 `752058c7739e9a7de281997371c846ae6fc20d34a15708ec6ad9222055347d36`；
APK SHA256 `14c018c50d704eed03cfd293f0b70b90d31bdcc94d6669f15412cf6b9c563b6f` /
`c5f948ae6079e56e063c7f1309dfc93352a44881777bd2ba9ae491380505ba53`。

### 旧小组件原身份与恢复联合（2026-10-13，进行中）

恢复分支基于 `c3c4bbc6`，补默认 v4 小组件原展示身份贯穿实际事实事务、目标确认、
指标录入、计时 Service、通知与共享放弃确认。拒绝旧数字 ID 回调；合法已登录离线、
同日计数追加及跨午夜计时控制保留。冷服务拒绝旧声明后不认领持久计时，已有合法
运行状态及独立系统恢复仍保留。未改变 schema、依赖、既有布局或默认协议。

- `acd75e2ae5b5476ea84eb36a815a2218`：root73通过；构建28秒失败于两个 public
  Kotlin API 暴露 internal 类型，已修正可见性，未执行行为测试。
- `ec94dec9248c45c4bec88b9e5e5d597c`：22完整类159项，157通过、2失败、0错误/跳过；
  root73通过（4.058秒），构建/lint3分59秒，connected19分钟、XML1111.401秒。
  新增原身份/计时声明、冷启动拒绝、通知与合法系统恢复及相邻回归均在本轮执行。
  失败一：真实恢复归档43.674秒、确认39.461秒、续行20.487秒，未超300秒总预算或
  单阶段60秒，但续行仍为 `WAITING / DESTINATION_BOUND`，没有到达最终放行和普通
  同步。仅定位至材料轮次非COMPLETE，尚无证据支持增加重试次数或判定产品根因。
  失败二：`WidgetFactEntryTest` 的过期指标 Activity 使用 Compose LaunchedEffect，
  fixture 的 StandardTestDispatcher 未被 coroutine-only 等待推进；系统启动记录证明
  前一个目标已因重新登录关闭。仅修 fixture 的 Main 调度推进和等待阶段说明，保留
  原5秒边界及全部断言。失败XML和逐例日志保存在本run的 `failed-results/`。

- `e6262a6b0ae6405fa9fbf467a0e878f5`：上述2完整类8项，7通过、1失败、0错误/跳过；
  WidgetFactEntry 的7项均通过。root73通过（5.683秒），构建/lint5分48秒，
  connected5分43秒、XML281.568秒。真实恢复归档47.848秒、确认43.473秒、
  续行23.610秒；两次材料结果均为RETRY，目录游标0/0且无下载任务，仍未最终放行。
  两端测试数据库的只读生产目录查询及v5设备门禁通过，数据库字节未变；这不能证明
  实际HTTP请求成功。失败XML与逐例日志保存在本run的 `failed-results/`。
- `a880330a250747548490166f9f778302`、`89f15f1bb110470b960749652f17d696`：
  分别仅执行真实恢复完整类1项，均因终态仍WAITING失败，非超时；root各73通过，
  构建/lint分别2分27秒、2分18秒。前轮只确认一般IO错误，后轮安全代码位置定位为
  `Http1ExchangeCodec.readResponseHeaders` 的 `IOException`，原因为 `EOFException`；
  确认42.783秒、续行22.919秒。未收到HTTP响应头，不是目录业务拒绝或下载容量问题。
  原真实TCP小夹具每次主动关闭连接，没有覆盖后端5秒空闲连接关闭与客户端复用的边界；
  待以恢复专用新连接策略和确定性keepalive回归验证。临时栈诊断已缩为固定EOF分类。

上述失败已完成目录HTTP边界定位；后续修复未增加续行次数或重复已通过的小组件类。
既有恢复授权内只记录枚举状态、任务数量、目录游标、固定错误分类及字面量白名单码，
不输出凭据、地址、对象身份或原始异常内容。不放宽HTTP/产品/测试期限，不跳过终态断言。
此定向结果不等于全量/精确CI/人工验收或main交付，不能拼接旧结果宣称整链通过。

恢复连接修复批次仅对 `AccountIconHttp` 的恢复会话使用零闲置私有连接池，
在响应释放时关闭连接；普通素材会话仍保留原连接池。原授权、固定路由、禁止隐式重试及
10/15/45秒连接/读取/整次HTTP上限均不变。新 `NextReplicaMaterialKeepAliveTest`
通过实际恢复lease及TCP keepalive覆盖连接取得后旧socket关闭、真实断连不重试、
最终网络边界撤销凭据；不修改共享默认close夹具。

精确源码 `2ecba77` 的 `78d29e89fb97442d893029dbbb43ec81` 已完成上述3完整类：
KeepAlive3、真实恢复1、AccountIconHttp28，共32/32通过，0失败/错误/跳过。
root73通过（4.002秒），构建/lint2分24秒，connected9分26秒、XML540.323秒。
完整真实恢复方法223.514秒。
真实恢复归档43.668秒、确认41.597秒、显式续行58.423秒、恢复后普通同步24.804秒；
目录实际到达2/2、下载任务完成、终态COMPLETED且恢复指针解除。独立后端审计确认
停止后备份、同签名密钥下旧JWT拒绝及错账户拒绝，源端没有新增指标，恢复端仅有一条
新指标并通过完整存储验证。测试包/自有后端及端口转发均由工具收尾。
仅完整真实恢复方法采用已批准300秒；确认及续行各60秒、其他方法150秒不变。
此结果不覆盖随后计时目标/指标跟进的未提交改动，不代表全量、精确CI或main交付。
XML SHA256 `c36abf6b29ce80a57f868f74b155e94945853ec2b5bc6a151e84f4f6092ab024`；
APK SHA256 `f5374c5796b05570fd02ac4cc2afd442956cae31ff8b34d43c37f40060cf1e48` /
`b3f0559f8bbf5fcd9b2b63833b09dfd191073077130d956c94d8be256249cd5d`。

### 真实恢复后端与正式 Android 入口联合（进行中）

2026-10-13，Issue #160 / D-022，基于恢复分支 `e708bbef` 的恢复检查点批次，不是 main 交付。
新增自有临时 FastAPI 源端/恢复端：实际停止后备份与恢复、旧 JWT 拒绝、同账户重新登录、
已 ACK 但备份缺失/改变/新增的差异、私有档案、显式确认、原生 SVG 新范围下载及普通同步。
仅使用隔离 testbed；恢复端和源端终态均须独立审计，不能以 Android 点击完成代替服务器证明。
同时修复旧凭据不可读时的本地恢复入口，以及小组件缓存帧的最终显示归属屏障。

保留当前失败与未验证状态：

- `530f83ad812e47839ced025a1ea6460f`、`0db2d9782b054abba99338ea0f4a5db4`、
  `c03d55c48d0a4e1c8b564fc3f052c130` 的真实联合未通过；分别定位为导航标签选择、
  实际资料页异步加载、设置页入口延迟出现的测试等待问题。逐项改为实际本地化可点击节点、
  LazyColumn 就绪及独立恢复入口状态等待，不修改业务布局或跳过入口。
- `feca0563a90947639f7bedaed89a2fbc` 在构建阶段发现 ViewModel.onCleared 的表达式
  返回类型错误；改为 Unit，未发生行为测试。
- `a04f580df583418e9f886b3aaa77dbe3`：root72、构建/lint通过（10分48秒），
  16完整类77项实际58通过/19失败/0错误/跳过，connected9分12秒、XML524.698秒。
  联合用例通过真实登录与恢复入口，但预览/归档组合阶段超过60秒诊断边界；随后18项
  在夹具准备/初始状态失败，原因是该用例失败清理保留了其图标库和 DataStore 恢复指针。
  不能把这18项算作通过。现已改为所有参与者关闭后恢复测试前偏好快照，并处置该
  testbed 独占文件；不是生产恢复、自动取消或清库能力。下一轮仍须复验受影响完整类。
- `3bd0a7985d0e4bde955b3306188cd4f7`：33完整类228项，222通过/6失败/0错误/跳过；
  root72、构建/lint通过（5分8秒），connected23分45秒、XML1395.160秒。
  真实恢复通过预览和持久归档，但完整用例在确认/续行阶段超过150秒；没有服务器终态
  成功回执。分段测量为预览3.056秒、归档及新确认材料58.999秒，后续确认/续行被总期限
  打断。重复完整审计内存在相同事务的认证/轮次读取，正在做受限只读复用；不放宽期限、
  不删逐行审计或哈希验证。其余五项分别是提醒夹具直接删除活动栅栏、故障代理包装异常
  的断言、小组件两个Compose生命周期清理线程问题、指标异步关闭后的立即断言；各项
  原断言仍须保留并复验完整受影响类，不将此前通过项拼接为修正后的全量绿灯。
- `aecbeed6c4aa4d29a8a2f83d0b350944`：11完整类72项，69通过/3失败/0错误/跳过；
  root72、构建/lint通过（3分18秒），connected14分10秒、XML825.473秒。上一轮五个
  提醒/弹窗/小组件夹具失败在各自完整类中均通过。两个新增失败已定位：对照用例在
  `unchanged`重开Room之前构造reader、服务器变化用例写错偏好键；已修正测试，尚待
  修正后完整类复验。实际生产边界没有放宽，普通读取路径未使用恢复只读作用域。
  真实Keystore对照测得独立读取36次解密/2037ms，共享事务8次/517ms（解密自身
  1417984619ns/356226128ns）；仅记录次数/耗时，不含凭据。真实联合归档从58999ms
  降至43345ms，证明优化有收益，但确认与续行的组合步骤在60004ms诊断边界中止。
  测试主体至此约141.6秒，未验证最终放行及后续普通同步；不能称恢复通过。
  已将确认与续行拆为两个独立用户动作的60秒诊断步骤，保留WAITING、COMPLETED、
  档案/素材/身份/指标ACK全部断言，并补固定UI动作及phase/notice的单调日志。总用例
  当时总用例上限仍150秒，未擅自应用请求中的300秒例外。
- `0f8135724e5b44fea7f6172727850976`：修正后Archive34、BusinessProof21、StageStore13、
  RecoveryReadScope5四个完整类73项全部通过，0失败/错误/跳过。root72通过（4.112秒），
  构建/lint38秒，connected20分36秒、XML1212.046秒，最长单项94.343秒；普通150秒
  及整批2700秒限制未变。上述两个新增夹具修复已完成完整类复验，真实Keystore等价、
  认证字段变化、作用域逃逸、取消、档案/SQL中断及冷续行边界通过；实际FastAPI完整
  恢复未在本轮重跑，不能与旧轮结果拼作联合成功。Destination/Completion与其他必要
  组合留到后续完整候选门禁，不在冻结源码上再单独重复长跑。发现/新EC/告警门禁及
  testbed卸载通过，无残留测试或后端进程。前一轮72项XML和联合日志保存在本run的
  `prior-results/`，与本轮`targeted-results/`严格区分。
  targeted.json SHA256 `59a02b1d43bbc6b552b7c49b5c3b73289ceaedef3b3a2b73f7bd1b04c1a5404c`；
  XML SHA256 `8e739a68af58151f8ddda4600bf4ed6d597dabc54993e46a9525dfbdbd33ec91`。
  APK SHA256 `737dd0be719c29a8eb2aea63537eb5a966aabc0f94e5b4644ecc26d41f6631dd` /
  `22b95a97f76e8d79a88835d8da55a5334ed91470826974e60223206a0930ec01`。

2026-10-13 用户随后批准：仅 `RealBackendReplicaRecoveryJointTest` 的完整真实恢复方法
显式使用300秒总预算，确认和续行分别保留60秒并记录阶段耗时；普通用例仍150秒，
整批2700秒、产品及HTTP超时、恢复证明和全部终态断言不变。使用JUnit方法注解，
不调整runner默认值、不拆方法或跳过正式入口；根工具回归锁定此例外及两个阶段边界。
批准容量不等于恢复通过，修改后的真实联合结果须独立记录。

本次后端完整执行：依赖冻结、Ruff/格式及mypy255文件通过；pytest3210项中3203通过、
7失败、1条预算内告警，1050.64秒，覆盖率95%。七项均为`test_python_lint.py`验证脚本
测试，嵌套root检查误争用正在运行的Android全局锁；已将锁单测隔离到其临时inode，
保留真实flock及生产全局锁不变。初次`tools/verify backend`同样在root阶段被该锁阻断，
后端命令随后单独执行；pytest失败导致OpenAPI尾项当时未执行。修正后定向补验与精确
候选CI另记，不能把本次完整运行称为通过。锁夹具修正后root72通过（4.054秒），完整
`test_python_lint.py`14项通过（35.00秒，1条预算内告警），OpenAPI漂移检查通过；未重跑
未受影响的3203项，不将两次结果拼作同一完整门禁。

只读诊断另确认重复 Keystore 解密：同一纯权限检查连续调用 localSyncAccess 与
syncAuthenticationSnapshot 会重复解密当前 access，且取出未使用的 refresh。
候选现以每次新鲜 DataStore 快照及完整范围核验消除重复，不缓存凭据，不省略 SQL/文件/
阶段证明，不提高150秒单项上限。后续同事务只读作用域进一步消除重复读取，实际收益
及剩余联合失败见上述回执；真实完整恢复与最终门禁仍未通过。
恢复后的数字 ID 重用已补小组件绑定及每习惯设备偏好的 UUID 归属，以及提醒冻结门禁，
等待组合行为验证。新增持久化失败后再绑定用例，确保 SharedPreferences 内存中的失败写入
不能被当作已保存配置；不收养无归属的旧 Long。指标弹窗的原账户/对象快照也须在写入前
核验，不能先写入新副本再报告旧弹窗失效。静态独立审查及 root72 已通过，不等同真机通过。
真实联合成功回执现已取得，见上方精确 `2ecba77` 的32项结果；最终完整门禁、精确CI和
人工验收尚未完成，不据局部结果合并整链。

### Android 显式恢复页面与账户隔离

2026-10-13，Issue #160 / D-022。恢复分支将Activity独立恢复ViewModel、根级页面、
next设置入口接入生产服务组合。冷启动只读控制；显式预览/归档/勾选确认/有界续行与
实际旧副本取消分别委托原仓库。全部差异、原表记录及精确素材缺口可查看，密码/同意
不持久化，账户失效同时撤销独立弹窗和旧回调；状态读取不展示其他账户的档案信息。

保留失败记录：`9f3b08be331d4491b6ff376fea09bb2b` 构建3分51秒后因测试显式导入
成员扩展assertDoesNotExist失败，未执行行为；修正为现有Compose测试导入方式。
`a28e97c926c843a3b2be2a81d81540fd` 编译完成，但lint在3分22秒拒绝两条新增计数字符串
的PluralsCandidate，没有行为测试或成功回执。文案改用数量标签，不加入baseline或禁用lint。

最终 `4f1acfb3a75c45518ea03c98dd5adb1e` 在授权MI6/API35及隔离testbed执行九完整类：
RecoveryViewModel13、RecoveryContent6、RecoveryRoot2、RecoveryUiIntegration1、
RecoveryHiltEntry1、PresentationGate6、MaterialPreflight8、RecoveryComposition5、
TokenManager15，共57项，0失败/错误/跳过。构建/lint2分9秒，connected6分51秒，
XML377.468秒，最长单项75.455秒；root62及发现/告警预算/新EC/测试包清理通过。

ViewModel/Content测试用模拟动作及有效形状的UI哨兵，只证明同意、双击、失效、迟到
发布、完整Unicode文本、逐表读取和独立弹窗回调边界，不构成SQL/档案证明。Root使用
实际Room/DataStore/显示控制与导航生命周期，但动作边界仍模拟。UiIntegration使用
正式Root→ViewModel→service→规范repository、Room/DataStore、私有档案及原生素材
工作流和自有TCP，验证显式归档到最终放行、档案/主题保留及不重放旧请求。HiltEntry
通过真实MainActivity/Hilt冷启动验证根ViewModel所有权及默认档位未打开恢复，不冒称
设置点击旅程、真实后端恢复或人工手机/平板验收。新增账户错配和旧密文不可读用例
分别使用真实持久控制/文件DataStore，不放宽HTTP权限或将无凭据代次当作认证。

targeted.json SHA256 `3439bad373390db120b9ebfbfcdc8ff86c72f8b56b90ff492a1375cdcb87b06f`；
XML SHA256 `2e3a9148892c96014057321606647771c06596a11249e76b2528d6f753cd5984`。
APK SHA256 `7299bf412c6f35bc0e4e128f21c9562e1ffc307a8380c2d33d29ab80b8725fc4` /
`154049fa11a68f1a106ce0c9bffb8a39ea840dd85b9be7bbd963be624ed6e2a2`。
报告仅保存在忽略的运行目录；验证结束后仅整理MainActivity缩进及说明注释，未再改行为。
本批未运行Android全量/覆盖率校准、实际FastAPI跨epoch联合、后端测试、人工/外网/NAS
或本机Docker，未操作正式数据/部署/正式APK/默认v5，未改业务/API/schema/依赖或既有业务页面布局。
下一批补实际后端备份恢复联合，再完成必要最终门禁、精确CI及完整依赖合并；尚非main交付。

### 恢复连接与生产服务组合（2026-10-13，Issue #160）

恢复分支新增可注入的显式操作组合入口，复用规范业务协调器、账户锁、图标运行时和
DataStore；尚未由正式界面调用。只读地址选择不写冻结偏好或全局网络选择，同账户
重新认证以完整持久快照CAS仅更新凭据。提交前冷续行只返回新的确认材料；提交后有界
向前完成，不自动重放旧工作或授权恢复。孤立日志阻止新预览/归档且不初始化素材库。

保留失败记录：`e5f1d2bcecb14cab9b53a5eb7281fe96` 因私有校验函数缺少suspend而
编译失败，没有行为执行。`d32b842a30d4493580bb0668cb87b15c` 完整133项中130通过、
3失败（XML566.679秒）。两项发现固定路由误用于普通请求的真实回归，已将标记限定于
显式恢复连接；另一项新增测试误用仅允许提交阶段的SQL命运API，改为核对完整旧副本、
实际栅栏和旧检查点。没有删除业务断言或放宽生产门禁；失败不能由后续绿灯抹除。

最终 `3509a51f4f69413dbd64b6724ff32c4b` 在授权MI6/API35、隔离testbed完成八个完整类：
RecoveryConnection15、RecoveryComposition4、NextSyncHttp44、RecoveryPreviewHttp13、
BaseUrlInterceptor2、AccountIconHttp28、TokenManager14、Presentation8，共128项，
0失败/错误/跳过；构建/lint3分15秒，connected8分29秒，XML485.906秒，最长单项71.294秒。
真实TCP/Room/私有档案验证规范组合、旧凭据缺失、错误账户/代次、认证迟到与取消、
加密失败原子回滚、绑定LAN/缺失默认网络、冷续行、显式离线取消及普通路由回归。

targeted.json SHA256 `cf698769df47a1ca217f7c33bfca2162863b0c1518859298717346cbfdd02bd6`；
XML SHA256 `6c89124334dd5f081e7e7915508a0c4f3da044eaf854f54a7ee953b86a2a82ed`。
APK SHA256 `1d38f89b0358e76c0d96a4393a7f85e276135ca6bd67e5e126222e9ab4bf40d2` /
`126510e1fa3410ebc953863dc180d62c076dcb147e79f9e08333c8df81ec94ee`。
发现、新EC、警告门禁及测试包清理通过；回执保存在忽略的dayforge-device运行目录。
定向范围不代替全量、正式Hilt页面、真实FastAPI恢复联合或人工验收。普通UI、后端、
schema及默认v5未改变；没有Docker、正式APK安装、部署或主分支交付。

### 恢复终态放行与完成日志一致性（2026-10-13，Issue #160）

恢复分支现实现有界业务/素材重验→RELEASING意图CAS→实际SQL收尾→收尾后完整
素材证明→COMPLETED正文/见证/指针CAS。阶段代次、最新投影、真实档案和当前完整
权限绑定不可借用上一阶段证明；完成后普通业务进度不被首次快照锁定。

新增完整 `NextReplicaCompletionTest` 六项，真实Room、磁盘DataStore、原生图标文件和
TCP目录/快照验证完成/新显示生命周期、重复与冷重开不重发、最终DS失败/取消、
同账户重新认证、SQL已收尾后的服务端变化和向前追赶、丢失指针/坏意图/合法格式的
终态正文损坏，以及收尾后实际SVG损坏不得清指针。共享夹具从Destination提取，
保留其全部20项业务断言；故障包装的HTTP与库使用同一真实TokenManager。

保留本批失败及中间证据：

- `3d7a4e9e61494f9096a6878a3268254d` 编译失败（2分48秒）：夹具protected成员暴露
  internal类型及DeviceThemeStore导入路径错误；没有行为测试通过。
- `12679c0c11b74055804d0c7872952cf3` 完整41项37通过4失败，XML474.174秒。
  三项故障夹具更换TokenManager后未重建同实例HTTP边界；另一项目录轮次后尚未完成
  实际原生下载。修正夹具实例接线及执行真实下载轮次，没有放宽生产校验或删除断言。
- `372e0cb6f4d743989707285ebead9794` 完整41项通过（XML632.179秒，connected10分57秒）；
  `1cd579988bdf4e2aa4ca4de7936cfbbe` 绑定补强后的完整终态6项通过（connected9分39秒）。
  两轮均在最终正文见证补强之前，不拼为最终源码结果。
- `b17ffc5d42704970bd077578b0ea81a2` 最终源码构建/lint通过（2分17秒），发现选择错误
  `ReplicaPresentationRepositoryTest`；实际类为 `ReplicaPresentationTest`。没有行为
  执行通过，不将发现事件计作测试。

最终源码在授权MI6/API35、隔离testbed执行：

| 批次 | 完整类及项数 | 结果 | 构建/lint与connected耗时 |
| --- | --- | --- | --- |
| `b4101d58fdf047c480bcfa9ef00da672` | Completion6、StageStore13、TokenManager14、Presentation8，共41 | 41通过，0失败/错误/跳过 | 9秒（同源编译产物）；10分53秒，XML630.324秒 |
| `1bb47ddfc12f4bdfb300f7c6cf270faf` | Destination，20 | 20通过，0失败/错误/跳过 | 8秒（同源编译产物）；22分10秒，XML1308.409秒 |
| `2087ed7785424d3aabd7ba35a051b728` | Archive，34 | 34通过，0失败/错误/跳过 | 8秒（同源编译产物）；16分55秒，XML993.056秒 |

该轮APK SHA256：
`4ace9ef79d01c33838b154d529c2ee7292c96ce5cc9bb0cd9417bf6dff7a7483` /
`1c3fee9d5e689752b9ba4893a3e0e900ec47e6e6b70515279443d7dc6e5bb103`。
targeted.json SHA256 `1516db80d18b42c4db72203ebe8e200ea6a38762844c0464ad825cdeb3a34079`，
XML SHA256 `d3ddd4316f11ce043ede97518a5c0f1639dde36fc623a1850f4a4ff6ef283d00`。
后两轮APK相同；targeted.json SHA256分别为
`d724c6f1b067dbbd66cb00d73ad4d57feea28c07eb07300b6ef21071bd60e5a2`、
`b5cb803fb156a4ce47f47867854edbde51c6a85e8125d7626d4ada84934d5372`，
XML SHA256分别为 `11a51566abcd6f7b0d05b5dc4b0cf82698b913124c270aff5d353f5565707233`、
`e1a73c2929a853bdf3b26f68e22a4d58e4d68940ba56223b1d469bb173a409db`。
根工具62项、发现/新EC/警告门禁与测试包清理通过；回执位于忽略的
`android/app/build/reports/dayforge-device/<run>/`，不提交产物。

这是相同最终源码/APK的六完整类95项定向组合，不称Android全量、实际FastAPI跨epoch
联合、正式入口或人工验收通过。没有改后端/API/schema/依赖/默认v5/已确认UI，
未运行Docker、部署或安装正式APK；阶段分支实现尚未进入main。

### 持久追赶、真实SQL命运与冷续行（2026-10-13，Issue #160）

恢复分支现实现意图CAS→完整35表SQL替换→新检查点/权限CAS发布；原确认目标、
旧档案及各代次意图保留。冷重开区分SQL未提交/已提交；前者重取当前快照再规划，
后者只完成DataStore发布。最新投影的素材核验仍不授权启用，正式入口/最终放行未完成。

首轮完整 `NextReplicaDestinationTest` 20项18通过2失败（run
`a85f10ab95b44e2cbe1242141d7cc932`，XML1233.577秒）；不存在targeted_complete回执。
两项均为新增故障注入夹具错误：自建trigger被严格schema校验先拒绝；普通检查点更新
不会触发图标身份变更回调。未放宽生产校验或测试期限。分别改为真实SQLiteFull
有界故障和实际DataStore变换后取消；此前失败保留，不据后续绿灯抹除。

最终源码不变期间，在授权MI6/API35、隔离testbed执行两个完整类批次：

| 批次 | 完整类/项数 | 结果 | 构建/lint与connected耗时 |
| --- | --- | --- | --- |
| `3ffe13aaf0d6479fba0ff33fca90f014` | Destination，20 | 20通过，0失败/错误/跳过 | 2分16秒；22分15秒（XML1311.861秒） |
| `b9f11a78042748c3a36e7244d3503713` | Archive34、StageStore13、TokenManager14、Presentation8，共69 | 69通过，0失败/错误/跳过 | 8秒，构建/lint复用同源产物；17分57秒（XML1055.096秒） |

覆盖实际新业务/指标UTC时间、无旧请求重发、全部表及DDL回滚、SQL提交返回丢失、
同账户重新认证、未提交意图刷新/审计保留、权限版本前进及倒退/漂移拒绝、真实
DataStore取消持久化、冷重开和持续冻结；相邻完整类覆盖原确认/COMMIT/取消/根屏障。
最长单项96.863秒，150秒单项/25分钟批次未扩容。没有重复未受影响全量或极端容量。

两轮APK SHA256相同：
`499b1a2cf5ff765bd76ffb654adef10109c3f1a6a6a2d312bba88b41ebef9fd5` /
`c027a5658928f9ff628ca912519534b1ce816fb1647b720f3e145e225bb07f45`。
targeted.json SHA256分别为
`0b2335dff7b8cf947048f8d7e2bb2c60b59a01711306708c739595a27904f906`、
`bba76bedc4c4101072a3ff58e68521b7a52158dbb3ab006539553cbe2daa6c6c`；
XML SHA256分别为
`bf931f7bdcc5a43c9a3514d6603f39b9dad940a2f20d44e7ef9f8f1cff3d0065`、
`b274aa4ae8fb5c68bafa813aafd46cd2d1deae789a01ed644a418e4b23739e9c`。
发现集、非空新EC、警告和测试包清理门禁通过；结束后独立核对无测试包/进程。
回执位于忽略的 `android/app/build/reports/dayforge-device/<run>/`，不提交产物。

这是5个完整类89项的定向/相邻组合，不是Android全量、覆盖率阈值校准、实际FastAPI
跨epoch联合或人工验收。后端/API/schema迁移未改，不重复其未受影响全量。本批未运行
Docker、安装正式APK、部署、接入正式恢复UI或启用默认v5；分支实现不是main交付。

### 新范围业务只读重验与原始控制类型（2026-10-13，Issue #160）

内部工作流通过实际SQL/档案/新范围DataStore工厂取得短期GET权限；普通旧范围预览仍
拒绝同epoch。鉴权拦截器和网络边界均校验固定路由/方法/设备/安装/范围/拥有者，禁用
刷新及继承HTTP缓存。新快照在隔离Room完整验证，变化仅成为后续持久追赶证据，不写
活动SQL或解除栅栏。正式DI/恢复入口、追赶和最终放行仍未完成；没有改变UI或默认v5。

首轮 `88b77e3cbdb14e66b707f26000d8d4f0` build/lint通过（2分54秒），但命令把
NextReplicaCandidateValidatorTest写成不存在的NextReplicaCandidateTest，实际发现
ClassNotFound，未执行行为；测试包已清理。静态复核后补只读权限的鉴权拦截器接线及
正确的plan title夹具，不把发现轮或静态修复称为行为通过。

`9f27c5abd78d436f8d4ab63c91e8f469` 在授权MI6/API35执行三个完整类34/34通过，
0failure/error/skipped：HTTP预览13、完整候选6、目的地15。build3分14秒，connected
17分20秒，XML1012.708秒；清单SHA256
`502c32c797d7a5c01a9ade95b46160b1507218e346a66a21fc83fec9b825576f`，XML
`9431d34b33c837a7a1a625e3e643b86c2e22e49455a45ee04341920daf2b2a32`。

随后在新读取工厂复用原始控制读取屏障，与完整SQL命运检查放在同一事务，补损坏REAL
控制值被Room转成Long的反例，未扩大到其他业务改动。最终仅重验完整目的地类：
`1686baeac2f04ce8ad81e9b1de8456cb/targeted.json`为targeted_complete，15/15通过，
0failure/error/skipped；build2分27秒，connected16分27秒，XML958.761秒。
新增四项覆盖真实COMMIT/档案/DS冷重开、服务端新内容及缓存不采用、不复活/跨协程/
写路由/刷新/重复参数拒绝、401及实际坏档案/控制类型拒绝。损坏数据仅在隔离测试包中
构造；断言先证明DAO转换掩盖异常，再要求入口在联网前失败。

最终清单SHA256 `f57784d1112f1f703b68dc571162659212873f1dc063f0078330656cbd871c83`，
XML `70a8d8708d499b222580e32ea8b350b005b0c8a8733b23d0f3dd84cada8fc0aa`；APK分别为
`a40a1a0f67bcf18e4ed6a6ae1d8d3524c116be0a2fc9c77902a7238a50e4d96b`、
`01fbdfb87eaebe78eb28d26ab0dc63b17a73defef6f38ffa0477ed5f44b0c2b7`。
两成功轮root62、lint/原告警预算、实际发现/APK/XML/新非空EC及清理门禁通过，独立adb
确认无testbed包/进程；拥有的构建/测试期间未编辑源码/文档。原HTTP13/候选6不受最后
控制补强影响，未重复，不拼称最终34项全绿。上一轮最慢原有素材/冷续行组合约60～86秒，
未触及150秒单项上限；25分钟批次不变，未扩容或重复极端容量测试。

没有后端/协议/迁移改动，未重复未受影响的后端全量。Socket peer不是真实FastAPI恢复，
未执行正式Hilt/页面旅程、手机/平板/桌面人工验收、真实恢复联合、外网/NAS/断电、Docker、
正式APK安装或默认v5启用；没有Android全量/覆盖率校准，实际追赶及最终放行尚无通过证据。

### 恢复确认前素材预检与严格响应解析（2026-10-13，Issue #160）

同一只读预览提供精确选包和当前直接引用的素材元数据；工作流在冻结前、确认及提交前
冷续行重新验证。缺包/版本/素材、用途不符、声明变体未就绪或业务投影变化均不 COMMIT。
这是分支实现，不是正式恢复入口或全部账户目录/原生文件就绪证明。没有修改 UI、迁移、
默认协议或计时规则。严格响应遍历补 MAP 分支，合法 IconPack.roles 不再被误拒绝，
仍拒绝未知字段、重复 JSON、标量强转、错误用途、范围和集合分区。

后端三个完整文件 test_recovery_material_preview/test_recovery_snapshot/test_openapi_docs
最终 113/113 通过（56.84秒，0failure/error/skipped），原 warning budget 1/1；Ruff、
format、全 mypy 253文件及两份生成 OpenAPI 检查通过。XML位于本机
`/tmp/dayforge-recovery-material-final-20261013.xml`，SHA256为
`7afce0b25e477e17385f3ec1d524f5adcb39607510af54fab62f16a036f46db9`。
首轮97通过/16失败：新增测试误把既有领域错误400期望为409，修正为实际400及稳定码，
没有改生产状态映射；随后113通过。warning插件首次console入口在收集前失败，改用
官方 python -m pytest 入口完成上述最终轮。没有运行后端全量或覆盖率校准（--no-cov）。

Android首轮构建 `14e04d0b4fab4bf7b2034027a060c7eb` 缺新增测试序列化扩展导入，
未执行行为。随后 `5b54089afad2497791e7db964a9473aa` 四完整类37项34通过/3失败，
均为目的地精确选包路径触发严格解析器缺 MAP 分支的实际缺陷；修复解析并补合法角色
和九种恶意响应，夹具返回原包完整元数据，不降低精确匹配断言。

最终在授权 MI6/API35 的两个批次使用相同 APK、期间没有源码修改：

- `5ce0709335de4808a1185a5434273641`：HTTP预览13、共享HTTP44、目的地11，
  68/68通过；build2分7秒，connected13分57秒，XML809.472秒。
- `993209de67104e88865a723071954bb6`：完整档案类34/34通过，包含新增冻结前缺包、
  确认后就绪丢失/冷续行/取消；build上次结果复用，connected16分49秒，XML987.881秒。

两轮均0failure/error/skipped，root62、lint/原告警预算、实际发现/APK/XML/新非空EC与
测试包清理门禁通过，独立 adb 确认无 testbed 包/进程。相同两份APK SHA256为
`0601c97b66acf5c4d1baab1976c92e50a5f7c59df26b098711868f5526df17e9`、
`a00f84a8d2293a3e5dc1a79cd9408b40ad58b82d4deb2d1e52a3fca0b9e86747`。
清单 SHA256 依次为 `f7f721b0fe5d2d39b3fab480a8022d2c14d16a64dfdf4e7d806a90376958d3e0`、
`a4b29a1df8eabdfc8ce5fe890989c779d819f1971c3f259ea4f498a64722e159`；XML依次为
`4a516d6e038be4816c1f606c8278f23357141417bb43940c835a82b64904d6f9`、
`64037e53bfd1e27487ccb076a3dcf659f87ae3fe14e6c899d548ca9f5845c30d`。
候选6项/预检规则8项在失败轮通过，此后相应源码未变，未重复执行，不拼成最终116项绿灯。

Socket素材夹具不是真实FastAPI；后端元数据ready也不是真实文件可用。未执行Android与
真实恢复服务器联合、正式Hilt入口/页面旅程、手机/平板/小组件人工验收、断电/NAS/外网、
Docker或正式APK安装；未启用默认v5。单项150秒、批次25分钟不变，未跑极端容量、
全量或覆盖率校准；拥有的构建/测试期间未编辑源码和文档。

### 独立小组件页面与计时入口屏障（2026-10-13，Issue #160）

候选独立小组件Activity在主题/业务内容外复用根显示屏障，冻结或损坏时仅结束Activity，
不调用业务撤销/完成回调。页面绑定最初的显示许可，撤销后永久关闭；即使Flow合并跳过
Pending，也不能借用新的Open许可复活旧意图/名称。正常游标更新不关闭页面，正常
主题、透明窗口、排版和业务内容保持原实现。计时权限捕获、策略读取及动作/切换确认
在读取业务数据前检查实际控制状态；无指针的冻结SQL不再准入旧式对话框。

首轮`5494cdee635d4f53a4dc24a31ad39fbc`：7完整类34项，33通过/1失败、0error/skipped；
build2分钟、connected2分29秒、XML121.009秒。新夹具通过v5生产者创建缺少typed plan的
旧式计时缓存，被NextStructureMapper正确拒绝，冻结断言尚未执行。改为直接准备测试
哨兵缓存，不改变生产校验，也不称该哨兵为可恢复的完整副本；同时补单调页面生命周期
和真实冻结/取消后跳过Pending的反例。失败XML保留在下一轮prior-results，不撤销历史失败。

最终仅重验变化的4个完整类：WidgetTimerActionTest 5、WidgetActivityThemeTest 3、
ReplicaWidgetEntryBarrierTest 4、ReplicaPresentationGateTest 6。授权MI6/API35运行
`af803617ab2a4ee7bedbb256b2687599/targeted.json`为targeted_complete，18/18通过，
0failure/error/skipped；build1分45秒、connected1分11秒、XML43.558秒。
原计时写入9/运行4/读取4在首轮通过且此后源码未改，不重复执行，也不拼称当前35项全绿。
两轮root62、lint/原告警预算、实际发现/APK/XML及测试包清理通过；成功轮有新非空覆盖
输入，独立adb确认无testbed包/进程。拥有的构建/测试结束后才修改文件。

成功清单SHA256为`a45541c70a36ee7a012829e8cba309c60c4c6a5e8c83860813787bb6b0a9c1b5`，
XML为`45e4bbd1efcef243d8ac0d7ec6705cb1f74a250a9ff8914d71b803db2e2678c3`。
新用例使用实际Room/DataStore、生产Compose屏障及许可生命周期；Hilt图仅编译，
不代表正式Widget Activity/launcher/旋转、真实FastAPI联合或手机/平板人工验收。
未重复后台134项、无关全量/覆盖校准或极端容量；150秒单项与25分钟批次不变。
本批仍仅在恢复分支，正式恢复入口、确认前素材预检与最终放行、真实后端联合和精确CI
尚未完成；不操作正式数据、部署、正式APK、默认v5或本机Docker，不计作main交付。

### 后台与小组件的实际副本门禁（2026-10-13，Issue #160）

普通同步、设备管理、素材Worker、午夜缓存刷新、小组件准备/最终发布、事实确认及
计时快照/逐秒发布核对实际Room控制行和DataStore日志；指针丢失不再开放冻结SQL或
孤儿日志。锁内调用复用已持有的账户锁，损坏状态进入待处理，不启动网络/素材运行时
或请求缓存写入重试；取消仍传播。合法提交前取消后只能取得新发布许可。

授权MI6/API35运行`465c6b856bd2498eb500c7e47ac4b83e/targeted.json`：19个完整类
134/134通过，0failure/error/skipped；build2分44秒、connected13分4秒、XML758.672秒。
root62、lint/原告警预算、实际发现/APK/XML/新非空覆盖输入及测试包清理门禁通过；
独立adb确认无testbed包或进程。该批无构建或行为失败，拥有的构建/测试结束前未编辑文件。

新增11项覆盖真实Room/DataStore、TCP零请求、冷重开、取消、锁内嵌套读取、计时逐秒与
跟随发布、缓存不改写及不重试。素材Worker使用生产入口辅助函数和真实主库/偏好，
素材服务边界用替身验证未初始化；不代表正式Hilt Worker或真实素材HTTP联合。
完整类还包括业务同步、阶段、显示门禁、计时/事实/配置/汇总/闹钟/重启入口及既有Worker。
档案和目标恢复类仅适配发布器构造参数并编译，未重复运行其未改变的完整行为矩阵。

清单SHA256为`8f8b6270b7abd10c0bfd2c58268ab7f85a0da1cd06cfe9d5a74612e562353628`，
XML为`3adc7905447248b6bf6edf6134076793117b93bbef5c6bb0468ec50644367113`。
150秒单项与25分钟批次不变，未重复无关全量/极端容量；定向通过不替代全局覆盖校准。
独立小组件Activity显示屏障、确认前素材缺口预检、正式恢复入口/最终放行、真实FastAPI
恢复联合、完整候选精确CI及人工验收仍待完成。阶段/SQL仍冻结，不改业务/UI/默认v5；
无正式数据、部署、正式APK或本机Docker操作，仅保存在恢复分支，不计作main交付。

### App副本读取屏障与导航生命周期（2026-10-13，Issue #160）

候选MainActivity在主题/设置/业务/提醒入口外接入实际DataStore与SQL核验，冻结或损坏时
只显示本地核对状态，不进入普通业务。指针持久化前撤销旧绘制许可；业务ViewModel归属
认证导航图，旧导航存储在冻结/退出账户/普通移除时清理，正常游标更新不重置详情页。
本批不追加Room迁移、不改变业务规则或正常手机/平板布局，也不解除恢复阶段与SQL栅栏。

首轮`24bd35928be64a179c97c4d40f420fbe`：root62、构建3分40秒和lint通过；
发现门禁拒绝新增UI测试夹具的可空Unit清理方法（JUnit要求void），未执行行为测试。
修正夹具，并补普通导航移除的生命周期用例后，最终运行
`4f37ce04b3e841d2b8e8741c19f0beb1/targeted.json`为targeted_complete：授权MI6/API35
六个完整类52/52通过、0failure/error/skipped；认证8、TokenManager14、阶段13、
读取屏障8、提醒3、Compose导航屏障6。build1分48秒，connected2分12秒，XML108.403秒。
root62、lint/原告警预算、APK/实际发现/XML/新非空覆盖输入及测试包清理门禁通过，
独立adb确认无testbed包或进程；没有在拥有的构建/测试期间编辑源码或文档。

新用例使用真实Room/DataStore及实际Compose/NavHost，覆盖冻结前SQL空隙、指针丢失、
孤儿/损坏阶段、SQLite原始类型、取消与实际持久化失败、旧许可不可复活、认证图VM清理
及正常游标更新。旋转保留存储只验证注册表复用，未执行正式Activity旋转/Hilt页面旅程；
不能把上述导航夹具当作正式手机/平板验收或真实FastAPI恢复联合。

成功清单SHA256为`cc994747e31d64dd986c5574a603366eb26673096c7c008692d4e50e5a37572f`，
XML为`dbc3f78bb5fc7606442c075855e0907f0649f318b35fec7a96531286d8f2ddfa`。
150秒单项与25分钟批次不变，未重复未改动素材/档案完整类、全量或极端容量。
后台/小组件SQL孤儿读取防线、确认前素材缺口预检、正式恢复入口/最终放行、真实后端联合、
完整候选精确CI及人工验收仍待完成；不操作正式数据、部署、正式APK、默认v5或本机Docker。
本批仅在恢复分支，不计作已合并交付。

### 归档选包与完整新范围素材核验（2026-10-13，Issue #160）

实际恢复工作流已接入完整档案回读的原选择、精确UUID/revision及完整元数据匹配、
新范围选包事务和完整素材后验。未选择与显式不选包分别保留，冷重试不递增选择；
普通选包/发布仍阻断。新目录轮次成功后核验全部实际库/schema/回执/文件及新投影和
保留权威引用，缺包、必需asset缺失或坏文件保持冻结，不自动换包或采用旧字节。
返回证据的activationAuthorized仍为false，不解除阶段指针或SQL栅栏。

最终同一可执行源码、相同两份APK，在授权MI6/API35分两轮验证六个完整类：

- `ae2f394eb5e74d0190a888bd9ef4ab24`：109/109通过，0failure/error/skipped。
  实际目标/素材恢复11、普通选包23、安装25、元数据26、目录24；build3分2秒，
  connected14分16秒，XML828.565秒，最长81.735秒。
- `f7103b9515ad4436b7048e691fe7e8ce`：完整档案类32/32通过，0failure/error/skipped。
  build9秒，connected15分25秒，XML903.154秒，最长108.500秒。

两轮targeted.json均为targeted_complete。前一轮已完成并清理后才启动后一轮，期间
没有修改源码或文档；两份清单的APK摘要逐项相同。每轮root62、lint/原告警预算、APK/
实际发现/XML/新非空覆盖输入及测试包清理门禁通过，独立adb确认无testbed包或进程。
本批无编译、门禁或行为失败；构建中既有SDK XML版本提示仍在，未升级工具链。

新增真实Room/档案/DataStore/TCP用例覆盖显式不选包及空目录、缺少精确版本不回退、
选包SQL故障和冷续行、必需固定asset缺失及后续认证下载。扩展既有实际用例覆盖
完整选择后的重复核验/坏文件、默认未选包与未解析role、存储实例不一致在HTTP前拒绝，
以及意图读取对整档损坏、截断、尾部追加和合法短读的处理。原业务SQL、阶段DataStore、
旧档案和设备主题不被素材核验重置；临时恢复授权不成为普通写入/图片发布权限。

成功清单SHA256依次为`f2728d296898df82b5ad7bfb7b7ed99cdd682035bcaabce92bc7808c1edba074`、
`6cb7ba8f19bbd43bf0e754ba91fd1fb03df7b28d81d964e2add96f0f857751a2`；XML SHA256依次为
`a1125c8b59e116fb55cde1c18105b51d5ae9ae43d94eacbae7016912b1d620cc`、
`02ab7f91b5811ea46e0531d8234b55c60d8d8a1ebdc220637691ac63aecb18d7`。

未重复未改的认证/HTTP/传输完整类、全量或极端容量；150秒单项和25分钟批次不变。
本批仍只在恢复分支：正式消费者屏障/确认前素材缺口预检/入口/最终放行、真实FastAPI
恢复联合、完整候选精确CI及人工验收未完成。未运行全局覆盖校准、外网/NAS/本机Docker，
未操作正式数据、部署、正式APK或默认v5；这两轮定向结果不替代上述门槛。

### 冻结副本的新范围素材恢复（2026-10-12，Issue #160 / D-022）

内部恢复工作流通过实际目标SQL、私有档案与新范围DataStore证明取得本轮专用授权，
复用原素材运行时、目录检查点、download队列和原生安装；普通运输、声明/上传、
选包与发布仍被阻断。轮次完成不解除阶段指针或SQL栅栏，不表示正式消费者屏障、
精确选包意图恢复、生产入口或默认v5已完成。

完整NextReplicaDestinationTest追加三项实际Room/档案/DataStore/TCP用例：旧ready及
同hash字节不得被新范围采用，实际认证目录和内容下载后验证全部包字节；401/503及
真实sending日志冷续行保留原operationId；越权方法/路径、重复参数、旧epoch、刷新、
非规范游标、重新登录和退出本轮后的授权拒绝。坏请求在实际OkHttp拦截器边界拒绝，
不送达对端；新范围下载不修改业务SQL、阶段DataStore、旧档案或自动选包。

首轮运行`035c32473bb94e209954a9c4b50aad36`：root62及编译/lint完成，build3分11秒；
原告警门禁拒绝夹具重复创建Json的一条新增告警，未执行Android行为测试。复用夹具
解析器后，授权MI6/API35七个完整类118/118通过、0failure/error/skipped：认证8、恢复
HTTP9、目录24、素材HTTP28、元数据26、传输15、实际目标/素材恢复8。最终运行
`c6b072a46f8b4ae79f6e23f16f3e20f1/targeted.json`为targeted_complete；build23秒、
connected14分3秒、XML821.760秒，新增三项分别70.931/67.628/63.245秒。
root62、lint/原告警预算、APK/实际发现/XML/新非空EC及测试包清理通过；独立adb确认
无testbed包/进程，拥有的构建和测试结束后才编辑文档。成功清单SHA256
`87af56425882056093960bcd8d7033a5e37d2b8e0d94d1a056d6aad910ece721`，XML SHA256
`e26a715c56490cd94efd9abb52ed68d01bca7ee6e72601c9c8084f545d09883a`。

150秒单项、25分钟批次、限额/断言/告警预算不变；未重复未受影响全量或极端容量。
未执行完整Android/覆盖校准、真实FastAPI恢复联合、精确提交CI或正式人工/外网/NAS
验收，不操作正式数据/部署/正式APK/默认v5或本机Docker。定向结果不替代这些门槛。

### 提交后账户范围原子发布（2026-10-12，Issue #160 / D-022）

内部恢复链追加SQL_COMMITTED→DESTINATION_BOUND。发布前重验实际完整目标SQL、
旧私有档案和同账户授权；一次DataStore CAS共同发布新epoch、游标/bootstrap、设备
权限与阶段。普通门禁和SQL栅栏保持冻结，原凭据、设备主题、旧范围素材与选包记录
保留；旧ready/像素不成为新范围证明。实际调用取消后的持久结果可冷续行，不回退
已提交副本，不重发旧请求，不宣称生产入口或默认v5已启用。

新增完整NextReplicaDestinationTest五项使用真实Room/DataStore、私有档案、素材文件、
TCP与冷重开：完整原子发布及重复续行、同账户重新登录、实际持久化transform后取消、
坏档案/同游标SQL损坏拒绝、游标/bootstrap/主编辑标志/权限修订/安装身份/指针损坏拒绝。
原始DataStore Flow只观察完整旧或新元数据；旧图标上下文失效，新范围无自动复制的资产/ready/
选包，主题及旧文件不被删除。

首轮三个完整类32项：28通过、4失败，0error/skipped，XML156.116秒；build3分18秒、
connected3分钟，运行`5e7410e91c6146e3a99d3c4d12c603a9`。四项为新夹具未打开图标库，
被正常恢复校验拒绝；修正实际Room5初始化，不放宽生产校验。第二轮仅新完整类5项，
4通过、1失败，XML286.477秒，build22秒、connected5分13秒，运行
`3081c20a8eb34b88a144b3e5a6edf44d`。取消夹具将观察对象仅交给弱引用注册表，归档
期间可被GC回收，未触发取消；改为每例稳定强引用，仍在实际持久化回调触发取消。

最终授权MI6/API35新完整类5/5通过，0failure/error/skipped，
`b4c012b566c14c4aa2436874fb73b55f/targeted.json`为targeted_complete；build23秒、
connected5分12秒，XML289.077秒，最长69.503秒。前两轮失败XML分别保存在第二轮/
最终轮的prior-results；首轮后生产源码未改变。Token14/阶段13在首轮通过，正文未改，
不重复或拼称最终32项全绿。
root62、编译/lint/原告警预算、发现/XML/APK/新覆盖输入与隔离testbed清理门禁通过。
150秒/25分钟上限、容量、业务断言和预算不变；每轮构建及测试结束后才修改源码/文档。

本批仍仅在恢复分支，尚无完整候选精确CI/主分支交付。新范围素材及正式消费者屏障/
恢复入口、真实FastAPI跨epoch联合仍待完成。未执行全量/全局覆盖校准、极端容量、
新后端、人工/外网/NAS/本机Docker；未操作正式数据、正式APK、部署或默认v5。

### 受控副本提交与提交后状态恢复（2026-10-12，Issue #160 / D-022）

内部恢复链已实现显式确认重验、持久COMMITTING、实际35表事务替换和SQL_COMMITTED。
专用事务移除并恢复精确105个业务栅栏触发器，完整目标内容/schema/新检查点及外键共同
核验；不新增持久放行模式或修改Room18/schema。SQL失败保留旧数据与DDL；提交成功但
日志未送达时，只在实际目标及旧档案完整、同账户授权有效后向前续行。普通写入和已
接入发布门禁仍保持冻结，正式读取消费者屏障尚未接入；该阶段DataStore副本及主题/
选包意图不变，不宣称已完成活动切换。

新增六项使用真实Room/DataStore、TCP、文件和冷重开：完整显式提交与重复拒绝、提交后
日志丢失及同账户重新登录、真实主写连接SQLITE_FULL和原数据/触发器回滚、取消关闭后
日志丢失的精确续行、陈旧预览/坏档案拒绝、同游标/行数下schema或行损坏拒绝，以及
计数/完整计时/一次性事项历史/指标记录/关联的非空快照联合提交。阶段类另验证调用方
外层SQL事务回滚不能留下假的FROZEN。候选类验证运输重排和事项历史重复生成的摘要
一致；只将私有候选的缓存接收时间绑定服务器更新时间，不改任何业务记录时间。

首轮七完整类92项：89通过、3失败，0error/skipped，XML1139.528秒；build3分40秒、
connected19分23秒，运行`357ff20853a747c6a3cc5196a7f9698e`。两项为候选缓存接收时间
导致目标摘要不稳定；一项为损坏夹具修改指标名称后触发正常outbox，被冻结栅栏正确拒绝。
按实际类型及触发器职责修正，并将容量故障绑定真实主写连接。补验构建
`62324215494146a6a38f3b6752a36161`在真机行为执行前主动中止，修正新夹具Int/Long
断言类型；中止不计通过，确认拥有进程已退出且未安装testbed后才继续修改。

最终授权MI6/API35三个完整类48/48通过：档案/提交32、候选6、差异10；
`9ebb0ebe3dce444f8d5338c7e4c63033/targeted.json`为targeted_complete，build1分57秒、
connected17分57秒，XML1051.922秒，0failure/error/skipped。首轮XML保存在最终运行的
prior-results；Token14、schema8、阶段13、SQL栅栏10的45项正文未改，不重复或拼成
最终93项/全量绿色。root62、编译/lint/原告警预算、发现/XML/APK/新覆盖输入及隔离
testbed清理门禁通过；最长104.718秒，真实存储不足/取消中断61.260秒，150秒/25分钟
上限、限额、断言和基线不变。测试及构建期间不编辑源码或文档。

本批仍仅在恢复分支。新范围素材与受控身份发布、正式消费者屏障/恢复入口、真实
FastAPI跨epoch联合及完整候选精确CI仍未完成。未执行全量/全局覆盖校准、极端容量、
新后端、人工/外网/NAS/本机Docker；未操作正式数据、正式APK、部署或默认v5。

### 完整提交前归档工作流与确认重验（2026-10-12，Issue #160 / D-022）

实际共享同步协调器串联新epoch只读HTTP/隔离验证、完整原输入、FREEZING/SQL栅栏/
FROZEN、全素材租约排空及原内容后验、私有档案刷盘/独立回读、完整持久回执与
ARCHIVE_VERIFIED；确认前证据仍不授权活动切换。候选内容规范摘要不比较响应生成
时间或运输顺序，但绑定完整业务/设备证明/游标。完整源比较只排除精确匹配且类型正确
的控制行，归档原文不变；旧提交前日志缺少新增可选字段仍可精确取消。

新增六项真实联合用例覆盖完整素材/主题档案及持久回执、三个实际冻结断点的Room与
DataStore冷重开续行、刷盘失败和无引用档案保留/独立新候选、陈旧源/缺少素材/游标或
设备权限改变、同长度档案损坏、同账户重新登录后不能继续旧确认但可取消。旧完整档案
20项全部保留；正常活动副本/游标/原请求和凭据不被归档或证据读取修改。

首次构建在新夹具传入null指标备注时类型检查失败，未执行Android行为测试；日志为
`453f350834e448c1bb71d8068ffbf523/build.log`。按实际非空接口修正备注为合法空字符串后，
授权MI6/API35的六个完整类共88/88通过：TokenManager14、BusinessSync19、档案26、
候选6、差异10、阶段13。`433b40be895e43e1aeb77265fdf0eb3c/targeted.json`为
targeted_complete，build1分22秒、connected16分17秒，XML949.257秒，
0failure/error/skipped；root62、编译/lint/原告警预算、发现/XML/APK/新覆盖输入和
隔离testbed清理门禁通过。其他上一批HTTP/认证/主题等未受影响类不重复或拼接为全量绿。
完整来源校验/实际文件I/O的联合用例耗时保留为性能风险，不扩容或删断言来追求绿灯。

本批仍仅在恢复分支，不是生产入口或主分支交付。实际用户确认、受控COMMIT/提交后
向前恢复、正式App消费者屏障/入口和真实FastAPI跨epoch恢复联合仍须完成；精确提交CI
随完整候选核验。未执行全量/全局覆盖校准、极端容量、新后端、人工/外网/NAS/本机
Docker；未操作正式数据、正式APK、部署或默认v5，未改UI/业务/schema/依赖或放宽
150秒用例、25分钟批次、业务集合/档案内容限额、断言及告警预算。源码和文档均在本轮构建/测试结束后才继续编辑。

### 提交前阶段日志与共享门禁（2026-10-12，Issue #160 / D-022）

NextReplicaStageStoreTest使用实际Room/DataStore及冷重开，覆盖完整绑定与指针CAS、
真实SQL匹配、跨存储中断、精确取消和重试、并发开始、陈旧身份/认证/安装、坏指针/
缺失或损坏正文、阶段计数和保留日志容量拒绝。实际持久化transform后取消调用者，
仍等待真实日志落盘再返回取消，不把内存状态当作持久结果；完整业务源和凭据不变。
新档案用例串联FREEZING→SQL冻结→FROZEN与完整素材/主题输入和私有档案独立冷回读。
冻结不绕过来源校验或授权切换；旧业务声明及widget发布在冻结后取消的ABA下失效。
相邻完整类覆盖同步/认证/素材/偏好和主题门禁、只读预览、响应到达前冻结及纯读取。

首轮17完整类319项，313通过、6失败，0error/skipped，XML1266.820秒；build3分36秒、
connected21分35秒。全部失败为AuthenticationSessionTest旧严格mock未配置新增
replicaSwitchPending方法；没有删除断言或放宽生产校验。实际阶段10项及完整档案20项
在首轮通过。原运行为`8bb22295d49748c79b75a218313a8798`，XML保存在最终运行的
`prior-results`。修正mock并补实际持久化取消、非法阶段计数/日志容量及冻结主题冷启动后，
仅重验三个受影响完整类：认证8、阶段12、设备主题11，共31/31通过，0failure/error/skipped。
`300d930290314d4f9086ed2891a3bd2b/targeted.json`为targeted_complete，build2分15秒，
最终XML84.494秒。首轮其他15类303项已通过，其正文未改，不重跑或拼成最终全量绿色。
root62、编译/lint/原告警预算、精确发现/XML/APK/新覆盖输入与隔离testbed清理门禁通过。

本批仅在恢复分支，未进入主分支或接入生产阶段开始。完整排空/输入重验与档案阶段绑定、
ARCHIVE_VERIFIED、正式确认/COMMIT/向前恢复、正式消费者及真实FastAPI恢复联合仍待完成。
未执行全量/全局覆盖校准、极端容量、新后端、人工/外网/NAS/本机Docker；未操作正式
数据、正式APK、部署或默认v5，未改UI、业务规则、schema或依赖。每轮构建/测试期间
没有修改源代码或文档，最终修正仅扩大必要定向范围，不重复未受影响矩阵。

### 持久 SQL 写栅栏与完整升级链（2026-10-12，Issue #160 / D-022）

Room17→18新增空控制表及导出schema，保留全部旧业务、原请求/回执和审计字节，
不自动启动恢复。NextReplicaWriteFenceTest使用实际生产Room/SQLite及冷重开，
覆盖35张被保护表的INSERT/UPDATE/DELETE、IGNORE/REPLACE、outbox已抑制情形、
两个清库入口、控制行删除/换绑定、精确取消/重试、旧ID不重激活、外层事务失败及
取消回滚、未知模式和额外控制行。全部触发器有实际安装清单核对，不用空表UPDATE
冒充写入阻断。独立17→18迁移5项核验旧全部表/DDL/原字节、占用表、伪造身份、
最终验证失败回滚/重试及正常账户清理；新控制表没有进入正式恢复入口。

首轮使用授权MI6/API35执行25个完整类157项，156通过、1失败，0error/skipped，
XML877.023秒；build3分20秒、connected15分1秒。范围为全部业务库升级链/基线、
跨epoch档案/候选/诊断/schema、SQL栅栏及相邻协议保护，非全量门禁。日志为
`278e5808a0814fe4b7aa3c2585b3fa72`。唯一失败是约束篡改夹具重建表时未保留新增
触发器，冷打开补建触发器导致原文件字节不变断言失败；约束拒绝断言本身已执行。
修正夹具只更改目标约束，保留原触发器及原拒绝/字节断言，没有放宽生产校验。

最终只重验受影响完整NextReplicaSchemaValidatorTest，8/8通过、0failure/error/skipped；
`05eaaa7b46dd4f17abcb08b63700c641/targeted.json`为targeted_complete，build1分28秒、
connected1分40秒、XML77.610秒。首轮XML保存在该次`prior-results`。其余24类149项
首轮全部通过，测试正文和生产逻辑未再改变，不重复或拼称最终157项全绿。
其中新增迁移5项、SQL栅栏10项、完整档案19项均在首轮通过。root62、编译/lint/
原告警预算、精确发现/XML/APK/新覆盖输入及隔离testbed清理门禁通过。

该批结束时仍仅在恢复分支，不是主分支交付或恢复完成。持久阶段日志、全部写入/发布门禁、
归档阶段绑定、正式确认/COMMIT/向前恢复、入口及真实FastAPI恢复联合继续作为
必要门槛；精确提交CI随完整候选核验。未执行全量/全局覆盖校准、极端容量、新后端、
人工/外网/NAS/本机Docker；未动正式数据、正式APK、部署或默认v5，未改UI/业务
规则/依赖或放宽时限、断言及告警预算。源码在每轮构建/测试结束后才继续修改。

### 完整旧输入与私有候选档案（2026-10-12，Issue #160 / D-022）

NextReplicaArchiveTest 串联实际Room/DataStore、完整旧业务/原请求/配置证明、图标库/
全部文件和设备主题，核验原账户及规范存储实例。覆盖原权威和已更改请求中的素材
依赖、缺少自有资产、用途错配、未完成配置/传输及临时字节、不初始化外观、完整源库
文件/偏好/网络调用数不变、陈旧原内容/授权、句柄跨协程/回调失效和实际写入取消。
真实TCP事项ACK进入整个业务证明及私有档案；实际bootstrap的旧计数缺少原规则时
仍列为审查项，不采用当前目标。候选不记录阶段、不发布新范围或授权切换。

私有文件验证包含完整帧/每项/整档摘要及EOF、独立存储实例冷回读、拒绝覆盖、同长度
正文及帧损坏、截断/尾随字节、非法档案身份、其他账户/链接/目录、写入非法进度、
读取/文件及目录刷盘失败，以及实际合法短读写。部分/无引用候选不自动删除或采用。

首次构建因新配置夹具传入仓库而非实际控制器编译失败，未执行行为测试；日志为
`d0415239637b4224888bf10dff203fb6/build.log`。修正接线并隔离异步widget边界后，
五完整类79项中78通过、1失败，XML425.248秒；失败为新事项用例在冷重开后的末尾
断言继续使用旧DAO owner，完整ACK/输入/档案部分已执行。原日志为
`0e581bc95b8848f7a96bcdbecff10693`，XML已保存在最终运行的`prior-results`。
修正生命周期并合批补上述文件边界后，仅重验新增完整类19/19通过，
`c1892d77d87b470098151ce89fee96a6/targeted.json` 为 targeted_complete。
build31秒、connected4分33秒、XML246.460秒，0failure/error/skipped；root62、编译/
lint/告警预算、发现/XML/APK、新覆盖输入和隔离testbed清理通过。
相邻业务20、图标库15、设备主题14及图标文件12共61项首轮全通过，正文未变不重验；
不把不同源码结果拼成最终80项或全量绿色。

完整输入及持久候选仍仅在恢复分支，尚未进入主分支或完成恢复。持久阶段绑定、所有
写入/发布栅栏、正式确认/COMMIT及向前恢复、正式入口和真实FastAPI恢复联合继续
作为必要门槛；精确提交CI随完整候选核验。未执行全量/全局覆盖校准、极端容量、新
后端、人工/外网/NAS/本机Docker；未动正式数据、正式APK、部署或默认v5，未改正常
业务/传输/主题/UI/schema/依赖，未放宽时限、断言或告警预算。

### 图标库原结构及保留确认只读核验（2026-10-12，Issue #160 / D-022）

新增 AccountIconRecoveryDatabaseTest，复用严格 schema/type 校验，核对原范围八张表、
全部传输确认和目录日志；真实 TCP 处理器完成全部四种传输后，与实际图标文件读取联合。
覆盖空集合、显式无选包、原 pending/sending/blocked 状态、原设备确认、账户/服务器/
epoch 隔离、未引用记录、冷重开、只读权限、不可变结果与原库/偏好/网络调用数不变。
损坏确认/readyMask/设备、原整数越界/BLOB 类型、Room身份及额外行、版本/约束/索引
方向/未知触发器和视图、实际孤立外键、原 JSON 空白及同数量元数据变化均拒绝，不修复。
真实冻结 v1→5 迁移后的当前库可读取；核验本身拒绝未打开或关闭的 provider，不隐式
创建/重开/迁移源库。下载完成仅保留原本地验证回执，不产生服务端 ACK 或切换授权。

首轮五完整类73项，72通过1失败；构建/lint通过，XML127.475秒。失败发生在新迁移夹具
删除尚未由延迟 Room 创建的测试库，迁移和新读取尚未执行。XML保存在
`65ec686e4676496782eeb968b8bf31af/prior-results`，原运行日志为
`490bc3a9c7854e7c8bfc007d8e0d958e`。实际初始化测试库后，新完整类14/14通过，
`65ec686e4676496782eeb968b8bf31af/targeted.json` 为 targeted_complete，XML43.427秒。
收尾补关闭源库门禁及第15项，最终只重验新增完整类15/15，
`ddeb8f2a80a44dfa8d4a07a50febd2a0/targeted.json` 为 targeted_complete；build1分40秒、
connected1分11秒、XML44.216秒，0failure/error/skipped。root62、编译/lint/告警预算、发现/XML/APK/
新覆盖输入和隔离 testbed 清理通过。相邻 schema8、传输15、目录24、图标文件12共59项
首轮全部通过后未改正文，不重复重验；不把不同源码结果拼成最终74项或全量绿色。

这是当前恢复分支的原图标库输入，不是完整素材/恢复或主分支交付。仍须绑定原业务、
全部图标文件与设备主题，完成持久私有档案及回读、阶段/所有写入发布栅栏、正式确认和
真实恢复联合；精确提交CI随完整候选核验。未执行全量/全局覆盖校准、极端容量、新后端、
人工/外网/NAS/本机Docker；未动正式数据、正式APK、部署或默认v5，未改正常传输/主题/
业务/UI/schema/依赖，未放宽时限、断言或告警预算。

### 设备主题只读归档输入（2026-10-12，Issue #160 / D-022）

DeviceThemeRecoveryReaderTest 完整14项，与原 ThemeFileRepositoryTest17、
DeviceThemeStoreTest12、ThemeCatalogRepositoryTest21 合批，64/64通过；
`127b723a632e4d78886e0ae5ad5efe92/targeted.json` 为 targeted_complete。
build3分1秒、connected2分4秒，XML97.194秒、0failure/error/skipped；root62、
编译/lint/告警预算、发现/XML/APK/新覆盖
输入及 testbed 清理通过。前批图标81项的源码未变，不重跑或拼接成145项全量绿色。

覆盖全部已装和未选版本、原 BOM/空白字节、明暗/卡片样式及原偏好保留、未初始化和
无目录的独立合法选择、白名单不含凭据、冷重开、不可变快照和关闭后的访问拒绝。
显式故障存储夹具覆盖安装/删除中间日志、空/部分临时及已发布但未激活文件，读取不
完成日志或清理文件。损坏/缺少未选活跃文件、未知/超长文件、链接/目录/FIFO、损坏或
重复字段偏好、内置内容及重哈希目录、同长度文件和原值变化、短 EOF/替换/I/O失败及
取消均拒绝。无关偏好变化不进入外观档案；旧选择/目录原字符串变化仍使证据失效。

仅为分支的设备外观输入，不是完整素材/恢复或主分支交付。原图标 SQL/schema、
传输确认/目录日志、与业务和原授权的闭包、持久档案及回读、阶段/所有写入发布栅栏、
正式确认与真实恢复联合仍待完成；精确提交 CI 随完整候选核验。没有全量/全局覆盖
校准、极端容量、新后端、人工/外网/NAS/本机 Docker；未操作正式数据、正式 APK、
部署或默认 v5，未改正常主题/UI/schema/依赖，未放宽时限、断言或告警预算。

### 旧范围图标文件只读归档输入（2026-10-12，Issue #160 / D-022）

AccountIconRecoveryFilesTest 完整12项及 LocalIconFilesTest 完整20项（新增6项），
与未修改的 AccountIconStoreTest24、AccountIconRepositoryTest25 合批，共81/81通过。
`7de9c67413e34c6a9a186b69ef9fa4a6/targeted.json` 为 targeted_complete；
build2分53秒、connected1分31秒，XML68.255秒、0failure/error/skipped；root62、
编译/lint/告警预算、发现/XML/APK/新覆盖
输入及 testbed 清理通过。只使用已授权 MI6 和隔离测试包，不安装正式 APK。

覆盖完整自有元数据与未选包/未引用文件、空/部分/完整临时字节、pending 最终文件不
转 ready、只读权限、冷重开、账户/服务器/epoch 隔离、不可变输出和关闭后的访问拒绝。
损坏或缺少 ready 文件、超长部分文件、未知文件、符号链接/目录/FIFO、文件替换/增长/
截断、非法读取进度、同长度内容变化、元数据/权限变化、I/O失败及取消均明确失败，
原字节和元数据不由读取修改，不进行普通恢复的临时清理。

这是分支的图标文件输入，不是主分支交付或完整素材/恢复：原图标 SQL/schema、
传输确认/目录日志、主题闭包、持久私有档案及回读、阶段/所有写入发布栅栏、正式确认
与真实恢复联合仍待完成。没有全量/全局覆盖校准、极端容量、新后端、人工/外网/NAS/
本机 Docker，未改业务/UI/schema/依赖或默认 v5，未放宽时限、断言或告警预算。

### 旧副本当前投影与保留历史核验（2026-10-12，Issue #160 / D-022）

新增 NextReplicaBusinessProofReaderTest，连接实际 bootstrap、本地生产者、原请求、
真实 TCP ACK、历史读取和六类完整投影索引。覆盖同身份内容变化/未证明编辑、冻结
计数规则及 tracking-mode/目标变更、完整旧计时及分摊、运行中计时、指标小数与同身份
值修改、原 SQL/JSON 越界和重复字段、非法父节点/公开 UUID 别名、指标外键、事项
原记录、陈旧预览/授权及冷重开。完整目标—子习惯—指标关联图包含非活跃关联和实际
待发送关联编辑，不依赖只展示活跃项的 DAO。读取区间整库文件/全部偏好/账户/网络
调用数不变，结果不可变、不产生 ACK 或切换授权。

首先新类15、NextRestartWorkflowTest39、TimerHistoryStorageTest2、
WidgetTimerTickReadTest4，四完整类60/60通过，0failure/error/skipped、XML632.716秒；
`82c8a319c2914382b4a33b15366e1c0d/targeted.json` 为 targeted_complete，
build2分47秒、connected10分56秒。未运行无关 TimerHistoryIndexTest 极端容量类。
静态复查补缺行分类，使用真实 ACK 后的缺行、实际撤销和实际父墓碑三项，
新完整类18/18通过，`70e8642980a34967904a5d546479b700`，XML132.370秒，
build1分47秒、connected2分38秒。相邻45项正常读取路径未改，不再次运行。

最终补完整目标/非活跃关联图，并让恢复专用计时输出不提供基于当前目标的完成 getter，
不修改正常读取消费者和共享事实/命令审查正文。仅重验完整新类20/20，
`f0c2735a77524de0b488cb3e74270cc1/targeted.json` 为 targeted_complete；
build2分21秒、connected2分50秒。root62、编译/lint/告警预算、发现/XML/APK/新覆盖
输入和 testbed 清理通过。不把三次不同源码结果拼为最终65项或全量通过。
最终 XML 为0failure/error/skipped、144.195秒。

全部当前投影和已有历史证明已串联，但不是完整恢复或主分支交付。真实事项 ACK 后
的整条新业务核验，以及无原始规则的旧服务端计数审查分支，尚未直接进行恢复联合；
后者本批只有静态审查，不能表述为该边界真机通过。必须随实际恢复后端及全部素材、
档案、阶段/栅栏、确认入口一起验证；精确提交 CI 随完整候选冻结后核验。未执行全量、
全局覆盖校准、极端容量、新后端测试、人工/外网/NAS/本机 Docker；没有正式数据、
正式 APK、部署、默认 v5、UI/schema/依赖变更，未放宽测试时限、断言或告警预算。

### 旧副本本地提交及指标草稿核验（2026-10-12，Issue #160 / D-022）

新增 NextReplicaLocalFactProofReaderTest 完整类14项，使用真实事项完成、指标提示服务、
提交回执、原请求及 TCP 接受/丢失响应。覆盖全部提示状态、部分选择、未完成输入、
提交失败的原子回滚、原时间保留、当前父实体删除后的历史、冷重开、只读权限、不可变
结果、重复 JSON/身份、原始整数越界和内容/授权变化。读取区间整库文件、全部偏好、
原身份与网络调用数不变，不制造 ACK、不安装素材或授权切换。

首轮 `f05841188341401082736cfb42f5ed3e/failed-results` 共26项，14通过12失败：
原 CompletionMetricPromptStoreTest14/14通过，新夹具预插入无来源关联，被真实 bootstrap
拒绝，尚未执行新核验。改由实际 bootstrap 创建关联后，
`45499da818f4481a826cf5bd3bfc08ec/failed-results` 共27项，23通过4失败；原提示类
14/14通过，新类9通过4失败。四项揭示旧请求只读证明误拒绝实际提示服务的合法预填指标
payload；修复仅允许真实原请求、队列及提交回执完全一致的出生状态，不放宽发送器。
`377257417bf540078697c0e1bb0eab2a` 在行为前被新夹具类型推断告警门禁拒绝，未执行
行为测试；修正显式类型。未执行该轮原计划包含的无关纯图容量类，最终范围不包含它。

最终联合重验新类14、完整请求账本11、实际捕获依赖20，共45/45，0failure/error/skipped，
XML343.362秒、connected6分8秒；
`356cdc5334df44348e32740658dd796d/targeted.json` 为 targeted_complete。
root62、构建/lint/告警预算、发现/XML/APK/新覆盖输入和 testbed 清理通过。原提示功能
在第二轮14/14通过后未再修改，不把不同源码上的结果拼成最终59项通过。

仅为当前分支的本地证据核验。全部业务投影/事实、素材、私有档案、持久阶段/栅栏、
正式确认和真实恢复联合仍待完成；没有主分支交付或精确提交 CI 结果。未执行全量、
全局覆盖校准、极端容量、新后端、人工/外网/NAS/本机 Docker；没有正式数据、正式 APK、
部署、默认 v5、UI/schema/依赖变更，测试时限与告警预算未放宽。

### 旧副本历史配置日志核验（2026-10-12，Issue #160 / D-022）

新增 NextReplicaConfigProofReaderTest 完整类13项，串联实际配置服务、原始请求、真实
TCP回执、完整请求账本与日志读取。覆盖准备/本地提交/部分接受/原子完成、历史损坏、
来源遗漏或重复认领、重哈希后的错误阶段、陈旧内容及权限、只读权限、冷重开和不可变
结果。完整SVG/PNG及主题包验证原身份分配，不安装素材、不应用主题；空配置替换
空副本经原服务实际准备和提交，保持合法的零操作终态。读取区间活动库整文件、偏好、
原账户和网络调用数保持不变，始终不授权切换。

前置编译失败 `809fd7b7f7654a3694ae2e4334ec8d3a`、`c6e1751569914ea8b32b754709c27fac`
分别修正新夹具DTO/协程参数及变量作用域；没有行为结果。首次新11项与账本11项共22项
19通过3失败，`4349dd9478c94d65af9e9d09b41686ac/prior-results`保留XML：新夹具错误地对
非空副本调用空副本入口，真实门禁正确拒绝。账本完整类11/11通过，源码未变且未再次重跑。
改用实际替换入口并补素材用例后，新12项10通过2超时，证据 `28cddd68f3cd4cf8abacc46c709ec5c0`。
分段诊断前编译 `0f12bca8c6514b589aab471901ccf13e` 的日志字段名错误已修正；没有行为结果。
诊断运行 `f21b3c19342e4698bff922874fc69ae2/failed-results` 保留10通过2超时的XML和分段日志。
27次实际发送/接受耗尽150秒，新配置核验尚未执行；没有重复队列循环或死锁证据，
不据此宣称原发送路径不存在性能问题。新夹具改为目标/事项/指标/关联完整图，显式断言
六个替换阶段，并逐条证明原请求离开队列；原完整习惯类型测试未修改，时限未放宽。

精简后新12项12/12通过，证据 `fe0487c686c04712b7448bdef5cb718c`。静态复查另发现新
校验多余的“至少一条操作”限制，移除并补上述空替换用例后，最终仅重验完整新类13/13，
0failure/error/skipped、XML208.773秒；`a119bd633598472c9eeac45cfc87f537/targeted.json`
为targeted_complete。build1分57秒、connected3分57秒，root62、编译/lint/告警预算、
发现/XML/APK/新覆盖输入及testbed清理通过；不拼称不同源码上的24项全绿。

本批仅为分支日志证明，尚未合并或完成恢复。完整业务/本地来源与草稿、素材闭包、
私有档案、阶段/栅栏、正式确认及真实恢复后端联合仍待完成；27次操作的发送验证耗时
保留为后续性能风险，不反复容量重跑阻塞主线。未执行全量/全局覆盖校准、新后端测试、
人工/外网/NAS/本机Docker；无正式数据、正式APK、部署、默认v5或业务/UI/schema/依赖
变化。当前恢复分支无PR触发CI，精确提交CI须在完整候选冻结后核验，不能由本地结果替代。

### 旧副本完整请求账本核验（2026-10-12，Issue #160 / D-022）

新增 NextReplicaRequestProofReaderTest 完整类11项，并在 NextRoundSyncRuntimeTest 的实际
协调器联合用例中核验7份真实 ACK：结构、计时开始/结束、计数、指标、事项完成/撤销。
账本读取复用实际来源/冻结字节/回执/轮次证明；不制作接受行，不触发网络或记录修复。
覆盖空账本、未引用 ACK、未知结果、永久拒绝与未发送区分、结构祖先/逻辑替代、孤立
回执、结果重哈希仍拒绝、原始整数越界和旧内容/权限变化。两项实际封存验证完整原审计、
封存替代来源与逻辑来源的不同终态、冷重开及损坏审计拒绝；读取区间数据库整文件、偏好、
账户及网络调用数保持不变。

首轮新增类9项与运行时10项共19/19通过，证据目录
`05a1e1cef69148aabc8a78244d8b2949`。随后补两项封存用例及只读原审计别名处理，
最终重验上述两个完整类21/21，0failure/error/skipped，证据
`e705668b19744933a390be7e61c548f2/targeted.json` 为 targeted_complete。
root62、构建/lint/告警预算、发现/XML/APK/新覆盖输入及 testbed 清理通过；
build1分49秒、connected3分26秒。不重跑未变的全量或极端容量，150秒/25分钟上限不变。

这是当前分支的请求账本基础，不是主分支交付，也不是完整恢复：业务/配置/来源关联及
素材闭包、私有档案、阶段日志/写入发布栅栏、正式确认切换及真实恢复后端联合仍未完成。
未执行全量/覆盖率校准、新后端、人工/外网/NAS/本机Docker；没有正式数据、正式APK、
部署、默认v5、业务/UI/schema/工具链变更。精确提交CI随完整候选批次核验。

### 旧副本结构和原始类型校验（2026-10-12，Issue #160 / D-022）

新增 NextReplicaSchemaValidatorTest8，覆盖私有参考 Room17 与实际活动库结构比较，
新建/ANALYZE/冷重开，以及冻结 v1 schema 经生产全部迁移到 v17 的真实升级。
相同 Room hash 不能隐藏 nullable/外键延迟规则变化、索引排序/排序规则变化、同名不同
触发器、未知视图、额外 identity 行、原始 BLOB 类型损坏或孤立外键。原内容或权限变化
拒绝复用旧证明；全部偏好/活动库整文件字节/provider/账户权限在验证区间不变。

首构建 `33979bc16cad4dbf962c799ee406d9fd` 的两个新回调参数名告警使行为前门禁失败。
修正后两个完整类18项：16通过、2失败、0error/skipped，XML62.774秒，
`d053670b0e1c420c9fc8db07f5643aff/prior-results` 保留失败 XML。
差异预览完整类10/10通过。新增类6通过2失败：新校验未归一化合法迁移的列内简单主键，
以及 Room 的另一个事务连接阻止孤立外键夹具写入；不是18项通过。

只修新结构校验的明确等价主键声明及新夹具的关闭 testbed 文件故障注入。
最终仅重验完整新类8/8，0failure/error/skipped、XML26.521秒；
`089ff95a61a741c3ab185912ba6e452c/targeted.json` 为 targeted_complete，
build1分42秒、connected54秒。root62、构建/lint/告警预算、发现/XML/APK/新覆盖输入
和测试包清理通过。未重复未变的差异类10项，不拼称最终18项全绿；不改变150秒单项、
25分钟整批或覆盖率基线。最终行为运行后只修说明注释和文档，没有改可执行代码/断言。

这是分支上的结构证明基础，不是主分支交付或完整恢复。完整业务/来源/回执和素材闭包、
私有档案、阶段日志/写入发布栅栏、正式确认切换和真实恢复后端联合仍未完成。
未执行全量/覆盖率校准、新后端测试、人工/外网/NAS/本机Docker或极端容量。
没有正式数据、正式APK、部署、默认v5或业务/UI/schema/工具链修改；精确提交CI另行核对。

### 旧副本原始内容和权威差异读取（2026-10-12，Issue #160 / D-022）

新增只读差异读取、全部 SQLite 原始值/schema 证明和陈旧预览检查；复用影子验证，不改变
普通同步合并行为。Room版本和实体未变。范围为完整 NextReplicaDifferenceReaderTest10、
NextReplicaRecoveryReaderTest13、NextReplicaCandidateValidatorTest6、NextSyncRuntimeTest14、
NextRoundSyncRuntimeTest10，覆盖新读取及受影响的只读诊断/候选和两个实际同步协调器。

首次 `6eb06482169e43c09a6e435fe1fb694c` 缺模型导入，随后
`b79902a0f5b24843a1910f9acfcf68c8` 新计时夹具漏传开始命令/首段参数；均在编译阶段失败，
没有行为结果。补齐后五完整类实际53项：50通过、3新夹具失败、0error/skipped，
XML228.104秒，`9a57ad5a25974c34a4e4a9275f7794b4`。
相邻四类43/43通过；新类7通过3失败，原因是关闭重开后复用旧SQL句柄，以及两项把首次
安装ID准备写入包含在只读断言区间。原始XML保存在该运行的prior-results，失败不回填。

生产代码不变，仅修新夹具准备与句柄，并将实际TCP预览GET→隔离候选→差异读取串联。
最终只重验完整新类10/10，0failure/error/skipped，XML43.471秒；
`718f35650a594a73b195f6d703cf8abe/targeted.json` 为targeted_complete，
build21秒、connected1分6秒。root62、构建/lint/告警预算、发现/XML/APK/新覆盖输入和
测试包清理通过。其余43项源码和生产实现未变，不重复执行，不拼称最终53项全绿。

核验真实ACK但备份缺失记录、同数量值/身份变化、未知请求BLOB、正常跨页本地集合完整、
原始类型损坏/超大单行拒绝、冷重开和schema改变使旧预览失效、新权限/游标/内容改变及
任一范围的未结束计时。全部偏好、原范围和活动库整文件字节在只读区间不变。
schema仅观察并绑定，不是可恢复性批准；素材、私有档案、阶段日志/栅栏、切换和正式
恢复页面尚未交付。本节仅为分支验证，不是已合并或目标完成；未执行新后端测试、
Android直连真实恢复后端确认、全量/全局覆盖校准、人工/外网/NAS或本机Docker。

### 新副本快照和隔离候选验证（2026-10-12，Issue #160 / D-022）

以下为前一批只读快照和独立内存 Room 的业务候选验证记录；差异读取进展见上一节。
素材、私有档案、阶段日志/栅栏、活动切换和正式恢复页面仍未交付。最新主分支状态以整合审计为准，
本节是 `codex/df-160-recovery-snapshot` 分支验证，不表示已合并或目标完成。

完整后端 `test_recovery_snapshot.py` 与 `test_product_restore_http.py` 48/48、61.90秒、
warning1/1，锁定 Ruff/format/mypy252及两份 OpenAPI检查通过。真实停止/重开服务、
物理/逻辑恢复后的 JWT/API Token 预览，核对所有业务类型、跨日完整计时、账户隔离、
原完整历史及逐表无写入；`--no-cov` 未执行覆盖率校准。不是全后端门禁。

MI6/API35：完整 NextSyncHttpTest43、ReplicaRecoveryPreviewHttpTest8、
ChallengeSyncContractTest13、NextReplicaCandidateValidatorTest6、NextSyncRuntimeTest14，
实际84项83通过1新夹具同名失败，0错误/跳过，XML112.207秒；证据
`01bd9c6a1b434f52b5b96c11307172a5`。只修新夹具名称后完整候选类6/6通过，
`5dd043c2b2a644f39da1b82b1b3afe4d/targeted.json`，build20秒、connected43秒、
XML14.119秒，0 failure/error/skipped。其余78项生产/测试源码未变，不重复执行，
不拼称最终84项全绿。root62、构建/lint/告警、发现/XML/APK/覆盖输入及测试包清理通过。
首构建因新注解位置告警失败，明确 `@param:` 后预算不变；所有失败及后续门槛见
[恢复快照进展](reviews/2026-10-12-recovery-snapshot-pause.md)。

此范围不代替 Android 对真实恢复服务器的确认/中断联合、全量/全局覆盖校准及人工验收。
保持已确认UI、业务、Room/Alembic版本和默认v4；没有正式APK、部署、本机Docker或极端容量。

### 跨恢复代次的只读诊断（2026-10-12，Issue #160 / D-022）

共享手动/重试/Worker 入口发现同服务器的新 epoch 后先核验原账户和完整挑战检查点，
在同一旧范围事务内清点 Room17 全部35表及待同步/未知传输/拒绝/冲突/未结束计时/
指标草稿/配置日志/候选快照；不注册、上传、换身份或发布成功。表名/数量不是全内容证明，
空队列/已 ACK 数据亦不授权切换。新认证快照、完整差异、素材、私有档案、阶段日志/栅栏、
确认和活动切换均未交付；暂时仍通过现有错误接口报告机器码，没有正式恢复预览页面。

首构建 `8363b8ab35364a34873bca976a872236` 在行为测试前被新增夹具 Array 类型推断告警
拒绝；显式 Any? 和列名后不增加告警预算。首轮三完整类46项，
`cc2073981afa435abb28647fb3a0f6d5`：33通过/13失败/0错误/跳过，XML123.402秒。
BusinessSyncRepositoryTest18、AutoSyncWorkerTest15 全部通过；新13项初始化注册夹具
漏返回 last_seen_at，未进入诊断断言。只补新夹具后完整新类
`39c101f5642d431bacde6255f3d24c46` 为12通过/1新断言失败，误用v4 dead-letter查询v5拒绝。
修补该断言时的 `b125a45908214376928e563c02ebd873` 有新测试字段编译错误，未执行行为；
最终改为解码真实拒绝结果并核对原收据/来源/冻结字节，生产实现不变，原失败均保留。

最终完整新类 `678455ca8c034c809b46c17c8a045a39/targeted.json` 为 targeted_complete：
13/13通过、0失败/错误/跳过，build20秒、connected1分28秒。实际文件Room、DataStore、
TCP发现/注册/发送及ACK验证冷重开、取消、重新登录、隔离/未知协议/损坏证明、已确认数据
和未知结果区分、原拒绝及暂停计时保护；整库文件字节/偏好/最后成功时间及原请求不变。
配置/恢复候选及暂停计时属于明确存储夹具，不冒称完整新后端恢复或计时状态机联合。
未重跑生产未变的相邻33项，不拼接为最终46项全绿。root62、构建/lint/告警、实际发现/APK/
XML/新覆盖输入和testbed清理通过，期限和断言不放宽，无正式APK、清库、部署或默认v5启用。
后续仍须认证快照/档案/切换、真实FastAPI恢复联合、全量/覆盖校准及手机平板人工验收；
极端容量、外网/NAS/本机Docker未执行，不关闭#160。精确提交CI另行核对。

### v5 空基线只读预检（2026-10-12，Issue #160）

新增 `test_v5_preflight.py` 使用真实 head9 Alembic/SQLite、文件根和独立 CLI 进程，
验证显式目标、账户保留及全部集合分类、v4/v5 候选、未来迁移拒绝、旧注册/墓碑、
未知表列/迁移头/服务器身份/协议类型/外键损坏，以及缺失/损坏/链接数据库、非法根/锁和
孤儿素材不被创建、修复或清除。真实 WAL 并发提交证明同一读取快照及后续读取已提交 WAL；
已有租约下的候选明确不证明停写。离线库内容和字节、根目录及敏感内容不泄露均有断言。
候选永不授权启用，无 apply 模式；不修改原备份/恢复行为、协议、schema 或 Android。

首轮受影响四完整模块91项：90通过/1新墓碑夹具失败，缺少必填创建者/title，
不是预检生产逻辑问题；相邻维护/根/脚本60项均通过。修正夹具后仅重跑新增完整模块，
31/31通过、0失败/错误/跳过，2.94秒，告警1/1；不将两个批次拼成91项最终全绿。
全后端锁定Ruff、格式及mypy249文件通过；root62项3.889秒、OpenAPI完整模块7项通过。
PR #388 精确提交 d7a1b2dc17e4b66de7e4bb3828ab52c04063ca29 的 repository/backend/双架构容器
CI全部成功，Android未变而跳过，不代表Android行为通过；本批不是全量后端、
Android联合/覆盖校准、真实部署重建或正式人工验收，不重跑未变的极端容量/长计时，
也没有正式APK操作、协议启用、清库、部署或本机Docker验证。

### 素材与业务的真实 WorkManager 接力（2026-10-12，Issue #160）

`RealBackendSchedulerJointTest` 使用真机上的实际 WorkManager、默认 WorkerFactory、生产
Hilt/Room/认证和拥有的 FastAPI，未模拟调度器或直接调用 `doWork`。只有初始注册/bootstrap
使用前台业务入口；之后固定图标业务先进入真实退避，保留原 outbox/来源、不产生拒绝或成功
序号；独立素材调度完成声明/字节/目录后，实际确认唤醒业务并取得精确 ACK。核对后端唯一
指标、原素材操作身份、完成日志和不自动选包。REPLACE 场景持有真实账户锁，使原 Worker
在领取前等待，验证旧调度取消/移除、不同身份的后继执行、原持久素材 ID 不变及只领取确认
一次。取消场景只隔离网络通知，账户/素材 Flow、去抖、WorkRequest 和 Worker 均为生产逻辑。

首轮三个完整类11项为10通过/1新夹具失败，证据
`4e706fa4ce064d1eac0e0a5b126ebef4`：自动接力及两相邻类9项通过；REPLACE 夹具错误地
要求旧 WorkSpec 保留。锁定 WorkManager 2.9 会删除旧行，改为精确旧 ID 不存在或 CANCELLED，
同时必须有不同 ID 的实际 RUNNING 后继；行缺失仍不是素材或业务 ACK。保留原队列身份、
generation=2、完整确认、独立周期任务和后端断言，没有修改生产行为或期限。

最终只复验新增完整类两项，`46886c1d0d0f4ee5832504a41e428888/targeted.json` 为
`targeted_complete`，2/2通过、0失败/错误/跳过，connected3分15秒；不重复未变相邻类，
不拼为11项最终全绿或全量。root62、构建/lint/编译告警、精确发现/APK/XML/新覆盖输入及
testbed清理通过；后端host完整模块2项7.56秒、告警1/1、锁定Ruff/format通过。
真实host正常退出并独立inspect有效、活跃计时0、合成用户9；拥有的USB映射和进程已收尾。

调度器使用可取消/join的测试拥有观察scope，非正式Application冷启动；小组件刷新沿用显式
隔离边界。该验证不证明上传中途取消、系统杀进程/重启、厂商后台限制或桌面像素；这些仍须
相应验证。全量Android/覆盖校准、正式v5启用、系统文件提供者、手机/平板、真实LAN/WAN/VPN
和NAS人工验收尚未执行。未重复长计时/极端容量，没有正式APK安装、部署、清库、依赖/schema/
默认v4/业务/UI变更。PR #387 精确提交5c73685a6d25505299fee3d203ae0693ebf9400b的
repository/backend/Android构建及双架构容器CI全部成功；托管构建不是新增真机验收，不关闭#160。

### 素材与配置的真实后端联合（2026-10-11，Issue #160，定向验证完成）

当前结果：依赖门禁、分阶段调度及等待反馈已实现，最终四完整类66项定向通过。
实际素材/配置FastAPI两项在前一失败批次内各自通过，保留该批44/45的失败记录，
不拼接为一个全绿批次。以下为定位历史；全量Android、正式v5激活、手机/平板人工及外网/NAS
验收仍未执行。PR #386精确提交770652bd979e1e61c59cb978210f1d604f7bb00c的repository、
backend、Android构建和双架构容器CI全部成功；真实WorkManager的部分接力验证见上节，
不代表全部后台/重启场景或 #160 全部完成。

新增完整 `RealBackendMaterialJointTest` 两项，以实际 Hilt/Worker 入口、拥有的 FastAPI
和私有文件 Room 验证素材上传/冷下载/账户像素失效，以及配置无历史、新身份替换和真实 ACK。
WorkerParameters 是测试参数；隔离小组件异步刷新，不代表 WorkManager 调度、桌面像素或人工 UI。
测试工具发现这一个完整类时也必须提供拥有的对端，不接受外部凭据或跳过基础设施。

首轮构建 `47f12104ce904b35898018909c8056aa` 因新测试重复创建 Json 的编译告警被拒绝，
未执行行为；改为共享实例，未扩大告警预算。随后完整三类20项
`c1d3d0f14e12490083332257d48a2207` 为18通过/2失败：Worker相邻两类18项通过；
新配置场景150秒超时，素材场景遇到 THEME_DIRECTORY_MISSING。
后者是新夹具删除主题文件而保留 DataStore 目录的生命周期错误；改为通过实际主题删除日志
仅移除本项安装的自定义主题，保留共享内置主题及其索引，不修改生产主题修复行为。

复验完整新类 `1831221d3d2847f5801c05b4cec92e84` 为1通过/1超时，0错误/跳过；
素材真实上传、SVG/PNG及明暗字节冷下载、模板着色/原色、注销像素清理和账户隔离通过。
配置日志从测试开始约125秒进入默认导出，随后显式导出、替换预览/确认、映射主题准备/安装
均继续完成；约148秒开始替换业务 ACK，150秒方法时限随后终止。尚不能证明后续 ACK、
新身份/无历史与重复恢复全部正确；不能仅凭这次超时认定生产死锁，也不能称门禁通过。
这轮XML为253.424秒，connected4m39s。两个失败运行实际host均正常退出，终态inspect有效、
活跃计时0；没有 targeted.json，不回写为成功。原18项源码未变，不重复跑或拼接为新20项绿色。

尝试仅新配置场景使用300秒后，核对规范发现单项150秒已冻结，立即中断运行
`0f3df1d6eddf46dcb252ed69a9005bea` 并撤回该注解。该批没有行为通过，host正常退出、
测试包和拥有的USB映射均已清理；原150秒及整批2700秒仍保持，单项例外等待用户确认。
其余本地定位步骤通常30秒，多请求业务/素材组分别90/60秒，仍在原方法时限内；这些是
定位边界，不是HTTP超时或隐藏重试。root61、全后端静态检查和实际host两项通过，
host告警1/1、2项4.40秒；生产源码、API、schema、默认档位和已确认UI均未修改。
本批尚未提交，不替代联合全量、精确提交CI、正式激活、手机平板人工及外网/NAS验收。

2026-10-11 用户随后批准组合方案：仅这个完整配置替换场景允许显式300秒，其他用例
继续150秒、整批2700秒，HTTP超时和业务规则不变。使用单调时钟记录前置准备、业务/
素材确认、导出/预览/提交/恢复阶段的开始、结束与耗时，不打印凭据或业务载荷。
素材重复Worker及队列稳定性断言移到素材场景，配置仍执行必要实际传输和所有新身份、
无历史、完整ACK、依赖字节及恢复断言；不将慢步骤移入@Before隐藏成本。
若仍超时或阶段停滞，按阶段证据排查，不继续提高上限，不拼接原批通过结果。

批准后的完整类运行 `72423917a6fa46dea96f12cbe8a249cd` 为1通过/1失败，0错误/跳过，
XML318.248秒、connected5m43s；素材场景82.419秒通过。配置场景并非300秒方法上限触发：
替换本地提交11551ms完成，后续业务确认阶段在90007ms达到原90秒定位边界。
只读后端证据显示原8项业务操作成功，替换的5项删除依次成功（间隔约15秒），
随后新指标因 ASSET_NOT_FOUND 被拒绝，另一个新节点创建成功。不能据此声称死锁，
也不能排除重复校验的性能成本；更不能把素材先传完的测试顺序当作生产并发安全证明。
导入复制的新固定素材仅本机安装/入队，业务与素材Worker独立执行，缺少发送前的
服务端素材依赖门禁；NextSyncRuntime 将该拒绝保存为需要处理的业务问题。
本批未提交、不生成成功 targeted.json；实际host正常退出、inspect有效、活跃计时0、
合成用户7，拥有的USB映射及testbed包已清理。未修改正式部署或数据。

下一步候选方案（待用户确认同步规则，尚未实现）：离线导入和业务本地提交继续可用；
固定素材引用只在同账户/实例/epoch的真实声明确认或远端目录证明后发送，角色引用不等待
无关素材。配置替换在第一项旧对象删除前先满足本组新固定素材依赖，未满足时保留原请求
并重试，不发送后再吞掉服务端拒绝、不把本机文件存在当作远端确认。
独立素材Worker、HTTP预算及账户/Room短事务保持不变，不跨素材数据库持业务锁，
发送及回执仍重新证明原账户和请求。需覆盖冷恢复、声明响应丢失、账户/副本变化、
素材阻塞及业务/素材Worker并发；连同必要校验成本定位合批处理，不再增加测试时限。

用户随后要求仔细规划后实施，采用进一步细化规则：普通业务等待声明，不等待整包上传；
替换旧删除等待本组实际新固定引用的声明及必要内容，保留独立队列、离线提交及原六阶段。
实现按生产核心发送边界、完整素材日志/远端目录读取、真实确认唤醒及等待提示合批推进。
需验证角色/已声明引用、内容前后、明确blocked、跨账户/副本、冷重开、未发送等待与无关
工作不被饿死，以及配置首次删除门禁和真实后端重放。当前尚未通过，不能提交为完成。

首次实施构建 `180645d0476747f897437fbcba4fa309` 因新增测试误用旧指标创建签名而失败，
修为实际 MetricEntity/创建权限入口，未执行行为。随后完整六类73项
`b02312ec50a34e22892065844a6696b6` 为72通过/1失败，0错误/跳过，XML495.826秒、
connected8m39s，构建/lint/编译告警检查通过，root61项通过。
配置本地提交11162ms；未确认内容的首次删除门禁4242ms通过，服务器旧节点仍在；
素材确认29899ms后，替换业务确认在原90秒定位边界超时。服务端此次全部14项配置请求
成功（含原8项、替换5项删除及新指标），没有 ASSET_NOT_FOUND；单项处理约10–20ms，
删除请求之间仍间隔约15–16秒。普通固定引用等待/确认、素材真实冷下载和账户像素隔离
场景106.630秒通过。其余五类通过，不拼接为新批次全绿。
实际host终态inspect有效、活跃计时0、合成用户7，拥有的USB映射及testbed已清理。
静态定位：通用“结构upsert优先”在每次删除ACK后重新尝试全部后续导入阶段，造成
重复的必然未就绪检查。改为按冻结导入组的最早仍排队阶段选择候选；队列缺项只是调度
提示，不是ACK证明，真正发送仍执行同一原始回执门禁。无关业务/计时队列继续参与调度，
不缓存跨写入SQL证明，不修改90/300/150/2700秒边界。该修正和配置相邻矩阵尚待复验。

阶段调度复验 `f644e15617ac48ec90582dee2a53aa7f` 完整五类68项为50通过/18失败，
0错误/跳过；18项均为新增配置素材夹具的 MATERIAL_ROUTE_CHANGED：素材TCP端口和
当时选择的业务端口不一致，BaseUrl/Auth 防串路由保护正确拒绝。两种同步运行器、设置反馈
与真实后端两个场景均通过；实际配置替换业务确认73614ms，在原90秒边界内完成，完整
新身份/无历史/字节/主题/ACK/重复恢复断言保留。本批仍失败，不能生成成功定向凭据或拼接
为全绿。实际host正常退出、inspect有效、活跃计时0、拥有的映射/testbed清理完成。
夹具仅在实际素材IO期间选择自己的素材端口，并在IO加入后恢复业务端口，不删除任何路由
或账户保护。同时补精确规范化确认摘要检查及有效格式但摘要/readyMask变化的拒绝用例；
这批修改尚待受影响完整类复验，不重跑未变的运行器/设置类来隐藏夹具失败。

复验 `43f6d794493742f3ac13ee408f821612` 在六阶段直接发送/重复ACK组合用例达到
150秒时限后主动结束（当时29/44已结束、1失败）；没有成功定向凭据，不能按完整通过归档。
素材完整类24项含摘要破坏检查均完成，配置夹具的路由故障未复现；未执行到的用例仍未验证。
取消前后均未修改源码，托管进程/实际host已加入，host inspect有效、活跃计时0，USB映射和
testbed已清理。单项150、实际联合配置300、整批2700均不变。
定位到新增夹具在本地ACK、故意未就绪检查及旧回执重放前也运行素材准备，特别是旧回执
重放会无关地传输后来新组的素材。改为这些边界直接使用同一真实核心/素材门禁；仅新发送
前执行必要实际素材传输，已无待传输时不改路由。全部阶段、冷恢复、重复/晚ACK断言保留，
补单调的原图/本地替换/六阶段/后来组/旧回执耗时，不把准备移进@Before或增加时限。
最终受影响完整类仍待复验，不将前面未通过的批次拼接为成功。

`8b5f91582d4f4e9085f07d846b326643` 仍在同一组合用例150秒处失败并主动结束，
当时29/44结束、1失败；不生成成功凭据，实际host终态有效、活跃计时0，测试包/USB映射
清理及进程加入均完成。阶段记录：原图15325ms、本地替换6258ms，六阶段分别11762、
27286、9929、16977、46271、12019ms；六阶段所有提前发送拒绝、真实ACK及两类冷重放
均执行完，随后在后来组的本地导入处达到方法总时限，无业务断言失败。
这不是极端数据库容量，也不再归因于路由或自动素材准备：原组合把六阶段的逐项三种回执
边界、另一组导入和晚回执全部放进150秒。将同一组的删除阶段/创建阶段拆为两个互补用例，
原提前发送、首次ACK、冷ACK及核心重放断言逐一保留；创建项含实际删除HTTP/ACK前置，
仍验证整组最终接受、后来组及旧回执不会消费新队列。准备均计入各自150秒，非@Before。
真实后端完整链300秒场景保持不拆；配置完整类从18增为19项，全部完整类发现/执行照常，
不按方法过滤、不减少断言或增时，源码修改后再复验。

完整三类45项 `fbf5b6300717438da48f4ed921795e61` 为44通过/1失败、0错误/跳过，
XML1642.945秒、connected27m46s。素材24项、真实后端两项及配置18项通过；删除阶段
70.659秒、创建/后来组/晚回执118.181秒，均在150秒内。真实配置236.700秒、素材98.897秒；
首次删除等待4000ms、素材27000ms、替换业务ACK71551ms，全部身份/无历史/字节/恢复
断言通过。唯一失败是新扩展的缺失ACK运行测试：夹具只接受push，将正常changes空body
当作操作JSON解析，实际关闭时报告失败。补齐其实际下载路由，明确断言原RetryRequired、
没有push、下载确实发生、服务端投影及未完成组保持不变，不能仅捕获任意网络异常算通过。
整批仍失败、没有成功targeted凭据；host终态inspect有效、活跃计时0、合成用户7，
全部拥有的进程/映射/testbed清理完成，不拼接为全绿。

静态复核另发现等待提示成功序号在手动调用前捕获，可能误用排队期间较早成功通知。
将等待序号在共享协调器锁内封入等待结果，覆盖较早成功不会清除等待，以及较晚成功
先于UI catch仍有效；sync与syncAndThen都覆盖，不执行等待中的清理。新增实际Room/
文件/素材门禁/业务TCP用例，证明固定引用等待时角色引用独立上传且等待序号不推进。
仅复验配置完整类、业务协调器、SyncManager和Worker相邻完整类；未变素材及真实联合
不重复，既有失败批次如实保留，不将分批证据称为全量验收。

最终 `05ad9a417251411fbb25df8b120c8212`：四个完整类66/66通过、0错误/跳过，
XML1486.770秒、connected25m14s；生成真实 `targeted_complete` 凭据，不是全量凭据。
BusinessSyncRepository18、NextConfigReplacementRepository19、SyncManager14、AutoSyncWorker15
全部完整发现并执行。缺失ACK场景33.802秒、实际固定引用等待/角色独立上传9.899秒、
成功序号两种时序0.140秒；包含syncAndThen不得提前清理及原账户/副本反馈保护。
构建/lint/编译告警门禁通过，root61项3.945秒通过；已有SDK XML告警未扩大预算。
本批未调用真实后端夹具，前批后端终态及失败记录保持不变；测试包卸载、拥有的测试进程
已退出。素材/目录、两种运行器、自动唤醒及设置类见前述各批原始范围，不重复或声称
全部同批全绿；正式App、部署、现有数据、默认协议档位和HTTP预算均未改变。

### Android 与真实 FastAPI 的核心业务联合（2026-10-11，Issue #160）

`RealBackendJointTest` 使用生产 Hilt、独立文件 Room、真实登录/续期、共享 BusinessSyncRepository
和前台 TimerService，经 USB reverse 访问拥有的单 worker FastAPI/TCP。四个完整场景分别验证
目标/打卡/正倒计数/指标与关联、事项完成撤销和离线重新挑战、正计时、倒计时；均重复同步。
计时实际运行一分钟，包含运行中同步、暂停、恢复、终态和毫秒分摊，不补造结果或调整系统时间。
这里只读 backend bootstrap/status 交叉核对，不代表主导航、全部素材/配置/Worker 或人工验收。

验证工具在实际发现此完整类后自动提供对端；定向和全量三分片都使用同一受控入口。
需要可用 uv、锁定后端环境及已授权真机；无基础设施即失败，不跳过。临时目录拒绝复用，
隔离 Settings/部署环境与 uv env-file、随机 JWT 密钥、合成测试账户，仅临时 DB 显式启用 v5。
只绑定拥有的 loopback socket，用 `reverse --no-rebind`，结束时只撤销拥有的映射、回收拥有
的进程和两个 testbed 包。服务器退出后须实际 inspect 有效且无活跃计时才发布联合证据。
不接收外部端口/凭据，不操作正式 APK、部署、数据或默认档位；单项150秒/整批2700秒不变。

首批 `1eb5499bdbd741c3b9384c82dc50475a`：完整三类25项，23通过/2失败，失败是新用例
误把 SyncManager 的 UI Success 当作仓库回调。修正为真实 afterSync 单次调用、Downloading、
正常返回和成功时间；生产代码未为此改动。完整新类复验 `823f3f6dfe034c03af5c36454b54da96`
两项均暴露真实增量时间缺陷：Android 错要求实体 updated_at 等于日志 changed_at。
只纠正增量比较，保留格式及其他提交校验；新增不同时间和损坏时间整页回滚用例。

相关六完整类 `c1c5b3a0afe748b78ae1811a211a6d66` 共97项：95通过/2超时，connected12m50s。
NextSyncRuntime14、NextRoundSyncRuntime10、NextChallengeRestore18、NextCommonRestore35、
NextStructureRestore16 全部通过，真实事项/挑战和混合业务两项通过。两种计时暴露生产死锁：
完成发布持有账户锁再调用 TimerHistoryReader.read。不是容量不足；完成记录本地已提交而
远端命令无法继续。新用例按完整业务场景组织，不把全部核心数据加计时堆进同一方法。

修复完成发布事务读取后，原计时服务夹具补 targetCycles=3，并核对账户锁仍可使用。
一次编译失败 `eb687442b8c545ed9a945cc7c681b4d8` 为误删开始路径仍用的注入字段，恢复字段；
没有行为通过。最终五完整类 `4f3d8a45cbbf4e42960f09ab4ba9dc69`：28/28行为通过，
0失败/错误/跳过，XML890.621s、connected15m15s、build2m1s：RealBackendJoint4、
TimerServicePersistence8、NextTimerWriter9、TimerHistoryStorage2、WidgetTimerPublication5。
保留前批未改增量源码的93项结果，不重复执行，也不拼称121项全量绿色。

这批业务通过后统一工具仍因临时 host 退出超时失败，故没有 targeted.json，不能称门禁通过。
UV wrapper/进程组的重复停止信号可能重入 Event 锁；夹具改为不持锁的停止标志和短轮询。
新完整 test_android_joint_server.py 两项实际 uv/Uvicorn、登录及 SIGTERM/SIGINT 重复停止验证
正常退出、终态证明与五测试账户，7.15s，告警1/1。其首次夹具调用错误为2失败/6.72s，
修正实际 AcceptanceClient.request 后复验，不删除失败证据。
该验证是 host 生命周期，不冒称新手机门禁；修复后的完整 USB→host 退出组合留到下一批
实际功能联合/收尾，不为夹具退出修正重跑未变28项，不回写旧运行清单。

原批真实数据库独立只读 inspect 有效，活跃计时0，正计时64219ms、倒计时60000ms；
保存8计划、9事实、1指标观察、1关联、8计时命令和2分摊。原 XML 和新非空覆盖输入保留，
该批工具已核验配对 APK 哈希，但没有成功清单；USB映射和testbed清理成功、拥有进程已退出。root60、构建/lint及原告警预算
通过，静态/精确提交CI另行核对。当前结果不替代全量/覆盖校准、正式v5激活、完整素材/
配置/Worker联合、手机平板人工或外网/NAS/Docker验收；极端容量继续单列，#160未完成。

### 混合产品数据与账户素材的真实 TCP 恢复（2026-10-11，Issue #160）

新增完整 `test_product_restore_http.py` 两项，分别通过物理备份 v2 和逻辑归档 v4 恢复。
真实单 worker Uvicorn/TCP 创建三账户、目标与五种基础习惯、指标/关联、完成→撤销→完成
的事项、两代挑战历史，以及 SVG/PNG 明暗变体、两版图标包和待传素材。计时由完整
start/pause/resume/stop 产生，保留微秒、跨午夜毫秒分配及暂停排除；不补造结果。
账户及隔离协议档位才由迁移数据库夹具预置；停服后执行实际备份/恢复，随后重新启动
拥有的进程，用相同签名密钥验证 D-021，不借助密钥改变使旧 JWT 失效。

首轮四完整模块159项为157 passed/2 failed，66.27s，告警1/1。新用例暴露真实生产缺陷：
逐账户收据正常，全库收据校验却以 UUID 单独索引事实/会话，跨账户同 UUID 被错误覆盖，
导致 CHALLENGE_RECEIPT_INVALID 拒绝备份。只修复这两类索引/读取为账户限定键，保留
全部原归属、出生和收据检查；新用例同时构造同 UUID 事项与计时，并用只读缺来源反例
验证有效的同 UUID 外账户对象不能代替本账户。原失败证据保留，不归为夹具问题。

修复后六完整模块161/161 passed，115.69s，0失败/错误/跳过，告警1/1：ProductRestore2、
ChallengeProfile96、SQLiteMaintenance4、LogicalArchive6、LogicalArchiveIdentity22、
PhysicalAssetBackup31。实际数量以该批 XML 为准，不与首轮157项拼成全量。
恢复前后逐字段比较所有业务对象、挑战出生和事项检查点；只忽略列表顺序和设计上重置的
逻辑传输游标。新登录及原 API Token 都保持账户映射（逻辑内部 ID 重排），旧 access/refresh
均401；旧副本请求409，换 epoch 重放仍拒绝且不改历史。新挑战打卡、两种完整计时、
事项撤销及待传素材安装/增量读取正常。原字节、目录/额度、旧出生及账户隔离保持正确。

首轮157项包含未改变默认使用方式的 JWT/TCP、素材生产 HTTP 与 v5 配置替换夹具调用方；
后续生产改动仅在挑战收据读取，扩大到其真实请求与物理/逻辑校验消费者，不重复未改夹具。
root52、全后端 Ruff/格式、mypy245文件和 OpenAPI 检查通过。未执行本批全量后端、
Android 实际消费者联合、手机/平板人工、外网/NAS 或本机 Docker；不切换默认协议，
不操作正式 APK、部署或数据库。极端容量仍单列保留，不据此宣称 #160 完成。

### JWT 身份与恢复隔离（2026-10-11，Issue #160）

D-021 要求升级前缺少稳定绑定的 access/refresh 失效，物理与逻辑恢复轮换 epoch
后旧 JWT 同样失效；新登录/续期正常，API Token 保持原账户映射。不改变业务或默认协议。
新增完整 `test_jwt_restore_identity.py` 覆盖实际请求事务、畸形/缺失绑定、账户与副本身份
变化、撤销及恢复前后登录；带 SVG/PNG 和多账户完整备份，经重新打开的生产依赖验证
数字 ID 碰撞不认领其他账户、旧 auth_version 不因回滚复活、API Token 与原字节仍归属正确。
素材分阶段认证在新事务拒绝已轮换的 epoch/服务器身份。

首批所选完整目录/模块 888 项：867 passed / 21 failed，377.92s，告警 1/1。
21 项都是素材/生产同步旧断言仍期待已失效 JWT 越过认证到达 409 或领域错误；
按 D-021 保留拒绝/无写入断言，改为先确认 401，再真实登录验证旧副本 409 和禁止换
epoch 重放。新增真实重新登录夹具不缓存令牌、不重签旧令牌，核对原账户 UUID。
生产认证源码此后未改变，其余完整认证、JWT/TCP、恢复、事务、计数日规则、挑战及
类型模块保留首批通过证据，不再重跑。首批插件入口失败发生在收集前，改用统一工具
使用的 `uv run --frozen python -m pytest -p tests.warning_budget`，无测试跳过。

最终复验完整 `test_asset_transfers.py`、`test_asset_production_http.py`、
`test_v5_production_sync.py`，并补验证完整 `test_v5_replica_replay.py` 与
`test_jwt_validation.py`：405/405 passed，165.23s，0失败/错误/跳过，告警 1/1。
root52、全后端 Ruff/格式、mypy244文件及 OpenAPI 一致性通过。
不拼接为 888 项新全量，不把定向覆盖率输出称为全后端覆盖证明。真实 TCP 冒烟和
重新打开的实际 ASGI 恢复事务分别验证，不冒称恢复后的进程/TCP/Android 全消费者联合。
极端容量不重跑；未执行本批全量后端/Android、人工、平板、外网/NAS 或本机 Docker。
无迁移、默认档位切换、正式 APK 安装/清除、清库或部署；#160 联合与人工门禁未完成。

### 小组件重新挑战的完整确认链（2026-10-11，Issue #160）

打卡、计数、计时与专注小组件发布原显示声明，再通过非导出确认 Activity 捕获内存票据。
弹窗及提交分别核对账户/计划/轮次和未结束计时；取消只读，重复确认只提交一次，过期
入口不认领新账户或复用数字 ID。v5 新轮保留原事实，v4 通过原显示账户与对象声明沿用旧
清理/outbox 事务；首次遇到未带声明的旧卡片须刷新。无默认档位、HTTP、Room、依赖或
既有手机/平板/小组件视觉布局变更，不隐式结束计时。移除原 Activity 直接 DAO 删除路径。

首轮 `130885af622b4ae78d7a670651f86ca4` 因新测试注入字段暴露 internal 类型而编译失败，
未执行行为。修正可见性及排版后，八完整类 `466fe3fd72004209b4743b8dec41e0d1`：51项，
50 passed/1 failed/0错误或跳过；build2m6s、connected5m48s/XML321.957s。
唯一失败为新夹具未设置 bestTime，专注小组件按原筛选规则没有候选，不修改生产筛选规则。
七完整类 CountRoundConsumerTest11、HabitRestartEntryTest8、ProductionWorkflowInjectionTest6、
WidgetConfigurationRepositoryTest7、WidgetDisplayPublicationTest7、WidgetFactEntryTest5、
WidgetTimerLifecycleTest4 均通过，之后其代码及生产实现未变，不重复这些48项。

确认全部拥有进程与测试包退出后只补齐夹具时间偏好，复验完整 WidgetRestartActivityTest：
3/3、0失败/错误/跳过，`d09d7f9bd4d94228803734683b1513c9/targeted.json`；root52、build21s、
connected1m34s/XML73.886s。原失败 XML 保留在该次 prior-results，不拼成51项新全量。
lint/原告警门禁、APK/真实发现/XML/新非空覆盖输入及两测试包清理通过；150秒单项与
2700秒批次不改。清单 SHA256 `eb185b697431cc38d3020ab4d1654079e18a2264d994a51942918d3b3bdf5ba2`；
仓库/Activity/新入口测试 blob 分别为 `bc60d858473b36f99cdfb4d2124bb1c41d72c9b2`、
`7b0a969cffb91da018d9ad0c1277c508b6a8646d`、`91b221af62ea01bb545f30663686a250c995b33b`。

真实 Room、DataStore、Glance 状态、Hilt 和 Compose 确认覆盖三类习惯及专注声明；新轮
outbox 冷重开结算使用合成 TCP 对端，v4 仓库清理测试仅隔离权限刷新网络。不能冒称真实
FastAPI 联合、桌面像素或人工验收通过。全量/覆盖校准、素材/产品备份、全消费者联合仍待
完成；极端容量既有失败与未知证据单独保留，不再诊断/重跑或放宽断言阻碍主线。
仅使用 android-cli 规范核对的 MI6/API35 隔离测试包；未安装/清除正式 APK，不清库、部署、
激活 v5 或本机验证 Docker。复验后仅更新文档；精确提交 CI 另行核对。

### 重新挑战的正式页面入口（2026-10-11，Issue #160）

主列表、嵌套列表和详情页接入已冻结的离线重启：弹窗前捕获原账户/计划/轮次内存票据，
点击确认时固定操作对象；同一确认只提交一次。保留全部旧事实与共享日规则，不另外排入
普通激活编辑。导航、关闭及异步准备不重开迟到弹窗；迟到确认不操作或关闭新弹窗。
默认 v4 保留旧行为；不改协议、Room、后端、依赖、UI 布局或完整计时条件。

首轮 `12ea8f0089d24cc6a245906004eefad2` 被已无调用方的旧失败资源阻止，未执行行为；
删除该资源，不修改 lint 基线。随后 `ea3d601a66064d56bf1e0d4fff929d48` 完整5类90项为
89 passed/1 failed：新增用例错误地要求服务器确认后的创建元数据等于未同步的本机值。
按夹具明确的 UTC 确认值修正预期，身份、实际打卡时间、日期、时区、数值及其余字段仍
逐项完整比较；不改生产映射。详情类7项全部通过，之后其源码未变，保留该范围证据。

本批3项入口用例独立为 `HabitRestartEntryTest`，原39项 `NextRestartWorkflowTest` 与基线
blob `393825728372fd2650b91f5ef63ad3aa65cc28d7` 相同，不重复未改长链。异步确认修正后
最终完整4类 `b8761e2af15e4b309d2155d783384c33/targeted.json`：45/45，0失败/错误/跳过；
入口3、生命周期14、主列表18、嵌套10。root52、build2m27s、connected1m44s/XML75.497s；
lint、原告警预算、真实发现/APK/XML/新覆盖输入及两测试包清理通过，所有拥有进程退出后才编辑文档。
清单SHA256 `4482c1a851a4756f8da7e35a74da370e6799a887bdee043710101108cd02b656`；
仓库/生命周期/新入口测试blob分别为 `1b188a138094d8b3aad81cfad9bbd5e15fb3e984`、
`6beb7a30d4823caa1efffd0557833b24e903dd28`、`1b1e731e2d30e182b632d972c99cbcfffeef76ab`。

使用真实 Room/DataStore/原 outbox/runtime 与合成 TCP 对端，不冒称真实后端联合或全量通过，
不拼接为90项新矩阵。当批小组件旧数字ID入口尚未接线，后续状态见上节；产品/账户素材备份、
全消费者联合及人工验收仍待完成。
按用户确认，极端 SQL 容量失败与未验证的最大确认/冷恢复单独保留，不再次诊断或放宽断言；
本批不安装/清除正式 APK，不激活 v5、不清库、不部署，不在本机验证 Docker。

### 设置恢复入口与确认工作流（2026-10-11，Issue #160）

正式设置问题窗口接入完整依赖/投影预览、整组显式批准及本地确认；保留旧v4恢复路径和
已确认手机/平板主布局。ViewModel持有内存票据，真实认证过渡清除旧状态，数据库与保护
表变化使预览失效。自身COMMIT不丢失确认票据；关闭窗口不取消已确认任务；结果丢失/
取消只显式重试同一票据，陈旧预览必须重新批准。本地完成不发布同步成功或更新时间。

首轮 `4214fdb959de4b86acdf6ff632a01040` 被新英文数量资源的3项PluralsCandidate阻止，
build2m47s，未执行行为测试。改用标准plurals和pluralStringResource/getQuantityString，
保留单数/复数断言，不修改lint基线、告警预算或原业务。最终完整8类
`9aa29ab37e6e43558c2cbb08d386051f/targeted.json`：136/136、0失败/错误/跳过；
Audit48、Runtime12、ProblemReader17、SyncManager11、SettingsViewModel23、
RecoveryWorkflow12、RecoveryDialog8、ProblemsDialog5。根51、build1m53s、
connected11m09s/XML642.467s；lint、原告警预算、新鲜发现/APK/XML/非空覆盖输入及
两隔离包清理通过，进程全部结束后才更新文档。

真实Room/DataStore/HTTP链验证Settings工作流经正式facade恢复、持久审计、无伪ACK/
同步成功及后续新编辑正常接受；真实计时段单表变化触发失效，实际TokenManager过渡
阻止迟到票据。其余工作流断点使用明确mock/有界门控，Compose在真机验证全组批准、
阻碍、陈旧、提交/重试/完成及2000节点列表末尾可达；不冒称后端联合或完整SQL容量。
成功清单SHA256 `2cb5af044fb844b81cd5cbfcbf90a8ea7c20f510324fa84ff0e3578a85e15803`；
XML `c1a6cc4693042b686e865f4617922fc85c7601fa604e13c885b35c45e16823ad`。
基于 `b2f4432`，工作流/对话框/ViewModel/问题读取blob分别为
`56f3138d70b6db18cd29e5de5ce37bddf0b56bcb`、`7fe30d94d8d6d5c5302566cb245e11457c5aedc8`、
`a34da5eb060a8bba6106cdfa24b29032701d7d5b`、`c439654607e9901924f52b5a973e781c931cc261`。
默认v4、Room17、后端、依赖、150s单项及2700s批次不变，未重跑未改长链。此结果不代替
全部消费者联合、最大实际SQL容量、产品/账户素材备份、真实后端、阶段全量/覆盖校准、
精确提交CI或正式手机/平板人工验收；没有正式APK安装/清除、v5激活、清库、部署或Docker。

### 混合工作保护、关闭数据库恢复及无关因果替代（2026-10-11，Issue #160）

恢复审计新增6项实际Room/HTTP回归：正在运行的计时、事项和已接受指标/计数历史与多个
旧审计共存；审计损坏阻止非空队列上传、修复后原4条计时及3条完成/撤销事项正常接受和
冷重放；晚期计时段/事实修改整组持久回滚；关闭数据库的完整镜像恢复保留账户绑定及
所有原队列/事实/证明；缺来源分片或错账户/设备/服务器代次拒绝。镜像只用于隔离测试夹具，
先检查WAL完成checkpoint再关闭，不能冒充产品备份API、账户素材或NAS恢复验收。

新增无关习惯A/B编辑与指标恢复共存用例复现真实生产缺陷：旧图把未选中、从未发送请求
当时没有替代行的历史观察永久冻结，后续合法因果替代因此被拒绝。只允许此类不属于
原别名的结构原请求新增自己的替代；保存的来源/依赖等正向证据仍严格核验，选中成员、
原别名、未知结果及已接受前驱不放宽。回归同时验证原来源/依赖篡改仍拒绝，原真实回执
冷重放不联网，正式BusinessSync可排空剩余计时/事项且不为本地处置请求补造ACK。

首轮 `7d239cf0700b4a4ca31a0cb45faf49b0` 因新夹具缺导入未编译；
`f35144ec8d124a159dbd20560a74e603` 完整3类72项为71 passed/1 failed：真实完成记录
更新触发器先改变队列，正确拒绝码为QUEUE_CHANGED而非夹具预期的PROTECTED_STATE_CHANGED。
纠正精确预期并保留两个保护状态反例后，完整Audit47项
`68181bdb9a764a559966e1f99f0cd520` 为46 passed/1 failed，唯一失败为上述真实因果替代缺陷。
修复后 `928b034fb19346da8e64d7ef8b1995e6` 因新增夹具误调用私有同步方法未编译；
`9544afc9d254414785416b45c74d9d1a` 编译通过，但发现另一夹具误期待仓库发出UI成功事件，
主动取消并完成清理，未当作行为通过。按实际公开契约断言正常返回、完成回调、同步时间及
原队列/回执/事实，不修改仓库接口或业务行为；失败与取消批次均不拼接为通过。

最终完整4类 `27a1f77cb50a490fa8fb1480af46db56/targeted.json`：122/122，
0失败/错误/跳过；Core47、Audit47、RecoveryStructuralLineage16、Runtime12。
根51、build31s、connected11m07s/XML644.626s，lint及原告警预算通过。
成功清单SHA256 `51abf73b079145fbc2b82279d22ec68c3a3423960cdd07df16dfc50c00fb323c`；
XML SHA256 `17eb714f47bca26c205fb7ded8e5aceeed38f068d698df95ebe1a92fdad2be1f`。
基于 `54a4c50`，生产/审计测试/数据库夹具blob分别为
`fca80aac12c71c882a99bf6bd16e9751038cdcf7`、`1ee5c84e8829e4ef478a130e19a4f5a5ddc2645d`、
`0e4d8ea00a2533f760de7a498b25b2a47f3bc975`。新鲜发现/APK/XML/非空覆盖输入及两包清理
通过；进程退出后才更新文档。受影响完整类验证不代表阶段全量、覆盖校准、真实后端联合、
精确提交CI或人工验收；没有正式APK操作、v5激活、清库、部署或Docker验证。
150s单项及2700s批次保持不变，不重复未改长链；原长链的生产校验成本及150s余量诊断
见下节，不能把本批通过视为长链性能修复或容量充足。正式入口、完整SQL容量、产品/NAS
备份及联合验收仍待完成。

### 长链只读预热去重（2026-10-11，Issue #160）

`NextStructuralCausalStore` 的初始祖先走查和后续批量预热会重复核验相同键。
批量预热现在只查询同一 `ReadOnlyProof` 尚未核验的键；存在与不存在的证明均限于
该次 SELECT-only 快照，结束/失败/取消后销毁，不跨写入、事务、HTTP 或权限变化复用。
原行编码、完整祖先/回执/领域检查、512 个摘要及其他缓存预算、超限回退均未放宽。
新增真实 Room/HTTP 三节点反例：同一 coordinator 的下一次校验必须发现原来源复活、
早期祖先回执的 BLOB 类型损坏和依赖整数损坏；失败后修复可重新校验，真实接受及冷重放
保留原身份、不增加 HTTP、不遗留队列。原32层用例及其断言保持不变。

完整5类 `dae0accf2edc429a9fec9434041620de/targeted.json`：144/144，0失败/错误/跳过；
Core47、Causal28、RecoveryStructuralLineage16、Audit41、Runtime12。
根51、build1m56s、connected12m38s/XML733.432s，lint和原告警预算通过。
原32层全部确认139.172s，完整用例139.639s；新增反例5.674s。
与此前140.926s/142.286s相比只小幅变化，不能据单次插桩运行证明稳定性能改善或
150s容量充分，更不能等同于正式App的性能。单项150s和双层批次2700s均保持不变。
不反复运行大矩阵追求耗时数字；保护历史/备份、正式恢复入口及关键联合验收仍须推进。

成功清单SHA256 `0467269366bd089a5872214397950626c45973bc91d4c3c56ff0d374748aab66`；
XML SHA256 `858556dd922c1c08bf18a00745a420f56a0f117470072931419588ba49bc9d74`。
基于 `bbe1d37`，生产/测试blob分别为 `cb4a282e44a3dad78ea50630d0f42ef5023cb0a4`、
`0ed72098a439fa130b30d3ad54324f5bc42235fd`。新鲜发现/APK/XML/非空覆盖输入及两隔离包
清理通过；进程退出后才更新文档。这是完整类定向验证，不是阶段全量、覆盖校准、真实
后端联合、精确提交CI或人工验收；没有正式APK操作、协议激活、清库或部署。

### 直接发送及迟到回调的完整终态检查（2026-10-10，Issue #160）

普通、计时和事项的直接发送、冷回执重放、空队列排空及实际HTTP返回边界加入完整审计
验证。prepare/拒绝/接受事务提交前后重验旧组，避免丢失成员并放回旧来源绕过索引检查；
全组检查不放进递归祖先读取，不缓存跨事务或HTTP的权限/证明，不把退休视作ACK。
新增5项实际Room/HTTP反例：成员丢失与来源复活、真实成功响应迟到、HTTP期间审计损坏、
接受触发器改旧组的持久回滚/原响应重试，以及损坏审计阻止空计时/事项排空报成功。
完整14类 `1012ccf048284b4b913c66e7c024f27f/targeted.json`：284/284，0失败/错误/跳过；
根51、build2m13s、connected29m04s、XML1715.859s，lint和原告警预算通过。范围为
Core47、Audit41、Causal27、Once15、Timer11、RoundOnce11、RoundTimer15、RoundOperation21、
RoundRuntime10、Runtime12、CountDay11、Restart39、ConfigImport12、OrdinaryResult12（完整Test类）。
原32层全部确认140.527s，完整用例140.926s，150s余量仍不足以宣称稳定性能保证；
单项150s、双层批次2700s、原业务规则和断言未改。此前304项结果只代表此前源码/范围。
成功清单SHA256 `c5881b8ab002ab0a05d63b716a5dccd0b66b857cf96b47deeb4c21de985b4c14`；
XML SHA256 `99dbc76c9e060293c2dcf91d3286bbd226f72b2d165031a211ee68df53d659af`。
新鲜发现、APK/报告/非空覆盖输入及两包清理通过，进程全部退出后才更新文档。
这是定向受影响矩阵，不是全局覆盖校准或全量/真实后端联合/精确提交CI/正式人工验收。
正式恢复入口、非空计时/事项与旧审计的混合保护矩阵、完整SQL容量/备份及#160余项仍待完成；
默认v4、Room17、后端及已批准布局不变，没有正式包安装/清除或部署。

### 终态消费者接入及长链期限诊断（2026-10-10，Issue #160；未完成门禁）

BusinessSync 串行协调接内部确认，完整审计分类接来源/前沿、问题读取、调度、merge、
挑战静止检查及配置替换预检；原拒绝日志保留，只有完整证明的退休项不再算待处理。
默认 v4、Room17、后端、150s 单项和 2700s 双层批次保持不变，正式恢复按钮未开放。

第一批21完整类371项 `12092149e9e849b0a71dd47dcdf23401` 为367 passed/4 failed，
0 errors/skipped，connected25m28s/XML1504.942s。两项旧夹具仍期待占位终态屏障/孤立头
可作为健康基线；另一项暴露生产 bootstrap 校验顺序错误：新挑战 metadata 写入后仍用旧
cursor 验证。将后置校验放到同一 Room 事务的 cursor 写入后，保留提交前后完整审计保护；
修正两夹具但保留原业务、来源、游标和无接受断言。第四项32层完整因果链150s超时，
实际推进31层，不是整批2700s容量不足。

来源终态检查对不存在成员先作索引查询，有成员仍严格核验原行及完整组；不缓存权限或
跨写入/HTTP的证明。合批复验14完整类294项 `ffae30e9cb0f4d929c192c356a3b5e1e`，
293 passed/1 failed，0 errors/skipped，build2m28s、connected21m/XML1232.507s。
前三项已修复，但32层仍150s超时，本次30层在144.569s确认；这证明上述优化尚不足，
不能称294项通过，也不能把已通过部分拼接为全量门禁。

为定位热点仅在原长链加临时10ms采样，不改32层/最终断言或150s上限，再运行完整因果类。
`efa86ed6b6004dc2bafb1e3947df904f` 25/25、0 failure/error/skipped；build24s、
connected4m19s、XML235.691s。32层实际确认在144.463s结束，XML含生命周期145.279s。
这是采样诊断结果，不能据此宣称普通运行已稳定通过或将采样耗时当成准确未插桩性能。
采样文件6,000,343字节，ART v3/dual clock、391,269条记录，无溢出；逐线程栈还原无
不匹配事件。样本热点是生产 resolve/warmAncestry/auditReplacement、SQL原行哈希和
JSON校验，夹具没有固定延时/模拟数据库/额外重试；仍有JaCoCo/采样及真机状态影响。
结论是合法压力链的校验开销偏高且150s余量不足，并非已证明的测试逻辑错误或挂起。
不能仅延长整批容量冒充性能修复，也不因该采样通过立刻放宽单项门禁；继续评估热点
的无语义变化优化及单项容量，不能把一次临界通过当成稳定余量。

诊断清单 SHA256 `7be5a14364688906de866a7149b827137ad0c118092a451447bacb4536f8c79b`；
XML `b931c7283611df89d966a5497d1cd6151542d8b2917da5d245de2edf5caf2f6c`；trace
`ffce2bbecfb2121f175b2ad89bfd8eb68bc99e53caf74a7bf1279a3cf8e8a537`。
前两失败原XML分别保留在后续运行的 prior-results；不沿用为当前通过证据。每批根51、
构建/lint/原告警预算均通过。进程退出、两隔离包卸载后已撤去临时采样，不提交追踪代码
或二进制；无正式APK安装/清库/部署。正式UI、完整容量/保护历史/备份、后端联合、阶段
全量及精确提交CI/人工验收仍待完成，#160保持未完成。

随后只优化原行哈希的输入批处理：每行最多4KiB私有缓冲，保持原表名/列名、SQLite类型、
长度前缀、大小端、值和SHA256编码，不缓存SQL状态或权限，不省略整组/原来源验证。
保留逐列取消检查，并在缓冲提交时检查取消。新增两条独立旧编码对照回归，覆盖缓冲边界、
Unicode/NUL、正负整数及真实来源、blob发送、接受和替代证明，未降低原压力断言。
撤去临时采样后的 `3d19d46fb36049d1ab5ecc7de455f137/targeted.json`：15完整类304/304，
0 failure/error/skipped，根51、build2m20s、connected20m38s、XML1209.936s；lint及原告警
预算通过。32层全部确认用时141.773s，XML完整用例142.286s，距150s仅7.714s（约5.1%）。
这证明当前源码的本批通过，但没有证明稳定性能或与旧运行的严格因果提升，不能宣称
150s余量充分；生产重复证明开销与单项容量须分别评估，不反复全矩阵碰运气。
成功清单SHA256 `5ee1fe21e11e4b8a9474233e1deaba26ad3a57e8900ce09afdb08858aa45bf8f`；
XML SHA256 `4290815206f4c23f0f82022e5d53d7ecd737b0d20646cadb906737118559e838`。
新鲜发现/XML/非空覆盖输入及两个隔离包清理通过；验证进程全部退出后才更新本文。
这是受影响矩阵定向验证，不是全局覆盖校准、全量/真实后端联合或正式人工验收；正式UI、
完整容量/保护历史/备份、精确提交CI及#160余项仍未完成。单项150s和批次2700s均未调整。

### 恢复确认的内部原子写入（2026-10-10，Issue #160）

以实际 `NextSyncRuntime`/Room 确认参与者替代审计测试的手工写入夹具。真实编辑、HTTP
永久拒绝和原队列保持，显式整组选取、陈旧图/私有投影、未知结果、权限/设备变化、原
保留指标/关联/计划 ID 恢复、纯本地创建移除、合法名称排列、完整冷审计及重复确认不
覆盖后续本地显示均验证。原事实、轮次、游标/成功状态和接受日志不生成或改写。
真实延迟外键最终 COMMIT 失败、提交前取消、晚期保护状态突变全部回滚，可冷重开原
身份重试；故障写连接必须先关闭，不能拿旧 WAL 读取冒充持久回滚证据。

`a28c685f6032458abb46cfd784b835e9` 构建完成后因新增 SQL 参数数组类型推断告警未通过
告警预算，未进入行为测试；明确参数类型后无新增告警。`501755eaface43249e9c463f26a242c4`
发现新增夹具误用不存在 DAO 方法后主动 SIGINT 取消并清理，未当作通过。
首轮完整三类53项 `0e13fa92650b48dfaad12512f42c5963` 为51 passed/2 failed/0 skipped，
XML246.722s、connected4m34s：两项均为新增夹具（设备实际先拒绝挑战上下文、COMMIT
故障后未先关闭写连接）。生产源码未改；两个相邻完整类依赖图15/运行时12均无失败，
原完整失败 XML 保留在下一运行 `prior-results`，不拼接为成功的53项批次。

夹具修正后仅重验受影响完整审计类26/26，0 failure/error/skipped；
`e30c6ab4a3494ea59987d44f424b22ff/targeted.json`，connected3m49s、XML203.314s，
最长21.715s。成功清单 SHA256 `a250a1e4b9d1c1522748a5a1b44e2206369dec27072d88b8584c09f7ee6a8aa1`；
`targeted-results/TEST-MI 6 - 15-_app-.xml` SHA256
`457f98e21531b0ae0902909a455fcd731af252b8272750e041de1c923d0ad075` 与清单匹配。
根工具51、实际构建/lint/未改告警预算通过，授权 MI6/API35 隔离 testbed 两包清理且所有
验证进程退出后才更新文档。仍用150s单项/2700s双层批次，不重跑未改长导入/挑战矩阵。
正式 BusinessSync 协调、全部终态消费者、SQL 容量/备份、后端联合、阶段全量、精确提交
CI 和正式手机/平板验收仍未完成；没有启用恢复按钮/v5、安装正式 APK 或清库/部署。

### 新指标/关联删除的保留与消费者（2026-10-10，Issue #160）

正式 typed v5 指标删除、解绑及习惯关联编辑保留原行/记录与精确来源，只有真实 ACK 才释放。
覆盖隐藏选择/详情权限、陈旧写入、原草稿保留/取消、较早记录及关联 ACK 屏障、受控版本
替代、最终延迟外键 COMMIT 回滚、丢响应/冷重开/原字节重放、恢复同 ID/完整基线和名字冲突。
真实 ACK 后可新建关联；已成功输入精确重试、新输入拒绝与独立账户检查分别验证。

早期 `49e3c199fcbd44cba7227aa42229f55d` / `8566807f83fd42ae80c4c082b467356f`
因队列构造漏必需身份参数构建失败；补齐真实生成身份及测试参数，未执行行为测试。
196项 `ebb187c2d700460f96ae007a2c78e0ce` 为190 passed/6 failed，XML776.141s；
失败为无变化编辑、无变化关联更新、plain/round 夹具混用及把身份查询误算为业务发送。
修正夹具后合批核验新的消费者边界，206项 `caaf8065ddf74ebf9c5abe14ae04cead`
为205 passed/1 failed，connected13m45s、XML802.454s。唯一失败是取消测试 DAO 漏新查询
模拟值；其余12完整类198项均无失败，最长32层结构项120.498s，没有容量超时。

消费者14类161项 `014a59d9e5894b5fba4aec6cd1dba958` 在115项后因旧设置页模拟
SyncManager 漏 problemChanges 而崩溃；114 passed/1 failed，XML312.601s，未执行余项。
其中 DAO7/6、提示14、Habit22/Metric10、导出13、替换预览13、创建12、轮次写入13
九个完整类110项无失败且源码未再改变，不重复执行或声称161项通过。
补齐设置夹具后六类60项 `d7ed3744ff1c4c6e97cbccc7c756ef75` 为59 passed/1 failed，
connected8m9s、XML465.545s：设置16、配置取消/导出8、习惯编辑12/详情7全部无失败；
计时夹具仍假定未确认解绑可立即重新关联。保留所有计时/指标/幂等/账户断言，区分成功
输入重试与新输入，并在真实 HTTP 链验证删除 ACK 后的新关联，不放宽生产门禁或伪造 ACK。
`2ebe6c3286e740888b1c8a008daeefd9` 因调整后夹具混淆已提交与新提交主动取消，不算通过。

最后完整 `NextMetricDeletionWorkflowTest`9 / `TimerServicePersistenceTest`8，17/17
passed，0 failure/error/skipped，`752edd52439d45118f06a70849c3f9b5/targeted.json`；
build23s、connected6m49s、XML387.899s，最长计时80.956s。结果清单 SHA256 为
`1f121d38137ceeda04bf69db40c95b4fb8e1d651b535bb2bf65e4430a67db32e`，XML摘要已核对。
失败与取消日志及原XML在各运行/随后运行的 prior-results 保留，不能拼接为全量通过。

生产保留/MetricDao/LinkDao/producer/因果/投影与两测试最终 blob 依次为
`d33df100b785a090a236d0cbc212a91b4f01292b`、`b4869be4d8e738b116844e0ff8702eb5b78ef8e8`、
`d59e5fe1d5f02c44709d86c54a8a3154da934973`、`1300963229d4ac0e517c67fc369778c8bef07951`、
`b823018a769094cdccae2e91536b97aab3226642`、`b364712a85a81afe34e411f4e191a5e8f031fe40`、
`1545c0f37d13f13885896dcf422e9bd1a31f5ba3`、`16a1900ed22f14f3840c7e268dafa78c5861be8f`。
根51/build/lint/原告警预算、最后APK/发现/XML/非空新覆盖输入与两包清理通过；150s单项、
2700s双层批次未再修改。全部进程退出后才更新文档；不重复未变长导入/重新挑战矩阵。
正式恢复原子确认/退休/全部终态消费者、SQL容量/备份、联合后端/全量/精确提交CI及人工
手机/平板/外网/NAS/Docker未验证；未安装正式包、清库或部署，默认v4和Room17不变。

### 普通结构审计读取与投影规划（2026-10-10，Issue #160；内部步骤）

新增严格清单/完整原影子及投影前后证明；实际源行、发送与永久拒绝来自生产编辑和
真实 loopback HTTP。审计创建及本地投影写入是明确的隔离测试夹具，不是正式恢复 API。
覆盖精确成员/正文集、冷重开、原来源/别名/真实接受前驱、原始 SQL 类型、完整基线、
重算摘要仍错误的收据/替代/投影、权限设备变化、取消及旧读取不重写后来本地显示。
三个结构类型保存全列并领域验证；未接受创建只读规划移除，不补造墓碑/ACK/游标。

首次 `e19f76a63fd74bc2a89535db68d50e0e` 因新方法缺少 suspend 构建失败；
`9a3384e8b5cf4746a3e86f5aee8c797a` 新夹具漏领域导入，未执行行为测试；
`d67865715f3a44aaba82efc0066ed7d9` 构建成功但拒绝新交集类型推断告警。
修正声明/导入及显式数组类型，不提高告警预算或测试期限。

授权 MI6/API35 六完整类125项执行（`627d22b4afa745e393a049ffad28376d`）：124 passed、
1 failed、0 skipped，connected7m，XML392.355s；失败为新夹具随机 dropLast 可能删掉根，
在清单构造时正确拒绝而未进入预期读取反例。此批仍是失败，没有成功清单。
生产源码和其余五类不变，仅夹具明确删除非根成员；完整 `NextRecoveryAuditStoreTest`
15/15 通过，`afefb6e6c8544b71ac2eeb0cf3d5729c/targeted.json`，build21s、connected2m11s、
XML109.605s，0 failure/error/skipped。失败125项完整XML和运行器日志保留在此运行
`prior-results`；其中 Core47、捕获前沿20、图15、正文12、结构链16均无失败且未改源码，
不重复这110项，也不把两次运行拼接为125项/全量门禁成功。

最终清单/审计/投影/图/正文/SQL/因果及新测试blob依次为
`5398f11dbfedf4fd68d62e24c631577ab57512fb`、`46cd1bf057dde54b7b185d644b2410992ea238aa`、
`7ac7a8c0818a6c5383dad681f0997b5f1ce586be`、`a11c1783c32eeab61d7b6d23dee9ca29fdb1e8f7`、
`ae261a18cb35ca89a8bf4d1e71f740434ef8202b`、`e13a1892505249d6c6c391326e5c3a611902bd91`、
`0ce464d51718ff22c5d547e53fa95134846aec2c`、`811e2f48f87a8b782f2890e00388762eac9ecb65`。
根51、构建/lint/原告警预算、APK/实际发现/XML/新覆盖输入及隔离包清理通过；进程退出
后才编辑文档。仍用150s单项/2700s双层批次；未重跑未变长配置替换/重新挑战。
未验证正式确认/最终COMMIT/全部消费者/删除原行保留/完整SQL容量/备份恢复、联合后端、
全量校准/精确提交CI、正式手机/平板/外网/NAS/Docker；不安装正式包或清库/部署/合并。
恢复按钮未开放，默认v4、Room17、布局和业务规则不变，#160未完成。

### 恢复依赖的持久证明索引（2026-10-10，Issue #160）

内部只读索引接完整来源/真实收据、逻辑替代、当前实体屏障、首条计数/计时配置、撤销/事项CAS、
重新挑战和导入阶段；不开放确认、退休或投影写入。最终相关源码固定后，授权MI6/API35的
两个独立android-targeted批次均0 failure/error/skipped：

- 捕获前沿20、结构链16、轮次事项11、轮次计时15、计数轮次消费者11，73/73；
  `a345cddd9ec641d2829ee054d23ec143/targeted.json`，build2m29s、connected7m14s、XML406.509s。
- 配置替换18、重新挑战39，57/57；`66b29effce114ef68cd400d24184475e/targeted.json`，
  build1m13s、connected28m8s、XML1661.095s。两类用例分别1160.099s和498.810s；
  最长六阶段项145.875s，原单项150s不变。实际整批超过原1500s，容量两层已独立改为2700s。

覆盖真实拒绝/实际接受后无队列、只读/权限修订、冷重开、撤销真实目标、事项独立CAS、
孤立审计拒绝、计时实际接受前缀及摘要合法但相邻策略不一致、部分导入已接受后只读预览。
此前中间源码六类117/117通过（`1e235567a4ad4ddf9fe30763a915f13c`，build3m13s、connected6m10s）；
其中图算法15/Core47/计数日11的源码和测试未再修改，其余范围由上述新完整类结果取代。
129项1500s取消仅完成70项，不算通过；容量诊断及原始日志位置见下文期限说明。
不能拼接这些批次为全量门禁；纯30,000证明节点/10,000待处理图测试也不是实际SQLite最大图吞吐。

根51、构建/lint/原告警预算、APK一致性、实际发现/XML/新鲜覆盖率输入及两包清理通过；
最终索引/timer/Core/图/前沿blob依次为`87f315f45ebf606944c82a787f933f074f71f367`、
`e6a98366492198cdf6139b2a7b1b9ba856349bb3`、`26980b49c26f66252d3ae1e0400128108701724f`、
`7c3ce198fe598b248915bc7c7b9ce37297b97e94`、`ab85a7921ae54b752e1296a185153c31c8d7dd9b`。
计时/配置测试blob为`a24a3119f2946d16c8b7ce08f2c3c3d68210ce4d`、`78199b506bc27402132704baff6a045051bba4f7`。
wrapper/Gradle退出及隔离包卸载后才编辑文档。全局覆盖校准/联合后端/全量/精确提交CI、
正式手机/平板/外网/NAS/Docker未执行；无正式APK安装、清库、部署或合并。
完整终态读取、原子投影/确认、全部消费者和正式恢复UI仍待接入，#160未完成。

### 配置替换的非空历史与生产路由验证（2026-10-10，Issue #160）

本批仅新增回归用例，不修改业务实现、协议默认、数据库、依赖或已确认 UI。
后端新增 test_v5_config_replacement 完整模块7项：JWT/API token 下各3项，以及独立
Alembic SQLite、实际生产配置和 Uvicorn/TCP 的完整替换链1项。实际 sync 路由创建目标、
打卡、正/倒计数、正/倒计时、一次性事项、指标/关联；计时只通过 start/pause/resume/stop
完整命令生成一分钟结果。冻结六阶段原删除/创建身份，逐阶段接受及精确重放；新事项未完成，
新 bootstrap 不继承历史，旧 append-only changes 仍保留原事实。另验证提前同名创建拒绝、
拒绝结果原身份重放、已删除父节点的新事实拒绝，以及旧删除已成功后新创建最终 COMMIT
故障仅回滚该请求、同一原创建身份恢复。真实 TCP 使用独立连接核对响应后的持久结果。

首轮新模块为4 passed/3 failed，8.94s；两项误把既有 ENTITY_DELETED 期待为
ACTIVITY_NOT_FOUND，另一项使用错误指标表名 metrics。修正为实际契约与 tracked_metrics，
不改生产拒绝或存储。复验新模块及完整 test_v5_production_sync、test_http_commit_boundary、
test_jwt_runtime_server，共125 passed，0 failed/skipped，101.93s；warning 插件为
1 observed/1 allowed，没有放宽预算。Python3.12/uv frozen、全库 Ruff/format 与 mypy242文件通过。

Android 在原 NextConfigReplacementRepositoryTest 增加一个合批非空历史用例，通过实际
HabitRepository/MetricRepository 生成打卡、正/倒计数和指标记录，再经真实 loopback HTTP
接受原请求。暂存后旧打卡/计数保留至原删除 ACK；冷重开后旧投影及 count_days 清除。
实际 NextSyncRuntime 拉取原历史事实、旧关联和明确类型化的未见历史指标夹具；父对象
已接受 tombstone 时只保留影子，不重建业务；删除该父证明时整页回滚且游标不推进，恢复
原证明后冷重试成功。原 origin/acceptance/冻结字节保留，新身份无旧事实，新事项仍未完成。

授权 MI6/API35 的 android-targeted 完整类18/18 passed，0失败/错误/跳过，
`a2d87ccb6d6d4d619d5f3f6c6adb14bf/targeted.json`；build30s、connected19m46s/XML1159.552s。
新非空历史用例69.301s，最长既有六阶段冷重放146.679s，仍接近150s边界；不据此声称最大图性能通过。
实际发现/XML身份、APK一致性、新非空覆盖输入与两测试包清理通过，包装及 Gradle 退出后
才编辑文档。原150s单项/1500s任务期限不变，只执行受影响完整类，不重复之前240项。

这证明两端各自的生产路由/消费者与非空历史回归，不是 Android 直接连接真实后端的全消费者
联合验收。Android 该新增用例未造计时结果，也未补旧事项完成历史；相应实际组合仍留给
正式接入后的联合矩阵。全量门禁/覆盖校准、正式 SAF/恢复/存储错误 UI、显式主题安装选择、
Worker/v5联合启用、最大图吞吐及人工/平板/外网/NAS/Docker未执行；没有正式 APK 安装、
清库、部署或合并。后续优先接正式配置文件入口及恢复进度，不再以重复基础验证代替接入。

### 配置实际非空替换与原操作 ACK 屏障（2026-10-10，Issue #160）

内部 confirmReplacement/resume 接原账户、物理 Room/DataStore、素材控制器、creator/producer
和逐项真实 HTTP/ACK。确认先保存旧删除 ID/revision/hash 与新身份及六阶段计划；本地业务、
原来源与收据同事务，真实 ACK 放行后续阶段/原组完成。Room16、后端/协议线格式、依赖、
默认 v4 和 Gemini 手机/平板 UI 不变，正式设置/恢复交互仍未开放。

执行均为授权 MI6/API35 的 android-targeted 完整类，150s/1500s 不变。真实失败分开记录：

- 首轮16完整类240项为227通过/13失败，0 errors/skipped；
  `3fbb3523919943aaa1e7c16427ff6458`，build2m32s、connected17m40s/XML1033.665s。
  13项在新增替换类：同名夹具把计划 title 误写为 name，以及目标夹具误用计数 target10；
  不是已通过替换链。其余15完整类227项通过，覆盖导入/导出/预检、Core、计数、事项、删除、
  轮次目标/事项/操作/计时、因果、计时发送/开始顺序和启用屏障。
- 修正夹具并补 HTTP/原组绑定/调度/提交故障后，3完整类38项为25通过/13失败，
  `2c79dbd974484cceaf74a2b60bd37e0d`，build1m45s、connected6m56s/XML394.642s。
  两个既有 Runtime 类22项通过；新类3通过/13失败。12项是新生产接入错误：通用请求 SQL
  白名单不包含导入表；另1项暴露事务内读取日志前缺少副本预核查。改为严格有界日志头指纹，
  不扩大全局表白名单；事务内先核对实际账户/副本，再读取或写入日志。
- 上述修正后的3完整类41项为29通过/12失败，
  `ee158307cae14abd86181dd59297b55d`，build1m23s、connected11m19s/XML656.076s。
  导入12与预检13完整通过；新类4通过/12失败，均为新屏障误用不允许指标删除的结构祖先解析。
  仅为替换收据证明支持原指标删除，祖先/rebase 准入不改，保留完整 envelope/typed ACK 校验。
- 扩展并补有效 hash/无效指标 tombstone 反例后，3完整类89项为88通过/1失败，
  `68eec99ac497499d89aeddaa65b94036`，build1m44s、connected22m58s/XML1353.796s。
  NextCoreRequestStoreTest47、NextStructuralCausalStoreTest25完整通过；新增替换类16通过/1失败。
  唯一失败是新调度夹具监听 /sync/pull，但实际读取为 /sync/changes；没有修改生产路径。

每批均先确认 wrapper/Gradle 与两测试包退出，才编辑源码；未为小修重复240项或未改计时/素材
全量。最后仅修正新夹具路径及对应断言，完整 NextConfigReplacementRepositoryTest17/17通过，
0失败/错误/跳过；`04a8f07fbff34e4289add8660940da3c/targeted.json`，build19s、
connected18m28s/XML1083.834s。前批 XML 保留在最终 prior-results；这些分批证据不能拼成
89/106项最终成功或 Android 全量门禁。六阶段冷重放用例最终146.613s，前批150.495s含
生命周期开销；配置的 runner150000ms 未改，耗时接近边界，不代表最大图性能已验证。

新17项验证原删除身份先于文件、冷恢复精确新对象/关联主键/事项未完成且不自动换包、直接
发送不能绕过六阶段、HTTP响应丢失同冻结字节重试、原组晚回调/后续组缓存重放、队列消失/
影子/dead letter不是ACK、确认后新事实拒绝覆盖、文件/业务/晚来源/最终COMMIT失败、prepared
取消保留已声明素材、ZIP/块损坏、重新认证/只读/设备/副本拒绝、HTTP期间及ACK事务内前驱
证据变化、有效hash配无效指标删除、最后ACK/终态日志同事务回滚、真实Runtime删除/创建/
changes拉取、空到空结束和已接受挑战档位的子删除frontier/新初始创建。
COMMIT故障先关闭实际故障连接、冷重开再读取持久结果，不用旧写连接/WAL冒充回滚。

HTTP为实际loopback Socket/NextSyncHttp与原ACK消费者，服务端响应是明确类型化夹具，不是
真实后端SQL联合；挑战测试调用实际bootstrap合并消费者，不声称fixture是后端HTTP bootstrap。
原有非空历史组合与服务器长期旧事实拉取、正式SAF/恢复/存储错误UI、主题安装选择、Worker/
全消费者v5联合、最大图吞吐仍待验证。10000只为原来源审计准入，network2MiB超限在确认写入
前拒绝，不声称最大文件都能在一个替换事务内导入。

最终root51/build/lint/告警、APK一致性/实际发现/XML/新非空覆盖输入及测试包清理门禁通过。
全局覆盖校准、Android/后端SQL全量、正式UI/桌面/平板/人工/外网/NAS/Docker未执行；无正式
APK安装/清除、清库、部署或合并。#160保持未完成，下一批接正式设置/文件恢复及显式主题选择。

### 配置非空替换的只读预检与过期复核（2026-10-09，Issue #160）

NextConfigImportRepository 新增 previewReplacement/recheckReplacement，经原账户协调锁、
Room 和实际认证/副本/权限检查读取破坏性替换数量、阻碍及完整本地值/类型指纹。
未启用非空 confirm；无 Room schema、默认 v4、HTTP/后端、依赖或已确认 UI 改动。
预检不会分配身份、安装文件、写业务/日志/outbox/偏好或请求小组件刷新；影子及预检
不是旧对象删除的真实 ACK，不能据 eligible 接管/清空副本。

首轮完整8类135项为134 passed、1 failed、0 errors/skipped，证据
`ac970ae4596a469da3dab51ee55f8bdc`，build2m10s、connected6m19s/XML356.226s。
唯一失败为新增指标编辑夹具未提供现有真实编辑票据，正确遭 OBJECT_EDIT_TICKET_REQUIRED
拒绝；不放宽生产编辑授权。其余7完整类124项通过：NextConfigImportRepositoryTest、
NextConfigExportRepositoryTest、NextStructureMapperTest、NextPlanDeletionWorkflowTest、
NextCoreRequestStoreTest、ProtocolNextActivationBarrierTest、OneTimeLocalIntentStoreTest。

实际 wrapper/Gradle 及两测试包退出后，修正新夹具使用原 getMetricForEditing 票据；
合批审查新预检：仅 unresolved/未知冲突状态阻止，resolved 收据保留；分页首边界不再
使用 Long.MIN_VALUE 哨兵，避免遗漏该合法 SQLite 隐式 rowid，补对应值变化测试。
改动只在新预检及其用例，不改旧导入/导出/删除/发送实现，故完整复验新增类，不重跑
不调用该新路径的124项。最终 NextConfigReplacementPreviewTest13/13 passed，0失败/错误/
跳过，`1e3161c9bbda44dda68141ec2b889e06/targeted.json`，build1m34s、connected2m14s/XML111.272s。
首轮失败XML保留在最终 prior-results；不得拼为137项最终成功或 Android 全量。

真实 Room、DataStore、原创建/编辑/事实 producer、实际 loopback HTTP 及原 ACK 消费者
验证非空目标/习惯/事项/指标/关联数量、只读全表不变、冷重开、缺检查点/未确认结构、
待同步及 dead letter、运行计时、pending/saved 指标输入、resolved/unresolved 冲突、
事实变更及130条历史跨页同数量值变化、重新认证/只读/设备/副本拒绝、旧对象/坏关联/
原 SQL 类型/影子 hash 和过大保留行拒绝，无修复或清库。检查点/冲突状态为明确隔离
存储夹具，不冒称真实后端 bootstrap/冲突联合。修改最低 rowid 的保留收据后，指纹
必须变化；这只证明值/类型绑定，不证明该损坏收据本身有效。队列10000边界/溢出是
标量准入检查，不声称完整最大配置替换容量。正式 confirm 对非空副本仍明确拒绝。

root51/build/lint/告警、APK/实际发现/XML/新非空覆盖输入及两测试包清理门禁通过；
全局覆盖校准、Android/后端 SQL 全量、正式设置/系统提供者、桌面/平板/人工/外网/
NAS/Docker 未执行。未重复未变长计时/最大素材，不改150s/1500s，不安装正式APK、
清库、部署或合并。稳定删除映射、原子替换/真实ACK屏障、正式恢复交互/主题安装/
设置页及v5联合仍未完成，#160继续进行。

### 配置持久确认与空副本真实导入（2026-10-09，Issue #160）

NextConfigImportRepository/Store 接真实账户、素材控制器、原 creator/producer 与 Room 16：
预览只读，确认先保存映射，随后安装真实文件，再原子提交业务、原创建请求与本地收据；
冷重开查询 prepared 身份、重选同一冻结 ZIP 精确恢复/取消。仅 empty_replica，不实现非空
替换或正式设置页，不改变默认 v4/HTTP、后端、依赖或已确认手机/平板 UI。

Room15→16 两张空表；schema1–15未改写，全部30个旧实体与schema15逐项相等。追加schema16
identity `267d74a4ef2cc6e97696a0035789dc9d`，32实体。旧升级夹具只更新最终版本/identity 和
新增表的 DDL 比较范围，冻结源、完整旧行、失败回滚断言保留。新4项完整迁移类验证真实15源、
冷重开、旧字节/DDL、空表、占表/身份拒绝、最终校验失败后整体回滚及精确重试。

首轮 `10403741f0374d198dbb95fdb9007fe8` 构建失败，未执行行为：新测试辅助函数与父夹具
重名；新 ApplicationContext 参数也有注解目标警告。实际 wrapper/Gradle/两测试包退出后，
合批重命名及显式 @param，并补取消/冷启动查询用例，不调整警告预算。
随后22完整类176项：175 passed、1 failed、0 errors/skipped，证据
`878dfdf26a0c471ba587ee3c6141c50f`，build2m45s、connected6m38s/XML373.915s。
完整矩阵为所有旧/新增迁移类、HabitDatabaseBaselineTest、RoomUpgradeCompatibilityTest、
NextConfigImportRepositoryTest12、ProtocolNextActivationBarrierTest16、NextObjectCreationTest、
NextRoundOperationStoreTest、NextCoreRequestStoreTest。其余21完整类164项通过。

唯一失败在新最终COMMIT故障后的验证读取：Android原生故障写连接仍有未提交事务，夹具
漏掉既有故障矩阵要求的先关闭/冷重开，不能借旧写连接或WAL读证明持久回滚。
生产源码未变；完整退出后仅修正新夹具的关闭/重开顺序，并加强首个异常必须为实际
SQLiteConstraintException。完整 NextConfigImportRepositoryTest12/12通过，0失败/错误/跳过，
证据 `0a3c157f71584c678cd128805e99ee63/targeted.json`，build21s、connected2m08s/XML104.609s。
原176项失败XML保留该次prior-results，不拼接为176项最终门禁或Android全量。

真实账户/Room/文件证明确认前无分配写入、持久后再安装、发现prepared、重复确认拒绝、
稳定新对象/素材/创建操作、实际主键关联、未完成事项/无事实/无计时结果、不自动选包/主题；
文件、业务、晚期原来源及最终COMMIT故障不冒报成功，冷重开保持原映射与真实已安装素材。
实际暂停文件read证明不持有账户/业务锁；取消等待真实IO收尾，日志可发现并精确恢复。
只读/旧预览/另一账户或设备拒绝、同账户重新认证显式恢复、源变化/坏块/gap/原来源损坏拒绝，
真实400目标映射跨64KiB分块重开，不将其称为最大业务容量证明。完整旧协议11入口包括
只有prepared、损坏头或孤儿块时仍拒绝，隔离账户清理包含两表。
挑战测试通过原真实检查点存储建立已接受空档位及原round producer，保存初始来源，
不伪造远端birth/ACK，也不是实际后端bootstrap联合。显式取消仅删prepared，不清理素材。

root51/build/lint/警告、发现/APK/XML/非空新覆盖输入及两包清理通过。仅所选完整矩阵；
未重复未变长计时/最大素材类、全局覆盖校准、Android/后端SQL全量、正式UI/Widget host、
人工/平板/外网/NAS或Docker；150s/1500s不变。正式非空替换/删除ACK屏障、来源恢复交互、
存储故障提示、主题安装、设置入口及v5联合仍待完成。无正式APK安装/清除、清库、部署或合并。

### 配置新身份构造与真实素材复制（2026-10-09，Issue #160）

NextConfigImportPlan 接冻结 v2 输入与目标绑定分配，完整构造新业务/素材/主题及创建操作身份。
AccountIconImport/唯一素材所有者/控制器复用实际安装和传输日志；不新增业务导入日志、替换
事务或正式设置页，不改变默认 v4、Room schema、HTTP、后端、依赖或既有手机/平板 UI。

首轮完整七类72项：71 passed、1 failed、0 errors/skipped，证据
`ac93134b0a9d4e829e7cef97fa09aa66`，build2m33s、connected3m19s/XML173.764s。
失败仅为新只读夹具预期 ICON_ACCESS_DENIED，而原授权层正确返回 ICON_DECLARATION_DENIED。
其余六个完整类37项通过：新计划7、真实构造2、NextConfigMapper7、ConfigBundleOutput7、
ThemeConfigContract6、NextObjectCreation8。生产源码此后未改；实际 wrapper/Gradle/测试包退出
后仅修正该断言，按风险单独复验完整 AccountIconImportTest35/35 passed，0失败/错误/跳过。
证据 `c65307a3a3894433b136184058de9fd3/targeted.json`，build18s、connected2m40s/XML136.041s；
root51/build/lint/警告、APK/发现/XML/非空新覆盖输入与两包清理通过。失败 XML 保留于该次
prior-results，不将两次结果拼为72项最终完整门禁或 Android 全量。

实际原生 ZIP/PNG/SVG 验证完整模式/目标窗口/锚点/指标/关联、新身份及引用替换、角色/颜色/
用途/主题色板保留、严格分配 JSON、源变化和坏映射拒绝、时区独立及不可变集合。
真实账户库/文件验证全部明暗字节、新授权身份、只读/旧会话/目标变更拒绝、失败与精确重试、
素材冷重开和选包不变。新业务构造使用真实控制器、原 creator/producer、Room/outbox/
原来源事务，验证保存的创建操作 ID、业务回滚、保持已安装素材、业务重开及事项未完成。
这是构造接入证明，测试 participant 不冒充持久导入服务；分配序列化回读不是业务日志或
整个进程死亡恢复。没有自动安装/应用主题或测试正式替换/新协议联合。
完整受影响素材导入类保留最大128素材实际文件用例和全部异常断言，不改150s/1500s。
未执行其他未变长计时、全局覆盖校准、Android/后端SQL全量或人工/平板/外网/NAS。
稳定业务导入日志、替换及依赖恢复、正式设置页和联合启用仍待完成；无正式APK安装/清除、
清库、部署、Docker或自动合并。

### 配置导出的业务事务快照与当前事项（2026-10-09，Issue #160）

新增内部 NextConfigExportRepository：真实账户/Room 快照 → 原事项队列投影 → typed 映射
→ 账户素材字节 → 冻结 v2 包。只读业务路径，无迁移、后端、HTTP、依赖、默认 v4 或 UI 改动。
设置页旧 schemaVersion=1 尚未替换，不宣称正式入口、导入恢复或新协议联合完成。

初次 `9ad3da031fef4c66985be38fe83de590` 在构建后被原编译警告门禁拒绝：两个新损坏
存储夹具的混合 SQL 参数数组触发 Kotlin 交叉类型推断警告。未执行行为，原日志保留。
等待实际 wrapper/Gradle 和测试包均退出后，仅将两处数组显式声明为 `Array<Any>`；
不扩大警告预算或改生产源码。随后完整九类81/81 passed，0 failures/errors/skipped，
证据 `2f7475ca74144ef7af4df252b2c11631/targeted.json`，build16s、connected3m42s。
完整类：NextConfigExportRepositoryTest(13)、NextConfigMapperTest(7)、AccountConfigExportTest(11)、
ConfigBundleOutputTest(7)、OneTimeLocalIntentStoreTest(13)、OneTimeWorkflowTest(8)、
NextPlanDeletionWorkflowTest(7)、NextRoundOneTimeStoreTest(9)、ThemeConfigContractTest(6)。
root51、构建/lint/警告、APK/发现/XML/非空新覆盖输入和两个 testbed 包清理门禁通过。

真实 Room/DataStore/认证、创建/编辑/保留删除、离线事项完成/撤销链及原 HTTP ACK 消费者
验证默认完成排除、显式模板、确认头与当前投影差异、冷重开、同名新身份和关联排除；
完整父子/目标/计数/计时定义、指标聚合及非活动关联不丢失。损坏链接、旧行、跨副本游标、
原 SQL 类型、删除来源与挑战检查点明确拒绝，比较全部业务持久表证明无修复/队列消费。
挑战用例通过实际共享检查点存储建立合法空侧表，不冒称真实服务器 bootstrap 联合验收。
真实图标文件 read 的有界暂停证明业务编辑不被 I/O 锁阻塞、捕获点定义不混入后来的编辑，
登录晚到、只读授权、同代次刷新、取消 join/租约释放保持。主题须显式选择且不自动应用。

仅所选完整矩阵，不执行全局覆盖校准、不称 Android 全量或后端 SQL/人工通过。
未重复未变长计时/容量，不改150s/1500s；无正式 APK 安装/清除、部署或 Docker。
稳定导入新身份、安装/替换日志、依赖同步、正式设置页及 v5/Worker/全部消费者联合，
完整自动化及用户/桌面/平板/外网/NAS 验收仍待完成。

### 配置导出的账户素材依赖与真实文件链（2026-10-09，Issue #160）

新增 AccountConfigExport、账户素材库的一次事务依赖快照及控制器内部准备/短发布接口。
范围是素材所有权、当前角色映射/固定引用、真实私有文件与冻结 v2 输出，不读取业务数据库，
不改变现有设置页、schema、HTTP、后端、依赖、默认 v4 或 UI。

初次 `353b6f63e3ff486a82c8046483911f80` 在构建期间主动取消：审查发现两个新夹具缩小
对象范围后保留未使用 unresolved 角色，不符合原契约。取消拥有的 Python 进程、等待
wrapper/实际子进程和两个 testbed 包退出后才合批修正；未执行行为，不作为成功证据。
最终完整五类 AccountConfigExportTest、AccountIconRepositoryTest、AccountIconStoreTest、
AccountIconSelectionTest、ConfigBundleOutputTest 共90/90 passed、0 failures/errors/skipped，
证据 `e4f66c93ef934112927cb200eff06d41/targeted.json`，build2m02s、connected2m09s。
root51、构建/lint/警告、APK/发现/XML/新覆盖输入与两个测试包清理门禁通过。

11 项新增用例使用真实 Room/DataStore、认证/设备/副本、选包和安装收据、Android 私有文件及
PNG/SVG/ZIP 校验；只在真实系统读调用处加计数或有界暂停，不用模拟仓库替代所有权证明。
验证固定素材来自选包之外、精确使用闭包/明暗字节、hash 去重但每个资产身份都须授权、
缺角色不读取占位图、未就绪/丢失/损坏拒绝、事项用途与清单变化拒绝、不可变快照及预算，
账户/重新认证/设备/权限/副本的晚到结果、只读离线导出/同代次刷新、实际读期间登录或选包
交错、取消等待真实读与释放租约；持久素材表不变、冷重开回读一致。没有网络请求或自动下载。
没有新增最大完整 ZIP/128 素材端到端容量证明，不重复未变长计时/容量或全量矩阵。

日常定向结果不是 Android 全量、后端 SQL、正式 Hilt 设置页/系统提供者/桌面/平板或人工验收。
业务 Room 快照、当前事项默认筛选/显式模板、稳定新身份与安装/替换日志、恢复/因果同步、
v5/Worker/素材/图标/六组件联合及全量验收仍待完成。150s/1500s 不改；无正式 APK 安装、
清库、部署、Docker 或自动合并，不宣称 #160 完成。

### 新版配置的映射、归档生成与文件传输（2026-10-09，Issue #160）

合批实现 NextConfigMapper → ConfigBundleOutput → ConfigBundleDocuments，复用完整只读 v2
输入校验；无账户/Room/协议/迁移或当前设置页改动。旧 JSON 工作流尚未替换，内部文件链
不能当作正式配置功能或联合启用完成。

初次 c9a6f209782148b39ab72299dffb822b 在测试编译发现缺失序列化扩展导入，主动取消拥有的
wrapper 并 join；4b85462ad572445ca78eebb6d0683e28 构建通过，但发现阶段因新表达式用例
非 Unit 返回而失败，均未执行行为。修正后完整七类 aba9d68c6fb3480fb3c6e709ee6311c2
执行 66 项：64 passed、2 failed、0 errors/skipped（build1m27s、connected54s/XML25.74s）。
两个失败均为映射夹具：溢出的精确异常应为 ArithmeticException，完成事项的完成事件必须
等于头事件。生产源码不改；完整映射类复测 9a49440ef9e347ff88b6e560c6bd2f56 为5/6，
发现测试辅助方法对 null 外观提前 !!，未让该错误真正进入生产验证；改为只为非 null 引用
收集角色，保留生产失败断言。最终完整 NextConfigMapperTest 六项6/6，0失败/跳过，
证据 c387bf514af84b0cb73338492321fb76/targeted.json（build16s、connected23s/XML2.595s），
构建/lint/警告、发现/APK/XML/
新覆盖输入及测试包清理通过。先前六个未改完整类60项通过；不拼为66项最终完整运行或全量。

实际真机原生验证清单全部字段、秒/分钟转换、IANA/日锚点、父子/UUID/主键一致性、三种
指标聚合、已完成事项显式模板选择、旧/无法表达结构拒绝与历史排除。共享原始 fixture 和
平台 ZIP reader/writer 检查完整明暗 PNG/SVG 字节、去重闭包、深度不可变及重放；变更/损坏
元数据在读取字节前拒绝，真实图片错误、原 I/O 和取消不返回部分包。8/32 MiB 输出缓冲的
等于/超限为实际分配写入检查，不称完整最大图标包端到端容量证明。
实际文件 section/描述符/pipe 验证 offset/length、一次打开、来源后变与冻结写出、截短/无效
内容、读取消/超时、阻塞写超时及关闭故障；边界使用函数提供真实 FD，不冒充完整系统选择器。
原完整 ConfigBundleArchiveTest、ThemeDocumentsTest、NextStructureMapperTest 和
ThemeConfigContractTest 相邻矩阵保留。没有改150s/1500s或已有断言，不重跑未变长计时/容量。

账户一致快照、待同步事项筛选、完整素材授权、稳定新身份/替换事务/恢复和因果同步、正式
设置页与v5/Worker联合、Android/后端SQL全量、#344以及人工/平板/外网/NAS仍未完成。
默认v4，不合并、安装正式APK、清库、部署或操作Docker。

### 小组件 provider 与遗弃配置入口清理（2026-10-09，Issue #160）

核对全部 provider XML、Manifest 和调用方：专注从未链接 FocusWidgetConfigActivity，
没有其他实际调用方。删除该源文件及独立导出声明，不新增替代配置流程；保留六类 Receiver、
三类选择配置、自动排序/时间窗口、刷新队列、界面与周期配置。

初次 `b4c102b1404241e585a5a9be0937bca4` 在构建阶段主动取消：新增元数据夹具错误地
假定全部周期相同，核对实际 XML 后按专注30分钟/其余24小时修正；未执行行为、不改产品周期。
取消拥有的 Python 包装进程并 join，确认子进程及两个 testbed 包不存在后才改夹具。
最终独立完整 WidgetEntryMetadataTest、WidgetRefresherTargetsTest、WidgetRefreshSchedulerTest、
WidgetRefreshWorkerTest、FocusWindowReceiverTest、WidgetSummaryReceiverTest 6 类15/15 passed，
0 failures/errors/skipped；证据 `dac23a1ac00c423f817dc693a3af934f/targeted.json`。
root51/build1m4s/lint/告警、APK/发现/XML/新覆盖输入与 testbed 清理通过。

元数据测试读取真机已安装 testbed 的真实 AppWidgetManager/PackageManager：六类 provider
与更新 Receiver 均存在/启用，三类选择配置组件可用，三个自动组件 configure 为空，原刷新周期
与加载布局有效；已移除的旧组件不存在，配置 intent 只解析三类真实选择页。不用源文本或
mock provider 替代此证明。相邻矩阵继续验证六类加载/显示次序与专注闹钟路由、无绑定实例、
失败隔离、空载荷 APPEND_OR_REPLACE、有界重试及窗口广播路由；这些测试对平台/消费者边界
有明确隔离，不证明真实已绑定桌面绘制。生产来源、账户权限、业务事实或 outbox 没有改动。

不重复未变的配置 UI/主题/长计时/容量矩阵，不称 Android 全量或正式联合验收。
默认 v4；150s/1500s 不变，无 schema/HTTP/后端/依赖/布局变化。实际桌面多实例/像素、
账户素材/图标消费者、持久绑定与进程死亡恢复、正式 v5/Worker/配置联合、Android/后端 SQL
全量（含 #344）、人工/平板/外网/NAS仍未完成；无正式 APK 安装、清库、部署或 Docker 操作。

### 小组件独立页面的完整主题宿主（2026-10-09，Issue #160）

三类真实配置入口和目标/指标/重新激活/计时切换/放弃五类弹窗使用共享完整主题，保留
原有字号、布局和操作。普通配置窗口复用显式 DayForgeWindow 的背景/系统栏/safeDrawing，
透明桥接不绘制全屏背景或修改 Activity 系统栏。配置卡片复用原 CardColorResolver。
指标与计时切换初始化 effect 在主题显示门禁之外，不因主题重试重新抓取状态。
失败恢复 UI 不调用业务确认、放弃或录入回调，不伪造可用默认主题。

首轮 `dc48ec65ce0f46b3b0fc5e4cbee1c563` 完整 9 类实际 54 项为 53 passed/1 failed，
0 errors/skipped，connected8m12s/XML466.972s，build2m2s/lint/告警通过。唯一失败为新增
实际配置颜色用例：已提交控制器快照不等于 Activity collector/绘制帧已消费，直接采样得到
先前浅色。其余完整类包括 WidgetFactEntryTest、CardColorResolverTest、TimerServicePersistenceTest、
ThemePresentationTest、DayForgeWindowTest、ThemeRecoveryPresentationTest、DeviceWidgetThemeTest、
WidgetActivityThemeTest；真实目标确认及计时切换/放弃和原完整一分钟计时断言实际执行通过。
首轮整批不是通过，原 XML 由下一轮工具旋转保留在 prior-results。

确认测试注入与生产入口是同一个主题控制器，等待实际卡片呈现预期颜色，再保留全部背景、
文字像素和整库/outbox/绑定不变断言；未使用固定休眠或扩大原 5s 等待。生产行为未因该失败
更改，只整理两处 effect 的缩进。最终独立完整 WidgetConfigurationEntryTest、WidgetActivityThemeTest、
ThemePresentationTest 3 类 12/12 passed，0 failures/errors/skipped，connected1m26s/XML60.352s；
证据 `0941db88a34e45b4ba301c0986c74188/targeted.json`。root51/build1m29s/lint/告警、
APK/实际发现/XML/新覆盖输入与两个 testbed 清理通过；wrapper/Gradle 及测试包退出后再编辑文档。
不重复未变的长计时/容量矩阵，不拼接为 54 项最终整批成功或 Android 全量。

新共享宿主使用真实临时目录/DataStore/主题文件/进程控制器及 Compose，验证冷加载浅色/OLED、
SYSTEM 明暗与卡片样式、字号保留、Loading/Failed 无正常内容、私有错误脱敏和明确恢复动作，
以及透明宿主窗口 flags/decor 背景不被修改。三类真实配置 Activity 验证 OLED/两种卡片样式及
文字像素、真实损坏保存选择后的阻止操作和明确修复；同时保留已有配置成功/重复点击/失败
重试/账户切换/取消回滚。仅隔离 launcher 发现/ID 解析/host 提交，不替换真实业务或权限。

透明宿主 flags/decor 断言不证明已安装桌面像素；五类弹窗未全部新增端到端交互用例，
指标/重新激活业务成熟度、Focus 无 UI 配置生命周期、进程死亡绑定恢复、图标素材消费者、
正式 v5/Worker/配置联合、Android/后端 SQL 全量（含 #344）和人工/平板/外网/NAS仍未完成。
默认 v4；150s/1500s 不变，无 schema/HTTP/后端/依赖/主界面布局变化，无正式 APK 安装、
清库、部署或 Docker 操作。相关 Android 系统栏依据为
[官方 Compose 系统栏文档](https://developer.android.com/develop/ui/compose/system/system-bars)。

### 三类小组件配置入口与账户绑定租约（2026-10-09，Issue #332）

保留原 Activity/Manifest 入口、类型过滤、标题/目标值说明、列表/卡片布局和配置 Toast，
移除三类 UI 的直接 DAO、脱离生命周期协程及重复配置实现，统一 ViewModel/工作流/仓库。
读取前捕获账户范围；首次旧结果/错误不能借重试进入替换账户。绑定提交前复核 UUID/类型
和当前已配置实例，检查 commit Boolean；原范围叠加本次内存租约后发布，typed 计时
保留 writer 强锁。同账户后来的相同值配置也使旧发布/回滚失效。失败/取消条件撤回自身
绑定并安排当前数据恢复，不写事实/来源/outbox；失败不返回 RESULT_OK，显式重试重读选择。

`987fe3ac710048fa907d4e7816559d3f` 在构建中主动取消：发现两个测试清单类名不正确及
新参数注解作用位置告警；join/确认子进程和测试包不存在后合批更正类名与 @param: 目标。
`48c635d47dfe4d4b865600fc9d38aa54` build1m41s 成功，但新 SQL 夹具 arrayOf 交叉类型
告警被预算拒绝，未执行行为；显式 arrayOf<Any?> 修正，未扩大告警预算。
`bbac3614bc224de0a3f26278bb8ed3c4` 完整 14 类实际 67 项为 65 passed/2 failed，
0 errors/skipped，connected4m45s/XML259.191s。两项为新增夹具：直接 spy Android 的
SharedPreferencesImpl 导致内部锁为空，以及使用了错误的 habit_name 键；不删除断言。
其他完整类包含计数轮次、显示发布、实际事实/生产入口、计时生命周期/强发布/读取/tick、
打卡状态、刷新路由和清理恢复。此轮不是完整通过；原 XML 按工具旋转保留于下一轮 prior-results。

改为委托真实 SharedPreferences/Editor 的接口包装：实际原 commit 后仅首个结果注入 false，
第二次真实恢复提交，检查原值及真实整库证明。显示断言使用各组件自身的 HABIT_NAME_KEY。
同时补首次加载旧来源错误的范围复核和真实 DAO 读取后的账户交错用例；无共享发布/计时
读取器变更。最终独立完整 WidgetConfigurationRepositoryTest、WidgetConfigurationEntryTest、
CheckInWidgetConfigActivityTest、WidgetDisplayPublicationTest、ProductionWorkflowInjectionTest
5 类 24/24 passed，0 failures/errors/skipped，connected2m27s/XML123.353s；证据
`1197691699c04657a611c36bcc55c580/targeted.json`。root51/build1m53s/lint/告警、实际
发现/APK/XML/新覆盖输入及 testbed 清理通过；wrapper/Gradle 与两个测试包退出后才编辑文档。

实际 Hilt/Room/令牌/mutex/绑定偏好/Glance/配置 Activity/ViewModel/Compose 读取与点击；
三类完成和重复点击，host 失败后的显式重读/重试，账户变化关闭及页面关闭后的结构化
取消/回滚均由真实生产入口验证，等待并 join ViewModel scope 后收尾。仅隔离 launcher
发现、Glance ID 解析和 host 提交；持久化故障仅注入原提交返回值，不伪造本地业务权限。
仓库验证来源晚到/旧错误、重复绑定复核、ID/UUID 替换、同值 ABA、取消与回滚的整库/outbox
不变。不把合成 Glance ID 称为已安装 host，不将两轮拼接为最终 68 项或 Android 全量。

配置旋转依赖 ViewModel 归属，但本轮未新增旋转/进程死亡恢复或实际磁盘失败验收，不能
以页面关闭证明这些场景。绑定持久归属/跨进程日志、真实 launcher 多实例/像素、正式 v5/
Worker/素材/配置联合、Android/后端 SQL 全量与人工/外网/NAS仍未完成，#344 未闭合。
默认 v4，150s/1500s 不变；无 schema/HTTP/后端/依赖/既有手机平板布局变更，无正式 APK
安装/清库/部署/Docker 操作；未重跑未变容量长链或一分钟服务。

### 计时显示、专注闹钟与账户清理生命周期（2026-10-09，Issue #332）

Timer 在来源读取前捕获原账户显示范围，typed 正常发布在既有 writer 强锁内复核；
真实竞态发现未运行旧习惯可借新账户生成开始声明，现已拒绝。删除/v4/来源错误及 tick
错误使用原范围发布，删除/错误清除全部动作和 tick 标记。Focus 来源准备不重入发布锁，
平台安排/取消复用原显示范围；无窗口仍保留具有有效原来源的活动计时分钟刷新。
清理按类型/实例隔离 host 故障、传播取消并请求当前数据恢复；实际未绑定 Glance 状态先清空。
目标确认由 Activity 生命周期在 IO 读取、Main 发布完整显示，Compose 不再拥有 Room 读取。

初轮 `92b2def165d94b63956081d0d046e58e` 缺 CancellationException 导入、
`9de109b440f64130b5da9495929021bb` 的 UseKtx lint 均止于构建，未执行行为。
后者保留平台 commit Boolean 检查，使用局部说明的 SuppressLint，不扩大告警预算。
`857d9265569f485c9b6f469b6486cd11` 17 类 65 项为 46 passed/19 failed，
其中新增夹具 mock 对象恢复旧已关闭 provider 引发串联失败；改用既有真实 setInstanceForTesting
并在规则关库前还原。另一个目标确认用例暴露 Compose/Room 续体线程问题，未忽略。
`a12c0cf174084409b7680b5b60556417` 13 类 54 项为 51 passed/3 failed；
`4b01c25a5a474131a98866f132d7b5e8` 4 类 16 项为 14 passed/2 failed；
修正新夹具旧对象 completionPolicy 和重名唯一约束，不放宽业务规则。
`265b1c5b84db4e4ba2ac263460bed442` 2 类 9 项为 7 passed/2 failed，包含上述
真实未运行计时账户竞态和目标确认；追加原范围复核，IO 移至 Compose effect 内仍不足。

`3a87147a5e6f43f2bb1ea3bfa5044a09` 完整 13 类 54 项为 53 passed/1 failed，
connected3m56s；TimerLifecycle、AlarmLifecycle、CleanupRecovery、DisplayPublication、
TimerPublication、TimerTickRead、TimerRead、TimerAction、SummaryEntry、RefresherTargets、
AccountLocalStateCleaner、ProductionWorkflowInjection 12 类通过，唯一目标确认仍失败。
失败原 XML 保留于下一轮 `e5ec9b4cb1e54f73812635b03bb28bc8/prior-results`，
不称此轮完整通过。将生产来源读取改由 Activity lifecycleScope 拥有后，最终独立完整
WidgetFactEntryTest、ProductionWorkflowInjectionTest 两类 11/11 passed、
0 failures/errors/skipped，connected2m19s（XML117.760s），证据
`e5ec9b4cb1e54f73812635b03bb28bc8/targeted.json`。root51、build1m47s、lint/警告、
实际发现/APK/XML/新覆盖输入及 testbed 清理通过；wrapper/Gradle 和测试包退出后才编辑。
最终源码仅删除两个未使用的 intent 缓存读取，不变显示、输入契约或业务断言。

新增用例使用真实 Hilt/Room/令牌、原读取、共享账户 mutex 和 Glance 状态；仅在真实 DAO/
计数读取后注入等待或失败。清理恢复仅隔离平台发现及 host 提交；闹钟仅替代 AlarmManager
提交。不把合成 Glance ID 当已安装 launcher，不把部分结果拼接为最终 54 项/Android 全量。
目标确认使用现有 Compose 1.7.6 的 StandardTestDispatcher，等待无初始 root 时继续轮询，
原 5s 条件、实际点击、过期拒绝、提醒取消、账户关闭及整库/outbox 断言保留。
150s/1500s 不变，不重复未改容量长链/一分钟服务，无依赖/schema/HTTP/后端/布局变更。
绑定落盘失败跨进程恢复、配置入口竞态、真实 launcher 多实例/像素、正式 v5/Worker/素材/
配置联合、Android/后端 SQL 全量及人工/外网/NAS 仍未完成，#344 未闭合；默认 v4，
无正式 APK 安装/清库/部署/Docker 操作。

### 进度/激励的账户发布与只读恢复（2026-10-09，Issue #332）

两类总览接入 WidgetDisplayPublisher：保留逐习惯真实读取和原资格过滤，显示提交前复核
账户范围；旧结果及旧来源错误不能覆盖替换账户的展示。来源失败隐藏旧总览并提供明确
只读重试，正常加载恢复标记；provideGlance 被动消费，平台更新只入队，移除独立协程。
激励在同次准备中复用 typed 状态，保留旧计数记录日/旧计时达标日连续规则和正常布局。
不宣称整份总览为同一 Room 快照，不缓存写权限或生成业务/同步数据。

首次 `f1403436a0584b4faf47edee46d18fb0` 在构建阶段因新接收器测试缺少
ExperimentalGlanceApi opt-in 退出，行为未执行。修正实验接口 opt-in 与实际 application
Context 匹配后，完整 12 类发现/执行 59 项，58 passed、1 failed、0 errors/skipped，
connected3m50s（XML206.070s），证据 `09a83cb832074ecd8976eefb63d87eac/targeted.log`；
其 XML 被下一轮按原工具旋转至 `aff486c848e4456fb4bdf27d9c2c4459/prior-results`。
唯一失败为新增一次性事项夹具错误采用默认严格模式，原契约要求宽松模式，未放宽契约。
11 个相邻类全部通过；本轮不是完整通过，不删除失败记录或拼接成全量。

仅修正夹具 failMode，生产源码未变；最终按风险重跑完整 WidgetSummaryEntryTest、
WidgetDisplayPublicationTest、ProgressWidgetTest 三类，16/16 passed、0 failures/errors/skipped，
connected1m08s，证据 `aff486c848e4456fb4bdf27d9c2c4459/targeted.json`。root51、
build20s/lint/warning、APK/发现/XML/新覆盖输入及 testbed 清理通过，真实 wrapper/Gradle
与两个测试包不存在后才编辑文档。此前 12 类还包含 ProductionWorkflowInjectionTest、
WidgetFactEntryTest、CountRoundConsumerTest、OneTimeWorkflowTest、WidgetSummaryReceiverTest、
WidgetRefresherTargetsTest、WidgetRefresherTest、WidgetRefreshWorkerTest、WidgetRefreshSchedulerTest。

真实 Hilt/Room/Glance 验证原计数日规则、事项/目标排除、空库零进度、旧连续口径、坏 SQLite
类型隐藏统计及明确恢复先加载再提交；实际生产计时读取验证运行中不产生完成进度、原策略
编辑和来源损坏恢复。账户竞态仅在真实 calculator/Room 读取后注入等待/错误，原 publisher、
令牌切换与 Glance 状态真实；重试仅隔离 host 提交。平台接收器测试实际 override 入队，
仅给 superclass 工作提供真机内拥有/取消/join 的暂停调度器，不安装/绘制合成 host 实例。

不重复未变容量/重启长链或一分钟服务，不调整150s/1500s期限。最终16项不称59项最终
完整门禁或 Android 全量。计时错误/删除发布、账户清理失败/闹钟竞态、已安装 launcher
多实例/像素、正式v5/Worker/素材/配置联合与Android/后端SQL全量、人工/外网/NAS仍待完成，
#344后端全量取消尚未闭合；默认v4，无schema/HTTP/后端/依赖/既有手机平板UI变更，
无正式APK安装/清库/部署/Docker操作。

### 打卡/计数/专注显示的账户发布边界（2026-10-09，Issue #332）

WidgetDisplayPublisher 捕获原账户/副本/设备/权限与同步内存标记，准备阶段调用原账户/Room
读取器，发布阶段复核后在账户锁内、Room 外写主题/Glance；不把不可重入锁套在整条读取链。
旧准备结果和旧读取错误在账户替换后丢弃，匿名登录再退出 ABA 同样失效。来源错误隐藏操作并
清除声明；主题/显示错误与取消继续向刷新链传播。CheckIn/Counting/Focus 保留原事项
canChange、计数日规则和 Focus 时间窗口/两个候选排序，不声称全候选是单一 Room 快照。
三类 provideGlance 被动渲染，配置/动作/明确重试先显式加载；平台更新与 Focus 闹钟只入队
持久化刷新，移除两类平台接收器和窗口闹钟的脱离协程。闹钟重排在发布锁外，避免日规则读取重入。

完整 `WidgetDisplayPublicationTest`、`WidgetFactEntryTest`、`WidgetFactActionTest`、
`ProductionWorkflowInjectionTest`、`OneTimeWorkflowTest`、`CountRoundConsumerTest`、
`CheckInWidgetStateTest`、`CheckInWidgetConfigActivityTest`、`WidgetRefresherTargetsTest`、
`WidgetRefresherTest`、`WidgetRefreshWorkerTest`、`WidgetRefreshSchedulerTest`、
`FocusWindowReceiverTest` 13 类实际 64/64 passed、0 failures/errors/skipped，connected
4m07s（XML suite 219.015s），证据 `d1af1066404c44d3ba7b488ebdaa680b/targeted.json`。
根工具 51、build2m14s/lint/告警、发现/APK/XML/新覆盖输入与 testbed 清理均通过，实际
wrapper/Gradle 和两个 testbed 包不存在后才编辑文档。本轮一次合批，无失败片段拼接。
新增真实 mutex/Room/DataStore 竞争、原读取重入、账户替换/ABA/注册变化、显示清理顺序、
来源/renderer 错误分离与两阶段取消；真实 Hilt/Glance 验证事项完成/撤销、坏 SQLite 类型
隐藏操作、明确重试先恢复再渲染，以及三类主题失败不改原显示/整库。重试仅隔离 host 提交，
callback/Hilt/Room/主题/Glance DataStore 均真实，不把合成 Glance ID 当已安装 launcher 实例。

不重复未变容量/重启长链或一分钟服务，不扩大 150s/1500s 期限，不称 Android 全量、
后端 SQL/正式 UI/launcher 多实例/像素/电量性能或人工通过。Progress/Motivation 整体
发布、清理失败及全部消费者/v5/Worker/素材/配置联合仍待完成；#344 后端全量取消尚未闭合。
schema、HTTP、后端、依赖和既有手机/平板布局不变，默认 v4，无正式 APK/清库/部署/Docker 操作。

### 计时小组件秒级显示与完整审计分离（2026-10-09，Issue #332）

TimerService 使用其 serviceScope 拥有的单消费者与 CONFLATED 队列；积压 tick 只保留最新
习惯，销毁/取消停止消费者，不再每秒广播或在 receiver 启动独立协程。typed tick 保留
原操作声明，复核账户/开始来源、原计划/活动行原 SQLite 指纹、显示日与设备时区，只改
秒数等显示字段，不写原事实/来源/outbox，不重新审计全部保留历史。指纹不复用或放宽
请求日志表白名单/hash 字节。完整加载由配置、平台更新、业务失效和显式重试负责；
provideGlance 不重复加载。缺缓存/状态变化请求一次普通完整刷新，恢复或习惯变化重置；
显示异常保留有界恢复，取消不安排恢复。v4 保留原加载器，布局/完成/时区规则不改。

首轮 `b93881529e8c42abb6d72ebdf0204c90` 发现 56 项，34/56、14 failed 时取消并清理；
主要真实实现错误是把 timelogs 交给仅允许请求日志表的 hash 函数，另有旧刷新次数断言及
切换确认 5s 等待失败。不称该轮通过或把等待失败直接归因于 hash。修正独立原行指纹及
原精确次数后，`f41a6fc18bcf4ce885f2744dda9daafd` 在 38/56、2 failed 时取消，保留日志，
确认本次 wrapper/Gradle 与两个 testbed 包不存在：Android spy 将同一次挂起读取恢复的
空参数记录计作 6 次；测试验证真实非空入口 1 次，完整读取后清空观察，严格要求后续
三次 tick 零次历史读取。服务夹具原先看到暂停 COMMIT 即销毁 serviceScope，可取消
post-commit 刷新；现在先等待精确刷新边界，再销毁，分阶段确认 1/2/3/4 与最终 5 次。
倒计时开始/stop 精确 2 次，全部原单调计时/命令/分段/分摊/冷重开/重复 stop 断言不变。
多实例异常隔离保留首个错误后继续，不对同一异常对象执行自抑制。

最终完整 `WidgetTimerTickReadTest`、`TimerWidgetTickerTest`、`WidgetTimerPublicationTest`、
`WidgetTimerReadTest`、`NextTimerWriterTest`、`ProductionWorkflowInjectionTest`、
`WidgetTimerActionTest`、`TimerServicePersistenceTest`、`LinkedMetricCoordinatorTest`、
`WidgetRefresherTargetsTest`、`WidgetRefreshWorkerTest`、`WidgetRefresherTest` 12 类实际
56/56 passed、0 failures/errors/skipped，connected 7m38s（XML suite 431.799s），独立证据
`1eedcbdb62244f9a87770925a06f6f3e/targeted.json`。根工具 51、build1m39s/lint/告警、
APK/发现/XML/新覆盖输入和 testbed 收尾通过，真实进程与两个测试包不存在后才编辑文档。
8 个完整真实服务用例均通过：切换确认 17.968s、原一分钟自动完成 62.847s，较长原规则/
编辑/恢复用例 79.716s。初轮等待失败未复现，不宣称已证明消除所有间歇性 UI 等待问题。
实际 Hilt/Glance 消费者验证健康 tick 只改四个显示字段、原声明/整库不变、旧显示日/时区
拒绝及开始来源损坏不回退；真实 Room 冷重开验证原规则和原始整数变化、账户切换及取消。
单消费者测试在真机插桩中用协程调度器验证积压合并、生命周期取消及有界失败/缓存恢复。
这些不是 launcher 多实例/像素/电量性能或人工验收。

150 秒仍是单项挂起保护，25 分钟是批次容量，不是产品性能标准；原期限和断言未放宽。
不重复未变容量/重启长链，也不把取消片段拼接成全量。schema/HTTP/后端/依赖/手机平板
UI 不变，默认 v4，无正式 APK 安装、清库、部署或 Docker 操作。Focus 等其余发布边界、
正式 v5/Worker/素材/配置/六组件联合、Android/后端 SQL 全量与人工/外网/NAS仍未完成。
前批 #354 精确 e153f8c03a747cb5a061bb99b461bf8f822342d5 的 CI37891324004 attempt1
已 completed/success（Android build/lint/warning、repository/secret policy，backend 未变
跳过），不代替本批精确提交 CI 或联合门禁。

### 计时小组件账户限定发布（2026-10-09，Issue #332）

NextTimerWriter 的 typed 显示发布保留同一账户协调锁至 renderer 返回，但在显示 I/O 前
结束 Room 只读事务。真实计时/原开始规则/当前轮历史读取复用原审计，不缓存写权限或
补造完成、来源和同步队列；回调不得重入账户锁或写业务数据。账户清理不能穿过此次发布，
旧排队请求、陈旧对象和损坏原来源拒绝；取消/显示异常释放锁。此范围仅为 TimerWidget
的 typed 发布，不宣称其他消费者或 launcher 像素生命周期的账户隔离全部完成。

首次命令误选 WidgetTimerActionTest 的包路径，`66d8ac9572a144c28ef3acf49ee8e648`
在行为发现/执行前取消并 join，确认子进程/testbed 不存在后更正命令；不称该构建通过。
更正后的完整 6 类实际 67/67 passed，connected 9m53s，独立证据
`d06b1a757d764b2590ef0214db9f9825/targeted.json`。其后静态审查发现新发布 catch 把主题/
显示异常误当作来源读取失败；修正为 renderer 开始后的异常向既有有界刷新重试传播，
只有来源失败写 READ_FAILED 并清除动作声明，不回退 v4。真实 Hilt/Glance 消费者通过
损坏隔离 testbed 的主题偏好验证异常传播、原展示和整库证明不变、锁释放及原选择恢复；
不新增测试专用生产分支，不修改正式偏好或主题文件。

最终源码完整 `WidgetTimerPublicationTest`、`WidgetTimerReadTest`、`NextTimerWriterTest`、
`ProductionWorkflowInjectionTest`、`WidgetRefresherTest`、`WidgetRefreshWorkerTest` 6 类实际
30/30 passed，0 failures/errors/skipped，connected 1m33s（XML suite 67.425s），独立证据
`032d53a29c5f47dc800866ef75244054/targeted.json`。根工具 51、build 1m51s/lint/告警、
APK/发现/XML/新覆盖输入与 testbed 清理通过；实际子进程与两个测试包不存在后才改文档。
最终 catch 只影响显示错误分流，未再改共享 reader/writer，故复测发布及相邻刷新重试链，
不重复未变的重启 39 项、容量或一分钟服务；此前 67 项不是最终源码完整矩阵通过。
未改 150s/1500s 期限或业务断言，不称全量/后端 SQL/正式 UI/人工验收通过。
秒级 tick 与完整审计分离、Focus 等其余发布边界和正式 v5 联合仍未完成；默认 v4，
无 schema/HTTP/后端/依赖/手机平板布局变化，无正式 APK 安装、清库、部署或 Docker 测试。

### 测试 APK 打包失败诊断（2026-10-09，Issue #332）

共享读取 #351 的精确提交 `9c22a2de3512aa511af403dff51d72ea0cb2434b`，托管运行
`37886056705` attempt 2 已 completed/success：Android build/lint/warning 与 repository/
secret policy 通过，backend 未变跳过。首次打包失败未复现，底层原因仍未证明。
午夜刷新 #352 的精确提交 `737d50fc60d1a17177740a963fea032213d0e40c`，运行
`37887144771` attempt 1 同样在 `packageDeviceTestAndroidTest` 失败且缺少底层原因；
repository/secret policy 通过、backend 跳过，不重复盲重跑或以 #351 成功替代此门禁。
单独在项目 Gradle 配置开启失败异常栈；不改源码语义、锁定依赖、告警、150s/1500s 期限
或任务选择。本地 `android-build` 实际 root 51、build/lint/告警通过（build 1m12s，121 项
up-to-date），日志 `672fc01fffd14cb4881a75cd6974a7da/build.log`；没有清理重建或复现
托管打包错误，不能称干净构建或故障修复。此纯诊断配置批未安装/执行真机用例，未沿用
前批行为结果为本批通过。包装进程终态、Gradle 子进程与两个 testbed 包不存在后才改文档。
精确提交 `78fe087d649ab1295370f6bc0610ad5d4a2f8595` 的托管运行 `37888370200`
attempt 1 已 completed/success：Android build/lint/warning 与 repository/secret policy
通过，backend 未变跳过。打包失败未复现，配置不是已证明的根因修复；#352 失败记录
不改写，也不等于真机行为/联合全量/人工通过。秒级组件优化与正式 v5 联合仍未完成。

### 午夜旧显示缓存与新模型只读统计（2026-10-09，Issue #332）

午夜任务仅通过账户协调器/Room 事务刷新旧模型缓存，保留原活跃度算法。新模型及部分
初始化行不写累计缓存；无本地归属/退出后不动保留数据。WidgetUpdateWorker 的默认构造
仍由 WorkManager 使用真实 Hilt 入口，测试构造仅注入刷新边界，不替代生产账户/事务证明。
合批覆盖真实数据库原行/来源/队列保持、晚期写失败与冷重开回滚、账户失效、取消收尾、
实际 Hilt 接线及先提交再入队、失败不入队和有界重试。
完整 `LegacyActivityRateRefresherTest`、`WidgetUpdateWorkerTest`、`ProductionWorkflowInjectionTest`、
`WidgetRefreshWorkerTest`、`WidgetRefresherTargetsTest`、`CalendarConsumerRefreshTest`、
`RecurringHabitReaderTest` 7 类实际 26/26 passed，0 failures/errors/skipped，connected 1m40s
（XML suite 73.363s），独立证据 `bf82f2d08e2a4797984ed5f8abb6084b/targeted.json`。
根工具 51 项、build 3m10s、lint/告警、APK/发现/XML/新覆盖输入及 testbed 清理通过，
进程终态且子进程/两个测试包不存在后才改文档。原完整业务断言和 150s/1500s 期限未改。
只验证实际受影响缓存、账户/事务与相邻消费者，不重复容量/重启长链或一分钟服务，
不拼接前批或声称 Android 全量/后端/人工通过。
调度周期与UI布局不变；不承诺后台准点执行，不触碰捕获时区/业务日期或计时完成条件。
计时组件 tick 分离、正式 v5/Worker 联合、全量及人工验收仍未完成。

前批详情共享快照提交 `9c22a2de3512aa511af403dff51d72ea0cb2434b` 的托管 CI
`37886056705` 首次在 `packageDeviceTestAndroidTest` 失败，原输出没有底层原因；
repository/secret policy 通过，backend 未变跳过。仅对同一提交的失败作业开启一次 runner
debug 诊断重跑（attempt 2），不修改源码或期限；后续终态见上节，不把未复现归因为环境。

### 当前轮详情共享读取与活跃度（2026-10-09，Issue #332）

RecurringHabitReader 将原计划、统计与动作票据放在同一账户/Room 快照，派生活跃度独立于
计划行；计数部分参与不成为达标，详情及列表/目标子项不读累计计数活跃度缓存。
首轮构建观察到新快照 data class 的非公开构造器/生成 copy 可见性告警，在行为发现/执行
之前取消并 join `7fa30315f2ca41c28b8dd5c214cad1d0`，确认子进程/testbed 清理后再编辑。
该运行不称通过或实际告警预算拒绝；改为不需要 copy 的普通只读快照类，不抑制告警。
首轮完整 8 类实际执行 79 项，77 passed、2 failed、0 skipped，connected 10m07s，证据
`aa8e2898d8b640f19f4adbceb09af6f7/failed-results`（保留本次原 XML/logcat），没有成功清单。
其中冷重开测试的新共享 reader 误复用旧 Room 实例的 editor，原事务检查正确拒绝；
另一测试的手动 repository 装配漏传新 reader，详情报 `RECURRING_READER_REQUIRED` 后原 5 秒
等待失败。生产 Hilt 装配与新 reader 测试通过不替代整批结果。收尾确认子进程/testbed 清理后，
只纠正这两处夹具依赖：冷重开重建同实例 reader/editor，手动 repository 补真实 reader。
保留事务检查、全部断言与原等待期限，并在既有真实 Hilt 用例中直接验证新共享读取。
最终完整 8 类 `RecurringHabitReaderTest`、`CalendarConsumerRefreshTest`、`NextRestartWorkflowTest`、
`NextObjectEditorTest`、`NextCountDayWorkflowTest`、`ProductionWorkflowInjectionTest`、
`HabitDetailViewModelTest`、`HabitDetailViewModelNotificationTest` 实际 79/79 passed，
0 failures/errors/skipped，connected 10m12s，XML suite 587.022s，独立证据
`10be0d6d5619441c83d09fc65a1b9435/targeted.json`。根工具 51 项、构建/lint/告警、
APK/发现/XML/新覆盖输入及 testbed 清理通过；进程终态后才更新文档。旧失败/取消不拼接通过。
验证包括真实依赖注入、当前轮跨日/冷 ACK、原事实保留、部分计数不达标、陈旧计划与账户
拒绝，以及实际列表/目标子项/详情的日期、时区与错误重试通知。没有新增重复的长链用例。
未重复运行未变的 10001 条容量或真实一分钟服务，不称全量 Android/后端 SQL/人工通过。
午夜缓存、计时组件 tick 与正式 v5 联合仍未完成；默认 v4，无正式 APK/清库/部署操作。

### 计时当前轮读取与原完整会话证明（2026-10-09，Issue #332）

首轮 21 个完整受影响类发现并执行 202 项，200 passed、2 failed、0 errors/skipped，
connected 19m06s。证据 `3220cb829faf47e39c1e4980475474ac`；正式包未操作，testbed 清理完成。
新增零目标夹具违反现行类型契约，改为验证非法编辑整笔拒绝，不放宽生产目标条件；
原专注组件损坏证明用例暴露统计阶段的错误边界缺失，补明确 READ_FAILED，不降级旧统计。
收尾同时使状态/子项统计与操作票据同事务读取，并移除误用于累计读取的旧一万条命令上限。

NextRestartWorkflowTest 新增 5 项覆盖当前轮跨午夜分摊、旧预取不复活进度、真实冷同步
ACK/完成出生、隐藏分摊与缺失出生只读拒绝、非法零目标回滚、实际详情日历轮头刷新，以及
未结算过去日期/暂停排除/另一确定缺口优先失败。真实一分钟服务仍由原完整类验证；
新增生产 writer 夹具的指定 UTC 区间不是新增设备单调时钟完成证明。
TimerHistoryIndexTest 的 10001 条合成保留索引仅验证读取容量和末尾原 SQLite 类型损坏，
不是已接受会话；只有实际 producer 生成的一条运行会话，不可产生完成进度或接受凭据。
第二轮发现 203 项，容量用例触及原 150 秒单项上限，随后原计时切换确认等待也失败；
在 158/203、2 failed 时取消并 join `614c0f418dec49a1b346d8d3b07b98c1`，确认子进程与
testbed 清理后才编辑。此运行不是完整通过，服务等待失败不在未复测前归因于容量用例。
读取改用事务内最多 128 条原行审计/DAO 批次，hash 字节编码不变；超 2 MiB 批次仍逐行
审计，不改变原单行上限、不 truncation、不缓存权限。容量末页增加合法大原文，验证回退。
TimerHistoryStorageTest 覆盖原 SQLite 正负越界 Int（时长/序号/代次/启动数/片段序号）
只读拒绝、真实正常会话恢复及原整库证明不变；另验证两个请求 kind 复用 UUID 时的批次
namespace、缺行和原队列整行 hash。合成碰撞仅是 SQL 元数据，不冒充接受事实。
存储夹具的混合数组类型推断触发新 Kotlin 告警，`71f63e013ab04ffab2bf079b0b7cb929`
在构建告警门禁退出，行为用例未发现/执行；退出后显式声明数组类型，不扩大告警预算。
随后 23 个完整受影响类实际执行 205 项，204 passed、1 failed、0 errors/skipped，
connected 21m29s，证据 `85fae5c533d8415b9c0c1a427d411df3/failed-results.xml`。
唯一失败仍为容量用例的原 150 秒单项超时；计时服务完整 8 项通过，原切换确认 17.839s，
该类最长实际一分钟/恢复用例 79.539s。不把本轮称为通过，或把此前等待失败称为已定位消除。
用户要求先区分测试增长与代码瓶颈并评估单项期限，暂不改生产逻辑及期限；只加测试方法内
阶段日志，单独执行完整 TimerHistoryIndexTest。最终 1/1 通过，实际用例 144.727s，证据
`0353595261394133b57120c6577f3ceb/targeted.json`，新覆盖输入/身份/构建告警及 testbed 清理通过。
同一原用例中索引构造 2.558s、正常生产读取 77.770s、末尾损坏只读校验 62.586s，方法体
总计 143.881s。该日志只定位插桩真机环境的阶段成本，不作为未插桩正式 App 的性能基准。
不是其他用例数量消耗了此项期限；新增容量场景暴露生产读取瓶颈，两次全索引读取合在
一项时又缺少波动余量。精确热点仍需核对，不能直接把逐行协程切换猜测当成已测根因。
现行 150 秒是工程挂起保护而非业务时限/Android 标准；本机锁定 JUnit 与 runner 的
withPotentialTimeout 包裹测试方法，独立 @Before/@After 在外，但方法体内构造属于期限。
后续先审查有界批次读取与独立容量场景，不扩期限/截断规模/删除断言或拼接旧结果。
随后仅优化有界原文批次的解析调度：同一批次在 Default 使用原严格 decoder，SQL 仍在
Room；保留取消检查、原行 hash、2 MiB/128 条边界及大原文逐行回退，不缓存权限。
完整容量/存储两类 3/3 通过，证据 `2ea2234618f3434394c9bf43b1a39cab/targeted.json`；
原容量用例 XML 62.539s，方法体 60.805s（正常读取 25.233s、损坏校验 32.145s）。
同一规模和断言下调度优化确实改善读取；不将单次插桩比较当作正式 App 性能保证或唯一热点证明。
最后合批执行完整 `NextRestartWorkflowTest`、`NextTimerWriterTest`、`ProductionWorkflowInjectionTest`、
`TimerHistoryIndexTest`、`TimerHistoryStorageTest`、`WidgetTimerActionTest`、`WidgetTimerReadTest`：
7 类/65 项全部通过，0 failures/errors/skipped，connected 11m31s，独立证据
`49c21e3793a54c0bb01ddb1d90d72b69/targeted.json`。较长批次中原容量用例 XML 96.303s，
方法体 95.876s（正常读取 48.064s、损坏校验 45.313s），同时记录波动，不仅选低耗时样本。
原 150 秒单项/1500 秒任务上限、10001 条规模、大原文与全部业务断言未改，未拆容量用例。
根工具 51 项、构建/lint/警告门禁、APK/发现/XML/新覆盖输入与 testbed 清理通过。
调度优化的最终范围包含读取/冷重开/新轮来源、原始损坏、取消/回滚、账户隔离、操作及真实
依赖注入；不重复执行未变的真实一分钟服务或其余整个 205 项矩阵，不拼接成全量通过。
本批定向门禁闭合，不称 Android 全量/后端 SQL 联合/正式 UI/人工验收通过。
活跃度缓存、详情统计与动作轮头的联合读取、小组件秒级刷新及正式 v5 接入仍待后续完成。
schema、旧来源/冻结字节/收据、HTTP、后端、依赖与 UI 布局不变；默认 v4 未切换。

### 打卡当前轮读取与共享普通事实审计（2026-10-09，Issue #332）

从 CountHistoryReader 提取实际 RecurringCompletionEvidenceReader/FactEvidence，保留计数
原日规则与原诊断；CheckHistoryReader 复用同一账户/Room、全事实、原来源和真实出生审计。
打卡不逐日期执行计数缺失日规则探测，仍验证所有有效事实及保留的计数规则。实际仓库、
操作进度、状态/严格失败、主列表/目标子项、详情日历、事实/动机小组件接当前轮；
操作后的新快照用于进度反馈，撤销多条中的一条按剩余有效记录报告完成。

NextRestartWorkflowTest 新增 6 项真实 Room/account/producer/runtime 与消费者用例：
双重离线重启/今日 toggle/冷同步、历史撤销保留出生、原始预取不复活旧进度/失败、旧轮
小组件拒绝且不写、隐藏 BLOB/缺失出生只读拒绝、真实四 ViewModel 在没有新事实的
轮头变化后同步更新主列表/子项/个人进度/详情日历，以及多条当前打卡部分撤销。

构建阶段静态发现打卡不应重复计数日期探测，取消并 join
`d1bd8b853b42483eb6404b3fa3dd4dbb` 后修正；未发现/执行行为用例。
新增夹具误用队列字段导致构建失败 `67c12ea861354388b9294267bd4b62f2`，同样无行为
通过。进程退出后合批修正夹具、操作后快照和部分撤销的真实状态反馈。
最终 15 个完整受影响类 162/162 通过，无失败/错误/跳过，connected 11m30s，证据
`cbb589e8e5f340398bded72037719fcb/targeted.json`。矩阵涵盖原重启工作流、计数原事实/
当前轮/操作/提醒、四消费者刷新、真实事实小组件行为/Hilt前台入口、原打卡操作/活跃度
算法、详情/通知订阅、嵌套和进度组件/卡片。root51、build/lint/warning、官方发现与
APK/XML身份、新覆盖输入和测试壳清理均通过，未扩期限/删除断言/跳用例。
未改 schema/HTTP/后端/依赖/正式包/布局/冻结来源；未重跑未改的完整计时和发送器长链。
不称 Android 全量/覆盖率全局校准、后端SQL联合或人工验收通过；计时及其余活跃度/
消费者、远端控制、正式 v5/重启/Worker/登录切换及 #160 其余联合门禁仍未完成。
本机 Docker 未执行；未正式安装、清库或部署。

### 待接受新轮的离线录入与编辑（2026-10-09，Issue #332）

完整 `NextRestartWorkflowTest` 新增 12 项，使用真实 Room、账户存储、编辑/习惯仓库与计时
writer、原来源、socket 及实际 runtime。覆盖连续两轮离线计数/原日规则、历史撤销、实际
打卡录入/撤销、新轮连续编辑与真实 Plan revision 桥接、旧轮普通编辑不成为新轮父依赖、
开始/取消及下一次重启的原出生、真实 ACK 已提交但 Plan 追赶中断后的单次同步恢复、
损坏原来源/Plan proof、旧私有编码冷重放，以及 replacement 的 deferred 最终 COMMIT
外键故障整笔回滚/冷重试。新增计时链验证 start/cancel，不冒称新增真实一分钟完成验收；
相邻计时服务完整类保留原实际完成条件及断言。

最初缺扩展导入构建失败 `89dab80e4267441385f9b5008a1cedb6`；随后核对实际计时票据接线，
构建阶段主动取消 `ed348c00f31145fabc53d38d3fa14f5f`，真实进程退出后才修改。新增 socket
夹具作用域错误构建失败 `07211dd0da37472c92da03cb830cb969`。三次均未执行行为测试。
合批修正实际 writer、缺省编码兼容及中断追赶后，20 个完整受影响类 284/284 全部通过，
无失败/错误/跳过，connected 21m17s，证据 `32d84221edcb43dfb3638670085ace45/targeted.json`。
矩阵包含核心请求、结构因果长链/纯合并、计时请求/开始顺序/writer/小组件、计数日规则/
全部事实证据/当前轮读取、round 普通/计时/writer/目标删除、运行时与结构/挑战恢复。

收尾审查加强陈旧票据用例：先构造合法计数日规则，断言实际旧票据拒绝原因及整笔回滚，
再证明新票据确可录入。生产 diff SHA-256 保持
`1c303a658249991ec56c58328a932e39311942da854d9460ab7caec781f41bb8`，新增绑定模块 SHA-256
保持 `9bc34ebf2c9c6e45eb312ac6cf84a871e678b80f04c7f33f745c53000d5b176e`。
仅重跑完整 `NextRestartWorkflowTest`，最终 28/28 全部通过，无失败/错误/跳过，6m22s，
独立证据 `6f12c6efb087487196fce2bdebd04e95/targeted.json`。两次 root 51 项、构建/lint/
警告门禁、APK/发现/XML/新覆盖输入与 testbed 清理均通过。不拼接为 312 项或全量通过，
没有重跑未改迁移/后端，不改冻结 schema、正式包、v4、UI、单项/批次上限或测试断言。
socket 不替代后端 SQL 联合验收；统一本轮打卡/计时及其他消费者、正式激活、全量/人工/
外网/NAS 验收仍未完成，本机 Docker 未验证。

### 离线重启内部链验证记录（2026-10-09，Issue #332）

新增完整 `NextRestartMigrationTest` 和 `NextRestartWorkflowTest`。真实文件 Room 验证
冻结 14→15 的旧行/DDL/原冻结字节不变、两张空私有表、错误 identity/占表/最终验证失败
整体回滚及冷重开。真实 producer、账户存储、socket 和内部 runtime 验证连续两次离线
重启、真实配置后继接受后才物化 revision、start/cancel 终态等待、响应丢失原字节重放、
日志先于本地 ACK 不造接受、永久/暂时拒绝、账户/原来源变化、合法 JSON 替换原文拒绝、
Plan proof 晚期副作用/接受写入故障回滚及远端墓碑不得级联待同步重启。
socket 边界不是实际后端 SQL 联合验收；新增接受故障用例是提交前故障，不能称为新增
重启专属 deferred 最终 COMMIT 故障证明，相邻已有最终 COMMIT 矩阵仍保留。

初次构建失败（`06fc27c0422148348200330a850303eb`）修正新响应夹具参数；随后构建/lint
通过但发现拒绝非 Unit JUnit 方法（`4ef961cc114e4648800452a678df310e`），均没有行为通过。
完整受影响 32 类/313 项实际执行 312 passed、1 failed、0 skipped，17m54s，证据
`cfa44da6d826455e8ba095e3083b8345`：新增配置链夹具漏传真实编辑票据，生产拒绝正确。
收尾后合批补真实票据、原文绑定、逻辑顺序、UTC 等价锚点及删除保护，再执行全部受影响
完整类：`NextRestartWorkflowTest`、`NextRestartMigrationTest`、`NextChallengeRestoreTest`、
`NextRoundSyncRuntimeTest`、`NextSyncRuntimeTest`、`NextStructureRestoreTest`。
最终 6 类/75 项全部通过，无失败/错误/跳过，connected 4m38s，独立证据
`8893279b8035401199d34a9e9646c9c9/targeted.json`。根工具 51 项、构建/lint/警告门禁、
APK/发现/XML/新覆盖输入及 testbed 清理通过。迁移旧 schema 1–14 没有改写。
不拼接成 313 项或 Android 全量成功，不重复执行未变迁移/长链矩阵；未执行正式 UI、
新轮后继离线录入、后端 SQL 联合、人工、外网或 NAS 验收，正式包未安装或清除。

### 按风险选择验证范围（2026-10-07 用户决策）

日常开发不再为每个小修改执行全量测试。先明确受影响入口、调用方和持久化边界，再选择下表范围；
相关修改合并成可审查的一批，修复完成后验证，不在每个中间编辑后重复构建或全量执行。

| 改动 | 日常最低验证 | 升级条件 |
| --- | --- | --- |
| 文档、验证工具、纯任务容量配置 | 根工具回归；受影响命令/实际配置检查 | 改变测试执行路径时增加对应定向真机 smoke；不因工具修正重跑全部业务用例 |
| 局部 Android UI、算法、仓库修复 | 构建/lint，以及受影响的完整测试类和必要相邻类 | 公共接口、生命周期或其他消费者受影响时扩大范围 |
| 数据库、账户、时间、同步状态机 | 受影响模块的完整矩阵，包含迁移、事务回滚、冷重开、隔离、取消及精确重试等相关场景 | 无法可靠界定影响，或正式接入跨模块流程时执行联合/全量验证 |
| 局部后端修复 | 锁定格式/静态/类型检查和相关完整 pytest 模块，保留 warning 插件 | 共享基础设施、协议激活、数据库框架/工具链升级及关键集成执行全量 |
| 关键联合接入、阶段收尾、发布 | 全量后端与 Android 门禁及适用人工验收 | 外网/NAS等未执行场景明确登记，不表述为通过 |

范围依据写入 PR：变更影响、选择的测试类/模块、实际执行结果、推迟的联合/人工验收。
定向通过只证明所选范围，不代替阶段全量验收；失败、取消及旧运行片段不能拼成全量成功。
若连续运行得到相同失败证据且源码未变，先定位原因，不通过反复重跑碰运气。
测试新增应针对不变量和关键失败路径，不为每个内部实现细节重复搭建昂贵的端到端场景。
优化公共夹具/等待/数据库生命周期须保留所有业务断言，独立证明没有泄漏或收尾缺失；
不缩短真实计时业务要求、不扩大单项期限、不删除有价值用例来换取速度。

### Android 改动

同步问题展示的日常矩阵为完整 `SyncProblemReaderTest`、`SettingsViewModelTest`、
`SyncProblemsDialogTest`，以及受影响的 `NextCoreRequestStoreTest`、
`NextStructuralCausalStoreTest`、`NextRestartWorkflowTest`、`NextRoundOneTimeStoreTest`、
`NextRoundTimerStoreTest`、`BusinessSyncRepositoryTest`。验证真实账户/Room 的冷拒绝读取、
全部表与偏好不变/不联网、普通待发送非问题、依赖/重叠/计时开始规则、权限变化、
原始类型/结果哈希/孤立档位拒绝、同数量内容变化、取消和迟到发布，以及只读窗口不出现
旧版恢复操作。这不是人工恢复操作、真实后端联合幂等、正式导航/手机平板人工验收，
不代替 #160 收尾的全量门禁和人工验收。

人工恢复（D-020）实现后的最低矩阵不能沿用上述只读展示结果。除新增完整恢复/审计迁移类外，
需按实际变更覆盖以下现有完整类组；相关修复合批后执行，按真实耗时组织多个定向批次，
不拆方法、不降低断言、不把各批结果拼称全量。规划本身不表示下列测试已经执行：

- 发送/因果/准入与普通结构：`NextCoreRequestStoreTest`、`NextStructuralCausalStoreTest`、
  `ProtocolNextActivationBarrierTest`、`NextOrdinaryResultStoreTest`、`NextRoundOperationStoreTest`、
  `NextPlanDeletionWorkflowTest`、`NextBusinessWorkflowTest`、`BusinessSyncRepositoryTest`。
- 计时/计数/事项/轮次事实保护：`NextTimerRequestStoreTest`、`NextRoundTimerStoreTest`、
  `NextCountDayWorkflowTest`、`OneTimeLocalIntentStoreTest`、`NextRoundOneTimeStoreTest`、
  `NextRestartWorkflowTest`、`NextRoundWriterWorkflowTest`。
- 恢复/导入/调度与正式问题入口：`NextSyncRuntimeTest`、`NextRoundSyncRuntimeTest`、
  `NextConfigImportRepositoryTest`、`NextConfigReplacementPreviewTest`、`NextConfigReplacementRepositoryTest`、
  `SyncProblemReaderTest`、`SettingsViewModelTest`、`SyncProblemsDialogTest`。

检查完整原来源退休后仍可审计但不能发送/作为 ACK 前驱，拒绝初始创建不污染出生票据或
阻断无关同步；受保护真实事实/计时/日规则和已接受数据不变。验证最终 COMMIT 回滚、
旧预览/迟到 HTTP、确认提交后取消的冷重试不覆盖新编辑、外键/名称/策略锁和异常触发器、
孤立/损坏/超限/分块审计、旧 v4 屏障、导入阶段真实 ACK，以及受支持的备份/账户清理。
新增 Room 版本还需对应新完整迁移类和受影响旧升级类，不改变旧 schema 或推断历史放弃。
确认按钮是正式跨模块接入点：除定向完整矩阵外，仍须阶段联合/全量及手机/平板人工门禁；
根文档检查、构建/lint、脚本 HTTP 或旧 CI 不证明人工恢复可用。

2026-10-10 人工恢复依赖分析内部步骤：授权 MI6/API35，完整
`NextRecoveryDependencyGraphTest` 14/14，0 failure/error/skipped；
`2beafb6e535b47478066c1eef1e32d30/targeted.json`，build 2m15s、connected 34s、XML 7.596s。
生产文件 blob `5b926b3783143d10597c166febf1ec867ad09cc6`、测试 blob
`1c9524c7fe3d46e12be636eb41ead7fb16056601`。10,000 节点完整迭代链 2.721s；
5,000 前置/5,000 后继的单阶段屏障 3.002s，不物化 25,000,000 条两两关系。
根 51、构建/lint/告警、实际 APK/发现/XML/新非空覆盖输入和两包清理通过，
150s/1500s 不变，未做全局覆盖校准。这是纯图分类/闭包/替代/循环/冻结输入验证，
输入证明是明确夹具，不是实际 SQL/HTTP 证据，不证明真实恢复扫描或数据库吞吐。
实际证据读取、审计/schema、投影恢复、确认和消费者尚未接入；现有恢复按钮未启用，
未安装正式 APK/部署/清库/合并，未执行真实后端联合或人工/阶段全量验收。

2026-10-10 审计持久化内部步骤：Room 16→17，schema 1–16 和旧迁移未改，新增三表；
完整受影响迁移/基线/升级共 18 类，加 `NextRecoveryPayloadStoreTest`、
`ProtocolNextActivationBarrierTest`、`NextCommonRestoreTest`、`NextStructureRestoreTest`、
`NextChallengeRestoreTest`、`SyncProblemReaderTest`、`SettingsViewModelTest`，合计 25 类。
授权 MI6/API35 的独立 `fc9ad60ee5b848f987117e57a215736c/targeted.json`：
215/215，0 failure/error/skipped；connected 5m51s。根 51、构建/lint/原告警预算、实际
APK/发现/XML/新非空覆盖输入及两包清理通过；150s/1500s 不变，不做全局覆盖校准。
此前 `3626b56560264d9881ce042570d5603e` 因新 API opt-in/夹具数组类型告警停止于构建门禁，
`7904ba3ccc9146a7b36ba1ec325ff73d` 因调用者写错设置测试包名停止于发现；两次均没有
行为通过证据。修正声明/类型和选择实际完整类，不增加预算、不删测试、不拼接旧结果。

实际验证包括全部 32 个旧实体行/DDL/冻结日志保留，新表初始为空，伪 schema 身份、
占用第二/第三表和最终 Room 验证失败的事务回滚与冷重试；外键保留原来源、账户清理，
三种孤立审计拒绝所有旧写入口，迟到游标触发器篡改任一新表回滚业务和游标。
字节存储覆盖冷重开、缺/额外/损坏/错类型/超长块与键、重复/无父写、写触发器、取消、
严格原 16 字段与整数/SQL 字节摘要，以及 2 MiB CursorWindow 以上的合法转义来源分块往返。
生产迁移/payload/source blob 分别 `0217db2687fb9ea8bfe8a2b61555f31a12cf43d0`、
`5aaa6671c7f5f094c84166ac84ddd7840dd95542`、`585166ec8929d08e89119b0b2a14f5c93ca92228`；
新迁移/存储测试 blob `a1cce5257fdfea26ef8d24b25345f7295c535c6e`、
`6917e9ac8835ea3cda4771a5daea5ef9844826fc`，schema17 blob
`bfe324f104f4dcefba517e0f53df6686bf1de686`，identity `dba3a0b170547a938427cec11c066c9e`。
本结果不是完整审计组/实际 SQL 图/投影确认及消费者恢复可用证据；按钮未开放，正式包未
安装/清除，无新 PR/精确提交 CI、后端联合、阶段全量、业务备份恢复或人工/外网/NAS 验收。
继续接完整恢复链后，按 D-020 的相应矩阵及关键接入联合/全量门禁验证，不重跑未变内部用例
凑进度，也不能据本次定向结果放宽完成条件。

2026-10-10 原请求共享证明/拒绝初始创建修复：授权 MI6/API35，18 个完整受影响类
首轮 282 项，281 passed/1 failure/0 error/skipped，`9d5d3da204bd4faabe48ffa3beee527d`；
build 2m57s、connected 24m04s、XML 1420.4s。唯一失败是新 HTTP 夹具把 changed_at
写成旧时间、与实际 ACK 实体 updated_at 不一致，生产下载校验正确拒绝；不是全批通过。
32 层完整因果用例 115.549s 通过，未触发 150s 上限。已通过且未受随后夹具修改影响的
17 完整类：NextBusinessWorkflow8、NextCoreRequestStore47、NextCountDayWorkflow9、
NextObjectCreation12、NextObjectEditor9、NextOrdinaryResultStore12、NextPlanDeletionWorkflow7、
NextRestartWorkflow39、NextRoundOneTimeStore9、NextRoundOperationStore21、
NextRoundSyncRuntime10、NextRoundTimerStore13、NextRoundWriterWorkflow13、
NextStructuralCausalStore25、NextSyncRuntime12、NextTimerRequestStore11、SyncProblemReader16
（均为相应 Test 类，共 273 项），不重跑未变类或将分批结果写成全量。

确认进程与两测试包退出后，仅修正新响应的完整时间绑定并保留非预期异常原因，完整
NextRejectedInitialWorkflowTest 复验 9/9，0 failure/error/skipped，
`2fff364740cc48649125a69634e14eb4/targeted.json`；build 22s、connected 1m27s、XML 65.25s；
首轮原 XML 保留在该次 prior-results。真实 Room/DataStore/HTTP 验证原生产创建和永久拒绝、
冷重开、失败习惯不能获得动作出生票据、独立编辑两次同步并保留全部原字节/失败且无成功
时间；另覆盖完整暂时错误、真正响应丢失、未发送来源证明、SQL 错类型/损坏原日志/依赖/
结果、账户/设备/epoch/伪检查点、只读离线与摘要变化及部分放弃成员拒绝发送/迟到 ACK。
根 51、构建/lint/原告警预算、实际 APK/发现/XML/新非空覆盖输入和两包清理通过；
150s/1500s 不变，全局覆盖校准未执行。首轮批次已接近 25 分钟，后续相同风险矩阵
应按已测完整类耗时分批，而不是延长期限、方法过滤或删断言。
原请求证明/Core/初始读取/DAO 的 blob 分别 `df969419277ac0a0bd70ed26904cd64738dacf5e`、
`a82c9e9ba2f6bf573358a2cb3e101cb8ce3efc09`、`e323133e23bbb67da1c7051417c292aa12028cdc`、
`79db5b0d58feedaa0b126c22ff2257fce5902705`；新测试 `e00e3982b143fab6c6a7e4bd7a93458f999b8e4d`。
本批不是完整实际依赖图/退休终态/投影确认交付；按钮未开放，无正式 APK 安装/清除、
新 PR/精确提交 CI、后端联合、阶段全量或手机/平板/外网/NAS/Docker 人工验收。

2026-10-10 原结构链只读证明：授权 MI6/API35，首轮完整
NextRecoveryStructuralLineageTest11、NextStructuralCausalStoreTest25、NextCoreRequestStoreTest47、
NextRoundOperationStoreTest21、SyncProblemReaderTest16，120/120，0 failure/error/skipped，
`bdb6589838bc472dbd521e0f9e9689e8/targeted.json`；build 2m11s、connected 8m、XML 452.6s。
原 32 层完整因果用例 118.85s 通过，未改变 150s 单项/1500s 批次期限。
此后只在新恢复读取器添加接受请求的完整轮次历史存在性检查及 3 个边界用例，未修改
另外 4 个既有类的生产路径，不重跑它们，也不拼接为最终 123/134 项或全量门禁。

最终完整 NextRecoveryStructuralLineageTest 14/14，0 failure/error/skipped，
`91998bc979bf4b78ae0286d3a6e1db27/targeted.json`；build 30s、connected 1m34s、XML 73.35s。
真实 Room/DataStore、生产编辑/删除、原 HTTP 冻结/拒绝/实际 ACK/受控替代和冷重开验证：
原 A→B→C 前驱与逻辑/实际身份；永久拒绝根与从未发送后继；已接受祖先、拒绝替代和
响应丢失替代的原字节；来源缺失不等于 ACK；普通祖先缺失不得降为根；完整回执/依赖
损坏、矛盾拒绝、放弃成员、账户/设备/epoch 不符均拒绝；同实例失败后恢复 SQL 再读
不复用旧快照；预先取消不写数据；权限丢失仍可只读而同实例 resolve/发送继续拒绝。
指标删除使用实际来源和完整墓碑，不伪造 D-015 前驱。新增边界验证内部自洽但缺原轮次的
检查点不能借给已接受计划；无关 SQL 错类型历史不被扫描/计入本链；实际生产 pull 的
游标变化使聚合摘要失效、原链/队列和偏好保持不变。未声称中途取消、全类别闭包或
10,000 条实际 SQL/大正文容量已验收，原 32 层 sender 用例不代替新读取器容量验证。

此前 `d777508cf9d94e00ab80bcc53b229565`（build 1m59s）和
`02158e2a878f4d919450bda0d4a6c09b`（build 1m32s）分别因新夹具结果实体/编辑权威的
位置参数错误停止于编译；均无行为通过证据。确认进程与测试包退出后改为相应命名参数，
不删断言、不加告警预算、不放宽期限；后一次仅复验新的完整 14 项类。
根 51、构建/lint/原告警预算、实际 APK/发现/XML/新非空覆盖输入和两包清理均通过；
全局覆盖校准未执行。最终因果存储/描述符/新测试 blob 分别
`9e0490b4ef8173fd0ddbd01bcd60265494b25337`、`73214ffbfc2514b6e83021a03730f0f16267c498`、
`ec1199328c89ac3b766e821e80c5c8897e8f969d`。
没有正式包安装/清除、恢复按钮、队列退休、投影确认、新 PR/精确提交 CI、后端联合、
阶段全量或手机/平板/外网/NAS/Docker 人工验收；默认 v4、Room/schema、后端和既有 UI 不变。

2026-10-10 原跨队列捕获前沿：首轮完整 NextRecoveryCapturedFrontierTest8、
NextCountDayWorkflowTest9、NextRoundTimerStoreTest13、NextRoundGoalDeletionTest14、
NextRecoveryStructuralLineageTest14，共 58 项，50 passed/8 failure/0 error/skipped，
`5eb4c847b6634408988075e186fba51a`；build 1m28s、connected 5m34s、XML 308.012s。
8 项失败均在新夹具初始化：从计数习惯复制目标却保留 targetValue=10，原领域规范化要求
目标为 1，生产投影校验正确拒绝。4 个未变相邻类的完整 50 项通过，不重跑或拼接为全量。

确认进程和两包退出后仅修正新目标夹具的字段，不改生产源码或断言；最终完整新类
8/8，0 failure/error/skipped，`bb64ba1ed8e24410b7b2f02089e6ad0c/targeted.json`；
build 18s、connected 1m07s、XML 46.073s。首轮完整 XML 保存为该次 prior-results。
实际生产 round producer/typed editor、Room/DataStore 验证首次计数的原配置和后续
首条请求依赖、目标增大不改原日规则、计时原开始政策/水位不随后续编辑变化、暂停的
实际会话/序号而非伪 ACK、已脱离目标的原子项依赖、SQL 错类型/日规则损坏、账户/
设备/epoch 拒绝、失去权限仍可只读，以及真实 HTTP 丢失后保持未知状态和冻结字节。
实际本地重启→新轮编辑验证捕获引用保持未确认，不制造接受或丢掉原重启队列；各条
读取及冷重开均保持业务/队列/偏好，不调用 HTTP/prepare 或创建审计。

更早 `d1ae73ec635f441bba40f3550d7eeb87` 的 build 1m47s 虽成功，但新夹具 SQL
异构数组推断产生 1 条新增 Kotlin 告警，被原预算门禁拒绝，没有行为通过证据。
显式声明数组类型后再运行原完整 5 类；未放宽告警预算、150s/1500s 期限或删除断言。
根 51、构建/lint/原告警预算、实际 APK/发现/XML/新非空覆盖输入及两包清理通过，
不做全局覆盖校准。最终新生产/测试 blob 分别
`1a062addd72d9a31bcf040de7c4b8448cc1d64b2`、`072100c3a2d8040be81d1696fc8e8a32503b1aa5`。
没有全类别图/会话序列索引、事项 CAS/导入、退休/投影确认、容量/备份恢复、正式 UI、
新 PR/精确提交 CI、后端联合、阶段全量或手机/平板/外网/NAS/Docker 人工验收。
结构受控替代后的首次离线计数及跨队列顺序仍待实际索引组合验证，不由本批简单前驱
用例替代。没有正式包安装/清除；默认 v4、Room/schema、后端和既有 UI 保持不变。

2026-10-10 受控替代后的计数出生修复：授权 MI6/API35，先新增两条实际替代/首次计数
回归，完整新类 10 项中 8 passed/2 failure，`e08e82b8ec014a5981b3926627891ada`；
build 27s、connected 1m20s、XML 58.891s。两项均证实原 bind 将实际替代 ID 当作有独立
D-015 依赖的身份，首次离线计数事务因缺记录回滚，不能作为通过证据。
中间修复批 `4e20e32995ed475794b7fc53c008c3e7` 完整六类 115 项：112 passed/3 failure，
build 2m45s、connected 6m29s、XML 365.297s。两项暴露中间方案错误要求规则等于未确认
替代目标（本地仍显示原目标），另一项是新增夹具 date 未归一为业务日零点，生产完整
投影校验正确拒绝。合批修正为出生时明确冻结规则来源、保留真实 ACK 不一致阻塞，并
修正夹具日期，不放宽校验。随后 `88831a523dda4be7a73225745d189ffa` build 1m54s，
执行到 39/117 时主动中止以移除补丁对每条普通操作多余的权限读取；确认进程和两包
退出后改为仅实际替代的首条计数按需捕获权限。中止运行不计通过。

最终同一生产/测试源码分两个独立定向批次，完整类无重复，均 0 failure/error/skipped：

- NextCoreRequestStoreTest47、NextCountDayWorkflowTest11、NextRecoveryCapturedFrontierTest11、
  NextRecoveryStructuralLineageTest14、NextRoundOperationStoreTest21、NextRoundWriterWorkflowTest13：
  117/117，`86de954d73de400ca767d1bc9073249a/targeted.json`；build 1m44s、connected 6m58s、XML 394.215s。
- CountConsumerWorkflowTest7、CountFactEvidenceTest5、CountRoundConsumerTest11、NextBusinessWorkflowTest8、
  NextRoundGoalDeletionTest14、NextRoundTimerStoreTest13、NextRestartWorkflowTest39、NextStructuralCausalStoreTest25：
  122/122，`6b99519af08945c08d74d3b487ec1c15/targeted.json`；build 7s、connected 18m17s、XML 1074.438s。

生产编辑/首次计数、真实 HTTP 丢失与原字节重放、cold reopen、结构实际 ACK、day/数量展示、
损坏替代/原来源与错类型/借用元数据拒绝验证：plain/round 均可在未知替代结果时本地保存；
逻辑依赖正确，实际确认目标不同时保留原规则和事实、阻止发送而不产生传输或假 ACK。
先出生再替代的旧来源保持无该字段，不追随新的规范化目标。元数据未进入实际 HTTP。
32 层完整因果用例 121.211s 通过；原 150s 单项/1500s 批次、告警预算及断言不变。
根51/build/lint、实际 APK/发现/XML/新非空覆盖输入和两包清理通过，未做全局覆盖校准。
模型/日存储/producer/codec/因果存储 blob 依次为 `b72f254481989282093c3690cfe9da851dc73c48`、
`921261612fba639ade686d70b3c5dadf8b60ce6a`、`d90216aa7391b02fb1f51ae065e64b16cc99a64d`、
`e7524ef4ca0473ea7784298617d34e8d09c22386`、`de68e84209cf5255ae9934efd9d467e8ff483d63`；
新测试 blob 为 `b8646282f7abcf88fc866fdd109c1d32710009a8`、`d9a006090a862babede4d3a01873fe24e8a3198d`。
仅此后更新文档；这是两批 239 项定向验证，不是全项目/后端联合/精确提交 CI 或人工验收。
完整索引/依赖闭包、退休/投影确认与正式恢复入口仍未实现；默认 v4、Room/schema、后端、
已有 UI 和业务规则不变，无正式 APK 安装/清除、部署、新 PR 或合并。

日常定向真机入口按完整类选择，不接受方法、包、通配符或外部参数注入：

```bash
ANDROID_SERIAL=<设备序列号> ./tools/verify android-targeted \
  com.dayforge.data.repository.NextCoreRequestStoreTest
```

一次可显式选择多个相关类。入口复用构建/lint、真机与跨 worktree 锁、独立 testbed、官方
`log=true` 发现、150 秒单项/2700 秒双层批次上限和进程取消收尾。每个选定类必须发现实际用例，
包含参数化展开；真正执行使用同一类集合与 `log=false`，新鲜 XML 身份必须与发现集合完全相等。
缺项、额外项、重复、跳过、失败、无效耗时、缺失/空覆盖率、APK 改变或清理失败均拒绝通过。
定向结果保存为独立 `targeted.json`，注明选择范围、身份、APK/发现/XML/覆盖率输入 SHA-256；
不执行全局覆盖率校准，不生成 `complete.json`，不声称全量通过。选择错误不得静默退回全量。
这是对完整类的显式验证，不是用过滤隐藏全量门禁中的失败。

全量门禁保留为关键集成/阶段收尾入口：

```bash
ANDROID_SERIAL=<设备序列号> ./tools/verify android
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

后端作业上限 40 分钟。托管 Android 冷构建在两个独立 runner 上执行，固定检查 `android` 汇总两项结果。目标包含 Android 时，两项均须成功。GitHub PR #402 的两次原失败保留。20 分钟与 40 分钟构建均已产出调试应用、隔离应用及 lint 报告，均未完成完整测试 APK。两次日志均在测试 Kotlin 编译附近结束，未记录内存溢出或具体编译错误。

| 托管构建 | 固定 Gradle 任务 | 命令／步骤／作业容量 |
| --- | --- | --- |
| 应用与 lint | `lintDebug`、`assembleDebug` | 30／35／40 分钟 |
| 隔离应用与完整测试 APK | `assembleDeviceTest`、`assembleDeviceTestAndroidTest` | 60／65／70 分钟 |

PR #402 第三次托管运行 `45001437577` 已在独立 runner 完成应用与 lint。完整测试 APK 构建在 3600 秒内停留于 `compileDeviceTestAndroidTestKotlin`。约第 15 至 57 分钟，Kotlin daemon 老年代占用 99.98%–100%，Full GC 累计耗时增加约 2523 秒，宿主可用内存最低仍约 6.2 GiB，cgroup 未记录 OOM kill。该次测试 APK 未产出。

本机同一编译任务在 3 GiB 出现 `GC overhead limit exceeded`；4.5 GiB 配合单个 Gradle worker 的定向预编译通过原空告警预算。项目默认 Kotlin daemon 上限现为 4.5 GiB，Gradle/lint 仍为 3 GiB。托管完整测试 APK 构建单独传入 `-Pkotlin.daemon.jvmargs=-Xmx6144m`。采样从实际 Kotlin daemon 启动参数中仅记录独立的 `-Xmx` 字段，可与声明容量和 GC 变化核对。完整托管构建是否成功以对应提交终态为准。

每个 runner 独立检查原编译告警预算，保留构建日志和实际产物 SHA-256。完整测试 APK 构建每三分钟记录最近报告的 Gradle 任务、Gradle/Kotlin 进程累计 CPU 和驻留内存、可取得的 Kotlin GC 计数及宿主内存数据，JSONL 和 Actions 日志中的简要采样可用于区分持续编译、内存压力和长期无进展。设备上的测试仍从原真机入口执行，本地 `android-build` 仍一次执行四项任务。
后端整套锁定串行测试增长后，两次托管运行持续通过到 90%/91% 才触及原 15 分钟作业上限，
因此历史上先调整为 25 分钟；不改变测试范围、断言、告警预算或原用例内部期限。
取消的运行仍是未通过，不能把延长作业容量当作修复挂起或验证成功；必须取得精确提交的完整结果。
2026-10-11（Issue #379）：PR #378 的精确提交 `fd242204aec6b78858484f6460182a1971a4c136`，
CI `38074311738` / 后端作业 `114277987220` 被官方标记超过 `25m0s` 后取消。
取消前仍连续通过 `test_v5_production_sync.py` 的完整计时及最终 COMMIT 故障恢复用例，
最后进度为 92%，没有末尾单项失败或挂起的证据，但整套仍未通过。按 25/0.92 粗估
整套约 27 分钟，并为余下用例、主机波动、环境准备与清理留出有界余量，采用 40 分钟。
依据用户 2026-10-10 的实测必要扩容授权；只调整后端整套作业，不过滤、并行化或追加重试，
保留锁定依赖、完整串行 pytest、Ruff/格式/类型及原告警门禁。根回归同时拒绝旧上限、
缺失/错层级/重复赋值；不改变 Android 单项期限或批次，也不代替生产恢复性能整改。
当前完整结果必须以该配置的精确提交 CI 为准；原取消的 92% 不能沿用为通过证据。
真机测试单项上限 150 秒（含完整一分钟计时）；当前完整三片每片上限180分钟，定向批次仍45分钟，
同时约束Gradle任务与包装进程。仅完整配置替换和真实恢复两方法沿用已批准的300秒例外。
以下容量变更流水保留当时实测，不作为当前配置；2026-10-13审批及范围见本页顶部。
用户于 2026-10-05 确认完整测试改为固定三个顺序批次，以容纳增长的真实图标界面集成测试及
Gradle 收尾；全量模式不支持任意扩批或用户过滤，单项上限不变。用户于 2026-10-07 批准将整批容量由
15 分钟调整至 20 分钟：完整发现增长至 1633 项，第三批在原期限内持续完成 513/555 项、无单项失败，
剩余 42 项在先前完整运行中约需 98 秒。历史耗时仅用于容量估算，不作为当前通过证据；
新增 32 段真实因果链仍须在原单项期限内完成全部确认及断言。此前两批证据仍是历史记录，
不能作为当前三批门禁通过的证明；任意一批缺失或损坏均拒绝生成成功清单。
超时属于失败，不能通过提高时限掩盖未结束的协程或挂起的测试。
后续容量评估先检查原始运行器身份/进度、单项耗时、资源日志及进程收尾，区分真实挂起、泄漏、
重复开销与正常测试增长。已有证据相同且源码未变时，不反复完整重跑来碰运气；真实问题先修复，
正常容量不足按实测单独规划并经用户确认。容量调整不允许放宽单项期限、断言或失败/覆盖率校验，
也不以过滤用例、调整类名分布、追加任意批次或拼接失败运行取得全量通过；容量修正按上述风险规则
验证，完整门禁在下一次关键联合接入/阶段收尾执行，不能把旧片段沿用为当前通过证据。
同日用户随后明确批准每批 25 分钟（1500 秒），覆盖 Gradle connected 任务与 Python 包装进程两层。
此前只提高包装容量，原 Gradle 15 分钟上限仍在，导致新一轮在 520/555 项、无单项失败时取消。
根工具回归同时核对实际 Gradle 任务块、包装容量与原 150 秒单项设置，拒绝旧容量、错任务、缺失或
重复赋值及单项期限改动，防止再次发生两层错配。被取消的部分结果不代表完整通过。
用户同日要求按改动风险和影响范围验证，不再因小问题重复全量；本次纯容量修正采用根工具回归与
实际 Gradle 配置检查，完整门禁留到关键联合接入/阶段收尾，不把局部结果拼成全量成功。
2026-10-10 用户授权根据实测区分用例/实现缺陷与整批容量，必要时扩容。
原129项定向批次 `7cb390d656a2475eb151da19bef10fac` 在1500s取消，70项完成，
0报告失败/跳过，但没有完整XML或成功清单，仍是未通过；原始运行器日志保留于下一次
`a345cddd9ec641d2829ee054d23ec143/prior-results`。逐项TestRunner起止显示已完成70项
合计1460.491s：配置替换18项1178.257s、计数消费者11项64.365s、捕获前沿20项102.853s、
结构链16项62.171s、重新挑战前5项52.845s。最长148.681s，没有单项失败或达到150s的证据；
取消时第71项刚开始。未改的重新挑战39项此前完整XML为510.538s，事项11项38.656s、
计时13项103.510s仅用于估算，不能沿用为当前通过。矩阵预计约35分钟，25分钟无法容纳。
因此将包装与Gradle connected任务两层统一设为2700s（45分钟），留有有界容量余量。
单项150s、完整类/全量三批身份、断言、告警/覆盖率及取消清理均不变；托管构建仍20分钟、
Android/后端CI作业仍25分钟。根回归拒绝两层错配、旧900/1200/1500s及单项期限放宽。
这是实际正常串行用例总量导致的容量修正，不是挂起或生产性能修复，也不证明150s边界
具有充足余量。被取消的70项不算通过；最终源码另跑完整类定向验证，不拼成全量成功。
全局文件锁保证本机不同 worktree 的 Android 验证不并行；各 Gradle 调用使用独立 single-use daemon，
取消/超时终止并等待本次包装进程，随后仅 force-stop/卸载两个精确 testbed 包，再释放锁。
不得使用全局 Gradle stop、杀无关进程、清除正式 App 或从失败运行遗留文件拼出成功。
后端全量 pytest 和根工具测试也会验证同一跨 worktree 文件锁；在同一主机上不得与 Android
门禁并行，否则验证入口探针会因真实锁被占用而失败。联合验证按 `tools/verify all` 的
后端→Android 顺序执行，不能关闭锁或跳过探针规避互斥。
外部 Gradle 属性/环境注入 instrumentation 参数会被拒绝，托管 `android-build` 不发现/安装/执行测试。
工具回归使用临时生成物、伪命令边界和真实短命子进程验证顺序、缺批/漏项/重复、旧结果排除、
覆盖率缺失/损坏、APK 改变、过滤注入、链接目录拒绝、超时 join 与锁重用；这些不是 Android 行为测试。
运行器依据：[AndroidJUnitRunner 分批文档](https://developer.android.com/training/testing/instrumented-tests/androidx-test-libraries/runner)
及 [log-only 定义](https://github.com/android/android-test/blob/main/runner/android_junit_runner/java/androidx/test/runner/AndroidJUnitRunner.java)。

Android lint 使用官方 `android/app/lint-baseline.xml` 记录已有问题，并将所有未进入基线的
warning 提升为 error。Kotlin、javac 与 Android 资源编译警告由
`android/compiler-warning-budget.json` 按“类型、规范化消息、最大数量”登记，
`./tools/verify android` 会拒绝未知警告和数量增长。编译任务可能命中缓存，因此只有干净、
完整重编译后观察到的减少才可以用于下调预算；主机 SDK/命令行工具不匹配之类的环境提示
不属于代码警告预算。

编译容量与测试容量分开验证。PR #373 当时将 Kotlin 堆设为 3 GiB、Gradle 堆保留 2 GiB；
由 PR #373 精确 head 的 CI38012840531 attempt1 在 compileDeviceTestKotlin 报
GC overhead / OOMErrorException（build5分45秒）触发，不调整原测试/构建期限。
纯编译配置变化先核对实际属性、根检查及精确 head 的远端 android-build 冷编译；
不因堆参数变化重跑未改业务矩阵，不沿用先前真机/全量结果声称当前行为已验收。
CI 的 build/lint/告警结果与测试结果分开记录，原失败继续保留；一次成功不证明不存在
编译器泄漏或所有容量问题。后续受影响业务、联合/阶段收尾仍执行既定门禁。
`AndroidGradlePluginVersion` 和 `GradleDependency` 依赖实时仓库元数据，同一提交在不同缓存中
会产生不同结果，因此不进入 lint 门禁；锁定版本的升级必须通过独立的工具链/依赖审查 PR，
不能据此忽略编译、运行时弃用或其他静态分析问题。

Room schema、计时、后台任务或 Android 平台行为变化时还需要相应 instrumentation/真机测试。仅含 TODO、没有断言或没有执行路径的测试不计为有效覆盖。

严格计时失败读取的受影响矩阵包括完整 `StrictTimerFailureTest`、`DurationDayAllocatorTest`、
`TimerTransitionDaoTest`、`CapturedDayStatisticsTest` 和 `NestedViewModelTest`。
`StrictTimerFailureTest` 使用真实文件 Room 验证跨午夜待结算不写完成/分摊/outbox、暂停不计时、
确定的更早/更晚断签优先、捕获时区/DST/绝对时限上界、损坏片段拒绝、冷重开、正常 stop/cancel
以及 App/小组件共同判定；不修改手机时钟，不冒充完整计时服务或新轮次同步验收。
实际会话资格仍由原服务及开始规则测试覆盖；只读待结算上界不是完成阈值证明。

挑战轮次契约采用同一 `contracts/next/challenge-rounds.json`：后端完整
`test_challenge_round_contract.py` 与 Android 完整 `ChallengeRoundContractTest` 验证 UUIDv5
初始基线、整数/修订上界、严格类型、轮次及计划前置条件、未结束计时拒绝、精确创建绑定、
旧页不回退、连续增量与完整恢复、原设备限定操作命名空间及输入不变性。相邻验证包括
`test_one_time_sync_contract.py` / `test_next_contracts.py` 和 `OneTimeSyncContractTest` /
`ContractIntegerTest`。这些是领域契约测试，不是迁移、账户授权、真实 SQL CAS、冷恢复或
在线同步验收；持久接线完成后必须补对应矩阵，不能将有效序列化记录当成接受或写权限。

后端持久化由完整 `test_challenge_storage.py` / `test_challenge_migration.py` 验证实际增量迁移、
旧全行/DDL 不变、无出生回填、最后 checkpoint/中间 DDL 回滚、跨账户同 UUID 及数据库复合外键。
真实 storage 验证两个设备依次争用旧头（不是并发压力测试）、原计划/能力/未结束计时拒绝、
原 ID 冷重放、新头不回退、出生/撤销/计时完成继承、计划/头/轮次/日志同保存点回滚，
以及真实 deferred FK 在最终 COMMIT 失败时全部原行不变、同意图重试成功。
受控实际 v5 HTTP 验证 JWT/API Token、
正倒计时、跨午夜暂停排除与完整 stop、提交后独立连接读取绑定、旧 stop 收据精确重放。
物理/逻辑 v4 往返验证完整轮次/头/旧事实；重新校验和的坏链、坏归属、错头、严格类型及旧版本标记
仍拒绝并逐表回滚。相邻矩阵包括完整迁移/SQLite 事务、v4/v5 同步及计时、日规则、一次性事项、
全部逻辑归档/账户复合引用/素材归档、物理备份及 HTTP 提交边界模块。此批不代表挂载重启 API、
共用操作收据/全客户端协商、Android Room/统计/完整恢复或正式重启入口已经完成。

后端挑战档位由完整 `test_challenge_profile.py` / `test_challenge_receipt_migration.py` 验证：
共享 wire 向量 `contracts/next/challenge-sync.json` 的完整 `test_challenge_sync_contract.py`
另验证原对象/副本 hash 不因 sidecar 替换、严格创建绑定和完整元数据，尚不是 Android 消费者验收。
真实 JWT/API Token HTTP 准入、严格档位/原来源集合、共用原收据、新头后的旧接受/拒绝重放、
旧冻结 v5 初始出生不改写、晚到旧轮事实/计时、同日新轮及共享计数日规则、撤销继承、
正倒完整暂停/恢复/stop/cancel、未终态重启冲突、目标级联/分离的完整子头检查、混合批次拒绝
不毒化后继操作、最终 COMMIT 失败整体回滚/原请求重试、坏响应/原 hash/结果/归属不推进游标。
物理与逻辑往返保留原 sidecar/原副本，重新校验和的坏收据导入逐表回滚；增量迁移只追加 NULL 列，
保持全部旧列/原请求不变，中间 DDL/最后 checkpoint 失败可重试，非空证据/离线禁止降级。
相邻完整矩阵继续覆盖既有 v4/v5 同步、完整计时、日规则、事项、迁移、SQLite/HTTP 提交与快照、
逻辑/物理/素材恢复及冻结契约；后端档位结果不能标作 Android/人工或正式启用验收通过。

Android 完整 `ChallengeSyncContractTest` 使用相同 `next/challenge-sync.json` 与
`next/challenge-rounds.json` 校验原 operation/command 不变、精确档位、唯一来源集合、重启
不可合并/删除、完整链和原出生、原 device/intent/revision ACK、冻结计数规则及空结果的严格元数据。
完整 `NextSyncHttpTest` 同时覆盖旧八类核心路径和新六个挑战档位：真实 socket/auth/DataStore，
单值 GET 标记与原副本头、冻结字节/数字/省略字段的丢响应精确重试、坏请求零私有流量、
坏或缺失证明拒绝、账户/副本/版本准入、取消时关闭 socket 并 join、无游标/注册发布及无旧路由回退。
相邻完整类是 `ChallengeRoundContractTest`、`OneTimeSyncContractTest`、`ContractIntegerTest`、
`NextCoreRequestStoreTest`；单独 HTTP 改动不重复执行全部迁移。真实 HTTP 夹具
不冒充服务端最终 COMMIT、Android Room 接受/轮次统计、正式 v5 调度或人工联合验收。

Room 挑战恢复改动须运行完整 `NextChallengeMigrationTest`、原全部生产迁移/新库/兼容升级类，
及 `NextChallengeRestoreTest`、`NextSyncRuntimeTest`、核心发送/计时接受/准入和相邻 HTTP/契约类。
13→14 对冻结 v13 全部旧列、原队列/字节、旧 cursor 列/约束逐项比较，检查空轮次表、旧档位 0、
DDL/最终 Room 校验失败回滚及冷重开；新增 cursor 列仅由这一迁移负责验证，旧 schema 不改写。
真实 profile HTTP→Room 测试覆盖分页/冷恢复、旧出生不跟随新头、共享 count-day、空页检查点、
原创建来源唯一性、缓存裁剪不删历史/出生、不重建删除计划、旧冻结队列不变、旧路径拒绝、
下载期间新增本地工作不提交、坏历史/出生/SQLite 类型/档位、账户/设备/epoch、晚期游标及
轮次写入触发器故障整体回滚、同响应重试仍审计历史。testbed 明确清理后外键/重开正常；
只读恢复不声明完整上传、计时命令归属、统计/UI 重启、正式协议启用或人工联合验收已通过。

普通 profile operation 的写入/接受由完整 `NextRoundOperationStoreTest` 验证真实文件 Room、
认证 DataStore、实际 round HTTP、丢响应完整 envelope 冷重试、无第二次 HTTP 的接受冷重放、
同日新轮共享原计数规则、旧回调拒绝/历史撤销继承、未接受事实撤销的原来源证明、
新增身份事务的显式基线、结构 replacement 保留原上下文、档位严格类型及账户/能力改变。
缺失/错误出生、侧表触发器修改其他业务、晚期收据损坏侧表和真实 deferred FK 的最终 COMMIT
失败均须保持原队列/业务/历史/游标，清除故障后同一原 delivery 可重试。
相邻完整矩阵包括核心 producer/sender/接受、结构因果/重建、计数日、计时接受/开始排序、
计数原事实证明/共同消费者/提醒（读取新意图不丢失旧证明与冻结日规则）、
目标删除、一次性接受/发送、profile 恢复、统一 runtime、HTTP 与轮次/事项/整数合同类。
Room schema 未改变，不重复无关全部迁移；这一范围不代替后续全量联合或人工验收。

当前轮计数读取完整 `CountRoundConsumerTest` 使用真实文件 Room、账户、原 producer/ACK、
连续 metadata/Plan 合并及共享消费者，验证同日归零而原日规则保留、旧事实晚接受不复活、
冷重开、新待创建身份、隐藏旧事实/缺出生/原设备副本/冻结上下文损坏只读拒绝、账户替换、
仅轮头变化的实际 Flow 刷新，以及旧物理清历史拒绝。小组件实际 increment/undo 与新来源
绑定、旧 plain/旧轮声明和 PendingIntent 隔离、原提醒控制器的旧唤醒拒绝/当前进度读取继续
执行。完整相邻矩阵包括 `CountConsumerWorkflowTest`、`CountFactEvidenceTest`、计数提醒、
小组件事实入口/动作、档位 operation/writer、计数日、日历刷新、实际 CheckInService 与捕获日期。
原事实验证先于轮次筛选；测试快照保留 SQLite 列类型及冻结 BLOB，不通过删除故障断言取绿。
夹具修正且生产源码未变时，仅重跑完整受影响类及必要相邻类；保留原失败，不拼为全量成功。
该范围不证明实际重启 API/离线新轮、打卡/计时及活跃度统一统计、正式激活或人工联合验收。

档位计时完整 `NextRoundTimerStoreTest` 使用真实文件 Room、账户 DataStore 和 socket 验证正倒
离线 start/pause/resume/stop、完整开始快照/原配置 ACK 前沿、原出生继承、取消不复活、响应丢失
的完整原 envelope 冷重试及无网络冷收据重放。较新头的晚终态 ACK 保留旧出生、不伪造 Plan
修订；坏出生/档位/设备、过期开始票据、孤立后继及取消/旧账户保留原工作。
侧表/晚收据/一致改游标触发器及真实延迟外键最终 COMMIT 故障须整体回滚并允许同 delivery
冷重试；真实完成事实页须匹配原 stop、同出生和完整毫秒，恢复原日分摊，坏事实不推进游标。
相邻完整矩阵包括原计时 sender/policy/ordering/writer、核心与普通档位生产者、结构因果、
目标删除、计数日、实际计时服务/片段/分摊、事项接受及同步恢复/runtime/HTTP/档位合同。
这些用例使用已有命令/时间夹具，不冒充真实一分钟计时服务、正式 v5、远端恢复会话控制权
或手机/平板人工验收；原计时服务实际一分钟断言继续执行，默认 v4 不变。

档位事项 `NextRoundOneTimeStoreTest` 使用真实文件 Room、账户与 socket，覆盖独立 complete/undo
离线链、原来源/设备/提交证明、完整 envelope 冷重试、在途撤销、较新轮头不改变事项状态及无
网络冷收据。缺 metadata、伪事项出生、坏档位/设备/无档位降级、旧单独 prepare/ACK、过期权限
与账户/取消均拒绝；来源/首次传输/晚期收据一致改游标与侧表跨业务触发器、真实延迟 FK 最终
COMMIT 故障整体回滚，原事实/历史/队列/指标草稿仍有证明。明确冲突保留原首项及依赖后继，
不产生成功事实或自动选边。完整相邻类包括原事项 local/accepted/sender/history/workflow、
普通档位/计时/核心 sender、目标删除、实际恢复/runtime、HTTP 与事项/档位契约；不改 schema，
不替代正式 UI/runtime、全量联合或人工验收。

完整 NextRoundSyncRuntimeTest 使用原子 NEW 普通/计时/事项 producer、真实 HTTP 与共用
Room 接受器，验证同一协调器先实际配置 ACK、完整原计时链，再计数/指标/事项原 CAS，最后
拉取实际事实及分摊并发布游标/成功时间。冷 bootstrap 必须无旧工作，混合来源业务 HTTP 前
拒绝；响应丢失冷重试不重复事实。暂时/永久拒绝保留原字节，不饿死独立数据且不虚报成功。
晚期拒绝/游标故障回滚，事实页失败不撤销此前真实 ACK；冷重试只拉取不重发已确认业务。
计时控制权冲突保留原完整本地终态与待发命令；拒绝缺 metadata/实际 reply 时间，晚期故障
不留下拒绝证明，不生成完成事实或分摊、不发布成功，实际完整拒绝仍允许独立指标上传。
完整相邻原 runtime、ordinary/timer/once sender、档位来源/恢复及 HTTP/契约继续执行。
内部协调定向通过不代替正式 UI/Worker、远端计时控制权、全量联合或人工验收。

跨事务初始身份由完整 NextRoundOperationStoreTest 验证：真实离线创建后冷重开、后续编辑/
计数/原事实撤销、实际创建 ACK 后同头票据继续可用，以及旧/未知来源、严格标志、实际
设备/依赖损坏和晚期原根来源故障全部拒绝/回滚；不写接受侧表或伪造收据。
完整 NextRoundTimerStoreTest 同时验证离线新建后原 start/pause/resume/stop 全链保留原规则，
只有实际创建配置 ACK 后才允许计时 HTTP，完整接受不回退本机终态或片段。
公开未认证 identity 探测不代表计时上传。计时后继的晚期仅创建来源损坏也须整体回滚原
本机状态/片段/队列/新来源，原创建证明仍可冷重试；不能仅复查“新动作”而漏掉继承出生。

卡片和指标详情的 UI 调整须保留功能信息回归：`HabitCardProgressTest` 检查长期完成/目标数值、
可访问进度语义、窄宽大字体换行及原打卡回调，并对正/倒计时执行开始、暂停、恢复、停止的实际触摸，
确认完成后不能重新开始且不误触卡片导航；`MetricCardTest` 检查空状态、展开/收起不误导航，
以及有无记录时三种目标方向。`MetricDetailScreenTest` 验证首次记录前后的目标/范围与配置可见，
并真正执行录入、备注、outbox、重开、删除取消和确认流程。布局变化可以更新过期的节点数量断言，
但不能删除业务断言或让用例一直在前置步骤失败；组件限定宽度测试不等于真实平板/分屏人工验收。
用户于 2026-09-23 确认计时数值文案不追加“已暂停”后缀；中英文格式测试按此显示规则验证，
仍保留时间补零、目标分钟和参数顺序检查，不据旧文案断言恢复已明确删除的后缀。
目标状态颜色像素测试在原 5 秒内要求连续两次捕获均超过 10 个精确色值像素，并断言最后一次
捕获的同一结果，避免等待后重新截图的绘制竞态；另验证不连续帧重置和缺色超时拒绝。
这不改变卡片 UI、主题颜色、导航回调或业务状态，也不放宽颜色/数量/超时断言。
首页 ViewModel 测试保留真实 Room，在小组件调度边界使用替身并验证打卡刷新请求，避免后台刷新
越过单用例数据库生命周期；调度器、刷新器、Worker 的专门真机测试不能因此移除。
创建习惯/目标、习惯详情、嵌套目标、关联指标提示及计时服务持久性测试使用显式的
`IsolatedWidgetRefreshRule`：它必须位于数据库、Activity/Hilt 规则外层，覆盖 setup、测试体和
teardown，最后恢复真实调度对象。测试仍检查真实业务数据/outbox，并断言刷新请求次数；
不能在全局 runner 或所有数据库测试中自动屏蔽 WorkManager。该规则自身覆盖异常退出恢复与
重复文件数据库生命周期，专门的小组件调度/Worker/刷新器测试不能使用它。
完整结果除 XML 计数外，还须检查 `SQLiteConnection ... was leaked`、`file unlinked while open`、
关闭后访问及致命异常日志；GC 报告所在用例不等于资源创建者，须结合前序请求链定位。
习惯详情与通知 ViewModel 测试在 clear 后须驱动受控 Main 并等待实际 owner Job 完成，
再关闭真实 Room、重置 Main；仅执行一次 runCurrent 不证明已取消的 IO 查询完成。
收尾等待有界且必须断言完成，不吞掉关闭后查询异常或将其归咎于下一条用例。

图标库页面及图片句柄从真实 IO 发布状态，Compose 状态收集显式调度到 Android Main，
不允许测试环境的 eager continuation 在发布线程同步执行布局。图标库 Hilt/真实文件集成测试
检查每次页面 composition 的主线程归属，保留安装、选择、像素和注销清除断言；账户授权
与短状态发布仍在原账户锁内完成，不把 Keystore 或文件操作搬到主线程。

网络监测回归使用真实 Android `Network` 身份值和 `NetworkCapabilities`，以手写观察源控制
`NetworkObservationSource` 的注册/注销、初始快照和失败，不在该类中模拟 Android framework 类型。
生产默认构造/Hilt 经 `AndroidNetworkObservationSource` 调用原 `ConnectivityManager` API；
回调、同步锁、路径选择和状态发布仍由同一 `NetworkMonitor` 执行，不在替身中复制。
真实系统注册/关闭 smoke 与现有同步持久性测试继续经过生产构造。身份夹具按
[Android 15 Network Parcelable 格式](https://android.googlesource.com/platform/packages/modules/Connectivity/+/refs/heads/android15-release/framework/src/android/net/Network.java)
构造，并断言完整 Parcel 消费、往返、相同身份的 equals/hashCode 及回调中不同实例互认；
这些合成身份不得用于真实 socket/网络查询。平台格式变化必须明确失败，不能回退为模拟身份
掩盖差异。保留 12 路径并发与全部订阅/断开/冷启动/关闭断言，不以减少并发、跳过用例或放宽时限优化耗时。

`NextRecoveryMigrationTest` 从已提交 v7 schema 经生产入口升级到 v8 并冷重开，逐列比较原 16 表、
原 DDL 和冻结请求，验证恢复表为空、伪身份拒绝、DDL/最终 schema 校验失败回滚后重试。
旧迁移测试继续比较其原始 schema 的全部列和约束；最终生产版本断言随增量迁移推进（当前 v14），新增恢复表
由独立迁移测试及新库测试验证，不纳入旧 DDL 比较。`NextCommonRestoreTest` 的恢复检查点测试
验证全部实体/事项历史与候选 cursor 的同事务提交、最终检查点 ABORT/IGNORE 和晚期实体失败回滚、
取消、重开及精确重放、认证/四类副本身份/旧代次/倒退 cursor/耗尽/非单例损坏行拒绝、并发 CAS，并保留真实
冻结事实、指标提示和无关计时命令。`accepted_data` 不代表在线恢复或人工进程杀死测试已完成。

`NextRequestMigrationTest` 从冻结 v8 schema 升至 v9，逐列与 DDL 比较原 17 表、原请求和计时、
事项绑定及恢复状态；新来源/传输表必须为空，不认领旧零尝试计时。缺表、schema 校验失败和
伪 `room_master_table` 身份不得提交部分迁移。`NextCoreRequestStoreTest` 验证真实本地业务、
outbox 与来源同事务，原字节首次发送/冷重开重放、认证与副本隔离、锁外 HTTP 和原 SQLite 类型。
最终 COMMIT 故障使用测试独有延迟外键注入：失败后不得发送业务请求，关闭并冷重开真实文件
再断言日志未提交、原业务/队列/来源仍在及可重试；不以 WAL 读连接可见性证明持久化回滚，
也不承诺框架连接在该类失败后可立即复用。生产 schema 不添加该延迟约束或全局关库恢复。
服务器返回 applied/already_applied 仍不是本发送层消费队列、接受远端实体或推进 cursor 的授权。
`NextAcceptanceMigrationTest` 从冻结 v9 升到 v10，逐列/DDL 比较原 19 表（含 BLOB 原字节）、
冻结来源/传输和恢复/事项证明；新收据为空，伪/缺失/额外/BLOB 身份、占用收据表和最终 schema
失败不得认领或破坏旧数据。`NextCoreRequestStoreTest` 另经真实 HTTP/Room/DataStore 验证普通
完整成功接受、冷重开、精确重复/并发、后继离线修改与先删除后确认、前驱阻挡、不可变事实原意图
证明、错误/残缺响应、来源和账户/设备/权限变更拒绝，以及收据和队列 ABORT/IGNORE/改写故障。
最终 COMMIT 的延迟外键测试须关库冷重开后核查无收据/无新影子、原队列/字节保留和重试成功。
新增普通接受路径不证明计时/事项联合确认、增量 cursor、恢复激活或人工验收完成。
`NextOrdinaryResultStoreTest` 扩展普通删除确认：四种完整墓碑、冷收据无网络重放、离线父删除后的
事实/关联影子确认、无来源缺行拒绝及已确认父删除的完整证明；晚期父证明改写、收据/队列
触发器和最终 COMMIT 失败须保留原意图并回滚影子。另验证合规撤销仍为新 immutable upsert，
历史单位修改不影响旧收据，连同摘要改坏原事实或墓碑的冷重放仍拒绝。删除冲突与同实体
前驱不自动重定基准；计时/事项联合确认、增量恢复及正式协议启用仍属后续接入门槛。
`NextTimerRequestStoreTest` 在既有真机文件库、DataStore 和实际 socket 夹具中验证计时原字节
发送/确认、完整离线转移、较早 ACK 不回退本地完成状态、取消后不复活、同会话前驱顺序及
冷收据无 HTTP 重放。完整结果的身份/状态/控制代次/序号/时间/有效时长须绑定原命令及已知
前驱；错误/损坏响应、取消/旧账户、队列/收据/本地状态触发器和最终 COMMIT 故障保留原工作。
实际恢复须匹配已确认 stop，再同事务保存完成事实/分摊/候选游标；错误事实、无收据、未解决
命令及写后的收据改写不能获得确认。定向通过不证明正式运行时、协议激活或人工验收完成。
`NextStructuralCausalMigrationTest` 从冻结 v10 升至 v11，逐列比较原 20 表（全部非空夹具及 BLOB
字节）和原 DDL，验证空因果表、严格 v10 身份、占用两表/索引、最终 schema 失败回滚和冷重试。
`NextSyncStateMigrationTest` 从冻结 v11 经生产入口升级至 v12并冷重开，比较原 22 表的列/DDL，
保留原 BLOB 请求与候选恢复状态，验证新活动游标/拒绝表为空、占用表/坏旧身份拒绝及最终
Room 校验失败的完整回滚和精确重试。旧迁移用例只更新最终版本和新增表排除项，不改旧数据断言。
`CountDayMigrationTest` 从冻结 v12 经生产入口升级至 v13，逐列/DDL 保留原 24 表及冻结请求，
新增日规则为空；占用表、伪旧身份及最终 Room 校验失败必须完整回滚且可精确重试。
`NextCountDayWorkflowTest` 验证新日规则、实际数量、outbox、原请求的同事务出生，目标增减和
正倒模式变更、全部撤销、跨时区同字面日期及冷重开保留原日规则；来源失败、取消和晚期规则
损坏回滚全部写入。结构前驱与首次计数须精确 ACK，已送达但未接受不能放行后续配置，冷重试
保留原字节。全部撤销后丢失日规则仍被保留的原请求阻挡，不从当前目标重建。
回执/队列触发器在事实恢复之后改坏或删除日规则，仍须回滚接受并保留原网络字节，冷重开后
可精确重试。候选恢复检查点及实际增量游标的晚期触发器也覆盖同一故障，不能确认损坏规则；
保留数量、原请求与原游标，移除测试故障后正常接受。
普通映射/恢复相邻类验证严格规则、原回执匹配、已撤销事实恢复、已知/未知规则混杂拒绝与
晚期恢复故障整批回滚。`CountConsumerWorkflowTest` 使用正式仓库/服务及文件 Room 验证当前
可编辑配置与每日展示规则分离、目标和方向改变不重算达标/连续、录入与撤销返回提交后状态、
全部撤销/冷重开保留原规则、实际数量超过 Int 范围仍精确、历史逐日目标、未知历史、坏原规则/
原始数量越界及换账户拒绝读取。
`CountFactEvidenceTest` 在真实文件 Room/账户/原请求上检查合法范围内的数量、日期、时区、
发生时间及原 SQLite 浮点/事项字段损坏，第二条来源缺失/跨账户、重复有效 UUID，均只读
拒绝且不改事实/规则/outbox；129 条真实独立事务覆盖原请求 128 条分配边界，不截断历史。
旧未知历史及跟踪类型编辑前的打卡保留实际量、不推测目标。`NextCommonRestoreTest` 另经
实际接受恢复检查无本地来源的两个计数、冷重开、投影/快照摘要损坏及已撤销投影复活拒绝；
合法同日历史打卡与计数共存必须保持原有效量聚合，打卡快照不被补上 count_policy。
这些定向断言不代表服务端真连接、正式协议启用或全量/人工门禁。
2026-10-08 来源证明批次先执行 7 个完整类、75 条，全部通过且无跳过，证据
`c23658be31bc4009ad18d779fab656ad/targeted.json`。随后补齐合法同日历史打卡与计数
共存回归，仅重跑来源证明及实际接受恢复两个完整类，40 条全部通过且无跳过，最终证据
`36db4b56bd07439aad93a8d6d620d24c/targeted.json`；构建/lint 及隔离测试壳清理通过。
两次结果各自保留源码/APK 与发现身份，不合并成全量通过；正式 APK、协议激活及人工验收未执行。
同批后端执行计数、原生产同步、迁移/事务及物理/逻辑归档的 11 个完整模块，313 条通过，
169.68 秒；保留告警插件，唯一开发 JWT 告警在既有预算内。锁定 Ruff/格式、224 文件 mypy、
当前/next OpenAPI 及根 51 条工具回归通过。该范围不代表全部后端或联合门禁。
`HabitCardProgressTest` 的计数用例验证原始倒计数规则、完成后不再提供倒计数动作、
Long 正计数继续录入以及未知规则只显示实际数量，不捏造目标。
消费者批次同时运行完整相邻统计、录入协调、主界面筛选/窗口、详情、目标树、图形及小组件类。
`CountReminderWorkflowTest` 使用同一真实账户/文件 Room 与原规则证明，仅替换 OS 边界，检查
配置变更/冷重开、全部撤销后保留今日目标、午夜无声重读新日目标、5000 次同窗合并和完成
跳过、旧认证/副本/习惯身份、旧日期/时区/计划、通知开关、未知历史及事项完成/撤销后均不
捏造契约未支持的 preferredLocalTime 提醒；观察
业务变化重建、退出后清除通知，并断言调度/通知不处于 Room 事务、不改事实/outbox。
进程启动须保留同代次当前账户的未读通知，重新认证时清除旧代次且旧唤醒不能再次发布。
同类还验证提醒点击的账户/代次/副本/UUID、删除及退出拒绝，冷重开、完整 Long ID、
主线程跳转且不在 Room 事务内、不改事实/outbox。
令牌解密线程断言覆盖 Keystore 前的快照读取，账户验证在 IO 完成，主线程仅做受保护的跳转。
并发账户切换须等待主线程跳转结束，随后旧声明被拒绝；子协程异常必须向测试传播。
`ReminderNavigationEffectTest` 使用真实 Compose/NavHost 覆盖冷图等待、已打开 app 的连续声明、验证拒绝不改变路由、返回不重复
及登录界面不读取个人数据；Intent 解码和未消费声明的 Bundle 恢复另由提醒计划类验证。
`CountingSlotCalculatorTest` 对原逐槽公式做完整对照，覆盖重合窗口、边界和下一未完成槽；
Int.MAX_VALUE 目标保留全部逻辑序号但只查询有限时间边界。`HabitReminderPlanTest` 检查
周/月/间隔和 DST、目标一及非计数的原提醒时刻、真实 PendingIntent 的 Long 身份隔离、
冷取消且不新建、账户/日期/窗口 tag、Long 通知文案及非法/旧广播拒绝。
提醒定向批次还覆盖完整相邻仓库、账户消费者、计数原始事务、优先级、主窗口和生产 Hilt
接线类；中英文资源测试保留参数含义与计时文案断言。构建失败不能算真机用例已执行。
生产 Hilt 用例在真实共享账户锁内清空隔离测试库，验证日规则/outbox 一起清除、认证身份
未被篡改及真实 PendingIntent 消失；清理只在 COMMIT 后取消 OS 任务，不嵌套账户锁或在
主线程执行磁盘提交。故障夹具必须同时更新提醒分钟和 wire 元数据，不能放宽生产校验。
这些定向范围不证明正式 v5 联合启用或人工验收；不能拼接旧结果当作全量门禁。通知实际
展示/点击、系统延迟、重启和手机/平板集中验收仍需另外记录，不以替身断言代替人工结果。
`DeviceCalendarTest` 检查前台午夜等待、同日时区/时钟变化失效、取消及 DST/跳过日期；
`CalendarRefreshEffectTest` 使用真实平台接收器及 Activity STARTED/STOPPED 生命周期，检查
释放、恢复遗漏事件和偏好检查点失败后继续观察。测试时间源受控，不修改手机系统时间，
手动调用捕获的广播回调也不冒充真实系统时区事件。`CalendarConsumerRefreshTest` 使用四个
实际 ViewModel、账户和文件 Room，验证没有数据库通知时的重新读取、损坏规则显示可重试
失败而非成功空列表、恢复及失败计数动作不改事实/outbox；受控日期只是失效信号，不替换
消费者真实业务时钟。`DataReadMonitorTest` 验证源重新订阅、投影失败恢复和取消传播；
`DataReadFailureTest` 检查窄窗大字体下错误提示及重试可达。构建/定向结果须另记实际证据，
这些用例不等同于全量门禁、正式 v5 联合启用或人工跨日/时区验收。
2026-10-08 此批定向矩阵实际发现/执行 15 个完整类、94 条：90 通过、4 个新夹具失败，
无跳过。计数集成夹具补齐真实计时授权依赖并保留该计时习惯的进度断言；生命周期夹具
在移除组合后推进 Compose 测试时钟，等待实际释放，不提高等待预算或放宽断言。
仅复测两个受影响完整类，6 条全部通过；其余 13 类未重复。首轮证据
`9aa65ce840004805ac8f0a43c64da25c`（XML 由下轮移入 prior-results），复测证据
`0f78c4d6766d47b1840dc7fab8bd96e5/targeted.json`；两轮生产源码一致，构建/lint
无新增问题，测试壳清理确认。不得将两轮拼接为“94 条全量通过”或正式人工验收。
`NextSyncRuntimeTest` 使用既有真机文件 Room/DataStore/真实 socket 完成上传→全量协调→
连续增量页→冷重开，检查活动游标与 v4/候选状态分离、同实体多版本/删除、清洁缓存清理
与原工作保留、明确拒绝隔离与无关事实接受、响应丢失原字节冷重试，以及游标 ABORT/IGNORE/
晚期缓存改写和最终 COMMIT 失败的整页回滚。联合完整计时/事项完成撤销恢复及事项增量
缺边拒绝均经过真实运行时；授权/设备、非法原 SQLite 整数、旧代次和取消不能推进游标。
暂时计时前驱缺失不得写永久拒绝或更新时间，冷重开后原字节可被正常接受。
该批执行完整受影响类矩阵，不重复运行全项目；正式消费者、协议激活和人工联合验收未因此通过。
`NextObjectEditorTest` 覆盖真实习惯/目标/指标编辑 ViewModel、文件 Room/DataStore、原子原请求、
实际 HTTP 接受及冷重开，验证账户过期、远端结构改变、只读权限、素材归属/用途及来源写失败拒绝，
并保留未显示的规划字段和事项投影；提醒分钟变更须与 wire 时间一起保存。
`ObjectAppearancePickerTest` 通过真实 PNG/SVG 安装与对话框触摸选择固定引用和 tint，验证任务用途
隔离、旧认证回填拒绝及缺失引用保留。它们使用既有显式小组件隔离规则（位于数据库/Activity 外层），
真实目标/事项编辑仍断言刷新请求，取消并等待 ViewModel 与图片 IO 后才关闭库。
这仅验证类型化编辑链，不代表正式 v5 切换、全部事项消费者、配置包或人工验收已完成。
`NextObjectCreationTest` 使用同一真实存储/图标/HTTP 夹具，从四类实际创建 ViewModel 检查五种
习惯模式、只读子草稿与一次图提交、显式未完成事项、指标范围/聚合及真实 ACK 冷重开。
还验证晚期来源失败整体回滚、精确目标重试、认证/权限变化、恢复草稿过期及用途/混合协议拒绝。
入口 ticket 由隔离测试显式签发，不代表默认导航已经启用 v5、完成正式注册或人工联合验收。
`OneTimeWorkflowTest` 从实际完成服务、状态读取及指标协调器验证事项保留、跨日撤销、归档独立、
手机筛选/目标子项/实际详情状态、不计每日进度和连续天数，以及草稿关闭后冷恢复。
指标提交验证原 v5 来源与事实/队列同事务出生、来源失败回滚后以冻结时间和身份重试及真实 HTTP 接受；
过期显示动作/认证、已知权限撤销、拒绝队列及缺失指标不能伪造事实，缺失指标仍可显式跳过提示。
共享服务、协调器和相关 ViewModel 的完整类作为相邻回归；指标弹窗另以真实 Compose 触摸验证
原始输入恢复、编辑回调和显式刷新。此范围不等于默认协议切换、小组件动作链或人工布局验收完成。
`NextBusinessWorkflowTest` 经真实习惯/指标详情 ViewModel、仓库、Room/DataStore 与 HTTP 验证普通
事实录入/撤销、原请求确认、冷重开、聚合与关联操作。晚期来源失败必须回滚观察批次、完成及
重新激活；混合协议批次、过期 UI authority、结构权限缺失及普通入口提交计时结果不得产生部分数据。
指标删除验证本地级联墓碑与原来源同事务保留；它不证明目标/事项级联删除、计时历史清理或正式
运行时切换已完成。相邻完整类覆盖现有仓库、编辑器、详情界面、一次性事项和完成服务，不重跑
未修改的传输/迁移矩阵来代替正式入口接入。
`NextPlanDeletionWorkflowTest` 从实际仓库、删除确认和编辑 ViewModel 经文件 Room/DataStore/HTTP
验证完成事项删除不变成撤销、待删立即隐藏、同名重建、原事实先确认、显式目标级联/脱离与
原创建/编辑前驱版本，以及关联/指标草稿、运行中计时保护、旧账户与只读拒绝、晚期来源/接受
失败回滚和响应丢失后的冷重开原字节重试。同步内部读取仍能访问保留行，普通用户读取不能。
本批扩展原结构因果链覆盖一次性事项结构、新计划及关联删除，保留原严格完成事实路径和未知工作拒绝；
因此集中执行完整因果/请求/事项类及正式仓库、编辑/创建、运行时和受影响消费者相邻类，
不因未改变 Room schema 执行全部迁移，也不声称默认 v5 激活、拒绝解决界面或人工验收完成。
`ProductionWorkflowInjectionTest` 使用生产 Hilt 图、隔离文件 Room 和真实账户偏好验证创建、
类型化编辑、事项完成/指标提示/撤销、目标脱离与删除的原来源，同时验证只读/旧认证回滚和旧 v4
读写路径。它不手工构造带可选依赖的仓库，不以构建通过证明正式图的业务协作者已接入；
源码与模式未变的传输/迁移矩阵不因依赖工厂修正重复全量执行，正式协议激活仍须联合验收。

`NextRoundGoalDeletionTest` 使用实际类型化编辑入口、文件 Room 和原 HTTP/共用接受器验证
目标解绑/级联的逐项子接受前沿、独立事项无出生、真实计数/日规则先确认、原合法 replacement、
冷重开丢响应的原字节重放、缺失/损坏收据与来源拒绝、未知远端子集合明确冲突，以及晚期
子证明故障回滚父移除/墓碑/接受/队列；明确拒绝落库也前后审计原子接受证明，晚期损坏整体回滚。
旧编辑票据不能升级，新票据须绑定已接受 profile；
目标确认绑定原子节点集合，新增独立事项不能被旧确认级联或解绑。
本批集中验证完整相邻结构因果/普通请求/编辑创建/删除/计数/事项/计时/运行时及领域类；
无 Room/API/后端模式变化。后端完整挑战档位与相邻结构/事项/原同步、最终提交和快照模块
覆盖实际 JWT/API Token 下未完成/已完成的独立子事项、两种删除政策、明确冲突不改变业务、
子操作接受后原拒绝仍冻结、显式新确认及真实完成事实保留；未放宽原 wire 或回写旧收据。
局部风险矩阵不重复整套后端，不代表正式激活、全量或人工验收。
2026-10-09 本批授权 MI6/API35 首次完整定向门禁为 16 完整类 214/214，0失败/错误/跳过，
物理任务13m43s；receipt `17d98384840e47c7bc56829d09234ad6/targeted.json`，根51项、
build/lint/warning、实际发现/APK/XML/新覆盖输入及隔离测试壳清理通过。最初新夹具构造参数
错误仅导致构建失败（276da0e755224652aa49e5136bbb5de3），无行为通过；随后在静态复查发现
显示子集合缺口时，验证过的包装进程 SIGINT 并 join/清理后才修改，已执行的29/213项
（9089acd3e68947ab8744eaa278e8c97d）不作为通过。该单次完整214项包含该保护及新13项类。
提交前补齐明确拒绝前后子证明审计和第14项故障回滚用例，最终源码执行目标删除、普通请求及
档位运行时三个完整受影响类，71/71通过，无失败/错误/跳过，物理任务4m24s；receipt
`64d37316fe3f4195a005c4d866b2dc42/targeted.json`，根51项、构建/lint、发现与证明输入及清理通过。
原长因果链与未变的相邻消费者不重复；不把两次结果拼接为最终源码215项矩阵或全量通过。
后端9完整模块226/226，62.77s，warning budget 1 observed/1 allowed；锁定 Ruff检查/格式、
全241文件mypy及current/next OpenAPI通过。该局部 pytest 明确 `--no-cov`，非全量覆盖率。
后端源码之后未修改；无正式安装/清库/部署/本机Docker/自动合并。

`NextTimerStartOrderTest` 以真实文件 Room/DataStore/socket 验证开始前编辑的完整 ACK、开始 ACK、
开始后编辑的跨队列顺序，直接发送同样不能绕过；响应已送达但未接受仍阻挡后继，冷重开保留
原 ID/字节。`NextTimerWriterTest` 覆盖开始目标增减不重算当前快照、旧显示配置/账户/设备/已知
权限拒绝、状态/片段/命令/来源同事务回滚，以及旧通知/确认不能改动新会话、来源损坏不回填、
无关保留来源不影响当前证明，合法 ticket 搭配其他会话/序号的输出同样整体回滚。
真实状态 Flow 在旧显示配置、认证替换与延迟清理时禁用旧动作而不终止，重新认证后可恢复。
`WidgetTimerReadTest` 在真实账户/文件 Room/原开始请求上验证小组件只读快照：开始后修改目标与
正倒模式及冷重开仍用原规则，倒计时只减本会话时间，旧对象、缺失/损坏来源和换账户拒绝且
不修改会话/命令/原来源。`ProductionWorkflowInjectionTest` 另通过正式 Hilt 与两个小组件的真实
Glance DataStore 入口检查冻结目标/方向、来源损坏后隐藏旧操作区及恢复后重新读取；取消其
真实焦点刷新闹钟后才关闭文件数据库。状态断言不等于桌面 RemoteViews 点击/绘制、账户素材
或全部小组件动作链已验收；这些联合入口仍须另行完成。
停止派发不等于保存完成；指标提示须等到同一会话真正完成后
在原账户发布，暂停或认证替换不能显示完成提示。相关同步请求与运行时、原 v4 计时和两个
实际 ViewModel 的完整类作为相邻矩阵，构建/lint 不代替这些行为断言。

`NextRoundWriterWorkflowTest` 验证实际新建图/指标、独立事项完成撤销及持久指标草稿、本机计时
writer 的显式档位来源与原接受链，含冷重开、未接受创建前沿、旧 plain 表单/动作不能升级、
旧设备/损坏 profile、目标 SavedStateHandle 恢复不能换档位、原开始政策/出生与严格序列化声明、
来源失败和第二 observation 改坏前条来源/事实/提交证明及最终草稿的晚期故障整体回滚。
草稿提交失败保留原时间/身份/输入，不制造服务端接受。相邻完整创建/编辑/目标删除、
事项/提示、计时/小组件声明、实际计时服务、Hilt 图和档位运行时共同回归；不重复未改的长结构
因果链/Room迁移/后端矩阵，不把局部接线称为正式协议激活、统一本轮统计、launcher 或人工验收。

2026-10-09 实际 writer 批次首轮 18 完整类175项，172通过/3失败/0跳过，物理任务14m54s，
原始证据 `7b9fd42a55974c1db318c143cdb75674`（失败 XML 随下一运行轮转保留）。调用栈确认新目标
空 activity 的生产读取缺陷；新取消响应夹具遗漏1ms，另有原计时切换确认5s超时。此前修正事项
响应夹具不能替代该生产缺陷。草稿隔离补例的构建阶段经验证进程取消/join后调整，未发现/执行行为
（`afe1a3b6b0754c2f86a1b6d2c7e062f1`），不记通过。随后三个完整类29项，28通过/1目标缺陷失败，
0跳过，7m12s（`71453f07a1024945892258db4b42333b`）；原计时服务8项和创建8项全部通过，
确认窗口源码、断言和5s预算未改，超时未复现，不宣称已定位/消除间歇性问题。
修正目标类型判断并补整个指标批次末尾事实/提交/草稿审计后，最终源码执行四个完整受影响类：
`NextRoundWriterWorkflowTest`、`NextRoundOperationStoreTest`、`NextRoundGoalDeletionTest`、
`CompletionMetricPromptStoreTest`，62/62通过，0失败/错误/跳过，4m41s，receipt
`e3ed7ce5eb3d4e1f887fe91c0689667a/targeted.json`。根51、build/lint/warning、准确发现/APK/XML/
新覆盖输入及隔离壳清理通过，未发现实际测试日志资源泄漏/致命错误；源码随后未改。
不重复未变计时服务/长结构链/后端，不拼接为最终176项或全量绿色；正式启用、联合及人工门禁未完成。
上一批目标删除精确提交 CI `37822032767` 在25分钟上限取消，后端2836条 PASS 日志、93%，
不是完整后端结果/覆盖率；同提交 hosted Container `37822032502` 成功，不代表本机Docker验证。
不盲重跑未变源码、不扩时/过滤用例或拼接；后端全量容量整改须另批保留完整语义和校准门禁。

`TimerServicePersistenceTest` 通过生产 Hilt 图和实际前台服务/通知，真实运行一分钟后测试正计时
配置修改、暂停/服务粘性恢复、旧 PendingIntent 拒绝及 stop 后完整事实/日分摊再发布；另验证
倒计时在配置改成更长正计时后仍按原一分钟自动完成。不得加速业务时钟或补造已完成结果。
后端完整 `test_v5_production_sync.py` 模块同时验证 JWT/API token、正倒计时、目标增加/减少、
缺少/不匹配/非法快照、提交失败及精确旧回执重放；状态/分摊保留，下一会话才使用新配置。
旧未携带快照的原请求指纹保持不变。该定向矩阵不代表正式 v5 切换、小组件动作接入、全量
联合或人工验收完成；计数目标增减与历史达标规则由 D-017 及独立计数矩阵验证，不能以计时
验证代替。

`WidgetFactActionTest` 使用既有真实文件 Room/账户/原意图夹具，串联打卡及撤销的显式 CAS、
冷重开、计数连续点击与倒计数归零、D-017 编辑/全撤销后的原日规则、账户/副本/设备/日期/
时区和同 ID 不同 UUID 拒绝、事项完成/撤销与持久指标提示、普通指标元数据/事实变化和精确
弹窗重试、目标确认及原来源插入失败的整笔回滚；严格声明解码不恢复任何真实操作票据。
`WidgetFactEntryTest` 使用正式 Hilt 图、CheckIn/Counting/Focus 的真实 Glance DataStore、实际
操作 Activity 和真实 Compose 目标确认触摸；验证旧操作不二次切换、当天冻结显示、配置变化
拒绝后退出、账户切换关闭原确认，以及真实提醒在确认归档后取消/重新启用后恢复。
完整相邻仓库/编辑器/计数/事项/完成服务/指标协调/旧小组件回调和计时服务类一起
按风险验证。该矩阵不代表桌面 RemoteViews 的厂商绘制/点击、重新激活、新协议激活、全量或
人工联合验收通过；构建/lint 不代替真机行为结果。

`NextOneTimeRequestStoreTest` 使用既有真机文件 Room/DataStore/真实 socket 夹具，串联离线
完成/撤销、原请求发送、完整成功/拒绝和 cold 收据。核对原字节、队首顺序、在途后继、锁外 HTTP、
取消/响应丢失及冷重开，v4 零准备、旧来源/绑定不认领，错完整事实和账户/副本/设备/权限变化拒绝。
收据/队列/提交凭据/本地事实故障和首次日志/接受最终 COMMIT 失败保持原工作；父已删仅新删除
证明允许 shadow-only，晚期证明改写须回滚。拒绝保留原响应、阻挡后继、不冒充成功；冷收据连同
摘要改坏正文仍拒绝且零网络。事项及相关恢复按完整受影响类集中验证，不因此宣称统一运行时、
正式 v5 激活、全量门禁或人工验收完成。
`NextStructuralRebaseTest` 在真机验证纯字段合并与原子策略组、Decimal/完整权威结果和实际前驱 ID 绑定。
`NextStructuralCausalStoreTest` 经真实文件 Room/DataStore/loopback HTTP 验证多段离线同字段编辑、
远端独有修改、真实重叠保留、逻辑/物理顺序、在途新增修改、并发唯一替代、响应丢失及冷重开原字节
重放、原逻辑 ID 的无网络收据重放、零尝试已有日志不替代、设备/epoch 隔离、来源/因果/退役/日志
及接受的 ABORT/IGNORE/改写故障、最终 COMMIT 故障关库冷读与精确重试。另验证同事务
32 次编辑的显式前驱、习惯/关联的实际后继、取消未知替代后的原字节冷重试，以及超限
快照/来源和非法整数在完整 Room 读取前拒绝；事务内前驱定位复用不取消提交前的逐项原始摘要核验。
长链纯计算复用限于单次调用内按精确原文匹配的解析与合并，合法 JSON 的晚期改写仍须回滚；原摘要编码以固定 SHA 和
真实 SQLite 行黄金值核对，不能通过改变摘要、减少 32 次确认或增加时限改善耗时。
只读证明遍历只在其无写入的同一 SQLite 快照内复用有界摘要及已审计的元数据行，退出即失效；写入/触发器后的
独立遍历须重新取得原始证明。晚期来源/前驱/退役/日志/确认改写测试同时验证这一边界。
传输/回执的批量 Room 读取仍必须先通过同批原始类型/长度/摘要审计，计入同一个 256 项/2 MiB
只读元数据预算；operation ID 的来源存在性与原队列 ID 的缺失分别证明。真实冷链回归验证坏
传输整数、BLOB 回执及不同物理 ID 的残留来源仍被拒绝，精确修复后才能重新遍历。
同一协调器/事务的暖遍历另验证合法原文改写、规范快照的整数→字符串及坏 SQLite 整数均被重新拒绝，
精确恢复后仍可完整确认；不会用重新创建协调器掩盖缓存失效错误。
暖遍历还在保持摘要绑定一致时改写前驱回执，验证坏字段类型和会改变合并结果的合法远端字段
均不能命中旧结果；切换设备仍拒绝，精确恢复后可继续。纯计算复用不替代当前授权或数据库证明。
多段已确认链另在暖遍历后连同摘要绑定一起改坏中间回执，末端的合法 ACK 不得掩盖它，恢复后可重新遍历。
单次调用的纯值容器另在多个已提交事务/新协调器间复用，验证连同摘要一起更改的合法回执、坏 SQLite
类型和当前权限仍重新拒绝；修复原行后可完整确认，不新增网络请求或留下队列。
无替代链的初始结构操作另在冷重开后，连同摘要一起改坏规范字段类型/必需字段，验证两种实际重复确认入口
均拒绝、投影/影子/cursor 不变且零网络；恢复原回执后可正常重放。
初始结构操作还验证低于冻结基准版本的 applied/already_applied 回执不得消费工作；冷重开重试保持
原发送字节，合法较新版本可完整确认。连同摘要一起改低内外版本的已保存回执仍拒绝零网络重放，
投影/影子/cursor 与原坏行保留；精确恢复回执后才可重放，不以恢复层忽略旧快照代替确认校验。
有界批量审计与逐行审计逐项核对真实来源/依赖/退役/接受、BLOB 原日志和缺行摘要；超过 2 MiB
批预算回到完整逐行核验，单行超限和坏 SQL 类型仍拒绝，黄金摘要不变且原数据保留。
完整来源快照另覆盖两类 outbox 的 129 行跨批边界、第二批坏整数拒绝、同事务写后摘要变化、
删除后的 AUTOINCREMENT 水位及冷重开；超过批字节预算仍返回全部逐行摘要，不能截断队列。
断言原来源/ID 保留、退役不产生原 ID 的 ACK、业务不重复、cursor 不推进，孤儿新元数据阻挡全部 11 个旧修改入口。
基础请求与新增因果用例按职责分别位于 `NextCoreRequestStoreTest` 与 `NextStructuralCausalStoreTest`，
共享不含测试的抽象 `NextCoreRequestFixture`；拆分本身不改变原基础测试身份或任一方法体/断言。
历史工作缺少新来源时，因果入口仍须保留 `OLD_INTENT` 的明确拒绝；原发送及发送/确认入口
与冷重开重试均验证零业务 HTTP、无传输/确认、原旧队列完整保留，不转换为泛型参数异常。
全量门禁的完整发现与固定三批执行仍覆盖全部用例，不使用类/方法过滤或另行增加批次。
当前内部因果链交付按 2026-10-07 风险规则使用定向模块矩阵：全部受影响的迁移/新库/兼容链、
基础请求和因果存储/合并、结构与事实映射/恢复、协议激活屏障、TokenManager 及核心真实 HTTP
共 22 个完整测试类。一次运行同时验证定向工具入口，保留 32 段真实链的全部确认与原期限。
只记录当前模块通过，不沿用此前取消的三批结果；全量联合门禁留到正式接入/阶段收尾。
这些内部入口仍未接入正式调度，不把自动化用例等同人工联合启用验收。
旧协议门禁另覆盖仅有 awaiting/accepted 检查点及损坏非单例行时的全部 11 个修改入口，
验证零网络、业务/队列/偏好和原检查点不变，以及隔离测试库账户清理包含检查点。

`AccountIconRepositoryTest` 使用独立文件 Room、真实 DataStore 与账户锁，覆盖账户/服务器/epoch
隔离、登录代次/设备/权限版本失效、刷新、未知权限拒绝、不可变冲突与并发精确重试、UTF-8
元数据和去重字节额度、降低限额、ABORT/IGNORE/日志身份改写的同事务回滚、损坏元数据和
缺失日志拒绝、SQLite 超范围整数/非整数/异常列类型在 Room 强制转换前拒绝、取消/排队旧回调，
以及业务库清理/退出后独立素材记录保留、真实设备主题选择不变与冷重开。
真机查询回调验证每次目录读取是一次新标量审计及五次真实行查询，暖调用仍全部执行；跨账户
旧上下文在 SQL 前被实际凭据拒绝，新 namespace 不读取旧 owner。合并审计另检查 UTF-8 字节/
数量、各表坏 SQL 类型/范围、ready/选择值和副本隔离；拒绝后原损坏值不变，恢复后重新读取。
暖解析须验证合法原文变更、重复 JSON 键、事务回滚；复用解析不能掩盖实际行变更，SQL 类型、
安装意图、ready 与选择仍逐次审计。
新库测试比较导出的当前 v5 身份，拒绝未知版本和伪 schema，均限定 `com.dayforge.testbed`。
`AccountIconMigrationTest` 从已提交 v1 schema 经过生产入口升级，比较原三表的全部行/DDL/
operation ID、最终 v5 identity、空 ready/selection/transfer 和账户复合外键；DDL 阻塞和最终 schema 校验失败须回滚
至原 v1，精确移除测试障碍后能重试，不通过清库取得成功。
升级前显式核对冻结 v1 identity；伪造、缺失、额外行及 BLOB 类型不得随迁移被覆盖成有效身份。
直接 v2→3 独立验证原四表全部行/DDL/ready 保留、空 selection、复合外键及冷重开；冻结 v2
身份伪造/缺失/额外/BLOB、selection DDL 阻塞或最终 schema 失败必须保留 v2，精确修复后重试。
同名完整 selection 表及其已有选择行、被其他表使用的同名索引（含大小写变体）必须拒绝并保留，不能按合法
最终 DDL 静默接纳未证明的偏好；测试仅移除自己明确注入的对象后验证迁移可重试。
`AccountIconStoreTest` 使用真实文件 Room、DataStore、PNG 解码/SVG 绘制和 syscall 故障验证
三维 namespace 字节隔离、裸 hash/非归属/权限拒绝、安装回读及冷重开、不可变重试、并发实例、
ready ABORT/IGNORE/改写回滚、发布后 fsync 失败、部分写入/精确恢复、未知文件保留、逐级链接/
FIFO/目录拒绝、ready 缺失/损坏与 pending 损坏拒绝清理、清理失败可重试，及实际 4096 文件/
512 MiB 物理清单边界。事件屏障验证阻塞 I/O 期间退出/重新认证不会被账户锁阻挡，旧安装不提交
ready、旧读取不返回字节；取消等待真实 I/O 收尾并保持第二仓库实例互斥。
独立调度屏障另覆盖 I/O 已结束但调用方线程尚未收到结果时重新认证：旧读结果拒绝返回，
已提交安装保留真实 ready 而返回会话失效，不能因调用失败虚构数据库回滚。独立 Room 连接
须在文件阶段成功提交新元数据，证明没有跨图片 I/O 持有数据库写事务。
这些不验证缓存、在线素材接口、生产启动调度、人工断电或清库，不能据此宣称 #259 已全部完成。

`AccountIconTransferMigrationTest` 从冻结 v3 经生产入口升级至 v4，逐列/DDL 比较全部五张旧表，
验证空传输队列、身份、外键和冷重开；伪/缺失/额外/BLOB 身份，同名外来表、视图及索引
（含大小写变体）和最终 schema 失败均须保留原版本及数据，精确移除测试障碍后可重试。
`AccountIconTransfersTest` 使用真实文件 Room/DataStore/原生 PNG，验证本机 ready 不冒充服务端确认、
包的原子入队和声明依赖、稳定 operation ID、冷重开/中断代次、精确响应重放与身份/内容错配拒绝，
四类错误捕获快照及跨设备重绑尝试不得确认或释放实际意图，同 UUID 的素材与包保持类型独立，
以及账户/副本/设备/权限变更、只读下载的真实字节证明、完成下载的显式代次重查与旧回调拒绝、
损坏文件保留、服务端确认不可借重查撤销、配额降低、原始 SQL 类型审计、
ABORT/IGNORE/身份改写/跨表副作用整笔回滚、代次耗尽、并发实例与取消。插入阶段的真实查询屏障
必须等待 Room 工作结束，再验证全部意图回滚和冷重开；错误依赖装配在写入前拒绝。
这些是持久队列和严格响应值测试，不是 HTTP 或生产 Worker 已接入的证明。

`AccountIconHttpTest` 使用真机实际 loopback ServerSocket/OkHttp、生产认证附加/刷新、真实文件
Room/DataStore 和原生 SVG/PNG，验证独立原始 JSON 的路径/body/query/版本/凭据、公开身份无令牌、
v4 零领取/零恢复、素材/包/双变体确认及冷重开、只读已归属下载与实际 domain 入口。
响应身份/内容/类型/charset/重复键/未知字段/整数类型、压缩/重定向、声明长度/未知长度 chunked
超限/截短、hash/MIME/cache/nosniff 和实际原生坏图均不得确认。另覆盖真实 401 刷新、坏/超限刷新
不保存凭据（含控制字符）、非法本机 access 与在途 401 期间的坏凭据替换不进入重试或泄露原值、
旧账户 401/同账户重登的晚响应拒绝、四类副本/权限变化、可变地址拒绝、会话逃逸、
主请求及刷新取消关闭实际 socket 后 join、响应丢失/同身份重试、中断 sending 恢复、并发所有者
串行及真实 32 项限额后继续原身份。测试服务器等待并关闭自己的全部线程/socket，清理失败传播，
不吞掉晚期断言。明确信息及临时 503 的队列状态和未变元数据分别核对；不使用 MockWebServer/JVM。

另验证真实下载 `409 ASSET_CONTENT_PENDING` 每批仅尝试一次且保留身份/元数据/字节，冷重开后
字节到达可完整确认；等待下载不能饿死声明/上传，固定 32 项预算不变且跨批采用 generation 公平性。
错状态/错 kind/其他 409 仍阻塞，内容等待与后续网络/账户失效不虚报完成或跨会话释放。
这些测试不是生产 v5 服务器/版本门禁、Worker 调度、实际 LAN/WAN 或人工验收。

`AccountIconCatalogMigrationTest` 从冻结 v4 经生产入口升级到 v5，逐列/原始类型/DDL 比较全部六张
旧表、ready、选择和确认，验证新目录为空、当前身份、外键与冷重开；旧迁移继续证明 v1/v2/v3
整链至当前版本且不放宽原断言。错误/缺失/额外/BLOB 身份、错误 master ID、同名合法外来表/视图/
大小写索引以及最终 schema 失败都必须保留旧版及数据，精确移除测试障碍后能重试，不清库。
`AccountIconCatalogTest` 使用真实文件 Room/DataStore、实际 HTTP 和 domain 入口验证只读目录接收、
重复 hash/全变体意图、四页预算和冻结 through 冷续页、后来追加、精确重放及真实下载后的原生字节。
稀疏序列、引用乱序、重复身份、不可变错配、错类型/重复 JSON 键/上下文、旧 CAS 均拒绝，
v4/未来版本不请求目录；空末页不消耗代次。元数据/预留/包/意图/日志/检查点各阶段 ABORT/IGNORE，
最终触发器改写/伪 ready/选包和额度拒绝须整页回滚；坏 SQL 类型/超范围、缺历史/意图拒绝且不修复。
原 mixed pending/sending/blocked/complete、完整确认字段/UUID/ready 保留，两个真实 Room 连接
并发精确投递可在新事务重试；最终真实 SQL 屏障中取消须 join 原工作并冷重开验证全部回滚。
最大合法四包 HTTP 响应测试仍执行 128 素材/256 角色/最长 Unicode 名称与双变体，不安装字节或猜归属。
这些不表示生产 v5/Worker、正式服务器/外网或系统提供者/手机平板人工验收已完成。

`AccountIconBackgroundTest` 使用真实文件 Room/DataStore、原生 SVG、实际 loopback HTTP 与正式
domain/CoroutineWorker 结果，验证无效授权零初始化/零 HTTP、只读冷目录→下载、v4/未来版本零
恢复/领取/暂存清理、精确 v5 清理且保留未知文件、原 operation ID/CAS 冷续、真实 peer 中断和
取消 socket 关闭/join、仅自身期限返回 retry、32 项及 4 页共同轮次预算、永久/临时/内容等待
分类、损坏已知字节/坏队列先停止并保留现场、晚期账户替换不发布，以及 blocked 不饿死独立意图。
真实导入 syscall 屏障证明文件安装结束前后台零 HTTP/领取，失败仍唤醒且显式重试保留全部
意图；真实凭据刷新/无关设置不发布新素材身份，退出发布无效授权。
`AccountIconWorkerTest` 保留有限结果及 retry/failure 区别，上游取消与依赖失败不得伪成功。
`AccountIconWorkCoordinatorTest` 通过实际 WorkRequest 和受控 WorkManager 边界验证幂等启动、
无身份 WorkData/无 INTERNET 约束、30 分钟兜底/30 秒指数退避、导入/网络 2 秒去抖、真实 Android
Network 身份的本地路径/丢失/剩余路径/观察未知、授权/能力变化及退出仅取消自己的工作，
调度/观察异常留下 FAILED、有限取消且显式重启恢复。它不冒充系统实际调度/重启测试。
生产应用生命周期已接入独立素材 Worker，但在线 v5 服务、实际 LAN/WAN/VPN、厂商后台限制、
系统文件提供者及手机/平板分组人工验收仍待执行，不能由这些合成网络或托管构建宣称通过。

`AccountIconRendererTest` 在真实文件/Room/DataStore 上覆盖 PNG/SVG 的不可变缓存命中、
浅深/模板与原色、主题版本/UUID/tint/尺寸/素材身份、账户/server/epoch/重登及权限变化、只读设备，
以及命中时真实文件缺失/损坏/未知 profile 拒绝；验证 LRU 字节与项数、禁用/超单图预算、
失效和淘汰不 recycle 消费者位图。阻塞真实绘制屏障证明账户锁不跨绘制、取消等待实际收尾、
第二实例保持互斥，重新认证或失效在绘制中及 IO→调用方调度间发生时均拒绝旧结果。
生命周期回归直接调用真实 TokenManager 写入口，在无下一次绘制或 Flow 收集时验证全部渲染器
引用立即清空；覆盖退出/失效 refresh/重登/账户、设备、权限与副本变化，同代次 refresh 和无关
偏好不清缓存。真实 DataStore 事务屏障覆盖提交中取消等待实际结束、期间新旧渲染器不能发布、
排队变换前取消不提交，以及变换后失败保留原 owner/ready。冷重开验证其他 namespace 无权读取，
原 namespace 的 ready 字节及 pending operation ID 保留。登记回归覆盖交错提交与提交中新增实例。
这不替代正式 UI 消费者、在线下载或整体 RemoteViews 内存预算验收。

`AccountIconSelectionTest` 在真机真实 Room/DataStore/文件上覆盖选择/清除/重开/退出保留、
三维副本隔离、只读设备仅能选择已就绪包、CAS/精确无变化/并发实例、代次耗尽、SQLite 原始
类型/孤立版本拒绝，以及 ABORT/IGNORE/触发器改写导致整事务回滚。新声明不能暗改选择。
完整包须验证包括未使用素材及 dark 的真实 ready 文件；缺失/损坏保持原选择，不自动修复。
真实绘制验证角色随包变化、固定素材保持、用途拒绝、保留缺图原引用与显式显示占位、无包
无隐藏内置图片、所有登记缓存同步失效且不 recycle 借用位图。阻塞读/绘制验证认证和选择
变化不被图片 IO 持有账户锁/数据库事务阻挡，取消等待真实 IO 且不提交未验证选择。
`AccountIconRendererTest` 另用独立调用方调度屏障验证绘制后选包拒绝旧图、选包已经提交而
响应仍排队时拒绝过期选择，以及取消不虚构回滚且保留真实选择/ready 字节。
这些是未启用的内部入口，不是正式页面/小组件人工选包验收或在线下载证明。

`AccountIconImportTest` 以独立原始清单和平台 ZIP writer，经过真实 PNG/SVG、文件 Room 与
DataStore 验证一次来源预览/关闭/冻结/零写入、整包所有变体和未使用素材的 hash 去重安装、
不自动选包、冷重开精确重试、ID/额度冲突及 ABORT/IGNORE 预留与 ready 写失败。
部分发布/取消保留真实字节与原日志，明确失败不伪报成功；精确暂存恢复保留其他导入和未知
暂存，ready 文件损坏不从原包静默重建。还覆盖只读预览/确认拒绝、缺账户不开源、同代次
刷新保留预览，以及预览/真实文件发布期间认证、三类副本、权限变化和并发确认。
后续图片安装中损坏已 ready 的早期图片必须阻止整包成功；还覆盖整包回读期间的 ready 行
改写/账户切换。128 素材/256 角色的真实整包安装仍在正常单项/分批预算内执行；内部先协作
取消并等待收尾，避免原 150 秒 runner 超时后仍有数据库工作，不提高门禁时间。日志保留
预览与整包校验阶段耗时。非法来源和提供者 I/O 失败须关闭句柄且零写入。
最大包断言真实 fsync 覆盖四个父目录及每张暂存清理/文件/最终目录发布（共 388 次），
但不重复同步同一组父目录；重试的清理同步不能因暂存已消失而省略。
整包重试在任何暂存清理前预检全部已知最终图片；后期图片损坏保留早期自身暂存，ready 的
namespace 缺失明确失败，不创建空目录或重新安装来掩盖损坏。
正式导入还须验证素材/包、安装预留与传输意图同事务：队列额度、ABORT/IGNORE、身份改写、
跨元数据副作用和真实插入屏障中取消均回滚新增数据，冷重开后仍为空且文件 IO 未开始。
失败不能修改旧已选/已安装/已确认包；重试保留 pending/sending/blocked/complete 的实际行、
代次和确认摘要。文件阶段 ready 失败/取消保留已提交的 pending 意图，最大包仍验证 257 条
真实意图和原 388 次 fsync，不放宽 128 素材/256 角色及超时边界。独立素材原子声明测试验证
新增元数据/安装预留/队列整体回滚、重开重放、无文件安装和业务 outbox/全局主题不变。
真实 URI 确认复用冻结字节并只创建原始三条意图；正式 Hilt 页面实际触摸导入验证浅深变体
完整 pending 队列，预览不入队、选包/清除不重写、退出清除页面后重新授权仍保留原意图。
这验证正式本机导入生产者，不代表认证 HTTP、后台调度或 v5 在线联合切换已启用。
这不代表正式系统选择器/页面、全账户配置安装、在线授权或进程杀死/断电验收已完成。

`AccountIconDocumentsTest` 通过真实文件段、生产 ContentResolver 和 ParcelFileDescriptor 管道，
验证偏移/长度、恰好一次打开与关闭、来源修改后确认仍安装冻结内容、缺账户零打开，以及
截短、32 MiB 超限、实际非法 SVG、原始提供者错误和空描述符拒绝且零安装。
完整 ZIP 尚未 EOF 不能提前成功；可靠管道错误同样不得变为成功。
停滞/提供者打开期限、调用方取消和抛异常的取消监听须等待句柄收尾，保留原失败或清理失败；
真实账户切换不能被文件读取持有账户锁阻挡，旧预览不能跨账户返回。
原 `ThemeDocumentsTest` 的全部读写/取消/异常断言继续执行，共享文件机制不改变主题错误语义。
确定性中断回归验证 FileChannel 的中断异常不能覆盖已取消子任务的取消结果，关闭句柄并 join 后才返回；
未取消时的提供者 I/O 错误仍原样传播，不以取消为由吞掉普通失败。
这些不代替正式 Hilt/系统选择器页面、手机/平板人工验收或在线传输。

`ContractIntegerTest` 经真机真实 Json 字符串/树解码验证 Int/Long 极值、负零、超过 Double 精度
的整数、范围溢出，以及指数/小数/字符串/布尔/空值/容器/非规范数字拒绝；图标、主题、配置、
事项版本与素材额度/目录的实际嵌套模型不借数值转换抹掉原类型。真实主题读入验证单次打开/
关闭和旧冻结字节保留；图标/配置 ZIP 回归拒绝嵌套指数整数，合法浮点目标/系数及原生图片
仍完整读取。既有所有共享样例、顶层版本预检和核心 HTTP 的整数/游标断言继续执行，不重建样例。
结构/事实映射器另验证不透明载荷内的 revision、排序、策略版本、周期参数、计时时长及每日分摊
拒绝指数整数，合法 Decimal 指数目标/计数/指标/系数仍等价。实际规划元数据 codec 保留 Long 极值
与超 Double 精度值，拒绝原类型强制转换；事项确认失败不消费冻结工作，全实体恢复失败整笔回滚
且重开后 cursor/数据不变。已有撤销 shadow 的坏 revision 必须拒绝并保留，不能被较旧快照默默规范化。

`NextSyncHttpTest` 在真机实际 loopback ServerSocket/OkHttp 与独立文件 DataStore 上验证八个
核心 v5 HTTP 路径、原副本头/请求 ID/查询、匿名发现、旧版/未知版零私有流量、首次注册不发布
设备/副本及原始注册权限字段证明。独立原始 JSON 覆盖事项冲突/完整检查点和成功证明、不完整
历史/旧结构拒绝、逐项 tuple 回显、稀疏序列、倒退/重复/越界 cursor、两种计时与合法零秒目标/
完整毫秒、错误会话/控制权/代次/整数宽度，以及坏 UTF-8、类型/charset、重复键、未知字段、
截短、已知/chunked 超限、深度/Unicode、重定向/压缩拒绝和有限错误/退避。真实响应丢失后保留
原 operation/command body；核心及其续期响应另拒绝未知/重复字符集和重复 Content-Type，
缺省、大小写、合法 UTF-8 别名与引号声明仍通过真实网络核验。
类型化整数另拒绝指数/科学计数法、正号与前导零，不以第三方 JSON 库的整数转换作为原始类型证明。
ASCII/多字节 UTF-8 超限请求在实际流编码中停止，零私有流量且原账户/游标保持不变。
账户/重登/实例/epoch/设备/完整能力集合/revision 的晚响应不返回数据。
实际 401 续期保留原头/ID，并发仅续期一次；坏续期不保存令牌。原上下文失效时成功续期和真实
拒绝都不能修改当前凭据；真实 DataStore 写入边界另验证排队期间权限变化，不能只在调用前检查。
主请求/续期取消都关闭实际 socket 且 join；所有服务器线程/文件/作用域收尾失败均传播。
这不是完整 Room outbox/在线恢复编排、正式 v5 服务、LAN/WAN/VPN、系统调度或人工验收。
完整门禁仍执行全部用例的固定三批，不过滤本类，也不以编译或托管 CI 代替当前原生结果。

### 后端改动

最低要求为锁定环境中的格式、静态检查、类型检查和对应范围的 pytest（使用 `-p tests.warning_budget`）；
全量范围见上述风险规则。数据库相关改动还必须从空 SQLite 执行完整 Alembic upgrade，并验证模型与迁移一致。

SQLite 驱动升级须保留 `test_database_lifecycle.py` 的真实连接回归：文件库逐次归还连接及 PRAGMA、内存库跨会话存活、应用正常退出/异常/取消/启动失败清理、重复生命周期、清理失败可重试，以及请求写入取消后的回滚和连接释放。不能只依赖测试夹具调用 `dispose()` 来证明生产生命周期正确，也不得通过放宽警告预算掩盖未关闭连接。

事务策略须保留 `test_sqlite_transactions.py` 和 `test_http_snapshot_boundary.py`：独立连接提交后的
可重复读取、首个/读取后的保存点释放仍可外层回滚、DDL/Alembic 中途失败回滚与重试，
以及真实 HTTP 同步/计时/bootstrap/pull 在旧快照写升级失败后的完整回滚与原身份重试。
提交阶段 BUSY 注入仅证明响应/回滚处理；真实 SQLite 锁竞争另外验证，不能互相替代。

非认证行为测试创建种子账户时，可使用 `backend/tests/account_fixtures.py` 复用固定合成密码的
真实、生产强度哈希，避免重复执行昂贵的哈希生成；每个账户、会话与登录仍独立，真实密码校验不能缓存或绕过。
密码创建、修改、升级等认证测试必须直接使用生产哈希函数，不得使用该夹具替代待验证行为。

当前统一入口 `./tools/verify backend` 依次执行冻结环境安装、Ruff 静态检查、只读格式检查、全后端类型检查、pytest 与警告预算、
OpenAPI 一致性检查，任何一步失败即停止。Ruff 仅作为锁定的开发依赖，显式使用
`backend/pyproject.toml`，对整个后端（包括测试、运维脚本及 Alembic）启用 `E4`、`E9`、`F`；
已启用规则没有宽泛忽略或历史错误预算。必要的 pytest fixture 导入使用显式同名重导出，
不得被“无用导入清理”删除；模型注册等必要副作用导入须保留并说明理由。

格式门禁使用同一锁定 Ruff 的 `format --check`，不自动修改文件；既有代码已统一格式，
不维护格式债务基线。格式配置明确禁用 preview 和文档字符串代码示例重写，Markdown 不在本批格式范围内；
工具升级须独立审查格式差异。
纯格式调整须与业务修复分离，并对比 Python AST（包括字符串和文档字符串，忽略源码位置）及 OpenAPI，
确认没有逻辑或契约漂移，不能仅凭格式检查通过宣称行为未变。

类型门禁使用锁定的 mypy，默认扫描整个 `backend/src/`、`tests/`、`scripts/` 和 `alembic/`。
扫描规则不排除文件；测试验证四个目录新增的错误都会被默认入口发现，并核对所有已跟踪 Python 文件在门禁范围内。
启用未注解函数体检查、隐式可空值限制、
无用忽略和冗余 cast 检查，正常跟踪导入；不使用全局忽略、错误预算或跳过导入来取得通过。
这还不是 strict 全注解检查；动态 JSON/反射边界中已有的 `Any` 也不代表已得到精确类型保证。
门禁测试必须拒绝错误返回值、未注解函数体内的错误、缺失导入、修改只读适配器属性、
错误引擎调用、未收窄的迁移版本空值和把 UTC 校验的空值返回当作必填时间；同时验证该校验对
必填、空值、可空输入的精确返回类型，并保留每阶段失败即停及锁定工具调用测试。
同步模型类型整改须保留目标状态组合、跨午夜日期归属、时间精度、空值拒绝和校验错误顺序的回归测试。
计时精度须通过真实命令 HTTP 路径覆盖微秒跨午夜、暂停排除、1001 毫秒片段、刚好达标与原命令重放，
核对数据库与同步输出的每日分配总和等于有效时长，且 UTC 微秒不因分摊丢失。
模型边界同时验证 0/1/1001/1003 毫秒至 24 小时、额外不足一毫秒及不同显式偏移，不能以容差放宽总时长。
认证边界须保留 JWT 内部 subject 与响应公开 UUID 的区别、缺失数据库 ID 的拒绝行为、
分别核验交互 JWT 与受限追加凭据的账户状态、过期拒绝和事务提交顺序。静态探针同时验证响应字段的非空和 UUID 类型。
`test_jwt_security.py` 保留升级前真实签发的合成 access/refresh 冻结片段，不用升级后的编码器
重生成。验证异常 NumericDate、深层 header/payload、非法 JSON/紧凑编码、算法与签名拒绝、
缺失有效期、独立 options 与上游可变 options 回归、16 KiB/32 层精确边界、引号/转义处理、
UTF-8 及解析前拒绝，程序错误仍传播；深度拒绝不依赖宿主递归阈值。
ID/版本边界覆盖布尔、超范围整数及可表示范围内的既有转换；真实迁移 SQLite HTTP 使用生产
依赖验证无效 access/refresh 返回 401、不查询/修改账户。冻结旧令牌保留原字节及低层
密码学验证，但 D-021 升级后不得再通过实际认证/续期；使用真实登录签发的新完整绑定令牌
验证正常使用，不能重签冻结样本掩盖兼容或身份问题。
`test_jwt_runtime_server.py` 在临时目录显式迁移 SQLite，隔离配置与随机密钥/密码，使用实际
Uvicorn 单 worker 和已绑定 loopback socket 验证登录、续期、设备注册、bootstrap、增删改、
增量拉取、幂等重放、账户隔离及异常凭据返回 401；退出时只回收该测试创建的服务进程。
这组 TCP 冒烟验收不冒充全部业务联合验收；计时、冲突、素材及备份恢复继续由各专项矩阵覆盖。
这些测试不替代密钥配置审计、代理请求大小限制或公网部署验收；安全告警按实际调用前提评估，
不得通过忽略告警、宽泛捕获、放宽警告预算或重新生成兼容样本取得绿色结果。
ORM 数据进入响应时可使用 Pydantic `model_validate` 明确运行时校验边界，不得使用
`model_construct`、扩大响应字段可空性或无依据的类型断言规避校验。
管理边界还须验证家庭排序/成员隔离、设备响应不会创建策略，以及家庭创建者引用缺失时
保持非成功响应、整笔请求回滚且不泄露内部异常；不得通过默认归属或残缺成功响应掩盖数据完整性错误。

全后端接入指现有渐进规则覆盖所有 Python 文件，不等于 strict 全注解或消除了动态 JSON/反射中的 Any。
原始 wire JSON 测试和验收脚本的混合值容器须如实声明，不能伪造精确字段保证；载荷有效性仍由协议测试验证。
测试读取可空结果必须先断言存在，保留原有字段、状态和回滚断言；异步夹具必须使用正确的异步会话工厂，
保留外键/WAL、autoflush、expire_on_commit 和生产 HTTP session 边界。
类型整改须区分 ORM 表达式推断限制、经过验证的可空值收窄与真实错误，不使用全局忽略或无依据的 cast 掩盖问题。
后续新增规则、格式化及工具升级查阅官方说明并独立审查，不依赖工具默认规则隐式扩大范围。

### 联合改动

协议、时间、账户、数据库或同步改动必须启动临时后端，至少覆盖：登录、设备注册、首次同步、增量 push/pull、重复提交幂等、创建/修改/删除、账户隔离、冲突、时间与计时、备份恢复。

正式轮次请求由后端 `test_sync_contract_matrix.py` 和 Android `ChallengeSyncContractTest` 共读 `contracts/next/first-release-journey.json`。历史 `contracts/sync-v2/` 样本保留用于拒绝旧报文、核对既有字段及持久指纹。修改共享合同会同时触发两端 CI。

模型/校验依赖升级还须通过 `test_validation_upgrade_contract.py` 的既有规范 JSON 与操作指纹基线。基线只在明确审查的契约变更中更新，不能用新依赖的输出直接覆盖旧断言。OpenAPI 生成器的等价表达差异须逐项解释；同步外壳的通用 `payload` 是开放对象，其具体实体仍由领域模型严格校验，不能据此放宽未知字段或直接计时结果的拒绝规则。

逻辑归档须通过 `test_logical_archive_identity.py`：两个账户复用全部六类账户限定实体 UUID，
目标/习惯、指标关联、事实、计时片段和日期分摊在主键重新分配后仍归属正确；幂等记录与快照
也完整保留。冻结的 `tests/fixtures/logical-archive-v1.json` 来自修复前导出器的纯合成样本，
不能用新导出器重生成以掩盖旧格式兼容回归。`logical-archive-v2.json` 在改为 v3 之前由
`a86ad7b` 的 v2 导出器和合成账户素材数据生成，包含跨账户重复素材身份及 pending 状态，也不得重生成。
须拒绝重复键、未知或非整数版本、损坏校验和、
无法解析的引用及不一致身份，并验证失败后目标库（包括服务器身份与 epoch）逐表保持不变。
真实 HTTP 联合验收还须在导入后重新启动服务，核对 bootstrap 数据和身份/epoch 边界。

后端覆盖率必须同时跟踪 `thread` 与 `greenlet`（见 `backend/pyproject.toml`），
否则 SQLAlchemy 异步数据库调用切换后的已执行代码可能被误报为未覆盖。
修正统计配置产生的覆盖率变化不代表新增测试；仍需检查实际异常路径和断言。

HTTP 提交边界测试必须使用生产 `get_session` 依赖和启用外键的迁移 SQLite，不能用只 yield 会话的
测试 override 替代。至少覆盖提交阶段失败后的非成功响应、整批回滚、原 ID 安全重试，以及认证与
业务共用会话、响应发送时独立连接已能读取提交结果；保存点或 flush 失败测试不能代替 COMMIT 失败测试。

设备协议证明须通过 `test_device_protocol_migration.py` / `test_device_protocol_admission.py`：
真实旧 schema 升级保留全部旧行、身份、外键和非目标 DDL，NULL 不猜测版本，失败后完整回滚并可重试；
已记录证明阻止降级。设备注册仅允许交互 JWT，另测机器凭据拒绝。注册事务覆盖重复注册、拒绝路径与真实延迟外键 COMMIT 失败，
原 v4 响应/权限/身份不变。未来只读门禁覆盖重复或非规范请求头、服务器/设备版本不一致、未知证明、
撤销/跨账户、新快照不复用 ORM 缓存及准入/拒绝均不 flush 待提交修改；测试桥不代表正式路由已启用。
真实单 worker TCP 注册返回后
独立 SQLite 连接读取提交证明；物理/逻辑恢复保留 4/5/未知及账户限定身份，旧冻结归档仍按其原 head 恢复。

`test_v5_replica_replay.py` 使用共享 `next/replica.json`、真实迁移 SQLite、生产认证/事务与
测试桥，核对副本头缺失/重复/非规范、发现后 epoch 改变、旧协议/恢复前回执拒绝、唯一插入
冲突重查、同副本精确重放、最终 COMMIT 失败回滚及完整 start/pause/resume/stop 不重复事实。
指纹独立按规范 JSON 构造对照，保留 v4 固定摘要；准入/拒绝不得 flush 调用方未提交数据。
原事项重放先于载荷校验、全业务矩阵继续执行，不把这些桥测试当作正式 v5 分派或真机验收。

`test_v5_production_sync.py` 不安装测试桥，通过实际主应用八个 register/sync/timer 入口、
迁移 SQLite、交互 JWT 和生产最终 COMMIT 验证受控 v5 分派。设备证明由正式注册获得，
只有隔离测试库显式设置实际版本 5，不能据此宣称部署或 Android 已切换。覆盖原始版本类型、
全部入口的坏头/副本改变/旧未知撤销及跨账户设备、完整事项历史/跨日撤销/单独冲突状态/重放、
两种完整计时/心跳/精确重放、普通习惯/指标关联/事实/删除传播/账户复用 UUID 隔离、旧代次回执
拒绝及 v4/v5 分页边界。新响应缺少检查点或增量结构形状残缺必须失败并逐表保持数据库不变；
五类写入以真实延迟外键最终 COMMIT 失败验证无成功确认、整批回滚和原 ID 重试。
另由独立真实 SQLite 写连接在准入后旋转 epoch：JWT 旧快照写升级应返回 DATABASE_BUSY 并
完整回滚。机器凭据在这些入口一律拒绝，使用记录只由专用追加路径在同一事务内更新。
后续旧 context 都拒绝且无 mutation。此边界不是服务内自动重试或改写冻结请求，
也不是外网/NAS/正式手机客户端人工验收。

统一验证入口通过 pytest 插件和 `backend/warning-budget.json` 登记已有 warning 的完整类别、
规范化消息和最大数量。
未知 warning 或数量增长会令测试失败；减少不会阻断单个增量测试，但完整测试确认减少后，
必须在同一 PR 下调预算。任何预算增加都需要关联明确的问题和审查理由，不能用过滤、宽泛匹配
或提高上限来掩盖可修复警告。lint 基线也只允许随修复缩小。

## 必须长期覆盖的异常矩阵

账户素材文件适配器须在临时目录验证真实 POSIX I/O：账户公开身份隔离、读取不创建目录、
逐级符号链接/非普通文件拒绝、有界输入与真实 PNG/SVG 校验、同 hash 并发重试、短写和零进度、
同句柄回读损坏检查、每阶段 fsync 失败、日志发布/rename/unlink 失败、规范日志拒绝与精确收尾。
目录扫描必须有显式资源作用域，提前停止和异常后均释放句柄。收据不是数据库 ready 或认证结果；
文件测试不能替代后续授权失效、就绪事务、恢复编排及带字节备份的集成矩阵，也不等于 NAS 断电验收。

素材工作池使用真实线程和事件屏障验证：满载不入队/不消费输入，请求取消后线程仍占名额，
迟到成功/失败不继续执行调用方的就绪发布，关闭期间拒绝新工作、等待中断后可再次排空。
另验证实际文件发布取消后仅留下待处理日志、不自动收尾；此测试不使用数据库，因此不能替代
后续 ready 事务原子性验证。不得用固定 sleep 假定线程已进入目标状态或放大并发上限掩盖泄漏。

素材两阶段传输须使用真实迁移 SQLite、交互 JWT、文件适配器与工作池联合验证：PNG/SVG 安装和读取、
同身份重试不重复配额或目录记录、明暗共享字节与账户隔离、文件阶段独立连接可提交、最终重新授权拒绝
账户禁用/凭据撤销/设备或能力变化/服务器与 epoch 变化/不可变描述错配。真实延迟外键 COMMIT 失败、
SQLite 写锁竞争和文件阶段取消必须保留 pending 及重试证据；实际 COMMIT 后取消可能已 ready，须验证
会话连接归还并按数据库事实恢复。收尾失败不否认已提交成功，也不泄露原异常或凭据；ready 文件缺失/损坏
不得伪装成 pending 或空下载。单日志恢复不得替失效请求补授权、清除未知归属或删除最终不可变字节。
这些内部服务测试不代表 HTTP 请求体准入、批量启动恢复或带字节备份已经完成。

素材运行时协调须覆盖完整请求名额而非仅文件线程：尚未读取/返回的请求也占名额，拒绝重复/跨任务/
作用域外使用；错误或取消后，实际线程未结束不能恢复清理。提交后延迟收尾须保留成功收据并暂停新准入，
另一请求成功不能清除此标记。实际目录锁须跨独立句柄和子进程互斥，不删除锁文件；关闭等待取消、并发关闭、
关闭失败重试都不能提前释放仍在使用的根。恢复扫描须验证条目/日志精确边界、未知文件/未证明暂存保留、
逐级链接/非普通文件拒绝、异常下目录迭代器与描述符归还。恢复不可用时仍测试真实 HTTP 事实与计时提交。
内部运行时通过不代表主应用生命周期、自动故障恢复调度、HTTP 限量读取或 NAS 文件锁已经验收。

生产素材接线由 `test_asset_production_http.py` 使用实际 main app、迁移 SQLite 与生产 `get_session`
验证。必须覆盖交互 JWT 授权和机器凭据拒绝、三方协议、全部路径/重放/额度/账户隔离、路径和上下文绑定、UTF-8
与实际 Android MIME、有限错误响应、JSON/字节/目录响应预算、真实 COMMIT 与响应构造失败回滚。
真实接收/文件/响应屏障分别验证独立连接可写、撤销后拒绝、名额持续至发送结束、取消后真实线程排空；
主生命周期关闭被取消不得早于文件结束销毁数据库或释放根。根缺失/链接/未知证据和延迟收尾只阻断
素材字节，实际旧 v4 事实与完整计时命令继续提交；恢复不被新请求绕过退避。实际单 worker TCP 验证
返回成功后独立连接已读取 ready/profile。临时数据库中的测试激活不改变在线 v4，不代替 Android
生产调度接线、NAS 权限/断电、外网或最终用户联合验收。

素材备份归档须验证独立 ZIP writer 的 STORE/DEFLATE、强制 ZIP64 本地头和偏移、65535/65536
真实条目边界、实际条目计数与目录字节限额、重复/额外/遗漏名称、头部错配、未知扩展、加密/链接拒绝。
须有“CRC 匹配声明前缀、但实际 DEFLATE 仍有内容”的反例，另检查截断、尾随压缩流、解压膨胀、
跨读取块、短读/短写、异常和同句柄内容变化。PNG/SVG 从真实素材文件写入并回读，必须验证 hash/profile
与跨账户命名空间，不把 CRC 当作内容身份；文件缺失/损坏/链接不能成功导出。底层通过不代表物理/逻辑
数据库备份接线或真实部署恢复完成，旧逻辑归档入口的资源限制也不能由新读取器测试替代。

物理 v2 备份须用真实迁移 SQLite 与 PNG/SVG 往返，比较除 epoch 外的全表内容、跨账户同 hash、pending
与快照后并发安装；恢复前安全备份也必须含完整字节。验证缺图、损坏、未知 profile/时间、篡改清单、
重新计算 ZIP hash 后的额外条目、原地损坏拒绝与新目录恢复、根锁、未关联日志保留和安装收尾失败重试。
用子进程已提交但未 checkpoint 的 WAL 验证替换失败保留事实，另用真实读锁验证 checkpoint 失败不删除 WAL。
最终目录 fsync 失败可能已经替换数据库，测试须确认新库/素材完整且安全备份可用，不断言虚假回滚。
临时数据库 CLI、旧 v1 独立清单、无覆盖/短读写/输入上限、来源路径替换及保留策略路径拒绝均须覆盖。
本机测试不等同于维护停写的实际 NAS 操作、Docker 包装脚本接线或断电验证。

逻辑 v3 须用真实 PNG/SVG 验证主键重新分配后的账户归属、pending 和不可变元数据；重新导出比较所有
集合原字节，并校验服务器身份保留、epoch 轮换。所有可读版本都验证 ZIP 预检、JSON 重复键/深度/非有限数、
清单/单记录/单集合/总量/行数的精确预算、真实压缩膨胀及未知成员拒绝；不能先构造标准库 ZIP 再限制。
文件阶段须用独立数据库写连接证明预验证事务已回滚并释放锁；验证最终空库重检、真实延迟外键 COMMIT
失败回滚重试、实际提交后异常不虚构回滚、安装日志重试/未知日志保留、既有坏文件保留、来源路径替换、
同 inode 字节后变和最终发布 fsync 失败。旧 v1/v2 用冻结样本读取，不把新格式改数字冒充兼容测试。
素材 ZIP 的一次 verify 不授权后续跳过实际读取；维护普通文件使用非缓冲句柄，避免读缓存遮蔽后续磁盘变化。
真实临时 TCP 验证逻辑导入后重新登录、bootstrap、完整计时和事实幂等重放；不声称已启用在线素材 API。

账户/令牌 UTC 回归覆盖服务器处于 UTC、Asia/Shanghai、America/Los_Angeles，SQLite 往返和
隐式 updated_at 更新、历史无时区 UTC 值不被重写、正负偏移与夏令时重叠、微秒保留、令牌过期
前后一微秒及恰好到期。Android Retrofit 测试已在真机覆盖规范 `Z` 和旧时间字符串及可空字段；
固定响应转换不代表真实服务器联合验收。集中验收时追加一组：管理员新建/禁用用户、本人签发受限授权、管理员代发被拒、双方按权限查看和撤销，确认
页面正常、日期未因格式变化异常；页面当前仅展示时间字符串的日期部分，不在本批改为本地时区显示。

- 无网络、有移动网络但局域网服务器不可达、Wi-Fi 可用但端口不可达。
- DNS、TLS、代理、认证、限流、数据库繁忙和协议不兼容。
- 服务端提交成功但响应丢失。
- 应用被杀死、设备重启、后台限制和同步任务重复调度。
- 服务器与终端时区不同、UTC 日期变化、负时区和夏令时切换。
- 计时跨午夜、暂停后跨日、离线完成后重放、重复 stop。
- 两账户同名实体、设备令牌撤销、服务端恢复后 epoch 改变。

## 验收表述

自动化、模拟器、真机、外网和 NAS 是不同证据。未执行的层级必须写为“未执行/豁免”，不能由其他层级替代。

### 发布前容器 CI（#22）

维护脚本的 argv/流程由 `test_maintenance_scripts.py` 使用隔离可执行替身记录，不调用 Docker daemon。
验证绝对素材根与含空格参数、非法/重复参数零调用、停服务→恢复→独立验证→启动的次序，
以及各阶段失败/TERM 后不自动启动或重试。该批在托管后端 CI 执行，本机按用户约定只做脚本静态检查；
替身不证明 Compose、容器或 NAS 行为，真实容器恢复仍须同时通过下述双架构 CI。

`Container verification` 对 backend/contracts/tools 相关 PR 和主分支变更，在 GitHub 托管的
原生 amd64、arm64 runner 中分别执行真实 Docker 构建及 `tools/verify_container.py`。
本设备不运行 Docker。仓库级 Python 测试只验证脚本的环境门槛、确认数量和恢复比较器，
不能代替两个架构的实际作业；任一失败均不能称为容器验证通过。

两个架构还须在构建产物的 Python 环境实际运行共享 PNG 字节样例，检查生产校验器的拒绝类别
及原生解码后的独立像素预期；安装 wheel 成功或服务健康不能代替解码依赖的运行验证。
本机可以执行同一纯 Python probe 的反例测试，但不得因此运行 Docker 或宣称双架构已通过。

HTTP 演练读取共享 wire fixtures，覆盖全部六类实体、计时命令和幂等重放。备份前确认事实、
计时区间/日分摊、命令、变更日志及 revision snapshot 非空；恢复逐表核对内容而非仅比数量。
损坏校验和与无效 Alembic revision 必须因预期原因失败，失败前后数据库保持不变。
成功恢复后身份保留、epoch 轮换，再启动服务验证登录、bootstrap 与幂等记录。
这是合成数据的容器运行/恢复验证，不是设备计时、真实 NAS 更新或跨版本回滚证明。
不发布镜像、备份或认证信息；公开发布、签名及 NAS 验收仍由 #22 后续阶段处理。

## 网络监控整改的集中真机验收（待执行）

Issue #20 的 NetworkMonitor 变更已按用户约定延后真机/NAS/外网验收，由用户在集中验收时操作。
真机内的受控网络回调和本机 HTTP 测试验证状态机与调用契约，不能代替设备厂商的实际网络路由、VPN 和后台策略。

1. 手机同时启用移动数据与仅能访问 NAS 的 Wi-Fi：冷启动登录/同步，新增打卡与指标，确认同步成功；
   若有 Ethernet 转接器，重复非默认以太网连接。检查“设备有网络”不被解释为“服务器已连接”。
2. 依次关闭 NAS、关闭 Wi-Fi、恢复 NAS 和 Wi-Fi：确认失败时本地记录保留、恢复后自动同步；
   快速切网与多次打开/关闭设置页后仍能同步，无闪退，无重复业务数据；离线点击同步后退出应失败并保留账户。
3. 有条件时通过 HTTPS 代理/外网地址及 VPN 重复上述流程，并测试 VPN 切换底层网络和锁定模式；
   错误服务器身份不得接受，局域网不可达时可回退正确远端，系统阻塞的路径不得被报告为成功。

每组记录 Android 版本、网络组合和结果；具备条件的组可一次完成，其余保留待验收状态。

## 小组件刷新整改的集中真机验收（待执行）

Issue #20 的本地广播替换按用户约定延后真机验收。自动化验证刷新入口、六类目标的加载/更新顺序、
空实例、配置变更、实例故障隔离、取消和有限重试；不能证明厂商桌面、Doze 或进程终止后的实际时效。

1. 添加打卡、正/倒计数、正/倒计时、进度、激励、专注小组件，部分类型添加两个实例。
   在应用内及桌面连续打卡/计数、撤销；完成一分钟计时，检查相关小组件最终状态与应用一致，
   计时过程中的实时显示及指标弹窗仍正常。WorkManager 全量刷新允许调度延迟，不要求每次点击立刻刷新所有实例。
2. 修改名称、切换主题/卡片配色，删除一个绑定习惯及带子习惯的目标；检查所有相关实例更新，
   已删除绑定显示删除提示，未删除习惯正常。增删小组件后再修改数据，确认没有影响其他实例。
3. 修改数据后退到桌面并重启应用；有条件时跨午夜后查看六类小组件（包括计数与计时），确认日统计更新。
   退出/换账户后检查旧内容最终清除。强制停止应用后的系统调度暂停不应被表述为程序可绕过的限制。

刷新失败排查需同时查看 WorkManager 输出 `failed_steps` 和日志：重试耗尽的队列项会结束以放行后继，
不能只用任务 SUCCEEDED 判断所有小组件已刷新。未执行的设备/桌面组合持续标记为待验收。

## 种子配色迁移的集中外观验收（待执行）

Issue #20 的配色 API 迁移使用迁移前固定输出验证 43 个种子、明暗两种模式的 27 个角色，
另覆盖逐项自定义覆盖、无效输入、OLED 与主题导出。数值一致不代替设备上的渲染验收。
按用户约定，真机外观检查留待集中进行：一次切换所有预设明暗主题和 OLED，再检查部分自定义颜色
及小组件配色。新主题格式替代旧种子模板后，只导出完整浅深色板的原始 JSON，不再提供生成式浅色模板；
旧 seed 文件明确提示版本不支持。确认文字可读、配色无意外变化。
此批不修改状态栏/窗口布局，系统栏整改需独立验收。

## 主窗口系统栏整改的集中真机验收（待执行）

Issue #20 的主窗口外观按用户约定延后集中验收。当前自动化只在 API 35 真机验证图标和窗口策略，
Compose 布局测试使用合成 insets 验证嵌套标题、底栏、键盘开关、侧边刘海、标题栏及 RTL；
不代表其他 API、实际厂商系统栏、键盘动画、旋转或分屏已验收。历史 Robolectric 的 API 26/29 结果不算当前证据。
测试工具仅进入测试/debug 配置，不进入 release。

1. 一次检查登录页、四个主页标签、设置和新建/编辑页：系统栏文字和图标清楚，标题不重复留白，
   底部按钮没有被系统导航遮挡。切换浅色、深色、OLED，以及系统与应用相反的明暗模式；
   自定义极浅/极深 primary 时状态栏仍可读。状态栏保留 primary 背景，修复后的图标颜色可能变化。
2. 登录、新建习惯和指标记录中打开/收起键盘，滚动到最后一个输入项并保存；检查键盘不遮挡输入，
   收起后没有残留空白。在带主页底栏的输入场景中，底栏应位于键盘上方，不额外叠加系统导航留白。
   同时检查指标弹窗的输入和保存（它是独立 Dialog 窗口，不由主窗口布局测试覆盖）。
3. 有条件时切换手势/三键导航，并在横屏、刘海侧边、分屏下重复第一组；记录 Android 版本、导航模式
   和结果。建议覆盖 Android 8–9 与 Android 15+；缺少的设备组合保持待验收，不自动视为通过。

## 测试可信度回归（Issue #124）

- 认证测试构造真实 Retrofit，仅在 HTTP 传输边界提供响应；独立断言方法、URL、JSON、响应字段和 401。
- 指标卡片、关联指标、打卡弹窗通过真机 Compose 语义和点击/输入验证，禁止恒真占位断言。
- 仪器测试中的 TokenManager 替身只证明加密器调用；Android Keystore 测试另行检查随机 IV、
  不可导出密钥、认证标签篡改、密钥丢失，以及文件中无明文和重开 DataStore。仅删除测试专用密钥。
- 计时测试从系统 Service 入口执行真实 Room 写入、前台通知、服务重建、重复/过期命令和 outbox 失败回滚；
  使用真实流逝时间，不修改设备时钟，不手工造完成记录。服务重建不等同于进程被杀或手机重启。
- 后端 `async_session` / `test_client` 用于模型和共享会话的 service/router 测试，数据库仍启用生产 FK/WAL，
  但不证明 HTTP 提交边界。提交、跨请求读取及认证持久化使用 Alembic 初始化的 `runtime_engine` /
  `runtime_client`，不 override `get_session`。CORS 方法必须发送真实 OPTIONS 预检并断言状态及允许头。
- 修改测试预期前先说明来自哪个契约或用户行为；用有代表性的错误实现确认断言会失败。
  覆盖率和测试总数均不代表测试预期一定正确。

## 同步持久性真机回归（Issue #126）

Issue #126 当时将 outbox 和同步报文测试迁到真机。首发候选保留 `SyncV2OutboxTest`，由 `ChallengeSyncContractTest` 通过 instrumentation assets 读取正式轮次请求与历史拒绝样本。
`SyncDurabilityTest` 通过真实 Room、DataStore、Retrofit 与同步仓库验证请求重放、分页恢复、
确认边界、epoch 保护和合并失败，关键断言在关闭并重开存储后执行。
传输边界模拟异常不代表真实服务器幂等已验证；游标与 Room 分属不同存储，也不能据此宣称跨存储原子性。
本批验证结果、故障注入和剩余迁移清单见 [同步持久性报告](reviews/2026-09-20-sync-durability.md)。

同步父记录更新必须覆盖已有子记录而不是仅检查父字段：运行中/已完成计时、命令、区间/分摊、
打卡、指标记录与关联都须在重复合并及数据库重开后保留。还须拒绝同名不同身份的静默替换，
验证整页失败回滚以及明确删除后同名重建。真实计时服务回归应在一分钟倒计时运行中应用
同步变化并等待自动 stop，不能只在 DAO 测试中手工构造完成记录。对应 #169 的范围、
旧实现失败证据与验证结果见 [记录保留回归](reviews/2026-09-21-sync-record-preservation.md)。

## Room 迁移真机回归（Issue #128）

Room v3 的事项预备列须从提交的 v1/v2 schema 经生产入口升级并重开。`RoomUpgradeCompatibilityTest`
继续逐表比较全部旧列、冻结 outbox、冲突、计时与时间元数据，另外检查新增列均未初始化，
不因忽略新增列而放弃旧数据检查。DDL 对比只排除有意追加列的表；未声明变更的索引/触发器须保留，
最终 schema 和 identity 由 Room 与提交的当前 schema 双重检查；v3 文件保持为历史夹具。
`OneTimePreparationMigrationTest` 覆盖中途 DDL 失败回滚/修复重试、版本号碰撞但 identity 不符时拒绝、
新增列重开/事务回滚、跨日意图保留和隔离账户清理；这些合成事实只证明存储，不代表 v5 操作链、
服务端确认或 UI 已接入。完整真机测试继续覆盖当前 v4 行为。

`OneTimeLocalIntentStoreTest` 使用生产 Room 文件库和 DataStore，覆盖首次同步前离线完成、
跨日撤销/再次完成、原 operation/event 与冻结载荷重开、重复请求和身份复用拒绝、outbox 写失败
整笔回滚、独立协调器并发 CAS、账户/登录 generation/epoch 变化及 token 刷新、事实设备权限、
拒绝后继隔离和结果未知时原请求重放要求。孤立事实、非法持久状态、墓碑及载荷损坏不能被自动修复。
`ProtocolNextActivationBarrierTest` 覆盖每个旧同步变更入口，分别注入策略/部分投影、部分意图
和孤立拒绝队列，断言零网络请求、事实/队列/偏好不变且后置回调不运行。
这些测试不代表 once 创建、线上 v5 HTTP 或 UI 已启用；对应路径须另行接入并联合验证。

Room v4 的 `CompletionFollowUpMigrationTest` 从已提交 v3 schema 验证全部旧列/DDL 与冻结请求原样保留、
不推测旧提示、第二张新表创建失败后的整笔 DDL 回滚与重试、唯一约束及账户清理。v1/v2 的迁移测试
继续比较每一旧列与未改变的触发器；DDL 对比排除明确新增的表及其索引，并通过 Room 与
提交的当前 schema 校验新结构。旧版本号碰撞而 identity 不符仍拒绝，未知降级不自动清库。
`CompletionMetricPromptStoreTest` 覆盖提示创建失败连同完成/outbox/凭据回滚、草稿重开、整组指标
第二条 outbox 失败后无部分写入、原时间/ID 重试、确认移除后不重复保存、明确删除后不复活、
并发草稿 CAS/提交、跨日/撤销/再次完成、跳过与不再询问、关联重建/墓碑、单位变化显式确认、
有限数和 Unicode 备注边界，以及账户/epoch/权限失效。提示与凭据的孤立行也必须阻断旧恢复入口。
当前仍未切换 UI、普通习惯/计时提示和 v5 网络；不能把本地 saved 或提交凭据当作服务器成功响应。

`OneTimeAcceptedEventStoreTest` 使用真实 Room/DataStore 校验完整完成→撤销→再完成的顺序确认、
重开后原请求准备、先拉取后成功重放且队列不被提前消费、重复成功和独立协调器并发确认。
成功证明错配时间/日期/时区/来源/正文/身份/revision 必须零写入；确认删队列失败要回滚权威投影、
shadow 与触发器标志，下一次可按原请求重试。乱序增量、同版本分叉、快照篡改、整页中途失败、
墓碑/缺失父记录、拒绝前驱、账户/epoch/设备/登录变化及权限撤回均覆盖。指标草稿和已保存观察值
在完成与撤销确认后原样保留，UTC 等价表达按同一瞬时处理。夹具独立构造服务端事实，不使用
被测 mapper/reducer 生成唯一预期；这不是 HTTP、后端操作重放或完整 bootstrap 的联合验收。

Room v5 的 `OneTimeTransmissionMigrationTest` 从提交的 v4 schema 经生产入口升级，逐表比较旧列、
DDL 和本地凭据/草稿，不生成推测的发送身份；验证建表后 schema 校验失败的事务回滚、修复重试、
版本 identity 拒绝、唯一绑定、拒绝结果 CAS 和账户清理。v1/v2/v3 迁移继续走生产完整链，旧表
及冻结请求断言保留；有意变更的结构另由导出的 schema、Room 与下述 v6 专项校验。
发送测试还须覆盖首次绑定/尝试回滚、同账户重登、设备/服务器/epoch 改变后拒绝改绑、拉取时使用
首次来源设备、缺失/篡改传输记录、明确拒绝持久化与重开后因果后继隔离、拒绝事务失败重试、
错配/矛盾结果零写入、已接受事实不能改成拒绝，以及保存的指标事实和后续草稿不因拒绝而丢失。
网络失败不等于逐操作拒绝；这些真实存储测试不代表 HTTP/冲突恢复 UI 已完成。

`OneTimeHistoryStoreTest` 使用真实 Room 文件库、账户 DataStore 和独立事实夹具，覆盖空 checkpoint、
逆序完整历史、重复与重开、缺中段/缺尾/缺整份历史/缺 checkpoint/重复事件、完整正文错误、
多事项第二项写入失败连同第一项事实/投影/shadow 回滚、静默忽略 INSERT 拒绝、补齐增量缺口、
较旧快照及改写历史拒绝。还检查原请求和指标草稿保留、拒绝分支仍隔离、账户会话/设备/epoch
及父墓碑/未初始化保护，以及 300 次转换的批量恢复与重复恢复；来源结构与游标不由该入口修改。
上述证明事项历史组件的持久化边界，不取代尚未接入的全账户结构、普通事实/计时与 HTTP 联合恢复。

`NextStructureRestoreTest` 使用真实 Room 和账户 DataStore，验证结构与事项历史同事务恢复：
父子/事实乱序、重复与重启、缺父节点或普通习惯作父节点、相同 revision 分叉、较旧结构、
墓碑拒绝、冻结结构操作保留、未确认事实不被确认、无历史策略转换及已知事实/计时/删除 shadow
锁定、名称互换保持本地 ID、后续事实/shadow 失败与静默忽略 INSERT 的全量回滚和重试、
未初始化旧行/node_kind 变更拒绝、登录 generation/epoch 切换隔离。游标与既有 outbox 不由此阶段推进。
普通事实、计时和关联的联合恢复、素材授权及 HTTP 入口另行验证，不能把此阶段视为全账户恢复完成。

`NextCommonFactMapperTest` 在真机验证普通打卡/两类计数值、撤销身份、附带字段与历史追踪模式、
指标原时间/单位/备注、关联端点及提示/显示开关；身份、字段、类型和数值不能静默降级。
计时覆盖微秒跨午夜累计分摊、暂停、总和与日期错误、夏令时 23/25 小时日期容量、
单调有效时长大于 stop 墙钟间隔，以及设备切换时区后结果不变。带微秒的每日进位不得被逐日
向下取整误拒绝；总毫秒数仍严格相等。纯映射不替代完整原文的事务持久化、HTTP 认证和计时状态机验证。

`NextCommonRestoreTest` 通过真实 Room 文件库和账户 DataStore，将普通事实/计时/分摊/指标/关联
与目标结构、事项历史放入同一事务，覆盖乱序、重复重开、迟到 shadow 失败、静默忽略 INSERT、
已有日期分摊替换失败后的逐表回滚及同身份重试。核对完整原文、本地主键、来源标记、冻结 outbox
与游标保留；首次事实不能借用当前设备猜测缺失的冻结来源，未尝试/被拒绝/错配请求不得认领。
另覆盖普通撤销乱序及缓存撤销保留、跨活动/重复撤销、链接唯一对冲突、缺少快照依赖、不可变事实
分叉/墓碑、待处理与被拒绝链接编辑、重复本地事实 UUID、计时命令保护与 epoch 变化。
该存储入口不是完整账户替换或 HTTP/游标激活；相应协调器与人工验收仍须单独完成。

`ObjectAppearanceMigrationTest` 从已提交的 Room v5 schema 独立建库，比较全部 16 表原始列与
约束属性、冻结 outbox、提示和传输绑定；旧外观不猜测转换。覆盖 v5→v6 重开、未知 identity
拒绝、验证失败时两列与触发器替换一起回滚后重试，以及角色/固定素材/Once 日期的真实持久化、
结构更新仅产生一个 outbox、确认投影不产生结构 outbox、失败回滚与账户清空。此前 v1/v2/v3/v4
升级测试继续比较全部原始列；仅对新增列及明确替换的两条触发器调整 DDL 比较，并在 v5 测试中
核对触发器只有声明的新增字段条件。不得借新增列删除旧数据或冻结请求断言。
`OnceScheduleStorageTest` 覆盖日期边界/非法日期、外观严格解码、Room 重开、无周期扣分及旧 mapper/
配置导出拒绝；`ProtocolNextActivationBarrierTest` 覆盖仅含外观或裸 Once 的旧同步/恢复零写入保护。
这些测试不代表素材授权、配置包或页面消费者已接入。

`PlanMetadataMigrationTest` 从已提交的 v6 schema 独立建库，经生产入口升级及重开，比较 16 表
原始列数据、非变更 DDL、外观/冻结请求/拒绝传输，验证只增加 nullable planMetadata 和对应触发条件；
未知 identity 拒绝、DDL/触发器失败回滚后重试继续保留旧库。此前迁移测试继续验证原始字段与触发器，
只追加本次声明的新列/触发条件差异，不以最新 schema 重新生成所谓旧库。
`NextStructureMapperTest` 覆盖真实 next 夹具、一次性日期、四类周期计划/三类追踪模式及正倒数、
目标日期窗口与状态、指标三种聚合/范围目标、角色及固定引用、时区切换、秒/小数/偏移精度、
Room 重启后再编辑导出、元数据更新/outbox 的无操作与失败回滚、账户清空、严格类型及溢出拒绝。
`ProtocolNextActivationBarrierTest` 另外覆盖仅有 planMetadata 时全部 11 个旧修改入口在联网前失败，
保留队列、事实和账户设置。纯结构映射不替代素材授权、父子关系/历史锁和 HTTP 联合恢复验证。

Room 依赖升级还须执行 `RoomUpgradeCompatibilityTest`：从已提交的当前 schema 独立建库，
通过生产入口打开及重开，检查全部业务 / 同步表、schema identity、触发器、事务回滚和 Flow 通知。
库升级不应凭空变更 schema；无结构变化时保留原 schema 文件，并记录无差异证据。
本批边界与结果见 [Room 兼容升级报告](reviews/2026-09-21-room-compatibility.md)。

Room 后续升级还须验证关闭后的挂起读写明确失败且不隐式重开，重开后全表数据保持不变；
Flow 允许合并连续写入的中间通知，但取消订阅/关闭/重开后必须仍到达最新提交值，且 outbox 数量准确。
不得吞掉关闭异常或让遗留订阅跨测试存活。新系列结果见 [Room 稳定版报告](reviews/2026-09-22-room-stable.md)。

`FactTimeMigrationTest` 通过生产 `HabitDatabaseProvider` 和提交的 v1 schema 验证真实升级路径，
禁止测试另建一套与生产不同的 migration / fallback 配置。未知 schema / 降级须断言明确失败与磁盘数据保留。
迁移失败后应关闭 Room，用独立 SQLite 连接检查版本、DDL、事实、触发器和完整 outbox 是否回滚，
并验证移除故障后的重试。时区边界预期使用独立日期和毫秒字面量，覆盖实际完成时间与计划日期不同的情况。
本批结果、故障注入和限制见 [Room 迁移报告](reviews/2026-09-20-room-migration.md)。

## 同步冲突与拒绝恢复真机回归（Issue #130）

`IncrementalSyncRepositoryTest` 的 15 个旧场景已逐项对应真实存储测试，迁移映射见
[冲突与拒绝恢复报告](reviews/2026-09-20-sync-conflict-recovery.md)。共享 fixture 只控制 HTTP 边界，
不模拟 DAO、仓库或合并器。冲突保存与解决失败须核对事实、shadow、冲突记录和 outbox 一起回滚，
显式重试必须产生新 operation ID，并从磁盘验证准备字段清空。
放弃被拒绝修改沿用现有界面约定：移除待同步记录、保留当前本地数据；随后 bootstrap 应用服务端已有记录。
测试预期不得仅从当前实现推导，必须核对协议样例和用户界面约定，并保留代表性错误实现检出证据。

## 持续真机迁移

历史测试已按 [真机迁移总账](reviews/2026-09-20-device-migration-status.md) 完成迁移；后续新增及修改也须遵守以下约束。
纯算法也在 instrumentation 中执行；参数化展开数须与静态方法数区分。Retrofit 请求预期直接使用仓库样例，
不能用被测 DTO 自己编解码生成唯一预期；网络边界只采集请求，断言回到测试协程执行。

## DAO 真机持久性回归（Issue #134）

历史 Room/DAO 测试使用隔离 testbed 中的生产数据库入口，包含实际迁移、外键和同步触发器。
查询不能仅断言非空：必须覆盖准确记录集合、排序、停用状态、关联隔离及半开区间端点。
写入失败须核对事实和 outbox，关闭重开后验证回滚，再验证合法重试；不要只检查异常非空。
范围和更新时间预期使用独立字面量，避免时钟分辨率和 sleep 造成偶然通过。
详见 [DAO 回归报告](reviews/2026-09-20-room-dao-device.md)。

## 习惯业务真机回归（Issue #136）

配置导入须用独立原始 JSON 验证字段含义，并用真实 SQLite 写入失败验证整笔回滚与重试；
同一映射器生成输入再导出比较不能作为唯一预期。协调器的可见性发布、失败状态和取消透传
须有具体断言；边界替身不证明真实调度、桌面或服务执行。层级校验按 D-003 从仓库写入口验证，
拒绝后关闭重开核对业务与 outbox 均不变，同时保留合法移动/解除归属的正向场景。
故障注入会临时改变仓库源码，不能与包含仓库级检查的验证并行；必须恢复后再执行完整验证。
详见 [习惯业务报告](reviews/2026-09-20-habit-workflow-device.md)。

## 网络和计时同步真机回归（Issue #138）

网络回调夹具使用真实 Android capabilities / LinkProperties，路由选择通过边界替身和本机 TCP 服务验证；
不能等同于 VPN、NAS 或外网验收。DataStore 和 HTTP fixture 必须显式关闭并暴露服务线程意外异常。
计时同步使用真实 Room/Retrofit，固定 wire JSON 预期，验证响应丢失、临时/永久拒绝、错配确认与重开重试。
只有 command ID 和 session ID 都匹配才能改变对应命令。详细记录见
[网络与计时同步报告](reviews/2026-09-20-network-timer-device.md)。

## 主题与资源真机回归（Issue #139）

#243 将旧 ThemeManager、CustomThemeRepository、种子导入/参考模板导出及旧 APK seed 文件移除。
对应旧服务测试随 API 退役，不用于维持已取消的兼容行为：文件读写/并发/链接/失败清理/取消由
`ThemeFileRepositoryTest` 与 `ThemeCatalogRepositoryTest` 承接；另补全非法身份对读取、查找、
安装、删除和暂存回收的零副作用，以及悬空链接保护。目录损坏项须显式显示，不沿用旧静默忽略语义。
导出由 `SettingsThemeDocumentsTest` 验证完整双配色原文往返、失败重试和旧 seed 格式拒绝，
不再验证“导出时生成浅色参考模板”或非法颜色回退。旧 43 seed 色值、OLED 与覆盖色断言仍保留，
原生成器/模型仅移到 `androidTest/testing/legacy` 作为冻结比较夹具，CSV 字节不得改变；
生产 APK 不包含该生成器依赖。窗口测试改走实际新主题入口，保留全部布局/系统栏断言。

`ThemeCatalogRepositoryTest` 使用真实 DataStore 和文件验证安装/删除日志、同身份并发重放、
浅深双引用保护、选择已读文件后与删除竞争、实际偏好磁盘失败（预留前和文件发布后）、
写入/rename/unlink 前后失败及关闭重开恢复。未知暂存和未登记冲突文件不能被认领或清理；
链接/FIFO/目录拒绝、删除后根身份替换停止提交。损坏摘要阻止导出/重放/选择/冷读取，目录仍保留
故障与待完成项供显式处理。128 版本、64 MiB 物理存储和序号收尾预留分别验证，不能仅检查计数模型。
完整目录重复解码须验证有界精确原文缓存的不可变性，原文/序号变化及损坏输入不得复用旧值；
保留 128 次实际安装和原有重复设置断言，不通过减少边界规模、循环次数或延长门禁优化耗时。
摘要使用独立规范 JSON 的固定 SHA-256 值验证，切换默认语言也不能改变内容身份。

`DeviceThemeRepositoryTest` 覆盖独立实例并发冷启动只初始化一次、完整浅深/模式/卡片快照重开、
过期选择拒绝、一次来源预览/确认/完整原文导出/删除闭环、文件发布后中断的启动恢复、
损坏偏好和已选文件缺失的明确 failed 状态、观察者完整快照与取消关闭。旧偏好和无关账户设置保留，
不启动 MainActivity，也不以这些内部仓库测试代替设置页及小组件验收。

`SettingsThemeDocumentsTest` 从真实 ContentResolver 文件 URI 验证预览不安装、取消无写入、确认不重开
来源、完整导出后再导入、失败与取消目标、单一目标选择器及选择器启动失败后的重试；保存选择保护
与原设置回归不因新主题入口被删减。`ThemeDocumentsTest` 使用真实文件段和 ParcelFileDescriptor
管道验证 EOF/偏移/长度、读停滞、写回压、提供者打开取消、调用者取消、句柄收尾及原始错误传播。
提供者取消回调抛异常时仍须取消并等待读写子任务；保留原失败并附加清理错误，不能把已写出的部分或完整文件误报为成功。
不能只给协程加超时却留下仍读写目标的后台任务；API 35 结果不代替 Android 8–10 的实机验证。

`ThemeRecoveryViewModelTest` 使用真实 DataStore/文件验证损坏当前主题的显式替换、保留模式/卡片/
无关偏好、损坏元数据不重置、过期选择拒绝、未完成安装取消和已选引用保护。
`ThemeRecoveryPresentationTest` 验证恢复入口、错误脱敏、320dp/1.3 倍字体的滚动与显式确认、
删除取消/再次确认及所见目录序号。`ThemePresentationTest` 验证实际 Compose 明暗/OLED/卡片
快照、原选择器身份与内置名称、预览双配色和确认回调。组件测试不代表手机/平板整页或厂商桌面验收。

`SettingsThemeIntegrationTest` 从实际设置页触摸进入模式/主题/卡片选择与预览确认、删除取消/确认，
核对真实生产 DataStore、文件及冷读结果。使用生产 Hilt 注入的 workflow/controller 和小组件入口，
两者须是同一 singleton；同步观察和刷新派发使用显式边界，仍验证提交后的排队次数。
测试持有的控制器/页面 ViewModel 在收尾时关闭；不启动 MainActivity，也不把 Activity 组件测试当作
正式 App 登录、系统文件选择器、六类桌面组件或手机/平板人工验收。

`IconLibraryViewModelTest` 使用真实素材 Room、独立 DataStore、文件段/管道与生产控制器验证懒构造、
取消/过期/无请求回调、原冻结预览确认、账户及权限切换、只读选择、部分安装显式重试、关闭 join、
选包实际回滚与错误发布、就绪文件损坏不修复、旧绘制拒绝及借出像素不回收。
另以计数密钥边界从 Main 调用生产控制器，要求目录/授权检查和发布在非 Main 上执行，
每次仍证明当前 access 密文；坏 access 拒绝、坏 refresh 不改变本机授权，真实认证快照仍解密两者。
`IconLibraryIntegrationTest` 使用 Hilt 注入的真实 singleton/controller/凭据和实际页面 ViewModel，
通过官方 ActivityResultRegistry 测试边界触摸选择并返回真实 URI，核对实际 PNG、SVG、浅深、
模板/原色像素、预览不安装、安装不选择、选择/清除持久状态及注销后清除页面而保留文件。
它不启动系统文件提供者或 MainActivity，不等同于生产 Hilt ViewModel factory 导航/进程死亡、
手机/平板人工验收。收尾先移除 Compose 消费者，clear/join ViewModel，再等真实图片工作退出，
最后关闭独立素材库；只删除精确 testbed 测试 namespace，不触及正式 App。
真实 Room/文件/Keystore 不受 Compose 测试时钟驱动；图标库组件测试登记实际 loading/busy
的 IdlingResource，在后台空闲后执行原有 5 秒界面条件/像素断言，而不把界面等待误作整包 IO SLA。
不修改 Espresso 空闲策略、单例 150 秒或三分片各 25 分钟预算；错误/真实挂起仍失败，
不能通过报告空闲、替换真实存储或删除业务断言取得通过。收尾先注销该资源再取消并 join 所有者。
依据：[Compose 测试同步](https://developer.android.com/develop/ui/compose/testing/synchronization)。

`ObjectIconControllerTest` 使用真实独立素材 Room、DataStore、私有文件和原生渲染，验证角色选包/
清除与固定素材不变、用途拒绝/占位不改引用、在途绘制跨账户/server/epoch 失效、同副本重新认证、
关闭不再读取及坏文件/显式刷新不静默修复。凭据 cipher 为计数边界，不声称该夹具执行 Keystore；
真实 Hilt/Keystore 仍由图标库集成测试覆盖，不可移除。
`ObjectIconPresentationTest` 从实际习惯、父目标、子项、普通/平板指标卡捕获真实像素并检查原尺寸/
打卡与导航回调；20 次真实卡片参数更新后授权读取/绘制计数不增长。另检查实际选包、固定引用、
主题浅深/模板着色及注销清图/字节保留。指标详情新增真实 Room 外观行与私有素材的 hero 像素，
原 56dp 和业务行/outbox/历史不变。已有 v4 录入、计时、布局、汇总等断言继续保留。
这些组件/夹具不代表生产新引用写入、v5 在线接入、系统提供者或整页手机/平板人工验收完成。

`DeviceWidgetThemeTest` 须从真实私有存储冷启控制器，在不启动 MainActivity 的情况下构造、应用和
绘制 Glance RemoteViews，核对显式浅/深模式与系统相反时仍固定、system 的双色板及 OLED 实际像素。
同时验证生产卡片配色解析器的个性化颜色、缓存 tick，以及失败只显示错误入口、不渲染正常内容。
这不代替生产 Hilt 冷启动、六类小组件完整业务输出和真实桌面生命周期验收。

`BuiltInThemesTest` 验证七份实际 APK 主题的固定身份/版本、模式范围、完整角色、只读结果与
一次 IO 输入关闭。36 个 Material 输出须与已有独立 CSV/OLED 基准及 9 角色字面量一致，
并比较测试专用的原渲染夹具；实际 Compose/Glance 输出不可只检查非空。新增状态值、文字配对对比度和
图表映射另有断言。安装覆盖全套预检、缺失/错误身份/损坏零安装、真实文件重开/并发幂等、
同版本冲突、第三份写入失败的实际保留集合与重试、取消关闭及旧文件不变。不得改变旧 CSV
来迎合新颜色；这些安装器测试不代替生产入口集成或人工视觉验收。

`DeviceThemeStoreTest` 使用真实文件 DataStore 与已安装主题验证整份选择的持久化、关闭重开、
独立浅深主题及三种模式到实际 Compose/Glance 颜色、卡片风格、旧/无关偏好保留。
另覆盖并发 CAS、过期/ABA、严格格式/类型/大小/序号耗尽、文件缺失/损坏（包括无操作）、
实际 DataStore 写入失败后的整份回滚与重试、排队中取消及提交后取消的真实磁盘状态。
观察者须忽略无关偏好更新，并在选择变更时传播文件错误；测试关闭 scope 并等待完成后才重开/删文件。
不启动 MainActivity，不将此内部入口当作设置页、厂商桌面、跨进程或主题功能整体验收。

`ThemeFileRepositoryTest` 使用真实私有文件验证完整主题的一次输入、关闭/取消/异常、1 MiB
边界、严格 JSON、不可变预览、原文导出、重开与并发重试/同版本冲突、身份及路径拒绝。
短写/零进展/部分写/损坏回读、fsync/rename/清理失败和发布前后取消须分别核对实际文件，
保留旧版本、旧主题目录，存储入口不写当前选择，不能假定失败即回滚。
两份精确原文解析缓存须验证输入副本不可变、淘汰，以及合法变更/损坏/缺失/链接仍被读取或拒绝。
根替换停止发布，未知暂存不被删除；
重复操作须归还 FD。共享严格 JSON 预检也须继续通过全部 IconPackArchiveTest 反例。
这是内部主题版本存储验证，不代表主题页面/当前选择或文件系统断电实验已验收。

`IconRasterTest` 检查实际 PNG/SVG 图片的等比透明留白、原色/模板双 alpha、明暗变体与回退、
PNG 采样的奇数/极细尺寸及像素存储上限、SVG 显示分辨率与视口裁剪、尺寸边界和损坏拒绝。
共享不可变位图必须到达真实 Compose ImageBitmap 像素和 Glance RemoteViews 绘制结果，
不启动 MainActivity、不回收已发布像素；这不是厂商桌面、账户缓存或全页面接线验收。

`ThemeEditDraftTest` 验证全部 104 个角色独立编辑、完整导出、不可变色板、Unicode 名称边界、
有界非法输入、单项重置和恢复身份。`ThemeEditorWorkflowTest` 使用真实 testbed 私有文件与
Preferences DataStore 验证内置分叉、自定义最高版本加一/耗尽、目录序号事务冲突、重复确认、
发布后响应丢失、冻结候选重试、日志重开以及来源删除后的已提交结果识别。发布前失败的空日志
经重启恢复后，显式重试仍须保存同一候选；出现更高版本或来源删除时不得新建替代版本。
确认前保存状态快照
和持久文件不一致时不得覆盖另一份内容；非法/未来/重复键输入须保留以供明确取消，不默认为空。
`ThemeEditorDialogTest` 实际触摸与输入覆盖验证门禁、原生颜色像素、重置、浅深/分组保存状态、
明确丢弃和只读完整预览。`SettingsThemeIntegrationTest` 经真实设置页、ViewModel、Hilt
控制器及文件完成编辑/导出，检查保存不切换当前选择、不误刷新小组件、不修改内置来源。
UI 保存状态注册表模拟与 SavedStateHandle 输入重建不代表真实 OS 杀进程、强制停止或旋转测试，
亦不代表手机/平板完整视觉及无障碍人工验收，正式 App 与用户数据均不操作。

`ThemeIdentityLabelsTest` 检查同身份多版本后缀复用、顺序/名称不影响映射，以及 128 个碰撞身份
加长至完整 UUID 才可区分。`ThemeIdentityPresentationTest` 通过真实 Compose 触摸检查同名版本、
互斥选中语义、菜单不误选、窄窗/两倍字体的完整名称语义与可达操作、浅深当前选择和损坏版本
禁止选择/编辑/导出但保留明确删除。设置 Hilt 集成在同名 v1/v2 间实际切换，验证完整持久引用、
当前版本信息、冷加载及恰好两次小组件刷新请求；不将短码视为存储身份或全页面人工验收。

`StatusAppearanceTest` 检查实际同步图标像素及本地化状态语义：success/error、上传/下载/恢复、
离线优先、Idle 和未登录，覆盖保存色板的明暗/版本变化。同步、拒绝处理、角色申请的按钮
可用性与回调按原规则验证，包括离线显式同步；不将显示色变化当作同步状态机修改。
真实 `ParentHabitCard` 验证成功/失败/进行中的标记、展开与导航；显示解析另检查 alpha 底板、
文字与图形阈值及无完整主题上下文的 Material 回退。既有整卡淡化保留；测试不代表淡化卡片、
手机/平板全页面或厂商桌面的人工可读性验收。

`ResolvedThemeTest` 从共享原始主题 JSON 和独立不同角色值核对 36 个实际 Compose 颜色、
Glance 26 个 Material 角色及明确的 widgetBackground、全部状态/图表值、明暗配置与显式模式。
它不启动 MainActivity，覆盖输入 Map 后变、不可变快照、非法字段/颜色和不执行未知生成器。
对比度检查黑白/原色的独立数值、4.5/3 临界灰色、前景/背景 alpha、实际底板及所有 256 个灰阶。
这不是主题导入持久性、所有页面视觉或厂商桌面验收，消费者接线须另有集成测试。

`ChartAppearanceTest` 通过真实 Vico Canvas 像素验证保存色板的曲线、目标和网格、浅深模式及
版本切换、对象强调色不覆盖主题、旧颜色编辑和非法旧值回退、显式覆盖与卡片实际背景。
透明背景/底板变化和曲线 3:1、文字 4.5:1 分别有显示解析断言；展开/收起不误导航。
既有 `TrendChartTest` 的 7/30 天与平均/合计/全部交互回调全部保留；不改变统计时间规则。
组件像素不代表手机/平板全页面、所有图形及厂商桌面可读性已经人工验收。

`LocalIconFilesTest` 在隔离 testbed 私有临时目录执行真实 PNG/SVG 写入、重开与读取，验证
短写/零进展/部分写失败、同句柄回读损坏、文件与目录 fsync/rename/清理失败、发布后失败重试、
已有损坏保留、路径链接/目录/FIFO 拒绝、操作身份及精确清理、输入冻结和文件描述符释放。
API 26 没有公开 Java O_CLOEXEC 常量，生产使用已核对的 Android Linux ABI 标志进行原子打开；
真机检查实际文件/目录 FD_CLOEXEC，并在 API 27+ 比较公开常量。API 26 实机仍未验收，不以新版本真机冒充。
不把 syscall 故障注入当作断电实验，也不将文件原语等同于账户授权、Room 安装提交或启动恢复。

`IconPackArchiveTest` 通过真实 PNG 解码/SVG 绘制验证只读图标包输入，正常包使用平台 ZIP writer，
ZIP64 与攻击边界使用独立原始记录夹具，不调用被测解析器生成唯一预期。覆盖 Stored/Deflate、
本地/中央 ZIP64 与结束记录、四种数据描述符、变体/去重、CRC/长度/完整压缩流、重复/缺失/额外条目、
路径/链接/特殊文件/加密与记录重叠拒绝；Unicode path 附加字段须保持原名。
实际运行 32 MiB 压缩读取、1 MiB 清单、16 层 JSON、128 素材/256 角色/257 条目、64 MiB
逐图展开的等于上限与超限验证，检查 hash/尺寸/像素和不可变结果。短读/零进展、真实协程取消、
源关闭及 I/O 异常保持各自含义；从未重开输入，也不把成功校验当作安装/账户授权/线上传输。

`ConfigBundleArchiveTest` 使用共享原始配置正反例和平台 ZIP writer，验证完整七个示例节点、
计划/目标窗口/指标聚合与关联保留，真实 PNG/SVG/明暗字节及去重依赖闭包。另检查空配置、
缺图角色、深度不可变列表/周计划/色板、一次打开关闭/来源后变/副本隔离、严格类型/历史与未知字段
拒绝、非法父引用、JSON 重复键/UTF-8/Unicode/深度、缺失/额外/路径/尾随记录和实际图像错误。
实际 8 MiB 清单经解压和模型校验，超限明确拒绝；单独图标包仍拒绝超过 1 MiB 清单。
源 I/O/关闭异常与取消原样传播，不包装成成功或元数据错误。共享 ZIP64/32 MiB/64 MiB
及图像 profile 矩阵继续由原图标包测试执行，不删减或扩大旧预算。此入口不持久安装，
不代表系统选择器、账户授权、替换事务、稳定身份或同步/人工验收已通过。

自定义 SVG 必须执行真实 `SvgRendererTest` 位图断言，不能只运行 XML/path 检查器。
共享绘制样例覆盖 viewBox、变换顺序、继承、填充/描边、组透明度与模板 alpha 合成，
另验证流入口、实际 Float 精度下的虚线工作预算以及资源边界。后端消费同一组文档验证
静态预算与拒绝原因，但不把它表述为后端 SVG 像素测试。精确支持范围见 [SVG profile](SVG_PROFILE.md)。

主题 CSV 基准从 instrumentation assets 读取，移动时须校验原始字节不变。OLED 使用固定 27 角色
设计值，禁止调用被测颜色生成器生成导出预期；非空断言不能代替实际颜色相等。
格式化资源使用固定结果检查参数顺序与补零。详细记录见
[主题与资源报告](reviews/2026-09-20-theme-resource-device.md)。

## ViewModel 真机回归（Issue #141）

登录回归使用真实 DataStore，覆盖跳过首次同步后的数据归属、未同步数据不可跨账户接管、
同账户重登保留 replica/权限、旧无归属数据显式接管，以及加密写入失败后的整体回滚和重试。
`TokenManagerTest` 还在第二个凭据加密时注入故障，比较整个存储快照，防止 owner、会话或
设备进度先行提交。仓库/网络边界替身不代表已完成真实服务器登录或人工页面验收。

ViewModel 的真实存储测试使用生产 Room 入口；唯一 DataStore 文件及其 scope 必须在清理前取消并等待结束。
UI 保存成功必须同时检查持久化字段/outbox；失败必须检查无部分数据、无成功状态且可重试。
测试夹具遵守 D-003，不用已废弃的普通父节点/孙节点替代当前删除行为。会显示 Toast 的 suspend UI 操作
应在真实 Android 主 Looper 上测试，不能依靠 Robolectric 宽松线程行为。详细记录见
[ViewModel 报告](reviews/2026-09-20-viewmodel-device.md)。

### Compose 与系统栏真机回归

窗口几何与系统栏标记由真实 Activity 验证；可重复的注入 Insets 不等同于真实键盘/旋转验收。
趋势图必须检查实际默认选中、双向切换与聚合回调，不能仅验证枚举；指标详情必须从页面点击到真实
Room/outbox，并检查数据库重开、取消/确认删除和回调次数。数据类结构断言保留但不计为页面交互覆盖。
证据见 [Compose 审查报告](reviews/2026-09-20-compose-device.md)。

### 桌面组件、计时入口与测试收尾

进度组件测试必须调用生产刷新逻辑并读取真实 Glance 状态，不能在测试里重复计算结果。
组件配置过滤需启动真实页面；打卡回调检查事实/outbox 和刷新排队，缺少 ID 时检查无写入/无排队。
账户清理检查调用当时的绑定状态及失败传播，不能只断言最终空值。Glance 状态、派发边界与 Worker
替身断言不代表实际 launcher、后台调度或设备重启验收。完整迁移和豁免见
[组件审查报告](reviews/2026-09-20-widget-timer-device.md) 与 [最终验收](reviews/2026-09-20-test-confidence-final.md)。

`WidgetTimerReadTest`/`WidgetTimerActionTest` 检查原开始规则、明确无活动会话、原切换身份、
账户/命令序号变化、冷重开及有界严格声明解码；声明不能充当授权。
`ProductionWorkflowInjectionTest` 调用计时/焦点组件的真实 Hilt 刷新并检查 Glance 中的同一会话声明。
`TimerServicePersistenceTest` 从非导出的实际计时 Activity 开始/暂停/恢复，实际点击放弃和切换确认；
过期确认不能改写新的会话。沿用真实一分钟计时，检查提交后指标票据、元数据/关联变更拒绝、
原业务/outbox 同生、重复点击不追加第二批以及账户切换后拒绝旧弹窗。
这些完整类的定向结果只证明所选链路，不代表厂商桌面 PendingIntent、所有组件外观或正式协议联合验收。

### v2 配置设置入口与旧入口隔离（#160，2026-10-10）

实际 MI 6 / Android 15 真机运行仓库 `android-targeted`，不运行模拟器、JVM 或 Robolectric。
`SettingsConfigV2WorkflowTest` 从实际 SettingsScreen/ViewModel 点击系统文件契约入口，使用
生产 Room、原 producer/导入日志、账户素材库、真实文件描述符及 loopback HTTP 接受链。
系统选择器交付和 provider open 为边界替身，结果通过原 ActivityResultContract.parseResult；
不是人工系统提供者、正式 APK 或真实 Android→后端联合验收。

新增11项覆盖：选择文件前冻结导出、一次读入后来源变化、确认只报告本地提交且新事项未完成、
真实写入失败/冷重开/错误文件恢复沿用原身份、明确放弃 prepared、预览后副本变化与同账户
重新认证、旧选择器排空与真实 pipe 取消/关闭、只读及孤儿日志防回退、真实损坏偏好不清库、
部分及最终实际 HTTP 收据损坏不报成功，以及旧服务/迟到 JSON 回调不得清空或裁剪新副本。
旧 `ConfigImportServiceTest` 新增检查点/损坏日志阻止空替换，原6项导入回归保留。

本批记录不同源码快照，不拼接为全量结果：

- 最初构建失败：`20b74408bc2c407aa566f068b4ee1c43` 的次构造器注解目标错误；
  `c1a6524fac574d7e84bc5db8a4fcefb8` 的4项英文计数文案 lint；均未执行行为测试。
- `3687b6f20af44f7ba1b948c4bee29338`：31项中28通过、3失败。两个夹具错误为冷重开后
  仍引用旧 creator、重复插入检查点；生产缺陷为成功消息早于刷新后的进度发布。分别修正
  真实夹具与入口发布顺序后，`85b3f72b60c3493aaf519a3a2b1f3e44` 同4完整类31/31通过。
- `59d2742e07e746ab9d8a9447a95bc7e2`：NextConfigImportRepositoryTest（12）、
  NextConfigExportRepositoryTest（13）、当时 SettingsConfigV2WorkflowTest（10），35/35通过；
  构建1分39秒、connected 3分30秒。之后这两个仓库实现未变。
- 增补旧 API 防护时，`2640f32b56b141728caabc290b6dccff` 构建因测试缺少 serialization
  扩展 import 失败，未执行行为测试；补 import 和独立等待回调后，最终证据
  `5348514256af452ab236678e56674f85`：SettingsConfigV2WorkflowTest（11）、
  ConfigImportServiceTest（7）、SettingsViewModelTest（13）、SettingsThemeIntegrationTest（4）
  四完整类35/35通过，失败/错误/跳过均0；构建1分10秒、connected 2分20秒，XML 116.699秒。

每次成功均由仓库 wrapper 校验新 APK、真实 discovery、原始 XML 和新覆盖率文件；清理
testbed 两个包及拥有的进程。`ConfigBundleDocumentsTest` 的5项在前述31项矩阵已通过，
此后该文件层源码未变，未为新增旧 API 防护重复运行。根检查51项通过；lint 无新增问题，
未修改基线、单例150秒/整批25分钟期限、断言、发现集合或执行过滤。
未执行全量 Android/覆盖率校准、默认 v5 启用、真实服务器联合、正式 APK 安装、系统文件
提供者与手机/平板人工、外网/NAS 或本机 Docker 验收。主题安装/导出选择及完成事项模板选择
仍待接入，不以这些定向结果宣布 #160 完成。

### 配置完成事项模板与主题选择/安装（#160，2026-10-10）

本批接实际导出选择页与导入可选主题安装：真实业务快照/当前事项投影、完整主题版本和
明暗预览，默认未选；只缩小冻结定义；导入主题使用原持久分配的新身份，再执行既有目录/
文件日志，不自动切换主题。Hilt 生成工厂已核对注入真实 DeviceThemeController，不走空替身。
没有改 Room/schema、后端/HTTP、默认 v4、依赖、业务时间/计时条件或已确认手机/平板布局。

SettingsConfigV2WorkflowTest 保留原11项并新增5项：实际页面选择一个完成事项和同名主题v2、
选择后改名/新增v3不混入且历史/outbox不变；实际导入勾选主题、真实业务失败后目录可见、
冷重开/重选原文件沿用同一映射和安装幂等；第二个主题真实文件写入失败保留第一个及真实
INSTALLING日志、业务不写入、明确放弃不删主题；取消/重新认证不触发隐式新导出，非法
主题与旧认证拒绝；实际17个已安装候选中16个可导出、17选择拒绝，不截断文件或改变主题。
用例使用真实目录/文件/Room、原producer、真实SAF描述符和已有系统选择器边界；不是人工
外部提供者、正式APK、平板/桌面或 Android→真实后端联合验收。

首轮五完整类66项为65通过/1失败，0错误/跳过；证据
`a2903ac83dca453aaed0e329330c17f3`，build3分13秒、connected5分19秒/XML294.027秒。
四相邻完整类50项通过：NextConfigExportRepositoryTest13、NextConfigImportRepositoryTest12、
ThemeCatalogRepositoryTest21、SettingsThemeIntegrationTest4。唯一失败在新增页面故障用例：
错误提示先发布，随后才刷新持久日志；夹具只等待提示和busy=false，就解引用尚未刷新出的
progress，产生NPE。确认 wrapper/Gradle及两测试包退出后，仅加强夹具等待真实PREPARED，
不改变生产源码、数据/目录/恢复断言或期限，不为此重跑未变四类。

最终完整 SettingsConfigV2WorkflowTest16/16通过，失败/错误/跳过均0；证据
`38d10d0dcce842c7af69ea927da15b1c`，build23秒、connected1分48秒/XML84.942秒。
原66项失败XML保留在最终prior-results，不把分批结果拼成66项最终成功或全量门禁。
根51项、构建/lint/告警门禁、真实discovery、新APK/原XML/新非空覆盖输入核验及两测试包清理
通过，源码/文档编辑不与构建/测试并行。150秒单例、25分钟整批、基线及发现/执行规则不变。
未重复未变长计时/最大素材测试；全量覆盖校准、v5 Worker/全消费者联合、旧路径最终移除、
最大图吞吐、正式APK/系统提供者/手机和平板人工/外网/NAS及本机Docker未执行。#160仍未完成。

### 业务自动同步取消与错误分类（#160，2026-10-10）

AutoSyncWorker 原样传播结构化取消，保留当前 v4 执行及 HTTP 策略；为新协议联合接线增加
明确重试/人工处理/坏响应和 HTTP status/code 分类，不把所有 IOException 都视作断网。
默认协议、注册、队列 ID/原字节、数据库 schema、UI、调度名称/频率/网络条件及期限不变。

新增完整 AutoSyncWorkerTest14项，在隔离真机运行真实 Worker 适配层和认证 DataStore，检查
未登录/未绑定不执行、成功单次调用、直接取消原异常身份、实际运行协程取消、依赖初始化
失败、v4 原策略、401 凭据保留/清除、新协议暂时/永久及坏响应分类。三项真实 loopback HTTP
使用显式测试桥将旧仓库依赖接到生产 NextSyncRuntime：403 和无效响应不能确认原工作，
断流进入退避，冷重开后请求身份/来源/字节保持不变，cursor/最后成功时间不提前发布。
该桥不是正式 Worker v5 分派，也不代表 WorkManager 系统 REPLACE 或厂商后台验收。

首轮构建因新夹具误用 RequestBody 而非 Retrofit 要求的 ResponseBody 失败，行为测试未开始；
证据 `cae3b48784ae433387f5cbe71ca29be4`，build1分51秒。确认 wrapper/Gradle/两测试包退出后
仅修正夹具类型，生产源码不变，重新执行同一组完整类，不把失败记为通过。
最终四完整类34/34通过，失败/错误/跳过均0：AutoSyncWorkerTest14、
AutoSyncCoordinatorNetworkTest2、SyncManagerTest6、NextSyncRuntimeTest12。证据
`8dedfc4af1c540dda67de3f1d3bc41d4`，build27秒、connected1分35秒；根51项、构建/lint/告警
门禁及真实APK/discovery/XML/新非空覆盖输入核验、两个隔离测试包及拥有进程收尾通过。
150秒单例/25分钟整批、发现集合、断言及基线不变；未执行全量 Android/覆盖率校准、
真实后端联合、正式APK安装/人工、外网/NAS/本机Docker或默认v5启用，#160仍未完成。

### 正式注册、共享同步分派与新建导航（Issue #160 / D-019）

2026-10-10 将手动/Worker 正式入口接至共享版本分派，v5 只进入挑战完整档位；服务器
advertised/minimum 默认 v4 未提升，不自动转换或清理数据。四个新建路由先等待实际创建
凭据，再显示既有页面；目标子项复用父凭据，旧表单晚提交在业务事务内拒绝。

定向矩阵在 MI6/API35 实际授权真机执行。首批 11 完整类161/161，失败/错误/跳过0，证据
`13f7198ece194a9f911aaef702d6c31a`；build1分28秒、connected5分54秒、XML325.295秒。
包含 BusinessSyncRepositoryTest12、TokenManagerTest14、NextObjectCreationTest12、
ObjectCreationEntryTest3、SyncDurabilityTest19、AutoSyncWorkerTest14、SyncManagerTest6、
ProtocolNextActivationBarrierTest16、NextRoundSyncRuntimeTest10、NextSyncRuntimeTest12、NextSyncHttpTest43。
真实 HTTP 发现/注册/挑战 bootstrap/pull、手动/Worker 分派、冷重开稳定安装身份、实际创建
及原请求上传、取消、账户/副本/设备/能力变化、并发旧写入及最终 COMMIT 空基线检查均在范围内。
Compose 准入组件及实际指标表单、目标 SavedState 重绑定亦验证，不代表完整 NavHost/Hilt/正式 APK 人工通过。

之后仅修正已收到 HTTP/坏响应的手动提示分类，及空基线排除 SQLite 自身统计表；不重复
11 类矩阵。受影响五完整类51/51通过，失败/错误/跳过0，证据
`f700b5822114428395dd49e06d50c718`；build3分12秒、connected2分24秒、XML116.24秒。
范围为 BusinessSyncRepositoryTest13、SyncManagerTest8、SettingsViewModelTest15、
NextObjectCreationTest12、ObjectCreationEntryTest3，含真实 ANALYZE 元数据、HTTP403/422/坏
注册响应、嵌套真实 I/O 与协议 cause、人工同步及同步后注销诊断/保留账户。不将两次重叠范围
加总成212个独立用例，亦不拼接为最新提交的全量通过。

原两次构建失败保留：`52639040d10a4d23a680748411b6f095` 为 Hilt 注入文件重复生成，build43秒，
旧生成目录整体移至可恢复的 `android/build/df-160-generated-BikI06/app-build/` 后，干净构建
通过生产 Hilt；后续同一生成状态的增量构建亦通过，不据此宣称 Hilt 工具链缺陷已永久修复。
`0836ea81d3c341c988f62d975d6d39e5` 为新测试误导入成员 assertDoesNotExist，build5分39秒；
仅移除错误 import，保留全部断言。两次行为测试均未开始，收尾后才改动或重建。
根51项、最终构建/lint/告警门禁、实际APK/发现/XML/新非空覆盖输入与两测试包/拥有进程
收尾通过，150秒单例/25分钟整批和 lint 基线不变。完整 Android/覆盖校准、实际 FastAPI 联合、
正式 APK、手机/平板人工、外网/NAS/本机 Docker及默认 v5 发布未执行；#160仍未完成。

### 当前设备权限正式接入（Issue #160，2026-10-10）

现有设置按钮经 SyncManager/共享分派接实际 v5 设备 HTTP 和条件权限发布，原账户/副本/
设备/安装及完整挑战 ACTIVE 证明在网络前后复核。真实创建消费者读取更新后的权限。
v4 正式控制重新核对精确协议/认证/副本；设置 ViewModel 不吞掉取消或发布取消错误弹窗。
不改默认 v4、Room schema、后端、依赖、手机/平板布局，不新增编辑开关/设备列表 UI。

MI6/API35 首轮八完整类发现139项，build3分35秒；运行至113项后有3失败并进程崩溃，
证据 `b88d283e09ef420cb818c0587d15aa25`，connected3分53秒/XML209.61秒，未完成整批。
两项新断言误把公开探测的 active URL 选择及同账户重新登录保留原设备当成权限变化；另
一项 v4 夹具把零长度 POST 当作 JSON 解析，异常逃出 OkHttp 线程导致进程崩溃。
四个已完整通过且未受夹具修正影响的类为 NextSyncHttpTest43、TokenManagerTest14、
BusinessSyncRepositoryTest13、NextObjectCreationTest12；其余未完成部分不据此称通过。

包装/Gradle/测试包退出后只修正夹具，生产实现不变；完整复验失败/未执行类并加共享夹具
相邻类：NextDeviceControlTest10、SyncDurabilityTest21、SyncManagerTest9、
SettingsViewModelTest17、ProtocolNextActivationBarrierTest16、SyncConflictDurabilityTest13。
六完整类86/86，失败/错误/跳过0，证据 `60a8b63a6f3c4f859308241066614ecf`；build21秒、
connected3分30秒/XML188.499秒。真实 HTTP/Room/文件 DataStore 验证主设备与编辑真/假、
只读新建门禁、权限发布/Room冷重开、坏默认字段/设备/安装/平台/修订/标志、HTTP403、
响应丢失后原设备重试、取消释放/重开、网络中重新认证及能力变化、plain/缺证明/副本/
未知版本拒绝；保留 v4 冲突/重试及事务回滚矩阵。原失败 XML 保留，不拼成139/168项全量。

根51/build/lint/警告、APK一致性/实际发现/XML/新非空覆盖输入和两包清理通过，期限和
断言不放宽。完整 Android/覆盖校准、实际 FastAPI联合、正式APK/完整导航/手机平板人工/
外网/NAS/Docker/默认v5发布未执行。另 PR #373 精确 head f436c726 的 CI38012840531
attempt1在 compileDeviceTestKotlin 因 GC overhead / OOMErrorException 失败，build5分45秒；
不把本地定向通过替代该 CI，不据未重跑声称容量修复。后续独立处理编译容量再继续冲突入口。

### 设置页原请求重试分派与问题操作保护

手动重试从 ViewModel/SyncManager 进入同一 BusinessSyncRepository 分派，原账户捕获与版本
核验先于 v4 拒绝队列恢复；v5 保留原 ID、冻结字节和永久拒绝，合法独立工作仍继续。
六个旧问题操作捕获保护异常并显示诊断，取消继续传播；不改既有成功后的行为或界面布局。
具体 v5 问题列表和人工冲突恢复仍未完整接入，不能把网络重试当作业务冲突解决。

MI6/API35 首轮七完整类102项：101通过/1新断言失败/0错误/跳过，
`5de46f9ef76a4b68bffcd505e5ab4212`；build2分52秒、connected4分12秒/XML226.073秒。
新增断言误把 HTTP 错误码 DENIED 当作文案，实际契约为 SYNC_HTTP_403；不是102项通过。
已完整通过且未受随后 ViewModel/夹具修补影响：BusinessSyncRepositoryTest17、
SyncDurabilityTest23、SyncConflictDurabilityTest13、TimerSyncDurabilityTest5、
ProtocolNextActivationBarrierTest16、SyncManagerTest10。真实 Room/DataStore 与隔离 HTTP 验证
首次注册、冷重开原字节重放、永久拒绝保留及独立上传/下载、v4原重新提交、未知版本/认证
变化/损坏状态保护和计时相邻边界；脚本响应不是服务器真实幂等事务的证明。

确认包装/Gradle/两测试包退出后，合批修正新断言及六个旧问题按钮的异常/取消处理，
仅复验完整 SettingsViewModelTest：19/19、0失败/错误/跳过，
`86ad8cc7f7fc49138a5ae3dc862dab1a/targeted.json`；build1分54秒、connected1分9秒/XML46.559秒。
原失败 XML 保留在该次 prior-results；实际发现/APK/XML/新非空覆盖输入和两包清理通过。
根51/build/lint/告警通过，原150秒单项/25分钟整批与基线不改，不拼成103/121项最终全量。
完整 Android/覆盖校准、真实 FastAPI 联合、正式APK/导航/手机平板人工/外网/NAS/Docker及默认v5
发布未执行。复验后只更新文档，不再改可执行实现或断言；精确提交 CI 另行核对。

### v5 账户绑定的只读同步问题（Issue #160）

正式设置计数/窗口使用同一快照，验证普通、计时、事项和重新挑战的原来源/冻结日志/结果，
损坏状态不伪装为空，账户过渡清空展示并拒绝迟到发布。只读结构预览不生成持久替代，
普通待发送不视为错误；真正的前置等待、开始规则变化、权限和重叠按原发送证明显示。
v5 不暴露旧恢复按钮，v4 原操作保留；无 schema/HTTP/后端/默认 v4/依赖/既有布局变化。

MI6/API35 首轮 `2c0460facbca431b902ff5bddfc47c43` 因新夹具的整库证明读取缺少 Room
事务主动中止，不计通过。补齐夹具后完整九类191项 `7289c3c4e5214e21b1a66bf8d1f810ae`：
186通过/5失败/0错误/跳过，connected20分13秒/XML1187.547秒。
三处新仓库夹具失败分别为响应误改指标创建时间（两例）和故障注入被真实外键阻止；
新 ViewModel 夹具未订阅重新配置的变化流。另一既有32层因果用例触及150秒上限，
日志持续推进到28层，不能解释成挂起，也不是191项通过。原失败 XML 保留在后轮 prior-results。

确认进程/测试包退出后合批修补夹具、加强同数量持续订阅及拒绝计时附件归属校验。
同一 send/accept 内缓存纯 envelope 绑定：必须匹配完整原意图、设备和实际字节，仍受原
256项/2MiB共享预算约束；不缓存 SQL、账户、权限或回执证明，原逐次审计保持。
最终四完整类 NextCoreRequestStoreTest47、NextStructuralCausalStoreTest25、
SyncProblemReaderTest16、SettingsViewModelTest22，110/110通过、0失败/错误/跳过，
`0fc5d6db156d440bb757061fb883d5e1/targeted.json`；build2分18秒/connected6分34秒/
XML372.341秒，32层用例121.072秒。该改善不证明最大图性能或所有容量问题消除。
首轮其他完整类 BusinessSyncRepositoryTest17、NextRestartWorkflowTest39、
NextRoundOneTimeStoreTest9、NextRoundTimerStoreTest13、SyncProblemsDialogTest4 已通过；
未重复这些未修改的类，不拼成192项最终全量。根51/build/lint/告警及APK/发现/XML/覆盖输入/
两包清理通过，150秒单项/25分钟整批与基线不变；最后复验后仅更新文档。
人工恢复、实际 FastAPI 联合、全量/覆盖校准、正式导航及手机平板/外网/NAS/Docker验收
仍未完成，无正式APK安装/清除、部署或合并；精确提交 CI 另行记录。

### 测试迁移后的独立复审（Issue #149）

计时服务测试必须从命令调用前后的真实单调时钟获得有效时长上下界，排除暂停/重建时间。
仅检查 `durationSeconds >= 60`，或把实际记录重读后与自己比较，都不能拒绝时长被错误放大的实现。
完成后还须核对记录、stop 命令、运行区间、日分摊及重开数据库的一致性；不得修改系统时钟或手造完成记录。
错误放大时长、计入暂停时间的可编译变体都须被断言拒绝。复审范围和证据见
[二次审查报告](reviews/2026-09-20-test-confidence-followup.md)。
