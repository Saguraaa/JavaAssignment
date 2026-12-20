package review.engine;

import static review.api.ReviewReport.Agent.*;
import static review.api.ReviewReport.CheckStatus.*;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import review.api.ExecutionEvent;
import review.api.ExecutionEvent.Stage;
import review.api.ExecutionEvent.State;
import review.api.FixValidator;
import review.api.ModelClient;
import review.api.ModelClient.FailureKind;
import review.api.ModelClient.ModelFailure;
import review.api.ModelClient.Purpose;
import review.api.ModelClient.Response;
import review.api.ModelClient.ToolCall;
import review.api.ReviewConfig;
import review.api.ReviewReport;
import review.api.ReviewReport.DegradationType;
import review.api.ReviewReport.ExecutionStatus;
import review.api.ReviewRequest;
import review.api.SourceFile;
import review.api.SourceTools;
import review.api.StaticAnalyzer;
import review.api.TaskControl;

public final class AgentEngineTest {
    private static final String EMPTY = "{\"findings\":[],\"unverified\":[]}";
    private static final String ROUTE_BUG = "{\"experts\":[{\"agent\":\"BUG\",\"focusHint\":\"check result\"}]}";
    private static final String ROUTE_STYLE = "{\"experts\":[{\"agent\":\"STYLE\",\"focusHint\":\"check readability\"}]}";
    private static final ReviewRequest SIMPLE = new ReviewRequest(List.of(source("A.java", "class A {}")));
    private static final ReviewRequest CROSS_FILE = new ReviewRequest(List.of(
            source("A.java", "class A {\n    int f(int y) { return 1 / y; }\n}"),
            new SourceFile("B.java", "class B {\n    int y = 0;\n}", SourceFile.Role.CONTEXT)));
    private static final StaticAnalyzer ANALYSIS = (snapshot, control) -> new StaticAnalyzer.Analysis(Map.of(), List.of(), true);
    private static final FixValidator VALIDATOR = (snapshot, version, replacements, control) -> {
        assert snapshot.version().equals(version) && replacements.size() == 1;
        assert replacements.getFirst().location().path().equals("A.java");
        return new FixValidator.Preview(FixValidator.Status.VERIFIED, version, List.of(), List.of(), null);
    };

    public static void main(String[] args) {
        routesAndUsesReadOnlyTools();
        numbersOnlyModelInputWithinBudget();
        isolatesMalformedEvidence();
        retriesInvalidResponsesWithoutEchoingContent();
        protectsRequiredCallsAndKeepsOtherBatches();
        handlesGlobalFailureAndCancellation();
        resolvesDisputesOnceAndDeduplicates();
        marksOverlappingReplacements();
        appliesGithubImpactRules();
        System.out.println("Agent engine checks passed.");
    }

    private static void numbersOnlyModelInputWithinBudget() {
        assert "7|first\n8|\n9|last\n10|".equals(ReviewPrompts.numbered("first\r\n\rlast\n", 7));
        var request = new ReviewRequest(List.of(source("A.java", "//\n".repeat(1000) + "class A {}")));
        var analysis = ANALYSIS.analyze(request.snapshot(), control());
        var annotated = ReviewPrompts.batches(request, analysis, 24000, true).getFirst();
        assert annotated.data().contains("1001|class A {}");
        var compact = ReviewPrompts.batches(request, analysis, 3600, false).getFirst();
        assert !compact.oversized() && compact.data().contains("class A {}") && !compact.data().contains("1001|");
    }

    private static void isolatesMalformedEvidence() {
        String valid = finding("divide", "CRITICAL", "guard zero", null);
        var broken = ReviewEvidence.object(finding("other", "LOW", "private-detail", null));
        var citation = broken.getAsJsonArray("evidence").get(0).getAsJsonObject();
        citation.remove("quote");
        String missing = broken.toString();
        citation.addProperty("quote", "  ");
        String blank = broken.toString();
        citation.add("quote", com.google.gson.JsonNull.INSTANCE);
        var mixed = ReviewEvidence.object(valid);
        mixed.getAsJsonArray("evidence").add(citation);
        mixed.addProperty("replacement", "private-detail");
        String json = result(missing, mixed.toString(), blank, broken.toString(), "null", "42")
                .replace("\"unverified\":[]", "\"unverified\":[{}],\"objections\":[{}]");
        List<ExecutionEvent> events = new ArrayList<>();
        var report = engine(config(Map.of("REVIEW_MODEL_RETRIES", "0")), (input, control) -> switch (input.purpose()) {
            case ROUTER -> response(ROUTE_STYLE);
            case BUG -> response(EMPTY);
            case STYLE -> response(json);
            default -> throw new AssertionError(input.purpose());
        }).review(UUID.randomUUID(), CROSS_FILE, control(), events::add);
        assert report.findings().size() == 1 && statuses(report).get(STYLE) == SUCCEEDED;
        assert report.findings().getFirst().fix() == null;
        assert report.gate().decision() == ReviewReport.Decision.BLOCK;
        assert report.degradations().stream().anyMatch(d -> d.type() == DegradationType.MODEL
                && d.reason().contains("Rejected items: 7, rejected quotes: 4, rejected fixes: 1")) : report;
        assert events.stream().noneMatch(e -> e.state() == State.FAILED || e.toString().contains("private-detail"));
        assertEventPairs(events);
    }

    private static void retriesInvalidResponsesWithoutEchoingContent() {
        String valid = finding("divide", "HIGH", "guard zero", null);
        String ungrounded = result(valid.replace("return 1 / y;", "private-detail"));
        var attempts = new AtomicInteger();
        var events = new ArrayList<ExecutionEvent>();
        var report = engine(config(Map.of("REVIEW_MODEL_RETRIES", "2")), (input, control) -> {
            if (input.purpose() == Purpose.ROUTER) {
                return response(ROUTE_BUG);
            }
            assert !input.messages().toString().contains("private-detail");
            String system = input.messages().getFirst().content();
            return switch (attempts.incrementAndGet()) {
                case 1 -> response("{\"private-detail\":");
                case 2 -> {
                    assert system.contains("Invalid JSON");
                    yield response(ungrounded);
                }
                case 3 -> {
                    assert system.contains("evidence and field validation");
                    yield response(result(valid));
                }
                default -> throw new AssertionError();
            };
        }).review(UUID.randomUUID(), CROSS_FILE, control(), events::add);
        assert attempts.get() == 3 && report.findings().size() == 1 : report;
        assert events.stream().filter(e -> e.stage() == Stage.MODEL && e.state() == State.FAILED).count() == 2;
        assert events.stream().noneMatch(e -> e.toString().contains("private-detail"));
        assertEventPairs(events);
        for (String invalid : List.of(ungrounded, "{\"findings\":[]}", result(valid.replace("\"return 1 / y;\"", "null")))) {
            var exhausted = engine(config(Map.of("REVIEW_MODEL_RETRIES", "0")), (input, control) ->
                    response(input.purpose() == Purpose.ROUTER ? ROUTE_BUG : invalid))
                    .review(UUID.randomUUID(), CROSS_FILE, control(), e -> { });
            assert statuses(exhausted).get(BUG) == FAILED && exhausted.gate().decision() == ReviewReport.Decision.BLOCK;
        }
    }

    private static void routesAndUsesReadOnlyTools() {
        List<ExecutionEvent> events = new ArrayList<>();
        AtomicInteger toolExecutions = new AtomicInteger();
        AtomicInteger expertSteps = new AtomicInteger();
        AtomicInteger fixes = new AtomicInteger();
        ModelClient model = (request, control) -> switch (request.purpose()) {
            case ROUTER -> response(ROUTE_STYLE);
            case BUG -> {
                if (expertSteps.getAndIncrement() == 0) {
                    assert request.tools().size() == 5;
                    yield new Response(null, List.of(
                            new ToolCall("wrong", "readSource", "{\"path\":\"../private.java\"}"),
                            new ToolCall("ok", "readSource", "{\"path\":\"B.java\",\"startLine\":2,\"endLine\":2}")), null);
                }
                assert request.tools().isEmpty();
                assert request.messages().get(3).content().contains("INVALID_ARGUMENT");
                assert request.messages().get(4).content().contains("2|    int y = 0;");
                yield response("""
                        {"findings":[%s,%s,%s],"unverified":[{"location":%s,"knownFacts":"integer division",
                        "missingEvidence":"actual caller range","suggestedEvidence":"tests for boundary values",
                        "evidence":[%s]}]}
                        """.formatted(finding("divide", "MEDIUM", "Guard the denominator", "return calculation;"),
                        finding("invented", "CRITICAL", "discard fabricated quote", null).replace("return 1 / y;", "invented();"),
                        finding("foreign", "CRITICAL", "discard context finding", null).replace("A.java", "B.java")
                                .replace("return 1 / y;", "int y = 0;"),
                        location("A.java", 2), evidence("A.java", 2, "return 1 / y;")));
            }
            case STYLE -> response(EMPTY);
            default -> throw new AssertionError(request.purpose());
        };
        var config = config(Map.of("REVIEW_TOOL_ROUNDS", "1"));
        var engine = new AgentEngine(config, ANALYSIS, (snapshot, analysis, call, control) -> {
            toolExecutions.incrementAndGet();
            assert call.path().equals("B.java");
            return new SourceTools.Result(SourceTools.Status.OK, "    int y = 0;", "unsafe summary int y = 0;");
        }, (snapshot, version, replacements, control) -> {
            fixes.incrementAndGet();
            return VALIDATOR.preview(snapshot, version, replacements, control);
        }, model);
        var report = engine.review(UUID.randomUUID(), CROSS_FILE, control(), events::add);
        assert report.executionStatus() == ExecutionStatus.COMPLETED : report;
        assert statuses(report).equals(Map.of(BUG, SUCCEEDED, STYLE, SUCCEEDED, PERFORMANCE, SKIPPED, ARCHITECTURE, SKIPPED));
        assert report.findings().size() == 1 && report.unverified().size() == 1 : report;
        assert report.findings().getFirst().fix().status() == FixValidator.Status.VERIFIED;
        assert toolExecutions.get() == 1 && fixes.get() == 1 && expertSteps.get() == 2;
        assert events.stream().filter(event -> event.stage() == Stage.TOOL && event.state() == State.STARTED).count() == 2;
        assert events.stream().noneMatch(event -> event.toString().contains("int y = 0;")
                || event.toString().contains("../private.java") || event.toString().contains("return 1 / y;"));
        assertEventPairs(events);
    }

    private static void protectsRequiredCallsAndKeepsOtherBatches() {
        var request = new ReviewRequest(List.of(source("A.java", largeSource("A", 5000)),
                source("B.java", largeSource("B", 5000)), source("TooLarge.java", largeSource("TooLarge", 12000))));
        var config = config(Map.of("REVIEW_CONTEXT_TOKENS", "3900", "REVIEW_OUTPUT_TOKENS", "300",
                "REVIEW_MODEL_CALLS", "4", "REVIEW_MODEL_RETRIES", "1", "REVIEW_TOOL_ROUNDS", "0"));
        List<Purpose> calls = new ArrayList<>();
        var report = engine(config, (input, control) -> {
            calls.add(input.purpose());
            String body = input.messages().get(1).content();
            if (input.purpose() == Purpose.ROUTER) {
                throw new ModelFailure(FailureKind.TIMEOUT, "provider details", true, Duration.ZERO);
            }
            assert input.purpose() == Purpose.BUG;
            if (body.contains("class A")) {
                assert !body.contains("class B") : "Full files should be split into separate batches";
                throw new ModelFailure(FailureKind.TRANSPORT, "provider details", true, Duration.ZERO);
            }
            assert body.contains("class B") && !body.contains("class A");
            return response(EMPTY);
        }).review(UUID.randomUUID(), request, control(), event -> { });
        assert calls.equals(List.of(Purpose.ROUTER, Purpose.ROUTER, Purpose.BUG, Purpose.BUG)) : calls;
        assert report.executionStatus() == ExecutionStatus.PARTIAL : report;
        assert report.gate().decision() == ReviewReport.Decision.BLOCK;
        assert report.checks().stream().anyMatch(check -> check.agent() == BUG && check.targetPaths().equals(List.of("A.java"))
                && check.status() == FAILED);
        assert report.checks().stream().anyMatch(check -> check.agent() == BUG && check.targetPaths().equals(List.of("B.java"))
                && check.status() == SUCCEEDED);
        assert report.checks().stream().anyMatch(check -> check.agent() == BUG && check.targetPaths().equals(List.of("TooLarge.java"))
                && check.status() == NOT_RUN);
        assert report.degradations().stream().anyMatch(item -> item.type() == DegradationType.ROUTER);
        assert report.degradations().stream().anyMatch(item -> item.type() == DegradationType.CONTEXT
                && item.reason().contains("TooLarge.java"));

        AtomicInteger attempts = new AtomicInteger();
        var retry = engine(config, (input, control) -> {
            if (input.purpose() == Purpose.ROUTER) {
                return response(ROUTE_BUG);
            }
            if (attempts.incrementAndGet() == 1) {
                throw new ModelFailure(FailureKind.RATE_LIMIT, "temporary", true, Duration.ZERO);
            }
            return response(EMPTY);
        }).review(UUID.randomUUID(), SIMPLE, control(), event -> { });
        assert retry.executionStatus() == ExecutionStatus.COMPLETED && attempts.get() == 2;
    }

    private static void handlesGlobalFailureAndCancellation() {
        AtomicInteger calls = new AtomicInteger();
        var failure = engine(config(Map.of()), (input, control) -> {
            calls.incrementAndGet();
            throw new ModelFailure(FailureKind.CONFIGURATION, "raw-untrusted-error", true, Duration.ZERO);
        }).review(UUID.randomUUID(), SIMPLE, control(), event -> { });
        assert calls.get() == 1 && failure.executionStatus() == ExecutionStatus.FAILED;
        assert failure.degradations().stream().anyMatch(item -> item.type() == DegradationType.MODEL
                && item.reason().contains("DEEPSEEK_API_KEY"));
        assert !failure.toString().contains("raw-untrusted-error");

        var cancel = new AtomicBoolean();
        var engine = engine(config(Map.of()), (input, control) -> {
            if (input.purpose() == Purpose.ROUTER) {
                return response(ROUTE_STYLE);
            }
            assert input.purpose() == Purpose.BUG;
            return response(EMPTY);
        });
        var cancelled = engine.review(UUID.randomUUID(), SIMPLE,
                new TaskControl(Instant.now().plusSeconds(5), cancel::get), event -> {
                    if (event.stage() == Stage.EXPERT && event.state() == State.SUCCEEDED && event.agent() == BUG) {
                        cancel.set(true);
                    }
                });
        assert cancelled.executionStatus() == ExecutionStatus.CANCELLED;
        assert statuses(cancelled).get(BUG) == SUCCEEDED && statuses(cancelled).get(STYLE) == NOT_RUN : cancelled;
        var expired = engine.review(UUID.randomUUID(), SIMPLE,
                new TaskControl(Instant.now().minus(Duration.ofSeconds(1)), () -> false), event -> { });
        assert expired.executionStatus() == ExecutionStatus.FAILED && statuses(expired).get(BUG) == NOT_RUN;
    }

    private static void resolvesDisputesOnceAndDeduplicates() {
        AtomicInteger review = new AtomicInteger();
        var report = engine(config(Map.of()), (input, control) -> switch (input.purpose()) {
            case ROUTER -> response(ROUTE_STYLE);
            case BUG -> response(result(finding("divide", "HIGH", "guard zero", "guarded;"),
                    finding("divide", "MEDIUM", "guard zero", "guarded;")));
            case STYLE -> response(result(finding("divide", "LOW", "change contract", "documented;")));
            case ARBITRATION -> response("""
                    {"decisions":[{"conflictId":"conflict-1","rationale":"Check caller behavior","requiresReview":true}]}
                    """);
            case DIRECTED_REVIEW -> {
                review.incrementAndGet();
                yield response("""
                        {"decisions":[{"conflictId":"conflict-1","adoptedAgent":"BUG","rationale":"The zero input is legal",
                        "requiresReview":false,"evidence":[%s]}]}
                        """.formatted(evidence("A.java", 2, "return 1 / y;")));
            }
            default -> throw new AssertionError(input.purpose());
        }).review(UUID.randomUUID(), CROSS_FILE, control(), event -> { });
        assert review.get() == 1 && report.conflicts().size() == 1 : report;
        var conflict = report.conflicts().getFirst();
        assert conflict.adoptedAgent() == BUG && conflict.reviewed() && conflict.viewpoints().size() == 2 : conflict;
        assert report.findings().size() == 1 && report.findings().getFirst().agent() == BUG : report;

        var unresolved = engine(config(Map.of("REVIEW_MODEL_RETRIES", "0")), (input, control) -> switch (input.purpose()) {
            case ROUTER -> response(ROUTE_STYLE);
            case BUG -> response(result(finding("divide", "CRITICAL", "guard zero", "guarded;")));
            case STYLE -> response("""
                    {"findings":[],"unverified":[],"objections":[{"primary":%s,"issueKey":"divide",
                    "recommendation":"The input domain might exclude zero.","evidence":[%s]}]}
                    """.formatted(location("A.java", 2), evidence("A.java", 2, "return 1 / y;")));
            case ARBITRATION -> throw new ModelFailure(FailureKind.TRANSPORT, "private endpoint", false, null);
            case DIRECTED_REVIEW -> response("""
                    {"decisions":[{"conflictId":"conflict-1","rationale":"The caller contract is missing","requiresReview":true}]}
                    """);
            default -> throw new AssertionError(input.purpose());
        }).review(UUID.randomUUID(), CROSS_FILE, control(), event -> { });
        assert unresolved.findings().isEmpty() && unresolved.unverified().size() == 1 : unresolved;
        assert unresolved.gate().decision() == ReviewReport.Decision.ALLOW;
        assert unresolved.conflicts().getFirst().adoptedAgent() == null;
        assert unresolved.degradations().stream().anyMatch(item -> item.type() == DegradationType.ARBITRATION);
    }

    private static void marksOverlappingReplacements() {
        ModelClient model = (input, control) -> response(input.purpose() == Purpose.ROUTER ? ROUTE_BUG
                : result(finding("divide", "HIGH", "guard zero", "guarded;"),
                        finding("precision", "LOW", "preserve fractions", "fractional;").replace("Issue", "Fractional result")));
        var engine = new AgentEngine(config(Map.of()), ANALYSIS, (snapshot, analysis, call, control) -> {
            throw new AssertionError("Unexpected tool call");
        }, (snapshot, version, replacements, control) -> {
            throw new AssertionError("Overlapping replacements should be detected before validation");
        }, model);
        var report = engine.review(UUID.randomUUID(), CROSS_FILE, control(), event -> { });
        assert report.findings().size() == 2 : report;
        assert report.findings().stream().allMatch(finding -> finding.fix().status() == FixValidator.Status.CONFLICT);
    }

    private static void appliesGithubImpactRules() {
        var request = new ReviewRequest(CROSS_FILE.files(), ReviewRequest.Origin.GITHUB, List.of(new ReviewRequest.DiffFile(
                "A.java", "@@ -1,3 +1,3 @@\n class A {\n-    int f(int y) { return 1; }\n+    int f(int y) { return 1 / y; }\n }")));
        String item = finding("divide", "HIGH", "guard zero", null);
        String introduced = item.substring(0, item.length() - 1) + """
                ,"impact":"INTRODUCED","change":{"location":%s,"quote":"return 1 / y;",
                "reason":"The constant was replaced by a division."}}
                """.formatted(location("A.java", 2));
        String historic = item.substring(0, item.length() - 1) + ",\"impact\":\"HISTORICAL\"}";
        var report = engine(config(Map.of()), (input, control) -> response(input.purpose() == Purpose.ROUTER
                ? ROUTE_BUG : result(introduced, historic, item.replace("divide", "uncertain"))))
                .review(UUID.randomUUID(), request, control(), event -> { });
        assert report.findings().size() == 1 && report.unverified().size() == 1 : report;
        assert report.findings().getFirst().impact() == ReviewReport.Impact.INTRODUCED;
    }

    private static void assertEventPairs(List<ExecutionEvent> events) {
        Map<String, ExecutionEvent> active = new HashMap<>();
        for (var event : events) {
            assert event.sequence() == 0;
            assert "task".equals(event.parentNodeId()) || active.containsKey(event.parentNodeId()) : event;
            if (event.state() == State.STARTED) {
                assert active.put(event.nodeId(), event) == null;
            } else if (event.state() != State.SKIPPED) {
                var start = active.remove(event.nodeId());
                assert start != null && start.stage() == event.stage() && start.parentNodeId().equals(event.parentNodeId());
            }
        }
        assert active.isEmpty() : active;
    }

    private static Map<ReviewReport.Agent, ReviewReport.CheckStatus> statuses(ReviewReport report) {
        var statuses = new EnumMap<ReviewReport.Agent, ReviewReport.CheckStatus>(ReviewReport.Agent.class);
        report.checks().forEach(check -> statuses.put(check.agent(), check.status()));
        return statuses;
    }

    private static AgentEngine engine(ReviewConfig config, ModelClient model) {
        return new AgentEngine(config, ANALYSIS, (snapshot, analysis, call, control) -> {
            throw new AssertionError("Unexpected source tool: " + call.name());
        }, VALIDATOR, model);
    }

    private static ReviewConfig config(Map<String, String> environment) {
        return ReviewConfig.fromEnvironment(environment);
    }

    private static TaskControl control() {
        return TaskControl.forDuration(Duration.ofSeconds(15));
    }

    private static SourceFile source(String path, String content) {
        return new SourceFile(path, content, SourceFile.Role.TARGET);
    }

    private static String largeSource(String type, int padding) {
        return "class " + type + " {} //" + "x".repeat(padding);
    }

    private static Response response(String json) {
        return new Response(json, List.of(), new ModelClient.Usage(100, 20));
    }

    private static String result(String... findings) {
        return "{\"findings\":[" + String.join(",", findings) + "],\"unverified\":[]}";
    }

    private static String finding(String key, String severity, String recommendation, String replacement) {
        var item = new java.util.LinkedHashMap<String, Object>();
        item.put("issueKey", key);
        item.put("severity", severity);
        item.put("title", "Issue");
        item.put("explanation", "A source-anchored explanation.");
        item.put("primary", ReviewEvidence.object(location("A.java", 2)));
        item.put("evidence", List.of(ReviewEvidence.object(evidence("A.java", 2, "return 1 / y;"))));
        item.put("recommendation", recommendation);
        if (replacement != null) {
            item.put("replacement", Map.of("location", item.get("primary"), "content", replacement));
        }
        return ReviewPrompts.JSON.toJson(item);
    }

    private static String location(String path, int line) {
        return ReviewPrompts.JSON.toJson(Map.of("path", path, "startLine", line, "endLine", line));
    }

    private static String evidence(String path, int line, String quote) {
        return ReviewPrompts.JSON.toJson(Map.of("location", ReviewEvidence.object(location(path, line)), "quote", quote,
                "relationship", "The source line supports this view."));
    }
}
