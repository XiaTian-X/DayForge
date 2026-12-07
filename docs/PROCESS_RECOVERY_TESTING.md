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

原四阶段的 8–15 分钟是旧流程估算。五阶段排期按每段设备 150 秒、宿主 180 秒计算，五段宿主预算合计 15 分钟；另为安装、准入核对和取证留时。整组上限沿用 4,500 秒，含末尾 120 秒清理。正式五阶段实测后再更新典型耗时。第五阶段失败时保留前四阶段证据和原失败输出，整组登记为未通过。缺少任一已准入真机时登记双机待验，主机及单机诊断单独记录。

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
