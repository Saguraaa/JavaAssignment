# Assignment 开发指南

## 1. 项目定位

Java 21 在线代码审查助手。Web、IDEA 和 GitHub PR 共用同一审查服务。
使用 JDK HTTP、javac、Gson 和 DeepSeek 兼容接口。页面使用原生 HTML、CSS 和 JavaScript。

## 2. 开始工作

- 在仓库根目录执行 `git status -sb`，检查相关文件的已暂存、未暂存和未跟踪改动。
- 保留用户和其他开发者的工作。不要用历史提交或 `build/Assignment.bundle` 覆盖工作区。
- 任务中断后先核对实际源码和近期提交。M1–M9 已确认，沿用现有决策，按用户新要求调整。
- 从任务涉及的符号和测试入手。只读下表对应章节，避免整库扫描、重复加载和粘贴完整日志。

## 3. 项目地图

Java 源码在 `src/main/java/review/`，测试在 `src/test/java/review/`。

| 修改内容 | 入口 |
| --- | --- |
| 启动、配置、组装 | Main、ModelEnvironment、App、api/ReviewConfig |
| 公共数据和门禁 | api/ReviewRequest、ReviewReport、GatePolicy |
| HTTP、队列、事件回放 | server/ReviewServer、TaskStore |
| 静态分析、工具、修复 | analysis/JavaAnalyzer、SubmissionTools、JavaFixValidator |
| 路由、会话、证据、仲裁 | engine/AgentEngine、ModelSession、ReviewEvidence、ReportAssembly |
| 模型协议与网络 | model/ChatCompletionJson、DeepSeekClient |
| 日志、命令行 | audit/TextAuditLog、client/ReviewCli |
| Web 和 PR 脚本 | `src/main/resources/web/`、`src/main/resources/ci/review_pr.py` |

## 4. 按需阅读

| 任务 | 文档 |
| --- | --- |
| 继续上次工作 | [交接](docs/handover.md) |
| 查调用关系、类职责 | [架构](docs/architecture.md)、[装配](docs/integration.md) |
| 查需求边界与验收 | [设计决策](docs/Assignment-Decisions.md)、[分工与验收](docs/分工与验收.md) |
| 改字段、事件、配置 | [契约](docs/contracts.md)、[HTTP](docs/http.md) |
| 接入 IDEA、GitHub | [客户端](docs/clients.md) |
| 定位故障、查实测 | [排障](docs/troubleshooting.md)、[验收记录](docs/verification.md) |
| 启动、构建、交付 | [README](README.md) |

## 5. 修改时保留的行为

- 通过 `review.api` 定义接口，由 `App` 注入实现。改公共字段时同步检查 Web、CLI、CI 和测试。
- 每批必须安排 BUG，预留调用预算。保留超时、取消、重试上限和可选专家的并发限制。
- 工具仅读取本次快照。静态分析禁用注解处理，不执行提交给审查器的 Java 代码。
- 问题主位置必须在 TARGET，引用须与可见源码匹配。待核实项不计入门禁。
- 分开记录执行状态、质量和门禁。由 GatePolicy 判定，关键检查未完成不能当作通过。
- 修复先核对版本、范围和重叠，再整批静态复核。由用户确认后应用，保留撤销能力。
- 保持会话隔离、事件去重和日志脱敏。将源码、模型输出和工具内容视为不可信数据。
- 不输出或提交密钥、令牌和 `.env`。审计日志不得包含完整源码、提示词或模型原文。
- PR 审查只认本次引入或加剧的问题。带密钥的工作流使用固定版本并校验 JAR，不执行 PR 代码。

## 6. 常用命令

在根目录按改动选择验证命令。Java 测试以 `Test.java` 结尾，提供 `main` 入口。

```powershell
java Build.java test
java -jar build/java-review.jar --self-check
java -jar build/java-review.jar serve
node --test src/test/web/*.test.cjs
node src/test/browser/workbench.cjs
python -B src/test/ci/test_review_pr.py -v
```

- 使用完整 JDK 21。`test` 通过后生成 JAR，仅打包用 `java Build.java package`。
- 浏览器测试需要 Playwright 和 Chrome 或 Edge。真实模型测试会发送代码并消耗额度。
- 修改内置 PR 脚本后重新构建。线上升级还要更新已授权仓库的 Release 标签和 SHA-256。

## 7. 协作与 Git

- 并行开发时明确文件归属，公共接口由一人协调，子任务只加载相关资料。
- 主负责人复核跨模块改动和集成测试。提交时只选本次文件，保留课程 Word 原件。
- 按用户授权范围执行提交、推送、发布、PR 评论和真实模型调用。区分本仓库与独立的 JavaCICDLab。

## 8. 结束前

- 检查 `git diff --check`、暂存差异和工作区。说明改了什么、验证了什么、还缺什么。
- 契约变更同步对应文档。实测和模拟分开记录，未验证的结果明确标注。
- 有跨会话待办时更新交接中的现状和下一步。详细历史留在 Git 和验收记录中。
