# 故障排查

先确认入口、任务 ID 或 PR 头提交、失败阶段和运行版本。只摘取相关的脱敏事件。排查命令在项目根目录执行，示例使用 PowerShell 7。

## 服务、构建与配置

| 现象 | 检查顺序 |
| --- | --- |
| 无法编译、找不到 javac | 用 `Get-Command java,javac`、`java -version`、`javac -version` 核对路径与版本。使用完整 JDK 21。若 Windows 启动器挂起，直接使用本机 JDK 的 bin 目录。 |
| Gson 下载失败 | 检查本地 Maven 缓存和 `build/gson-2.13.2.jar`。以 [Build.java](../Build.java) 中的依赖和校验值为准，保留哈希校验。 |
| 服务启动了但客户端连不上 | 核对服务和客户端的 `REVIEW_PORT`。默认端口下运行 `Invoke-RestMethod http://127.0.0.1:8080/api/v1/health`。健康检查仅验证服务可达。 |
| 模型配置或鉴权失败 | 核对启动目录、UTF-8 的 `.env` 和同名系统环境变量。文件只补充 `REVIEW_MODEL`、`DEEPSEEK_API_KEY`，系统变量优先。只检查是否设置，不打印密钥。重启服务后复测。 |
| 本地正常，Actions 无法调用 | Runner 使用仓库变量和 Secret。检查名称、PR 来源及工作流权限。本机的 `.env` 不会同步到 GitHub。 |
| Java 测试出现审计写盘告警 | `TextAuditLogTest` 包含写盘失败场景。核对测试名和最终退出码。真实服务告警则检查日志目录权限、空间和近期内存缓存。 |

## 模型响应与证据

在工作台展开对应专家的 MODEL 和 TOOL 节点，区分调用失败、解析失败、证据过滤。一次尝试失败后可能重试成功，请同时看最终检查状态。

| 信号 | 下一步 |
| --- | --- |
| TRANSPORT、TIMEOUT、RATE_LIMIT | 检查网络、模型端点、服务限流和剩余任务时间。分别核对单次超时、总超时和调用预算，避免盲目增加重试。 |
| RESPONSE、空正文 | 查看 [ChatCompletionJson](../src/main/java/review/model/ChatCompletionJson.java) 的结束原因和工具调用。带工具请求时允许空正文，截断或无工具的空响应另行处理。 |
| Invalid JSON 或 schema 不符 | 对照 [模型契约](contracts.md) 检查顶层结构和必需数组。修正提示词或解析边界，用合成数据复现，不把原始响应记入日志。 |
| No review item passed 或过滤计数非零 | 在 [ReviewEvidence](../src/main/java/review/engine/ReviewEvidence.java) 检查主位置、证据可见性、行号和 quote。行号前缀不属于源码。区分被拒绝的意见、引用和可选修复。 |
| 工具返回 INVALID_ARGUMENT 或 UNAVAILABLE | 核对工具名、相对路径、符号、行号和可用预算。模型只能读取提交快照，可缩小读取范围。 |

复现解析问题时，优先在 [AgentEngineTest](../src/test/java/review/engine/AgentEngineTest.java) 和 [DeepSeekClientTest](../src/test/java/review/model/DeepSeekClientTest.java) 增加最小样例。经授权做真实测试时，可仅在测试进程中将 `REVIEW_MODEL_RETRIES` 设为 0，分别记录首次成功、重试和过滤项。不要永久改动用户配置。

## 任务与工作台

- **排队或 HTTP 429**　先区分本地提交队列已满和模型服务限流。对照 [TaskStore](../src/main/java/review/server/TaskStore.java) 的活跃任务、等待上限和会话队列。
- **任务 404**　核对会话、CLI 令牌、任务保留时间和服务是否重启。不要把令牌放入 URL。CLI 任务无法直接用浏览器会话打开。
- **事件重复或界面显示旧任务**　核对任务 ID、事件序号、SSE 重连的 Last-Event-ID 及前端去重。终态以任务查询返回的报告为准。
- **修复不可用**　STALE 需要基于当前源码重新审查，CONFLICT 需要移除重叠范围。REFERENCE_ONLY 时看新增诊断或分析不完整的原因。多文件修改要连同依赖一起复核。

## GitHub 运行失败

1. 按 PR 头提交 SHA 对照普通 CI 与 Assignment Agents。先看运行页 Summary，再看 Annotations 和 Artifacts。旧版运行只有退出码时，打开 PR 的历史行评。
2. 报告有 `BLOCK` 时查 `gate.reasons` 和 `checks`。执行完成仍可阻断。关键检查失败也会阻断，不代表已确认业务缺陷。
3. 报告放行但工作流失败时，查 PR 头是否变化、评论发布、产物上传和状态写入。没有报告时从首个失败步骤检查 JAR 下载及哈希、Git 对象、服务健康检查和提交大小。
4. Java CLI 的 0、1、2 分别表示放行、阻断和客户端异常。Python 辅助脚本的异常也可能退出 1，仅凭工作流的退出码无法判断原因。
5. 本地改动没有出现在远端时，核对实际工作流使用的 Release 标签和 SHA-256。修改模板不会更新已安装的工作流。详见[接入说明](clients.md)。

[返回开发指南](../AGENTS.md) · [查看源码索引](architecture.md) · [查验历史结果](verification.md)
