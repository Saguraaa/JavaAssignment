package review.model;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import review.api.ModelClient;
import review.api.ReviewConfig;
import review.api.TaskControl;

public final class DeepSeekClient implements ModelClient, AutoCloseable {
    private static final Duration POLL_INTERVAL = Duration.ofMillis(50);
    private static final String COMPLETIONS_PATH = "/chat/completions";

    private final ReviewConfig.Model config;
    private final String apiKey;
    private final URI endpoint;
    private final HttpClient httpClient;
    // 限制各审查任务同时发往模型服务的请求总数。
    private final Semaphore requestSlots;

    public DeepSeekClient(ReviewConfig.Model config, String apiKey) {
        this.config = Objects.requireNonNull(config, "config");
        this.apiKey = apiKey == null ? "" : apiKey.strip();
        String base = config.baseUrl().toASCIIString().replaceAll("/+$", "");
        String path = config.baseUrl().getRawPath().replaceAll("/+$", "");
        this.endpoint = URI.create(path.endsWith(COMPLETIONS_PATH) ? base : base + COMPLETIONS_PATH);
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(config.requestTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        this.requestSlots = new Semaphore(config.parallelRequests(), true);
    }

    /** 校验模型配置，取得请求名额后发送对话并返回模型回复。 */
    @Override
    public Response complete(Request request, TaskControl control) throws ModelFailure {
        reviewRemaining(control);
        checkConfiguration();
        String payload = ChatCompletionJson.encode(request, config.name(),
                "api.deepseek.com".equalsIgnoreCase(endpoint.getHost()));
        try {
            acquireSlot(control);
            try {
                return exchange(payload, control);
            } finally {
                requestSlots.release();
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw cancelled();
        }
    }

    private void checkConfiguration() throws ModelFailure {
        if (apiKey.isBlank() || config.name() == null || config.name().isBlank()) {
            throw new ModelFailure(FailureKind.CONFIGURATION,
                    "Configure DEEPSEEK_API_KEY and REVIEW_MODEL before requesting a review", false, null);
        }
        if (!apiKey.chars().allMatch(character -> character > ' ' && character <= '~')) {
            throw new ModelFailure(FailureKind.CONFIGURATION, "DEEPSEEK_API_KEY has an invalid format", false, null);
        }
    }

    private void acquireSlot(TaskControl control) throws InterruptedException, ModelFailure {
        while (!requestSlots.tryAcquire(min(reviewRemaining(control), POLL_INTERVAL).toNanos(),
                TimeUnit.NANOSECONDS)) {
            // Poll the task while it waits for an available request slot.
        }
    }

    /** 发送模型请求，区分服务错误与正常回复，并解析可用结果。 */
    private Response exchange(String payload, TaskControl control) throws ModelFailure, InterruptedException {
        long started = System.nanoTime();
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(requestRemaining(started, control))
                .header("Authorization", "Bearer " + apiKey)
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();
        requestRemaining(started, control);
        CompletableFuture<HttpResponse<String>> pending = httpClient.sendAsync(request, info ->
                successful(info.statusCode()) ? HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8)
                        : HttpResponse.BodySubscribers.mapping(HttpResponse.BodySubscribers.ofInputStream(), stream -> {
                            try { stream.close(); } catch (java.io.IOException ignored) { }
                            return "";
                        }));
        try {
            HttpResponse<String> response = awaitResponse(pending, started, control);
            requestRemaining(started, control);
            if (!successful(response.statusCode())) {
                throw statusFailure(response);
            }
            Response completion = ChatCompletionJson.decode(response.body());
            requestRemaining(started, control);
            return completion;
        } finally {
            if (!pending.isDone()) {
                pending.cancel(true);
            }
        }
    }

    /** 等待模型响应，同时检查任务是否取消、请求或审查是否超时。 */
    private HttpResponse<String> awaitResponse(CompletableFuture<HttpResponse<String>> pending,
                                              long started, TaskControl control)
            throws ModelFailure, InterruptedException {
        while (true) {
            long waitNanos = min(requestRemaining(started, control), POLL_INTERVAL).toNanos();
            try {
                return pending.get(waitNanos, TimeUnit.NANOSECONDS);
            } catch (TimeoutException exception) {
                // The wait elapsed. Check the task and request budgets before waiting again.
            } catch (CancellationException exception) {
                throw cancelled();
            } catch (ExecutionException exception) {
                reviewRemaining(control);
                if (exception.getCause() instanceof HttpTimeoutException) {
                    throw new ModelFailure(FailureKind.TIMEOUT, "Model request timed out", true, null);
                }
                throw new ModelFailure(FailureKind.TRANSPORT, "Model connection failed", true, null);
            }
        }
    }

    private Duration requestRemaining(long started, TaskControl control) throws ModelFailure {
        Duration remainingReview = reviewRemaining(control);
        Duration remainingRequest = config.requestTimeout().minusNanos(System.nanoTime() - started);
        if (remainingRequest.isZero() || remainingRequest.isNegative()) {
            throw new ModelFailure(FailureKind.TIMEOUT, "Model request timed out", true, null);
        }
        return min(remainingReview, remainingRequest);
    }

    private static Duration reviewRemaining(TaskControl control) throws ModelFailure {
        if (control.isCancelled()) {
            throw cancelled();
        }
        Duration remaining = control.remaining();
        if (remaining.isZero()) {
            throw new ModelFailure(FailureKind.TIMEOUT, "Review deadline exceeded", false, null);
        }
        return remaining;
    }

    private static ModelFailure cancelled() {
        return new ModelFailure(FailureKind.CANCELLED, "Model request cancelled", false, null);
    }

    private static Duration min(Duration first, Duration second) {
        return first.compareTo(second) <= 0 ? first : second;
    }

    private static boolean successful(int status) {
        return status >= 200 && status < 300;
    }

    @Override public void close() {
        httpClient.shutdownNow();
    }

    /** 根据 HTTP 响应判断失败原因，并向调用方提供重试条件。 */
    private static ModelFailure statusFailure(HttpResponse<?> response) {
        int status = response.statusCode();
        Duration retryAfter = response.headers().firstValue("Retry-After")
                .map(DeepSeekClient::parseRetryAfter).orElse(null);
        return switch (status) {
            case 401, 403 -> new ModelFailure(FailureKind.AUTHENTICATION,
                    "Model authentication failed (HTTP " + status + ")", false, null);
            case 402 -> new ModelFailure(FailureKind.CONFIGURATION,
                    "Model account has insufficient balance (HTTP 402)", false, null);
            case 404 -> new ModelFailure(FailureKind.CONFIGURATION,
                    "Model endpoint or model ID was not found (HTTP 404)", false, null);
            case 408, 504 -> new ModelFailure(FailureKind.TIMEOUT,
                    "Model service timed out (HTTP " + status + ")", true, retryAfter);
            case 429 -> new ModelFailure(FailureKind.RATE_LIMIT,
                    "Model service rate limit reached (HTTP 429)", true, retryAfter);
            default -> status >= 500
                    ? new ModelFailure(FailureKind.TRANSPORT,
                    "Model service failed (HTTP " + status + ")", true, retryAfter)
                    : new ModelFailure(FailureKind.RESPONSE,
                    "Model service rejected the request (HTTP " + status + ")", false, null);
        };
    }

    private static Duration parseRetryAfter(String header) {
        String value = header.strip();
        try {
            if (value.matches("[0-9]+")) {
                return Duration.ofSeconds(Long.parseLong(value));
            }
            Instant retryTime = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            Duration delay = Duration.between(Instant.now(), retryTime);
            return delay.isNegative() ? Duration.ZERO : delay;
        } catch (DateTimeParseException | NumberFormatException exception) {
            return null;
        }
    }
}
