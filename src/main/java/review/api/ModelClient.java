package review.api;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

@FunctionalInterface
public interface ModelClient {
    /** 发起一次模型调用，返回回复正文或工具调用请求。 */
    Response complete(Request request, TaskControl control) throws ModelFailure;

    /** 对话消息的来源。 */
    enum Role {
        SYSTEM,    // 角色说明和审查规则
        USER,      // 本轮任务和待审材料
        ASSISTANT, // 模型回复或发起的工具调用
        TOOL       // 工具返回的结果
    }

    /** 本次模型调用承担的任务。 */
    enum Purpose {
        ROUTER,         // 选择专家并指定检查重点
        BUG,            // 检查程序正确性
        PERFORMANCE,    // 检查性能与资源消耗
        STYLE,          // 检查命名与可读性
        ARCHITECTURE,   // 检查职责划分与依赖关系
        ARBITRATION,    // 裁决专家之间的争议
        DIRECTED_REVIEW // 针对尚未解决的争议再次取证
    }

    /** 模型调用失败的原因。 */
    enum FailureKind {
        AUTHENTICATION, // 身份验证失败或访问被拒绝
        CONFIGURATION,  // 模型配置或账户状态不满足调用条件
        RATE_LIMIT,     // 服务端限制请求频率
        TIMEOUT,        // 请求超时
        TRANSPORT,      // 网络传输或服务通信异常
        RESPONSE,       // 请求被拒绝或回复未通过校验
        CANCELLED       // 模型调用已取消
    }

    /** 发给模型的工具说明，参数结构用 JSON Schema 描述。 */
    record ToolSpec(String name, String description, String parametersJson) {
        public ToolSpec {
            ReviewReport.requireText(name, "tool name");
            ReviewReport.requireText(description, "tool description");
            ReviewReport.requireText(parametersJson, "JSON tool parameters schema");
        }
    }

    /** 模型发来的工具请求，参数保留为待校验的 JSON，调用编号用于匹配返回结果。 */
    record ToolCall(String id, String name, String argumentsJson) {
        public ToolCall {
            ReviewReport.requireText(id, "tool call id");
            ReviewReport.requireText(name, "tool name");
            Objects.requireNonNull(argumentsJson, "argumentsJson");
        }
    }

    /** 对话中的一条消息，模型可在同一条消息中请求多个工具，每条工具回复只对应一次调用。 */
    record Message(Role role, String content, List<ToolCall> toolCalls, String toolCallId) {
        public Message {
            Objects.requireNonNull(role, "role");
            toolCalls = ReviewReport.list(toolCalls);
            if (role == Role.TOOL) {
                ReviewReport.requireText(toolCallId, "tool response id");
            }
            if (content == null && (role != Role.ASSISTANT || toolCalls.isEmpty())) {
                throw new IllegalArgumentException("A model message requires content or assistant tool calls");
            }
        }

        public Message(Role role, String content) {
            this(role, content, List.of(), null);
        }
    }

    /** 单轮模型请求，携带当前角色的对话历史、本轮可用的工具和输出长度上限。 */
    record Request(Purpose purpose, List<Message> messages, List<ToolSpec> tools, int maxOutputTokens) {
        public Request {
            Objects.requireNonNull(purpose, "purpose");
            messages = List.copyOf(messages);
            tools = ReviewReport.list(tools);
            if (messages.isEmpty() || maxOutputTokens <= 0) {
                throw new IllegalArgumentException("Provide model messages and a positive output token limit");
            }
        }
    }

    /** 模型服务返回的本轮输入和输出 token 用量，供执行事件和审计日志记录。 */
    record Usage(long inputTokens, long outputTokens) {
        public Usage {
            if (inputTokens < 0 || outputTokens < 0) {
                throw new IllegalArgumentException("Token counts cannot be negative");
            }
        }
    }

    /** 模型的单轮回复，有工具请求时由会话补充查询结果，否则将正文交给当前角色的解析器。 */
    record Response(String content, List<ToolCall> toolCalls, Usage usage) {
        public Response {
            toolCalls = ReviewReport.list(toolCalls);
            if ((content == null || content.isBlank()) && toolCalls.isEmpty()) {
                throw new IllegalArgumentException("A model response requires content or tool calls");
            }
        }
    }

    final class ModelFailure extends Exception {
        private final FailureKind kind;
        // 由会话根据重试条件、建议等待时间和剩余预算决定是否重试。
        private final boolean retryable;
        private final Duration retryAfter;

        public ModelFailure(FailureKind kind, String message, boolean retryable, Duration retryAfter) {
            super(message);
            this.kind = Objects.requireNonNull(kind, "kind");
            this.retryable = retryable;
            this.retryAfter = retryAfter;
        }

        public FailureKind kind() {
            return kind;
        }

        public boolean retryable() {
            return retryable;
        }

        public Duration retryAfter() {
            return retryAfter;
        }

        /** 判断此错误是否需要停止本任务后续的模型调用。 */
        public boolean global() {
            return kind == FailureKind.AUTHENTICATION || kind == FailureKind.CONFIGURATION;
        }
    }
}
