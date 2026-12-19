# DayForge 文档导航

[项目首页](../README.md) · [开发规范](DEVELOPMENT.md) · [测试规范](TESTING.md) · [部署与恢复](DEPLOYMENT.md)

## 按任务查找

| 我要做什么 | 从哪里开始 | 需要进一步核对时 |
| --- | --- | --- |
| 接手任务、开分支、提 PR | [开发流程](DEVELOPMENT.md#分支与任务) | [仓库规则](../AGENTS.md) · [Android](../android/AGENTS.md) · [后端](../backend/AGENTS.md) |
| 修改习惯、目标、指标或界面 | [界面与功能基线](DESIGN.md) | [架构与数据边界](ARCHITECTURE.md) · [设计决策](DECISIONS.md) |
| 修改同步、认证或 API | [同步协议](SYNC_PROTOCOL.md#当前基线) · [接口权限](API_SECURITY.md) | [共享契约](../contracts/) · [跨端验证](testing/integration.md) |
| 修改主题、图标或素材 | [外观契约](APPEARANCE_CONTRACT.md) · [素材存储](ASSET_STORAGE.md) | [PNG 规则](PNG_PROFILE.md) · [SVG 规则](SVG_PROFILE.md) |
| 选择本次验证范围 | [风险矩阵](TESTING.md#按风险选择验证范围) | [Android](testing/android.md) · [后端](testing/backend.md) · [专项入口](TESTING.md#专项入口) |
| 排查进程死亡、双机或恢复 | [真实进程与双机](PROCESS_RECOVERY_TESTING.md) | [恢复和容器](testing/recovery.md) · [设备与网络人工验收](testing/manual.md) |
| 安装、升级或恢复家庭服务 | [部署指南](DEPLOYMENT.md) | [首发决策](DECISIONS.md#d-026-首发协议手机登记与开发数据) · [首发与待验事项](reviews/README.md) |

## 如何判断一份记录是否仍然适用

- 本目录的主题文档说明现行约束，测试命令和验收范围从[测试规范](TESTING.md)进入。执行前核对目标提交、模块规则和实际配置。发现冲突时先查明适用范围。
- [设计方案](designs/)保留目标和取舍。判断功能是否可用时，核对对应的生产入口、[决策](DECISIONS.md)和验收结果。
- [验收与归档索引](reviews/README.md)区分原始失败、后续复测和未验项。历史报告仅说明当时的候选、环境及覆盖范围。查找早期迭代时，可按固定提交离线读取。

修改现行行为时，同步更新对应主题和验证入口。提交前从仓库根运行 `./tools/verify root`。文档链接可用 `python3 tools/check_docs.py` 单独离线检查，外部链接和操作结果仍需另行核对。
