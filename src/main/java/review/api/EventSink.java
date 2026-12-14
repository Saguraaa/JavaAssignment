package review.api;

@FunctionalInterface
public interface EventSink {
    void emit(ExecutionEvent event);

    static EventSink discard() {
        return event -> { };
    }
}
