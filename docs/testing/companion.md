# 打卡伙伴与计时跟进

以下是专项配置的操作条件。先读[普通真机要求](android.md)和[进程恢复入口](../PROCESS_RECOVERY_TESTING.md)，再按实际设备、源码、发现清单和授权核对预算。历史设备预算只对应原候选。最新一轮 [K60 报告](../reviews/2026-12-15-k60-full-recheck.md)保留了失败及后续定向结果。

## 设备专项

**协议首发的 K60 Ultra 全量。** 以下为该次授权的专项预算。先以候选覆盖包做全套和三片的真实发现，从同机测量和注明来源的跨机估算预排容量。三个普通分片分别预留 9、10、9 小时。两次构建、独立 Worker、覆盖率和收尾另计，整个运行上限为 31 小时 15 分钟。这个数是防止整片超时丢失结果的上限。完成后立即释放设备。每个业务方法仍执行原业务与安全断言并保留防挂死上限。历史速度按[性能判定规则](../TESTING.md#性能与功能分开判定)记录。

沿用下文的完整运行命令，显式指定已授权 K60 的 `ANDROID_SERIAL`，使用同一源码及依赖的 Worker 工作树，以及该机自己的 `--budget-reference`。原生覆盖包执行三片。按原设计单独运行的三个真实 Worker 方法在 K60 的独立配置里按顺序、同进程执行；它们不需要操作系统桌面。最终核对整套身份、三份覆盖输入、真实设备和逐项结果。原生失败保留在该轮报告中。中断后使用原会话的 `--resume`，开始和截止时间沿用原值。

**打卡伙伴 Mi 6 专项全量。** 2026-12-01 用户授权调整正式分片的整片机时与真实 Worker 配置。`f81ef793` 按冻结的 774、832、812 分钟执行。12 月 3 日的三片分别为 855、885、785 分钟。12 月 5 日换姿修订新增两项，依据 Mi 6 真实发现和逐项耗时，只有第 1 片超出原时限。该批第 0、1、2 片分别预留 855、950、785 分钟，共 43 小时 10 分。另计两份构建、真实 Worker、校准及收尾，宿主总上限 46 小时 25 分。每片开跑前仍须根据候选 APK 的实际发现校核估时。历史会话的续跑及终态复核使用与该会话一同冻结的工作树和片额。构建上限、业务期限和方法级特例按对应配置核对。性能偏差只作观察。[分片估时依据](../reviews/2026-11-30-companion-acceptance-matrix.md#正式三片的实际容量与专用配置)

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

## 打卡伙伴双包与 Room v21 的定向验证

伙伴包库和设置使用真实 v1/v2 样包。覆盖撤销文件访问后的双槽安装、跨版本混选、规范摘要、删除重装实例、A→B→A、选择器晚到、损坏关停、断点恢复与容量边界。设置测试分别核对显式账户选择和原设备级计数开关。使用已授权真机，按本节前述规则确定批次预算。

```sh
./tools/verify android-targeted \
  com.dayforge.data.companion.CompanionLibraryTest \
  com.dayforge.ui.screens.settings.companion.CompanionSettingsTest \
  com.dayforge.ui.screens.settings.SettingsThemeIntegrationTest
```

针对 v20→21 迁移子步骤，在已有 COUNT 主根上升级时，须核对迁移前后 Room identity、全部旧表原生行与旧 DDL；从 v21 对照旧根时只剥离 `timer_metric_stops` 表、两个索引和三条冻结触发器。主根认证及其锚点使用这份精确的 v20 视图。派生 COUNT 封套另验原账户绑定、原 MAC、完整可达节点和控制代次，才可用原密钥更新封套。已有 v19→20、空库初始化、正常重开、清理、GC 和副本恢复拒绝矩阵继续按影响运行。新增的完整迁移类可单独执行。

```sh
./tools/verify android-targeted com.dayforge.data.local.TimerMetricStopTrustMigrationTest
```

复验计时测试遗留的自动同步工作时，在同一仪器进程先跑完整 `TimerServicePersistenceTest`，再跑完整 `CheckHouseholdJourneyTest`。前者用真实计时服务、Room 和 outbox 检查开始、暂停及切换，并在测试账户的调度入口记录同步唤醒。后者在原 WorkManager 执行真实 Worker，核对同步回执、实际退出与清理。进入后者前，两条自动同步队列中已有的工作必须都已终结。

旧习惯级待填标记的升级另跑 `com.dayforge.ui.metrics.LegacyTimerHintUpgradeTest` 完整类，三项各限 150 秒。该类在真机测试包内生成历史 v20 Room 文件，按原版 DataStore 键写入两个习惯的标记，再通过正式 Provider 执行包含 v20→21 的完整迁移，打开[当前主库](../ARCHITECTURE.md#当前生产架构)。验收覆盖隔日的具名入口、已有关联历史、无关联历史、明确清除前后原业务行和 outbox、A→B→A 对旧入口和清除动作的拒绝，以及两个新 Stop 各自跳过或录入后的结果。此类需保留独立 XML。旧 APK 覆盖安装的已绑定 COUNT 和逐 Stop 跨 PID 续办另有设备运行记录。[专用恢复门禁](../PROCESS_RECOVERY_TESTING.md#计时指标待办跨进程续办)

伙伴包的系统点选可与普通设置回归分开核对。Mi 6 上从真实设置页打开形象 ZIP 和个性 JSON 两个按钮，在 Android 文件选择器内各选对应的测试样包。逐一检查返回后的名称与版本、安装前后的当前搭配、显式应用后重新进入设置的两个确切实例。专用测试 APK 的只读文档根可提供每份文件的真实打开次数，普通已验目标 APK 保持相同字节。实际运行的两组 APK 摘要、外置仪器补丁、原始结果与已知冷启动失败见[系统选择器验收](../reviews/2026-11-30-companion-delivery.md#mi-6-系统文件选择器的真实往返)。

当次候选、实际运行范围、结果和待验项目见[伙伴一期验收记录](../reviews/2026-11-30-companion-delivery.md)。

### Mi 6 伙伴四档实屏对照

同一来源分别执行功能和近发布两批。每批完整 `CompanionCountComparisonTest` 4 项，使用 API 31+ 的窗口帧期限。保持原设备开关开启，依次比较未显式选择的旧熊猫、账户简洁、内置完整、账户关闭。每例从相同两张计数卡、八条指定历史、空发送队列和未导入包开始。一次真实本地引导同步后，操作期间没有主动上传或关联指标弹窗。A、B 各触摸原按钮一次，两条命令的事务结束分别按命令 ID 与原按钮、事实和发送源对应。第二项只等原按钮可点，真实准入和最终保存均需观察。完整档另把角色拖至 A 的原按钮松手，先验证原事实与队列，再执行相同的两次点击。

从仓库根目录运行，预先设好 JDK 17、Android SDK 和授权 Mi 6 的 `ANDROID_SERIAL`。两批顺序执行。历史相邻的两项家庭旅程合计 176.514 秒，该次四项首次估 6 分钟执行，按 1.5 倍加 3 分钟留出约 12 分钟的设备预算。当时的分支冷构建超过 1200 秒，本例在启动前单列 3600 秒冷构建上限。整批 2700 秒、单项 150 秒，功能与性能分别留档。[历史预算依据](../reviews/2026-11-30-companion-plan-review.md#历史数据与可移植性)

```sh
DAYFORGE_BUILD_TIMEOUT_SECONDS=3600 ./tools/verify android-targeted com.dayforge.ui.CompanionCountComparisonTest
DAYFORGE_BUILD_TIMEOUT_SECONDS=3600 python3 -m tools.run_companion_calibration
```

普通批次使用覆盖构建和隔离 Widget，保留早期反馈与最终画面的截图候选。近发布批次使用无覆盖 `releaseCalibration`、真实 Widget Worker 和内置图，关键区间只采原窗触点、准入、语义、事务与系统 trace；截图在两张原卡均发布已存后采。启动命令打印独立证据目录，保存 APK 摘要、设备、预算、发现、XML、`observation.json`、PNG 与 `comparison.pftrace`。首次双按钮可操作的起点是已准备数据后的页面打开，应用进程已启动。以 100／500／700 ms 分别对照输入至原位反馈、原生提交及必要结果，逐笔报告超标。未采到处理中状态时保留空值。语义或截图时间不能确定熊猫写字或庆祝的首个实际呈现帧。

完整档报告拖动期间窗口实际总时长与该帧期限，并列整段回调丢失数。复核系统结果时用下列查询查看该进程、该拖动切片的逐帧图层、迟呈现与归因，按应用窗口图层统计。没有匹配帧时记录未归属，不能报零卡顿。四次受控任务不能估算 P95。像素需另行查看原 PNG，首次使用者的保存判断、额外拖动及隔日是否继续使用须由独立真人试用记录。[Perfetto FrameTimeline](https://perfetto.dev/docs/data-sources/frametimeline) · [Perfetto 采集命令](https://perfetto.dev/docs/reference/perfetto-cli)

```sh
trace_processor query -f docs/testing/companion-drag-frames.sql "$RUN_DIR/comparison.pftrace"
```
