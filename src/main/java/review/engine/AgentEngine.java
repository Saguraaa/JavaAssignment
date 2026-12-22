package review.engine;

import static review.api.ExecutionEvent.Stage.*;
import static review.api.ExecutionEvent.State.*;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import review.api.EventSink;
import review.api.FixValidator;
import review.api.ModelClient;
import review.api.ModelClient.Purpose;
import review.api.ReviewConfig;
import review.api.ReviewEngine;
import review.api.ReviewReport;
import review.api.ReviewReport.Agent;
import review.api.ReviewReport.Check;
import review.api.ReviewReport.CheckStatus;
import review.api.ReviewReport.Degradation;
import review.api.ReviewReport.DegradationType;
import review.api.ReviewRequest;
import review.api.SourceSnapshot;
import review.api.SourceTools;
import review.api.StaticAnalyzer;
import review.api.StaticAnalyzer.Analysis;
import review.api.StaticAnalyzer.FileAnalysis;
import review.api.TaskControl;
import review.engine.EngineEvents.Node;
import review.engine.ModelSession.Allowance;
import review.engine.ModelSession.Problem;
import review.engine.ReviewEvidence.Output;
import review.engine.ReviewEvidence.Visibility;
import review.engine.ReviewPrompts.Batch;

public final class AgentEngine implements ReviewEngine {
    private static final String BUG_FOCUS = "核查正确性、异常及边界情况，并用提交源码核实疑点。";
    private static final String CANCEL_REASON = "Review cancelled.";
    private static final String TIME_REASON = "Review deadline exceeded.";
    // 各次审查共用的配置和服务，单次任务的状态由 Run 保存。
    private final ReviewConfig config;
    private final StaticAnalyzer analyzer;
    private final SourceTools tools;
    private final FixValidator validator;
    private final ModelClient model;

    public AgentEngine(ReviewConfig config, StaticAnalyzer analyzer, SourceTools tools, FixValidator validator,
                       ModelClient model) {
        this.config = Objects.requireNonNull(config);
        this.analyzer = Objects.requireNonNull(analyzer);
        this.tools = Objects.requireNonNull(tools);
        this.validator = Objects.requireNonNull(validator);
        this.model = Objects.requireNonNull(model);
    }

    /** 为本次审查单独保存执行状态，采用调用方和引擎中较早的截止时间。 */
    @Override
    public ReviewReport review(UUID taskId, ReviewRequest request, TaskControl caller, EventSink sink) {
        Instant configuredDeadline = Instant.now().plus(config.limits().reviewTimeout());
        Instant deadline = caller.deadline().isBefore(configuredDeadline) ? caller.deadline() : configuredDeadline;
        return new Run(taskId, request, new TaskControl(deadline, caller::isCancelled), sink).review();
    }

    private final class Run {
        private final UUID taskId;
        private final ReviewRequest request;
        private final SourceSnapshot snapshot;
        private final TaskControl control;
        private final EngineEvents events;
        // 记录哪些环节未能完整执行，供最终报告说明审查范围。
        private final List<Degradation> degradations = new ArrayList<>();

        Run(UUID taskId, ReviewRequest request, TaskControl control, EventSink sink) {
            this.taskId = taskId;
            this.request = request;
            this.snapshot = request.snapshot();
            this.control = control;
            this.events = new EngineEvents(taskId, sink);
        }

        /** 根据静态分析结果分批审查，汇总专家意见后交给门禁策略生成报告。 */
        ReviewReport review() {
            try {
                Analysis analysis = analyze();
                ReviewEvidence evidence = new ReviewEvidence(request, snapshot, analysis);
                ModelSession session = new ModelSession(model, tools, snapshot, analysis, control, events, config);
                List<Batch> batches = ReviewPrompts.batches(request, analysis,
                        config.limits().contextTokens() - config.limits().outputTokens(), config.limits().maxToolRounds() > 0);
                List<PlannedBatch> plan = new ArrayList<>();
                int requiredRemaining = (int) batches.stream().filter(batch -> !batch.oversized()).count();
                    for (Batch batch : batches) {
                    if (!batch.oversized()) {
                        requiredRemaining--;
                    }
                    plan.add(runRequired(batch, analysis, session, evidence, requiredRemaining));
                }
                runOptional(plan, session, evidence);
                List<Check> checks = new ArrayList<>();
                List<Output> outputs = new ArrayList<>();
                for (PlannedBatch batch : plan) {
                    for (ExpertCheck check : batch.checks().values()) {
                        checks.add(new Check(batch.batch().id(), check.agent, batch.batch().paths(), check.status, check.reason));
                        outputs.add(check.output);
                        if (check.output.hasRejections()) {
                            degrade(DegradationType.MODEL, batch.batch().id(),
                                    check.agent + " · " + check.output.rejectionSummary());
                        }
                    }
                    boolean incomplete = batch.checks().values().stream().anyMatch(check -> check.status == CheckStatus.FAILED
                            || check.status == CheckStatus.NOT_RUN);
                    events.finish(batch.node(), incomplete ? control.isCancelled() ? CANCELLED : FAILED : SUCCEEDED,
                            incomplete ? "Some scheduled checks did not complete." : "Scheduled checks completed.", null, null);
                }
                var merged = new ReportAssembly(config, snapshot, validator, evidence, session, control, events,
                        degradations).assemble(outputs);
                if (session.global() != null) {
                    degrade(DegradationType.MODEL, null, session.global().getMessage());
                }
                return config.gatePolicy().report(taskId, request, checks, merged.findings(), merged.unverified(),
                        degradations, merged.conflicts(), control.isCancelled());
            } finally {
                events.seal(control.isCancelled());
            }
        }

        private Analysis analyze() {
            if (stopped(null) != null) {
                events.skip(null, STATIC_ANALYSIS, null, null, stopped(null));
                return new Analysis(Map.of(), List.of(), false);
            }
            Node node = events.start(null, STATIC_ANALYSIS, null, null, null, "Analyzing submitted Java source.",
                    "Submitted files: " + snapshot.files().size());
            try {
                Analysis analysis = Objects.requireNonNull(analyzer.analyze(snapshot, control));
                if (analysis.compilationCompleted()) {
                    events.finish(node, SUCCEEDED, "Static analysis completed.", "Analyzed files: " + analysis.files().size(), null);
                } else {
                    String reason = "Static analysis is incomplete. Experts will review the available source and evidence.";
                    degrade(DegradationType.ANALYSIS, null, reason);
                    events.finish(node, DEGRADED, reason, "Analyzed files: " + analysis.files().size(), null);
                }
                return analysis;
            } catch (CancellationException | TaskControl.DeadlineExceeded stopped) {
                events.finish(node, stopped instanceof CancellationException ? CANCELLED : FAILED,
                        stopped instanceof CancellationException ? CANCEL_REASON : TIME_REASON, null, null);
            } catch (RuntimeException failed) {
                String reason = "Static analysis failed. Experts will review the submitted source.";
                degrade(DegradationType.ANALYSIS, null, reason);
                events.finish(node, DEGRADED, reason, null, null);
            }
            return new Analysis(Map.of(), List.of(), false);
        }

        /** 为当前批次选定专家并优先检查缺陷，为后续批次保留必需的模型调用次数。 */
        private PlannedBatch runRequired(Batch batch, Analysis analysis, ModelSession session, ReviewEvidence evidence,
                                         int requiredRemaining) {
            Node node = events.start(null, BATCH, batch.id(), null, null, "Preparing review batch.",
                    "Target files: " + batch.paths().size());
            String reason = stopped(session);
            Map<Agent, String> selected = Map.of(Agent.BUG, BUG_FOCUS);
            if (batch.oversized()) {
                reason = "The full target and required review context exceed the model context budget. Narrow the review scope.";
                degrade(DegradationType.CONTEXT, batch.id(), String.join(", ", batch.paths()) + " · " + reason);
                events.skip(node, ROUTING, batch.id(), null, reason);
            } else if (reason != null) {
                events.skip(node, ROUTING, batch.id(), null, reason);
            } else {
                if (batch.reduced()) {
                    degrade(DegradationType.CONTEXT, batch.id(), "Reviewed the target in full with a summary of other files.");
                }
                selected = route(batch, node, session, analysis, requiredRemaining + 1);
            }
            Map<Agent, ExpertCheck> checks = new EnumMap<>(Agent.class);
            for (Agent agent : Agent.values()) {
                var check = new ExpertCheck(agent, selected.get(agent));
                checks.put(agent, check);
                if (check.focus == null) {
                    check.finish(CheckStatus.SKIPPED, "This expert was not selected for the batch.");
                    events.skip(node, EXPERT, batch.id(), agent, check.reason);
                } else if (reason != null) {
                    check.finish(CheckStatus.NOT_RUN, reason);
                    events.skip(node, EXPERT, batch.id(), agent, reason);
                }
            }
            var planned = new PlannedBatch(batch, node, checks);
            runExpert(planned, checks.get(Agent.BUG), session, evidence, requiredRemaining);
            return planned;
        }

        /** 让模型选择专家并指定检查重点，路由失败且任务仍可继续时改用本地规则。 */
        private Map<Agent, String> route(Batch batch, Node parent, ModelSession session, Analysis analysis, int reserved) {
            Node node = events.start(parent, ROUTING, batch.id(), null, null, "Selecting review experts.", null);
            try {
                Map<Agent, String> selected = session.run(node, Purpose.ROUTER, ReviewPrompts.router(batch), null,
                        Allowance.reserving(reserved), AgentEngine::parseRoute);
                events.finish(node, SUCCEEDED, "Expert plan selected.", selected.keySet().toString(), null);
                return selected;
            } catch (CancellationException | TaskControl.DeadlineExceeded stopped) {
                events.finish(node, stopped instanceof CancellationException ? CANCELLED : FAILED,
                        stopped instanceof CancellationException ? CANCEL_REASON : TIME_REASON, null, null);
                return Map.of(Agent.BUG, BUG_FOCUS);
            } catch (Problem failed) {
                if (session.global() != null) {
                    events.finish(node, FAILED, failed.getMessage(), null, null);
                    return Map.of(Agent.BUG, BUG_FOCUS);
                }
                String reason = "Local rules selected experts after routing failed. " + failed.getMessage();
                degrade(DegradationType.ROUTER, batch.id(), reason);
                Map<Agent, String> selected = localRoute(batch, analysis);
                events.finish(node, DEGRADED, reason, selected.keySet().toString(), null);
                return selected;
            }
        }

        /** 优先处理完各批次的缺陷检查后，按并发上限运行其余已选专家。 */
        private void runOptional(List<PlannedBatch> plan, ModelSession session, ReviewEvidence evidence) {
            List<Runnable> work = new ArrayList<>();
            for (PlannedBatch batch : plan) {
                batch.checks().values().stream().filter(check -> check.agent != Agent.BUG && check.status == null)
                        .forEach(check -> work.add(() -> runExpert(batch, check, session, evidence, 0)));
            }
            if (work.isEmpty()) {
                return;
            }
            try (var workers = Executors.newFixedThreadPool(Math.min(work.size(), config.model().parallelRequests()),
                    Thread.ofVirtual().name("review-expert-", 1).factory())) {
                work.forEach(workers::execute);
            }
            for (PlannedBatch batch : plan) {
                for (ExpertCheck check : batch.checks().values()) {
                    if (check.status == null) {
                        String reason = stopped(session);
                        check.finish(CheckStatus.NOT_RUN, reason == null ? "The expert did not start." : reason);
                        events.skip(batch.node(), EXPERT, batch.batch().id(), check.agent, check.reason);
                    }
                }
            }
        }

        /** 按专家职责发起审查，核对回复中的证据并记录本项检查的执行状态。 */
        private void runExpert(PlannedBatch planned, ExpertCheck check, ModelSession session, ReviewEvidence evidence,
                               int reserved) {
            if (check.status != null) {
                return;
            }
            Batch batch = planned.batch();
            String stopped = stopped(session);
            if (stopped != null) {
                check.finish(CheckStatus.NOT_RUN, stopped);
                events.skip(planned.node(), EXPERT, batch.id(), check.agent, stopped);
                return;
            }
            Node node = events.start(planned.node(), EXPERT, batch.id(), check.agent, null, "Running expert review.", null);
            AtomicBoolean called = new AtomicBoolean();
            try {
                var visibility = new Visibility(batch.fullPaths());
                check.output = session.run(node, Purpose.valueOf(check.agent.name()),
                        ReviewPrompts.expert(batch, check.agent, check.focus), visibility,
                        new Allowance(() -> reserved, () -> called.set(true)),
                        response -> evidence.parseExpert(response, check.agent, batch.paths(), visibility));
                check.finish(CheckStatus.SUCCEEDED, null);
                events.finish(node, SUCCEEDED, "Expert review completed.", "Evidence-backed findings: "
                        + check.output.findings().size() + ", pending verification: " + check.output.concerns().size()
                        + ". " + check.output.rejectionSummary(), null);
            } catch (CancellationException | TaskControl.DeadlineExceeded | Problem failed) {
                String reason = failed instanceof CancellationException ? CANCEL_REASON
                        : failed instanceof TaskControl.DeadlineExceeded ? TIME_REASON : failed.getMessage();
                check.finish(called.get() ? CheckStatus.FAILED : CheckStatus.NOT_RUN, reason);
                events.finish(node, failed instanceof CancellationException ? CANCELLED : FAILED, reason, null, null);
            }
        }

        private String stopped(ModelSession session) {
            if (control.isCancelled()) {
                return CANCEL_REASON;
            }
            if (control.remaining().isZero()) {
                return TIME_REASON;
            }
            return session == null || session.global() == null ? null : session.global().getMessage();
        }

        private void degrade(DegradationType type, String batch, String reason) {
            degradations.add(new Degradation(type, batch, reason));
        }
    }

    /** 解析专家名单，补上路由器遗漏的缺陷检查。 */
    private static Map<Agent, String> parseRoute(String json) {
        var result = new EnumMap<Agent, String>(Agent.class);
        var experts = ReviewEvidence.array(ReviewEvidence.object(json), "experts", true);
        for (var entry : experts) {
            var item = entry.getAsJsonObject();
            Agent agent = Agent.valueOf(ReviewEvidence.required(item, "agent"));
            String hint = ReviewEvidence.required(item, "focusHint");
            int end = hint.offsetByCodePoints(0, Math.min(hint.codePointCount(0, hint.length()),
                    ReviewPrompts.MAX_FOCUS_CHARS / 2));
            if (result.putIfAbsent(agent, hint.substring(0, end)) != null) {
                throw new IllegalArgumentException("Duplicate router expert");
            }
        }
        result.putIfAbsent(Agent.BUG, BUG_FOCUS);
        return result;
    }

    private static Map<Agent, String> localRoute(Batch batch, Analysis analysis) {
        var selected = new EnumMap<Agent, String>(Agent.class);
        selected.put(Agent.BUG, BUG_FOCUS);
        List<FileAnalysis> facts = batch.paths().stream().map(analysis.files()::get).filter(Objects::nonNull).toList();
        if (facts.stream().anyMatch(file -> !file.loops().isEmpty())) {
            selected.put(Agent.PERFORMANCE, "核查循环、重复计算和资源消耗。");
        }
        if (facts.stream().anyMatch(file -> file.methods().size() >= 4
                || file.methods().stream().anyMatch(method -> method.location().endLine() - method.location().startLine() >= 25))) {
            selected.put(Agent.STYLE, "核查较长方法、命名和可维护性。");
        }
        if (batch.paths().size() > 1 || facts.stream().anyMatch(file -> file.types().size() > 1
                || file.calls().stream().anyMatch(call -> call.declaration() != null
                        && !call.location().path().equals(call.declaration().path())))) {
            selected.put(Agent.ARCHITECTURE, "核查类型和文件间的职责、依赖及耦合。");
        }
        return selected;
    }

    /** 把同一批源码、执行节点和专家检查计划关联起来，供后续调度和汇总。 */
    private record PlannedBatch(Batch batch, Node node, Map<Agent, ExpertCheck> checks) { }

    private static final class ExpertCheck {
        final Agent agent;
        final String focus;
        volatile CheckStatus status;
        String reason;
        Output output = Output.empty();

        ExpertCheck(Agent agent, String focus) {
            this.agent = agent;
            this.focus = focus;
        }

        void finish(CheckStatus status, String reason) {
            this.reason = reason;
            this.status = status;
        }
    }
}
