# HTTP 权限、指标一致性与升级

本合同从本次安全切换生效。以实际部署的版本确认是否已切换。旧报告保留当时的双凭据结果。逐方法入口见[运行路由清单](../backend/tests/fixtures/http-access.md)，字段见[当前 OpenAPI](../contracts/openapi.json)及[协调 v5 合同](../contracts/next/openapi.json)。风险、验证和未完成项见[审查记录](reviews/2026-12-05-api-security.md)。

登录与刷新接收 JSON。账户及管理员接口在 OpenAPI 中声明 HTTP Bearer JWT，外部追加单独声明 `ObservationToken`。权限仍在每项请求的服务端处理流程中核验。账户、管理员与令牌路由发生框架请求校验错误时返回固定的 422 详情，异常穿过事务边界并触发回滚。业务拒绝保留对应的机器码。经应用隐私中间件发出的 /api 响应携带 `Cache-Control: private, no-store`，覆盖代理挂载和应用返回的 404、405。部署时还需核对反代或外围错误处理生成的响应。

Android 登录前直接访问已选服务的 `GET /health`。本批登录、刷新及共用该客户端的公开健康检查均关闭跟随重定向和连接重试；部署应当在配置来源直接成功响应健康检查。密码和刷新凭据的 POST 使用单次请求体，服务器响应要求重试时将原结果交回调用方。

首发目标及分批切换以 [D-026](DECISIONS.md#d-026-首发协议手机登记与开发数据) 为准。以下表格描述本批实际挂载地址。

## 如何识别当前入口

首发实例在显式初始化时创建同步协议 5 身份。全部账户、授权、设备、业务同步和素材操作使用 `/api/v2`。健康检查使用 `GET /health`。正式手机先核对管理员提供的 HTTPS 来源、预期实例 UUID 和公开能力，再登录并由本人确认设备登记。

| 操作 | 地址与身份 |
| --- | --- |
| 登录与刷新 | `POST /api/v2/auth/login` 接收 JSON 用户名和密码，`POST /api/v2/auth/refresh` 接收刷新凭据 |
| 查看本人 | 交互 JWT 调用 `GET /api/v2/me`，返回的 `public_id` 是账户公开 UUID |
| 管理账户与设备 | 管理员 JWT 调用 `/api/v2/admin` 下的相应操作，管理目标使用公开 UUID |
| 同步 | 手机核对 `GET /api/v2/system/identity`，按捕获的实例、代次和设备身份调用轮次同步与计时 |
| 集成追加 | 专用凭据调用 `POST /api/v2/integrations/observations`，服务端核对授权、来源、指标与原事件身份 |

手机首次登记使用同一 HTTPS 目的地，经本人确认后提交当前副本头、数值型 `protocol_version=5`、`challenge_contract=1` 和原安装 ID。收到设备回执后还要完成第一次轮次同步。设备回执包含权限版本，较旧的版本或同版本不同权限会被拒绝。登记结果未知时持久保存原目标；用户重试登录及登记时先核对该目标，后台任务没有登记资格。

普通账号管理、管理员操作和受限追加各有独立准入。实例、手机和测试环境的隔离方式及旧地址去向见[首发方案](designs/2026-12-06-protocol5-first-release.md)。

## 数据由谁负责

所有进入账户的事实由服务端独立验证。Android 也要保护离线输入、事实和 outbox 同事务、未知提交恢复、跨账户隔离和展示资格。共享规则用相同的正反例验证。服务端无需重演手机本地的 Keystore、Room 和 UI 发布流程。摘要只能保护已纳入验证的内容。用户是否真的完成练习、测量仪器是否准确，仍取决于来源。

| 入口 | 准入与范围 |
| --- | --- |
| 根、健康与系统身份 | 公开返回服务状态及非秘密身份信息。身份行缺失时返回 503。恢复由独立维护流程完成。 |
| OpenAPI、文档及文档回调 | 仅在 `ENVIRONMENT=development` 时挂载。其他环境可查阅仓库中与部署版本对应的契约。 |
| 登录与刷新 | 分别要求有效账户凭据、有效 refresh JWT。refresh 不能作为 access 使用。 |
| 账户、设备、同步、轮次、计时、恢复预览、外观和文件 | 交互 access JWT。按认证账户、设备、操作和相应协议进一步检查，传输结束仍需重验。 |
| 管理员 | 交互 access JWT 及管理员权限。跨户配置设备、重置密码、停用、列举和撤销令牌依旧属于高权限。禁止跨户签发。 |
| 自动化 | 唯一入口为下述单条指标追加。禁止代发、转授权、拉取账户、结构修改、计时和更换主设备。 |

同账户手机沿用受控应用、OS、Keystore 信任边界，主设备负责协作分工。普通 access JWT 持有者可以在同账户管理设备，设备声明无法证明实体手机在场。v5 的本人主设备切换、编辑开关和撤销必须提交匹配的协议、实例、epoch 头，含旧设备的撤销也检查当前副本。设备列表供登录后发现，按登录主体隔离。离线不获得新服务器权限。禁止将账户 JWT、管理员口令或刷新凭据交给外部集成。

## 外部集成迁移

1. 在部署者提供的可信 HTTPS 来源请求 `GET /api/v2/system/identity`，核对独立取得的预期实例 UUID、数值协议 5 及能力 `dayforge_first_release_v1`，再使用响应中的 `server_instance_id` 和 `sync_epoch`。管理员与指标所属账户分别通过 `POST /api/v2/auth/login` 取得自己的交互 `access_token`。所属账户用自己的 Bearer 凭据请求 `GET /api/v2/me`，取 `public_id` 交给管理员预置。以下示例使用 JSON 请求体，尖括号内的值取自对应响应。
2. 管理员预置后，由所属账户登记同一来源。为这份安装选择一个稳定的 `installation_id`，两次请求保持相同。下例为家用秤；自动化来源在两处都使用 `platform=service`、`device_class=automation`。登记体须显式包含两个 JSON 整数 `protocol_version=5` 和 `challenge_contract=1`。

   ```http
   POST /api/v2/admin/users/<owner_public_id>/devices
   Authorization: Bearer <admin_access_token>
   Content-Type: application/json

   {"installation_id":"household-scale-01","platform":"hardware","device_class":"hardware"}
   ```

   ```http
   POST /api/v2/devices/register
   Authorization: Bearer <owner_access_token>
   X-DayForge-Protocol: 5
   X-DayForge-Server-Instance: <server_instance_id>
   X-DayForge-Sync-Epoch: <sync_epoch>
   Content-Type: application/json

   {"installation_id":"household-scale-01","platform":"hardware","device_class":"hardware","protocol_version":5,"challenge_contract":1}
   ```

   预置返回 201，首次登记返回 200，两次响应的 `device_id` 应相同。硬件与自动化登记保留其来源类别。

3. 本人通过 Android 令牌页或用自己的 Bearer 凭据请求 `GET /api/v2/grants/targets`，选择刚登记的来源和自己的活跃指标。将登记的 `device_id` 与所选指标的 `metric_uuid` 填入以下请求。硬件来源使用 `smart_device`，自动化使用 `automation`，有效期为 1 至 90 天。

   ```http
   POST /api/v2/grants
   Authorization: Bearer <owner_access_token>
   Content-Type: application/json

   {"name":"household-scale","device_id":"<device_id>","metric_uuid":"<metric_uuid>","source_type":"smart_device","expires_in_days":1}
   ```

   签发返回 201，核对 `scope=metric_observation.append`、来源和指标。只有该响应包含一次性展示的 `token`，仅把该值交给集成。签发响应丢失时先核对授权列表，撤销无法确认的授权再重发。
4. 集成以 `Authorization: Token <token>` 调用 `POST /api/v2/integrations/observations`，下例使用单位为 kg 的指标。首次追加返回 200 和 `applied`，原样重试返回 200 和 `already_applied`，操作与记录标识相同。

```json
{
  "external_event_id": "scale-reading-00042",
  "value": "70.125",
  "unit": "kg",
  "occurred_at": "2026-12-01T08:00:00+08:00",
  "timezone": "Asia/Shanghai",
  "local_date": "2026-12-01"
}
```

来源在该设备的整个生命周期内为每件事生成稳定且唯一的外部 ID，包括不同指标。重试原样发送。值使用普通十进制字符串，时间必须带偏移，精度至多微秒，新记录单位须与当前定义一致。仅成功接纳或确认同一历史操作才返回相应状态及标识。连接中断不能推断失败，禁止改 ID 盲重试。恢复后即使重新签发，旧请求的指纹也可能因 epoch 变化而冲突。先由本人核对旧事件和回执，禁止为绕过冲突分配新 ID。保留引发冲突的原始业务输入供本人核对。专用接口不返回历史内容。轮次推送返回 HTTP 200 时也可能有操作被拒，客户端须逐笔检查结果。

5. 本人通过 `GET /api/v2/grants` 核对状态。撤销使用 `DELETE /api/v2/grants/{token_id}`，携带 `X-DayForge-Grant-ID`，值取最近确认的那条记录的 revocation_id。管理员列表及对应撤销路径使用 `/api/v2/admin/users/{user_uuid}/grants` 前缀，账户 UUID 取已确认的目标账户 public_id。撤销成功返回 204。刷新列表确认原授权已移除；此后以原令牌再次提交相同事件返回 401。遇到编号复用时须重新核对，禁止自动改用新行的身份。旧签发和撤销路径均停用，以阻止新客户端在旧服务上误发全权令牌或误删。

授权保存在既有令牌表中，版本化验证信息绑定随机秘密摘要、权限、账户及授权版本、服务器实例、恢复代次、来源设备及能力代次、指标和截止时间，由服务端密钥分域认证。旧裸摘要永远不能通过新入口。禁止记录原始秘密，备份、授权行、诊断和设备标识均需保护。列表中的 active 仅表达当前资格。指标暂停时拒绝，若后续重新满足条件且授权仍有效可再使用，永久停止需撤销令牌。改密、停用后再启用、受控恢复均须重新签发。用户可创建多个明确授权；外部身份无法创建其他令牌。

## 数值与来源

- 新指标值、目标上下限和关联系数必须有限、绝对值小于 10 的 14 次方、十进制语义最多六位小数，并通过 Double 十进制还原及 SQLite 实际存储精度核对。不能只看界面显示位数。服务端和客户端提交边界拒绝有损值。此保证从用户最终确认的数值开始。Android 创建和编辑页可选 0、1、2 位，同步和配置允许 0 至 6 位。部分编辑框按设置过滤普通十进制草稿，显示也可能舍入，展示文字不能用于还原原始输入。[跨端样本](../contracts/validation/metric-values.json)
- 正式协议 5 的 `POST /api/v2/sync/rounds/push` 拒绝歧义 JSON。逐笔检查新写，已持久化的原操作按原指纹和接纳合同恢复。解析前就无法区分的历史别名或重复键需另行对账。目标、测量和系数从实际写入后核对的内容形成回执与变更。验证同账户、同对象、同修订在 ACK、重放、增量、全量和恢复中的业务语义一致。离线核对开发期样本时，按该样本的原合同解释外观字段。
- 名称和单位必须有可见内容且无控制字符。未删除指标含归档状态按精确名称唯一。自动化与智能设备必须有有效外部事件 ID。普通历史记录保留当时单位、IANA 时区与业务日。不能依今天的单位或服务器时区重算旧记录。生产来源优先使用双方支持的规范地区名或 UTC，特殊别名和时区规则差异须跨设备验收。
- 对已有指标数值进行新修订、删除或复用时，按账户、对象和修订核对原始快照与当前存储值，三方合并还检查所用基线。当前修订缺少快照、数值证据矛盾或无法无损表示时，逐项拒绝并返回 `METRIC_HISTORY_INVALID`。若仅缺少历史合并基线，沿用 `BASE_SNAPSHOT_UNAVAILABLE` 冲突。重复创建已存在的测量也要先核验，避免通过冲突应答发布不同数值。保留本地队列和原回执，先盘点对账。无法靠换操作 ID、重复同步或单纯重新签发授权消除历史差异。精确重放仍使用历史回执，读取和恢复已有坏版本并不会因此自动修正。
- 合同不代表每个领域所有规则已等价。特别保留历史撤销、时区、结构合并及旧请求的明确边界，见专项报告。

## 切换与恢复顺序

1. 盘点现有自动化和客户端版本，暂停外部写入，保留待同步队列、未知提交身份、受保护的数据库和素材一致备份。单独保存受信的撤销、停用和密码变更记录。先在隔离副本做[历史盘点](designs/2026-12-05-metric-repair.md)。
2. 确认生产环境名及密钥。仅 `ENVIRONMENT=development` 允许开发默认密钥。直接启动时省略环境名仍默认 development，部署时必须显式配置 production。其他名称（包括拼错的生产环境名）也执行强密钥检查。生产 HMAC 算法限 HS256、HS384、HS512，密钥分别至少 32、48、64 字节，由密码学随机源生成；长度检查无法验证随机性。旧短密钥和示例密钥需先轮换，轮换后重新登录和签发。禁用默认开发配置。对外使用受信 TLS，封闭直连端口，代理限制登录频率、请求大小、并发与文档访问，不记录授权头、密码、正文或令牌响应。
3. 先切服务端，再升级手机及脚本。隔离仍可识别旧全权凭据的实例，禁止新旧混跑、代理回落、直接回滚旧二进制。旧版 Android 令牌界面和自动化会不兼容。检查新旧凭据矩阵、拒绝后无意外事实、回执重放和两种恢复，再开放访问。
4. 物理或逻辑恢复必须走正式工具轮换 epoch。备份能恢复历史密码哈希、角色、启用状态和设备配置。**重新开放前**对照独立记录恢复撤销、停用、角色和设备策略，重置受影响的口令。缺少可信变更清单时全员重置并人工复核权限。旧 JWT 和机器令牌失效不能替代这一步。尚无整库回滚的外部锚点。
5. 不确定时停止外部录入并保留证据。回退也须隔离流量、轮换秘密、清除可被旧实现接受的授权并重新核验。仅轮换 JWT 密钥不能废止旧二进制接受的历史裸摘要。
