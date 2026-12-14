package review.api;

import java.util.UUID;

@FunctionalInterface
public interface ReviewEngine {
    ReviewReport review(UUID taskId, ReviewRequest request, TaskControl control, EventSink events);
}
