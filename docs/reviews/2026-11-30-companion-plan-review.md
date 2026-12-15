# 打卡伙伴一期实施规划独立复审

2026-11-30 · 审阅基线为本地 `main` 和 `origin/main` 共同指向的 `fe2e58192b3fb3b9773ce350c386b4552689bd5d`。设计稿位于较早的隔离验证工作树，本次直接读取所列提交的代码与测试，不用该工作树的 Android 实现代替主线。

**结论：修订后可开始阶段 1 的隔离实现。** 既有首页计数回执、已认证业务导航图、静态图片校验器都能复用。非模态指标邀请、跨进程恢复、本地双包安装及跨窗口展示，各有主线先例没有覆盖的条件。原计划中的“可靠”表述已改成带反例的验收条件。阶段 4 可用真实设置验收，普通版本开放统一伙伴仍须完成阶段 5 对应的功能、账户隔离与恢复验证。[修订后的实施规划](../designs/2026-11-30-companion-delivery-plan.md#五分批交付与依赖)

## 复审方法

业务回执、导航与授权、包库与恢复分三路独立审阅，分别从用户操作逆向追到现有写入、发布、回调与测试断言。汇总后重新核对各结论在主线的适用分支，逐项检查样包，再按“主线加本批文档和样例”检查引用能否随交付保留。以下“反例”是源码可达路径或实施时应注入的故障条件。没有在本轮复现 Android 运行时故障，也没有重跑过往测试。

## 关键发现与关闭条件

### 1. 已保存、已交付和已显示是三个时刻

**影响阶段 1–2。** 计数的按钮模型可以先接纳 `SAVED_ADD`，无必要指标时随后还要确认本地交付，最后才调用旧伙伴回调。后续出错时外层会清伙伴状态。单纯搬移旧回调，可能让用户在计数已保存后看不到确认。普通 CHECK 也不能按“今天已完成”庆祝：同日有两条事实，撤去一条后当天仍可为已完成；并发移除原目标时撤销还可能没有变化。[计数回执与旧回调顺序](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/ui/screens/dashboard/DashboardViewModel.kt#L906) · [普通撤销无变化分支](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/data/repository/HabitRepository.kt#L1092) · [同日两条事实的原用例](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/androidTest/java/com/dayforge/domain/service/CheckInServiceRefreshTest.kt#L165)

**已改入规划。** 计数依附本次访问已接纳的命令结果，不能以位图出现触发交付，也不能从只保留最近结果的映射倒推完整操作历史。普通 CHECK 需要顶层能区分变化种类和原事实的结果，缺证据时只刷新。阶段 1 在按钮发布后阻断后续交付，再切页，验一条事实、原同步义务、原恢复入口与新页不误报；阶段 2 加同日撤一条、并发撤销无效和提交窗口取消。独立指标同样保留原详情结果控件负责交付；用已存在的更晚记录检验“本次已存”不等于“最新值改变”。独立指标原“继续”可以恢复已证实未执行的尝试，故“查看记录”应验证业务与 outbox 零变化。[独立指标显式继续](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/ui/screens/metricdetail/MetricDetailViewModel.kt#L415) · [结果映射的生命周期](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/ui/CountButtonModels.kt#L86) · [指标详情原交付入口](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/ui/screens/metricdetail/MetricDetailScreen.kt#L285)

### 2. 把自动指标窗改成邀请，会引入新的竞争窗口

**影响阶段 2。** 首页和目标页只要看到已发布提示就会直接创建表单。普通打卡／计数的必要目标决定还借用了**可选指标请求**的代次。A 刚达标、B 在 A 发布前取走了新一代指标请求，A 可能已经写入，目标界面却未发布。反过来，A 正在录入计数指标，B 的计时提示迟到，也有路径替换提示并使原输入草稿失效。现有双习惯家庭旅程先处理 A 的目标与指标，再做 B，不能证明这两种交错。[首页表单入口](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/ui/screens/dashboard/DashboardScreen.kt#L590) · [目标页表单入口](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/ui/screens/nested/NestedScreen.kt#L574) · [目标发布所用条件](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/ui/screens/dashboard/DashboardViewModel.kt#L593) · [资格与草稿替换](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/ui/metrics/LinkedMetricCoordinator.kt#L281) · [计时提示入口](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/ui/metrics/LinkedMetricCoordinator.kt#L571)

**已改入规划。** 明确邀请就绪、用户打开编辑、收起角色和显式跳过各自的后果。必要目标决定沿原完成快照单独核验；B 不得替 A 决定“结束／继续”。补 A/B 两种完成顺序及“编辑 A 时 B 计时结束”的定向用例，核对原事实、双方来源和 A 的输入。若原草稿只活在 Compose 内存，不能把跨进程恢复写成已有能力。[目标决定的最终校验](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/domain/service/HabitLifecycleCoordinator.kt#L132) · [表单输入实际寿命](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/ui/components/PostCheckInDialog.kt#L137) · [关闭原提示会清状态](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/ui/metrics/LinkedMetricCoordinator.kt#L816)

### 3. 旧计时与指标清理失败，不能借用另一条链的证明

**影响阶段 2 和 5。** 手动停止发出服务指令就返回习惯 ID。当前首页只把 typed authority 交给后续指标；为空的分支固定延时后按 ID 查习惯。若 Stop 的 outbox 写入失败并回滚，延时结束仍不足以给出“已保存”或指标邀请。自动到期、切换中终结旧会话也有各自入口。已有 typed 完成快照包含习惯、进度和来源票据，播报有效时长还要从同一条终态日志读取。[手动停止](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/domain/service/TimerManager.kt#L184) · [首页派发](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/ui/screens/dashboard/DashboardViewModel.kt#L379) · [旧路径延时](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/ui/metrics/LinkedMetricCoordinator.kt#L586) · [旧会话终态核验参考](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/data/repository/NextTimerWriter.kt#L603) · [完成快照字段](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/data/repository/TimerCompletionFollowUpClaim.kt#L52)

更直接的重复写风险出现在指标本身已经写入、清理待办失败之后。既有测试第二次仍用同一个提示实例，该实例的 `submitted` 能防止重写；销毁后新实例不自动拥有这份证明。原记录接口可以为新的录入分配新 UUID。[现有清理失败测试](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/androidTest/java/com/dayforge/data/repository/TimerCompletionFollowUpTest.kt#L133) · [指标写入与标记](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/ui/metrics/LinkedMetricCoordinator.kt#L685) · [指标记录身份](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/data/repository/MetricRepository.kt#L427)

**已改入规划。** Stop 回滚时分别查标准和旧路径，不庆祝、不开完成邀请且原会话状态正确。另测“指标写入成功 → 清理失败 → 销毁并重建协调器 → 从待办重开”，要求原指标事实与 outbox 均无第二份。同时测“从未填写即重开”仍可通过原业务入口录入一次。待处理偏好只保存标记与习惯范围，两种场景可能相同；一律只读会丢真实待办，一律重试会重复写。若找不到区分两者的原持久证明，本项仍待解决，不能通过阶段 2；若须补持久命令身份，另作业务／存储决策。[计时待处理偏好](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/data/local/PreferencesManager.kt#L310)

### 4. 页面身份之外，还要知道是谁遮住了前台

**影响阶段 1 和 3。** 主标签确实共用业务图，识别 `selectedTab` 是正确的。但恢复面板属于 `MainScreen`，在 `NavHost` 之外。它能先打开自己的对话框，再拉起透明的目标或指标 Activity。底层页面可能仍在 STARTED，仅靠“当前页面”与旧伙伴的 `LifecycleStartEffect` 不足以判断能否画、读、响应点击。[壳级恢复面板](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/MainActivity.kt#L233) · [从恢复对话框打开其他 Activity](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/ui/recovery/CountCommandRecoveryPanel.kt#L28) · [透明窗口声明](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/AndroidManifest.xml#L199)

**已改入规划。** 页面、外壳及窗口分别参与前台判定。实测“打开恢复面板 → 进入透明 Activity → 原计数返回 → 逐层关闭”；覆盖期间不显示或播读个人消息，不因任一层先关闭就恢复。另测点空白摆放：主线整张习惯卡和父目标卡的留白可点击，业务写入为零也可能已经误导航。断言路由、展开状态、笔数都未变，退出摆放后正常点卡和滚动仍可用。[整张习惯卡的点击](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/ui/components/HabitCard.kt#L95) · [父目标卡](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/ui/components/ParentHabitCard.kt#L130)

### 5. 本机账户选择有“未知”，打开系统选择器有独立寿命

**影响阶段 1、4。** 有效的旧业务会话可能同时没有服务器实例和同步代次。伙伴库的三元身份无法由此构成。完整绑定下也要区分“确实无选择”与“还在读／读坏了”；旧设备开关为开、A 已显式关闭时，拿空初值回退会短暂亮出角色。现有图标安装还会要求结构声明权限并登记传输意图，不可直接用来实现本机伙伴安装。[业务会话允许的旧绑定](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/data/local/TokenManager.kt#L491) · [图标库三元身份](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/data/appearance/AccountIconRepository.kt#L22) · [安装的授权与传输预留](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/data/appearance/AccountIconImport.kt#L58)

系统文件选择器又恰好会让原页面暂时失去前台。简单丢掉页面访问会拒绝一次正常选取；回调里按当前账号重新捕获又可能把 A→B→A 的旧 URI 当成新请求。现有图标页有启动前票据，低层预览仍会自行 capture，因此伙伴需要把原票据贯穿到打开文件、返回及最终提交。[图标页启动票据](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/ui/screens/settings/IconLibraryViewModel.kt#L110) · [既有两次授权边界](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/domain/service/AccountIconController.kt#L351)

**已改入规划。** 正常遮挡留原导入请求，真正换页、切号或进程死亡后拒绝无效返回；测试延迟到 A 再次登录的旧回调不得打开 provider。新选择读失败不得等同缺行。以读取资格有效而无结构写权限的账户验证纯本机操作；业务图标默认或素材上传队列均不受影响，业务图标更新也不能作废伙伴草稿。

### 6. 库内版本冲突、重复导入和关闭是不同操作

**影响阶段 4。** 旧主题库能检测库内同修订冲突，但删除会移除目录项，普通选用也会重读所选文件。若伙伴照搬这套接口，已试搭 A 的用户可能选到别人并发重装的同号内容，或者因为一槽损坏无法关掉伙伴。[主题版本安装与删除](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/data/appearance/ThemeCatalogRepository.kt#L130) · [主题选择会读取两份文件](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/data/appearance/DeviceThemeStore.kt#L74)

**已改入规划。** 两个未装槽各自保留完整冻结输入及摘要，确认安装后该槽释放暂存并绑定回执实例；从库中试搭则直接绑定该实例。最终选用在同一目录／选择事务复核；普通删除保留最小内容摘要以守住同版不可改。用原内容重装后，旧试搭也不能绕过实例校验。关闭只更新当前账户档位，即使已选包损坏仍保留原引用。实际 r1 和 r2 共用全部四张基础图，验收可直接选 r2、删 r1、在删除途中重启，再读 r2 全部七姿。若使用去重文件，需验证其他版本仍有引用；现有私有图标文件工具本身不提供垃圾回收。[文件工具的适用边界](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/data/appearance/AccountIconFiles.kt#L16)

## 对另一会话审查的复核

下表列出与首轮复审相比新增的条件。核对使用同一主线提交。两处业务风险均可从源码说明，真机复现和用户体验对照仍待实施。

| 项目 | 核实的主线行为 | 纳入哪一阶段 |
|---|---|---|
| 两项必要目标决定 | 协调器只有一个当前请求。已有测试明确断言旧按钮会失效，未要求前一个决定仍可找回。“结束”还可让习惯退出筛选。[旧按钮断言](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/androidTest/java/com/dayforge/domain/service/HabitLifecycleCoordinatorTest.kt#L75) · [结束后的计划与原事实](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/data/repository/HabitRepository.kt#L172) | 阶段 2。两项均在第一个确认框前达标，交换完成顺序和结束／继续选择，分别填写或跳过自己的指标。原卡已移除、另一项正在编辑和旧按钮迟到都要测。 |
| 达标后的指标表单 | 手动停止和自动到期共用服务收尾。服务达标时尝试启动目标 Activity；处理结束／继续后，计时分支会启动指标 Activity，后者还会验证资格，可能直接退出。小组件和恢复目录也走共享入口。[自动结束](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/domain/service/TimerService.kt#L381) · [目标处理后分派](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/widget/checkin/GoalCompletionActivity.kt#L192) · [指标页资格检查](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/widget/checkin/MetricPromptActivity.kt#L98) | 阶段 2 按[业务来源与档位](../designs/2026-11-30-companion-delivery-plan.md#指标表单由哪个入口打开)验收。服务与前台交错时，同一终态只交付一个可操作入口。 |
| 升级后的关闭 | 合法旧会话可同时缺服务器实例及同步代次。两者只缺一项时，主线拒绝该绑定。旧开关本身直接写设备偏好。[原绑定条件](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/data/local/TokenManager.kt#L491) · [已有开关写入](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/ui/screens/settings/SettingsAppearanceWorkflow.kt#L127) | 阶段 4。无完整绑定的合法旧会话关闭设备键。绑定完整且确认无个人选择时可直接写本账户关闭，B 仍可沿用原设备值。分别重启验证。 |
| 两槽保留的文件 | 试搭稿第 4 步原写“只保留已验证摘要”，无法在来源撤去后安装。图标包已有一次打开来源、预览后清零源字节、仍能完成安装的单槽测试。[原图标用例](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/androidTest/java/com/dayforge/data/appearance/AccountIconImportTest.kt#L130) | 阶段 4。改为两槽各留完整、受限、已验的输入。撤去两份源文件，逐槽安装并与预览核对，另验替换、取消和账户失效。 |
| 计数已存、首次刷新持续失败 | 写入返回的局部回执要等后续读取成功，才会随结果交给首页按钮。领域测试覆盖读失败、业务写入仅一次；该断言未经过真实按钮、伙伴与恢复目录。[先写入再取结果](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/domain/service/CheckInService.kt#L257) · [按钮接纳位置](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/ui/screens/dashboard/DashboardViewModel.kt#L979) · [原领域断言](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/androidTest/java/com/dayforge/domain/service/CheckInServiceRefreshTest.kt#L101) | 阶段 1。分别在按钮接纳前、接纳后注入故障，区分可证明的提交与可庆祝的新增，核对一笔事实、对应同步义务及原恢复入口。 |
| 先验证陪伴价值 | 子卡只随父项展开而可见。把错误留在刚刚被收起的子卡上，会让用户失去直接入口。[子卡可见条件](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/main/java/com/dayforge/ui/components/ParentHabitCard.kt#L345) | 阶段 1 在同一 Mi 6 对照简洁文字与小熊猫。迟到邀请和收起父项先做可发现性试演；阶段 2 走真实子项失败，在同一目标页按名称找回。 |

计时指标在进程重建前后的两条路径仍按第 3 节分别验证。正文中关闭档的路由是本次规划提出的兼容选择，尚无新实现或真机结果。

## 历史数据与可移植性

旧稿的四个普通打卡数字来自隔离跑次 534。原稿有六处相对链接指向隔离工作树才有的历史报告／原件，另有一个架构标题在主线不存在。下表摘录原 `journey.json` 的单调时钟值，便于主线读者重算；不需要搬运整套隔离实验目录。计算为（本地事务 END − 本次输入）÷ 1,000,000。取时逻辑在[主线已有家庭旅程](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/androidTest/java/com/dayforge/ui/CheckHouseholdJourneyTest.kt#L285)。

| 旅程 | 输入 ns | 事务 END ns | 差值 ms |
|---|---:|---:|---:|
| 自然同步 A | 2557455158935818 | 2557458305521079 | 3146.585 |
| 自然同步 B | 2557479073281430 | 2557482733059763 | 3659.778 |
| 关闭指标 A | 2557547006563041 | 2557548786365926 | 1779.803 |
| 关闭指标 B | 2557572814722383 | 2557575137828968 | 2323.107 |

历史运行 `f38aa47e15bf4a0185ca25b2a2a3701c` 两项用例合计 176.514 秒，只供预算参考。另一次计数运行 `3ff2e7d19ded4fe0ac4893371c329fc1` 的首页提示附近帧 `523904` 墙钟 247.042 ms、实际 CPU 209.458 ms；这是旧版计数样本，不能归因为角色或当作当前普通 CHECK 的首帧时间。主线明确将实际提交、截图候选与真实可见性分别计量。两项既有旅程指定 API 29+，应用 minSdk 为 26，不能用它们替代 26–28 的兼容性证据。[计数旅程适用范围](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/android/app/src/androidTest/java/com/dayforge/ui/CountFormalVisibleJourneyTest.kt#L59) · [旧功能实屏验证](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/docs/reviews/refactor-verification.md#L339) · [主线测试与预算规范](https://github.com/XiaTian-X/DayForge/blob/fe2e58192b3fb3b9773ce350c386b4552689bd5d/docs/TESTING.md#L9)

静态回读了两份形象 ZIP 的清单、条目集合、CRC、文件长度和 SHA-256，并按现有静态 SVG 规则检查样图。v1 四张、v2 七张，均为 96×96。两份个性 JSON 的标识、修订、语言和语句长度与设计一致，最长分别为 34、35 个 Unicode 码点。这些检查支持将样包用于后续用例，不能证明 Android 导入、像素、拖动、真实 TalkBack 或账号切换已验收。
