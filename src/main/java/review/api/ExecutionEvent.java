package review.api;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

public record ExecutionEvent(UUID taskId, long sequence, Instant timestamp, String nodeId,
                             String parentNodeId, Stage stage, State state, String batchId,
                             ReviewReport.Agent agent, SourceTools.Name tool,
                             String summary, String parameterSummary, String resultSummary,
                             ModelClient.Usage usage, TaskProgress progress) {
    public enum Stage {
        TASK, STATIC_ANALYSIS, ROUTING, BATCH, EXPERT, MODEL, TOOL, ARBITRATION, DIRECTED_REVIEW, FIX_VALIDATION
    }

    public enum State { QUEUED, STARTED, SUCCEEDED, FAILED, SKIPPED, CANCELLED, DEGRADED }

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
