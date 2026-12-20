# 开发交接

本页只保留继续工作所需的状态。历史测试证据见[验收记录](verification.md)，需求范围见[最终决策](Assignment-Decisions.md)。恢复工作时先执行 `git status -sb` 和 `git log -3 --oneline`，核对实际分支、差异和新指示。

## 已知基线（2026-12-20）

| 范围 | 最近确认的状态 |
| --- | --- |
| Assignment | 独立 Git 仓库。本次整理文档前的提交为 `0a82f2b`。模型响应校验、Web 工作台、CLI、PR 报告与门禁已接通。 |
| JavaCICDLab | 同级的独立私有[测试仓库](https://github.com/Saguraaa/JavaCICDLab)。实测工作流在 main 的 `25f89b6`，PR #2 示例代码在 `codex/review-summary-demo` 的 `b5431cc`。不要把演示分支当成默认分支。 |
| 线上审查器 | 上次验收使用 [reviewer-de9a801](https://github.com/Saguraaa/JavaCICDLab/releases/tag/reviewer-de9a801)。演示阻断阈值 MEDIUM，应用默认 CRITICAL。修改本地源码不会自动升级远端。 |
| 真实验收 | [PR #1](https://github.com/Saguraaa/JavaCICDLab/pull/1) 验证行评和阻断后复查。[PR #2](https://github.com/Saguraaa/JavaCICDLab/pull/2) 验证摘要、标注和报告下载。两次最终均为 WARN / ALLOW，验收时保留草稿。 |
| 边界 | 当时 main 未启用强制分支保护。Agent 检查失败会标红，未强制禁止合并。普通 CI 生成运费 JAR，标签发布任务独立于审查，未实测该发布路径。 |

以上为验收时的记录。涉及远端操作时先核对当前仓库、账号、分支和授权。若只维护本地模块，无需访问私有仓库。

## 待验收与交付

- 本轮只整理维护指南，没有进行中的代码迁移。若继续课程验收，优先按[接入说明](clients.md) 实测 IDEA External Tools，核对点击诊断后的文件与行号。已有 CLI 测试无法证明 IDE 跳转成功。
- 如需真实模型的工作台演示材料，在授权范围内使用示例代码，记录任务 ID、用量与结果并脱敏。已有浏览器替身截图应保留来源说明。
- 课程报告由本人核对内容并填写个人资料。保留原始 Word 模板、用户未提交改动和 `build/Assignment.bundle`。历史备份不能替代当前工作树。
- 交付时按 [README](../README.md) 从选定提交打包，检查源码包不含凭据、日志和构建目录。按需重建 `build/delivery/`，校验 JAR 和校验和清单。

## 下次交接如何更新

替换已过期的状态，保留关键版本与证据链接。若工作中断，写清已改文件、尚未提交的改动归属、实际运行的测试、失败原因和下一条可执行操作。不要复制完整日志、源码、密钥或历史会话。

[返回开发指南](../AGENTS.md) · [架构索引](architecture.md) · [故障排查](troubleshooting.md)
