package review.api;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.google.gson.Gson;

import review.api.ReviewReport.Decision;

public final class ContractExamplesTest {
    private ContractExamplesTest() { }

    public static void main(String[] args) throws Exception {
        Gson gson = JsonCodec.gson();
        var request = roundTrip(gson, "review-request.json", ReviewRequest.class);
        var report = roundTrip(gson, "review-report.json", ReviewReport.class);
        var events = roundTrip(gson, "review-events.json", ExecutionEvent[].class);
        report.validateAgainst(request.snapshot());
        requireSourceSnapshotValidation(gson, request);
        requireEvents(report.taskId(), events);
        ReviewReport generated = GatePolicy.defaults().report(report.taskId(), request, report.checks(),
                report.findings(), report.unverified(), report.degradations(), report.conflicts(), false);
        GatePolicyTest.require(generated.equals(report));
        GatePolicyTest.require(report.gate().decision() == Decision.ALLOW);

        ReviewConfig defaults = ReviewConfig.fromEnvironment(Map.of());
        GatePolicyTest.require(defaults.network().activeReviews() == 8
                && defaults.network().queuedReviews() == 32 && defaults.model().parallelRequests() == 8
                && defaults.model().name() == null);
        ReviewConfig configured = ReviewConfig.fromEnvironment(Map.of(
                "REVIEW_MODEL", "test-model", "REVIEW_MODEL_TIMEOUT_SECONDS", "15", "REVIEW_PORT", "0"));
        GatePolicyTest.require(configured.model().name().equals("test-model")
                && configured.model().requestTimeout().equals(Duration.ofSeconds(15))
                && configured.network().port() == 0);
        GatePolicyTest.expectInvalid(() -> ReviewConfig.fromEnvironment(Map.of("REVIEW_ACTIVE_REVIEWS", "0")));
        System.out.println("ContractExamplesTest passed");
    }

    private static void requireSourceSnapshotValidation(Gson gson, ReviewRequest request) {
        SourceSnapshot snapshot = request.snapshot();
        var mutableFiles = new ArrayList<>(request.files());
        SourceSnapshot captured = SourceSnapshot.capture(mutableFiles);
        mutableFiles.clear();
        GatePolicyTest.require(snapshot.equals(captured) && captured.files().size() == 2);
        GatePolicyTest.require(captured.version().equals(SourceSnapshot.capture(captured.files().reversed()).version()));
        GatePolicyTest.require(captured.equals(gson.fromJson(gson.toJson(captured), SourceSnapshot.class)));
        GatePolicyTest.expectInvalid(() -> new SourceSnapshot("old", captured.files()));
        GatePolicyTest.expectInvalid(() -> new ReviewRequest(List.of(captured.files().getLast())));
        GatePolicyTest.expectInvalid(() -> SourceSnapshot.capture(List.of(captured.files().getFirst(),
                new SourceFile("samples\\Metrics.java", "class Metrics {}", null))));
        GatePolicyTest.expectInvalid(() -> new SourceFile("../Local.java", "class Local {}", null));
        GatePolicyTest.expectInvalid(() -> new SourceLocation("Local.java", 0, 1));
        GatePolicyTest.expectInvalid(() -> captured.validate(new SourceLocation("Missing.java", 1, 1), false));
        GatePolicyTest.require(new SourceFile("Local.java", "1\r\n2\r3\n", null).lineCount() == 4);
        GatePolicyTest.require(new SourceFile("Local.java", "", null).lineCount() == 1);
        var call = new SourceTools.Call(SourceTools.Name.READ_SOURCE, "samples\\Metrics.java", 1, 3, null);
        GatePolicyTest.require(call.path().equals("samples/Metrics.java"));
        GatePolicyTest.expectInvalid(() -> new SourceTools.Call(SourceTools.Name.READ_SOURCE,
                "samples/Metrics.java", 1, null, null));
    }

    private static void requireEvents(UUID taskId, ExecutionEvent[] events) {
        long sequence = 0;
        for (ExecutionEvent event : events) {
            GatePolicyTest.require(event.taskId().equals(taskId) && event.sequence() == ++sequence);
        }
        GatePolicyTest.require(events[4].nodeId().equals(events[5].nodeId())
                && events[4].timestamp().isBefore(events[5].timestamp()));
    }

    private static <T> T roundTrip(Gson gson, String name, Class<T> type) throws Exception {
        String json = Files.readString(Path.of("examples", name));
        T value = gson.fromJson(json, type);
        GatePolicyTest.require(gson.toJsonTree(value).equals(gson.toJsonTree(gson.fromJson(gson.toJson(value), type))));
        return value;
    }
}
