package review.api;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import review.api.ReviewReport.Agent;
import review.api.ReviewReport.Check;
import review.api.ReviewReport.CheckStatus;
import review.api.ReviewReport.Conflict;
import review.api.ReviewReport.Decision;
import review.api.ReviewReport.Degradation;
import review.api.ReviewReport.ExecutionStatus;
import review.api.ReviewReport.Finding;
import review.api.ReviewReport.Gate;
import review.api.ReviewReport.GateReason;
import review.api.ReviewReport.Impact;
import review.api.ReviewReport.Quality;
import review.api.ReviewReport.ReasonCode;
import review.api.ReviewReport.Severity;
import review.api.ReviewReport.Unverified;

/** 门禁规则，规定已确认问题的警告与阻断阈值，以及可选检查未完成时是否阻断。 */
public record GatePolicy(Severity blockAt, Severity warnAt, boolean blockOptionalFailures) {
    public GatePolicy {
        Objects.requireNonNull(blockAt, "blockAt");
        Objects.requireNonNull(warnAt, "warnAt");
        if (warnAt.compareTo(blockAt) > 0) {
            throw new IllegalArgumentException("Warning severity must be at or below blocking severity");
        }
    }

    public static GatePolicy defaults() {
        return new GatePolicy(Severity.CRITICAL, Severity.LOW, false);
    }

    /** 结合检查完成情况和已确认问题，分别判定执行状态、代码质量和是否放行。 */
    public ReviewReport report(UUID taskId, ReviewRequest request, List<Check> checks,
                               List<Finding> findings, List<Unverified> unverified,
                               List<Degradation> degradations, List<Conflict> conflicts, boolean cancelled) {
        SourceSnapshot snapshot = request.snapshot();
        List<Check> finalChecks = requireBugCoverage(snapshot, checks, cancelled);
        var reasons = new ArrayList<GateReason>();
        boolean confirmedBlock = false;
        boolean confirmedWarning = false;
        for (Finding finding : findings) {
            if (request.origin() == ReviewRequest.Origin.GITHUB && finding.impact() == Impact.GENERAL) {
                throw new IllegalArgumentException("GitHub findings require confirmed change impact");
            }
            Severity severity = finding.severity();
            if (severity.compareTo(warnAt) >= 0) {
                confirmedBlock |= severity.compareTo(blockAt) >= 0;
                confirmedWarning = true;
                reasons.add(new GateReason(ReasonCode.CONFIRMED_FINDING,
                        severity + " · " + finding.title(), finding.id(), finding.primary(), null, finding.agent()));
            }
        }

        boolean hasSuccess = finalChecks.stream().anyMatch(check -> check.status() == CheckStatus.SUCCEEDED);
        boolean incomplete = false;
        boolean requiredIncomplete = false;
        boolean optionalIncomplete = false;
        for (Check check : finalChecks) {
            if (check.incomplete() || (check.agent() == Agent.BUG && check.status() == CheckStatus.SKIPPED)) {
                incomplete = true;
                boolean required = check.agent() == Agent.BUG;
                requiredIncomplete |= required;
                optionalIncomplete |= !required;
                reasons.add(new GateReason(required ? ReasonCode.REQUIRED_CHECK_INCOMPLETE
                        : ReasonCode.OPTIONAL_CHECK_INCOMPLETE, String.join(", ", check.targetPaths())
                        + " · " + check.reason() + (required && !cancelled ? " · Retry the review." : ""),
                        null, null, check.batchId(), check.agent()));
            }
        }
        for (Degradation degradation : degradations) {
            reasons.add(new GateReason(ReasonCode.DEGRADED, degradation.reason(), null, null,
                    degradation.batchId(), null));
        }
        if (!hasSuccess && !cancelled) {
            reasons.add(new GateReason(ReasonCode.ALL_CHECKS_FAILED,
                    "No planned expert check completed. Retry the review.", null, null, null, null));
        }
        if (cancelled) {
            reasons.add(new GateReason(ReasonCode.CANCELLED, "The review was cancelled.", null, null, null, null));
        }

        ExecutionStatus executionStatus = cancelled ? ExecutionStatus.CANCELLED
                : !hasSuccess ? ExecutionStatus.FAILED
                : incomplete ? ExecutionStatus.PARTIAL : ExecutionStatus.COMPLETED;
        Quality quality = confirmedBlock ? Quality.BLOCK
                : cancelled || requiredIncomplete || !hasSuccess ? Quality.UNKNOWN
                : confirmedWarning || optionalIncomplete ? Quality.WARN : Quality.PASS;
        Decision decision = confirmedBlock || cancelled || requiredIncomplete || !hasSuccess
                || (blockOptionalFailures && optionalIncomplete) ? Decision.BLOCK
                : optionalIncomplete ? Decision.WARN : Decision.ALLOW;
        ReviewReport report = new ReviewReport(taskId, snapshot.version(), executionStatus, quality,
                new Gate(decision, reasons), findings, unverified, finalChecks, degradations, conflicts);
        report.validateAgainst(snapshot);
        return report;
    }

    /** 为遗漏的批次或目标文件补记未执行的缺陷检查，避免漏检时误放行。 */
    private static List<Check> requireBugCoverage(SourceSnapshot snapshot, List<Check> checks, boolean cancelled) {
        var covered = new HashSet<String>();
        var batchTargets = new LinkedHashMap<String, List<String>>();
        var bugBatches = new HashSet<String>();
        for (Check check : checks) {
            List<String> targets = batchTargets.putIfAbsent(check.batchId(), check.targetPaths());
            if (targets != null && (targets.size() != check.targetPaths().size()
                    || !new HashSet<>(targets).containsAll(check.targetPaths()))) {
                throw new IllegalArgumentException("Checks within a batch must identify the same TARGET files");
            }
            covered.addAll(check.targetPaths());
            if (check.agent() == Agent.BUG) {
                bugBatches.add(check.batchId());
            }
        }
        String reason = cancelled ? "Cancelled before required BugAgent checks started."
                : "Required BugAgent checks were not scheduled.";
        var result = new ArrayList<>(checks);
        batchTargets.forEach((batch, targets) -> {
            if (!bugBatches.contains(batch)) {
                result.add(new Check(batch, Agent.BUG, targets, CheckStatus.NOT_RUN, reason));
            }
        });
        List<String> missing = snapshot.files().stream()
                .filter(file -> file.role() == SourceFile.Role.TARGET && !covered.contains(file.path()))
                .map(SourceFile::path).toList();
        if (missing.isEmpty()) {
            return List.copyOf(result);
        }
        String batch = "unassigned";
        for (int suffix = 1; batchTargets.containsKey(batch); suffix++) {
            batch = "unassigned-" + suffix;
        }
        result.add(new Check(batch, Agent.BUG, missing, CheckStatus.NOT_RUN, reason));
        return List.copyOf(result);
    }
}
