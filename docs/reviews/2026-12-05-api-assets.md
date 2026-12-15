# 外观、图标和素材接口安全审查

审查基线为 `fe2e5819`。以下描述更新前的实现。测试仅使用隔离合成账户，不代表部署中的 v5 已启用。

## 接口与权限

[路由](../../backend/src/v2/asset_router.py#L348)在 `/api/v2/appearance` 下登记十项操作。均要求认证、服务器和设备 v5 声明、当前实例和恢复代次。[账户与设备能力](../../backend/src/v2/asset_access.py)由认证账户推导，读要求 sync.read，写要求 structure.write。路径与声明不匹配应拒绝。

| 路径 | GET | PUT |
| --- | --- | --- |
| assets/{asset_id} | 本账户元数据与就绪提示 | 声明不可变素材，预留配额 |
| packs/{pack_id}/versions/{revision} | 本账户精确版本 | 成员必须与本账户声明一致 |
| assets/{asset_id}/content/{variant} | 验证字节再下载 | 验证、安装、登记就绪 |
| default-pack | 当前默认与调用设备角色 | 另需主编辑设备、预期版本、成员描述及就绪登记 |
| quota | 包括未完成上传 | 无 |
| catalog | 独立连续序列，冻结分页上界 | 无 |

[默认包](../../backend/src/v2/asset_default_pack.py#L119)的就绪检查读取数据库，文件实况由下载重验。相同目标的紧邻版本重试表达状态已满足，不能证明哪个操作者写入。保留 Android 本机显式选择。对象图标另走普通业务写入，[引用检查](../../backend/src/v2/object_appearance.py#L56)核对所属账户和用途。指标追加凭据不应具备这些写权限。

## 发现与整改

1. **高优先级，凭据边界。** 基线接受账户级 API Token，知道同账户主设备 ID 后可声明其身份。当前能力检查依赖登记信息，不证明实体持有。限定用途的外部凭据应默认拒绝以上全部接口，包括[路由预检和元数据鉴权](../../backend/src/v2/asset_router.py#L221)、[传输期间复核](../../backend/src/v2/asset_transfers.py#L65)，不能只改普通 FastAPI 依赖。若未来要证明手机身份需另行设计持钥证明。
2. **中优先级，可用性。** [安装异常](../../backend/src/v2/asset_runtime.py#L179)统一关闭实例的素材字节通道并启动恢复。已在迁移 SQLite 和实际 ASGI 生命周期中用 JWT、API Token 各复现一次。两个账户先分别声明素材，乙成功上传并读取。仅用事件屏障暂停下一轮 recover，甲上传等长错误字节被拒 422，此时乙原有内容 GET 返回 503，元数据仍 200。释放屏障、等恢复完成后乙重新读到正确字节。未见跨账户内容泄漏，未测实际阻塞时长。建议将能证明未进入任何磁盘变更的拒绝与安装结果不明分开，加入按主体限流。取消、提交不明或存在日志时保留关闭与完整恢复，禁止猜测清理。
3. **容量与运维。** [服务端默认配额](../../backend/src/v2/asset_models.py#L36)与 [Android 硬上限](../../android/app/src/main/java/com/dayforge/data/appearance/AccountIconRepository.kt#L669)相符。服务端若人工增额，客户端仍限制 1000 素材、256 MiB 字节、8 MiB 元数据、32768 包及 33768 条目录。应先协调提升和迁移验收。素材声明预留后不能经普通 API 释放，需监控长期 pending；不得按年龄直接删除。下载已设置 private/no-store 和 nosniff，实测元数据 GET 未携带 Cache-Control，建议代理禁缓存全部账户响应，并避免记录带设备、实例和 epoch 的完整 URL。未证实存在代理泄露。
4. **恢复。** [原部署约定](../DEPLOYMENT.md)允许恢复历史 Token，备份后撤销的凭据可能复活。新授权必须绑定账户代次、实例与恢复 epoch，恢复后拒绝所有旧凭据。禁止回退旧二进制并载入仍可用的旧凭据。需同时演练物理、逻辑恢复与新凭据重发。

## 保留的防护与验证范围

- [请求边界](../../backend/src/v2/asset_http_input.py)限制 JSON 为 1 MiB、深度 16、重复键、非有限数、压缩与实际流长度。主体 30 秒、请求 45 秒，元数据与字节各有并发限制。初始认证早于并发准入，共享单实例仍需网关限制请求头、连接和速率。
- 图片单边不超过 1024，PNG 2 MiB、SVG 512 KiB。保留[专用格式检查](../../backend/src/appearance)、摘要与长度核验。Android [传输](../../android/app/src/main/java/com/dayforge/data/appearance/AccountIconHttp.kt#L103)禁重定向，限定响应与摘要，下载后还需设备侧安全解码和账户资格复核。材料格式的所有跨平台边界未穷举。
- [文件安装](../../backend/src/storage/asset_files.py#L215)按账户和摘要寻址，隔离私有目录，拒绝符号链接，先持久化安装意图和字节。文件 I/O 两侧新鲜验证，数据库提交后才给收据。[备份与恢复](../ASSET_STORAGE.md)为停写维护 CLI，需核对清单、账户、档案预算、图片与引用，保留不明状态和恢复代次轮换。素材根和备份应保存在受控文件系统内。未评估已攻陷宿主或管理员。
- 基线定向 pytest 使用警告预算，asset_production_http、default_icon_pack、asset_authentication、asset_transfers、asset_catalog、object_appearance、physical_asset_backup、logical_asset_archive 八个完整模块共 356 项通过，另两项隔离反例得到上述观察。该数字不覆盖后续修改。Android 仅静态核对，未执行真机、代理、真实 NAS 或容器验收。

## 本分支变更后的复核范围

- 通用认证现在只接纳当前会话的 access JWT。外观预检、元数据事务与字节传输前后复核共用这一规则。OpenAPI 同步移除外观专用 Token 安全声明。旧版全权 Token 和新版单指标追加凭据均无权访问这十项操作。
- 原来把 JWT 与全权 Token 同时作为成功路径的外观用例，保留 JWT 的文件恢复、撤销、取消、真实事务结束及回执失败断言。Token 转为覆盖全部十项入口拒绝，见 [旧凭据回归](../../backend/tests/test_asset_production_http.py)和[受限凭据回归](../../backend/tests/tokens/test_observation_grants.py)。使用时间只能在专用追加事务成功后持久化，该文件另测到期、撤销、重发与提交失败。故新旧测试总数不可直接比较。
- 这一改动缩小了触发全实例素材恢复的人群。有正常结构写权限的 JWT 仍能触发上述可用性反例。设备声明、容量协调、代理隔离和真机兼容性仍需分别验收。
- 本分支定向复跑覆盖完整 `tests/tokens/`、`test_auth_type_boundaries.py`、`test_asset_{authentication,http_boundary,production_http,transfers,runtime}.py`、`test_python_types.py`、`test_account_time.py`，317 项通过，81.40 秒，警告预算观察值为零。该批包含管理端与本人旧撤销身份遇到 SQLite 行号复用时的拒绝反例。独立复审若继续修改需按最终差异复测。
