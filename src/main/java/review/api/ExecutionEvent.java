package review.api;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** 记录执行节点的一次状态变化，工作台按任务内序号回放事件，并用父子节点还原调用关系。 */
public record ExecutionEvent(UUID taskId, long sequence, Instant timestamp, String nodeId,
                             String parentNodeId, Stage stage, State state, String batchId,
                             ReviewReport.Agent agent, SourceTools.Name tool,
                             String summary, String parameterSummary, String resultSummary,
                             ModelClient.Usage usage, TaskProgress progress) {
    /** 事件所属的审查阶段。 */
    public enum Stage {
        TASK,            // 整个审查任务
        STATIC_ANALYSIS, // 解析源码并收集编译诊断
        ROUTING,         // 选择本批的审查专家
        BATCH,           // 处理一批目标文件
        EXPERT,          // 执行某位专家的检查
        MODEL,           // 请求模型并处理回复
        TOOL,            // 调用只读源码工具
        ARBITRATION,     // 仲裁专家之间的分歧
        DIRECTED_REVIEW, // 针对未决争议补充复核
        FIX_VALIDATION   // 静态验证修复建议
    }

    /** 当前执行节点的状态。 */
    public enum State {
        QUEUED,    // 正在排队
        STARTED,   // 已开始执行
        SUCCEEDED, // 执行成功
        FAILED,    // 执行失败
        SKIPPED,   // 本次跳过该步骤
        CANCELLED, // 执行已取消
        DEGRADED   // 仅完成部分工作或使用了备用方案
    }

    /** 任务入队时记录排队位置，离队时将位置置零并记录实际等待时长。 */
    public record TaskProgress(int queuePosition, long waitedMillis) {
        public TaskProgress {
            if (queuePosition < 0 || waitedMillis < 0) {
                throw new IllegalArgumentException("Invalid queue progress");
            }
        }
    }

    public ExecutionEvent {
        Objects.requireNonNull(taskId, "taskId");
        if (sequence < 0) {
            throw new IllegalArgumentException("Event sequence cannot be negative");
        }
        Objects.requireNonNull(timestamp, "timestamp");
        ReviewReport.requireText(nodeId, "node id");
        Objects.requireNonNull(stage, "stage");
        Objects.requireNonNull(state, "state");
        ReviewReport.requireText(summary, "event summary");
    }

    /** 为事件附上任务内序号，供客户端断线续接和去重。 */
    public ExecutionEvent withSequence(long number) {
        return new ExecutionEvent(taskId, number, timestamp, nodeId, parentNodeId, stage, state,
                batchId, agent, tool, summary, parameterSummary, resultSummary, usage, progress);
    }

    public static ExecutionEvent of(UUID taskId, String nodeId, String parentNodeId, Stage stage,
                                    State state, String summary) {
        return new ExecutionEvent(taskId, 0, Instant.now(), nodeId, parentNodeId, stage, state,
                null, null, null, summary, null, null, null, null);
    }
}
