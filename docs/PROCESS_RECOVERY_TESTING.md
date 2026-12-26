# 真实进程恢复验证：仓库入口

当前入口为 [`tools/run_command_process_gates.py`](../tools/run_command_process_gates.py)，可从仓库根以 Python 模块执行。它与已独审611主机脚本逐字相同：54,031字节，SHA-256 `9b60c3460a839e9c43afa1d897af85c643958ea5d327a926fc7667e86d1eeeb7`。四个既有主机测试仅调整相对导入，包内路径及摘要见[源包清单](testing/process-recovery-tools.json)。本清单不是任何设备或APK的运行准入。

旧513目录、README及模板是历史封存，仍保留原hash；其旧驱动摘要和“515待终态”等状态不应用于当前入口。此处不覆盖历史原件、不复制旧准入作为新通过证据。

## 两种验证分开进行

仓库原 `./tools/verify root` 会通过现有unittest discover发现以下四个完整主机模块，共45个方法；无需修改 `tools/verify` 的CLI。也可从仓库根单独运行完整四模块：

```sh
python3 -B -m unittest \
  tools.tests.test_command_build_admission \
  tools.tests.test_command_process_protocol \
  tools.tests.test_replica_build_admission \
  tools.tests.test_replica_process_protocol
```

这些是合成文件、mock进程及协议拒绝检查，不构建APK、不调用adb、不证明Android恢复通过。它们是现有45方法的搬迁，没有新增retained五场景的真实运行证据。包准备时未执行它们；实际结果另记。

真实进程验证只能在对应普通安全门禁通过、最终Android源/构建输入冻结、实际APK已归档并取得独立准入之后运行。每组完整执行，不单选失败方法，不把有意终止PREPARE记作JUnit成功。

| group | 完整场景数量 | Android入口 | 准入format |
|---|---:|---|---|
| count | 4 | CountCommandProcessDriver | count-command-build-admission/v1 |
| metric | 3 | CountCommandProcessDriver | count-command-build-admission/v1 |
| retained | 5 | CountCommandProcessDriver | count-command-build-admission/v1 |
| replica-final | 2，每例三阶段 | ReplicaCompletionProcessDriver | replica-final-build-admission/v1 |

场景身份直接使用驱动内固定 `GROUPS` 全集合，不能通过CLI替换或删减。retained还要求完整 `RETAINED_ORDINARY_CLASSES` 并集，沿现有最终验证清单合并；本说明不另建立一套重复矩阵。旧组结果是限定历史证据，不自动成为最终APK的准入。

## 从真实结果生成准入

没有自动生成“通过”的入口。执行者从已封存的完整普通结果、实际源清单和实际APK生成新的JSON，再独立核查并固定整份JSON原字节SHA。不得编辑原XML/summary或把失败、跳过、部分方法伪装成成功。

必须具备以下原loader字段，精确结构以脚本 `load_admission` 为准：

- `format` 为上表对应值；`serial` 为新预检确认的授权真机；`packages` 精确为 `com.dayforge.testbed`、`com.dayforge.testbed.test`。
- `host_script_sha256` 是本脚本的实际摘要；`host_groups` 中每个声明组必须列出其固定完整case集合，且含本次所选组。旧count-only准入不能授权retained或replica-final。
- `sources.path/sha256` 指向最终完整冻结JSON；其 `files` 包含全部 `android/app/src`、`android/app/schemas` 及脚本的四个 `ADMISSION_BUILD_INPUTS`，每项精确hash与当前文件一致。不仅比较生产代码或APK摘要。
- `driver_source/driver_source_sha256` 指向上表的实际Kotlin入口，完整相对路径分别是 `android/app/src/androidTest/java/com/dayforge/CountCommandProcessDriver.kt` 和 `android/app/src/androidTest/java/com/dayforge/ReplicaCompletionProcessDriver.kt`。CLI的 `--admitted-driver-sha256` 是该Kotlin源摘要，不是host脚本或APK摘要。
- `ordinary_results` 引用完整成功结果：`path`、原字节 `sha256`、`sources_sha256`。每份结果必须具备真实 `validated_success=true`、exit_code0、failures0、正数cases与expected_test_methods相等、零漂移/新增/validation_errors；每个完整class身份/数量精确、0失败/跳过，结果自身 `manifest` 指向的源清单 `files` 必须与最终冻结完全相等。如果原结果格式不同，独立映射记录必须保留原XML/summary引用与核算依据，不改原结果来满足loader。
- `artifacts` 为这两个包各自全部真实APK/split的相对path及原字节SHA。源→构建→APK的关联由独立构建准入负责；loader的摘要比较不是编译器证明。

所有准入中的源、结果、APK路径必须位于显式 `--source-root` 内并使用相对路径；运行原件可置于已有忽略的构建/报告目录，无需将APK或运行数据库提交进Git。`ordinary_results[].manifest` 相对其结果文件目录。准入文件本身和输出目录由CLI显式指定。

源清单相同是严格条件；若后续修改被冻结的Android源，重新整理实际同源证据，不能只替换JSON中的hash继续使用旧成功。`approved=true`等说明字段不能替代外部固定准入SHA及loader全部检查。

## 运行完整组

以下只是参数形状，不是已填好的准入。先用已核实际值替换占位内容；不要将模板直接执行：

```sh
python3 -B -m tools.run_command_process_gates \
  --adb "/absolute/path/to/adb" \
  --serial "<authorized-physical-serial>" \
  --group retained \
  --source-root "/absolute/path/to/checkout" \
  --admission "/absolute/path/to/new-reviewed-admission.json" \
  --admission-sha256 "<sha256-of-that-json>" \
  --admitted-driver-sha256 "<sha256-of-CountCommandProcessDriver.kt>" \
  --output "/absolute/path/to/new-output-directory" \
  --budget-seconds 2700
```

其它组只在已独立准入的范围内替换group；replica-final同时使用其Kotlin入口摘要和准入format。输出目录必须不存在，永不覆盖旧证据。预算在启动前按[测试规范](TESTING.md)估算；整组2700～10800秒，Android每阶段150秒、host每阶段180秒、预期kill退出30秒均不变，构建预算独立。动态等待只减少主机状态扫描，不改变持续故障监测和截止。

主机脚本不构建、安装、卸载或清数据。执行者仅在整组开始前准备已授权隔离包、检查确切APK、授权真机及无未知存活进程；进入组后直到所有phase结束，不重装、不pm clear、不更换数据库/偏好/Keystore。每个组使用自己的真实checkpoint合同：count/metric/retained包含未返回调用边界；replica-final仅证明其明确资源闭合后的继续，不把两类崩溃边界混称。

脚本只有在实际checkpoint、run/nonce/唯一PID/cmdline/APK及原instrumentation状态都匹配时才发精确SIGKILL；恢复必须使用新PID、原持久文件并完成Android原断言、主机核查和对应实际owner收尾。任何单个marker、signal、终态JSON或host45方法通过都不是整组成功。

## 终态、失败与交付

保存每组plan/result、各phase原输出、checkpoint/terminal原字节、PID/APK绑定及独立核对；仅全部固定case真实完成才记组成功。失败保留 `FAILED_PRESERVED` 和原输出，不自动重跑或借后续成功改判旧失败。host停止自身adb子进程不证明App已退出；执行者核清活动资源后再进行授权testbed收尾，未知结束仍按原恢复合同处理。

最终交付引用同最终源的实际普通完整类与完整进程组结果；Launcher、真实系统任务、家庭场景和NAS/多设备等原范围独立记录。源码包、host测试、Android普通测试、真实进程验证分别报告，不把其中一个替代其它层。后续若脚本变动，重新核逻辑、相应完整host测试、包摘要和最终运行准入，旧封存不覆盖。

## 同账户两台真机

普通单机准入需在两台手机上各自完整执行五项。2026-12-06 批准正计时、倒计时和混合目标指标三项的 JUnit 方法上限为 180 秒，另外两项沿用 150 秒。新候选按两份实际 APK、五项方法注解和各自的本次运行原件配对。计数／指标九阶段与计时五阶段的设备期限仍为每阶段 150 秒。[方法预算](TESTING.md)

双机验收需显式指定两台不同的真实安装。驱动在首尾复核源、安装包与主机输入，并为 A1、B1、B2、B3、A2、B4、A3、B5、A4 九个固定阶段核对设备、PID、前序摘要、业务见证和实际关闭；两个安装共享同一隔离服务器。设备期限制为 150 秒/阶段，主机为 180 秒/阶段，整组上限 4,500 秒，含末尾预留的 120 秒清理。独立端的普通测试通过与九阶段业务结果分别登记。[双机驱动](../tools/run_dual_physical_acceptance.py)

| 准入合同 | 实物与前置条件 |
| --- | --- |
| v1，A/API35、B/API27 | 由本地、独立核准并固定摘要的准入文件显式绑定两个序列号。原 B 必须具有与其自身 API27、完整 Joint5 及实际 APK 对应的完整普通批次和独立设备证据。 |
| v2，A/API35、B/API36 | 两个安装分别提供完整 Q04A，包括实际 UTP 的 serial/API、完整五项发现与结果、XML、覆盖率、两个包的准确角色、后端与清理。驱动比对旧普通源和本次双机源，仅允许受审的双机主机与其测试差异；宿主文件管理器元数据按驱动的显式规则处理。Android 及后端输入逐项核对。 |

运行选择指定版本和硬件组合，拒绝额外设备、缺失原件与交换角色。实际 serial 由本地准入提供。成功后核实两个隔离包都已清除；失败时保留隔离状态和失败证据，记录每个已取得资源的真实关闭结果。USB 回环验收、家庭 NAS 部署和 API27 兼容性分别报告。


### 同账户计时接管

计时与上面的九阶段计数/指标分别运行、分别出具结果。当前家庭双机组合使用 v2 准入，A 为 API35、B 为 API36。两台分别提供本机实际通过的完整 Q04A，按实际序列号、角色、已审定源码、APK 和隔离 TLS CA 固定证据。计时使用独立准入文件，将 `phases` 固定为 `["A-start","B-takeover","A-fenced","B-stop","A-reconcile"]`。九阶段中的 B5 转移主编辑权；计时五阶段均由 A 保有主编辑权。在新的隔离报告目录运行下列命令。

```sh
python3 -B -m tools.run_dual_physical_acceptance --timer \
  --source-root "$PWD" --admission "$TIMER_ADMISSION" --admission-sha256 "$TIMER_ADMISSION_SHA256" \
  --output "$PWD/android/app/build/reports/dayforge-dual/$TIMER_RUN"
```

| 阶段 | 两台原安装与宿主的核对 |
| --- | --- |
| `A-start` | A 登录同一家庭账户并确认本机登记，建立计时习惯和独立指标定义，从正式前台服务启动一分钟正计时；核对原启动请求、持久回执和实际心跳。 |
| `B-takeover` | B 登录同一账户并确认自己的安装，以本机登记身份读取活动与指定会话，以原轮次、代次、修订和命令序号接管；以同一冻结请求重发并核对幂等回执。 |
| `A-fenced` | A 以旧控制代次发送心跳，须收到 409 `CONTROL_LOST`，并核对服务端业务快照和游标。 |
| `B-stop` | B 以新代次发送心跳，向 A 创建的指标追加一笔 12.125 kg，再按实耗时间停止计时。宿主独立保存前四阶段快照，核对三份原命令与回执、两个运行区间和唯一完成事实。 |
| `A-reconcile` | 回到原手机 A。先确认本机仍有原启动回执和未结束计时，尚未收到 B 的指标值。调用正式业务同步，要求一次 Room 提交同时保存 B 的指标与计时终局，并推进原游标。再次同步核对事实、影子和分日；随后关闭 Room，重新打开同一数据库，经新鲜鉴权由正式历史读者核对同一结果。 |

宿主以会话记录的 IANA 时区和两个实际运行区间独立计算逐日毫秒分摊，核对唯一的日期行及总量，覆盖跨日。A 的冷读要逐项对上服务端终局控制代次与序号、原始启动回执与冻结字节、封存时仍无结束时间的 A 原始段，以及当前投影中开放段为零。B 的接管通过授权协议客户端执行，手机端接管界面另行验收。[宿主核对](../tools/dual_timer_evidence.py) · [设备阶段](../android/app/src/androidTest/java/com/dayforge/data/repository/DualTimerProtocol.kt)

原四阶段的 8–15 分钟是旧流程估算。五阶段排期按每段设备 150 秒、宿主 180 秒计算，五段宿主预算合计 15 分钟；另为安装、准入核对和取证留时。整组上限沿用 4,500 秒，含末尾 120 秒清理。[2026-12-25 同一候选实测](designs/2026-12-20-companion-phase-four.md#k60-五项与双机实测)从计划文件到清理结果落盘，九段计数指标约 361 秒，五段计时约 263 秒。两组均含本次安装与清理，不含事前准入复核和等待机主准备的时间。此为单次样本，原预算不变。第五阶段失败时保留前四阶段证据和原失败输出，整组登记为未通过。缺少任一已准入真机时登记双机待验，主机及单机诊断单独记录。

## 计时指标待办跨进程续办

隔离测试包的专用 instrumentation 分两次启动。第一进程用原计时状态机完成同一习惯的两次 Stop，保留一次待填。另一次真实写入指标后，注入交付故障并记录其观察、outbox 身份。第二进程要求 PID 已改变，从同一份受控 Room 文件、DataStore 和 Android Keystore 凭据重建协调器。它核对确切原身份，完成已保存待办，再为未填的那次录入相同数值，并校验两次结果及全部指标 outbox。这个入口检查已提交后的进程重建；未返回 SQLite END 时的强杀仍按前文的专用驱动验证。

沿用同一冻结源码、安装包与已授权隔离测试设备。先运行涉及的完整类和迁移矩阵。每阶段设备上限 150 秒，宿主为两次启动和收尾预留 7 分钟。两次 instrumentation 之间保持安装、数据库、偏好和 Keystore。用 shell 中已明确选择的单台真机序列号运行以下命令。第一阶段预期返回 `timer_metric_result=PREPARED`，第二阶段返回 `timer_metric_result=RECOVERED`，两次返回同一 run、不同 PID 且均为 `INSTRUMENTATION_CODE: -1`。保留两份原始输出。

```sh
timer_run=$(uuidgen | tr '[:upper:]' '[:lower:]')
driver=com.dayforge.testbed.test/com.dayforge.TimerMetricStopProcessDriver
adb -s "$ANDROID_SERIAL" shell am instrument -w -r -e run "$timer_run" -e phase prepare "$driver"
adb -s "$ANDROID_SERIAL" shell am instrument -w -r -e run "$timer_run" -e phase recover "$driver"
```

每个 run 使用独立的合成数据、库名和密钥别名。两阶段都结束并归档输出后，按原隔离测试包流程清理。失败保留现场。此驱动只验本机旧协议路径；typed 的原 Stop 来源、轮次、回滚和真实服务沿用完整 `TimerCompletionFollowUpTest` 与 `TimerServicePersistenceTest`。升级和旧偏好另行验证，普通类中的关库重开单列，不折算为跨 PID 通过。

## 已绑定 v20 COUNT 命令升级至 v21

用原 v20 应用和测试 APK 在隔离真机执行 `post_t1_end_pre_return`。原驱动实际提交计数、事实和 outbox，在调用者收到结果前留下固定检查点，宿主核实 PID 并终止进程。宿主随后用 `adb install -r` 覆盖安装 v21 两个包，保留原数据库、认证偏好与 Android Keystore。覆盖安装可能唤醒接收器，宿主在恢复前先对隔离目标包执行 force-stop 并核实目标 PID 为空，再启动并比对恢复进程。独立二阶段入口只验证这一项跨版恢复。

两组 APK 均使用 `deviceTest`。v20 可采用提交 `fe2e5819` 生成的应用与测试 APK，v21 使用待验候选源码生成的对应两包。准备包时在各自源码的 `android/` 目录运行 `./gradlew assembleDeviceTest assembleDeviceTestAndroidTest`，分别保留产物及对应构建记录。宿主检查两组包名、签名证书、测试包的 Room identity 和实际安装 SHA-256。使用同一已授权真机、一个新的证据目录及与 SDK 匹配的 JDK。

```sh
python3 -m tools.run_bound_count_upgrade \
  --v20 "$OLD_APP" "$OLD_TEST" --v21 "$NEW_APP" "$NEW_TEST" \
  --build-tools "$ANDROID_HOME/build-tools/36.0.0" --output "$NEW_EVIDENCE_DIR"
```

独立宿主总预算 600 秒，含四次安装和已安装包摘要核对。准备和恢复阶段各沿用 150 秒设备上限、180 秒宿主上限，构建单独预留。恢复进程先从实际 v20 文件核实原主根 MAC 与锚点、ACCOUNT_BOUND、原命令引用及 APPLIED/FOLLOW_UP_PENDING，再按 20→21 原迁移打开。空 Stop 表的精确 v20 投影须保留原 schema、rootpage、所有原生行与完整摘要。原场景随后复核原 Intent、Outcome、同一事实及出箱原请求，第二次恢复也须保持一份结果和原待交付命令。宿主将两阶段 PID、原始输出、两组包摘要和结论写入证据目录；通过标记为 `PASSED_BOUND_V20_UPGRADE`。

该宿主结束后保留最后核验的 v21 应用和仪器包。串行验收若约定将干净设备交给下一批，由外层在同一设备验证锁下核对当前实装的两个摘要与这次升级清单，再收尾这两个隔离包。分别保存包名精确匹配结果和进程查询结果。升级业务与最终卸载各有独立凭据。

## 打卡伙伴纪念册的跨进程恢复

P3 使用[独立仪器](../android/app/src/androidTest/java/com/dayforge/CompanionJournalProcessDriver.kt)和[真实业务场景](../android/app/src/androidTest/java/com/dayforge/CompanionJournalProcessFixture.kt)。只在授权真机上使用隔离包和合成账户。新组验证原业务事务已经返回，但应用随后被系统终止的恢复。未测试事务执行到一半时的终止。下方的旧版开关专项保留原有范围和构建条件。

### 取得普通原件

在仓库根使用 JDK 17，设置 `JAVA_HOME`、`ANDROID_HOME` 和明确的 `ANDROID_SERIAL`。先按[真机预算](testing/android.md#启动前)估算九个完整类，再设定总上限。

```sh
./tools/verify root &&
DAYFORGE_TARGETED_TIMEOUT_SECONDS=5400 python3 -B -m tools.companion_journal_admission
```

[准备程序](../tools/companion_journal_admission.py)在项目的真机互斥锁内先记录源码、schema、构建输入、验证工具和设备。使用原普通门禁构建、检查 Lint、发现并运行九个完整类，包含 32 次接纳、重新挑战、原轮复核和佩戴。构建上限 3600 秒，不改变原单项限制。再核对同源、原始结果和双包清理，归档实际 APK。检查实际包名、签名、Room 22 schema、原默认仪器及新仪器的目标包和进程。报告目录位于 `android/app/build/reports/dayforge-device/` 下。

在登记的 K60 上，普通测试要打开纪念册界面。[权限准备](../tools/companion_k60_permission.py)在测试发现和清理之后，预装同一目标 APK，按用户 0 的隔离包查询 HyperOS 操作 10021。若未允许，仅打开该应用的系统详情，由机主在「其他权限」中选择「后台弹出界面 → 始终允许」。准备窗口另限 1800 秒。再次核对实装摘要和授权，随后运行原完整类。该记录只说明正式执行前的状态。后续进程仪器不启动 Activity。

独立复审者应检查设备端与宿主、`sources.json`、实际构建、未剪裁的发现和 XML、覆盖率、归档包以及收尾。确认无误后固定 `journal-admission.json` 原始字节的 SHA-256。不得以自行生成的候选记录替代独立准入。新格式 `p3-journal-restart/v1` 仅供本组使用。旧协议的准入不能转用。源、设备、包或依据变化时停止。

### 连续四个进程

在同一工作树和同一台授权真机，传入上一步的普通报告目录名及独立复核的摘要。保留一次安装，四阶段之间不重装、不清数据、不重新登录。

```sh
python3 -B -m tools.run_companion_journal_restart \
  --ordinary-run "$ORDINARY_RUN_ID" --admission-sha256 "$ADMISSION_SHA256"
```

| 阶段 | 须在中断或结束前确认 |
|---|---|
| `confirm` | 关闭档创建 A，实际记录 8 和 1，确认原轮，未开纪念册 |
| `wear` | 首读原 A，有一条经历且未选戴。选戴并以小猫展示，重开 A 为零，换小熊猫后确认 B，未再开册 |
| `correct` | 小熊猫仍戴原叶签。先撤 A 的多余一笔，两条仍有效。再撤 A 的 8，B 仍支持佩戴。切到关闭档撤 B，等待最后失格导致的自动撤戴 |
| `restore` | 两条更正、未佩戴。补回 B 恢复同一条，重新显示小熊猫时无自动佩戴。主动再戴再取下，核对事实和原队列不变，最后关闭宿主与原库 |

[宿主](../tools/run_companion_journal_restart.py)为每段预留 180 秒，设备业务各限 150 秒，安装和核验等另计 240 秒，整组 960 秒。前三次在业务提交、真实库仍打开时停驻。核实安装包、公有进程名、唯一 PID、运行标识、随机数、收据链和原始仪器状态后，仅以隔离包自己的 UID 向该 PID 发出 SIGKILL。必须证明进程消失且没有离开检查点的标记。三次预期中断不计作 JUnit 通过。

新进程在写入前核对原认证、安装与副本、原始队列和事实、原轮、选择及资格。第四次正常终态必须和私有文件原文一致。输出目录保留各段命令、原始仪器输出、收据、实装摘要和 `journal-result.json`。只有整组成功、末态复验与双包清理都核实后才能确认通过。失败保留原件并核查收尾，不能单选下一阶段继续。主机拒绝用例见[专项回归](../tools/tests/test_companion_journal_restart.py)。此组不涵盖系统桌面启动、首页首帧、真人阅读或跨设备继承。

## P4 的交错、计时恢复和长时试读

范围见[二期 P4 实施与验收](designs/2026-12-20-companion-phase-four.md)。沿用上节的隔离包和独立复核，本节只说明测试入口和准入范围的扩展。先核对授权设备、原包不动、其他验证已结束、时间窗口足够，使用 JDK 17。按同机历史及未测用例估算总预算，不改各方法限时。K60 Ultra 首次 29 类实测约 8414 秒，按历史 1.5 倍加 180 秒估算约 12802 秒，超过单批上限。正式准入固定分两批重新执行，各批 7200 秒，构建各 3600 秒，K60 授权等待各 1800 秒另计。启动前先核实两只隔离包及其进程均已退出。

```sh
./tools/verify root &&
DAYFORGE_TARGETED_TIMEOUT_SECONDS=7200 python3 -B -m tools.companion_journal_admission --p4
# 收到首批成功终态并确认机主已准备好下一次安装后
DAYFORGE_TARGETED_TIMEOUT_SECONDS=7200 python3 -B -m tools.companion_journal_admission --finish-p4 "$FIRST_RUN_ID"
```

首批前固定计划、设备及源码。首批含 P3 九类、32 次连续接纳及计时服务、倒计时旅程等共 27 个完整类，`p4-part.json` 不授权任何专项。第二批重新核首批原件，绑定首批运行和摘要，执行 `CheckCompanionFirstReadPhysicalTest` 和 `CompanionInquiryPhysicalTest` 两个完整类。两次安装的应用包及测试包各自须字节相同，独立核对原始声明、发现、XML、覆盖输入、授权及清理。两批并集必须是 29 类且没有重叠。下文的普通报告 ID 使用第二批目录名。对照[准入程序](../tools/companion_journal_admission.py)复验所有发现身份、原 XML、覆盖率、清理及原始 APK。普通结果缺一项即停止。独立复审者复核同一份 `journal-admission.json` 的 `p4-companion/v2` 内容、首批原件及 SHA-256，确认两个新增仪器只指向隔离进程。旧的九类结果不能用于两个新增分组。

三组分别按以下命令执行，每次只选 `journal`、`continuity`、`reading` 中的一项。每组独立安装和清理，组内各阶段使用同一安装。K60 Ultra 每次出现安装弹窗须由机主确认。需要界面的两个新分组按本次安装复核隔离包的后台弹出界面授权，上限另计 1800 秒，不能沿用普通门禁的授权证据。

```sh
python3 -B -m tools.run_companion_journal_restart \
  --ordinary-run "$ORDINARY_RUN_ID" --admission-sha256 "$ADMISSION_SHA256" --group "$GROUP"
```

**受控恢复**　`journal` 仍是原四阶段计数。下表为 `continuity`。设备 API 29 以上，避免跨业务日，六段分别限 150 秒业务、180 秒宿主，整组 1320 秒含准备。每次先核对同一安装、认证、副本、打卡原件、纪念选择、计时分段和所有待同步凭据，再允许下一步。前五次保持检查点，按上节终止进程。必须取得系统取消终态、传输成功、原进程消失、检查点仍完整四项证据。孤立的断联或错误不能算预期中断。

| 进程 | 开始与结束时核对的内容 |
|---|---|
| `check` | 关闭伙伴时真实打卡并确认挑战，暂不展开纪念册 |
| `running` | 首读只有原打卡纪念，小猫选戴叶签。真实启动计时，核对原会话 |
| `paused` | 从同一运行记录恢复服务，验证可继续询问。暂停后保留累计量 |
| `settled` | 先证暂停期间累计量不变。继续到至少一分钟，原服务停止并分配时长。在同一焦点弹窗核实进度和两项操作，结束界面，保留待确认状态 |
| `confirmed` | 原计时已结算，纪念册仍只有打卡。切换小熊猫，显式确认本轮，暂不读新增纪念 |
| `restored` | 再次打开，核实两条经历及原叶签、完整四条命令、原时长和队列，正常关闭 |

先停服保留原活动记录，下一进程使用服务的原恢复入口。计时问答核验来自同一数据库发布的显示模型。存活服务的系统重启、系统自主回收、桌面首次可见帧、实际用户点问另行验收。禁止用强停、重建 Activity 或更改系统时间替代。

**长时试读**　`reading` 仅一次仪器进程，不发终止信号。API 31 以上、已解锁、系统动效倍率 1×，距本地午夜至少 35 分钟。时限为设备 1980 秒、宿主 2100 秒，安装与核验另计 240 秒。使用专用合成账户、小猫从容性格、原首页和 25 分钟倒计时。按开始、重复、动作中、筛选、目标页、中段、暂停、继续、临近结束九次读数核对触摸、会话与答复。核对一次计数的业务记录和同步义务、至少两秒后台往返、四条计时命令、两段实际专注时间、暂停与自动停止。宿主实耗须覆盖 1500 秒加暂停时间。插记计数以原业务事务结束为界，触摸到提交限 15 秒，提交后 12 秒内原卡须显示已保存、剩余 2 且原计时可操作。自动停止从真实到期时刻到原事务结束限 15 秒，从原事务结束到完成卡限 12 秒。读取和重绘不重置时限。

[宿主](../tools/run_companion_journal_restart.py)记录每组原始输出、实装路径与摘要、PID、私有收据和 `<组名>-result.json`。长时组另存取样进度、实耗与 12 张角色区域原帧。核对静姿、动作及应答后的归位，若错过动作窗口则打断证据不足。此处为输入注入与语义操作，真人无提示阅读必须在任何入口示范前单独安排。设备中断、来源变化或校验失败均保留失败原件。安装归属不明时停止自动清理并单列复核。见[证据校验](../tools/companion_continuity_evidence.py)及[反例](../tools/tests/test_companion_continuity_evidence.py)。

### 2026-12-22 同源复验

K60 Ultra 的 [P4 原候选](designs/2026-12-20-companion-phase-four.md#2026-12-22-复验结论)已完成 307＋66 项和三组正式取证。长时组首次注入筛选按钮时，系统侧边栏占用了触点。执行前由机主检查侧边栏或悬浮窗是否遮挡原操作区，遇到系统拒绝保留失败和清理记录。机主移开遮挡后，按同一准入、原坐标算法和全部时限从该组起点重做。不要将手势转发至系统窗口、重试本次触摸或拼接两次结果。变更测试包或源码后须按新候选重新准入。

### 气泡 B2 的取证范围

2026-12-23 [B2 第二批](designs/2026-12-22-companion-bubble.md#第二批实施记录)增加了一条原窗双笔旅程。当前声明对应正式首批 27 类 308 项、第二批 2 类 66 项，单进程试演前置为 20 类 224 项。后续按实际源码重新发现并估算。另验的 20 类 146 项含受控同窗取样，不能用来补足正式清单。实际双笔在准入后受控暂缓第一笔，耗时分别记录原始触摸至提交和放行至提交。长读仍只插入一次计数。三种取证独立保留。

2026-12-24 [B2 第三批](designs/2026-12-22-companion-bubble.md#第三批实施记录)新增 2 个普通完整类、14 项布局和试搭用例。相邻普通类现为 22 类 160 项，仍与 20 类 224 项试读前置分开。正式清单仍为 308＋66。首批报告 `8149bc4a751f408ca7e96c917b3d4e77` 只用于同源 `--finish-p4`。K60 的[两批正式准入](designs/2026-12-22-companion-bubble.md#k60-ultra-正式准入)已核准，三组使用第二批报告 `199e48eafbde4426899c7dd5c11eec5a` 及其正式准入摘要。安装取消未进入仪器阶段时保留失败并核对清理，再从该组起点重新安装。Mi 6 独立长读在设计的后台往返前发现多次 Activity 暂停，未取得完整试演证据。请在各轮开始前为设备留出连续独占时间，跨会话确认没有其他设备任务。中断不拼接，不改业务时限。

2026-12-25，B2 第三批的[K60 三组正式专项](designs/2026-12-22-companion-bubble.md#k60-ultra-三组正式专项)已按上述第二批报告分别执行并独立复核。前次安装取消没有进入仪器阶段。此次从计数第一阶段起重新安装，8 次受控中断都有收据链及进程退出证明，正式长读在独立进程中正常结束。三组清理均已核实。

### 单进程试演

2026-12-25 [Mi 6 独立长读复验](designs/2026-12-22-companion-bubble.md#mi-6-独立长读复验)通过。机主另行预留手机后，重新核对同机受测输入、前置报告和两份安装包，按原准入重新安装，用新运行标识和进程从头执行。前次超时原件独立留存，两次取证无拼接。

在能独立完成交互验证的另一台授权手机上，可先进行单独的长时试演。它只覆盖 25 分钟旅程，独立于三组正式结论。先重新冻结该手机、源码、双 APK 和本次新增的 20 个完整类。按 Mi 6 历史约 4000 秒，保留 7200 秒组合上限。核验所有发现方法、原报告、安装及清理，再独立复核 `p4-reading-only/v1`，只可执行 `rehearsal`，输出 `rehearsal-result.json`。准备安装后先停止可能存在的安装替换进程。试演使用原 `ReadingHost`，运行中只有一个进程和一个正常终态，没有信号中断。独立试演执行与正式试读相同的时长、触摸、图像、业务和清理断言。

```sh
./tools/verify root &&
DAYFORGE_TARGETED_TIMEOUT_SECONDS=7200 python3 -B -m tools.companion_journal_admission --reading-only
# 独立复核同一台手机的本次报告并固定摘要后
python3 -B -m tools.run_companion_journal_restart \
  --ordinary-run "$ORDINARY_RUN_ID" --admission-sha256 "$ADMISSION_SHA256" --group rehearsal
```

该试演与 `journal`、`continuity`、`reading` 的准入不可互换。正式 P4 仍需同机全部 29 类和三组专项，包含 32 次接纳及全部恢复断言。

## P4 连续计数

同一访问内，仅在打卡 A 已有本机事实、原业务调用返回后等待最终发布，不占用数据库写锁。习惯 B 为大目标正计数。用户在 B 的第 1、10、20、30、40 笔后向角色询问 A。分别验证全部成功及最后一次计数已落库、在原调用返回前丢失回执。后一组在隔离的小组件调度替身中核实原调用位置和原生提交后，仅注入一次故障，不改数据库、正式调度或回执类型。预期原命令为 `APPLIED/FOLLOW_UP_PENDING`，界面保留具名核对入口。不把它记成数据库提交状态未知或小组件真机验收。

按[Android 定向规则](testing/android.md#按完整类验证)使用授权实体机，指定单机 `ANDROID_SERIAL`、JDK 17 和 Android SDK。先用完整类跑相同的两笔对照。首页原卡旅程、问询、同卡互斥、页头回执及首页和目标页模型共六类。Mi 6 旧 48 项原卡旅程约 1931 秒，其他四个有基线的类合计约 133 秒，同卡互斥和新增用例另留余量。构建 3600 秒、定向 7200 秒、普通方法 150 秒。确认设备没有其他任务，避开业务午夜并为每组保留连续时间。

```sh
export DAYFORGE_BUILD_TIMEOUT_SECONDS=3600 DAYFORGE_TARGETED_TIMEOUT_SECONDS=7200
python3 -B -m tools.companion_journal_admission --pressure-only
```

独立复核同一设备、受测输入、方法清单、真实发现、XML、覆盖、清理和双包签名，再固定该报告的 `journal-admission.json` 摘要。以下两组分别启动、安装和清理。每组只有一个驱动进程和一个正常终态，不能中断进程。该准入与其他三组及单独试读互不授权。

```sh
python3 -B -m tools.run_companion_journal_restart --ordinary-run "$ORDINARY_RUN" --admission-sha256 "$PIN" --group pressure-add
python3 -B -m tools.run_companion_journal_restart --ordinary-run "$ORDINARY_RUN" --admission-sha256 "$PIN" --group pressure-unknown
```

每组设备内上限 1500 秒，A 的最终发布最多等待 1400 秒。宿主执行 1560 秒，安装与核验另留 240 秒，K60 权限准备独立计时。即使权限等待取消或超时也保留原失败。结束后单独给安装归属复核最多 60 秒，安装身份或路径不明时禁止卸载。运行中只对测试窗口临时保持亮屏，离开即恢复。

逐笔核对原命令、输入顺序、事实、请求原件、待同步项和真实提交。关闭最终答复后采样原角色区和气泡，记录各次采样相对起点时间与静姿内部像素差。采样只说明观测时点，不替代逐帧或真人验收。每一轮有独立原件，异常退出、缺证和换包均不能报通过。

2026-12-25，[Mi 6 两组长程原件](designs/2026-12-20-companion-phase-four.md#2026-12-25-两组连续-40-笔)由六个完整类、122 项修订后前置取得独立准入。后续纪念册、窄窗和试搭调整了源码。六类当前预排 124 项，不能复用旧凭据。

## 打卡伙伴关闭后的冷重启

从含本节宿主与[专用仪器补丁](testing/companion-switch-restart.patch)的交付修订创建干净的独立工作树。在该树根目录准备仪器，使用项目的 JDK 17 和 Android SDK。

```sh
git apply --check docs/testing/companion-switch-restart.patch
git apply --index docs/testing/companion-switch-restart.patch
git commit -m "Prepare isolated companion switch restart instrumentation"
PROBE_COMMIT=$(git rev-parse HEAD)
```

以已经在普通真机定向中执行过的应用 APK 为目标，三个阶段共用一次安装。宿主从专用修订构建测试 APK，核对两包签名、应用摘要、仪器声明和实装版本。执行前指定已授权 Mi 6 的 `ANDROID_SERIAL`，机上两个隔离包应已由上一批完成清理。

```sh
python3 -m tools.run_companion_switch_restart \
    --application-commit "$APP_COMMIT" --target-apk "$ORDINARY_APP_APK" \
    --target-sha256 "$ORDINARY_APP_SHA256" --ordinary-run "$ORDINARY_RUN" \
    --commit "$PROBE_COMMIT"
```

`ORDINARY_RUN` 是与应用摘要匹配、含原 XML 的普通定向报告目录。`APP_COMMIT` 和 `PROBE_COMMIT` 使用完整提交号。专用仪器的生产源码须与目标应用的生产源码相同。构建上限 3,600 秒，三个设备阶段各最多 150 秒。按三次启动各预留完整 150 秒、安装与进程交接另留 150 秒，整段设备预算为 600 秒。

第一进程在合法旧会话中实际打开和关闭设备开关。第二进程先验证原开关和首页计数，再由一个具备完整绑定、尚无伙伴选择的账户首次关闭伙伴。第三进程核对该账户的关闭记录与首页，并在另一未选用伙伴的账户验证设备旧开关仍能显示熊猫。各阶段必须属于同一个运行标识，进程号各不相同。阶段间保留应用数据、偏好、账户包库和 Keystore。收尾分别核对两只隔离包已卸载及相应进程已经退出。[两条关闭路径的验收要求](reviews/2026-11-30-companion-acceptance-matrix.md#两种关闭操作各自跨进程生效)
