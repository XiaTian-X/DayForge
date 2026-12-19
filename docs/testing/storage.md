# 数据库迁移与本地同步回归

按[风险矩阵](../TESTING.md#按风险选择验证范围)和实际调用方选择完整类，保留关联业务、安全、恢复、回放和反例断言。下列测试沿用引入时的名称和版本，迁移起点与历史样本不代表当前线上协议。实际准入以[首发决策](../DECISIONS.md#d-026-首发协议手机登记与开发数据)和[当前权限](../API_SECURITY.md)为准。

## 当前主库与原设备恢复

从导出的 [Room schema](../../android/app/schemas/com.dayforge.data.local.HabitDatabase/) 和[生产入口](../../android/app/src/main/java/com/dayforge/data/local/HabitDatabase.kt)核对目标版本。迁移须验证旧事实、关联、索引和外键，升级失败保留原数据，关库重开后复核。原设备恢复他机终局时，同时验证命令前缀、来源、分日、同页业务及游标，覆盖取消、撤权、回滚与重放。

[进程恢复](../PROCESS_RECOVERY_TESTING.md) · [伙伴与停表凭据升级](companion.md) · [跨设备计时](../SYNC_PROTOCOL.md#跨设备计时恢复)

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
当时的验证结果、故障注入和剩余迁移清单见 [同步持久性报告](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/reviews/2026-09-20-sync-durability.md)。

同步父记录更新必须覆盖已有子记录而不是仅检查父字段：运行中/已完成计时、命令、区间/分摊、
打卡、指标记录与关联都须在重复合并及数据库重开后保留。还须拒绝同名不同身份的静默替换，
验证整页失败回滚以及明确删除后同名重建。真实计时服务回归应在一分钟倒计时运行中应用
同步变化并等待自动 stop，不能只在 DAO 测试中手工构造完成记录。对应 #169 的范围、
旧实现失败证据与验证结果见 [记录保留回归](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/reviews/2026-09-21-sync-record-preservation.md)。

## Room 迁移真机回归（Issue #128）

Room v3 的事项预备列须从提交的 v1/v2 schema 经生产入口升级并重开。`RoomUpgradeCompatibilityTest`
继续逐表比较全部旧列、冻结 outbox、冲突、计时与时间元数据，另外检查新增列均未初始化，
不因忽略新增列而放弃旧数据检查。DDL 对比只排除有意追加列的表；未声明变更的索引/触发器须保留，
最终 schema 和 identity 由 Room 与提交的当前 schema 双重检查；v3 文件保持为历史夹具。
`OneTimePreparationMigrationTest` 覆盖中途 DDL 失败回滚/修复重试、版本号碰撞但 identity 不符时拒绝、
新增列重开/事务回滚、跨日意图保留和隔离账户清理；这些合成事实只证明存储，不代表 v5 操作链、
服务端确认或 UI 已接入。完整真机测试另验旧协议隔离和现行协议。

`OneTimeLocalIntentStoreTest` 使用生产 Room 文件库和 DataStore，覆盖首次同步前离线完成、
跨日撤销/再次完成、原 operation/event 与冻结载荷重开、重复请求和身份复用拒绝、outbox 写失败
整笔回滚、独立协调器并发 CAS、账户/登录 generation/epoch 变化及 token 刷新、事实设备权限、
拒绝后继隔离和结果未知时原请求重放要求。孤立事实、非法持久状态、墓碑及载荷损坏不能被自动修复。
`ProtocolNextActivationBarrierTest` 覆盖每个旧同步变更入口，分别注入策略/部分投影、部分意图
和孤立拒绝队列，断言零网络请求、事实/队列/偏好不变且后置回调不运行。
一次性事项创建、协议 5 HTTP 与界面操作须另行联合验证。

Room v4 的 `CompletionFollowUpMigrationTest` 从已提交 v3 schema 验证全部旧列/DDL 与冻结请求原样保留、
不推测旧提示、第二张新表创建失败后的整笔 DDL 回滚与重试、唯一约束及账户清理。v1/v2 的迁移测试
继续比较每一旧列与未改变的触发器；DDL 对比排除明确新增的表及其索引，并通过 Room 与
提交的当前 schema 校验新结构。旧版本号碰撞而 identity 不符仍拒绝，未知降级不自动清库。
`CompletionMetricPromptStoreTest` 覆盖提示创建失败连同完成/outbox/凭据回滚、草稿重开、整组指标
第二条 outbox 失败后无部分写入、原时间/ID 重试、确认移除后不重复保存、明确删除后不复活、
并发草稿 CAS/提交、跨日/撤销/再次完成、跳过与不再询问、关联重建/墓碑、单位变化显式确认、
有限数和 Unicode 备注边界，以及账户/epoch/权限失效。提示与凭据的孤立行也必须阻断旧恢复入口。
界面、普通习惯与计时提示、协议 5 网络另验。不能把本地 saved 或提交凭据当作服务器成功响应。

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
上述证明事项历史组件的持久化边界，不取代全账户结构、普通事实/计时与 HTTP 联合恢复。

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
当时的边界与结果见 [Room 兼容升级报告](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/reviews/2026-09-21-room-compatibility.md)。

Room 后续升级还须验证关闭后的挂起读写明确失败且不隐式重开，重开后全表数据保持不变；
Flow 允许合并连续写入的中间通知，但取消订阅/关闭/重开后必须仍到达最新提交值，且 outbox 数量准确。
不得吞掉关闭异常或让遗留订阅跨测试存活。新系列结果见 [Room 稳定版报告](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/reviews/2026-09-22-room-stable.md)。

`FactTimeMigrationTest` 通过生产 `HabitDatabaseProvider` 和提交的 v1 schema 验证真实升级路径，
禁止测试另建一套与生产不同的 migration / fallback 配置。未知 schema / 降级须断言明确失败与磁盘数据保留。
迁移失败后应关闭 Room，用独立 SQLite 连接检查版本、DDL、事实、触发器和完整 outbox 是否回滚，
并验证移除故障后的重试。时区边界预期使用独立日期和毫秒字面量，覆盖实际完成时间与计划日期不同的情况。
当时的结果、故障注入和限制见 [Room 迁移报告](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/reviews/2026-09-20-room-migration.md)。

## 同步冲突与拒绝恢复真机回归（Issue #130）

`IncrementalSyncRepositoryTest` 的 15 个旧场景已逐项对应真实存储测试，迁移映射见
[冲突与拒绝恢复报告](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/reviews/2026-09-20-sync-conflict-recovery.md)。共享 fixture 只控制 HTTP 边界，
不模拟 DAO、仓库或合并器。冲突保存与解决失败须核对事实、shadow、冲突记录和 outbox 一起回滚，
显式重试必须产生新 operation ID，并从磁盘验证准备字段清空。
放弃被拒绝修改沿用现有界面约定：移除待同步记录、保留当前本地数据；随后 bootstrap 应用服务端已有记录。
测试预期不得仅从当前实现推导，必须核对协议样例和用户界面约定，并保留代表性错误实现检出证据。

## DAO 真机持久性回归（Issue #134）

历史 Room/DAO 测试使用隔离 testbed 中的生产数据库入口，包含实际迁移、外键和同步触发器。
查询不能仅断言非空：必须覆盖准确记录集合、排序、停用状态、关联隔离及半开区间端点。
写入失败须核对事实和 outbox，关闭重开后验证回滚，再验证合法重试；不要只检查异常非空。
范围和更新时间预期使用独立字面量，避免时钟分辨率和 sleep 造成偶然通过。
详见 [DAO 回归报告](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/reviews/2026-09-20-room-dao-device.md)。

## 习惯业务真机回归（Issue #136）

配置导入须用独立原始 JSON 验证字段含义，并用真实 SQLite 写入失败验证整笔回滚与重试；
同一映射器生成输入再导出比较不能作为唯一预期。协调器的可见性发布、失败状态和取消透传
须有具体断言；边界替身不证明真实调度、桌面或服务执行。层级校验按 D-003 从仓库写入口验证，
拒绝后关闭重开核对业务与 outbox 均不变，同时保留合法移动/解除归属的正向场景。
故障注入会临时改变仓库源码，不能与包含仓库级检查的验证并行；必须恢复后再执行完整验证。
详见 [习惯业务报告](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/reviews/2026-09-20-habit-workflow-device.md)。

## 网络和计时同步真机回归（Issue #138）

网络回调夹具使用真实 Android capabilities / LinkProperties，路由选择通过边界替身和本机 TCP 服务验证；
不能等同于 VPN、NAS 或外网验收。DataStore 和 HTTP fixture 必须显式关闭并暴露服务线程意外异常。
计时同步使用真实 Room/Retrofit，固定 wire JSON 预期，验证响应丢失、临时/永久拒绝、错配确认与重开重试。
只有 command ID 和 session ID 都匹配才能改变对应命令。详细记录见
[网络与计时同步报告](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/reviews/2026-09-20-network-timer-device.md)。

## 请求、接纳与结构迁移

`NextRecoveryMigrationTest` 从已提交 v7 schema 经生产入口升级到 v8 并冷重开，逐列比较原 16 表、
原 DDL 和冻结请求，验证恢复表为空、伪身份拒绝、DDL/最终 schema 校验失败回滚后重试。
旧迁移测试继续比较其原始 schema 的全部列和约束；最终生产版本断言随增量迁移推进，新增恢复表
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

### 测试迁移后的独立复审（Issue #149）

计时服务测试必须从命令调用前后的真实单调时钟获得有效时长上下界，排除暂停/重建时间。
仅检查 `durationSeconds >= 60`，或把实际记录重读后与自己比较，都不能拒绝时长被错误放大的实现。
完成后还须核对记录、stop 命令、运行区间、日分摊及重开数据库的一致性；不得修改系统时钟或手造完成记录。
错误放大时长、计入暂停时间的可编译变体都须被断言拒绝。复审范围和证据见
[二次审查报告](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/reviews/2026-09-20-test-confidence-followup.md)。
