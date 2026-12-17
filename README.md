<!-- 宣传资料，仅供展示，不可当作标志或标志组合使用 -->
<picture>
  <source media="(max-width: 640px) and (prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/XiaTian-X/xia-logo/main/dayforge/latest/dayforge-card-narrow-dark-latest.svg">
  <source media="(max-width: 640px)" srcset="https://raw.githubusercontent.com/XiaTian-X/xia-logo/main/dayforge/latest/dayforge-card-narrow-latest.svg">
  <source media="(prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/XiaTian-X/xia-logo/main/dayforge/latest/dayforge-card-dark-latest.svg">
  <img src="https://raw.githubusercontent.com/XiaTian-X/xia-logo/main/dayforge/latest/dayforge-card-latest.svg" alt="习以成常 DayForge 宣传图" width="100%">
</picture>

# DayForge

「习以成常」是一款支持家庭自托管的习惯与目标管理应用。你可以在 Android 设备上记录日常进展，将数据同步到家中的服务器或 NAS。

## 主要功能

- 把目标拆成多个习惯，每个习惯都可以按天、周、月或自定义间隔重复。
- 写完日记后**打卡**，每喝一杯水就**计数**一次，阅读时开启**计时**。
- 查看完成日历和连续天数，跟踪阅读页数等关联指标的变化趋势。

## 家庭自托管

1. 按[部署、备份与恢复指南](docs/DEPLOYMENT.md)在家庭服务器或 NAS 上部署服务。首次正式安装使用独立的新数据库和新的 Android 应用空间，现有开发环境和测试数据保留在原处。
2. 按[家庭手机设置](docs/DEPLOYMENT.md#家庭手机设置)登记手机并完成首次同步。只要当前登录会话和本地副本仍然有效，就可以离线重新打开应用，联网后再同步。

## 仓库结构

| 目录 | 内容 |
| --- | --- |
| [`android/`](android/) | Android 客户端，提供习惯、目标和指标管理界面 |
| [`backend/`](backend/) | FastAPI 后端，使用 SQLite 存储数据，负责账户隔离、同步和冲突处理 |
| [`contracts/`](contracts/) | OpenAPI 定义与前后端共用的协议测试样例 |
| [`tools/`](tools/) | 构建、测试与仓库检查脚本 |
| [`docs/`](docs/) | 架构、设计、开发与运维文档 |

## 开始开发

1. 先阅读[仓库规则](AGENTS.md)，再按改动范围查看 [Android 规则](android/AGENTS.md)或[后端规则](backend/AGENTS.md)。
2. 按[开发规范](docs/DEVELOPMENT.md)配置本地环境，参照[测试规范](docs/TESTING.md)选择验证范围。
3. 在仓库根目录运行 `./tools/verify root` 做基础检查，再运行受影响模块的测试。

## 设计与接口

- [系统架构](docs/ARCHITECTURE.md) · [同步协议](docs/SYNC_PROTOCOL.md) · [HTTP 接口、令牌权限与升级](docs/API_SECURITY.md)
- [Android 界面设计与功能基线](docs/DESIGN.md) · [一次性事项与外观契约](docs/APPEARANCE_CONTRACT.md)

## 发布与迁移

首发验收进度见[首发业务验收记录](docs/reviews/2026-12-06-first-release-business-gates.md)。2026 年 9 月迁入单仓库、建立开发基线的过程见[历史迁移记录](MIGRATION.md)。
