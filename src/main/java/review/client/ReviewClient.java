package review.client;

import com.google.gson.*;
import review.api.*;

import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.UUID;
import java.util.function.Consumer;

/** Shared by the IDE and CI. A task credential lives only in the scope of one call. */
public final class ReviewClient implements AutoCloseable {
    private final Gson gson = JsonCodec.gson();
    private final HttpClient http;
    private final URI reviews;
    // 提交任务和等待报告共用的总时限。
    private final Duration timeout;

    /** 限定客户端仅连接本机回环地址，避免源码和任务令牌发往其他主机。 */
    public ReviewClient(URI base, Duration timeout) {
        if (!"http".equalsIgnoreCase(base.getScheme()) || base.getUserInfo() != null
                || !java.util.Set.of("127.0.0.1", "localhost", "[::1]").contains(base.getHost())) {
            throw new IllegalArgumentException("The IDE and CI client require a loopback HTTP service");
        }
        this.reviews = base.resolve("/api/v1/reviews");
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    public static ReviewClient local() {
        var config = ReviewConfig.fromEnvironment();
        return new ReviewClient(URI.create("http://127.0.0.1:" + config.network().port()),
                config.limits().reviewTimeout().plusSeconds(60));
    }

    public ReviewReport review(ReviewRequest request) throws IOException, InterruptedException {
        return review(request, progress -> {});
    }

    /** 客户端向控制台报告的任务状态和自提交起经过的秒数。 */
    record Progress(UUID taskId, String status, long seconds) {}

    /** 提交任务并轮询进度，核对任务号和源码快照后返回报告。 */
    ReviewReport review(ReviewRequest request, Consumer<Progress> progress) throws IOException, InterruptedException {
        Instant start = Instant.now();
        Instant deadline = start.plus(timeout);
        var created = send(HttpRequest.newBuilder(reviews).timeout(remaining(deadline))
                .header("X-Review-Client", "cli").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(request), StandardCharsets.UTF_8)).build(), 202);
        UUID task = UUID.fromString(required(created, "taskId"));
        String token = required(created, "accessToken");
        URI location = URI.create(reviews + "/" + task);
        progress.accept(new Progress(task, "ACCEPTED", Duration.between(start, Instant.now()).toSeconds()));
        String previous = "";
        long nextUpdate = 0;
        for (;;) {
            var state = send(HttpRequest.newBuilder(location).timeout(remaining(deadline))
                    .header("Authorization", "Bearer " + token).GET().build(), 200);
            if (state.has("report") && !state.get("report").isJsonNull()) {
                ReviewReport result = gson.fromJson(state.get("report"), ReviewReport.class);
                if (!task.equals(result.taskId())) throw new IOException("Unexpected review task ID");
                result.validateAgainst(request.snapshot());
                return result;
            }
            String status = required(state, "status");
            if (!status.equals("RUNNING") && !status.equals("QUEUED")) {
                throw new IOException("Review ended without a report");
            }
            long seconds = Duration.between(start, Instant.now()).toSeconds();
            if (!status.equals(previous) || seconds >= nextUpdate) {
                progress.accept(new Progress(task, status, seconds));
                previous = status;
                nextUpdate = seconds + 5;
            }
            Thread.sleep(250);
        }
    }

    private static Duration remaining(Instant deadline) throws HttpTimeoutException {
        Duration left = Duration.between(Instant.now(), deadline);
        if (left.isNegative() || left.isZero()) throw new HttpTimeoutException("Review timed out");
        return left;
    }

    private static String required(JsonObject object, String field) throws IOException {
        if (!object.has(field) || !object.get(field).isJsonPrimitive()
                || object.get(field).getAsString().isBlank()) {
            throw new IOException("Missing response field " + field);
        }
        return object.get(field).getAsString();
    }

    private JsonObject send(HttpRequest request, int expected) throws IOException, InterruptedException {
        var response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != expected) {
            throw new IOException("Review service returned HTTP " + response.statusCode());
        }
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    @Override public void close() {
        http.close();
    }
}
