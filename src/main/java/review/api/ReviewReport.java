package review.api;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** 一次审查对指定版本源码给出的报告，分别记录检查完成情况、代码质量和门禁决定。 */
public record ReviewReport(UUID taskId, String sourceVersion, ExecutionStatus executionStatus,
                           Quality quality, Gate gate, List<Finding> findings,
                           List<Unverified> unverified, List<Check> checks,
                           List<Degradation> degradations, List<Conflict> conflicts) {
    /** 整项审查的完成情况，与代码质量分开记录。 */
    public enum ExecutionStatus {
        COMPLETED, // 计划内的检查均已完成
        PARTIAL,   // 有检查成功，但仍有计划内检查未完成
        FAILED,    // 没有检查成功完成
        CANCELLED  // 审查已取消
    }

    /** 根据已确认问题和检查完整性评估代码质量。 */
    public enum Quality {
        PASS,   // 未发现达到警告级别的问题
        WARN,   // 存在警告或可选检查未完成
        BLOCK,  // 已确认的问题达到阻断级别
        UNKNOWN // 缺少足够的检查结果，无法判断
    }

    /** 门禁对后续流程的决定。 */
    public enum Decision {
        ALLOW, // 允许继续，报告仍可能包含警告
        WARN,  // 允许继续，但需留意未完成的可选检查
        BLOCK  // 阻止流程继续
    }

    /** 问题按严重程度从低到高排列，供门禁比较。 */
    public enum Severity {
        INFO,    // 提示信息
        LOW,     // 低风险问题
        MEDIUM,  // 中等风险问题
        HIGH,    // 高风险问题
        CRITICAL // 最高风险问题
    }

    /** 负责出具审查意见的专家角色。 */
    public enum Agent {
        BUG,         // 逻辑错误和边界条件
        PERFORMANCE, // 运行效率和资源使用
        STYLE,       // 命名、可读性与可维护性
        ARCHITECTURE // 模块职责、依赖与耦合
    }

    /** 某位专家在一个批次中的最终检查状态。 */
    public enum CheckStatus {
        SUCCEEDED, // 检查已完成，允许结果为空
        SKIPPED,   // 本批未选中该专家
        FAILED,    // 已尝试执行，但检查失败
        NOT_RUN    // 已安排检查，但未能开始
    }

    /** 本次审查中能力受限的环节。 */
    public enum DegradationType {
        ROUTER,      // 专家路由异常，改用本地规则
        ARBITRATION, // 专家分歧未能正常仲裁
        ANALYSIS,    // 静态分析失败或结果不完整
        CONTEXT,     // 可提供的源码上下文受限
        MODEL        // 模型调用或回复校验异常
    }

    /** 问题与本次代码变更的关系。 */
    public enum Impact {
        GENERAL,    // 常规审查，不区分变更影响
        INTRODUCED, // 本次修改引入的新问题
        WORSENED    // 本次修改加重了原有问题
    }

    /** 门禁报告中需要说明的原因。 */
    public enum ReasonCode {
        CONFIRMED_FINDING,         // 已确认的问题达到警告或阻断级别
        REQUIRED_CHECK_INCOMPLETE, // 必做的缺陷检查未完成
        ALL_CHECKS_FAILED,         // 没有任何计划内检查成功
        OPTIONAL_CHECK_INCOMPLETE, // 已选的可选检查未完成
        CANCELLED,                 // 任务被取消
        DEGRADED                   // 审查过程存在降级
    }

    /** 补充证据所在的源码位置及其与问题的关系，可以引用上下文文件。 */
    public record RelatedLocation(SourceLocation location, String relationship) {
        public RelatedLocation {
            Objects.requireNonNull(location, "location");
            requireText(relationship, "relationship");
        }
    }

    /** 已确认的问题，主位置必须落在待审文件中，修复建议只能修改该文件。 */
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

    /** 证据不足的待核实项，说明已知事实和还需补充的证据，不参与门禁判定。 */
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

    /** 一位专家对一批待审文件的最终检查状态，供门禁判断是否漏检。 */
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

    /** 记录审查能力受限的环节和原因，影响特定批次时附上批次编号。 */
    public record Degradation(DegradationType type, String batchId, String reason) {
        public Degradation {
            Objects.requireNonNull(type, "type");
            requireText(reason, "degradation reason");
        }
    }

    /** 一位专家对争议问题提出的意见，供仲裁时逐项比较。 */
    public record Viewpoint(Agent agent, String recommendation) {
        public Viewpoint {
            Objects.requireNonNull(agent, "agent");
            requireText(recommendation, "recommendation");
        }
    }

    /** 同一问题上的专家分歧及裁决依据，只有采纳了某方意见时才填写 adoptedAgent。 */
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

    /** 门禁决定及其依据，命令行客户端据此向持续集成流程返回退出码。 */
    public record Gate(Decision decision, List<GateReason> reasons) {
        public Gate {
            Objects.requireNonNull(decision, "decision");
            reasons = list(reasons);
        }
    }

    /** 一条门禁依据，可关联具体问题的位置，或指出哪个批次的专家检查未完成。 */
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

    /** 对照提交快照核验报告版本、审查范围、证据位置和修复目标。 */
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
