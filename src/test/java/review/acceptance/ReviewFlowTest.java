package review.acceptance;

import com.google.gson.*;
import review.App;
import review.api.*;

import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/**
 * Exercise the complete application through HTTP. Only the remote model provider is simulated.
 * Each browser has its own cookie store and can never read the other browser's source.
 */
public final class ReviewFlowTest {
    private static final Gson JSON = JsonCodec.gson();

    public static void main(String[] args) throws Exception {
        var dir = Files.createTempDirectory(Path.of("build"), "flow-test-");
        String request = Files.readString(Path.of("examples/review-request.json"));
        try (var model = new LoopbackModel();
             var app = App.start(Map.of("REVIEW_PORT", "0", "REVIEW_LOG_DIR", dir.toString(),
                     "REVIEW_MODEL", "fixture", "REVIEW_MODEL_URL", model.baseUrl(), "DEEPSEEK_API_KEY", "test-only"));
             var first = browser(); var second = browser()) {
            String base = "http://127.0.0.1:" + app.port() + "/api/v1/reviews";
            var a = post(first, base, request);
            var b = post(second, base, request.replace("SampleLimits", "OtherLimits"));
            String firstUrl = base + "/" + task(a.get(15, TimeUnit.SECONDS));
            String secondUrl = base + "/" + task(b.get(15, TimeUnit.SECONDS));
            assert !firstUrl.equals(secondUrl);
            for (String path : List.of("", "/logs", "/events")) {
                assert get(second, firstUrl + path).statusCode() == 404 : "Cross-session access to " + path;
            }
            var firstReport = await(first, firstUrl);
            var secondReport = await(second, secondUrl);
            assert firstUrl.endsWith(firstReport.taskId().toString());
            assert secondUrl.endsWith(secondReport.taskId().toString());
            assert !firstReport.sourceVersion().equals(secondReport.sourceVersion());
            assert model.peak.get() >= 2 : "Two submissions did not overlap at the provider";
            assert model.requests.get() >= 6 : "Expected router, expert and tool follow-up per request";
            var finding = firstReport.findings().getFirst();
            assert finding.primary().startLine() == 3;
            assert finding.fix().status() == FixValidator.Status.VERIFIED : finding.fix();

            String previewBody = JSON.toJson(Map.of("sourceVersion", firstReport.sourceVersion(),
                    "findingIds", List.of(finding.id())));
            int beforePreview = model.requests.get();
            var preview = post(first, firstUrl + "/preview", previewBody).get();
            assert preview.statusCode() == 200 : preview.body();
            var changes = JSON.fromJson(preview.body(), FixValidator.Preview.class);
            assert changes.status() == FixValidator.Status.VERIFIED;
            assert changes.changes().getFirst().after().contains("(double) total / count");
            assert model.requests.get() == beforePreview : "Preview called the model";
            var stale = post(first, firstUrl + "/preview", previewBody.replace(firstReport.sourceVersion(), "changed")).get();
            assert stale.statusCode() == 200 && JSON.fromJson(stale.body(), FixValidator.Preview.class).status()
                    == FixValidator.Status.STALE;
            assert post(first, firstUrl + "/preview", previewBody.replace(finding.id(), "unknown")).get().statusCode() == 400;

            var events = get(first, firstUrl + "/events");
            assert events.statusCode() == 200;
            long next = 1;
            boolean tool = false;
            for (String line : events.body().lines().filter(l -> l.startsWith("data:")).toList()) {
                var event = JSON.fromJson(line.substring(5).strip(), ExecutionEvent.class);
                assert event.taskId().equals(firstReport.taskId());
                assert event.sequence() == next++;
                tool |= event.stage() == ExecutionEvent.Stage.TOOL;
            }
            assert tool && next > 5 : events.body();
            var lines = get(first, firstUrl + "/logs");
            assert lines.statusCode() == 200 && lines.body().contains(firstReport.taskId().toString());
            assert !lines.body().contains(secondReport.taskId().toString());
            assert lines.body().contains("startLine=3 endLine=3") && lines.body().contains("toolStatus=OK");
            System.out.printf("Loopback HTTP fixture: provider calls=%d, peak concurrency=%d, first task events=%d%n",
                    model.requests.get(), model.peak.get(), next - 1);
        }
        try (var files = Files.list(dir)) {
            List<Path> logs = files.filter(p -> p.toString().endsWith(".txt")).toList();
            assert !logs.isEmpty();
            for (Path log : logs) {
                String body = Files.readString(log);
                assert !body.isBlank() && !body.contains("test-only") && !body.contains("return total / count;");
                var records = body.lines().filter(line -> line.contains(" stage=TASK ")).toList();
                var starts = records.stream().filter(line -> line.contains(" state=STARTED ")).toList();
                var ends = records.stream().filter(line -> line.contains(" state=SUCCEEDED ")).toList();
                assert starts.size() == 2 && ends.size() == 2;
                assert starts.stream().map(line -> line.split(" ")[2]).distinct().count() == 2;
                assert records.indexOf(starts.getLast()) < records.indexOf(ends.getFirst()) : records;
                starts.forEach(System.out::println);
                ends.forEach(System.out::println);
            }
        }
    }

    private static HttpClient browser() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private static CompletableFuture<HttpResponse<String>> post(HttpClient http, String url, String body) {
        var request = HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30)).POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> get(HttpClient client, String url) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static String task(HttpResponse<String> response) {
        assert response.statusCode() == 202 : response.body();
        var body = JsonParser.parseString(response.body()).getAsJsonObject();
        assert !body.has("accessToken");
        return body.get("taskId").getAsString();
    }

    private static ReviewReport await(HttpClient client, String url) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(35);
        while (System.nanoTime() < deadline) {
            var response = get(client, url);
            assert response.statusCode() == 200 : response.body();
            JsonObject body = JsonParser.parseString(response.body()).getAsJsonObject();
            if (body.has("report") && !body.get("report").isJsonNull()) {
                var report = JSON.fromJson(body.get("report"), ReviewReport.class);
                assert report.executionStatus() == ReviewReport.ExecutionStatus.COMPLETED : response.body();
                assert report.findings().size() == 1 : response.body();
                return report;
            }
            Thread.sleep(80);
        }
        throw new IOException("Timed out waiting for " + url);
    }
}
