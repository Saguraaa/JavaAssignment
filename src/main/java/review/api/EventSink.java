package review.api;

@FunctionalInterface
public interface EventSink {
    /** 将审查进度交给调用方，由调用方决定如何保存和推送。 */
    void emit(ExecutionEvent event);

    static EventSink discard() {
        return event -> { };
    }
}
