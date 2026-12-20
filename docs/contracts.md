# Java 审查服务公共契约

接口位于 `review.api`。`review.Main --self-check` 使用内置数据验证结构与门禁。

## 请求与快照

`ReviewRequest` 接受 `files`、可选的 `origin` 和可选的 `changes`。省略 `origin` 时使用 `API`，省略文件 `role` 时使用 `TARGET`。`WEB`、`IDE`、`GITHUB` 和 `API` 共用自动调度。每个请求至少包括一个目标文件。每个分批中的目标用全文，其他任务文件可保留签名。分批不会改变原始快照的文件角色。

`GITHUB` 为每个目标文件提交一个 `DiffFile(path, unifiedDiff)`。参考文件不需提交 Diff。GitHub 的正式问题只接受 `INTRODUCED` 或 `WORSENED` 影响类型。因果关系缺少证据时，编排器生成待核实项。

`SourceSnapshot.capture(files)` 对已提交的路径、角色和原始文本生成 SHA-256 版本号，文件顺序不影响版本。每个值先以四字节大端整数编码 UTF-8 字节长度，再写入该值的字节，按路径排序后依次处理路径、角色、内容。文件集合和文本保持不可变。路径使用相对 `.java` 文件名，JSON 中统一以 `/` 分隔。所有行范围为从 1 开始的闭区间，以提交时的文本为准，CRLF 算一个换行，末尾换行之后仍保留一个编辑器行。

问题和待核实项的主位置只能在目标文件，问题关联位置和冲突证据可落在任意已提交文件。编排器在生成报告前通过 `SourceSnapshot.validate` 校验位置，并通过 `GatePolicy.report` 进行统一校验。参考文件和关联位置只为问题提供证据。

## 报告与门禁

`ReviewReport` 包含 `executionStatus`、`quality`、`gate`、`sourceVersion`、正式问题、待核实项、检查、降级和冲突。报告 ID 通过任务的 UUID 关联快照。一个正式缺陷对应一个 `Finding.id`，跨批次、跨专家去重由编排器完成。关联位置不增加缺陷数或门禁原因。不能确定事实时，报告可保留独立的 `unverified` 条目。冲突可保留多方观点和至多一轮复核的证据，未采纳某方时 `adoptedAgent` 为空。

`Check` 描述一个专家在指定批次的最终状态。`batchId` 和 `agent` 组合唯一，同批次的检查记录使用相同的目标集合。`SUCCEEDED` 表示成功完成，`SKIPPED` 表示有意跳过，`FAILED` 表示执行失败，`NOT_RUN` 表示计划检查未启动。`BUG` 对每个批次必选。门禁会将缺失的 `BUG` 检查补为 `NOT_RUN`，包括无任何检查覆盖的目标文件。取消时，调用方保留已完成的结果并把未完成的计划项传给门禁。

| 情况 | 执行状态 | 质量结论 | 门禁 |
| --- | --- | --- | --- |
| 全部计划检查完成，仅有计划内跳过 | COMPLETED | PASS，或已有非阻断警告时 WARN | ALLOW |
| 仅非关键检查失败或未执行，已有成功结果 | PARTIAL | WARN | WARN |
| 任何批次的必选检查未完成，已有成功结果 | PARTIAL | UNKNOWN，有已确认的阻断问题时 BLOCK | BLOCK |
| 没有成功的专家检查 | FAILED | UNKNOWN，有已确认的阻断问题时 BLOCK | BLOCK |
| 用户取消 | CANCELLED | UNKNOWN，有已确认的阻断问题时 BLOCK | BLOCK |
| 存在确认的 CRITICAL 问题 | 按计划执行情况计算 | BLOCK | BLOCK |
| 路由、静态分析或仲裁降级 | 按计划执行情况计算 | 基于已取得的证据 | 继续应用门禁规则 |
| 只有待核实项，计划检查完成 | COMPLETED | PASS | ALLOW |

默认严重度阈值 `LOW` 起记录非阻断警告，`CRITICAL` 起阻断。可调整阈值，也可对非关键专家失败启用阻断。阻断高于警告放行。门禁保留所有适用原因，通过 `findingId/location` 关联具体问题，通过 `batchId/agent` 关联未完成检查。

## 模块接入

| 模块 | Java 边界 | 约定 |
| --- | --- | --- |
| M2 任务服务 | `ReviewEngine.review(taskId, request, control, events)` | 调用耗时的同步方法，调度器负责工作线程、任务生命周期和访问授权。HTTP/SSE 断开不取消任务。任务 ID、快照和最终报告保持关联。 |
| M3 静态分析 | `StaticAnalyzer.analyze(snapshot, control)` | 只在内存中进行 JDK AST 解析和诊断。禁用注解处理，禁止运行用户代码。声明、调用和诊断使用原始行号。包装诊断和缺失上下文单独标记，缺少可定位语法证据时交给 Agent 判断。 |
| M3/M5 修复 | `FixValidator.preview(snapshot, expectedVersion, replacements, control)` | 首先校验快照版本。按原始行范围检查目标文件、边界、重叠。替换范围为整行闭区间，新文本保存原有缩进，空字符串可删除该范围。返回合并后的文件文本与对比诊断。只有 VERIFIED 可供用户确认应用。 |
| M4 模型 | `ModelClient.complete(request, control)` | 根据 `Purpose` 调用统一配置的模型。支持系统、用户、助手及工具消息，工具参数与返回 JSON 为字符串。鉴权与配置失败标为全局错误。超时和重试受调用预算和截止时间限制。 |
| M5 只读工具 | `SourceTools.execute(snapshot, analysis, call, control)` | 只访问当前快照和对应的分析结果。`Result.content` 可提供给模型，`summary` 供事件与审计使用，应避免源码及凭据。工具参数通过 `Call` 校验。 |
| M5 多 Agent | `ReviewEngine` 的实现 | 保证每批含 BugAgent，生成动态计划，限制每专家工具轮次，记录最终检查。全局模型错误应停止后续调用。合并报告使用 `GatePolicy.report`。 |
| M6 审计 | `AuditSink.append(entry)` | 实现负责异步持久化和脱敏。任务、线程、阶段和状态单独传递。仅传摘要与结构化计量。禁止传入完整源码、Prompt、工具返回或模型响应，也禁止密码与凭据。 |
| M7 工作台 | `ReviewReport`、`SourceSnapshot`、`ExecutionEvent`、`FixValidator.Preview` | 报告与提交快照绑定，使用快照进行定位。编辑器内容变动后标记旧报告并禁用采纳。批量预览使用同一快照，用户确认前再次检查版本。 |

`TaskControl` 传入任务截止时间和取消探针。较长阶段需定期调用 `check()`，区分 `CancellationException` 和 `DeadlineExceeded`。调用模型时，还需比较模型请求超时及任务剩余时间。事件回调可来自并行专家工作线程，接收方须保证线程安全。

### 模型响应与证据校验

DeepSeek 官方接口请求 JSON 对象输出。工具调用允许正文为空。向专家提供源码时，预算允许就用 `行号|` 标出原始行号。行号前缀仅用于定位，不属于源码、证据或替换文本。

专家返回的 `findings` 和 `unverified` 必须是数组，`objections` 可省略。无问题时返回空数组。逐条核对引用与可见源码，主证据必须与目标文件中的主位置重叠。无效引用、缺少主证据的条目和格式错误的可选替换分别过滤。其余有效意见照常参与门禁，专家事件及报告降级记录给出过滤计数。

如果 JSON 损坏、顶层结构错误或所有返回条目均未通过校验，该次模型调用失败。重试受 `REVIEW_MODEL_RETRIES`、调用总数、上下文和剩余时间约束。重试只添加固定的纠正提示，不回传损坏的响应。重试耗尽时按检查未完成处理。

| 工具 | `Call` 参数 |
| --- | --- |
| `getFileTree` | 无参数 |
| `readSource` | `path` 必填，`startLine/endLine` 可同时指定 |
| `getMethodSource` | `path` 与 `symbol` 必填，重载方法可按签名匹配 |
| `findReferences` | `symbol` 必填，`path` 可限定搜索文件，引用保留解析确定性 |
| `getDiagnostics` | `path` 必填 |

## JSON 与事件

使用 `JsonCodec.gson()` 解析和输出 HTTP JSON。枚举序列化为声明名称，可选空值由发送方省略，时间为 ISO 8601 UTC 字符串。JSON 里的专家标识为 `BUG`、`PERFORMANCE`、`STYLE`、`ARCHITECTURE`，工具通过 `SourceTools.Name.wireName()` 转换为模型使用的驼峰标识。三份示例使用同一任务与快照。

| 示例 | 内容 |
| --- | --- |
| [review-request.json](../examples/review-request.json) | 一个目标文件和一个参考文件 |
| [review-report.json](../examples/review-report.json) | 已确认问题、已验证替换、独立待核实项及检查结果 |
| [review-events.json](../examples/review-events.json) | 排队、专家和工具的事件记录，按 SSE 发送顺序排列 |

`ExecutionEvent` 的 `stage/state` 描述阶段与状态。一次操作的起止事件共用任务内的 `nodeId`，`parentNodeId` 支持拓扑及瀑布图。接收者为同一任务分配从 1 开始的严格递增 `sequence`，分配前为 0。SSE 可用该编号恢复订阅，时间戳用于显示真实耗时。排队进度中 `queuePosition` 从 1 开始，0 表示未排队；`waitedMillis` 表示累计等待时长。摘要可用于 Web 展示，内容须与日志遵循同样的脱敏范围。

## 环境变量

`ReviewConfig.fromEnvironment()` 读取服务、模型预算及门禁配置。模型名由 `REVIEW_MODEL` 指定，模型客户端和访问控制从运行环境单独读取各自凭据，公共配置及日志中不存放凭据。

| 变量 | 缺省值 |
| --- | --- |
| `REVIEW_HOST` / `REVIEW_PORT` | `127.0.0.1` / `8080` |
| `REVIEW_ACTIVE_REVIEWS` / `REVIEW_QUEUED_REVIEWS` / `REVIEW_QUEUED_PER_SESSION` | `8` / `32` / `16` |
| `REVIEW_RETENTION_SECONDS` | `1800` |
| `REVIEW_MODEL_URL` / `REVIEW_MODEL` | `https://api.deepseek.com` / 由部署环境配置 |
| `REVIEW_MODEL_PARALLEL` / `REVIEW_MODEL_TIMEOUT_SECONDS` | `8` / `40` |
| `REVIEW_TIMEOUT_SECONDS` / `REVIEW_MODEL_CALLS` / `REVIEW_MODEL_RETRIES` / `REVIEW_TOOL_ROUNDS` | `180` / `48` / `2` / `3` |
| `REVIEW_CONTEXT_TOKENS` / `REVIEW_OUTPUT_TOKENS` / `REVIEW_MAX_REQUEST_BYTES` | `24000` / `3000` / `1048576` |
| `REVIEW_GATE_BLOCK_AT` / `REVIEW_GATE_WARN_AT` / `REVIEW_GATE_BLOCK_OPTIONAL_FAILURES` | `CRITICAL` / `LOW` / `false` |
