# 外观、主题与交互回归

按[风险矩阵](../TESTING.md#按风险选择验证范围)和实际调用方选择完整类，保留关联业务、安全、恢复、回放和反例断言。下列测试沿用引入时的名称和版本，迁移起点与历史样本不代表当前线上协议。实际准入以[首发决策](../DECISIONS.md#d-026-首发协议手机登记与开发数据)和[当前权限](../API_SECURITY.md)为准。

## 习惯卡、指标与网络状态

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

## 账户图标库与素材传输

独立[账户图标库](../../android/app/src/main/java/com/dayforge/data/appearance/AccountIconDatabase.kt)使用 Room v6，与业务库分开演进。按[导出结构](../../android/app/schemas/com.dayforge.data.appearance.AccountIconDatabase/)核对最终 identity。v5→6 增加 `icon_pack_preferences`，原目录、传输和选择不得丢失。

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
新库测试比较导出的当前身份，拒绝未知版本和伪 schema，均限定 `com.dayforge.testbed`。
`AccountIconMigrationTest` 从已提交 v1 schema 经过生产入口升级，比较原三表的全部行/DDL/
operation ID、最终 identity、空 ready/selection/transfer 和账户复合外键；DDL 阻塞和最终 schema 校验失败须回滚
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

`AccountIconTransferMigrationTest` 通过生产入口从冻结 v3 升级，途经 v4 到达当前版本，逐列/DDL 比较全部五张旧表，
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

`AccountIconCatalogMigrationTest` 通过生产入口从冻结 v4 升级，途经 v5 到达当前版本，逐列/原始类型/DDL 比较全部六张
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
内部入口的结果不能证明正式页面、小组件选包或在线下载已通过人工验收。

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
静态预算与拒绝原因，但不把它表述为后端 SVG 像素测试。精确支持范围见 [SVG profile](../SVG_PROFILE.md)。

主题 CSV 基准从 instrumentation assets 读取，移动时须校验原始字节不变。OLED 使用固定 27 角色
设计值，禁止调用被测颜色生成器生成导出预期；非空断言不能代替实际颜色相等。
格式化资源使用固定结果检查参数顺序与补零。详细记录见
[主题与资源报告](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/reviews/2026-09-20-theme-resource-device.md)。

## ViewModel 真机回归（Issue #141）

登录回归使用真实 DataStore，覆盖跳过首次同步后的数据归属、未同步数据不可跨账户接管、
同账户重登保留 replica/权限、旧无归属数据显式接管，以及加密写入失败后的整体回滚和重试。
`TokenManagerTest` 还在第二个凭据加密时注入故障，比较整个存储快照，防止 owner、会话或
设备进度先行提交。仓库/网络边界替身不代表已完成真实服务器登录或人工页面验收。

ViewModel 的真实存储测试使用生产 Room 入口；唯一 DataStore 文件及其 scope 必须在清理前取消并等待结束。
UI 保存成功必须同时检查持久化字段/outbox；失败必须检查无部分数据、无成功状态且可重试。
测试夹具遵守 D-003，不用已废弃的普通父节点/孙节点替代当前删除行为。会显示 Toast 的 suspend UI 操作
应在真实 Android 主 Looper 上测试，不能依靠 Robolectric 宽松线程行为。详细记录见
[ViewModel 报告](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/reviews/2026-09-20-viewmodel-device.md)。

### Compose 与系统栏真机回归

窗口几何与系统栏标记由真实 Activity 验证；可重复的注入 Insets 不等同于真实键盘/旋转验收。
趋势图必须检查实际默认选中、双向切换与聚合回调，不能仅验证枚举；指标详情必须从页面点击到真实
Room/outbox，并检查数据库重开、取消/确认删除和回调次数。数据类结构断言保留但不计为页面交互覆盖。
证据见 [Compose 审查报告](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/reviews/2026-09-20-compose-device.md)。

### 桌面组件、计时入口与测试收尾

进度组件测试必须调用生产刷新逻辑并读取真实 Glance 状态，不能在测试里重复计算结果。
组件配置过滤需启动真实页面；打卡回调检查事实/outbox 和刷新排队，缺少 ID 时检查无写入/无排队。
账户清理检查调用当时的绑定状态及失败传播，不能只断言最终空值。Glance 状态、派发边界与 Worker
替身断言不代表实际 launcher、后台调度或设备重启验收。完整迁移和豁免见
[组件审查报告](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/reviews/2026-09-20-widget-timer-device.md) 与 [最终验收](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/reviews/2026-09-20-test-confidence-final.md)。

`WidgetTimerReadTest`/`WidgetTimerActionTest` 检查原开始规则、明确无活动会话、原切换身份、
账户/命令序号变化、冷重开及有界严格声明解码；声明不能充当授权。
`ProductionWorkflowInjectionTest` 调用计时/焦点组件的真实 Hilt 刷新并检查 Glance 中的同一会话声明。
`TimerServicePersistenceTest` 从非导出的实际计时 Activity 开始/暂停/恢复，实际点击放弃和切换确认；
过期确认不能改写新的会话。沿用真实一分钟计时，检查提交后指标票据、元数据/关联变更拒绝、
原业务/outbox 同生、重复点击不追加第二批以及账户切换后拒绝旧弹窗。
这些完整类的定向结果只证明所选链路，不代表厂商桌面 PendingIntent、所有组件外观或正式协议联合验收。
