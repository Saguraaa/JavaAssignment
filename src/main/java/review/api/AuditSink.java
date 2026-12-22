package review.api;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@FunctionalInterface
public interface AuditSink {
    /** 接收审查活动的摘要，供日志模块记录。 */
    void append(Entry entry);

    /** 单次操作的审计摘要，保留事件发生时的任务号和线程号，便于追查并发调用。 */
    record Entry(UUID taskId, Instant timestamp, long threadId, ExecutionEvent.Stage stage,
                 ExecutionEvent.State state, String action, String summary, Long elapsedMillis,
                 ModelClient.Usage usage) {
        public Entry {
            Objects.requireNonNull(taskId, "taskId");
            Objects.requireNonNull(timestamp, "timestamp");
            Objects.requireNonNull(stage, "stage");
            Objects.requireNonNull(state, "state");
            ReviewReport.requireText(action, "audit action");
            ReviewReport.requireText(summary, "audit summary");
            if (threadId < 1 || (elapsedMillis != null && elapsedMillis < 0)) {
                throw new IllegalArgumentException("Invalid audit thread identifier or duration");
            }
        }
    }

    static AuditSink discard() {
        return entry -> { };
    }
}
