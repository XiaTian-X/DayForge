# 跨端与协议验证

从[风险矩阵](../TESTING.md#按风险选择验证范围)决定何时升级。首发候选统一使用协议 5 和 `/api/v2`。开发期的旧路由和素材桥接测试仅用来追溯历史兼容与拒绝断言。优先核对[当前权限](../API_SECURITY.md)、[同步协议](../SYNC_PROTOCOL.md#当前基线)与[共享样本](../../contracts/next/first-release-journey.json)。

## 首发链路

在隔离临时后端上使用合成账户。按[完整后端验证](backend.md)和[授权真机验证](android.md)分别保留证据。关键联合接入、阶段收尾或发布从根目录运行 `./tools/verify all`，先后端再 Android，不并行占用验证锁。部署、真实双机、进程死亡和人工场景另验。

协议、时间、账户、数据库或同步改动必须启动临时后端，至少覆盖：登录、设备注册、首次同步、增量 push/pull、重复提交幂等、创建/修改/删除、账户隔离、冲突、时间与计时、备份恢复。

正式轮次请求由后端 `test_sync_contract_matrix.py` 和 Android `ChallengeSyncContractTest` 共读 `contracts/next/first-release-journey.json`。历史 `contracts/sync-v2/` 样本保留用于拒绝旧报文、核对既有字段及持久指纹。修改共享合同会同时触发两端 CI。

模型/校验依赖升级还须通过 `test_validation_upgrade_contract.py` 的既有规范 JSON 与操作指纹基线。基线只在明确审查的契约变更中更新，不能用新依赖的输出直接覆盖旧断言。OpenAPI 生成器的等价表达差异须逐项解释；同步外壳的通用 `payload` 是开放对象，其具体实体仍由领域模型严格校验，不能据此放宽未知字段或直接计时结果的拒绝规则。

## 准入、重试与最终提交

| 场景 | 验证入口与关键断言 |
| --- | --- |
| 设备注册及逐请求证明 | `test_device_protocol_migration.py`、`test_device_protocol_admission.py`。迁移保留旧行、外键和非目标 DDL，未知版本不猜测，失败后可重试。注册仅接受交互 JWT，覆盖重复注册、不规范请求头、撤权、跨账户、快照及拒绝无副作用 |
| 副本边界 | `test_v5_replica_replay.py`。发现后 epoch 改变、原副本错配、旧回执拒绝、并发唯一插入及精确重放。保留完整计时命令、普通事实和事项的业务断言 |
| 正式 HTTP 分派 | [生产路由测试](../../backend/tests/test_v5_production_sync.py)。经实际应用、SQLite 迁移和交互认证验证注册、轮次变更、bootstrap、计时和心跳。覆盖错头、旧代次和其他账户，拒绝错误的检查点和增量结构。机器凭据只能在授权入口使用 |
| 跨端恢复 | [真实恢复与双机](../PROCESS_RECOVERY_TESTING.md#同账户两台真机)。同时核对同页业务、计时来源、原机前缀、分日、游标和重放。验证单机数据或固定响应不能替代双机终态 |

- **注册与准入。** 一旦写入版本证明就禁止会丢失证明的降级。注册的延迟外键提交失败不得发布证明。单 worker 真实 TCP 注册返回后，用独立 SQLite 连接读取已提交证明。物理与逻辑恢复须保留旧版本、未知值及账户归属。验证服务器与设备版本错配、未知证明、撤权及快照切换，不得复用 ORM 旧缓存。准入和拒绝均不得 flush 调用方的待提交写入。
- **副本与回放。** 用[副本样本](../../contracts/next/replica.json)核对缺失、重复和非规范请求头，独立构造规范 JSON 指纹并保留旧协议固定摘要。测试唯一插入冲突重查、最终 COMMIT 失败回滚、事项重放与载荷校验顺序，以及开始、暂停、恢复、停止后原命令重放不新增事实。测试桥与正式路由分开验证。
- **正式路由。** 使用实际应用注册，不安装测试桥。验证协议版本原始类型、旧普通业务入口退役、分页边界、事项跨日撤销与独立冲突、正倒计时、习惯与指标关联、删除传播、账户复用 UUID 隔离。检查点缺失或增量结构不完整必须失败且逐表不变。机器凭据在注册、同步与计时路径一律拒绝，专用追加路径的使用记录必须与业务原子提交。
- **提交竞争。** 各写入入口用真实延迟外键等 COMMIT 故障验证整批回滚、无成功确认及原 ID 重试。认证后从另一个连接旋转 epoch，旧快照写升级须返回 `503 DATABASE_BUSY`，逐表不变。其后拒绝失效上下文，不能暗中重写冻结请求再试。外网、NAS 和正式手机人工验收另记。

后端覆盖率必须同时跟踪 `thread` 与 `greenlet`（见 `backend/pyproject.toml`），
否则 SQLAlchemy 异步数据库调用切换后的已执行代码可能被误报为未覆盖。
修正统计配置产生的覆盖率变化不代表新增测试；仍需检查实际异常路径和断言。

HTTP 提交边界测试必须使用生产 `get_session` 依赖和启用外键的迁移 SQLite，不能用只 yield 会话的
测试 override 替代。至少覆盖提交阶段失败后的非成功响应、整批回滚、原 ID 安全重试，以及认证与
业务共用会话、响应发送时独立连接已能读取提交结果；保存点或 flush 失败测试不能代替 COMMIT 失败测试。

## 日常同步与人工恢复

同步问题展示的日常矩阵为完整 `SyncProblemReaderTest`、`SettingsViewModelTest`、
`SyncProblemsDialogTest`，以及受影响的 `NextCoreRequestStoreTest`、
`NextStructuralCausalStoreTest`、`NextRestartWorkflowTest`、`NextRoundOneTimeStoreTest`、
`NextRoundTimerStoreTest`、`BusinessSyncRepositoryTest`。验证真实账户/Room 的冷拒绝读取、
全部表与偏好不变/不联网、普通待发送非问题、依赖/重叠/计时开始规则、权限变化、
原始类型/结果哈希/孤立档位拒绝、同数量内容变化、取消和迟到发布，以及只读窗口不出现
旧版恢复操作。这不是人工恢复操作、真实后端联合幂等、正式导航/手机平板人工验收，
也不替代全量门禁和人工验收。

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

## 轮次、配置与本地命令

- [轮次和业务写入](rounds.md) · [Room 迁移与同步存储](storage.md) · [素材、主题及界面](appearance.md)
- [跨设备计时接纳条件](../SYNC_PROTOCOL.md#跨设备计时恢复) · [计数、指标与计时双机验收记录](../reviews/2026-12-06-first-release-business-gates.md#同账户双机计数指标与计时)
- [跨版本恢复](recovery.md) · [命令和读模型约束](../designs/2026-11-02-refactor-delivery-goal.md) · [历史失败与待验证项](../reviews/README.md)
