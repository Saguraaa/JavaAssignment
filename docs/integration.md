# 模块装配约定

以 review.api 包为公共契约。各实现通过构造函数注入，单元测试可注入替身，所有服务和模型调用共用一份 ReviewConfig。下列是应用入口依赖的公开签名。

| 包 | 公开入口 |
| --- | --- |
| review.server | new ReviewServer(ReviewConfig config, ReviewEngine engine, FixValidator validator, AuditSink audit, Function<UUID, List<String>> logs, String password)，实现 AutoCloseable，提供 start() 和 int port() |
| review.analysis | new JavaAnalyzer() 实现 StaticAnalyzer，new SubmissionTools() 实现 SourceTools，new JavaFixValidator(StaticAnalyzer analyzer) 实现 FixValidator |
| review.model | new DeepSeekClient(ReviewConfig.Model config, String apiKey) 实现 ModelClient。未配置密钥或型号时，仅在调用时抛出全局 ModelFailure |
| review.engine | new AgentEngine(ReviewConfig config, StaticAnalyzer analyzer, SourceTools tools, FixValidator validator, ModelClient model) 实现 ReviewEngine |
| review.audit | new TextAuditLog(Path directory) 实现 AuditSink 和 AutoCloseable，提供 List<String> lines(UUID taskId) 和 void forget(UUID taskId) |
| Web | /web/index.html 及同目录 CSS、JS。使用同源请求，见 [HTTP 约定](http.md) |

主入口读取 DEEPSEEK_API_KEY、REVIEW_PASSWORD 和 REVIEW_LOG_DIR。默认日志目录为 logs。只有应用入口读取凭据。未配置模型时允许启动，审查请求必须明确指出配置缺失，无模拟结果替代。

服务端负责 TASK 事件、全局递增序号、归属验证和事件转审计。引擎负责其余阶段，发出 sequence 为 0 的事件，由服务端统一排序。成对事件 nodeId 一致，同一任务内不同工作节点的 nodeId 不重复。专家、模型与工具调用记录父节点和批次，耗时由同节点起止时间计算。日志只用安全摘要，不保存源码、完整 Prompt、完整模型响应、Cookie、访问令牌或密钥。日志在内存中的按任务索引应有上限。

测试编译请按模块单独输出到 build/<模块名>，避免并发测试互相覆盖。公共类可从 build/java-review.jar 引用。集成阶段由主 Agent 统一运行 java Build.java test。
