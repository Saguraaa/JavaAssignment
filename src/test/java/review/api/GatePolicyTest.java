package review.api;

import java.util.List;
import java.util.UUID;

import review.api.ReviewReport.Agent;
import review.api.ReviewReport.Check;
import review.api.ReviewReport.CheckStatus;
import review.api.ReviewReport.Decision;
import review.api.ReviewReport.Degradation;
import review.api.ReviewReport.DegradationType;
import review.api.ReviewReport.ExecutionStatus;
import review.api.ReviewReport.Finding;
import review.api.ReviewReport.Quality;
import review.api.ReviewReport.ReasonCode;
import review.api.ReviewReport.RelatedLocation;
import review.api.ReviewReport.Severity;
import review.api.ReviewReport.Unverified;

public final class GatePolicyTest {
    private static final GatePolicy POLICY = GatePolicy.defaults();
    private static final String FIRST = "First.java";
    private static final String SECOND = "Second.java";
    private static final String REFERENCE = "Reference.java";
    private static final ReviewRequest REQUEST = new ReviewRequest(List.of(
            new SourceFile(FIRST, "class First {}", null),
            new SourceFile(SECOND, "class Second {}", null),
            new SourceFile(REFERENCE, "class Reference {}", SourceFile.Role.CONTEXT)));
    private static final SourceLocation PRIMARY = new SourceLocation(FIRST, 1, 1);

    private GatePolicyTest() { }

    public static void main(String[] args) {
        Check first = check("one", Agent.BUG, FIRST, CheckStatus.SUCCEEDED);
        Check second = check("two", Agent.BUG, SECOND, CheckStatus.SUCCEEDED);
        Check skipped = check("one", Agent.ARCHITECTURE, FIRST, CheckStatus.SKIPPED);
        Check performance = check("two", Agent.PERFORMANCE, SECOND, CheckStatus.FAILED);
        Finding critical = finding("critical", Severity.CRITICAL, PRIMARY);
        Finding high = finding("high", Severity.HIGH, PRIMARY);

        expect(report(List.of(first, second, skipped), List.of(), false),
                ExecutionStatus.COMPLETED, Quality.PASS, Decision.ALLOW);
        expect(report(List.of(first, second), List.of(high), false),
                ExecutionStatus.COMPLETED, Quality.WARN, Decision.ALLOW);
        var blocked = report(List.of(first, second, performance), List.of(critical), false);
        expect(blocked, ExecutionStatus.PARTIAL, Quality.BLOCK, Decision.BLOCK);
        require(blocked.gate().reasons().stream().anyMatch(reason ->
                reason.code() == ReasonCode.CONFIRMED_FINDING && PRIMARY.equals(reason.location())));
        require(blocked.findings().size() == 1);

        expect(report(List.of(first, second, performance), List.of(), false),
                ExecutionStatus.PARTIAL, Quality.WARN, Decision.WARN);
        Check bugFailed = check("two", Agent.BUG, SECOND, CheckStatus.FAILED);
        expect(report(List.of(first, bugFailed), List.of(), false),
                ExecutionStatus.PARTIAL, Quality.UNKNOWN, Decision.BLOCK);
        expect(report(List.of(check("one", Agent.BUG, FIRST, CheckStatus.FAILED), bugFailed), List.of(), false),
                ExecutionStatus.FAILED, Quality.UNKNOWN, Decision.BLOCK);
        expect(report(List.of(first, second, check("three", Agent.STYLE, FIRST, CheckStatus.SUCCEEDED)),
                List.of(), false), ExecutionStatus.PARTIAL, Quality.UNKNOWN, Decision.BLOCK);
        expect(report(List.of(first), List.of(), false),
                ExecutionStatus.PARTIAL, Quality.UNKNOWN, Decision.BLOCK);
        expect(report(List.of(first, second, performance), List.of(), true),
                ExecutionStatus.CANCELLED, Quality.UNKNOWN, Decision.BLOCK);
        expect(report(List.of(first, second), List.of(critical), true),
                ExecutionStatus.CANCELLED, Quality.BLOCK, Decision.BLOCK);

        var degraded = POLICY.report(UUID.randomUUID(), REQUEST, List.of(first, second), List.of(),
                List.of(new Unverified("pending", Agent.BUG, PRIMARY, "Observed state", "Caller contract",
                        "Confirm caller contract")),
                List.of(new Degradation(DegradationType.ARBITRATION, null, "Used local resolution")),
                List.of(), false);
        expect(degraded, ExecutionStatus.COMPLETED, Quality.PASS, Decision.ALLOW);
        require(degraded.gate().reasons().size() == 1
                && degraded.gate().reasons().getFirst().code() == ReasonCode.DEGRADED);
        require(degraded.unverified().size() == 1);

        var strict = new GatePolicy(Severity.HIGH, Severity.LOW, true);
        expect(strict.report(UUID.randomUUID(), REQUEST, List.of(first, second, performance), List.of(),
                List.of(), List.of(), List.of(), false), ExecutionStatus.PARTIAL, Quality.WARN, Decision.BLOCK);
        expect(strict.report(UUID.randomUUID(), REQUEST, List.of(first, second), List.of(high),
                List.of(), List.of(), List.of(), false), ExecutionStatus.COMPLETED, Quality.BLOCK, Decision.BLOCK);

        expectInvalid(() -> report(List.of(first, second), List.of(
                finding("context", Severity.CRITICAL, new SourceLocation(REFERENCE, 1, 1))), false));
        expectInvalid(() -> report(List.of(first, second), List.of(
                finding("outside", Severity.CRITICAL, new SourceLocation(FIRST, 2, 2))), false));
        System.out.println("GatePolicyTest passed");
    }

    private static Check check(String batch, Agent agent, String path, CheckStatus status) {
        return new Check(batch, agent, List.of(path), status, status == CheckStatus.SUCCEEDED ? null : "reason");
    }

    private static Finding finding(String id, Severity severity, SourceLocation location) {
        return new Finding(id, Agent.BUG, severity, "Title", "Evidence", location,
                List.of(new RelatedLocation(new SourceLocation(REFERENCE, 1, 1), "Supports the finding")),
                "Recommendation", null, null);
    }

    private static ReviewReport report(List<Check> checks, List<Finding> findings, boolean cancelled) {
        return POLICY.report(UUID.randomUUID(), REQUEST, checks, findings, List.of(), List.of(), List.of(), cancelled);
    }

    private static void expect(ReviewReport report, ExecutionStatus execution, Quality quality, Decision decision) {
        if (report.executionStatus() != execution || report.quality() != quality || report.gate().decision() != decision) {
            throw new AssertionError("Unexpected report: " + report);
        }
    }

    static void require(boolean condition) {
        if (!condition) {
            throw new AssertionError("Test condition failed");
        }
    }

    static void expectInvalid(Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Expected IllegalArgumentException");
    }
}
