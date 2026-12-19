<!-- 宣传资料，仅供展示，不可当作标志或标志组合使用 -->
<picture>
  <source media="(max-width: 640px) and (prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/XiaTian-X/xia-logo/main/dayforge/latest/dayforge-card-narrow-dark-latest.svg">
  <source media="(max-width: 640px)" srcset="https://raw.githubusercontent.com/XiaTian-X/xia-logo/main/dayforge/latest/dayforge-card-narrow-latest.svg">
  <source media="(prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/XiaTian-X/xia-logo/main/dayforge/latest/dayforge-card-dark-latest.svg">
  <img src="https://raw.githubusercontent.com/XiaTian-X/xia-logo/main/dayforge/latest/dayforge-card-latest.svg" alt="习以成常 DayForge 宣传图" width="100%">
</picture>

<a name="dayforge"></a>

# 习以成常 DayForge

你可以在 Android 上管理习惯与目标，记录日常进展，将数据同步到家中的服务器或 NAS。

**项目处于首发准备阶段。** [查看验收进度](#发布与迁移)

[主要功能](#主要功能) · [部署家庭服务](#家庭自托管) · [登记手机](#登记手机) · [开始开发](#开始开发) · [仓库结构](#仓库结构) · [设计与接口](#设计与接口)

## 主要功能

- 把目标拆成多个习惯，每个习惯都可以按天、周、月或自定义间隔重复。
- 写完日记后**打卡**，每喝一杯水就**计数**一次，阅读时开启**计时**。
- 查看完成日历和连续天数，跟踪阅读页数等关联指标的变化趋势。

## 家庭自托管

### 部署家庭服务

首次正式部署需要独立的新数据库。请保留原有开发环境和测试数据，另行准备数据目录与备份目录。

家庭管理员可参照[部署、备份与恢复指南](docs/DEPLOYMENT.md)，在获准使用的服务器或 NAS 上[初始化服务](docs/DEPLOYMENT.md#首次创建和日常启动)。保存初始化返回的实例 UUID，供手机登记时核对。

### 登记手机

正式客户端使用[独立的 Android 应用空间](docs/DEPLOYMENT.md#android-安装空间)，可与开发版并存。安装后，向家庭管理员领取个人账户的用户名和密码、手机可访问的可信 HTTPS 地址和服务器实例 UUID。

按[家庭手机设置](docs/DEPLOYMENT.md#家庭手机设置)填写连接信息，登录并确认「登记此手机」。首次同步成功后即可打开账户。只要登录会话和本地副本仍然有效，就可以离线重开应用，联网后再同步。

## 开始开发

先阅读[仓库规则](AGENTS.md)，再按改动范围查看 [Android 规则](android/AGENTS.md)或[后端规则](backend/AGENTS.md)。

基础检查需要 Git、Bash 和 `python3`。建议使用与后端一致的 Python 3.12。克隆仓库后，在根目录运行以下命令。

```bash
./tools/verify root
```

这条命令会检查 Git 差异、运行仓库工具的单元测试，并核对文件跟踪与忽略规则。全部通过时退出码为 `0`。

修改客户端或后端前，请阅读[开发规范](docs/DEVELOPMENT.md)，准备[本地工具](docs/DEVELOPMENT.md#本地工具发现)，再按[测试规范](docs/TESTING.md#按风险选择验证范围)选择验证范围。Android 测试需要已连接并授权的真机。

## 仓库结构

| 目录 | 内容 |
| --- | --- |
| [`android/`](android/) | Android 客户端，提供习惯、目标和指标管理界面 |
| [`backend/`](backend/) | FastAPI 后端，使用 SQLite 存储数据，负责账户隔离、同步和冲突处理 |
| [`contracts/`](contracts/) | OpenAPI 定义与前后端共用的协议测试样例 |
| [`tools/`](tools/) | 构建、测试与仓库检查脚本 |
| [`docs/`](docs/) | 架构、设计、开发与运维文档 |

## 设计与接口

- [文档导航](docs/README.md) · [设计决策](docs/DECISIONS.md) · [验收与历史归档](docs/reviews/README.md)
- [系统架构](docs/ARCHITECTURE.md) · [同步协议](docs/SYNC_PROTOCOL.md) · [HTTP 接口、令牌权限与升级](docs/API_SECURITY.md)
- [Android 界面设计与功能基线](docs/DESIGN.md) · [一次性事项与外观契约](docs/APPEARANCE_CONTRACT.md)

## 发布与迁移

首发验收进度见[首发业务验收记录](docs/reviews/2026-12-06-first-release-business-gates.md)。2026 年 9 月迁入单仓库、建立开发基线的过程见[历史迁移记录](MIGRATION.md)。

## 宣传图说明

页首[宣传图](https://github.com/XiaTian-X/xia-logo#brand-dayforge)仅供展示，不可用作标志或标志组合。图样与宣传资料的使用范围见[素材库使用声明](https://github.com/XiaTian-X/xia-logo#yinxia-usage-notice)。
