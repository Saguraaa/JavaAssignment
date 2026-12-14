package review.api;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

public record TaskControl(Instant deadline, BooleanSupplier cancelled) {
    public TaskControl {
        Objects.requireNonNull(deadline, "deadline");
        Objects.requireNonNull(cancelled, "cancelled");
    }

    public static TaskControl forDuration(Duration duration) {
        return new TaskControl(Instant.now().plus(duration), () -> false);
    }

    public boolean isCancelled() {
        return cancelled.getAsBoolean() || Thread.currentThread().isInterrupted();
    }

    public Duration remaining() {
        Duration duration = Duration.between(Instant.now(), deadline);
        return duration.isNegative() ? Duration.ZERO : duration;
    }

    public void check() {
        if (isCancelled()) {
            throw new CancellationException("Review cancelled");
        }
        if (remaining().isZero()) {
            throw new DeadlineExceeded();
        }
    }

    public static final class DeadlineExceeded extends RuntimeException {
        public DeadlineExceeded() {
            super("Review deadline exceeded");
        }
    }
}
