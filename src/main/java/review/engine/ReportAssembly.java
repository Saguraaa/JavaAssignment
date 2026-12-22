package review.engine;

import static review.api.ExecutionEvent.Stage.*;
import static review.api.ExecutionEvent.State.*;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;

import review.api.FixValidator;
import review.api.FixValidator.Replacement;
import review.api.FixValidator.Status;
import review.api.FixValidator.Suggestion;
import review.api.ModelClient.Message;
import review.api.ModelClient.Purpose;
import review.api.ReviewConfig;
import review.api.ReviewReport.Agent;
import review.api.ReviewReport.Conflict;
import review.api.ReviewReport.Degradation;
import review.api.ReviewReport.DegradationType;
import review.api.ReviewReport.Finding;
import review.api.ReviewReport.RelatedLocation;
import review.api.ReviewReport.Severity;
import review.api.ReviewReport.Unverified;
import review.api.ReviewReport.Viewpoint;
import review.api.SourceLocation;
import review.api.SourceSnapshot;
import review.api.TaskControl;
import review.engine.ModelSession.Allowance;
import review.engine.ModelSession.Problem;
import review.engine.ReviewEvidence.Candidate;
import review.engine.ReviewEvidence.Concern;
import review.engine.ReviewEvidence.Objection;
import review.engine.ReviewEvidence.Output;
import review.engine.ReviewEvidence.Quote;
import review.engine.ReviewEvidence.Visibility;

final class ReportAssembly {
    /** 各专家意见合并后的问题、待核实项和冲突记录，供门禁策略生成最终报告。 */
    record Result(List<Finding> findings, List<Unverified> unverified, List<Conflict> conflicts) { }

    /** 同一问题上的不同修复建议或事实异议，连同各方证据交给模型仲裁。 */
    private record Dispute(String id, List<Candidate> candidates, List<Objection> objections,
                           List<Viewpoint> viewpoints, List<Quote> evidence, boolean important) {
        SourceLocation location() {
            return candidates.getFirst().primary();
        }
    }

    /** 单项争议的仲裁意见，说明采纳哪位专家的观点、依据和是否需要复核。 */
    private record Decision(Agent adopted, String rationale, List<Quote> evidence, boolean needsReview) { }

    /** 汇总后保留的问题及其证据，附上仍需静态验证的可选修复方案。 */
    private record Resolved(Candidate candidate, List<Quote> evidence, Replacement replacement) { }

    /** 位置和已知事实都相同的待核实项只保留一份。 */
    private record UnverifiedKey(SourceLocation location, String knownFacts) { }

    // 合并重复意见时，优先保留严重程度更高的描述。
    private static final Comparator<Candidate> PRIORITY = Comparator.comparing(Candidate::severity).reversed()
            .thenComparing(Candidate::agent).thenComparing(candidate -> candidate.primary().path())
            .thenComparingInt(candidate -> candidate.primary().startLine()).thenComparing(Candidate::title);
    private final ReviewConfig config;
    private final SourceSnapshot snapshot;
    private final FixValidator validator;
    private final ReviewEvidence evidence;
    private final ModelSession session;
    private final TaskControl control;
    private final EngineEvents events;
    private final List<Degradation> degradations;

    ReportAssembly(ReviewConfig config, SourceSnapshot snapshot, FixValidator validator, ReviewEvidence evidence,
                   ModelSession session, TaskControl control, EngineEvents events, List<Degradation> degradations) {
        this.config = config;
        this.snapshot = snapshot;
        this.validator = validator;
        this.evidence = evidence;
        this.session = session;
        this.control = control;
        this.events = events;
        this.degradations = degradations;
    }

    /** 合并各专家发现的相同问题，处理意见分歧并核验修复建议。 */
    Result assemble(List<Output> outputs) {
        List<List<Candidate>> groups = new ArrayList<>();
        List<Candidate> candidates = outputs.stream().flatMap(output -> output.findings().stream()).sorted(PRIORITY).toList();
        for (Candidate candidate : candidates) {
            List<Candidate> group = groups.stream().filter(items -> sameIssue(items.getFirst(), candidate)).findFirst()
                    .orElseGet(() -> {
                        List<Candidate> items = new ArrayList<>();
                        groups.add(items);
                        return items;
                    });
            group.add(candidate);
        }
        List<Concern> concerns = new ArrayList<>(outputs.stream().flatMap(output -> output.concerns().stream()).toList());
        List<Objection> objections = outputs.stream().flatMap(output -> output.objections().stream()).toList();
        Map<List<Candidate>, Dispute> disputed = new LinkedHashMap<>();
        for (List<Candidate> group : groups) {
            Dispute dispute = dispute("conflict-" + (disputed.size() + 1), group, objections);
            if (dispute != null) {
                disputed.put(group, dispute);
            }
        }
        Map<String, Decision> initial = decide(List.copyOf(disputed.values()), false);
        List<Dispute> followUp = disputed.values().stream().filter(Dispute::important)
                .filter(dispute -> needsReview(initial.get(dispute.id()))).toList();
        Map<String, Decision> directed = decide(followUp, true);
        List<Conflict> conflicts = new ArrayList<>();
        List<Resolved> resolved = new ArrayList<>();
        for (List<Candidate> group : groups) {
            Candidate candidate = group.getFirst();
            List<Quote> affirmed = group.stream().flatMap(item -> item.evidence().stream()).distinct().toList();
            if (!disputed.containsKey(group)) {
                Replacement replacement = group.stream().map(Candidate::replacement).filter(java.util.Objects::nonNull)
                        .findFirst().orElse(null);
                resolved.add(new Resolved(candidate, affirmed, replacement));
                continue;
            }
            Dispute dispute = disputed.get(group);
            Decision first = initial.get(dispute.id());
            Decision second = directed.get(dispute.id());
            Decision decision = second == null ? first : second;
            Agent adopted = needsReview(decision) ? null : decision.adopted();
            String rationale = decision == null ? "The available evidence did not settle the competing views."
                    : decision.rationale();
            List<Quote> cited = new ArrayList<>(dispute.evidence());
            if (decision != null) {
                cited.addAll(decision.evidence());
            }
            conflicts.add(new Conflict(dispute.id(), dispute.location(), dispute.viewpoints(), related(cited, null),
                    adopted, rationale, second != null));
            Candidate approved = group.stream().filter(item -> item.agent() == adopted).findFirst().orElse(null);
            if (!dispute.objections().isEmpty() && adopted == null) {
                concerns.add(new Concern(candidate.agent(), candidate.primary(), candidate.explanation(), rationale,
                        "Verify the disputed behavior with the missing source context or a reproducing test."));
            } else if (dispute.objections().isEmpty() || approved != null) {
                resolved.add(new Resolved(approved == null ? candidate : approved, affirmed,
                        approved == null ? null : approved.replacement()));
            }
        }
        Set<Replacement> overlaps = overlappingReplacements(resolved);
        List<Finding> findings = new ArrayList<>();
        for (Resolved item : resolved) {
            Candidate candidate = item.candidate();
            Suggestion fix = fix(item.replacement(), overlaps);
            findings.add(new Finding("finding-" + (findings.size() + 1), candidate.agent(), candidate.severity(),
                    candidate.title(), candidate.explanation(), candidate.primary(), related(item.evidence(), candidate.primary()),
                    candidate.recommendation(), fix, candidate.impact()));
        }
        List<Unverified> unverified = new ArrayList<>();
        Set<UnverifiedKey> seen = new HashSet<>();
        for (Concern concern : concerns) {
            if (seen.add(new UnverifiedKey(concern.location(), concern.knownFacts()))) {
                unverified.add(new Unverified("unverified-" + (unverified.size() + 1), concern.agent(), concern.location(),
                        concern.knownFacts(), concern.missingEvidence(), concern.suggestedEvidence()));
            }
        }
        return new Result(findings, unverified, conflicts);
    }

    /** 由模型依据现有证据仲裁，定向复核时还可调用工具补充证据。 */
    private Map<String, Decision> decide(List<Dispute> disputes, boolean directed) {
        if (disputes.isEmpty() || control.isCancelled() || control.remaining().isZero() || session.global() != null) {
            return Map.of();
        }
        var stage = directed ? DIRECTED_REVIEW : ARBITRATION;
        var purpose = directed ? Purpose.DIRECTED_REVIEW : Purpose.ARBITRATION;
        var node = events.start(null, stage, null, null, null,
                directed ? "Seeking evidence on unresolved important conflicts." : "Comparing evidence and recommendations.",
                "Conflicts: " + disputes.size());
        var selected = new LinkedHashMap<String, Dispute>();
        var payload = new ArrayList<Map<String, Object>>();
        String system = directed ? ReviewPrompts.DIRECTED : ReviewPrompts.ARBITRATION;
        int budget = config.limits().contextTokens() - config.limits().outputTokens();
        var specs = directed && config.limits().maxToolRounds() > 0 ? ReviewPrompts.TOOLS : List.<review.api.ModelClient.ToolSpec>of();
        List<Message> messages = ReviewPrompts.messages(system, "[]");
        for (Dispute dispute : disputes) {
            payload.add(Map.of("conflictId", dispute.id(), "primary", dispute.location(), "viewpoints", dispute.viewpoints(),
                    "evidence", dispute.evidence(), "factualDispute", !dispute.objections().isEmpty(),
                    "important", dispute.important()));
            List<Message> test = ReviewPrompts.messages(system, ReviewPrompts.JSON.toJson(payload));
            if (ReviewPrompts.estimate(test, specs) <= budget) {
                selected.put(dispute.id(), dispute);
                messages = test;
            } else {
                payload.removeLast();
            }
        }
        if (selected.size() < disputes.size()) {
            degradations.add(new Degradation(DegradationType.ARBITRATION, null,
                    "The model context budget prevented review of some conflicts."));
        }
        if (selected.isEmpty()) {
            events.finish(node, DEGRADED, "Conflict evidence exceeds the model context budget.", null, null);
            return Map.of();
        }
        var visibility = new Visibility(List.of());
        selected.values().forEach(dispute -> dispute.evidence().forEach(visibility::record));
        try {
            Map<String, Decision> decisions = session.run(node, purpose, messages, directed ? visibility : null,
                    Allowance.reserving(0), response -> readDecisions(response, selected, visibility));
            long adopted = decisions.values().stream().filter(decision -> !needsReview(decision)).count();
            events.finish(node, SUCCEEDED, "Conflict review completed.", "Decisions: " + decisions.size()
                    + ", adopted recommendations: " + adopted, null);
            return decisions;
        } catch (CancellationException | TaskControl.DeadlineExceeded stopped) {
            events.finish(node, stopped instanceof CancellationException ? CANCELLED : FAILED,
                    "Conflict review stopped.", null, null);
            return Map.of();
        } catch (Problem failure) {
            degradations.add(new Degradation(DegradationType.ARBITRATION, null, failure.getMessage()));
            events.finish(node, DEGRADED, failure.getMessage(), null, null);
            return Map.of();
        }
    }

    private Map<String, Decision> readDecisions(String json, Map<String, Dispute> disputes, Visibility visibility) {
        Map<String, Decision> result = new HashMap<>();
        for (var entry : ReviewEvidence.array(ReviewEvidence.object(json), "decisions", true)) {
            var item = entry.getAsJsonObject();
            String id = ReviewEvidence.required(item, "conflictId");
            Dispute dispute = disputes.get(id);
            String agent = ReviewEvidence.optional(item, "adoptedAgent");
            Agent adopted = agent == null ? null : Agent.valueOf(agent);
            if (dispute == null || (adopted != null && dispute.viewpoints().stream().noneMatch(view -> view.agent() == adopted))) {
                throw new IllegalArgumentException("Decision references an unknown conflict or agent");
            }
            var flag = item.get("requiresReview");
            if (flag != null && (!flag.isJsonPrimitive() || !flag.getAsJsonPrimitive().isBoolean())) {
                throw new IllegalArgumentException("Invalid directed review flag");
            }
            List<Quote> cited = evidence.readQuotes(item, visibility);
            if (result.putIfAbsent(id, new Decision(cited.isEmpty() ? null : adopted,
                    ReviewEvidence.required(item, "rationale"), cited, flag != null && flag.getAsBoolean())) != null) {
                throw new IllegalArgumentException("Duplicate conflict decision");
            }
        }
        return Map.copyOf(result);
    }

    /** 标记修改范围冲突的建议，对其余替换方案逐一进行静态验证。 */
    private Suggestion fix(Replacement replacement, Set<Replacement> overlaps) {
        if (replacement == null) {
            return null;
        }
        if (overlaps.contains(replacement)) {
            return new Suggestion(Status.CONFLICT, replacement, "The suggested replacement overlaps another finding's replacement.");
        }
        if (control.isCancelled() || control.remaining().isZero()) {
            return new Suggestion(Status.REFERENCE_ONLY, replacement, "The review ended before the replacement was validated.");
        }
        var node = events.start(null, FIX_VALIDATION, null, null, null, "Validating a local replacement.", null);
        try {
            var preview = validator.preview(snapshot, snapshot.version(), List.of(replacement), control);
            control.check();
            events.finish(node, preview.status() == Status.VERIFIED ? SUCCEEDED : DEGRADED,
                    "Replacement validation completed.", preview.status().toString(), null);
            return new Suggestion(preview.status(), replacement, preview.reason());
        } catch (CancellationException | TaskControl.DeadlineExceeded stopped) {
            events.finish(node, stopped instanceof CancellationException ? CANCELLED : FAILED,
                    "Replacement validation stopped.", null, null);
        } catch (RuntimeException failure) {
            events.finish(node, DEGRADED, "Replacement validation was unavailable.", null, null);
        }
        return new Suggestion(Status.REFERENCE_ONLY, replacement, "Static verification did not complete.");
    }

    private static boolean sameIssue(Candidate a, Candidate b) {
        if (ReviewEvidence.overlaps(a.primary(), b.primary())) {
            return a.issueKey().equals(b.issueKey()) || a.title().strip().equalsIgnoreCase(b.title().strip());
        }
        return a.issueKey().equals(b.issueKey()) && cites(a, b.primary()) && cites(b, a.primary());
    }

    private static boolean cites(Candidate candidate, SourceLocation location) {
        return candidate.evidence().stream().anyMatch(quote -> ReviewEvidence.overlaps(quote.location(), location));
    }

    /** 找出对同一问题的不同修改建议，以及对问题是否成立的异议。 */
    private static Dispute dispute(String id, List<Candidate> group, List<Objection> objections) {
        Candidate first = group.getFirst();
        Map<Agent, String> opinions = new EnumMap<>(Agent.class);
        for (Candidate candidate : group) {
            if (candidate.recommendation() != null) {
                opinions.putIfAbsent(candidate.agent(), candidate.recommendation());
            }
        }
        List<Objection> opposing = objections.stream().filter(objection -> first.issueKey().equals(objection.issueKey())
                && group.stream().anyMatch(candidate -> ReviewEvidence.overlaps(candidate.primary(), objection.primary()))
                && group.stream().noneMatch(candidate -> candidate.agent() == objection.agent())).toList();
        if (!opposing.isEmpty()) {
            group.forEach(candidate -> opinions.putIfAbsent(candidate.agent(), candidate.explanation()));
            opposing.forEach(objection -> opinions.putIfAbsent(objection.agent(), objection.recommendation()));
        } else if (opinions.values().stream().distinct().count() < 2) {
            return null;
        }
        List<Viewpoint> viewpoints = opinions.entrySet().stream().map(view -> new Viewpoint(view.getKey(), view.getValue())).toList();
        List<Quote> allEvidence = new ArrayList<>();
        group.forEach(candidate -> allEvidence.addAll(candidate.evidence()));
        opposing.forEach(objection -> allEvidence.addAll(objection.evidence()));
        return new Dispute(id, group, opposing, viewpoints, allEvidence.stream().distinct().toList(),
                !opposing.isEmpty() || first.severity().compareTo(Severity.HIGH) >= 0);
    }

    private static boolean needsReview(Decision decision) {
        return decision == null || decision.adopted() == null || decision.needsReview();
    }

    private static List<RelatedLocation> related(List<Quote> evidence, SourceLocation primary) {
        return evidence.stream().filter(quote -> !quote.location().equals(primary)).map(Quote::asRelated).distinct().toList();
    }

    private static Set<Replacement> overlappingReplacements(List<Resolved> resolved) {
        List<Replacement> replacements = resolved.stream().map(Resolved::replacement).filter(java.util.Objects::nonNull)
                .sorted(Comparator.comparing((Replacement fix) -> fix.location().path())
                        .thenComparingInt(fix -> fix.location().startLine())).toList();
        Set<Replacement> result = new HashSet<>();
        Replacement farthest = null;
        for (Replacement current : replacements) {
            boolean overlaps = farthest != null && ReviewEvidence.overlaps(farthest.location(), current.location());
            if (overlaps) {
                result.add(farthest);
                result.add(current);
            }
            if (!overlaps || current.location().endLine() >= farthest.location().endLine()) {
                farthest = current;
            }
        }
        return result;
    }
}
