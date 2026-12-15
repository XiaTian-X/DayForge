# DayForge

DayForge 是面向家庭自托管场景的习惯与目标管理系统。Android 是当前主要终端，后端负责账户隔离、同步协调、冲突处理和数据持久化。

首次在手机上连接家庭 NAS，可按[家庭手机设置](docs/DEPLOYMENT.md#家庭手机设置)完成登记、首次同步，并了解离线重开的条件。

当前仓库是从旧的多仓库结构迁移而来的模块化单仓库。现阶段包含：

- `android/`：Android 客户端。
- `backend/`：FastAPI 后端和 SQLite 存储。
- `docs/`：长期有效的架构、同步、开发、测试和部署规范。

## 开始开发

开始任何修改前先阅读 [AGENTS.md](AGENTS.md) 和相关模块内的 `AGENTS.md`。

完整环境与命令见：

- [开发规范](docs/DEVELOPMENT.md)
- [测试规范](docs/TESTING.md)
- [系统架构](docs/ARCHITECTURE.md)
- [Android UI/UX 重构交接与功能基线](docs/DESIGN.md)
- [一次性事项与外观目标契约（分阶段启用）](docs/APPEARANCE_CONTRACT.md)
- [HTTP 接口、令牌权限与升级](docs/API_SECURITY.md)
- [同步协议](docs/SYNC_PROTOCOL.md)
- [部署与恢复](docs/DEPLOYMENT.md)

首次正式安装使用独立的新库和新的 Android 应用空间。现有开发环境和测试数据保留在原处。具体步骤见[部署指南](docs/DEPLOYMENT.md)，验收进度见[首发业务验收记录](docs/reviews/2026-12-06-first-release-business-gates.md)。2026 年 9 月旧仓库建立开发基线的经过见[历史迁移记录](MIGRATION.md)。
