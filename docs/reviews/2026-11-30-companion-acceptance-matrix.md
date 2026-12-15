# 打卡伙伴一期 · Mi 6 验收顺序与容量

只使用已授权 Mi 6（Android 15/API 35）和隔离包 `com.dayforge.testbed`、`com.dayforge.testbed.test`。本表是执行计划。每次运行以当次冻结源码、APK、设备发现、原始结果和清理记录为准。普通、近发布与跨 PID 分开登记。[项目测试规范](../TESTING.md) · [已有分支结果](2026-11-30-companion-delivery.md)

## 12 月 5 日换姿修订的正式预算

Mi 6 在 `c9459a54` 上实际发现 6,083 项，run `b3deec736dcc42f98491b827ea952ab6`。保留原 6,081 项，新增两个换姿反例。每片原生发现中各有一个专用 Worker 方法，三项仍在同一独立进程执行。下表为扣除这三项后的普通分配。

| 普通片 | 方法 | 含余量估时 | 本轮上限 | 余量 |
|---|---:|---:|---:|---:|
| 0 | 2,053 | 50,383 秒 | 51,300 秒 | 917 秒 |
| 1 | 1,968 | 56,743 秒 | 57,000 秒 | 257 秒 |
| 2 | 2,059 | 46,253 秒 | 47,100 秒 | 847 秒 |

使用上一轮正式逐项时长和已封存的同机完整类记录，保留实际失败耗时下界和未跑到业务断言时的原预约。清理保护的快速返回不降低预算。各片分别乘 1.5，加 180 秒并向上取整。原第 1 片 53,100 秒不足，单独向上取到五分钟整档。构建、真实 Worker、校准和收尾另计 11,700 秒，合计 167,100 秒。普通单项、显式业务期限、清理保护及性能要求不变。以下历史批次按各自当时的预算解释。


## 普通打卡的原回执、刷新与精确撤销

列表和看板都传入点击时所见的原行。首页从同次读取的筛选前数据核对来源，目标页从包含收起子项的树核对。不同账户、本机副本、设备或轮次的同名记录不能接手旧按钮。仅隐藏行不撤销核实资格。测试分别核对原事实、原请求、待同步行和页面上的文字。

| 操作 | 必须观察到的结果 |
|---|---|
| 首页完整档和目标页简洁档各点一次普通打卡，挡住写入后的第一次真实读取 | 原卡已显示本机保存和正在读取，未报具体进度。只让该读取失败，原页出现具名问题。点“刷新进度”后，事实、请求及待同步行逐项不变 |
| 在上述两页各点一次“已完成” | 实际删除执行前显示正在撤销。返回后显示已撤销。原事实消失，待同步行是一增一删，指向同一个事实 |
| 同日有多笔，撤掉旧的一笔后再次请求撤掉同一笔 | 第一次明确撤销，第二次无变化。较新的一笔保留。两次都不产生新邀请或新增庆祝 |
| 原写正常返回后，读取出错、被取消或再次读取 | 守住已知方向。取消照常传播。角色关闭时必要提示仍准确。重读不能再次写入或提前认领里程碑 |
| 数据库真实提交后丢失原返回 | 只允许核实。对照筛选菜单回焦时原来源仍有效和已经失效的两种顺序，最终从具备读取资格的详情核对唯一事实和原请求 |

首批执行五个完整类。原 Mi 6 记录提供既有方法逐项时长，扩展的真实撤销方法与 13 个新增方法各按 150 秒预留。合计基数约 2,158 秒，乘 1.5 再加 180 秒后向上取整为 3,417 秒。构建上限 3,600 秒，整批上限 3,900 秒，单项仍为 150 秒。相邻的投影、页面、交互和导航另批执行。

```sh
DAYFORGE_BUILD_TIMEOUT_SECONDS=3600 DAYFORGE_TARGETED_TIMEOUT_SECONDS=3900 \
  ./tools/verify android-targeted \
  com.dayforge.domain.service.CheckInServiceRefreshTest \
  com.dayforge.domain.service.HabitCompletionCoordinatorTest \
  com.dayforge.domain.service.CompanionCheckFactPhysicalTest \
  com.dayforge.ui.companion.CompanionProgressReadTest \
  com.dayforge.ui.CheckCompanionFirstReadPhysicalTest
```

### 列表还没更新时，第二次点击不能撤销

用[延迟列表专项补丁](../testing/companion-stale-check.patch)在独立的 `e379f78a` 工作树构建仪器。补丁 SHA-256 为 `e8eb0fd4ce2621647392c81d93b4dc66d833203b91985c73c6b6930ff8690e7b`，应用后的 Android 树为 `05566e073003af1b3fe579ba14f53c7289be864a`。四项采用原 150 秒限时，按 1.5 倍和额外 180 秒预留 18 分钟，整批上限 2,700 秒。

```sh
patch_file="$PWD/docs/testing/companion-stale-check.patch"
git -C "$fixture_checkout" apply --check "$patch_file"
git -C "$fixture_checkout" apply --index "$patch_file"
git -C "$fixture_checkout" commit -m "Prepare isolated stale CHECK input tests"
(cd "$fixture_checkout" && DAYFORGE_BUILD_TIMEOUT_SECONDS=3600 ./tools/verify android-targeted com.dayforge.ui.StaleCheckButtonPhysicalTest)
```

在首页和目标页分别验证完整档、关闭档。只延迟列表投影，先等原操作的忙碌状态确实结束。保留原窗口触点、可点击状态、截图、原记录和请求。完整档检查原位置的勾不可点击，重新点这里也没有打开父卡。等提示消失后，对仍可点击的旧“打卡”再点一次。两档都必须保留唯一原记录、请求及待同步行。

再按住旧按钮，等新列表显示已完成，画面提交后才抬手。只有随后一次独立点击“已完成”才允许撤销。原删除请求须指向同一记录。闭环要核对用户实际能操作的控件，不能只靠数据库终值、控件文字或截图之一判定。关闭档这四项只证明操作和存储，系统 Toast 是否显示另行验收。

跨版本对照时，对两个普通应用分别使用同一份专项仪器。原生发现、实跑和清理按下节执行，类名改为 `com.dayforge.ui.StaleCheckButtonPhysicalTest`，不传 `dfFailureToastRun`。从 `companion-stale-check/<方法>/` 取完整目录，含 `journey.json`、原窗口输入、阶段截图和存储证据。旧版也按同一组正确行为断言，触发错误时保留失败。

## 拖动中切号与计时静候

在独立的 `e379f78a` 工作树应用[账户和计时验证补丁](../testing/companion-account-timer.patch)。补丁 SHA-256 为 `3067f501ae11d5950155b02c2ff4733a00da718fc2d3a6138944f12f88502bff`。应用后的 Android 树为 `66d082347ef68b75a0931fd81a11fe62bef56890`。只增加或调整仪器端观测。共两个完整类、四个方法，每项仍限 150 秒。按上限的 1.5 倍加 180 秒预留 18 分钟。构建和整批上限分别为 3,600、2,700 秒。

```sh
patch_file="$PWD/docs/testing/companion-account-timer.patch"
git -C "$fixture_checkout" apply --check "$patch_file"
git -C "$fixture_checkout" apply --index "$patch_file"
git -C "$fixture_checkout" commit -m "Prepare isolated account and timer observations"
(cd "$fixture_checkout" && DAYFORGE_BUILD_TIMEOUT_SECONDS=3600 ./tools/verify android-targeted \
  com.dayforge.ui.CompanionAccountBoundaryPhysicalTest com.dayforge.ui.CompanionQuietTimerTest)
```

账户测试从原应用退出，用合成登录绑定进入另一账户，再回到原账户。保留 `companion-accounts` 下的窗口输入、语义树、图片、已确认搭配及位置。拖动跨越退出时要保留同一根手指，不能在新账户补一次按下。原手势和旧菜单都不能在 B 生效。测试同时核对原图、按压着色、B 的内置图和整屏残留。另两项分别在待核实问题和两个候选都已预览时切号。试搭用隔离选择器交付样包，解析、预览和旧动作检查仍走真实设置页面。

计时测试在原图已有绘制回调上做等价委托。静候期间不截图、不主动请求绘制、不注入播报，记录倒计时变化、原角色局部绘制、语义和交给测试服务的应用事件。先后两个正对照必须观测到绘制与事件。原回调和监听器必须在结束时还原。保留 `companion-window` 下的 `quiet-timer.json` 和各阶段截图，分别核对真实暂停、继续及自动停止。全窗口绘制和真人听读另行判断。

## 保存结果待核实时的页面与系统提示

在习惯首页和目标页分别检查原按钮、具名问题入口与应用发起的系统 Toast。完整或简洁档的原操作已经接纳时，当前来源只发表一份真实状态。已知原事务已经提交但应用未收到结果，用原记录及出箱核实事实，界面只能提示待核实。应用已收到本机回执、后续读取失败时，界面分别保留已保存或已撤销。写入前的明确拒绝、未接纳的忙碌点击和已离开的页面分别验证。

Toast 测量记录目标应用实际创建的文字和 Android 对同一实例的显示回调，给一个确定会显示的正对照。对一笔无需系统提示的操作，在其业务收尾后核对实际请求数。试验记录写明是否见到系统显示回调。人工读屏与使用者对文案的理解仍由真人试用记录。[Android Toast 显示回调](https://developer.android.com/reference/android/widget/Toast.Callback)

### 用同一测试 APK 对照原版和修正版

从交付仓库取得[失败提示专项补丁](../testing/companion-failure-toast.patch)。在独立的 `e379f78a` 工作树应用并构建。补丁 SHA-256 为 `39d714d6d6e7a0fd6ff33a4a4c0b6555194ec03ea277e0819cf12ddc76abf8d5`，应用后的 Android 树应为 `9e2579e1ff773c9e02b66350798d2b133006789c`。历史批次从 `e510faed` 应用同一补丁得到 `c0f352e1184a65ef17da6aed79b15d22f5e965aa`。

```sh
patch_file="$PWD/docs/testing/companion-failure-toast.patch"
git -C "$fixture_checkout" apply --check "$patch_file"
git -C "$fixture_checkout" apply --index "$patch_file"
git -C "$fixture_checkout" commit -m "Prepare isolated companion failure feedback tests"
(cd "$fixture_checkout" && DAYFORGE_BUILD_TIMEOUT_SECONDS=3600 ./tools/verify android-build)
```

分别将同一份签名测试 APK 与 `f81ef793`、待验候选各自实际执行过的普通应用 APK 配对，核对应用来源、签名及实装摘要。普通批次有业务断言失败时，若原生执行、原 XML、实装匹配和清理都可复核，仍可取其实际运行过的应用用于独立对照，并保留该批原失败。旧版冻结应用为 `e81e06b2fb3b420115097beecc77c340fba161166a25db5b92c450943a01ebcc`。测试从每个目标应用按名称读取所需的字符串，保留该版本的资源名和 ID。 泛用错误提示使用该次真实异常的消息填充目标应用的格式参数，完整文字须与实际创建的 Toast 一致。来自原页面失败处理方法而未能识别的请求也须留下证据。 临时遮挡用例在相同的 7 秒内驱动 Compose 测试帧，同时核实原筛选菜单已消失、同一 Activity 的原窗口重新取得焦点。回焦后按原来源能否继续读取分两项核实。

1. 另有一次已获准的读取尚未返回时，从“待处理”点击具名核实。若原详情拒读，必须看到明确的读取错误、重读按钮和返回重开的提示。返回原页，释放并发读取。若仍须重读，只能点页面上的读取重试。确认旧按钮和旧选择失效，再从新卡打开真实详情。
2. 没有并发读取时，保留同一故障与筛选步骤。原数据库关闭并换库后，不再提供旧问题入口。再次调用旧动作不得导航。必须由用户重新点击新卡。

两项都要在有效详情看到相同的习惯和连胜，读到原完成记录，并确认原请求和唯一待同步行没有变化。测试用隔离 Activity 组合真实页面、导航选择和详情模型。它不单独证明正式导航栈重建。上一轮五项测试仍可从[原版补丁](https://github.com/XiaTian-X/DayForge/blob/6556321a2167bcd5d3c44fa8bac276a4108743da/docs/testing/companion-failure-toast.patch)复现。

下列参数用于一次目标版本。宿主持有设备验证锁，在 Mi 6 的原生发现和实跑之间清理并重装同一对隔离包，再次校验两包。换另一个版本时生成新的运行标识。六项均按原 150 秒限时、1.5 倍及 3 分钟余量估算，每个目标预留 26 分钟，整组上限 2,700 秒。

```bash
suite=com.dayforge.ui.CompanionFailureToastPhysicalTest
runner=com.dayforge.testbed.test/com.dayforge.HiltTestRunner
output=/sdcard/Android/media/com.dayforge.testbed/additional_test_output
nonce=$(uuidgen | tr '[:upper:]' '[:lower:]')
args=(-e class "$suite" -e timeout_msec 150000 -e additionalTestOutputDir "$output" -e dfFailureToastRun "$nonce")
adb -s "$ANDROID_SERIAL" shell am instrument -w -r "${args[@]}" -e log true "$runner"
# 宿主在这里清理、重装并校验两只隔离包。
adb -s "$ANDROID_SERIAL" shell am instrument -w -r "${args[@]}" -e log false -e coverage true "$runner"
```

每个目标保留同 PID 的六项原 TestRunner 状态、目标 UID 的逐例日志、覆盖输入及清理记录。卸载前归档 `companion-failure-toast/<方法>/proof.json`。每项先用本应用的正对照观察一次系统显示，然后分别记录业务 Toast 的文字、实例、创建与显示时刻。已创建但在原期限内未收到显示回调的项目保留该状态和原失败。两版均按相同的正确行为验收，原版的失败单列。此专项的原生回执与普通应用来源的 XML 各自对应自己的运行。

## 首页计数被拒绝后核实原命令

给真实首页计数的同步来源行分别注入过大的错误文字、过大的载荷。原入口先提交一份可恢复的命令（T0），再尝试原子写入打卡事实及待同步请求（T1）。测试从原生连接观察该命令的 T0 成功返回，在 T1 前读取整库的带类型镜像。T0 前后须核对新增意图、初始执行状态、原账户及命令根的变化，同时验证业务表未变。

只有原 T1 的更新已经发生、原大小校验确实拒绝、完整事务已经退出，才比较整个主库与 T0 后的快照。重新打开同一数据库文件，从恢复入口续办同一命令。预留的事实 UUID、数量、待同步请求及其原始来源必须一一对应；再读同一命令后，业务行和完整数据库镜像仍须与首次恢复结果相同。小组件的两个对照沿用其原入口，分别核对整次操作前后的完整回滚以及合法重试。

使用完整的 `CountTrustSourceResourceChainTest` 和 `CountTrustSourceResourceFallbackChainTest`。既有小组件两项在同台 Mi 6 用时 35.907、36.039 秒。这次四项使用修订后的共用夹具，开跑前各按完整 150 秒估算，再取 1.5 倍加 3 分钟，给整批预留 18 分钟。普通整批上限 2,700 秒，构建另计。这项定向验证与原 `f81ef793` 全量结果分别登记。

### 冷启动恢复测试超时后，下一项能否安全开库

Mi 6 正式第 0 片有一个计数恢复用例达到原 150 秒期限。该用例收尾时，自己的冷启动数据库 Host 第一次关闭遇忙。数据库清理保护随即挡住后续页面测试。复验使用 `33980995` 对应的测试源码，冻结工作树 `46face11` 与其 Android 树相同。测试仍须证明旧按钮无权结束新决定、原数据与待同步操作一致、自己的 Host 已关闭。实际未成功关闭时保留清理保护。[首片逐项结果](2026-11-30-companion-delivery.md#12-月-3-日的-mi-6-正式第-0-片)

同一进程顺序运行三个完整类。`CountCommandAcceptedDeleteConsumerTest` 3 项验证冷启动与已接受的删除，`CountCommandExplicitEndConsumerTest` 3 项验证显式结束，最后用 `DashboardViewModelTest` 20 项检验随后首页能否再次打开数据库。先以原发现核对 26 个身份，实跑后以设备 PID、原生开始／结束顺序、实际关闭返回和下一项开库为准。业务超时与后续测试能否进入各自分开记录。若本次未再观察到原生关闭遇忙，只能确认通常收尾及后续开库路径。

按同机各方法历史耗时，用原批次的 150.706 秒替换超时方法的旧时长，再给三次收尾各留 30 秒，计算基数为 633.75 秒。按 1.5 倍加 3 分钟预留 19 分钟，构建上限 3,600 秒、普通批次 2,700 秒、单项 150 秒。该批在修订 `33980995` 对应的仪器上取得 25/26。原收尾后的同进程首页 20/20 已通过，另一个用例在准备阶段第一次关闭原 Host 时遇忙。修正这一处后，`0aaeaa67` 在同一 Mi 6 进程上通过 26/26，覆盖冷启动、真实提交时关闭面板以及后续开库。三个冷启动方法逐一核实了原数据库关闭、新数据库打开和最终收尾。[本次原件与剩余验证](2026-11-30-companion-delivery.md#12-月-3-日整合验证)

## 两种关闭操作各自跨进程生效

关闭设备上的计数小熊猫后，旧会话应当记住这个选择。完整绑定的账户也可以在尚未试搭时直接关闭伙伴，即使设备开关仍然开启。已有 Mi 6 运行 `ec422c2559d845c3907416c1e4a3cdba` 实际点过设备开关并从同一 DataStore 读回。运行 `e8856d0852b44d0699430201b984d5b5` 在设置页首点账户关闭，离开后重新进入，核对到首份显式关闭记录。两次均在各自原进程中完成。[关闭与旧版本兼容规则](../designs/2026-11-30-check-in-companion.md#4-从导入到试搭)

| 用户操作 | 换进程后核对的事实 |
|---|---|
| A 已认证，服务器实例和同步代次都为空。在设置中打开本设备的旧开关，再关闭。 | 回到同一旧会话时，原开关为关。首页实际接纳一次计数，原按钮反馈可见，旧熊猫收起。 |
| 让旧设备开关处于开启状态。切到完整绑定、尚无伙伴选择的 B，在设置中首次点“为当前账户关闭”。 | B 重启后仍为首次写入的显式关闭，代次和所选包引用一致。设备开关仍然开启。B 首页接纳计数时无伙伴。 |
| 在同一设备切换到另一个具有完整绑定、尚无选择的账户 C。 | C 首页接纳计数时，原设备开关仍能让旧熊猫出现。 |

全过程保留同一安装的应用私有数据。核对安装包身份、每次启动的真实 PID、原设置动作、当前认证绑定与首页可观察结果。静止的空首页不足以证明一次操作中角色已关闭。此项单独核验旧偏好的冷重启；签名 v20 到 v21 的 Room 数据覆盖升级另有原件。[数据库覆盖升级](../PROCESS_RECOVERY_TESTING.md#已绑定-v20-count-命令升级至-v21)

## 从首页处理两个同时待决定的目标

Mi 6 普通运行 `a69f3dfda41d4f929cc9fa0e7863e09c` 的两个协调器用例已验证 A 先达标和 B 先达标。它们使用真实 CHECK、Room 和生产协调器，核对旧按钮回调失效、两个轮次分别生效、一个指标填写而另一个跳过。两项用时分别为 34.424 秒与 34.721 秒。两份同时待处理的目标也已从实际窗口操作“其他待处理目标”，两种完成顺序均在 Mi 6 通过。归档移出筛选后可从本页找回原邀请并填值，另一项可单独跳过。[两方向原件与结果](2026-11-30-companion-delivery.md#当前可复核的候选)

| 一次完整窗口旅程 | 应观察到的结果 |
|---|---|
| 从首页依次点击两张有各自指标的普通打卡卡片，第二轮交换 A、B 顺序。 | 两笔原事务均已提交，提交顺序、原习惯、事实和待同步请求逐一对应。目标对话框显示先完成者，菜单列出另一个。 |
| 展开“其他待处理目标”，点另一个习惯，选继续。返回先完成的习惯，选结束。 | 被选中的原目标按自己的轮次处理。首页保留继续的卡片，当前筛选移除已结束的卡片；页面仍可按名称找到两份指标邀请。 |
| 打开已结束习惯的邀请并填写指标，再打开另一个习惯的邀请并明确跳过。 | Room 中两笔原打卡及其请求保留。只有选择填写的指标有新观察和对应出箱记录。两项邀请都已处理。 |

两种顺序使用一个完整测试类，各保留原窗口画面、系统触摸和最终业务证据。两项均以原 150 秒用例时限预估，按 1.5 倍加 3 分钟给设备预留 11 分钟。普通定向整批上限 2,700 秒，干净构建上限 3,600 秒。专用仪器与普通三片分别登记。

修订的专项在首页真实窗口读取具名的目标、菜单、邀请与指标字段，在已认证数据库中核对对应的习惯、轮次、完成事实、原指标和请求来源。对 A 的旧决定不能处理 B 的负例，由两个独立的生产协调器用例验证，原正式第 0 片分别通过，用时 75.716、63.065 秒。较早的窗口测试另行注入了两个按实例保存状态的协调器，在两个方向都已看见“其他待处理目标（1）”后误读空值。两份原失败与修订专项分别归档。[早期窗口测试补丁](https://github.com/XiaTian-X/DayForge/blob/7c074e11/docs/testing/companion-two-goal-window.patch)

实际卡片和确认框沿用原系统手指输入。弹出菜单的两个选择各只对一个实名的 Android 无障碍节点执行一次 `ACTION_CLICK`。点击前再次核对前台 Activity、应用 UID、父窗口 token、焦点、可见区域及节点是否唯一。记录系统是否接纳，并由下一实名窗口、真实事务及最后存储结果验证选中对象。之前用虚拟手指触碰弹出菜单的两次尝试，均在正确的菜单项位置收到系统拒绝，未执行业务选择。[前一次触摸方法](https://github.com/XiaTian-X/DayForge/blob/dc1a0cc0/docs/testing/companion-two-goal-window.patch)

从交付工作树取得[修订后的双目标窗口补丁](../testing/companion-two-goal-window.patch)，SHA-256 为 `1571878b8ca990fbcc1fc0bd9cfe34f91a25f26587e4da947a304014aadd1b05`。在独立的 `e379f78a` 工作树应用后，Android 树应为 `8273eed94ae1a3610cb269891e7e3cfbf63a4475`。历史批次从 `0aaeaa67` 应用同一补丁，得到 `906610173257a6b1c2e3faf9b4a380f9fd89084a`。使用项目锁定的 JDK 与 SDK，`ANDROID_SERIAL` 取已授权的 Mi 6。

```sh
patch_file="$PWD/docs/testing/companion-two-goal-window.patch"
cd "$fixture_checkout"
git apply --check "$patch_file"
git apply --index "$patch_file"
git commit -m "Prepare isolated companion two-goal window tests"
DAYFORGE_BUILD_TIMEOUT_SECONDS=3600 DAYFORGE_TARGETED_TIMEOUT_SECONDS=2700 \
  ./tools/verify android-targeted com.dayforge.ui.CompanionTwoGoalWindowTest
```

两项都从原协议取得不同的挑战轮次，每项已有两条历史。用户点击后各从 2/3 到 3/3，以原 SQLite 事务结束顺序识别先后。目标对话框记录系统触摸进入原窗口的回执。弹出菜单是独立的应用子窗口，记录原对话框、菜单命中区域、系统对 DOWN/UP 的注入结果和点选后实际出现的具名决定。分别保留两轮的 `journey.ndjson`、`original-window-input.json`、截图及原始 XML。终态要求四条原历史不变，新增两条打卡和一条指标，五个原出箱请求分别对应两笔打卡、两个目标决定和这条指标。

## 12 月 1 日复核时发现的两条用户路径

18:41 开始的正式全量使用 `dfd3fccf` 和当时冻结的安装包。下列两项来自对一期设计、现有入口及测试内容的逐条复核，修订后的行为需要另留同一 Mi 6 的真实原件。

| 场景 | 当前原件能够证明什么 | 修订后的实机验收 |
|---|---|---|
| 轻点角色，选择页眉或具名习惯 | 当前实测验证了自由拖放、松手吸附卡边、左右移动和重开恢复。轻点后的菜单只有左侧、右侧与取消，不能直接选择页眉或某张可见卡。 | 在首页和目标页用点选完成停靠，核对角色相对真实边界的位置、所选卡的原实例、菜单的具名操作及原业务按钮仍可使用。滚动收起或回收目标卡，再尝试旧动作，核对同名新卡和业务数据。 |
| 编辑 A 的指标时 B 的计时达标 | 已通过的同页交错用例从普通打卡发布 B 的目标。计时服务另有一条在 Stop 已保存且达长期目标时启动独立目标 Activity 的入口。单独验证保留草稿不能证明 A 的原窗口仍可继续输入。 | 经真实计时 Stop 触发 B 的长期目标，同时在 A 的原编辑框输入，核对原窗与输入焦点、草稿值和后续输入。A 办完后通过具名入口处理 B 的原习惯、原会话及轮次，分别核对目标决定和指标资格。沿用各发起来源及伙伴档位的原路由约定。 |

新增旅程从首页原按钮启动 B 的一分钟倒计时，随后在目标页的 A 指标框内输入 12。到期前后保留同一编辑窗的截图，核对实际 Stop 事务、通知、窗口焦点与目标 Activity 的启动次数。A 可继续输入并保存 13。此后用户点 B 的具名入口，确认原账户及轮次的目标，再单独跳过 B 的指标。夹具预先通过正式 START / STOP 写入一段跨午夜的历史会话，两天各分到 1 / 59,999 毫秒。开始时两天均未达标，最后单独核对这笔旧会话与从按钮新建的会话。原方法 150 秒限时仍然有效。

轻点停靠加强三个已有完整类中的断言，预估共 37 项。普通七类产品旅程增加一个方法，预估由 13 项变为 14 项。两组实际身份均以新 APK 的 Mi 6 发现为准。按最新 45 份可核定的近期普通原件预演，新全量的三片分别约需 771、827、805 分钟。启动时仍须从最终两包实读全套及每片发现，逐片核对原批准的 774、832、812 分钟容量。第 0 片的富余不能为另一片加时。

复验估时取同机、相同普通配置的实际 XML。同一 `f8778fe12aad46b7a7a1a781e79224f8` 中，摆放交互 10 项合计 14.524 秒、拖动气泡 2 项 4.900 秒、看板避让 1 项 6.012 秒。最近原窗旅程 run `5946a2ac96354501ace071d36a3de0e0` 中，实际旋转及分屏合计 29.878 秒，两项跨页旅程 197.983 秒。计时服务完整 14 项合计 490.115 秒（`420ba8d701bc4cfe85025ddd91b3de71`），计时后续 12 项 166.545 秒（`bea22ed27996481bb8ef2872411b1995`），提示归属 6 项 358.624 秒（`ec422c2559d845c3907416c1e4a3cdba`）。以上是各类方法执行耗时之和。确定修订后的完整类时，另计新场景的真实倒计时、准备与收尾，依项目规则计算整批余量。

[页眉与卡边交互](../designs/2026-11-30-floating-companion-ux.md) · [两个习惯同时达标](../designs/2026-11-30-companion-delivery-plan.md#两个习惯同时达标)

## 首屏自定义图尚未加载时打卡

在完整档启动应用时，业务卡片可以先于自定义形象出现。已有四档测试使用内置图，近发布完整档从准备好数据的页面打开到观察到两个可用按钮为 2.466 秒。导入形象的既有跨页旅程先等待猫图像素出现，再点业务按钮。美术完整类还验证了阻塞解码时的空白画面，但其 Activity 只有图像。这三笔原件分别保留自己的结论。

冻结的 `6196d1a2` 在两包解析后才向页面发布完整档。此时首页和目标页的打卡仍可接收输入。如果在这段时间为关联指标的普通习惯打卡，原请求会按尚无伙伴捕获指标路由，随后有可能直接打开表单。补测使用已认证的测试账户、完整档、指定修订的猫形象包及内置个性，记录原版及修订版各自第一次业务操作。

| 同一原窗口内要验证的行为 | 所需原件 |
|---|---|
| 图像尚在等待时，首页能使用 | 活动启动前记录单调时钟，临时占用正式解析／解码入口，记录原卡按钮首次观察到已显示、已启用的时刻和其原窗口实际接收的 DOWN / UP。 |
| 打卡照常保存且表单留给用户决定 | 用同一习惯核对真实 SQLite 提交、唯一打卡事实及原请求。图片仍在等待时应有具名“填写”入口。若出现未点开的可编辑表单，保存实际窗口和字段，保留原失败结果。 |
| 资源就绪后能接着操作 | 释放解析／解码入口，在同一账户及首页保留具名入口。实际点“填写”后才可编辑，明确跳过后回到原首页，核对自选形象像素、同一打卡及零指标写入。记录邀请出现时有无安全页眉与角色节点。 |

分别记录启动至观察到按钮、原窗口收下触摸至事务 END 的时长。人为阻塞用于证明可操作性；自然加载时间需由另外的不加锁样本测量。每笔只为该次观测上界。专用仪器和原目标应用分别固定摘要，专项与普通分片各自保留证据。

### 在不同应用版本上复用同一份冷加载仪器

在独立的 `6196d1a233897ca9f92e2f0a329539bd03883271` 工作树里应用[专用测试补丁](../testing/companion-cold-art.patch)。从含本文件的交付仓根目录执行下列命令，`fixture_checkout` 指向该独立工作树。使用 JDK 17 和项目锁定的 Android SDK。补丁只修改三份 Android 测试源，仪器自带修订 2 的猫形象样包。此版在旧应用和两个修订应用中都用共有的停靠与避让接口取得诊断信息。

```sh
patch_file="$PWD/docs/testing/companion-cold-art.patch"
git -C "$fixture_checkout" apply --check "$patch_file"
git -C "$fixture_checkout" apply "$patch_file"
(cd "$fixture_checkout" && DAYFORGE_BUILD_TIMEOUT_SECONDS=3600 ./tools/verify android-build)
```

固定这次产出的 `android/app/build/outputs/apk/androidTest/deviceTest/app-deviceTest-androidTest.apk`。基线和候选各自提供从原始工作树构建的普通覆盖 `deviceTest/app-deviceTest.apk`。每次独立安装都复用同一份仪器。做三版本对照时依次使用基线、旧修订及最终候选各自的目标应用。所有 APK 须使用同一测试证书，目标保留 Room v21 及该夹具使用的形象包接口。夹具要求 API 31 或更高，本次指定 Mi 6、API 35。

验证宿主独占指定设备后，分别安装并核对目标应用和仪器的实装摘要。每个版本生成新的小写 UUID 作为 `nonce`。用同一组参数加 `-e log true` 发现完整类的两个方法，结束发现进程，再执行实际命令。每个方法限时 150 秒，每版整组预留 420 秒。

```sh
adb -s "$ANDROID_SERIAL" shell am instrument -w -r \
  -e class com.dayforge.ui.CompanionColdArtStartupTest \
  -e timeout_msec 150000 \
  -e dfColdArtRun "$nonce" \
  -e additionalTestOutputDir /sdcard/Android/media/com.dayforge.testbed/additional_test_output \
  com.dayforge.testbed.test/com.dayforge.HiltTestRunner
```

卸载前从输出目录的 `companion-cold-art/<nonce>/{blocked,normal}/` 分别保存本次 `journey.json`、原窗输入和截图，保留 instrumentation 逐项结果及实际 PID 的 TestRunner 日志。成功时核对首次触摸及提交、具名邀请、主动点击后取得焦点的正确编辑框，再核对跳过后返回的原首页和自选图像素。分开记录安全页眉、候选空白、实际角色节点和不透明采样像素。失败时保存最后完成的阶段、焦点窗口、画面及已提交笔数。收尾核对两只隔离包和相应进程已清理。该专用类与候选普通固定分片分别计数。

修订后的普通仪器增加三个档位与访问断言，预计全套为 6,049 项，仍以最终 Mi 6 原生发现为准。双包五个完整类先执行，含包库新增用例共预计 26 项。这样能尽早取得专用仪器复测所需的同源应用。随后执行产品主路径 14 项、停靠与包库 39 项，以及首页、目标页和指标分派四个完整类 49 项。后者已有 48 项同机样本合计 467.564 秒，给新的指标用例预留 150 秒，含准备及余量约 19 分钟。

上一轮完整三片暴露了两个同进程夹具边界。提交故障复验使用 `G0DeferredRefreshTest` 和 `G0CommitWindowSafetyTest` 的完整 11 项，最近同机合计 32.743 秒，给强化的并发写入及收尾预留约 6 分钟。计时服务与家庭打卡按完整类同进程先后运行，共预计 16 项，既有样本合计 689.755 秒，含准备和余量约 21 分钟。旧会话接受与回执另跑完整的两项，原 150 秒业务时限保留。各批原 XML 与原生顺序分别核对。

## 已有结果和四个优先批次

`7705fff3` 的首次构建 `439bc39c76694a9089e8c57bdda3f914` 在 1200 秒截止前未进入设备。第二次 `63deb37694d94dac977a8b7f7983d7d1` 的原始 XML 为 14/14，计数按钮 8 项合计 162.515 秒、旧设置 6 项 34.988 秒，connected 4 分 13 秒。候选增加了三个计数按钮方法。`8c2c4fed` 的 `ef3bd701ab7946d5ac0a7622ace1f6d5` 选择 `CompanionLibraryTest` 10 项、`TimerMetricStopTrustMigrationTest` 5 项，首次构建因三项 lint 问题停止。修订快照 `0122420f` 后续在同一 Mi 6 完成 15/15（run `332f245057a24027a4c57f433d38430c`）。这两个快照均未包含新增的 19→21 直接升级反例。

从仓库根目录依序运行，预先设好 JDK 17、SDK 和已授权 Mi 6 的 `ANDROID_SERIAL`。普通批次执行整个类。每次冷构建单列 3600 秒，普通方法仍为 150 秒，代码中原有的特批方法沿用原值。以下设备预算含 50% 余量及至少 3 分钟的准备、清理，时间均为估计。若短批报错，保留失败原件，先定位并复验受影响的完整类。

**1. 先验升级回滚和 Stop 的持久身份。** 旧 Room/COUNT、GC、副本和计时完整类有 1429.939 秒的同机样本。两个直接升级和五个 v21 反例、四个旧目标审查、两个新续办方法各预留 30 秒，原服务类中无匹配的两个方法各 60 秒。估计 52 分钟，本批启动前单独设 60 分钟。后续 15 项快照中，五个 v21 方法实测合计 37.223 秒；以此替换原 150 秒估值约为 49 分钟，已启动批次仍保留原预算。若修订涉及升级保护，仍须在修订源码上重验两个 v21 类。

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

**2. 原按钮、目标与指标、设置、四档实屏功能。** 同机在首批已有两个完整旧类 197.503 秒；目标轮次 2 项 8.612 秒、双目标弹窗 2 项 28.764 秒（均 `b9bcc578`）、关联指标 11 项 18.112 秒（`064cd6dc`）。三个新按钮、四个新目标弹窗和九个独立指标方法分别按 40 秒预留，九个展示用例按 20 秒，三个设置用例、新 CHECK 和新目标轮次各按 30 秒。比较类四项估 371.1 秒，取最新同配置家庭旅程两项 185.550 秒（`ae62fb44`）的两倍。预计约 43 分钟，整批 45 分钟。实际发现若使预算超限，先将整个比较类拆出单跑，预计 13 分钟。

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

### Mi 6 真人试用记录

2026-12-03，用户确认先完成自动化实测，真人试用留待以后。下表保留给参与者实际操作时填写。当前阶段以原卡首反馈、下一项准入、本机提交与已存回执等自动化数据报告时序。用户是否察觉等待、能否听懂真实状态及隔日使用感受均列为待验。

日期＿＿　参与者代号＿＿　测试包版本＿＿　任务 A ＿＿ → B ＿＿。例如“给喝水加一，再给阅读打卡”。简洁档和完整档内置熊猫使用相同任务、事实文字及初始数据。实际保存耗时随各笔记录。

第一轮只观察，让参与者连续做完两项。每个档位填一行。第二轮交换两档的先后顺序，重做任务，再问“你是什么时候觉得哪一笔已经保存了？当时看到或听到了什么？”

| 轮次与档位 | 实际顺序 | 观察者或参与者填写 |
| --- | --- | --- |
| 第一轮 · 简洁 | ＿＿ | 实际点了＿＿。从首次点 A 到 B 被接纳＿＿秒／未确认。停等、重按或点错＿＿。 |
| 第一轮 · 完整 | ＿＿ | 实际点了＿＿。从首次点 A 到 B 被接纳＿＿秒／未确认。停等、重按或点错＿＿。 |
| 第二轮 · 完整 | ＿＿ | 本人原话“＿＿”。可核实的本机结果＿＿。TalkBack 实听“＿＿”／未启用／未听清。 |
| 第二轮 · 简洁 | ＿＿ | 本人原话“＿＿”。可核实的本机结果＿＿。TalkBack 实听“＿＿”／未启用／未听清。 |

第二轮如有迟到的指标邀请，记录参与者认出的习惯＿＿、自行找到的入口＿＿、用时＿＿。父项收起后如遇失败，记录是真实操作失败、合成试演，还是未遇到，参与者找到了＿＿，随后点了＿＿。次日由本人选择保留＿＿档／关闭／未决定，原因＿＿。无人参与时留空，未回访记“未回访”。

## 已取得样本后的修复复验

第一次升级与计时批实际执行 78 项，方法合计 1581.226 秒。修复后在 `f84f3577` 保留原 12 类，并增加完整 `CountDisplayHandoffTest`。其 5 个旧方法最近同机用时 24.694 秒（`df8c29a3`），为新签名交接、延长的原计时旅程及旧账户表单预留 105 秒。按 50% 余量加 3 分钟约 46 分钟，启动前仍给定 60 分钟设备上限；实际从同一 APK 发现 84 项。该对 APK 已通过上文特殊的已绑定 v20→v21 覆盖升级。

第一次 UI 批在 `8ed51af8` 执行 79 项，XML 用时 1227.666 秒，结果见[交付记录](2026-11-30-companion-delivery.md)。修复后的 UI 批保留原先 10 类，并包含 `CompanionArtTest`、`CompanionLibraryTest`。另需验证以下完整类，按实际候选 APK 的方法身份登记结果。

| 完整类 | 增补的验收与估时依据 |
|---|---|
| `com.dayforge.ui.CompanionNavigationJourneyTest` | 一个真实 Activity 从试搭到首页计时、倒计数、目标子项及指标录入，经前后台和跨页后停止原计时。单方法首次按 145 秒预算，沿用 150 秒上限。 |
| `com.dayforge.ui.companion.CompanionLargeTextWindowTest`、`com.dayforge.ui.components.HabitCardProgressTest` | 局部 2 倍字号、中英文与明暗，实际触点及原卡事实。前者 3 项首次各按 30 秒；后者 13 项的同机样本合计 25.014 秒（`1ad9d64c`）。 |
| `com.dayforge.ui.metrics.LegacyTimerHintUpgradeTest`、`com.dayforge.data.repository.HabitPreferenceRepositoryTest` | 以真实 v20 文件与旧 DataStore 格式验证按名核对、明确清除、另一账户及两笔新 Stop。升级测试 3 项首次每项保守按 150 秒预算，另核对原偏好凭据。与真实旧 APK 产生的 COUNT 及跨 PID 计时各自登记。 |

新增的伙伴设置按钮全流程首次预留 60 秒。原 UI 批加字号与贯穿两项约需 `(1228+145+90+25+60)×1.5+180` 秒，即约 42 分钟，启动前设定 55 分钟设备上限。旧提醒和原偏好归入单独升级批，防止近发布和真实文件迁移彼此占用预算。四档实屏使用同一候选的生产安全区及底部导航，完成普通配置后再测近发布。

## 剩余受影响矩阵

### 原卡消失、进度刷新与原窗触摸

从 `9c6176f2` 起，Mi 6 的真实点按与拖动逐样本核对原窗口、指针、时刻与屏幕坐标。`21ea36ee` 接入同页显式刷新。用 `cacb47f5` 统一验证以下完整类，冷构建单列 3600 秒，普通定向整批 2700 秒，既有单项上限不变。

| 批次 | 真实验收及预算 |
|---|---|
| 原窗贯穿 | `CompanionNavigationJourneyTest` 与 `JourneyPointerTest`。3 项。贯穿含真实一分钟计时，与其他页面操作重叠，按其完整 150 秒和两个指针边界用例共 10 秒估算，另加余量共 7 分钟。核实源窗口触摸、原事务、最终卡片与截图。 |
| 普通四档和两页回执 | `CompanionCountComparisonTest`、`CountButtonCommandPhysicalTest`、`CompanionInteractionPhysicalTest`、`CompanionProgressReadTest`、`DataReadMonitorTest`、`DashboardBatchReadTest`、`DashboardViewModelTest`、`NestedViewModelTest`。按当前源码约 86 项，以 runner 发现为准。四档、原计数按钮和交互同机的最近完整类分别约 177、210、24 秒，首页批读 183 秒、两个 ViewModel 合计 85 秒。为新增的 5 个业务按钮场景预留 200 秒，新增交互、进度和批读场景再留 90 秒。设备预计 28 分钟。分别验证真实自动筛除后的具名回执、隐藏/折叠的来源重新读取、过期结果与无关成功、原行及 outbox 去重。 |
| 近发布四档 | 待普通四档完成，同一候选使用 `run_companion_calibration` 执行独立四项。最近同机 XML 97 秒，按 1.5 倍加 3 分钟取整，另为真实 Worker、轨迹收尾和安装预留至 8 分钟。确认原窗输入、真实提交与画面时序。 |

自动筛选用例专门控制一次 Compose 帧，让生产筛选先收到真实 CHECK 结果，构造原卡来不及展示的竞态。计时和人眼体验分别取自然时序的原窗旅程与真人观察。完整类样本取自 `78d6c2e97e8843508b2455e81340b99a`、`a389925dce4c410a93a1e9d1ffe5f508`、`a9bf9558091f4790a67ecea2388ad43d` 与 `5db2a2f502f745c7b41dc39aa77ca52f`。

### 真实窗口形态与折叠后的业务回滚

`8a64cf5e` 补齐三条可以直接在已授权 Mi 6 上取证的路径。前一批执行 `CompanionRotationWindowTest`、`CollapsedCheckRollbackJourneyTest` 及 `JourneyPointerTest` 三个完整类（4 项）。首次旋转和折叠回滚各按原 150 秒单项上限预留，手势边界另计 10 秒，按规范加余量约 11 分钟。后一批单独执行 `CompanionSplitWindowTest` 完整类（1 项），原单项 150 秒，设备预算约 7 分钟。两批普通定向总限均为 2700 秒，冷构建单列 3600 秒。

- 在隔离 Activity 内请求重新定向，分别记录 Resource Configuration、系统 rotation、真实 decor 及 WindowMetrics、伙伴与控件位置；回到原竖屏后核对原 CHECK 及其唯一待同步请求。
- 同一测试包尝试在当前任务旁启动另一个自有任务。两边必须实际进入多窗口且非画中画，任务不同，屏幕上的窗口矩形真正分隔。若系统没建立分屏，失败记录包含真实窗口与任务证据。该场景不操作系统分屏菜单或用户的其他应用。
- 展开真实目标并点击原子项。原 SQLite 事务中确有子项事实、outbox 和请求，在原父卡真正收起后制造回滚。核对当前页的具名入口、可访问的“查看记录”、原详情，以及事务前后一致的业务数据。

### 存储、恢复与相邻入口

R3、R4 已取得的原 XML 可以缩小修复后的立即复验范围。第一批取五个受影响的 GC 完整类（`CountCommandNodeGcCommitTest`、`CountCommandNodeGcLifecycleTest`、`CountCommandNodeGcSafetyTest`、`CountDualNodeMaintenanceTest`、`CountNodeGcRecoveryTest`），再加 `CountTrustRecoveryCapacityTest` 与普通、直接两条 v21 迁移类，共 8 类 32 项。近期同机 GC 取保守值合计 400.032 秒，后三类 303.196、26.312、11.675 秒，新增容量反例另计 30 秒，按规范共约 23 分钟。第二批跑 `G0InteractionScreenTest`、`G0RecoveredPendingScreenTest`、`G0InteractionContentionScreenTest` 三个直接使用原 Activity 窗口的完整类共 4 项。前两类同机 77.672、5.536 秒，竞争类按原单项 900 秒例外和原 100 毫秒产品门槛，整批预算 28 分钟。其派生场景与独立成本诊断各保留自己的归属。

最终普通 APK 的 runner 实际发现 R5 为 18 类 204 项，R6 为 7 类 27 项。R5 的已匹配部分合计 954.371 秒，17 个缺样本方法按每项 30 秒预留，整批预算 40 分钟；R6 的已匹配部分合计 1251.355 秒，6 个缺样本方法预留 285 秒，预算 42 分钟。均在普通定向 45 分钟默认上限内。

按 `fe2e5819..fc8280fd` 的 88 个 AndroidTest Kotlin 文件核对，66 个文件直接声明 JUnit 用例，其余为夹具、测量工具和仪器驱动。补入已改原生观察器及迁移夹具的完整使用类，以及[一期规划](../designs/2026-11-30-companion-delivery-plan.md#六验收矩阵与完成条件)点名的相邻类。两个优先批次的 22 个类及单列的伙伴包库不再重复编排。余下 94 个不同完整类中，六个普通批次覆盖 88 类、源码可识别的 544 个方法，另有 1 个正式可见旅程和 5 个 GC 专项。方法数用于预算，执行范围依当次安装包真实发现。可在正式整片预算决策前顺序运行。

**旧快照的覆盖差额。** 新候选的包库已有 11 项，`0122420f` 的包库 10 项实测 21.800 秒、v21 信任迁移 5 项 37.223 秒（`332f2450`）。七日里程碑的持久认领、切号及冷重开属于新增包库方法，必须在最终候选重验整个 `com.dayforge.data.companion.CompanionLibraryTest`；若未排入单列包库批，直接用 `./tools/verify android-targeted com.dayforge.data.companion.CompanionLibraryTest`，按原 10 项加新项 30 秒，预计 5 分钟。首次 14 项原件保留，最终计数按钮 11 项、原设备设置 6 项、伙伴设置 3 项、伙伴交互 9 项由优先批 2 验证。首次 15 项也不覆盖已绑定旧 APK 的留数据升级。

| 顺序与主要风险 | 完整类 / 方法 | 有历史身份的方法及合计秒数 | 缺样本预留秒数 | 设备预算 |
| --- | ---: | ---: | ---: | ---: |
| R1 历代迁移、锚点、UTF-16、原生行与 DDL | 27 / 124 | 108 / 528.105 | 480 | 29 分 |
| R2 旧会话的本地义务、ACK、指标复合交付及分区拒绝 | 9 / 39 | 39 / 942.571 | 0 | 27 分 |
| R3 原生 GC、并发维护、可达图、展示及指标目录 | 15 / 76 | 60 / 741.714 | 615 | 37 分 |
| R4 可信内核、恢复预览、G0 已声明表与原生 SQL 拒绝 | 12 / 75 | 61 / 796.598 | 480 | 35 分 |
| R5 副本恢复、CHECK 投影、原计时权限、页面及相邻外观 | 18 / 203 | 187 / 954.371 | 480 | 39 分 |
| R6 双习惯真实点击、IME、录入来源、已存后的重开与交付 | 7 / 27 | 21 / 1251.355 | 285 | 42 分 |

取样仍按下节的 Mi 6 普通 XML 和完整类最新时间戳。预算为 `(历史秒数 + 缺样本预留) × 1.5 + 180 秒` 后向上取整。无同名样本的方法通常预留 30 秒；实屏指标目录与创建来源各按 45 秒，恢复预览旅程、已存指标交付新增方法各按 60 秒。可复核样本包括 R1 的 `a4f22831`、`eec09c40`，R2 的 `7ec90562`、`d3e87195`，R3 的 `cd270903`、`6d4a6405`，R4 的 `f49e6cf2`、`51d9cded`，R5 的 `116ddec3`、`146bb333`，R6 的 `7fbd9f18`、`ae62fb44`。R6 需 Mi 6 已解锁并保持原应用窗口可交互，归档实际点击、数据库和队列终态。

下列 zsh 或 bash 命令的花括号展开为完整类名。每条独立运行，先确定当前源码、设备和 APK，再执行下一条。冷构建上限 3600 秒、普通定向每批 2700 秒。发现新方法或上一批显示耗时明显增加时，按完整类重新分批。

```sh
# R1
DAYFORGE_BUILD_TIMEOUT_SECONDS=3600 ./tools/verify android-targeted \
  com.dayforge.data.local.{CompletionFollowUpMigrationTest,CountCommandAnchorMigrationTest,CountCommandAnchorSchemaFateTest} \
  com.dayforge.data.local.{CountCommandEarlyMigrationSchemaTest,CountCommandUtf16MigrationTest,CountDayMigrationTest} \
  com.dayforge.data.local.{FactTimeMigrationTest,HabitDatabaseBaselineTest,NextAbandonmentMigrationTest} \
  com.dayforge.data.local.{NextAcceptanceMigrationTest,NextChallengeMigrationTest,NextConfigImportMigrationTest} \
  com.dayforge.data.local.{NextRecoveryMigrationTest,NextReplicaFenceMigrationTest,NextRequestMigrationTest} \
  com.dayforge.data.local.{NextRestartMigrationTest,NextStructuralCausalMigrationTest,NextSyncStateMigrationTest} \
  com.dayforge.data.local.{ObjectAppearanceMigrationTest,OneTimePreparationMigrationTest,OneTimeTransmissionMigrationTest} \
  com.dayforge.data.local.{PlanMetadataMigrationTest,ReplicaReferenceSourceBoundaryTest} \
  com.dayforge.data.repository.{CountCommandGenerationWitnessTest,CountCommandParentReplayTest,CountCommandRecoveryIssuerTest} \
  com.dayforge.data.repository.CountCommandStorageCompatibilityTest

# R2
DAYFORGE_BUILD_TIMEOUT_SECONDS=3600 ./tools/verify android-targeted \
  com.dayforge.data.local.{RetainedLocalObligationConsumerTest,RetainedReplicaObligationTest,RetainedSessionAckJourneyTest} \
  com.dayforge.data.local.RetainedSessionCountJourneyTest \
  com.dayforge.data.repository.{CountCommandMetricDeliveryCompositeRejectionTest,CountCommandMetricDeliveryCompositeTest,CountCommandRetainedEnrollmentTest} \
  com.dayforge.data.repository.{CountCommandRetainedPartitionTest,CountCommandRetainedRawBoundaryTest}

# R3
DAYFORGE_BUILD_TIMEOUT_SECONDS=3600 ./tools/verify android-targeted \
  com.dayforge.data.local.CountDualNodeMaintenanceHostTest \
  com.dayforge.data.repository.{CountCommandNodeGcCommitTest,CountCommandNodeGcLifecycleTest,CountCommandNodeGcSafetyTest} \
  com.dayforge.data.repository.{CountDisplayBatchTest,CountDisplayFormalBatchTest,CountDisplayHandoffTest} \
  com.dayforge.data.repository.{CountDualNodeMaintenanceTest,CountNodeGcCommitTest,CountNodeGcLifecycleTest} \
  com.dayforge.data.repository.{CountNodeGcMaintenanceTest,CountNodeGcRecoveryTest,CountNodeGcSafetyTest} \
  com.dayforge.data.repository.{CountNodeGcValueTest,MetricDirectoryPhysicalTest}

# R4
DAYFORGE_BUILD_TIMEOUT_SECONDS=3600 ./tools/verify android-targeted \
  com.dayforge.data.repository.{CountTrustKernelSafetyTest,CountTrustObserverSqlBoundaryTest,CountTrustRecoveryCapacityTest} \
  com.dayforge.data.repository.{CountTrustRecoveryPreviewBoundaryTest,CountTrustRecoveryPreviewJourneyTest,CountTrustRetirementReasonTest} \
  com.dayforge.data.repository.{G0ColdBootstrapTest,G0DomainProofIndexTest,G0DomainSqlBoundaryTest} \
  com.dayforge.data.repository.{G0ProductionWitnessTest,G0RecoveredPendingScreenTest,G0RecurringEvidenceTest}

# R5
DAYFORGE_BUILD_TIMEOUT_SECONDS=3600 ./tools/verify android-targeted \
  com.dayforge.data.appearance.{AccountIconImportTest,IconPackArchiveTest,ThemeCatalogRepositoryTest} \
  com.dayforge.data.repository.{CheckProjectionConsumerTest,LegacyWidgetTimerClaimTest,NextReplicaFateSnapshotTest} \
  com.dayforge.data.repository.{NextReplicaFenceInstallTest,NextReplicaResetSchemaComparisonTest,NextReplicaSchemaValidatorTest} \
  com.dayforge.data.repository.{NextRequestWatermarkCompatibilityTest,ReplicaReferenceSchemaTest} \
  com.dayforge.domain.service.{CheckInServiceRefreshTest,CountActionGateTest,HabitLifecycleCoordinatorTest} \
  com.dayforge.ui.components.PostCheckInDialogTest \
  com.dayforge.ui.navigation.{EntryNavigationTest,ReplicaPresentationGateTest} \
  com.dayforge.ui.theme.DayForgeWindowTest

# R6
DAYFORGE_BUILD_TIMEOUT_SECONDS=3600 ./tools/verify android-targeted \
  com.dayforge.data.repository.{MetricSubmissionPhasePhysicalTest,SavedMetricDeliveryConsumerTest,SavedMetricDeliveryReopenTest} \
  com.dayforge.ui.{CheckHouseholdJourneyTest,CountAutoSyncBacklogTest,CountJourneyImePhysicalTest} \
  com.dayforge.ui.navigation.CreationSourcePhysicalTest
```

**正式可见旅程。** 完整 `com.dayforge.ui.CountFormalVisibleJourneyTest` 两项各 150 秒。普通配置可另行跑该类，主目录无成功普通完整类计时，按两项各 110 秒估 9 分钟。近发布使用同源 `releaseCalibration`、真实 Worker；开启原计时诊断时记录该配置。实际窗口原触点、同请求 ACK 和前台交付的重叠、截图、started/terminal JSON、业务事实及指标出箱分别核实。此前近发布 `9dd7c2a854b44ba8a07690b761f093e5` 为 0/2，同请求竞争条件未成立；不能用普通批或伙伴四档结果冲销。[历史实屏证据](refactor-verification.md#关联指标保存后何时能进行下一次操作)

**原生 GC 容量与成本。** R3 原生安全检查后，按其实际小切片耗时分别运行完整 `com.dayforge.data.repository.CountNodeGcCohortCapacityTest`（17000 行）与 `com.dayforge.data.repository.CountNodeGcValueCapacityTest`（16 MiB 上界）。两者各 1 项、已有单项上限 600 秒，缺同配置通过样本，按每类保守预留 600 秒再加余量约 18 分钟。另按顺序单独执行下列三类，每类只有一个方法。每档通过后用实测重算下一档，核对真实 seed、凭据、终态、成本输出和清理。年度档若需要足额施测，单方法容量已是 60 分钟，应在开跑前记录更大的定向整批上限；举例按 3600 秒加规范余量约 93 分钟，可在该次命令前设 `DAYFORGE_TARGETED_TIMEOUT_SECONDS=5700`，不修改原方法期限。

| 单独的 GC 成本类（包均为 `com.dayforge.data.repository`） | 历史规模 | 原设备方法时限 | 开跑依据 |
| --- | ---: | ---: | --- |
| `CountNodeGcSmallCostTest` | 8 | 1200 秒 | 同机普通 `2efe19e3` 实测 79.764 秒，设备预计 5 分钟 |
| `CountNodeGcMediumCostTest` | 80 | 1800 秒 | 先取得本候选 8 档完整数据；无匹配成功 XML |
| `CountNodeGcAnnualCostTest` | 730 | 3600 秒 | 先取得本候选 80 档完整数据；无匹配成功 XML |

**夹具与验收配置。** R3 的三个 Display 类实际使用修改过的 `CountDisplayNativeSpy`。8/80/730 档 Display 成本使用另一套夹具。G0 修改的表声明在 journal 安装与 SQL 认证处生效，R4 覆盖其原生断言和直接调用这些入口的完整测试；其它 G0 共同依赖方和年度诊断仍在完整发现中分别核算。原生进程夹具进入 `CountCommandProcessDriver`，具备各自正式准入后验证其 count/metric/retained 组。旧 v20 ACCOUNT_BOUND 的专门升级另用 `python3 -m tools.run_bound_count_upgrade`，提供两组实装 APK，宿主总容量 600 秒。相关命令、PID、留数据安装、原主根和命令重放证据均按[跨进程合同](../PROCESS_RECOVERY_TESTING.md#已绑定-v20-count-命令升级至-v21)归档。R1–R6 以及这些专用组均独立于正式三个固定分片。

### 小组件弃计时与随后两次家庭打卡的原件

Mi 6 的专项 run `1289e48cc94544f3ad85a1539588b9d0` 中，逐例 logcat 和 UTP 均记录了 PID 17526 先执行 14 项计时测试，再执行 2 项家庭打卡。弃计时方法的日志记录原 `CountdownDiscardActivity` 获得前台、随后销毁，以及过期请求被拒绝。该方法通过的原断言还核对了原会话、唯一可用的“放弃”按钮、一次系统无障碍点击、活动计时清空及开始／暂停／继续／取消分别对应的四份出箱来源。点击本身没有单独导出事件，重审时可对照原方法与逐例日志。该日志 SHA-256 为 `15c38834f897afdfa4ebd03f4cc06853b844fe19629354d6f959c4448c26d161`。[原计时方法](../../android/app/src/androidTest/java/com/dayforge/domain/service/TimerServicePersistenceTest.kt) · [原窗口点击](../../android/app/src/androidTest/java/com/dayforge/domain/service/CountdownDiscardWindow.kt)

同一进程继续执行两条家庭打卡路径。实际填写的路径留下 2 条打卡事实，5 个请求均收到 ACK，另有 10 份原窗口输入回执。跳过填写的路径也留下 2 条打卡事实，3 个请求均收到 ACK，并记录了下一次输入与原 ACK 事务的重叠。两条路径共归档 19 张截图。原 UTP SHA-256 为 `fcdbbd955a49f12aec44ada585ed407335d553fe7bb20feca2ef001936599e3d`，30 份附加文件的摘要清单为 `c4b8d2e49d2d2f5699d0a42fb7e8b9c293825c7fa6a658550153a170b03ec81b`。真人对角色台词和读屏顺序的判断见本表的[真人试用记录](#mi-6-真人试用记录)。

## 正式三片的实际容量与专用配置

### 防误撤销候选的同机发现与预算

普通树和真实 Worker 树均冻结到 `e379f78a934cb6943f18cf70f0fc014fb8b46c36`。12 月 3 日 Mi 6 的独立发现 `6515054192694ceab2640ff76cc0b248` 共 6,074 项，比 `0aaeaa67` 多 22 项。发现只核对身份。正式入口仍会重新构建、发现并核对实际运行。三项真实 Worker 在专用进程连续执行，普通三片合计 6,071 项。

| 普通片 | 实际发现的普通项 | 本候选同包实测计价 | 其余历史计价 | 含余量估算 | 已批准上限 | 剩余 |
|---|---:|---:|---:|---:|---:|---:|
| 0 | 2,051 | 78 | 1,973 | 50,921 秒 | 855 分钟 | 379 秒 |
| 1 | 1,963 | 66 | 1,897 | 52,512 秒 | 885 分钟 | 588 秒 |
| 2 | 2,057 | 69 | 1,988 | 46,535 秒 | 785 分钟 | 565 秒 |

用同一对普通 APK 的三个完整类批次更新 213 项，保留实质失败的时间下界及没有可靠时长时的预约。每片各自求和乘 1.5 加 180 秒，再向上取整。已批准的片额仍足够。整次会话另留 195 分钟，宿主上限共 45 小时 20 分钟。普通运行器的默认单项参数仍为 150 秒，各方法已有的显式期限、业务断言、清理保护及性能参考线均保持原值。身份清单 SHA-256 为 `1c304888fe4b8ed44a48599e110f530734eba636669283bee651d1a075527f58`，计划为 `9f737c0d2831f7df8b7c67af1e8d51f53fb2002d8576e1bf45056ad22eae6b83`。

### 先前各版的容量依据

**12 月 3 日修订候选的整片预留。** 第 0、1、2 片分别为 855、885、785 分钟。依据是 `dfd3fccf` 和 `f81ef793` 在 Mi 6 上按方法归档的原始 XML、同机已通过的定向样本和既有长用例预约。数据库清理保护处的快速失败和断连后的未报告项都没有给出该方法完整业务的时长。仅凭最近一次正常完成及原预约，预计为 745、848、781 分钟。另有 41 项缺少正常完成时长，实际失败前已花的时间超过旧预约。只修正这 41 项并沿用原余量口径，三片为 842、879、781 分钟。进一步保留各方法最近一次实际执行业务的失败耗时下界后，为 854、885、781 分钟。最终普通/Worker 配置必须重新在 Mi 6 发现、分配并核对身份，届时以实际方法和原时限重算。下表为早期候选建立原预留时使用的样本。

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

### 候选 APK 的实际发现与估时

`b17bde29` 在 Mi 6 通过普通 7 项后，固定其应用与测试 APK 各自的 SHA-256，调用同一个 runner 分别发现整套、片 0、1、2。run `b54c6850d47d420488e4a7e7a1b6454d` 的结果为 866 个完整类、6035 个唯一方法，三片不重叠且并集与整套完全相同。三个 C25 方法在这台设备上仍被拆到不同片。此次只发现测试身份，实际执行数为零。归档中可核对四份原始 runner 输出、已安装的 APK 身份、`identities.json`、清理证明及 `shard-planning.json`。

| 片 | 实际发现 | 有同机样本 | 对应已知耗时 | 合并近期定向样本后的计划预算 |
|---|---:|---:|---:|---:|
| 0 | 2034 | 1597 | 18024.375 秒 | 810 分钟 |
| 1 | 1955 | 1522 | 18250.841 秒 | 880 分钟 |
| 2 | 2046 | 1579 | 18086.687 秒 | 811 分钟 |

三片合计预计预留 41 小时 41 分。高成本长例缺少同条件样本，按保守假设计算的敏感性分析分别为 1816、1771、1890 分钟。每片有样本的部分已超过默认三小时。正式全量的整片预算与 C25 所需运行配置仍须单独决定，上表不会修改门禁或产生全量结果。预算原件 SHA-256 为 `19bfbdee2d9c64ab473c25b8a7a945624c028269111a30efadf3543678f91ea6`。

### 最终候选的正式分片预算

`9eb4b46a` 的普通应用与测试 APK 在 Mi 6 通过 8 项原窗用例后，以同一组 APK 完成整套与三片的再次发现。run `334b900076c7474a929aeb99c1a7a49e` 共发现 6040 个方法、870 个类，分片不重叠，并集与整套一致。此次实际执行 0 项。三片分别含 690、677、708 个类，同一类的方法可分到不同片。身份原件 SHA-256 为 `ccb3d7d917748072b074750455a1f87d363a49e1d8299c7da04179434b23f933`。

| 片 | 发现方法 | 合入近期同机记录后有实测耗时的方法 | 有实测部分耗时 | 建议预留 | 高成本情形 |
|---|---:|---:|---:|---:|---:|
| 0 | 2034 | 1642 | 18949.590 秒 | 773 分钟 | 1779 分钟 |
| 1 | 1959 | 1565 | 20567.520 秒 | 831 分钟 | 1722 分钟 |
| 2 | 2047 | 1617 | 18740.114 秒 | 812 分钟 | 1892 分钟 |

建议合计 40 小时 16 分，高成本情形合计 89 小时 53 分。当前每片上限为 180 分钟。C25 的 b、a、c 分别落在 0、1、2 片，真实 Worker 专用配置要求同一进程内依次执行 a、b、c。正式配置与整片预算仍待决定。本次发现、历史样本与专用配置结果分别保留在独立档案。预算原件 SHA-256 为 `01dcb66736c486c093a21da2b62d026ff768f9b08f117f6746df3335c2a7d762`。

### 拖动中的气泡、阅读时间与计时原控件补验

先跑完整 `CompanionBubbleGestureTest`、`CompanionAccessibleTimeoutTest`、`CompanionInteractionPhysicalTest`、`KanbanCompanionPlacementTest`。后两类近期同机合计 18.146 秒，前两类四个新方法合计预留 120 秒，加半数余量与 3 分钟准备约 7 分钟。拖动用例从屏上已有具名结果开始，核对还按着手指、取消、松手和重新显示几个状态；阅读时间采用测试 Activity 内的 10 秒平台建议，无需修改设备设置。这些结果与真人 TalkBack 朗读分别记录。

原窗业务批包含完整的 `CompanionNavigationJourneyTest`、`CompanionCountComparisonTest`、`CheckHouseholdJourneyTest`、`CollapsedCheckRollbackJourneyTest`、`CompanionRotationWindowTest`、`CompanionSplitWindowTest` 和 `JourneyPointerTest`。既有跨页项 102.213 秒、四档按 178.078 秒、家庭旅程 176.514 秒、折叠回滚 46.580 秒、真实窗口合计 56.374 秒、触点边界 0.029 秒；新增计时用例预留其完整 150 秒，按相同公式约 21 分钟。倒计时用例记录原卡的开始、暂停、继续三个触点，等待同一会话自然到期，并将真实运行时间和保存过程分别记账。普通批上限 2700 秒、冷构建上限 3600 秒、原单项期限均沿用。另行复测完整四档近发布时单独使用设备。

### 拖放修正候选的正式分片预算

Mi 6 对 `d592c04b` 已通过 13 项原窗联合测试的同一对普通 APK 执行整套和三片 log-only 发现。run `56e9a51dda9545c7b9fd1c425873e942` 共 6045 个方法、872 个类，分片方法不重叠且完整覆盖整套，四次发现的实际执行数为零。结合 21 份近期普通定向报告，4829 个方法有匹配的同机耗时，合计 58337.525 秒。

| 片 | 方法 / 类 | 有同机样本的方法 | 该部分实测秒数 | 建议预留 | 高成本情形 |
|---|---:|---:|---:|---:|---:|
| 0 | 2037 / 692 | 1645 | 18987.581 | 774 分钟 | 1780 分钟 |
| 1 | 1960 / 677 | 1566 | 20621.490 | 832 分钟 | 1723 分钟 |
| 2 | 2048 / 709 | 1618 | 18728.454 | 812 分钟 | 1891 分钟 |

建议合计 40 小时 18 分，高成本情形为 89 小时 54 分。三个 C25 方法仍为 b 在第 0 片、a 在第 1 片、c 在第 2 片。正式普通门禁每片上限 180 分钟，C25 专用配置要求 a、b、c 在同一真实 Worker 进程按序执行。正式三片仍待决定机时与配置。身份原件 SHA-256 为 `953d911acee1ce98bd7aaac2aa59948346a7fd86d6c5db7c32e39bd7ea22da69`，预算原件为 `8f7fe47a1bf77437206a483550aad83f5d398a101e3fea2fedab2ab9a5fbc5c8`。

2026-12-01 用户随后批准专项全量，并授权调整整片预算及配置。按表中的 774 / 832 / 812 分钟执行。普通三片须分别实跑原片扣除一个 C25 方法后的所有身份，C25 的三个原方法归入独立全类。两种配置均留当次原件，所有实际失败、跳过、未执行和覆盖校准结果逐项登记。[专项运行合同](../TESTING.md)

### 首片失败后的完整类复验

冻结版本 `d08e6b90` 在 Mi 6 上的普通片 0 执行了全部 2036 项，856 项通过、1180 项失败、0 项跳过。原 run 为 `22ac81d20a794bcf94f043e7dd190350`，片 0 XML 的 SHA-256 为 `a9785c833de5296cb010b47145692dfd013c35bf8e82c1179a08de87b17e5c5a`。按原始首个异常和堆栈归类，1156 项直接被物理库清理保护拦住，11 项命中前例遗留的 `neverPlan` 回调，另外 13 项单列。其中一个 Widget 用例的异常原因也指向同一清理保护。

修复候选 `b2f5064a` 变更了九份 Android 测试源码。以下 16 个完整类、110 项待真机复验。名称均含 `Test` 后缀，除 `BusinessWidgetIsolationTest` 属于 `com.dayforge.widget` 外均属于 `com.dayforge.data.repository`。

| 验证内容 | 完整类及方法数 | 基础估时 | Mi 6 预留 |
| --- | --- | ---: | ---: |
| 计数规划模拟对象在原线程释放，后续四类走真实业务 | `CountAddExecutorTest` 9、`CountAddOwnerFallbackTest` 7、`CountAddResourceBoundaryTest` 12、`CountAddVerifiedPrefixTest` 4、`CountCommandFollowUpCloseTest` 2、`CountCommandMetricResubmissionTest` 3 | 1323.891 秒 | 37 分钟 |
| 新指标采用合法 UUID，旧数据保留；下一类仍能正常建库 | `CountCommandRetainedEnrollmentTest` 6、`CountCommandRetainedLinkedDeliveryTest` 2、`CountCommandRetainedMaintenanceTest` 1、`CountCommandRetainedNativeBoundaryTest` 7、`CountCommandRetainedPartitionTest` 9、`BusinessWidgetIsolationTest` 4 | 715.060 秒 | 21 分钟 |
| 普通打卡详情回执与计数指标的冷启动交付 | `CheckDetailActionTest` 3、`CountCommandFormalMetricDeliverySequenceTest` 9 | 351.577 秒 | 12 分钟 |
| 当前 Room 结构对新协议写入的拦截与原生 SQLite 事务回滚 | `ProtocolNextActivationBarrierTest` 19、`SyncConflictDurabilityTest` 13 | 162.425 秒 | 8 分钟 |

每批单独执行一次 `./tools/verify android-targeted`。沿用 2700 秒整批上限和原方法期限，构建另计。预算取相同 Mi 6 完整类历史 XML 和本次正常进入用例的成功样本，基础估时乘 1.5、加 180 秒后向上取整，合计预留 78 分钟。`LinkedDelivery` 和 `Maintenance` 三项缺少同机成功样本，各预留 150 秒；普通打卡详情三项各按 30 秒估时。建库前即被保护拦住的耗时不参与估算。每批保留源码版本、APK 摘要、真实发现与执行的身份、原始 XML、TestRunner 事件、PID、覆盖输入和退出结果。

- 第一批的两个 mock 来源类须在四个受影响类之前运行。核对相同 instrumentation PID 下的真实开始/结束顺序，并核对原生提交边界、唯一业务行与 outbox、重试及指标交付的原有断言。
- 第二批须在同一 PID 先完成 `LinkedDelivery`，再观察 `Maintenance` 和 Widget 用例进入业务并达到各自的预期结果。核对实际命中 FINAL_H2 注入、回滚后重新打开数据库，以及 Widget 故障的原异常身份与转发。保留测试进程自带的清理保护。
- 第三批核对正式 CHECK 保存和撤销回执；冷状态下首次发布保持持久数据原样，真实历史读取建根后再核对 T2 取消与后续交付。
- 第四批核对五个孤儿数据场景与原测试列出的 12 个写入口。冲突插入、outbox 插入、解决状态更新、死信删除均须触发原生 SQLite 故障，验证事务回滚，持久 DDL 及重新打开数据库后的重试结果。

日历首读的 4 个原失败、计数已接受后删除来源的 2 个超时，以及正式撤销的 1 个超时仍单列。三个超时在已证实的跨例 mock 残留之后发生。先用干净候选进程各执行一个完整类，同机分别预留 39 分钟运行 `CountCommandAcceptedDeleteSourceTest`（18 项），16 分钟运行 `CountCommandFormalUndoEndTest`（4 项），保留原 150 秒限时。如在同一阶段再次超时，再以对应旧版本按同一条件对照。

在首片前 413 项中截取同一进程确实开始并正常结束、两次计时均大于零的成功样本，共有 330 项能精确匹配 Mi 6 的同配置历史方法。限历史至少 5 秒时，持久计数相关的 16 个方法中，本轮对历史耗时之比的中位数为 1.05，其余非计数类 45 个方法为 1.02。持久计数中历史超过一分钟的仅有一项，本轮从 63.296 秒增至 95.522 秒。历史包含多个版本，执行先后及设备负载不同；排查先从实际超时的阶段入手。配对记录随原 run 归档为 `supplemental-triage/shard-0-precontamination-paired-timings-v1.json`，SHA-256 为 `408f1e8e7e31039e19b3630b47dbce6b77bcfd68286a9b0efe3a08685d409dca`。上述定向批各自留独立结果，专项全量仍按其冻结版本和原始运行单独验收。

### 旧会话显式重试后的恢复入口

普通片 1 的第 290 项 `LegacySessionGenerationEntrypointTest.actualActivityShowsPreparationFailureAndExplicitRetryWithoutSubmittingBusiness` 超时。同一 PID 28855 的原始 TestRunner 栈定位到冻结源码第 382 行。测试已点击重试、等到会话准备完成、核对只提交了一次有效代次，并确认准备页已消失。随后在 45 秒内没有观察到恰好一个“未完成的本地操作”入口。原件缺少当时的界面节点数和所在页面，恢复入口之后的业务空库断言也尚未执行。日志摘要为 `0229fff9e25fbeb32b484c2147fc1dc710ba298c7f7faeed4dc570b763e373fd`。

在相同的普通应用及测试 APK 上，已认证账户的另一条主界面旅程能显示这个入口。run `72670b8720db49f6a2118b6e7c407f29` 中真实 `MainActivity` 的 `home_stopped.png` 在首页顶部清楚显示“未完成的本地操作”，截图摘要为 `718776687b2d86003232ea98575cb277c93e53d05772bb6dc658c1fc42baa299`。旧会话经历准备失败后再显式重试的入口可达性仍需单独复验。

同一台 Mi 6 曾在三个普通定向批次完成这个方法，分别用时 9.467、9.235、9.186 秒。原测试与入口面板的源码在本期实施前后相同，主导航的组合布局有变。重新执行整个 12 项类时，保留原 45 秒等待与 150 秒单项期限。如再次超时，收集最后一次节点数、会话与副本的显示状态、显示许可、主题状态及两种上下文的入口文字是否一致，并仅统计预先选定的页面标签命中数。根据实测可区分等待准备、停留于其它界面及同名入口数异常。原完整类历史已匹配 10 项共 94.497 秒；另两项各按 90 秒预留，预计 10 分钟，构建另计。该组单独计入片 1 跟进。

### 同步出站队列回滚后的重新打开

片 1 的 `SyncV2OutboxTest.failed_outbox_insert_rolls_back_the_business_insert` 在关闭并重新打开数据库时遇到 `COMMAND_PRIMARY_BINDING_CHANGED`。原测试用持久触发器制造 SQLite 错误，计划在重新打开后删除它；主库结构已因此改变。修复候选 `4e9a0bff` 在原生连接上对准同一个习惯 UUID 安装临时触发器，新增和更新两条路径都保留原 SQLite 错误消息。需要验证事务回滚、旧行和队列、真正冷开后触发器消失，以及原 UUID 重试后的唯一对象与预期队列数。

复验整个 `com.dayforge.data.local.SyncV2OutboxTest` 的 16 项。同机普通覆盖历史共 85.814 秒，按 1.5 倍加 180 秒取整，单独预留 6 分钟，构建另计。同时重新核对共用该注入工具的 `SyncConflictDurabilityTest`，其 13 项已列入首片的第四批。两批使用同一组候选 APK，各自保留原回执。

### 普通第 1 片归档后的追加复验

本片 XML 的 8 条遗留 `neverPlan` 调用栈属于 4 个类。除首片矩阵中的两个类外，`CountAddUtf16Test`（1 项）和 `CountCommandFormalLifecycleTest`（3 项）也受到影响。追加一批，在同一 PID 先跑 `CountAddExecutorTest` 9 项和 `CountAddOwnerFallbackTest` 7 项，再跑上述两类。执行共 20 项，其中 16 项是为了重建同一进程中的先后关系。四类同机完整样本合计 822.884 秒，预留 24 分钟，外层上限 2700 秒。实际顺序与逐例 PID 随结果归档。

`ThemeRecoveryViewModelTest` 的损坏主题恢复用例有多个 5 秒等待。原栈只能确定发生了超时。该类用单独的临时主题和偏好文件，不经过本轮已触发保护的物理数据库。同一方法曾在 Mi 6 用时 2.063 秒、2.741 秒通过。本期调整过主题加载的调度及调色板缓存；复验保留原等待，只在超时时记录等待阶段、主题状态与界面忙碌状态。完整 6 项历史合计 11.634 秒，预留 4 分钟，构建另计。

两片合计已有四个 `CountCommandAcceptedDeleteSourceTest` 方法触及 150 秒。更新首片单独估算的 39 分钟计划。18 项以本轮 8 个正常结束样本（717.539 秒）、4 个超时样本的实际占机时间（607.302 秒）及另外 6 个同机历史值（398.669 秒）计，基数 1723.510 秒。按 1.5 倍加 180 秒为 2765.265 秒，超过 2700 秒。为本类在开跑前单独设定 `DAYFORGE_TARGETED_TIMEOUT_SECONDS=3120`，即 52 分钟。另两个完整类分别执行，`CountCommandAcceptedDeleteBoundaryTest` 7 项预留 22 分钟，`CountCommandFormalUndoEndTest` 4 项预留 16 分钟，各用原 2700 秒上限。三个批次均保留原 150 秒单项期限，超时占机值只用于估时。

### 旧会话损坏模式的全新数据库夹具

普通片 2 中，`LegacySessionGenerationHostTest.coldMalformedSqlModeKeepsControlButNeverPreparesBusiness` 在原生故障注入前检查新建库仍为 v20，遇到当前 v21 后失败。该方法要验证损坏的旧会话数据在当前库中的处理。候选 `25a4ba1b` 分别核对已离开建库事务和当前 Room schema、身份，再进入原有的原生拒绝、DDL 恢复、控制入口可达及业务拒绝断言。历史 v20 升级另按其原测试进行。原方法三份同机成功样本分别为 5.784、5.661、9.138 秒；当前完整类 16 项按同机 126.340 秒样本预留 7 分钟，原 2700 秒上限及单项期限沿用。

### 保留中的旧操作和 v2 数据升级

片 2 第 343 项在业务阶段达到 150 秒上限。同一 PID 1735 的第 344 项在准备时命中清理保护，异常链保留了上一项的超时。第 343 项已完成的 7 次存储预算核算累计 94.488 秒，预期的拒绝与后续冷重开待复验。同机较早的 v21 候选 `06c24b60` 完成过本方法，10 次核算合计 1.896 秒。重新执行 `RetainedReplicaObligationTest` 和 `RetainedSessionAckJourneyTest` 两个完整类（1＋2 项），要求同一 PID 按此前后顺序完成。用已核同机完整类样本及截断耗时预留 11 分钟，沿用各阶段的原时限和 45 分钟整批上限。

片 2 第 346 项 `RoomUpgradeCompatibilityTest.committedSchemaAndEveryStoredTableSurviveOpenAndReopen` 在第一次经生产 Provider 取得可写库时遇到 `SQLITE_BUSY`。原始堆栈位于 `SyncSchemaCallback.installSyncObjects`；无法据此识别锁持有者。其后的 v18 版本与身份断言本次尚未执行，当前生产迁移终点已到 v21。复验以独立生成并关闭的 v2 文件为起点，由已取得进程清理许可的物理库规则导入。两次实际打开都核对当前 Room 版本、已提交身份及六个新增 DDL 对象，逐列对照 13 个旧表，并验证 v20、v19、v18 的严格投影及各自的历史 Room 身份。历史 DDL 逐字比较覆盖原用例选定的对象，沿用其对可演进表和内部恢复对象的范围。原 FK、完整性、DAO、回滚、失效通知和关闭后拒绝读写的断言沿用。完整类 4 项中，三个已正常结束的方法合计约 19 秒；增加双次原生验证的方法暂取其完整 150 秒，按原公式预留 8 分钟，构建另计。

### 修复候选的首个 29 项实测

候选 `21c4b90c` 的 run `7bbe35354ce94dd292cb47ccd23fbf6d` 在 Mi 6 通过 8 项、失败 21 项、零跳过，XML 用时 172.998 秒。全部 29 项在 PID 7594，两个关联交付方法均通过。第 9 项维护测试第一次进入实质业务，在真实冷重开后，收集器因 `READER_OR_OWNER_PRESENT` 在准入阶段推迟，报告各扫描、删除计数均为零，测试当即失败。后面 18 项的首条异常为清理保护，另外两项 Widget 用例实际收到该保护异常。原 XML 摘要为 `1a5b5708d58fd669398fd76e381ec959c85b429c68c63a9595b239205b351992`，43 个物理原件存于该 run 的 `post-fix-verification/physical-originals/`。

下一次复验这 29 项时，维护测试仅允许上述精确的零工作报告，按生产调度使用 1 秒间隔再申请真实准入，仍须在原 150 秒及 1024 次内完成。仅删除孤立节点、保留旧根和原行、冷开后原指标仍可解析等终态断言全部执行后才算通过。此次用例结算前的三份同进程结果（关联交付、维护、后案）按各自实测状态分别报告。

**重新构建后的原窗体验。** `21c4b90c` 只改 Android 测试源码，生产源树仍为 `917c01693c71afc0751006dfd4c4c36579eb2938`。干净构建在首次安装前固定的普通应用与测试 APK 摘要分别为 `1355341fb708a631c1af96ac623becb02f75a4799b29999eb17cb640d35dd7de` 和 `f8a3b7383d1523fc6d41baa0b867dcc32477cfdb9332b10f98fefa9cf876b6a2`。与最初实测应用相比，证书、Manifest、资源和 assets 相同，19 份 DEX 中有 11 份解压内容不同。可见 Compose 的稳定性标记有不同的字节码，JaCoCo 类标识也有变化。新包使用自己的覆盖输入和设备结果。比较清单见该次 run 的 `post-fix-verification/app-build-comparison.json`。

在这对实际 APK 上重新执行此前 `72670b8720db49f6a2118b6e7c407f29` 的七个完整类，共 13 项，覆盖首页三种习惯、跨页、普通打卡家庭旅程、子项收起后回滚、旋转、分屏及触点。上次 XML 用时 609.856 秒，本次预留 19 分钟，构建另计。新 run 的原窗截图、旅程 JSON 和逐文件摘要与对应用户操作一起留档。计数四档的近发布计时仍以相应的无覆盖配置单独报告。

**计数模拟对象的同进程复验。** `21c4b90c` 的 run `04300a0a8ed34d8db4e931149fe7abff` 通过 6 个完整类的 37/37 项，零错误、失败或跳过。PID 8239 的 TestRunner 顺序为 `CountAddExecutorTest`（1–9）、`CountAddOwnerFallbackTest`（10–16）、`CountAddResourceBoundaryTest`（17–28）、`CountAddVerifiedPrefixTest`（29–32）、`CountCommandFollowUpCloseTest`（33–34）、`CountCommandMetricResubmissionTest`（35–37）。两个来源类均先于四个后案类，八组前后关系全部成立，后案完成了原本的真实事务及交付断言。XML 用时 1404.640 秒，摘要为 `65c0558b36e8457c27cad130b3ff78ff5c811791ef3d6b3569ade1a88d995b0d`。来自片 1 的另外两个后案完整类在追加的 20 项批次中单独复验。

**新包的产品旅程已实跑。** 同一普通应用和测试 APK 在 run `ce71c17780374396ba5a370c42c31edb` 完成 13/13 项，零失败或跳过。XML 用时 620.072 秒，摘要为 `e481c0f8cc1470d9bef627b6abf6c340e2882f18983b49f935a507ce8259923b`。10 个本次场景目录的 74 个产物均与当次 UTP 拷贝记录和逐文件摘要相符，包括 46 张 PNG。手动停止从原窗按下到 SQLite 提交为 2.224 秒，到首页完成卡首次被测试观察到为 6.729 秒。自然倒计时达到 60 秒活动期限后 3.281 秒提交，记录的活动时间为 60000 毫秒。收起父项后找到失败子项并进入原详情的完整用例通过，用例总耗时 22.470 秒。

同批完整档的两笔计数在触摸后 88.840 / 149.980 毫秒首次被观察到反馈。首次触摸后 336.899 毫秒，第二项操作已获准。两笔本机事务分别在 6.107 / 9.624 秒提交，提交后 71.345 / 111.592 毫秒观察到首个已存反馈。这是普通覆盖构建的单轮原位观察；近发布无覆盖测量和使用者对等待的判断各有自己的证据。

**普通打卡详情与计数指标交付。** run `d61dc66c4cfe45eda3b2402ee84b7e77` 的 2 个完整类、12/12 项在 PID 11942 通过。包括激活回执到达后立即撤销、首次冷发布不改写数据、指标偏好工作取消与后续 T2 提交或回滚。XML 用时 351.962 秒，摘要为 `1a7de2cba68148d6884c64b54ebc62a9339e254885306be3334e4fd6ee70285d`。

**协议拦截与 SQLite 回滚。** 同一对 APK 的 run `eb8bd409cbb64f86888ab826412747de` 通过 32/32 项。PID 12561 完成 `ProtocolNextActivationBarrierTest` 的 19 项与 `SyncConflictDurabilityTest` 的 13 项，保留冷重开、原业务行和出站队列等原断言。XML 用时 226.244 秒，摘要为 `c4292b53ba158e98fed343335d469d7d005475719e15a8b337cb252365e5aab6`。
