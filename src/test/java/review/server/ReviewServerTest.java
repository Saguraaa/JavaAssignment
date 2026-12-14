package review.server;

import com.google.gson.JsonParser;
import review.api.*;
import review.audit.TextAuditLog;

import java.net.*;
import java.net.http.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

import static review.api.ExecutionEvent.Stage;
import static review.api.ExecutionEvent.State;
import static review.api.ReviewReport.*;

public final class ReviewServerTest {
    private static final ReviewConfig CONFIG = ReviewConfig.fromEnvironment(Map.of("REVIEW_PORT", "0",
            "REVIEW_ACTIVE_REVIEWS", "1", "REVIEW_QUEUED_REVIEWS", "3", "REVIEW_QUEUED_PER_SESSION", "2",
            "REVIEW_MAX_REQUEST_BYTES", "512", "REVIEW_RETENTION_SECONDS", "1"));
    private static final ReviewRequest REQUEST = new ReviewRequest(List.of(new SourceFile("A.java", "class A {}", null)));
    private static final String BODY = JsonCodec.gson().toJson(REQUEST);

    public static void main(String[] args) throws Exception {
        roundRobin();
        httpLifecycle();
        shutdownAndAudit();
        failureAndDegradation();
    }

    private static ReviewReport success(UUID id, ReviewRequest request) {
        return CONFIG.gatePolicy().report(id, request,
                List.of(new Check("one", Agent.BUG, List.of("A.java"), CheckStatus.SUCCEEDED, null)),
                List.of(), List.of(), List.of(), List.of(), false);
    }

    private static ReviewEngine blocking(BlockingQueue<UUID> running, Semaphore release) {
        return (id, request, control, events) -> {
            running.add(id);
            try {
                if (!release.tryAcquire(10, TimeUnit.SECONDS)) throw new TaskControl.DeadlineExceeded();
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
                control.check();
            }
            return success(id, request);
        };
    }

    private static void roundRobin() throws Exception {
        var running = new LinkedBlockingQueue<UUID>();
        var permit = new Semaphore(0);
        try (var store = new TaskStore(CONFIG, blocking(running, permit), AuditSink.discard())) {
            var first = store.submit("a", null, REQUEST);
            assert first.id.equals(running.poll(3, TimeUnit.SECONDS));
            var a = store.submit("a", null, REQUEST);
            var a2 = store.submit("a", null, REQUEST);
            var b = store.submit("b", null, REQUEST);
            assert store.view(b).queuePosition() == 1;
            assert store.view(a).queuePosition() == 2 && store.view(a2).queuePosition() == 3;
            try {
                store.submit("c", null, REQUEST);
                throw new AssertionError("Exceeded global capacity");
            } catch (TaskStore.CapacityExceeded expected) { }
            permit.release(4);
            for (var task : List.of(b, a, a2)) assert task.id.equals(running.poll(3, TimeUnit.SECONDS));
        }
    }

    private static HttpRequest.Builder at(String url) {
        return HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5));
    }

    private static HttpRequest post(String url, String body) {
        return at(url).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private static String send(HttpClient client, HttpRequest req, int expected) throws Exception {
        var response = client.send(req, HttpResponse.BodyHandlers.ofString());
        assert response.statusCode() == expected : response.statusCode() + " " + response.body();
        return response.body();
    }

    private static String create(HttpClient browser, String url) throws Exception {
        String data = send(browser, post(url, BODY), 202);
        return url + "/" + JsonParser.parseString(data).getAsJsonObject().get("taskId").getAsString();
    }

    private static void httpLifecycle() throws Exception {
        var running = new LinkedBlockingQueue<UUID>();
        var permit = new Semaphore(0);
        try (var server = new ReviewServer(CONFIG, blocking(running, permit),
                (s, v, r, c) -> { throw new AssertionError("Unexpected preview"); },
                AuditSink.discard(), id -> List.of(), null);
             var client = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
             var other = HttpClient.newHttpClient()) {
            server.start();
            String base = "http://127.0.0.1:" + server.port();
            String url = base + "/api/v1/reviews";
            for (String asset : List.of("/", "/styles.css", "/app.js", "/core.js", "/api/v1/health")) {
                assert !send(client, at(base + asset).GET().build(), 200).isBlank();
            }
            for (String bad : List.of("{}", "null", "{\"files\":[null]}", "{\"files\":[]}", "{")) {
                send(client, post(url, bad), 400);
            }
            send(client, post(url, " ".repeat(513)), 413);
            send(client, at(url).header("Origin", "http://other.invalid").POST(HttpRequest.BodyPublishers.ofString(BODY)).build(), 403);
            String live = create(client, url);
            assert running.poll(3, TimeUnit.SECONDS) != null;
            String queued = create(client, url);
            create(client, url);
            send(client, post(url, BODY), 429);
            send(other, at(live).DELETE().build(), 404);
            send(other, post(live + "/preview", "{}"), 404);
            assert send(client, at(queued).DELETE().build(), 200).contains("CANCELLED");
            String events = live + "/events";
            var stream = client.send(at(events).GET().build(), HttpResponse.BodyHandlers.ofLines());
            try (var lines = stream.body()) {
                assert lines.findFirst().orElseThrow().equals("id: 1");
            }
            assert send(client, at(live).GET().build(), 200).contains("RUNNING");
            send(client, at(events).header("Last-Event-ID", "-1").GET().build(), 400);
            send(client, at(events).header("Last-Event-ID", "99").GET().build(), 400);
            send(client, at(live).DELETE().build(), 200);
            String tail = send(client, at(events).header("Last-Event-ID", "1").GET().build(), 200);
            assert tail.startsWith("id: 2\n") && tail.contains("CANCELLED") && !tail.contains("id: 1\n") : tail;
            permit.release();
            Thread.sleep(1150);
            send(client, at(live).GET().build(), 404);
        }
    }

    private static void shutdownAndAudit() throws Exception {
        var dir = Files.createTempDirectory(Path.of("build"), "server-test-");
        var running = new LinkedBlockingQueue<UUID>();
        var blocked = blocking(running, new Semaphore(0));
        ReviewEngine engine = (id, req, ctrl, events) -> {
            events.emit(new ExecutionEvent(id, 0, Instant.now(), "tool", "task", Stage.TOOL, State.STARTED,
                    "one", Agent.BUG, SourceTools.Name.READ_SOURCE, "private", "Line range 1–3", null, null, null));
            events.emit(new ExecutionEvent(id, 0, Instant.now(), "judge", "task", Stage.ARBITRATION, State.SUCCEEDED,
                    null, null, null, "private", null, "Decisions: 2, adopted recommendations: 1", null, null));
            return blocked.review(id, req, ctrl, events);
        };
        try (var audit = new TextAuditLog(dir); var store = new TaskStore(CONFIG, engine, audit)) {
            store.submit("a", null, REQUEST);
            assert running.poll(3, TimeUnit.SECONDS) != null;
            store.submit("a", null, REQUEST);
        }
        try (var logs = Files.list(dir)) {
            String audit = Files.readString(logs.findFirst().orElseThrow());
            assert !audit.contains("private") && audit.contains("startLine=1 endLine=3") : audit;
            assert audit.contains("decisionCount=2 adoptedCount=1") : audit;
            assert audit.lines().filter(line -> line.contains("result=CANCELLED")).count() == 2 : audit;
        }
    }

    private static void failureAndDegradation() throws Exception {
        var dir = Files.createTempDirectory(Path.of("build"), "failure-test-");
        ReviewEngine engine = (id, req, ctrl, events) -> {
            events.emit(ExecutionEvent.of(id, "route", "task", Stage.ROUTING, State.DEGRADED, "local fallback"));
            throw new TaskControl.DeadlineExceeded();
        };
        try (var audit = new TextAuditLog(dir); var store = new TaskStore(CONFIG, engine, audit)) {
            var task = store.submit("a", null, REQUEST);
            long sequence = 0;
            while (!task.status().terminal()) {
                var replay = task.replay(sequence, Duration.ofSeconds(2));
                assert !replay.events().isEmpty();
                sequence += replay.events().size();
            }
            assert task.report().gate().decision() == Decision.BLOCK;
        }
        try (var logs = Files.list(dir)) {
            String audit = Files.readString(logs.findFirst().orElseThrow());
            assert audit.contains("stage=ROUTING state=DEGRADED") && audit.contains("failure=TIMEOUT")
                    && audit.contains("result=FAILED gate=BLOCK") : audit;
        }
    }
}
