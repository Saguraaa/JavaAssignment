package review.api;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;

/** 服务启动时读取的审查配置，供 HTTP 服务、审查引擎和模型客户端共用。 */
public record ReviewConfig(Network network, Model model, Limits limits, GatePolicy gatePolicy) {
    /** 指定监听地址和端口，限制并发审查数、全局与单会话队列长度及任务保留时间。 */
    public record Network(String host, int port, int activeReviews, int queuedReviews,
                          int queuedPerSession, Duration retainedFor) {
        public Network {
            ReviewReport.requireText(host, "listen host");
            if (port < 0 || port > 65535 || activeReviews < 1 || queuedReviews < 0
                    || queuedPerSession < 1 || retainedFor == null || retainedFor.isNegative()
                    || retainedFor.isZero()) {
                throw new IllegalArgumentException("Invalid server or queue limits");
            }
        }
    }
    /** 指定模型服务地址和模型名，并限制同时发出的请求数和单次请求时长。 */
    public record Model(URI baseUrl, String name, int parallelRequests, Duration requestTimeout) {
        public Model {
            Objects.requireNonNull(baseUrl, "model base URL");
            if (baseUrl.getHost() == null || baseUrl.getUserInfo() != null || baseUrl.getQuery() != null
                    || baseUrl.getFragment() != null || (!baseUrl.getScheme().equalsIgnoreCase("https")
                    && !baseUrl.getScheme().equalsIgnoreCase("http"))) {
                throw new IllegalArgumentException("Model base URL must be an HTTP or HTTPS URL");
            }
            if (parallelRequests < 1 || requestTimeout == null || requestTimeout.isNegative()
                    || requestTimeout.isZero()) {
                throw new IllegalArgumentException("Invalid model concurrency or timeout");
            }
        }
    }
    /** 限制提交大小和审查时长，并为模型调用、重试、工具查询和上下文设置上限。 */
    public record Limits(Duration reviewTimeout, int maxModelCalls, int modelRetries, int maxToolRounds,
                         int contextTokens, int outputTokens, int maxRequestBytes) {
        public Limits {
            if (reviewTimeout == null || reviewTimeout.isNegative() || reviewTimeout.isZero()
                    || maxModelCalls < 1 || modelRetries < 0 || maxToolRounds < 0
                    || outputTokens < 1 || contextTokens <= outputTokens || maxRequestBytes < 1) {
                throw new IllegalArgumentException("Invalid review time, token or request limits");
            }
        }
    }

    public ReviewConfig {
        Objects.requireNonNull(network, "network");
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(limits, "limits");
        Objects.requireNonNull(gatePolicy, "gatePolicy");
    }

    public static ReviewConfig fromEnvironment() {
        return fromEnvironment(System.getenv());
    }

    /** 从环境配置中读取网络、模型、资源限制和门禁策略，未指定的项使用默认值。 */
    public static ReviewConfig fromEnvironment(Map<String, String> environment) {
        return new ReviewConfig(new Network(value(environment, "REVIEW_HOST", "127.0.0.1"),
                number(environment, "REVIEW_PORT", 8080), number(environment, "REVIEW_ACTIVE_REVIEWS", 8),
                number(environment, "REVIEW_QUEUED_REVIEWS", 32), number(environment, "REVIEW_QUEUED_PER_SESSION", 16),
                seconds(environment, "REVIEW_RETENTION_SECONDS", 1800)),
                new Model(URI.create(value(environment, "REVIEW_MODEL_URL", "https://api.deepseek.com")),
                        value(environment, "REVIEW_MODEL", null), number(environment, "REVIEW_MODEL_PARALLEL", 8),
                        seconds(environment, "REVIEW_MODEL_TIMEOUT_SECONDS", 40)),
                new Limits(seconds(environment, "REVIEW_TIMEOUT_SECONDS", 180),
                        number(environment, "REVIEW_MODEL_CALLS", 48), number(environment, "REVIEW_MODEL_RETRIES", 2),
                        number(environment, "REVIEW_TOOL_ROUNDS", 3), number(environment, "REVIEW_CONTEXT_TOKENS", 24000),
                        number(environment, "REVIEW_OUTPUT_TOKENS", 3000),
                        number(environment, "REVIEW_MAX_REQUEST_BYTES", 1048576)),
                new GatePolicy(ReviewReport.Severity.valueOf(value(environment, "REVIEW_GATE_BLOCK_AT", "CRITICAL")),
                        ReviewReport.Severity.valueOf(value(environment, "REVIEW_GATE_WARN_AT", "LOW")),
                        flag(environment, "REVIEW_GATE_BLOCK_OPTIONAL_FAILURES")));
    }

    private static boolean flag(Map<String, String> environment, String key) {
        return switch (value(environment, key, "false")) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException(key + " must be true or false");
        };
    }

    private static Duration seconds(Map<String, String> environment, String key, int fallback) {
        return Duration.ofSeconds(number(environment, key, fallback));
    }

    private static int number(Map<String, String> environment, String key, int fallback) {
        try {
            return Integer.parseInt(value(environment, key, Integer.toString(fallback)));
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException(key + " must be an integer", exception);
        }
    }

    private static String value(Map<String, String> environment, String key, String fallback) {
        String value = environment.get(key);
        return value == null || value.isBlank() ? fallback : value.strip();
    }
}
