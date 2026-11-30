# 打卡伙伴一期 · Mi 6 验收顺序与容量

只使用已授权 Mi 6（Android 15/API 35）和隔离包 `com.dayforge.testbed`、`com.dayforge.testbed.test`。本表是执行计划。每次运行以当次冻结源码、APK、设备发现、原始结果和清理记录为准。普通、近发布与跨 PID 分开登记。[项目测试规范](../TESTING.md) · [已有分支结果](2026-11-30-companion-delivery.md)

## 已有结果和四个优先批次

`7705fff3` 的首次构建 `439bc39c76694a9089e8c57bdda3f914` 在 1200 秒截止前未进入设备。第二次 `63deb37694d94dac977a8b7f7983d7d1` 的原始 XML 为 14/14，计数按钮 8 项合计 162.515 秒、旧设置 6 项 34.988 秒，connected 4 分 13 秒。候选增加了三个计数按钮方法。`8c2c4fed` 的 `ef3bd701ab7946d5ac0a7622ace1f6d5` 选择 `CompanionLibraryTest` 10 项、`TimerMetricStopTrustMigrationTest` 5 项，编制本表时只有构建预算和构建日志。它也未包含工作树新增的两个直接升级反例。

从仓库根目录依序运行，预先设好 JDK 17、SDK 和已授权 Mi 6 的 `ANDROID_SERIAL`。普通批次执行整个类。每次冷构建单列 3600 秒，普通方法仍为 150 秒，代码中原有的特批方法沿用原值。以下设备预算含 50% 余量及至少 3 分钟的准备、清理，时间均为估计。若短批报错，保留失败原件，先定位并复验受影响的完整类。

**1. 先验升级回滚和 Stop 的持久身份。** 旧 Room/COUNT、GC、副本和计时完整类有 1429.939 秒的同机样本。两个直接升级和五个 v21 反例、四个旧目标审查、两个新续办方法各预留 30 秒，原服务类中无匹配的两个方法各 60 秒。估计 52 分钟，本批启动前单独设 60 分钟。正在执行的 15 项完成后可更新估算。若修订涉及升级保护，仍须在修订源码上重验两个 v21 类。

```sh
DAYFORGE_BUILD_TIMEOUT_SECONDS=3600 DAYFORGE_TARGETED_TIMEOUT_SECONDS=3600 ./tools/verify android-targeted \
  com.dayforge.data.local.TimerMetricStopDirectUpgradeTest com.dayforge.data.local.TimerMetricStopTrustMigrationTest \
  com.dayforge.data.local.CountCommandMigrationTest com.dayforge.data.local.CountCommandMigrationFailureTest \
  com.dayforge.data.local.CountCommandInitialRootTest com.dayforge.data.local.CountCommandSchemaBridgeTest \
  com.dayforge.data.local.CountTrustMigrationTest com.dayforge.data.repository.CountCommandGcTest \
  com.dayforge.data.repository.NextReplicaV18RecoveryCompatibilityTest com.dayforge.data.repository.LegacyTimerGoalReviewTest \
  com.dayforge.data.repository.TimerCompletionFollowUpTest com.dayforge.domain.service.TimerServicePersistenceTest
```

上列历史方法秒数按命令中出现的顺序为迁移 37.106、失败 28.122、初始化 38.750、桥接 56.484、旧信任迁移 46.193、GC 42.590、副本 682.218、续办 85.528（9/11 有样本）、服务 412.948（12/14）。对应 run 前缀依次为 `3f8a0270`、`af840e0c`、`eba3b1a0`、`6648f32a`、`3d7b8c09`、`ab103901`、`116ddec3`、`7ab436c6`、`bad2eaa0`。其余旧版迁移、锚点、归档及拒绝类由普通完整矩阵覆盖。

**2. 原按钮、目标与指标、设置、四档实屏功能。** 同机在首批已有两个完整旧类 197.503 秒；目标轮次 2 项 8.612 秒、双目标弹窗 2 项 28.764 秒（均 `b9bcc578`）、关联指标 11 项 18.112 秒（`064cd6dc`）。三个新按钮、四个新目标弹窗和九个独立指标方法分别按 40 秒预留，八个展示用例按 20 秒，三个设置用例、新 CHECK 和新目标轮次各按 30 秒。比较类四项估 371.1 秒，取最新同配置家庭旅程两项 185.550 秒（`ae62fb44`）的两倍。预计约 43 分钟，整批 45 分钟。实际发现若使预算超限，先将整个比较类拆出单跑，预计 13 分钟。

```sh
DAYFORGE_BUILD_TIMEOUT_SECONDS=3600 ./tools/verify android-targeted \
  com.dayforge.ui.CountButtonCommandPhysicalTest com.dayforge.ui.screens.settings.SettingsThemeIntegrationTest \
  com.dayforge.ui.companion.CompanionInteractionPhysicalTest com.dayforge.ui.screens.settings.companion.CompanionSettingsTest \
  com.dayforge.domain.service.CompanionCheckFactPhysicalTest com.dayforge.domain.service.HabitGoalEpochIdentityTest \
  com.dayforge.ui.metrics.CompletionPromptEpochTest com.dayforge.ui.metrics.LinkedMetricCoordinatorTest \
  com.dayforge.ui.screens.metricdetail.IndependentMetricConsumerPhysicalTest com.dayforge.ui.CompanionCountComparisonTest
```

**3. 真跨 PID 续办。** 使用通过所涉普通类和迁移矩阵的冻结源码及普通 APK。普通脚本收尾会卸载测试包，先按包名和摘要重装该对 APK，再按[计时指标待办跨进程续办](../PROCESS_RECOVERY_TESTING.md#计时指标待办跨进程续办)原命令运行 `com.dayforge.TimerMetricStopProcessDriver` 的 prepare、recover。宿主预留 7 分钟，每阶段设备上限 150 秒。中间保留安装、Room、偏好和密钥。收齐同一 run、不同 PID、两个 `-1` 和 `PREPARED`/`RECOVERED`，核实原观察值和 outbox 身份后清理。未返回事务上的精确 SIGKILL 属于另有准入的原进程组。

**4. 近发布四档。** 用以下独立入口执行同一完整比较类的四项。首次近发布无同配置类样本，暂借第 2 批同类体量，估 13 分钟设备时间，最终以该 profile 实测更新。保留各档 `observation.json`、PNG、XML、两 APK 摘要及 trace；SQL 取实际窗口帧及期限，查看原图与真实输入。按每笔 100/500/700 ms 分别对照反馈、提交、必要结果，不以四个样本估计 P95。[四档验收定义](../TESTING.md#mi-6-伙伴四档实屏对照)

```sh
DAYFORGE_BUILD_TIMEOUT_SECONDS=3600 python3 -m tools.run_companion_calibration
trace_processor query -f docs/testing/companion-drag-frames.sql "$RUN_DIR/comparison.pftrace"
```

`RUN_DIR` 取上一步实际打印的证据目录。测试内重建、合成反馈、语义或截图均不能证明人工 TalkBack 朗读、写字姿势首次呈现、真人是否误判或隔日愿用。贯穿三种习惯与设置的真实操作、横屏／分屏、大字体／键盘、减少动态、中英文、深色及读屏用原设备分别记录；API 26–28、真实平板、非本机设备和 NAS 项按实际可用范围单列未验或豁免。[完整用户旅程](../designs/2026-11-30-companion-delivery-plan.md#六验收矩阵与完成条件)

## 正式三片的实际容量与专用配置

现有入口为 `DAYFORGE_BUILD_TIMEOUT_SECONDS=3600 ./tools/verify android`。它在同一 run 内以普通覆盖配置顺序执行固定索引 0、1、2，硬限各 10800 秒，最后核对完整发现并集、无重复、三份覆盖输入、JaCoCo 校准和清理，再产生 `complete.json`。`android-shards 1 2` 仅用于失败修复后的未跑片补充并生成 `partial.json`。设定 `DAYFORGE_TARGETED_TIMEOUT_SECONDS` 只影响定向模式。[固定分片合同](../TESTING.md#显式固定分片补充验证) · [实际入口](../../tools/run_android_tests.py)

容量取自主工作树 `android/app/build/reports/dayforge-device/` 的 457 份成功普通 Mi 6/Android 15 `targeted.json`。逐一核对覆盖输入记录、`targeted-results/TEST-MI 6 - 15-_app-.xml` 的 SHA-256、设备属性、完整类发现/执行身份、无失败/错误/跳过。每个完整类取 XML `timestamp` 最近的一次，逐项累加 testcase 秒数；排除 `prior-results`、其它设备和校准。用普通真机发现 `9f3df883f46440d5b74dded06ecee6eb/identities.json` 的既有片号定位，仅计入当前源码能同名匹配的方法。历史分片仅供估时，最终归属从候选 APK 的真实 runner 获取。

| 索引 | 旧片发现 | 已匹配方法 | 最新类样本中已匹配耗时 | 其余旧身份数 | 暂估设备预算 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 0 | 1979 | 1515 | 17380.993 秒 | 464 | 786 分钟 |
| 1 | 1914 | 1456 | 17714.797 秒 | 458 | 790 分钟 |
| 2 | 1995 | 1525 | 17308.117 秒 | 470 | 789 分钟 |

各片已匹配部分在历史配置上就用了约 288–295 分钟。暂估按 `(已匹配耗时 + 其余旧身份数 × 30 秒) × 1.5 + 180 秒`，向上取整。30 秒参照 618 个完整类最近样本合计 4702 项的第 90 百分位 29.542 秒；它是缺样本估值。新计时、诊断、慢迁移或有长等待的类须逐类用更近实测或同类估算替换。10 月三片各约 81、105、115 分钟的 connected 结果仅对应当时约 2946 项，三片分别出现 1、2、3 项失败，未完成单次全量成功。[原始分片失败及复验](../TESTING.md#第三固定分片收尾及指定用例容量2026-10-14)

若另行确认仅对本候选增加整片预算，先从同一冻结 APK 获取整套和三个分片的实际 log-only 发现，按本表逐片重算，加入本分支新增、改名和配置不适用项的单独估值。以旧发现暂估可排每片 14 小时（50400 秒），如新估算超过则先调整安排。当前工具还没有可配置的正式片预算；经确认后须让 Python 宿主和 Gradle `full` 任务采用同一个事先记录的有效值，同时调整适用的外层作业截止。命令结束即恢复默认，保留 APK、分片身份、预算、失败和实际退出。单项 150 秒及既有例外、性能门槛、固定三片、覆盖校准和 testbed 清理沿用原合同。

还有独立的配置问题。旧普通发现把 `RealWidgetRefreshLifecycleTest` 的 b、a、c 分别分到 0、1、2；该类需要 `RealWorkerCalibrationRunner` 安装真实 WorkerFactory，且 a→b→c 同一进程检查上例真实 Host/Room 已关闭。普通 `HiltTestRunner` 没有此安装。即使增加整片时间，仍须显式处理此配置冲突。专用 C25 以 `debug-real`、`coverage-off`、`dayforge.widgetRefresh=real` 完整三项同 PID 单列；普通失败原样保留。离线核算器可审计多配置的身份与结果，不能签发正式 `complete.json`。[专用配置核算](../testing/android-profile-ledger.md) · [真实 Worker 原断言](../../android/app/src/androidTest/java/com/dayforge/widget/RealWidgetRefreshLifecycleTest.kt)
