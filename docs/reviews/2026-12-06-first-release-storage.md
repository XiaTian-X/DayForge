# 首发 SQLite 安装、启动和恢复验证

2026-12-06 在 `99a0b4b9` 基线的隔离工作树中验证。使用仓库锁定的 Python 环境、临时 SQLite 文件、回环 HTTP 与临时假 Docker 可执行文件。以下记录对应首发存储纵切。

| 完整测试类或文件 | 结果 | 覆盖边界 |
| --- | --- | --- |
| `test_first_release.py`、`test_admin_auto_creation.py`、`test_database_lifecycle.py`、`test_maintenance_scripts.py` | 88 项通过 | 并发真实 CLI 安装只产生一个身份，显式初始化，管理员一次引导，错库、错素材、伪装旧库、失效 epoch、数据库消失、提交中断、实例租约互斥，恢复后的停机与配置交接 |
| `test_logical_archive.py`、`test_sqlite_maintenance.py`、`test_physical_asset_backup.py`、`test_v5_preflight.py`、`test_asset_root.py`、`test_env_config.py`、`test_config.py` | 144 项通过 | 恢复数据与来源、历史离线负例、不可变素材、活动计时、路径和部署配置 |
| `test_asset_production_http.py` | 80 项通过 | 真实 HTTP 素材请求、恢复和取消；ASGI 故障注入用例单独提供数据库和素材工作池，真实 TCP 用例经过正式启动 |
| `mypy src`、改动范围 Ruff、`git diff --check` | 通过 | mypy 检查 119 个源文件 |

正常服务仅打开经过显式初始化或受控恢复的 SQLite 库。卷外预期 UUID 和 epoch、数据库格式、schema 与配对素材根共同决定能否就绪。旧测试库保持原样。物理备份和正式逻辑格式 5 经过来源与目标检查，恢复保留实例 UUID，轮换 epoch。运维脚本验证业务内容和新身份后保持服务停止，等待管理员更新卷外配置。SQLite 只读事务包含已提交 WAL，可能协调 SQLite 的 WAL/SHM 侧文件。

这些定向批次没有运行完整后端套件、发布镜像或 NAS 故障演练。实际 Docker 文件系统、非 root 命名卷、两种 CI 架构和真实 NAS 断电恢复仍需分别取证。完整在线路由退役、Android 可信登记与整链验收属于发布前的其他门禁；阶段分支暂不用于部署或替换现有环境。

## 恢复期间的 SQLite 目标排他

初审发现，只锁素材标记允许维护者为同一个数据库路径提供另一份合法素材根。修订后每个数据库目标在其父目录的 `.dayforge-db-targets` 中持有独占文件锁，锁文件名称与数据库名称保持相同的文件系统大小写规则。每份独立准备的素材根拥有自己的配对标识，数据库目标同时绑定实例和这份根。启动、创建及正式恢复先锁数据库目标，再协调素材。旧快照回填也须取得目标锁，并拒绝首发库。

真实回环 Uvicorn 作为独立运行进程，在有已提交 WAL 的新库上验证了以下结果。

- 服务仍在运行时，分别用原素材根和另一个同实例合法素材根发起物理恢复、逻辑导入，四种组合均被拒。数据库、WAL、epoch、两份素材目录和目标配对未改变。旧回填也被拒。
- 停止服务后，以不匹配的同实例素材根恢复原目标仍被拒；独立数据库目标和独立素材根可以在原服务在线时成功恢复。两个独立数据库目标可以分别取锁，并发写同一素材根仍需遵守原有排他。
- 原子替换数据库 inode 后，另一维护者仍无法取得原路径的锁。未来归档格式、旧归档冒充首发以及已绑定目标的缺失／损坏继续分别处理。

包含上述反例、两种真实产品恢复、账户 UUID 重排及现有存储回归的 11 文件批次通过 135 项。单独执行旧回填、归档版本及并发门禁的四文件扩展批次通过 63 项，与前一批存在重叠。独立复审核对了首次安装、服务生命周期、物理恢复、逻辑导入及旧快照回填在访问目标前的锁顺序，并确认此次竞态的修复。NAS 文件系统持锁、断电和真实部署仍需目标环境的独立验收。

## 固定候选的恢复点与可写时间

2026-12-06 在固定提交 `57eb7f73a3974c59ed367a1f6323cad2420f7fb3` 上分别执行一次 SQLite 物理恢复和格式 5 逻辑恢复。两次均在同一台 macOS 主机上，从各自的空目录显式初始化正式实例，通过独立 Uvicorn 进程的回环 HTTP 提交合成数据。源服务停止后制作备份，再启动源服务，提交一笔标记并确认可以读到，随后再次停服。每次恢复都使用新数据库路径、新配对素材目录、原实例 UUID 和原签名密钥。

| 实测恢复点（2026-12-06，UTC） | 备份保留的最后一笔业务提交 | 备份后标记提交 | 开始停服 | 最后保留提交距停服 |
| --- | --- | --- | --- | ---: |
| 物理恢复 | 06:19:10.610348 | 06:19:12.370503 | 06:19:12.442952 | 1.833 秒 |
| 逻辑恢复 | 06:19:16.420441 | 06:19:18.529653 | 06:19:18.722913 | 2.302 秒 |

| 从开始停服累计计时 | 恢复接口返回 | 新服务通过健康与实例校验 | 重新登录后首笔业务写入获接纳 |
| --- | ---: | ---: | ---: |
| 物理恢复 | 0.251 秒 | 1.044 秒 | 1.440 秒 |
| 逻辑恢复 | 0.369 秒 | 1.154 秒 | 1.495 秒 |

恢复点取源库普通操作和计时命令已接纳回执的最后一个 `completed_at`。耗时由单调时钟从第二次停服前开始，包含源进程退出、目标准备和恢复；逻辑路径还包含空目标的 Alembic 迁移。两次恢复后的回执均与备份时逐行一致，保留 7 笔普通业务操作和 4 条计时命令。轮次快照的 5 类业务实体、出生轮次和检查点一致，唯一计时完成事实及分日合计均为 60,000 毫秒。各有 1 笔备份后确认的标记落在恢复点之外。恢复后实例 UUID、公开账户 UUID 和原安装的设备 ID 稳定，epoch 已轮换，旧访问令牌返回 401。新命令首次返回 `applied`，相同命令重发返回 `already_applied`，只新增 1 份回执。

| 实际演练步骤 | 仓库实现与对照 |
| --- | --- |
| 正式初始化、同密钥启动前后两个服务、写入及回读基线和备份后标记 | `initialize_instance`、`isolated_server`、`http_probe("seed")` 和 `http_probe("mutate")`；两次均使用同一份冻结请求样本。[首发初始化](../../backend/src/storage/first_release.py) · [回环服务](../../backend/tests/test_jwt_runtime_server.py) · [业务探针](../../tools/verify_container.py) · [请求样本](../../contracts/next/first-release-journey.json) |
| 从选定备份恢复至新目标，重新登记同一安装并核对读写 | 物理路径使用 `create_backup` 和 `restore_backup`。逻辑路径使用 `export_archive`、迁移空库和 `import_archive`。两者均通过 `create_restore_asset_root` 准备新素材根；计时样本引用内置角色图标。[物理入口](../../backend/src/storage/sqlite_maintenance.py) · [逻辑入口](../../backend/src/storage/logical_archive.py) · [完整业务恢复对照](../../backend/tests/test_product_restore_http.py) |

本次在隔离临时目录运行 `<固定工作树>/backend/.venv/bin/python -B rehearsal.py <固定工作树>`，退出码为 0。临时驱动 `rehearsal.py` 的 SHA-256 为 `85798a7233fc55dc8841f0197f82532164389ff3e8ca347ca7a3112c0e929bf2`，计时与断言结果 `evidence.json` 的 SHA-256 为 `d03a7b588398804d1f2997f1e74a5cd1a943b20cfb2a35e3b4677d046e79ba32`。临时数据库与素材目录已清理。仓库中另有持续运行的物理和逻辑完整测试，可从 `backend/` 用 `uv run --frozen python -m pytest tests/test_product_restore_http.py` 复验账户隔离、指标、计时、实际素材字节、恢复后重放及继续写入。先前固定后端完整门禁的这两例分别通过，用时 37.047 秒和 37.747 秒，计入了整个测试场景。[完整后端门禁](2026-12-06-first-release-business-gates.md#首发服务端完整门禁)

同一候选的 GitHub 原生 amd64、arm64 容器作业均通过，覆盖镜像启动、同步、失败升级及卷内备份恢复。上述计时仅对应一次小数据集、同宿主独立目录和受控停服。独立故障域中的备份保存与转移、NAS 断电和停写切换、目标数据量下的恢复点及服务恢复时限仍待部署验收。[amd64 作业](https://github.com/XiaTian-X/DayForge/actions/runs/47616551486/job/145977884373) · [arm64 作业](https://github.com/XiaTian-X/DayForge/actions/runs/47616551486/job/145977884093) · [首发验收要求](../designs/2026-12-06-protocol5-first-release.md#分批实施与业务等价验收)

## 同一图标包的下载字节与恢复后读取权限

2026-12-06 在固定候选 `57eb7f73` 的 macOS 主机上，以临时夹具扩展 `tests/test_product_restore_http.py`。保留原用例的全部断言，并通过真实回环 HTTP 在首次下载与恢复后的下载之间直接比较。每次先停源服务，从备份恢复到独立数据库和素材目录，再以原签名密钥启动新服务。物理恢复和格式 5 逻辑恢复均通过，两个完整用例分别耗时 7.311 秒和 7.511 秒。[产品恢复用例](../../backend/tests/test_product_restore_http.py) · [图标包与内容接口](../../backend/src/v2/asset_router.py)

两位已登记用户各自上传同一公开素材 ID 和图标包 ID，交换通用素材的明暗内容。分别以主编辑设备将账户默认包选为第 2 版和第 1 版。源端与恢复端均先读取账户默认选择，再按返回的版本获取图标包清单，解析习惯、目标、指标和任务角色，下载三个已声明变体。恢复后两账户的默认选择版本号仍为 1，均指向各自原选的图标包版本。六个下载分别与该账户的源端响应、上传样本和清单声明核对，响应体、长度、SHA-256 和媒体类型全部一致。

| 账户与默认图标包 | 通用角色浅色 | 通用角色深色 | 任务角色浅色 |
| --- | --- | --- | --- |
| 账户 A，第 2 版 | SVG，60 字节 | PNG，70 字节 | SVG，60 字节 |
| 账户 B，第 1 版 | PNG，70 字节 | SVG，60 字节 | SVG，60 字节 |

PNG 的 SHA-256 为 `4ff6ab670a58c14270e034e2090d9a432caa263a14e0a25785386b0c12f880b5`，SVG 为 `36c323c2f58956eab58e96b584de2759756a3f0402e440a440343d7e5211b796`。成功下载均返回 `Cache-Control: private, no-store` 和 `X-Content-Type-Options: nosniff`。两种恢复中，两位用户各自用恢复前的访问令牌配合**当前**实例、epoch 和设备 ID 读取自己的清单及三个变体，四个请求均为 401。第三位用户正常登录并登记自己的设备，读取上述公开包 ID 的两个版本及通用素材的明暗变体，四个请求均为 404。已声明但尚未上传的素材在源端和恢复端均返回 409，错误码为 `ASSET_CONTENT_PENDING`。[PNG 样本](../../contracts/next/png.json) · [SVG 样本](../../backend/tests/asset_file_fixtures.py)

此次定向命令为 `python -B -m pytest -p pack_probe -p no:cacheprovider -o addopts= -q --basetemp=<临时目录> --junitxml=<报告> tests/test_product_restore_http.py`，使用固定候选的锁定环境。临时插件保留原 `stored_bytes` 检查，并在其返回后增加默认包选择、按清单读取、摘要和权限核对，在第三账户重新登记后增加 404 核对。物理与逻辑各自的脱敏结果文件 SHA-256 同为 `08695ee22c107c7752e8eeeb70ca52247a6e7d6e8a55e4de42145868b1e0154b`，JUnit 报告为 `df5bfd2d0995148f216ef2e0e43f8705b3dd81b5fc29e436179602cf42ce3113`。容器作业验证镜像内 PNG 解码和卷内业务恢复，上一节的计时数据使用内置角色。此次补测覆盖服务端 HTTP 权限和素材字节；镜像内同包双格式恢复、Android 设备恢复后的双格式显示及 NAS 断电恢复仍待各自环境验收。[容器探针](../../tools/verify_container.py) · [Android 恢复用例](../../android/app/src/androidTest/java/com/dayforge/data/repository/RealBackendReplicaRecoveryJointTest.kt)
