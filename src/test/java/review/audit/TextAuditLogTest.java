package review.audit;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import review.api.AuditSink;
import review.api.ExecutionEvent.Stage;
import review.api.ExecutionEvent.State;
import review.api.ModelClient;

public final class TextAuditLogTest {
    private TextAuditLogTest() { }

    public static void main(String[] args) throws Exception {
        Path scratch = Files.createTempDirectory("review-audit-test-");
        try {
            preservesConcurrentEntries(scratch.resolve("concurrent"));
            omitsRawInputs(scratch.resolve("redaction"));
            boundsDisplay(scratch.resolve("retention"));
            drainsWhenClosing(scratch.resolve("closing"));
            handlesDiskFailure(scratch.resolve("bad-path"));
            System.out.println("TextAuditLogTest passed");
        } finally {
            try (var paths = Files.walk(scratch)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
    }

    private static void preservesConcurrentEntries(Path directory) throws Exception {
        int producers = 8;
        int entries = 75;
        List<UUID> tasks = new ArrayList<>();
        List<Long> producerIds = new ArrayList<>();
        try (TextAuditLog log = new TextAuditLog(directory, 2, producers, entries);
             var executor = Executors.newFixedThreadPool(producers)) {
            var start = new CountDownLatch(1);
            List<Future<Long>> writers = new ArrayList<>();
            for (int index = 0; index < producers; index++) {
                UUID task = UUID.randomUUID();
                tasks.add(task);
                writers.add(executor.submit(() -> {
                    start.await();
                    for (int number = 0; number < entries; number++) {
                        log.append(entry(task, State.SUCCEEDED, "MODEL", "SUCCEEDED agent=BUG", number));
                    }
                    return Thread.currentThread().threadId();
                }));
            }
            start.countDown();
            for (Future<Long> writer : writers) {
                producerIds.add(writer.get(10, TimeUnit.SECONDS));
            }
            require(new HashSet<>(producerIds).size() == producers, "Expected independent producer threads");
            for (UUID task : tasks) {
                List<String> display = log.lines(task);
                require(display.size() == entries, "In-memory entries lost under concurrent load");
                require(display.stream().allMatch(line -> line.contains(" taskId=" + task + " ")),
                        "Display included another task's entries");
            }
            require(log.lines(UUID.randomUUID()).isEmpty(), "An unknown task received logs");
        }
        List<String> persisted = readFile(directory);
        require(persisted.size() == producers * entries, "Concurrent entries lost or duplicated on disk");
        for (int taskIndex = 0; taskIndex < tasks.size(); taskIndex++) {
            UUID task = tasks.get(taskIndex);
            long producerId = producerIds.get(taskIndex);
            List<String> forTask = persisted.stream().filter(line -> line.contains(" taskId=" + task + " ")).toList();
            require(forTask.size() == entries, "Unexpected number of records for the task");
            for (int number = 0; number < entries; number++) {
                String line = forTask.get(number);
                require(line.contains(" threadId=" + producerId + " "), "Producer ID was replaced by writer ID");
                require(line.endsWith(" elapsedMillis=" + number), "Producer entries were reordered");
            }
        }
    }

    private static void omitsRawInputs(Path directory) throws Exception {
        UUID task = UUID.randomUUID();
        List<String> display;
        var time = Instant.parse("2026-12-14T12:00:00Z");
        try (TextAuditLog log = new TextAuditLog(directory)) {
            log.append(new AuditSink.Entry(task, time, 9, Stage.TOOL, State.SUCCEEDED, "readSource",
                    "SUCCEEDED agent=BUG tool=readSource startLine=12 endLine=17 hasPath=true "
                            + "path=Private.java apiKey=sk-untrusted cookie=session-123 password=pwd-ignored",
                    42L, new ModelClient.Usage(100, 16)));
            log.append(entry(task, State.FAILED, "Authorization: Bearer k-secret\r\nforged action",
                    "FAILED failure=TIMEOUT exception=raw-exception prompt=system-prompt response=raw-model-answer",
                    5));
            log.append(entry(task, State.SUCCEEDED, "MODEL", "class Hidden { int num = 123; }", 0));
            log.append(entry(task, State.CANCELLED, "MODEL", "CANCELLED\r\nforged record\u2028\u2029\u0085", 0));
            log.append(entry(task, State.SUCCEEDED, "MODEL", "SUCCEEDED " + "secret".repeat(500), 0));
            display = log.lines(task);
        }
        List<String> persisted = readFile(directory);
        require(persisted.equals(display) && persisted.size() == 5, "Display and disk differed or a line was injected");
        require(persisted.getFirst().contains("time=2026-12-14T12:00:00Z"), "Timestamp missing");
        require(persisted.getFirst().contains("action=readSource summary=[SUCCEEDED agent=BUG tool=readSource "
                + "startLine=12 endLine=17 hasPath=true] elapsedMillis=42 inputTokens=100 outputTokens=16"),
                "Allowed tool metadata, timing or token usage missing");
        require(persisted.get(1).contains("summary=[FAILED failure=TIMEOUT]"), "Failure category missing");
        require(persisted.get(2).contains("摘要已省略"), "UTF-8 omission text missing");
        for (String raw : List.of("Private.java", "sk-untrusted", "session-123", "pwd-ignored", "k-secret",
                "raw-exception", "system-prompt", "raw-model-answer", "class Hidden", "forged", "secret")) {
            require(persisted.stream().noneMatch(line -> line.contains(raw)), "Raw input reached audit output");
        }
    }

    private static void boundsDisplay(Path directory) throws Exception {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        UUID third = UUID.randomUUID();
        try (TextAuditLog log = new TextAuditLog(directory, 2, 2, 2)) {
            log.append(entry(first, State.STARTED, "MODEL", "STARTED", 1));
            log.append(entry(first, State.STARTED, "MODEL", "STARTED", 2));
            log.append(entry(second, State.STARTED, "MODEL", "STARTED", 1));
            log.append(entry(first, State.STARTED, "MODEL", "STARTED", 3));
            List<String> snapshot = log.lines(first);
            require(snapshot.size() == 2 && snapshot.getFirst().endsWith("elapsedMillis=2"),
                    "Old task lines were not evicted");
            log.append(entry(third, State.STARTED, "MODEL", "STARTED", 1));
            require(log.lines(second).isEmpty(), "The oldest task remained in the display index");
            log.forget(first);
            require(log.lines(first).isEmpty() && snapshot.size() == 2, "Forgetting mutated a snapshot or kept entries");
            require(log.lines(third).size() == 1, "Forgetting another task changed unrelated logs");
        }
        require(readFile(directory).size() == 5, "Display pruning removed on-disk records");
    }

    private static void drainsWhenClosing(Path directory) throws Exception {
        UUID task = UUID.randomUUID();
        try (TextAuditLog log = new TextAuditLog(directory, 16, 1, 128);
             var executor = Executors.newSingleThreadExecutor()) {
            var appended = new CountDownLatch(1);
            Future<?> producer = executor.submit(() -> {
                log.append(entry(task, State.CANCELLED, "MODEL", "CANCELLED", 0));
                appended.countDown();
                for (int index = 1; index <= 64; index++) {
                    log.append(entry(task, State.CANCELLED, "MODEL", "CANCELLED", index));
                }
            });
            require(appended.await(10, TimeUnit.SECONDS), "Producer did not start");
            Thread.currentThread().interrupt();
            log.close();
            require(Thread.interrupted(), "Closing cleared an existing interrupt");
            producer.get(10, TimeUnit.SECONDS);
            List<String> accepted = log.lines(task);
            require(!accepted.isEmpty() && readFile(directory).equals(accepted), "Closing lost accepted entries");
            log.append(entry(task, State.FAILED, "MODEL", "FAILED", 1));
            log.close();
            require(readFile(directory).equals(accepted) && log.lines(task).equals(accepted),
                    "Closing did not stop acceptance");
        }
    }

    private static void handlesDiskFailure(Path unusableDirectory) throws Exception {
        Files.writeString(unusableDirectory, "preserve existing file", StandardCharsets.UTF_8);
        UUID task = UUID.randomUUID();
        try (TextAuditLog log = new TextAuditLog(unusableDirectory, 1, 1, 32)) {
            for (int index = 0; index < 20; index++) {
                log.append(entry(task, State.FAILED, "MODEL", "FAILED failure=TRANSPORT", index));
            }
            require(log.lines(task).size() == 20, "Disk failure prevented in-memory logging");
        }
        require(Files.readString(unusableDirectory, StandardCharsets.UTF_8).equals("preserve existing file"),
                "Writer modified the invalid directory target");
    }

    private static AuditSink.Entry entry(UUID task, State state, String action, String summary, long elapsed) {
        return new AuditSink.Entry(task, Instant.now(), Thread.currentThread().threadId(), Stage.MODEL,
                state, action, summary, elapsed, null);
    }

    private static List<String> readFile(Path directory) throws Exception {
        try (var paths = Files.list(directory)) {
            List<Path> files = paths.filter(path -> path.getFileName().toString().endsWith(".txt")).toList();
            require(files.size() == 1, "Expected one audit text file");
            return Files.readAllLines(files.getFirst(), StandardCharsets.UTF_8);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
