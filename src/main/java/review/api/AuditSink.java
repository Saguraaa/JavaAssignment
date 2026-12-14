package review.api;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@FunctionalInterface
public interface AuditSink {
    void append(Entry entry);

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
