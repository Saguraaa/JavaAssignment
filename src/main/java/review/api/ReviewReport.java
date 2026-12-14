package review.api;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

public record ReviewReport(UUID taskId, String sourceVersion, ExecutionStatus executionStatus,
                           Quality quality, Gate gate, List<Finding> findings,
                           List<Unverified> unverified, List<Check> checks,
                           List<Degradation> degradations, List<Conflict> conflicts) {
    public enum ExecutionStatus { COMPLETED, PARTIAL, FAILED, CANCELLED }
    public enum Quality { PASS, WARN, BLOCK, UNKNOWN }
    public enum Decision { ALLOW, WARN, BLOCK }
    public enum Severity { INFO, LOW, MEDIUM, HIGH, CRITICAL }
    public enum Agent { BUG, PERFORMANCE, STYLE, ARCHITECTURE }
    public enum CheckStatus { SUCCEEDED, SKIPPED, FAILED, NOT_RUN }
    public enum DegradationType { ROUTER, ARBITRATION, ANALYSIS, CONTEXT, MODEL }
    public enum Impact { GENERAL, INTRODUCED, WORSENED }
    public enum ReasonCode {
        CONFIRMED_FINDING, REQUIRED_CHECK_INCOMPLETE, ALL_CHECKS_FAILED,
        OPTIONAL_CHECK_INCOMPLETE, CANCELLED, DEGRADED
    }

    public record RelatedLocation(SourceLocation location, String relationship) {
        public RelatedLocation {
            Objects.requireNonNull(location, "location");
            requireText(relationship, "relationship");
        }
    }

    public record Finding(String id, Agent agent, Severity severity, String title, String explanation,
                          SourceLocation primary, List<RelatedLocation> related,
                          String recommendation, FixValidator.Suggestion fix, Impact impact) {
        public Finding {
            requireText(id, "finding id");
            Objects.requireNonNull(severity, "severity");
            requireText(title, "title");
            requireText(explanation, "explanation");
            Objects.requireNonNull(primary, "primary");
            related = list(related);
            impact = impact == null ? Impact.GENERAL : impact;
        }
    }

    public record Unverified(String id, Agent agent, SourceLocation location, String knownFacts,
                             String missingEvidence, String suggestedEvidence) {
        public Unverified {
            requireText(id, "unverified id");
            Objects.requireNonNull(location, "location");
            requireText(knownFacts, "known facts");
            requireText(missingEvidence, "missing evidence");
            requireText(suggestedEvidence, "suggested evidence");
        }
    }

    public record Check(String batchId, Agent agent, List<String> targetPaths, CheckStatus status,
                        String reason) {
        public Check {
            requireText(batchId, "batch id");
            Objects.requireNonNull(agent, "agent");
            targetPaths = List.copyOf(targetPaths).stream().map(SourceFile::normalizePath).distinct().toList();
            if (targetPaths.isEmpty()) {
                throw new IllegalArgumentException("Each check must identify its TARGET files");
            }
            Objects.requireNonNull(status, "status");
            if (status != CheckStatus.SUCCEEDED) {
                requireText(reason, "check reason");
            }
        }

        public boolean incomplete() {
            return status == CheckStatus.FAILED || status == CheckStatus.NOT_RUN;
        }
    }

    public record Degradation(DegradationType type, String batchId, String reason) {
        public Degradation {
            Objects.requireNonNull(type, "type");
            requireText(reason, "degradation reason");
        }
    }

    public record Viewpoint(Agent agent, String recommendation) {
        public Viewpoint {
            Objects.requireNonNull(agent, "agent");
            requireText(recommendation, "recommendation");
        }
    }

    public record Conflict(String id, SourceLocation location, List<Viewpoint> viewpoints,
                           List<RelatedLocation> evidence, Agent adoptedAgent, String rationale,
                           boolean reviewed) {
        public Conflict {
            requireText(id, "conflict id");
            Objects.requireNonNull(location, "location");
            viewpoints = List.copyOf(viewpoints);
            if (viewpoints.size() < 2) {
                throw new IllegalArgumentException("A conflict requires two or more viewpoints");
            }
            if (adoptedAgent != null && viewpoints.stream().noneMatch(view -> view.agent() == adoptedAgent)) {
                throw new IllegalArgumentException("Adopted agent must be a party to the conflict");
            }
            evidence = list(evidence);
            requireText(rationale, "rationale");
        }
    }

    public record Gate(Decision decision, List<GateReason> reasons) {
        public Gate {
            Objects.requireNonNull(decision, "decision");
            reasons = list(reasons);
        }
    }

    public record GateReason(ReasonCode code, String message, String findingId, SourceLocation location,
                             String batchId, Agent agent) {
        public GateReason {
            Objects.requireNonNull(code, "code");
            requireText(message, "gate reason");
        }
    }

    public ReviewReport {
        Objects.requireNonNull(taskId, "taskId");
        requireText(sourceVersion, "source version");
        Objects.requireNonNull(executionStatus, "executionStatus");
        Objects.requireNonNull(quality, "quality");
        Objects.requireNonNull(gate, "gate");
        findings = list(findings);
        unverified = list(unverified);
        checks = list(checks);
        degradations = list(degradations);
        conflicts = list(conflicts);
        unique(findings.stream().map(Finding::id).toList(), "finding");
        unique(unverified.stream().map(Unverified::id).toList(), "unverified");
        unique(conflicts.stream().map(Conflict::id).toList(), "conflict");
        Set<List<Object>> checkKeys = new HashSet<>();
        for (Check check : checks) {
            if (!checkKeys.add(List.of(check.batchId(), check.agent()))) {
                throw new IllegalArgumentException("Each agent can have one final status per batch");
            }
        }
    }

    public void validateAgainst(SourceSnapshot snapshot) {
        if (!sourceVersion.equals(snapshot.version())) {
            throw new IllegalArgumentException("Report version does not match the snapshot");
        }
        for (Finding finding : findings) {
            snapshot.validate(finding.primary(), true);
            finding.related().forEach(related -> snapshot.validate(related.location(), false));
            if (finding.fix() != null && finding.fix().replacement() != null) {
                SourceLocation fixLocation = finding.fix().replacement().location();
                snapshot.validate(fixLocation, true);
                if (!finding.primary().path().equals(fixLocation.path())) {
                    throw new IllegalArgumentException("A fix must target the finding's file");
                }
            }
        }
        unverified.forEach(item -> snapshot.validate(item.location(), true));
        for (Check check : checks) {
            for (String path : check.targetPaths()) {
                if (snapshot.requireFile(path).role() != SourceFile.Role.TARGET) {
                    throw new IllegalArgumentException("Checks must refer to TARGET files");
                }
            }
        }
        for (Conflict conflict : conflicts) {
            snapshot.validate(conflict.location(), true);
            conflict.evidence().forEach(evidence -> snapshot.validate(evidence.location(), false));
        }
    }

    private static void unique(List<String> ids, String entity) {
        if (new HashSet<>(ids).size() != ids.size()) {
            throw new IllegalArgumentException("Duplicate " + entity + " id");
        }
    }

    static <T> List<T> list(List<T> items) {
        return items == null ? List.of() : List.copyOf(items);
    }

    static void requireText(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(label + " is required");
        }
    }
}
