package review.audit;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import review.api.AuditSink;

public final class TextAuditLog implements AuditSink, AutoCloseable {
    private static final int QUEUE_CAPACITY = 1024;
    private static final int TASK_LIMIT = 128;
    private static final int LINES_PER_TASK = 128;
    private static final System.Logger LOGGER = System.getLogger(TextAuditLog.class.getName());

    private final int queueCapacity;
    private final int taskLimit;
    private final int linesPerTask;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition queueChanged = lock.newCondition();
    private final ArrayDeque<String> pending = new ArrayDeque<>();
    private final LinkedHashMap<UUID, ArrayDeque<String>> recent = new LinkedHashMap<>(16, 0.75f, true);
    private final Thread writer;

    private boolean accepting = true;
    private boolean diskAvailable = true;

    public TextAuditLog(Path directory) {
        this(directory, QUEUE_CAPACITY, TASK_LIMIT, LINES_PER_TASK);
    }

    TextAuditLog(Path directory, int queueCapacity, int taskLimit, int linesPerTask) {
        if (queueCapacity < 1 || taskLimit < 1 || linesPerTask < 1) {
            throw new IllegalArgumentException("Audit capacities must be positive");
        }
        this.queueCapacity = queueCapacity;
        this.taskLimit = taskLimit;
        this.linesPerTask = linesPerTask;
        Path file = Objects.requireNonNull(directory).resolve("audit-" + UUID.randomUUID() + ".txt");
        writer = new Thread(() -> writeFile(file), "review-audit-writer");
        writer.setDaemon(true);
        writer.start();
    }

    @Override
    public void append(Entry entry) {
        String line = AuditLine.format(Objects.requireNonNull(entry));
        lock.lock();
        try {
            // When the disk falls behind, producers wait here without holding the lock.
            while (accepting && diskAvailable && pending.size() == queueCapacity) {
                queueChanged.awaitUninterruptibly();
            }
            if (!accepting) {
                return;
            }
            remember(entry.taskId(), line);
            if (diskAvailable) {
                pending.addLast(line);
                queueChanged.signalAll();
            }
        } finally {
            lock.unlock();
        }
    }

    private void remember(UUID taskId, String line) {
        ArrayDeque<String> taskLines = recent.computeIfAbsent(taskId, ignored -> new ArrayDeque<>());
        if (recent.size() > taskLimit) {
            recent.pollFirstEntry();
        }
        if (taskLines.size() == linesPerTask) {
            taskLines.removeFirst();
        }
        taskLines.addLast(line);
    }

    public List<String> lines(UUID taskId) {
        Objects.requireNonNull(taskId);
        lock.lock();
        try {
            ArrayDeque<String> taskLines = recent.get(taskId);
            return taskLines == null ? List.of() : List.copyOf(taskLines);
        } finally {
            lock.unlock();
        }
    }

    public void forget(UUID taskId) {
        Objects.requireNonNull(taskId);
        lock.lock();
        try {
            recent.remove(taskId);
        } finally {
            lock.unlock();
        }
    }

    private void writeFile(Path file) {
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            try (BufferedWriter output = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                String line;
                while ((line = takeLine()) != null) {
                    output.write(line);
                    output.write('\n');
                    output.flush();
                }
            }
        } catch (IOException | RuntimeException failure) {
            // The exception may contain paths or credentials. Keep the warning generic.
            lock.lock();
            try {
                diskAvailable = false;
                pending.clear();
                queueChanged.signalAll();
            } finally {
                lock.unlock();
            }
            LOGGER.log(System.Logger.Level.WARNING, "Audit file write failed. Recent entries remain available in memory.");
        }
    }

    private String takeLine() {
        lock.lock();
        try {
            while (accepting && pending.isEmpty()) {
                queueChanged.awaitUninterruptibly();
            }
            String line = pending.pollFirst();
            queueChanged.signalAll();
            return line;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        lock.lock();
        try {
            // Once acceptance stops, the writer exits only after taking the queued entries.
            accepting = false;
            queueChanged.signalAll();
        } finally {
            lock.unlock();
        }
        boolean interrupted = false;
        while (writer.isAlive()) {
            try {
                writer.join();
            } catch (InterruptedException interruption) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
