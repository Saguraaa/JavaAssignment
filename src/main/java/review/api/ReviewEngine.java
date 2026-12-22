package review.api;

import java.util.UUID;

@FunctionalInterface
public interface ReviewEngine {
    /** 执行一次审查，期间通过回调报告进度，结束后返回审查报告。 */
    ReviewReport review(UUID taskId, ReviewRequest request, TaskControl control, EventSink events);
}
