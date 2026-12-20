# 审查服务的调用关系与源码索引

按修改目标搜索类名。各表链接到实现，接口与实现的构造签名见[装配约定](integration.md)。应用使用完整 JDK 21，根目录的 [Build.java](../Build.java) 负责构建，独立于下列主源码。

## 跟踪一次审查

```mermaid
flowchart TD
    Web[Web 工作台] --> Server[ReviewServer]
    IDE[IDEA] --> CLI[ReviewCli]
    PR[GitHub Runner 上的 review_pr.py] --> CLI
    CLI --> Client[ReviewClient] --> Server
    Server --> Store[TaskStore] --> Engine[AgentEngine]
    Engine --> Analyze[JavaAnalyzer] --> Plan[分批和路由]
    Plan --> Required[逐批完成 BUG] --> Optional[并行执行选定的可选专家]
    Optional --> Merge[ReportAssembly 汇总及仲裁]
    Merge --> Gate[GatePolicy] --> Result[ReviewReport]
    Result --> Store
    Engine -.事件.-> Events[EngineEvents] --> Store
    Store --> Audit[TextAuditLog]
```

- **入口**　Web 用同源会话，提交后通过 SSE 接收进度。CLI 携带任务令牌轮询。两者都通过 HTTP 访问服务。Runner 自己启动服务，无需连接开发者电脑。
- **模型交互**　路由、每个专家和仲裁分别调用 `ModelSession.run()`。每次调用有独立对话，同一任务共用调用预算。模型要求工具时，Java 校验参数、读取当前快照，再把结果加入对话。专家最终回复通过 `ReviewEvidence` 后才进入汇总。
- **任务隔离**　每个请求有独立的 `AgentEngine.Run`、快照、截止时间和事件树。跨任务的并发上限在 `TaskStore` 和 `DeepSeekClient` 分别控制。引擎发出节点事件，服务层给同一任务的事件分配递增序号。
- **结果**　`COMPLETED / BLOCK / BLOCK` 表示审查已完成且代码触发阻断。查看 `gate.reasons` 区分确认缺陷和必需检查失败。完整字段和门禁规则见[接口契约](contracts.md)。

## 启动与装配

| 类型 | 负责什么 | 阅读入口 |
| --- | --- | --- |
| [Main](../src/main/java/review/Main.java) | serve 启动 HTTP 服务。review 和 ide 是访问本机服务的客户端。--self-check 检查基本报告能否正确序列化。 | `main()`、`selfCheck()` |
| [App](../src/main/java/review/App.java) | 从 start 看依赖注入。把分析器交给修复验证器，再把分析器、只读工具、验证器和模型交给 AgentEngine。关闭时先停服务，最后排空日志。 | `start()`、`startServer()` |
| [ModelEnvironment](../src/main/java/review/ModelEnvironment.java) | 从工作目录的 .env 补充 DEEPSEEK_API_KEY 和 REVIEW_MODEL。已有的系统环境变量优先。密钥单独传给模型客户端。 | `load()` |

## 接入与任务

| 类型 | 负责什么 | 阅读入口 |
| --- | --- | --- |
| [ReviewServer](../src/main/java/review/server/ReviewServer.java) | 托管 Web 静态资源和 /api/v1 接口。创建任务时返回任务 ID，按会话或访问令牌检查归属。还负责实时事件流、取消和修复预览。 | `route()`、`create()` |
| [TaskStore](../src/main/java/review/server/TaskStore.java) | 内存中保存排队和运行状态。同一会话按顺序出队，不同会话轮流取任务。把审查交给引擎，并负责取消、事件回放和过期清理。 | `submit()`、`dispatch()` |
| [ReviewCli](../src/main/java/review/client/ReviewCli.java) | review 读取请求 JSON，写出报告。ide 读取当前文件并打印定位信息。退出码 0 表示放行，1 表示阻断，2 表示客户端出错。 | `run()`、`printDiagnostics()` |
| [ReviewClient](../src/main/java/review/client/ReviewClient.java) | 发送 POST 创建任务，获得访问令牌，再轮询 GET。检查返回的任务 ID、源码版本和行号，避免用错报告。 | `review()` |

## 引擎与专家

| 类型 | 负责什么 | 阅读入口 |
| --- | --- | --- |
| [AgentEngine](../src/main/java/review/engine/AgentEngine.java) | 每次请求独立创建 Run。先静态分析和分批，按批路由并优先完成 BUG，之后并发执行已选的可选专家。汇总后调用 GatePolicy。 | `review()`、`runRequired()` |
| [ReviewPrompts](../src/main/java/review/engine/ReviewPrompts.java) | 组织路由、专家、仲裁提示词和工具定义。按上下文预算决定是否分批，保留目标文件全文，必要时缩减参考信息。专家的区别体现在角色说明、检查重点和请求用途中。 | `expert()`、`batches()` |
| [ModelSession](../src/main/java/review/engine/ModelSession.java) | 调用模型。如果返回工具请求，先校验参数，再从当前快照取证并把结果加入会话。最终 JSON 交给对应解析器。限制轮次、重试、调用总量和截止时间。 | `run()`、`call()` |
| [ReviewEvidence](../src/main/java/review/engine/ReviewEvidence.java) | 验证路径、行号、引用文本和专家可见范围。PR 还要证明变化引入或加剧问题。部分无效时保留有效意见，全部条目无效会触发失败处理。能验证引用，不保证自然语言推论一定正确。 | `parseExpert()`、`provenImpact()` |
| [ReportAssembly](../src/main/java/review/engine/ReportAssembly.java) | 同一问题归组。遇到冲突时请求仲裁，重要且有必要的争议最多再定向复核一次。合并证据并调用 FixValidator 校验替换。 | `assemble()`、`fix()` |
| [EngineEvents](../src/main/java/review/engine/EngineEvents.java) | 用父子节点把批次、专家、模型、工具和仲裁的开始与结束配对。将事件交给 EventSink，退出时补齐未关闭节点。 | `start()`、`finish()` |

## 分析与修复

| 类型 | 负责什么 | 阅读入口 |
| --- | --- | --- |
| [JavaAnalyzer](../src/main/java/review/analysis/JavaAnalyzer.java) | 在内存中区分完整 Java 文件、方法和片段。需要时包装片段再解析，提取语法树和编译诊断。禁用注解处理，不运行提交的业务代码。 | `analyze()`、`classify()` |
| [JavaFeatures](../src/main/java/review/analysis/JavaFeatures.java) | 继承 TreePathScanner，访问类、字段、方法、循环和调用。能解析时记录被调用声明的位置，不能确认的关系保留为未解析。 | `visitMethod()`、`visitMethodInvocation()` |
| [SourceLines](../src/main/java/review/analysis/SourceLines.java) | 记录每一行的起始位置，处理 CRLF、LF 和 CR。用于按行读取源码、映射诊断位置以及保持替换时的换行格式。 | `slice()`、`lineAt()` |
| [SubmissionTools](../src/main/java/review/analysis/SubmissionTools.java) | 提供 getFileTree、readSource、getMethodSource、findReferences、getDiagnostics。工具的文件范围仅限本次提交快照。 | `execute()`、`readSource()` |
| [JavaFixValidator](../src/main/java/review/analysis/JavaFixValidator.java) | 验证源码版本、范围、重叠，先在内存中批量替换，再比较修改前后的整份提交诊断。VERIFIED 表示通过该静态检查，业务正确性还要靠测试。 | `preview()`、`apply()` |

## 模型通信

| 类型 | 负责什么 | 阅读入口 |
| --- | --- | --- |
| [DeepSeekClient](../src/main/java/review/model/DeepSeekClient.java) | 使用 HTTP 客户端发请求，使用信号量限制并发。处理鉴权、超时、限流和取消，并把错误转为 ModelFailure。是否继续重试由 ModelSession 控制。 | `complete()`、`acquireSlot()` |
| [ChatCompletionJson](../src/main/java/review/model/ChatCompletionJson.java) | 把消息、工具规范和输出限制编码成请求。解析外层响应、结束原因、工具调用与 token 用量。专家正文里的 findings 另交给 ReviewEvidence。 | `encode()`、`decode()` |

## 事件与审计

| 类型 | 负责什么 | 阅读入口 |
| --- | --- | --- |
| [AuditLine](../src/main/java/review/audit/AuditLine.java) | 只允许指定字段、枚举和计数进入摘要，避免把源码、模型正文和工具内容直接写进审计日志。 | `format()`、`safeValue()` |
| [TextAuditLog](../src/main/java/review/audit/TextAuditLog.java) | 审查线程提交脱敏记录，专用线程写文件。保留近期任务的有限缓存。缓冲区满时写入方可能等待，磁盘不可用时仍可查看近期缓存。 | `append()`、`writeFile()` |

## 输入与结果

| 类型 | 负责什么 | 阅读入口 |
| --- | --- | --- |
| [ReviewRequest](../src/main/java/review/api/ReviewRequest.java) | 包含来源、文件和变更。GITHUB 来源要求各目标文件带有对应差异。snapshot() 将文件集合固定下来。 | `snapshot()`、`DiffFile` |
| [SourceFile](../src/main/java/review/api/SourceFile.java) | 保存相对路径、源码和角色。TARGET 可以承载正式问题，CONTEXT 仅供参考。检查 Java 文件路径。 | `normalizePath()`、`lineCount()` |
| [SourceLocation](../src/main/java/review/api/SourceLocation.java) | 路径、起始行和结束行。行号从 1 开始，首尾都包含。是否越界还要在具体快照上判断。 | `startLine`、`endLine` |
| [SourceSnapshot](../src/main/java/review/api/SourceSnapshot.java) | 检查文件唯一性和目标文件，按排序后的路径、角色和内容计算版本。校验引用位置及修复预览引用的版本。 | `capture()`、`validate()` |
| [ReviewReport](../src/main/java/review/api/ReviewReport.java) | executionStatus 描述执行，quality 描述质量，gate 描述能否放行。还保存问题、待核实项、各项检查、降级与冲突。 | `Finding`、`validateAgainst()` |
| [GatePolicy](../src/main/java/review/api/GatePolicy.java) | 确认的问题与配置的阈值比较。必需检查没有完成时也会阻断。普通警告可放行。模型提供审查意见，最终决策在这里生成。 | `report()` |
| [ReviewConfig](../src/main/java/review/api/ReviewConfig.java) | Network 管端口、并发和队列。Model 管地址、名称及请求限制。Limits 管时间、调用预算和上下文。GatePolicy 管门禁。 | `fromEnvironment()` |
| [JsonCodec](../src/main/java/review/api/JsonCodec.java) | 提供严格的 Gson 配置，处理时间和输入枚举。这里是通用 JSON 规则，具体模型字段由专门的类校验。 | `gson()` |

## 接口与控制

| 类型 | 负责什么 | 阅读入口 |
| --- | --- | --- |
| [ReviewEngine](../src/main/java/review/api/ReviewEngine.java) | 约定以任务 ID、请求、取消控制和事件接收器作为输入，返回报告。生产实现是 AgentEngine。 | `review()` |
| [StaticAnalyzer](../src/main/java/review/api/StaticAnalyzer.java) | 定义 Analysis、FileAnalysis、声明、调用和诊断信息。区分用户源码、缺少上下文和包装代码产生的诊断。 | `analyze()`、`FileAnalysis` |
| [SourceTools](../src/main/java/review/api/SourceTools.java) | 规定可用工具名称、参数条件和返回状态。真实实现是 SubmissionTools。 | `execute()`、`Call` |
| [FixValidator](../src/main/java/review/api/FixValidator.java) | 定义替换范围、替换内容、文件差异、预览和 VERIFIED、STALE、CONFLICT 等状态。 | `preview()`、`Preview` |
| [ModelClient](../src/main/java/review/api/ModelClient.java) | 一次 complete 返回正文或工具调用。Purpose 区分路由、四类专家、仲裁和定向复查。测试时可注入替身。 | `complete()`、`Purpose` |
| [TaskControl](../src/main/java/review/api/TaskControl.java) | 共享截止时刻和取消探针。在分析、调用模型或验证修复时通过 check() 尽早结束已取消或超时的任务。 | `remaining()`、`check()` |
| [ExecutionEvent](../src/main/java/review/api/ExecutionEvent.java) | 保存任务、节点、父节点、阶段、状态、摘要、序号及用量，供页面重建执行过程。 | `withSequence()`、`of()` |
| [EventSink](../src/main/java/review/api/EventSink.java) | emit 接收结构化事件。引擎只产出事件，由服务层决定如何保存、回放和转发。 | `emit()` |
| [AuditSink](../src/main/java/review/api/AuditSink.java) | append 接收含任务 ID、时间、线程和摘要的 Entry。执行事件与持久化日志只共享必要信息。 | `append()` |

## 前端与持续集成

| 文件 | 维护范围 |
| --- | --- |
| [index.html](../src/main/resources/web/index.html) 和 [styles.css](../src/main/resources/web/styles.css) | 页面结构、编辑区、状态样式与响应式布局。 |
| [app.js](../src/main/resources/web/app.js) | 提交、连接事件流、恢复任务、展示报告与确认修复。 |
| [core.js](../src/main/resources/web/core.js) | 快照比较、事件去重、差异计算和预览应用，可单独运行 Node 测试。 |
| [review_pr.py](../src/main/resources/ci/review_pr.py) | 从 Git 差异生成请求，调用 CLI，生成行评、运行摘要和下载报告。发布前检查 PR 头提交。 |
| [java-review.yml](../examples/github/java-review.yml) | 可复制的通用模板。演示仓库使用私有 Release，实际配置见[客户端接入](clients.md)。 |

## 常见改动的影响范围

- **新增审查角色**　检查 `ReviewReport.Agent`、`ModelClient.Purpose`、角色提示、路由回退和调度。核对检查状态、事件、前端展示及门禁测试。运行时角色与参与开发的子 Agent 是两套概念。
- **修改工具**　同时检查 `SourceTools.Call`、`ReviewPrompts.TOOLS`、`ModelSession` 和 `SubmissionTools`。测试非法路径、行号越界、工具预算和可见证据。
- **修改报告字段**　检查 Java 报告校验、HTTP JSON、Web 显示、命令行及 Python 脚本。保持 GitHub 输出的 Markdown 和 Actions 标注分别转义。
- **修改修复策略**　同时检查单条建议验证和 Web 整批预览。覆盖旧版本、重叠、跨文件失效、文本换行和撤销场景。

[返回开发指南](../AGENTS.md) · [排查故障](troubleshooting.md) · [交接状态](handover.md)
