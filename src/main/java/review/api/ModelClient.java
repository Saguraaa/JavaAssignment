package review.api;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

@FunctionalInterface
public interface ModelClient {
    Response complete(Request request, TaskControl control) throws ModelFailure;

    enum Role { SYSTEM, USER, ASSISTANT, TOOL }
    enum Purpose { ROUTER, BUG, PERFORMANCE, STYLE, ARCHITECTURE, ARBITRATION, DIRECTED_REVIEW }
    enum FailureKind { AUTHENTICATION, CONFIGURATION, RATE_LIMIT, TIMEOUT, TRANSPORT, RESPONSE, CANCELLED }

    record ToolSpec(String name, String description, String parametersJson) {
        public ToolSpec {
            ReviewReport.requireText(name, "tool name");
            ReviewReport.requireText(description, "tool description");
            ReviewReport.requireText(parametersJson, "JSON tool parameters schema");
        }
    }

    record ToolCall(String id, String name, String argumentsJson) {
        public ToolCall {
            ReviewReport.requireText(id, "tool call id");
            ReviewReport.requireText(name, "tool name");
            Objects.requireNonNull(argumentsJson, "argumentsJson");
        }
    }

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

    record Usage(long inputTokens, long outputTokens) {
        public Usage {
            if (inputTokens < 0 || outputTokens < 0) {
                throw new IllegalArgumentException("Token counts cannot be negative");
            }
        }
    }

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

        public boolean global() {
            return kind == FailureKind.AUTHENTICATION || kind == FailureKind.CONFIGURATION;
        }
    }
}
