# 验收记录与历史归档

[文档导航](../README.md) · [当前验收规则](../TESTING.md#验收表述) · [人工验收清单](../testing/manual.md)

## 首发候选与待验事项

| 要核对的结果 | 证据和适用边界 |
| --- | --- |
| 首发业务、存储与恢复 | [跨端业务矩阵](2026-12-06-first-release-business-gates.md) · [存储核验](2026-12-06-first-release-storage.md) · [重构验收](refactor-verification.md) · [公开摘要](evidence/refactor-public-summaries/rounds731-738.json)。按各报告的提交、构建与设备复核 |
| 真机完整复测 | [K60 Ultra 候选 `c03cd88a`](2026-12-15-k60-full-recheck.md) 共 6,140 项，6,134 通过、6 失败。原轮不通过。结构因果链、恢复界面和分屏的后续定向结果单列，不能拼成一次全量通过 |
| 之前的失败与续验 | [首片分诊](2026-12-12-k60-shard-one-triage.md) · [定向复核](2026-12-12-first-release-followup.md) · [前一候选](2026-12-13-k60-candidate-acceptance.md) · [第二片](2026-12-13-k60-second-shard.md) · [第三片](2026-12-13-k60-third-shard.md) |
| 机器凭据与交互授权 | [权限矩阵](2026-12-05-api-security.md) · [认证](2026-12-05-api-auth.md) · [业务](2026-12-05-api-domain.md) · [素材](2026-12-05-api-assets.md)。以[现行接口权限](../API_SECURITY.md)核对旧样本 |
| 打卡伙伴 | [方案复核](2026-11-30-companion-plan-review.md) · [验收矩阵](2026-11-30-companion-acceptance-matrix.md) · [交付记录](2026-11-30-companion-delivery.md) · [恢复](2026-12-04-companion-recovery.md) · [姿势](2026-12-05-companion-pose.md)。按原阶段使用 |
| 真实环境 | [人工验收 #157](https://github.com/XiaTian-X/DayForge/issues/157) · [首发 #416](https://github.com/XiaTian-X/DayForge/issues/416) · [部署 #22](https://github.com/XiaTian-X/DayForge/issues/22)。正式签名、桌面小组件、目标 NAS、独立故障域恢复及外网需各自的交付证据 |

计时正确性和设备验收另见 [#21](https://github.com/XiaTian-X/DayForge/issues/21)，重启挑战的事实保留另见 [#332](https://github.com/XiaTian-X/DayForge/issues/332)。

## 早期记录

以下链接固定在整理前的[仓库快照](https://github.com/XiaTian-X/DayForge/tree/a864a791210835ceb720a3c371b567abc8173570/docs/reviews)。原报告中的状态、分支、授权和旧时限仅适用于当时那一轮。原始失败、复测和未验项保持原判。

| 时间与主题 | 回查入口 |
| --- | --- |
| 2026 年 9 月真机迁移与回归 | [迁移总账](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/reviews/2026-09-20-device-migration-status.md) · [首次验收](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/reviews/2026-09-20-test-confidence-final.md) · [独立复审发现的漏检与修补](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/reviews/2026-09-20-test-confidence-followup.md) |
| 9 月数据库、契约、素材与界面 | [Room 兼容](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/reviews/2026-09-21-room-compatibility.md) · [协议契约](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/reviews/2026-09-23-next-api-contract.md) · [素材](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/reviews/2026-09-23-account-asset-storage.md) · [手机设计基线](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/reviews/2026-09-23-gemini-ui-regressions.md) |
| 10 月整合与三片失败 | [整合审计与清理回执](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/reviews/2026-10-12-integration-audit.md) · [第二、三片及 CI](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/TESTING.md#L130-L257) · [首片与恢复批次](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/TESTING.md#L272-L1343) |
| 跨代次与容量边界 | [旧副本暂缓记录](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/reviews/2026-10-12-recovery-snapshot-pause.md) · [恢复及其依赖](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/TESTING.md#L1344-L2244) · [人工恢复演练](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/TESTING.md#L2814-L2973)。最大 SQL 容量曾超时，原未验证的确认和冷恢复仍缺证，不能据此声称已通过或阻塞无关功能 |
| 配置、计数、计时与同步 | [离线轮次与组件](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/TESTING.md#L2245-L2760) · [预算来源](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/TESTING.md#L3015-L3102) · [原失败与分批复验](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/TESTING.md#L3304-L3480) · [配置、注册与权限](https://github.com/XiaTian-X/DayForge/blob/a864a791210835ceb720a3c371b567abc8173570/docs/TESTING.md#L4395-L4599) |

### 离线读取

本地保有该提交及文件对象时，在仓库根执行以下只读命令。浅克隆如未包含该提交，可用上方固定链接定位。Git 只保留当时入库的文件，未跟踪的设备日志和原始 XML 仍按各报告的保管方式追溯。

```sh
snapshot=a864a791210835ceb720a3c371b567abc8173570
git ls-tree -r --name-only "$snapshot" -- docs/reviews
git show "${snapshot}:docs/TESTING.md" | sed -n '142,194p'
git show "${snapshot}:docs/reviews/2026-10-12-integration-audit.md"
```

## 后续如何保留证据

将影响当前交付的结论、失败、适用条件、待验项和不可重建的证据保留在对应报告。日常运行明细随任务保存，长期断言写入测试或[专题](../TESTING.md#专项入口)。归档前核对引用、原件和可恢复性。只移除已有固定来源且不再承担现行说明的副本。不要把私有日志、密钥、真实数据库或设备配置放进仓库。
