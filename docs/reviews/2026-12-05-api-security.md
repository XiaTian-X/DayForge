# 开放接口审查与独立复核

基线为 main 的 `fe2e5819`，审查范围为该版本 FastAPI 实际挂载面和本次改动。没有访问用户数据库、真实外网入口或 NAS。反代配置、对外监听端口、运行中的二进制及部署秘密没有现场核验。本文记录候选实现，不能推断线上已修复。

## 覆盖

原版 63 个 HTTP 方法与路径组合，含文档的 HEAD。候选版 64 个，按路由树逐项列于[可执行清单](../../backend/tests/fixtures/http-access.md)。新增候选来源和指标列表、专用追加，取消管理员代发，签发和撤销更换路径。注册方式或依赖树变化会令清单测试失败。CORS 预检、重定向、框架错误、反代和文件传输过程另查，不将 OpenAPI 文档当作实际授权证据。

| 入口 | 数量 | 防线和实测范围 |
| --- | ---: | --- |
| 根、健康、身份、文档及回调 | 11 | 明确匿名，身份缺行拒绝，部署限制暴露范围 |
| 登录、刷新 | 2 | 密码验证、令牌类型、授权版本及实例和恢复代次，敏感参数错误不回显 |
| 本人账户、设备、令牌管理、同步、轮次、计时、素材 | 34 | 交互 JWT。实例、设备、版本、来源和领域规则按路由检查 |
| 管理员 | 16 | 交互 JWT 和角色。维护家庭最后一位 owner，禁止机器凭据继承管理权限 |
| 机器追加 | 1 | 单一授权，操作身份由来源及外部事件决定，校验受限回执与提交时权限 |

[认证和管理](2026-12-05-api-auth.md)、[业务入口](2026-12-05-api-domain.md)、[素材和文件](2026-12-05-api-assets.md)记录原始反例和具体边界。测试用隔离合成账户及临时库。贯穿入口的负例向每个交互和管理方法发送真实有效的追加凭据，逐个要求 401 并比对数据库。另测匿名和重复授权头，素材重复头按原合同返回 422 和 ASSET_INPUT_INVALID。该项证明此凭据被挡在入口。每种载荷、角色、并发时序和设备组合的笛卡尔积没有穷举。

## 独立复审与处置

| 复审发现 | 处置及回归 |
| --- | --- |
| 旧服务忽略新增字段，可能按新请求签发全权令牌 | 新签发独立路径。旧服务不能误接纳，新服务拒绝旧请求。旧列表缺少必填状态时不显示为已安全失效 |
| SQLite 复用被删行编号，延迟撤销会删错新授权 | 本人和管理员都改用独立路径及稳定撤销身份，实测相同编号、旧身份和重复请求头拒绝 |
| 错误 epoch 仍可切换主设备，重复键或强制转换可打开编辑权限 | 写前核对当前副本，严格布尔和原始 JSON。错误请求核对整库无变化 |
| 同修订 ACK 与增量为 70.1234567，全量为 70.123457。外部来源缺 ID 可重复落库 | 统一拒绝不可往返值，核对实写结果并用同一内容生成历史证据。保留原回执和不合规旧数据，禁止静默修改 |
| 仅检查当前值遗漏历史来源、字段、版本和回执替换 | 追加历史断档、来源回执、计算字段和直接原始输入对照，保留缺原始数据等局限 |
| 合法逻辑恢复不传输旧 change，可能误报全库冲突 | 缺日志单列为需核对恢复边界，仍返回非零。重复或矛盾进入异常类别 |
| 主机专用时区可被接受，手机无法解释 | 对新写排除已知宿主专用值和不兼容别名，保留原业务日期算法。尚无覆盖全部手机时区数据库版本的证明 |
| 已提交回执可能被新精度要求阻拦，导入可能先舍入再检查 | 分开处理历史与新提交，在新导入转换前检查原始数值。已在 K60 定向复测，覆盖范围见下文 |
| 重定向或网络重发可能造成错误的授权反馈 | 授权变更需要原路径明确应答。结果不确定时核对列表，不自动追加授权。已在 K60 定向复测，覆盖范围见下文 |

## 并行开发与集成

在 `1cb24c2b`、`af27772a` 和后续 `265a3378` 角色版本上做三方预演，均有八个重叠文件。只有 `LinkedMetricCoordinator.kt` 产生文本冲突。该文件有两处需要同时保留的变化。

1. 在 LinkedMetricPromptState 保留 timerStop、timerReview、restoredInputs 和 restoredCommitted。恢复草稿携带原已提交证明，清理时一起清除。禁止仅凭恢复出文本就推断已提交。
2. 在角色分支的 routeOptional、所有权复核和页面交付逻辑内构建状态，从该次恢复证据传入 restoredCommitted。习惯和完成事实两条路径都需要。恢复旧回执可沿用原输入，新提交不得绕过新规则。

上述预演不修改角色分支。角色继续演进后须按实际合并版本复验，尤其是普通录入、旧已保存回执、未决提交、授权撤销、取消、返回、角色关闭和后台同步失败。

## 剩余边界

- 普通账户 JWT 仍具有账户级操作能力。管理员仍可重置密码。该模型要求信任家庭管理员、受控客户端、OS 和凭据保管。强实体证明、单次 refresh 轮换和额外联网防回滚均未引入。
- 旧密码哈希及角色可能随备份回退。恢复隔离复核是重新开放的必要步骤。生产需随机强密钥、TLS、限流、请求体和并发限制。模型拒绝短密钥无法证明熵。登录尝试限速、全局解析前资源上限及文档访问隔离不能仅靠本次应用改动保证。
- 有结构权限的账户上传错误素材可能触发实例级恢复，短暂影响其他账户下载。保留失败反例。尚未缩小文件恢复范围。未知写入和取消仍按不确定状态处理。
- 间接撤销、不同设备时区数据库差别、同账户实物测量真实性和缺来源旧历史仍有边界。禁止用历史摘要证明未记录的外部事实。间接撤销是否应表达重做需产品决定，暂不改变语义。
- 共用 API 与角色分支可以独立开发。集成要检查授权失效、保存未知、恢复中、明确拒绝及提示失效时的角色反馈。可靠本地保存和远端同步失败必须分别表达。不可让动画或重试制造额外命令。

[当前合同及部署](../API_SECURITY.md) · [历史修复设计](../designs/2026-12-05-metric-repair.md)

## 验证、复审及豁免

验证基于代码树 `3602a9af65ff02b5a81118b5c30d5d9fe80ebb01`。这是首次通过本地完整门禁的版本。合并前的增量复审与修复单列于下文。架构审查、修复、由其他审查者复核、按反例修正和再次核对分别进行。复审不等于对部署的渗透测试，也不能证明不存在其他缺陷。

- 仓库 `tools/verify backend` 在真实独立工作树退出 0。工具测试 196 项，后端 2,940 项全部通过，覆盖率报告 95%，开发密钥警告 1/1。Ruff、格式、mypy 274 个文件和两份 OpenAPI 导出核对通过。全量 pytest 耗时 1,230.67 秒，预留 90 分钟。仅用临时数据和本机回环服务。维护脚本测试用假 Docker，不运行真实容器。
- 原来的双凭据成功用例按新权限重分。交互 JWT 继续覆盖原业务约束、提交故障、重放与冷恢复。旧裸摘要拒绝，受限授权在全部 50 个账户和管理入口被拒，专用追加另测真实提交、竞争、到期、撤销和权限边界。恢复覆盖物理和逻辑两种方式，含旧授权拒绝与重新签发。
- Android 构建通过 lintDebug、assembleDebug、assembleDeviceTest、assembleDeviceTestAndroidTest。Lint 沿用仓库既有基线，未增加豁免。独立合并副本保留上述两处逻辑后，角色 `af27772a`、`c9459a54` 通过阶段编译，`265a3378` 与最终代码通过应用和真机测试源码联合编译。没有写入任何角色工作树。联合编译没有覆盖角色实际交互。
- K60 Ultra，Android API 36。仓库统一验证锁由另一个会话占用。未改锁，未对 Mi 6 执行设备操作。单独指定 K60，直接运行隔离 AndroidJUnitRunner。22 个完整类，无方法过滤。每项原上限 150 秒，整批运行上限 7,200 秒。两次 log=true 发现集合相同。最终实际 log=false 运行 1,330.231 秒，196/196，逐项起止、身份与发现集合相等，无失败或跳过，采集非空覆盖率输入。卸载前核对设备 APK 摘要与本地相同。两份原本不存在的隔离包均已移除，未改正式应用。
- 豁免仍包括标准 android-targeted 的统一锁、Gradle connected XML 和覆盖率归档流程，Android 全量、角色集成真机、同账户双机、实际 NAS、外网、真实容器及生产历史盘点。本次真机结果仅指上述独立定向运行。发布前按相应环境补验，不将它计作全量或部署成功。

### 失败记录

第一轮后端在签发路径变更期间启动，2,920 通过、两项恢复与路由清单失败。临时导出的冻结副本 2,930 通过，七项工具流程测试因缺少正确 Git 比较基线而失败。真实工作树一轮 2,940 项通过，但素材授权夹具又读取一次默认开发配置，使警告数 2 超过预算 1。改为显式临时素材目录及隔离引导设置后整套重跑通过。保留旧结果，未提高预算。Android 初次构建在接口修改中发生调用签名不匹配，随后 Lint 拒绝多余 SDK 判断，两者均已修正。

K60 原始批次 189/196。以下七例失败全部保留并整批重跑。部分持久故障触发器污染签名覆盖的主库结构，另有旧结构列断言和只报告布尔失败的用例。不能从布尔断言倒推原始底层错误。修复后明确命中真实数据库操作，延迟外键在原生事务结束时失败，关闭重开验证回滚与原身份重试。不会在生产中忽略结构变化。旧配置路径在冷开前撤掉测试触发器，其他故障使用事务内临时对象或已有测试故障入口。

- `ConfigImportServiceTest.write_failure_after_replacement_starts_rolls_back_rows_and_outbox`
- `NextConfigImportRepositoryTest.deferredFinalCommitFailureRollsBackJournalBusinessAndOriginalIntentsForExactColdRetry`
- `NextConfigReplacementRepositoryTest.finalAckAndCompletionReceiptRollBackTogetherOnTerminalJournalFailureThenColdReplayFinishes`
- `NextConfigReplacementRepositoryTest.realDeferredFinalCommitFailurePreservesOldGraphAndPreparedMappingForExactColdRetry`
- `NextConfigReplacementRepositoryTest.previousAckDamageAfterHttpOrInsideNewAckTransactionCannotAdvancePhases`
- `NextConfigReplacementRepositoryTest.businessAndLateOriginFaultsRollBackAllReplacementChangesAndUseTheSavedIdsOnColdRetry`
- `NextReplicaLocalFactProofReaderTest.actualFailedSubmitRetainsFrozenTimeAndPendingDraftWithoutPartialReceipts`

### K60 最终证据

- `app-deviceTest.apk` SHA-256 `eff08fedebe4674330aec3ea94b3c44427dd8b89981f0245a0410e7449cb06c4`
- `app-deviceTest-androidTest.apk` SHA-256 `8005bb207bb2821db6c4316851dab821a17815395849231f9e4f052eb618d6b9`
- `k60-execution.log` SHA-256 `cb9dba6bda729d7ae9d26d57a625170c54ed3e70138162deb99e91cc50447c77`
- `k60-discovery.log` SHA-256 `79cefe54bb25de06527fdfd4caadb01a1c375390ecfffb8ef3add4767f98bc40`
- `k60-coverage.ec` SHA-256 `7d1a01fae352b52a04dadc8079f00b416dd87a8b3bc3fb3223ab8faa164613eb`

实际运行类如下。

- `com.dayforge.data.api.AccountTimestampContractTest`
- `com.dayforge.data.api.GrantTransportTest`
- `com.dayforge.data.appearance.ConfigBundleArchiveTest`
- `com.dayforge.data.repository.CompletionMetricPromptStoreTest`
- `com.dayforge.data.repository.MetricRepositoryTest`
- `com.dayforge.domain.model.MetricWriteRulesTest`
- `com.dayforge.domain.service.ConfigImportServiceTest`
- `com.dayforge.ui.components.LinkedMetricInputsTest`
- `com.dayforge.ui.screens.admin.AdminViewModelTest`
- `com.dayforge.ui.screens.token.TokenViewModelTest`
- `com.dayforge.util.FiniteNumericInputTest`
- `com.dayforge.data.export.NextConfigImportPlanTest`
- `com.dayforge.ui.components.PostCheckInDialogTest`
- `com.dayforge.data.repository.NextConfigImportRepositoryTest`
- `com.dayforge.data.repository.NextConfigReplacementRepositoryTest`
- `com.dayforge.data.repository.NextReplicaLocalFactProofReaderTest`
- `com.dayforge.data.repository.HabitRepositoryTest`
- `com.dayforge.data.repository.IndependentMetricCommandTest`
- `com.dayforge.data.repository.IndependentMetricRecoveryContractTest`
- `com.dayforge.data.repository.IndependentMetricWireEnvelopeTest`
- `com.dayforge.data.repository.IndependentMetricFormalChainTest`
- `com.dayforge.data.repository.IndependentMetricOpaqueWriteTest`

## 合并前再审查

对 `27d05354` 独立复审时发现三项缺口，均保留反例。

1. 旧版已接纳七位小数，当前数据库通过 ORM 读取时只剩六位。新的稀疏编辑可能把六位值当作原值，甚至为同一修订签发不同的接纳结果。现在原请求重放优先，新操作按涉及的修订核对历史证据，有歧义时返回 `METRIC_HISTORY_INVALID`。不会自动修改已签发的旧回执。升级前仍需按修复设计盘点旧库。
2. 仅核对回执内的实体会漏掉损坏的回执外层。例如 conflicting_fields 被改成数字时，原盘点可能通过，实际重放却无法解码。现按副本版本校验完整回执，核对能否再次编码为 UTF-8 JSON，同时保留原始数值和类型比对。未知副本协议视为检查不完整。
3. 拼错 production 曾绕过生产密钥检查。现在只有 development 配置允许弱开发密钥。省略环境名仍使用本地开发默认值，生产部署需显式配置。

上述三项修复仅涉及后端及文档。旧授权列表的刷新体验仍可改进。若撤销结果未确认且列表已加载，可退回后重新进入令牌页核对。

## 退役内容清理

删除无调用的账户类型别名、已经无法进入的旧认证成功分支、旧有效期资源及对应的两条 Lint 例外。测试继续覆盖旧凭据被拒、真实 JWT 重新登录、事务重放和恢复后的失效。授权测试服务改为按方法与路径精确响应，刷新夹具与生产地址一致。Android 用户可见改动是令牌说明和撤销结果未确认时的引导。

当前文档只列可执行的部署步骤。迁移对照表保留旧地址用于识别待升级脚本。协议 5 的 OpenAPI 描述标记由 planned 改为 guarded，表示路由已挂载且仍需准入。测试逐条对照实际路径，不改变线上请求头、实例版本或设备授权。旧版归档读取、历史原请求、已失效令牌的核对与撤销以及负例仍有使用者，继续保留。

上面的 196 项 K60 结果属于清理前版本，不能直接当作修改后的测试夹具已经通过。
