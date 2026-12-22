package review.server;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import review.api.AuditSink;
import review.api.ExecutionEvent;
import review.api.ExecutionEvent.Stage;
import review.api.ExecutionEvent.State;
import review.api.ModelClient.FailureKind;
import review.api.ReviewConfig;
import review.api.ReviewEngine;
import review.api.ReviewReport;
import review.api.ReviewReport.Degradation;
import review.api.ReviewReport.DegradationType;
import review.api.ReviewReport.ExecutionStatus;
import review.api.ReviewRequest;
import review.api.SourceSnapshot;
import review.api.SourceTools;
import review.api.TaskControl;

final class TaskStore implements AutoCloseable {
    private static final Duration SHUTDOWN_GRACE = Duration.ofSeconds(5);
    private static final Pattern LINE_RANGE = Pattern.compile("Line range ([1-9][0-9]{0,8})–([1-9][0-9]{0,8})");
    private static final Pattern CONFLICTS = Pattern.compile("Conflicts: ([0-9]{1,9})");
    private static final Pattern DECISIONS = Pattern.compile("Decisions: ([0-9]{1,9}), adopted recommendations: ([0-9]{1,9})");

    /** 审查任务从入队到结束的执行状态。 */
    enum Status {
        QUEUED,    // 正在排队等待审查
        RUNNING,   // 正在执行审查
        COMPLETED, // 已完成计划中的检查
        PARTIAL,   // 仅部分检查完成
        FAILED,    // 审查执行失败
        CANCELLED; // 审查已取消

        boolean terminal() {
            return this != QUEUED && this != RUNNING;
        }
    }

    /** 查询任务时返回的状态和源码快照，排队时附带队列位置和等待时长。 */
    record View(UUID taskId, String sourceVersion, Status status, Integer queuePosition, Long waitedMs,
                SourceSnapshot snapshot, ReviewReport report, String error) { }

    /** 指定序号之后的事件及任务结束标记，供事件流判断是否继续等待。 */
    record Replay(List<ExecutionEvent> events, boolean terminal) { }

    static final class CapacityExceeded extends RuntimeException { }

    static final class Task {
        final UUID id = UUID.randomUUID();
        final String session;
        // 命令行任务保存令牌摘要，网页任务按会话校验归属。
        final String tokenHash;
        final ReviewRequest request;
        // 提交时的源码快照供报告核对和修复预览共用。
        final SourceSnapshot snapshot;
        final long queuedAt = System.nanoTime();

        // 工作线程和各审查阶段共享的取消信号。
        volatile boolean cancelled;
        // 按接收顺序保留进度事件，供客户端重连后回放。
        private final List<ExecutionEvent> events = new ArrayList<>();
        // 记录尚未结束的节点，供审计日志计算各阶段耗时。
        private final Map<String, Instant> startedNodes = new HashMap<>();
        private Status status = Status.QUEUED;
        private Instant finished;
        private Thread worker;
        private ReviewReport report;
        private String error;

        Task(String session, String tokenHash, ReviewRequest request) {
            this.session = session;
            this.tokenHash = tokenHash;
            this.request = request;
            this.snapshot = request.snapshot();
        }

        synchronized Status status() {
            return status;
        }

        synchronized boolean expired(Instant now, Duration retention) {
            return finished != null && Duration.between(finished, now).compareTo(retention) >= 0;
        }

        synchronized View view(Integer queuePosition) {
            Long waited = status == Status.QUEUED ? waitedMillis() : null;
            return new View(id, snapshot.version(), status, queuePosition, waited, snapshot, report, error);
        }

        long waitedMillis() {
            return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - queuedAt);
        }

        synchronized ReviewReport report() {
            return report;
        }

        /** 回放指定序号之后的事件，必要时限时等待新进度。 */
        synchronized Replay replay(long after, Duration wait) throws InterruptedException {
            long deadline = System.nanoTime() + wait.toNanos();
            long remaining;
            while (after >= events.size() && !status.terminal() && (remaining = deadline - System.nanoTime()) > 0) {
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            }
            int start = (int) Math.min(after, events.size());
            return new Replay(List.copyOf(events.subList(start, events.size())), status.terminal());
        }

        synchronized long lastSequence() {
            return events.size();
        }
    }

    private final ReviewConfig config;
    private final ReviewEngine engine;
    private final AuditSink audit;
    // 后台线程执行已获得审查名额的任务。
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService reaper = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("review-task-reaper").factory());
    // 按任务号索引排队中、运行中和结束后尚未过期的任务。
    private final Map<UUID, Task> tasks = new HashMap<>();
    // 各会话按提交顺序排队，会话之间轮流获得审查名额。
    private final LinkedHashMap<String, ArrayDeque<Task>> waiting = new LinkedHashMap<>();
    private final Object closeLock = new Object();
    private int active;
    private int queued;
    // 上次获得名额的会话，供下一轮调度和排队位置估算使用。
    private String lastServed;
    private boolean closed;

    TaskStore(ReviewConfig config, ReviewEngine engine, AuditSink audit) {
        this.config = config;
        this.engine = engine;
        this.audit = audit;
        long period = Math.max(1, config.network().retainedFor().compareTo(Duration.ofSeconds(1)) >= 0
                ? 1000 : config.network().retainedFor().toMillis());
        reaper.scheduleWithFixedDelay(this::removeExpired, period, period, TimeUnit.MILLISECONDS);
    }

    /** 检查全局和会话队列容量，登记新任务并尝试调度。 */
    synchronized Task submit(String session, String tokenHash, ReviewRequest request) {
        if (closed) {
            throw new IllegalStateException("Review server is closed");
        }
        ArrayDeque<Task> sessionQueue = waiting.get(session);
        if (active >= config.network().activeReviews() && (queued >= config.network().queuedReviews()
                || (sessionQueue != null && sessionQueue.size() >= config.network().queuedPerSession()))) {
            throw new CapacityExceeded();
        }
        Task task = new Task(session, tokenHash, request);
        tasks.put(task.id, task);
        waiting.computeIfAbsent(session, key -> new ArrayDeque<>()).addLast(task);
        queued++;
        int position = queuePosition(task);
        append(task, new ExecutionEvent(task.id, 0, Instant.now(), "task", null, Stage.TASK, State.QUEUED,
                null, null, null, "等待审查名额", null, null, null,
                new ExecutionEvent.TaskProgress(position, 0)));
        dispatch();
        return task;
    }

    synchronized Task get(UUID id) {
        Task task = tasks.get(id);
        if (task != null && task.expired(Instant.now(), config.network().retainedFor())) {
            tasks.remove(id);
            return null;
        }
        return task;
    }

    synchronized View view(Task task) {
        Integer position = task.status() == Status.QUEUED ? queuePosition(task) : null;
        return task.view(position);
    }

    /** 移除排队中的任务，或通知正在执行的任务停止审查。 */
    synchronized void cancel(Task task) {
        synchronized (task) {
            if (task.status.terminal()) {
                return;
            }
            task.cancelled = true;
            if (task.status == Status.QUEUED) {
                var sessionQueue = waiting.get(task.session);
                sessionQueue.remove(task);
                if (sessionQueue.isEmpty()) {
                    waiting.remove(task.session);
                }
                queued--;
                finish(task, emptyReport(task, true, null), null, null);
            } else if (task.worker != null) {
                task.worker.interrupt();
            }
        }
    }

    /** 在并发上限内轮流选取各会话的队首任务，交给后台执行。 */
    private void dispatch() {
        while (!closed && active < config.network().activeReviews() && queued > 0) {
            rotatePast(waiting, lastServed);
            String session = waiting.keySet().iterator().next();
            var sessionQueue = waiting.remove(session);
            Task task = sessionQueue.removeFirst();
            if (!sessionQueue.isEmpty()) {
                waiting.put(session, sessionQueue);
            }
            lastServed = session;
            active++;
            queued--;
            synchronized (task) {
                task.status = Status.RUNNING;
                append(task, new ExecutionEvent(task.id, 0, Instant.now(), "task", null, Stage.TASK, State.STARTED,
                        null, null, null, "审查开始", null, null, null,
                        new ExecutionEvent.TaskProgress(0, task.waitedMillis())));
            }
            workers.execute(() -> run(task));
        }
    }

    /** 按当前调度顺序估算排队位置，不改变实际队列。 */
    private int queuePosition(Task task) {
        var queues = new LinkedHashMap<String, ArrayDeque<Task>>();
        waiting.forEach((session, tasks) -> queues.put(session, new ArrayDeque<>(tasks)));
        rotatePast(queues, lastServed);
        int index = 0;
        while (!queues.isEmpty()) {
            String session = queues.keySet().iterator().next();
            var sessionQueue = queues.remove(session);
            Task next = sessionQueue.removeFirst();
            index++;
            if (next == task) {
                return index;
            }
            if (!sessionQueue.isEmpty()) {
                queues.put(session, sessionQueue);
            }
        }
        return 0;
    }

    private static void rotatePast(LinkedHashMap<String, ArrayDeque<Task>> queues, String session) {
        if (queues.size() > 1 && queues.keySet().iterator().next().equals(session)) {
            queues.put(session, queues.remove(session));
        }
    }

    /** 调用审查引擎并核对报告，任务结束后释放名额并继续调度。 */
    private void run(Task task) {
        synchronized (task) {
            task.worker = Thread.currentThread();
        }
        ReviewReport report = null;
        String error = null;
        FailureKind failure = null;
        try {
            TaskControl control = new TaskControl(Instant.now().plus(config.limits().reviewTimeout()),
                    () -> task.cancelled);
            control.check();
            report = engine.review(task.id, task.request, control, event -> engineEvent(task, event));
            if (!task.id.equals(report.taskId())) {
                throw new IllegalStateException("Review engine returned another task's report");
            }
            report.validateAgainst(task.snapshot);
        } catch (RuntimeException exception) {
            report = null;
            if (!task.cancelled) {
                if (exception instanceof TaskControl.DeadlineExceeded) {
                    failure = FailureKind.TIMEOUT;
                    error = "审查超时";
                } else {
                    error = "审查执行失败";
                }
            }
        } finally {
            synchronized (this) {
                try {
                    synchronized (task) {
                        task.worker = null;
                        if (!task.status.terminal()) {
                            if (report == null) {
                                report = emptyReport(task, task.cancelled, task.cancelled ? null : error);
                            } else if (task.cancelled && report.executionStatus() != ExecutionStatus.CANCELLED) {
                                try {
                                    report = config.gatePolicy().report(task.id, task.request, report.checks(), report.findings(),
                                            report.unverified(), report.degradations(), report.conflicts(), true);
                                } catch (IllegalArgumentException invalidReport) {
                                    report = emptyReport(task, true, null);
                                }
                            }
                            finish(task, report, task.cancelled ? null : error, task.cancelled ? null : failure);
                        }
                    }
                } finally {
                    active--;
                    dispatch();
                }
            }
        }
    }

    private ReviewReport emptyReport(Task task, boolean cancelled, String error) {
        List<Degradation> degradations = error == null ? List.of()
                : List.of(new Degradation(DegradationType.MODEL, null, error));
        return config.gatePolicy().report(task.id, task.request, List.of(), List.of(), List.of(),
                degradations, List.of(), cancelled);
    }

    /** 保存审查报告和最终状态，向订阅者发出任务结束事件。 */
    private void finish(Task task, ReviewReport report, String error, FailureKind failure) {
        boolean wasQueued = task.status == Status.QUEUED;
        task.report = report;
        task.error = error;
        task.status = Status.valueOf(report.executionStatus().name());
        task.finished = Instant.now();
        State state = switch (task.status) {
            case CANCELLED -> State.CANCELLED;
            case FAILED -> State.FAILED;
            case PARTIAL -> State.DEGRADED;
            default -> State.SUCCEEDED;
        };
        append(task, new ExecutionEvent(task.id, 0, task.finished, "task", null, Stage.TASK, state,
                null, null, null, error == null ? "审查结束" : error, null,
                failure == null ? null : failure.name(), null,
                wasQueued ? new ExecutionEvent.TaskProgress(0, task.waitedMillis()) : null));
        task.startedNodes.clear();
    }

    private void engineEvent(Task task, ExecutionEvent event) {
        if (!task.id.equals(event.taskId()) || event.stage() == Stage.TASK) {
            throw new IllegalArgumentException("Engine event must identify its task and non-task stage");
        }
        synchronized (task) {
            if (!task.status.terminal()) {
                append(task, event);
            }
        }
    }

    /** 为任务事件编号并记录审计摘要，唤醒等待进度的订阅者。 */
    private void append(Task task, ExecutionEvent event) {
        synchronized (task) {
            task.events.add(event.withSequence(task.events.size() + 1L));
            Long elapsed = null;
            if (event.state() == State.STARTED) {
                task.startedNodes.put(event.nodeId(), event.timestamp());
            } else {
                Instant start = task.startedNodes.remove(event.nodeId());
                if (start != null) {
                    elapsed = Math.max(0L, Duration.between(start, event.timestamp()).toMillis());
                }
            }
            try {
                audit.append(new AuditSink.Entry(task.id, event.timestamp(), Thread.currentThread().threadId(),
                        event.stage(), event.state(), event.tool() == null ? event.stage().name() : event.tool().wireName(),
                        auditSummary(task, event), elapsed, event.usage()));
            } catch (RuntimeException ignored) {
                // An unavailable audit sink cannot prevent event delivery.
            }
            task.notifyAll();
        }
    }

    /** 仅提取允许记录的事件信息，避免源码和模型原文进入日志。 */
    private static String auditSummary(Task task, ExecutionEvent event) {
        var summary = new StringBuilder(event.state().name());
        if (event.agent() != null) {
            summary.append(" agent=").append(event.agent().name());
        }
        if (event.tool() != null) {
            summary.append(" tool=").append(event.tool().wireName());
        }
        if (event.stage() == Stage.TOOL) {
            appendEnum(summary, "toolStatus", event.resultSummary(), SourceTools.Status.values());
            if (event.tool() == SourceTools.Name.READ_SOURCE && event.parameterSummary() != null) {
                var range = LINE_RANGE.matcher(event.parameterSummary());
                if (range.matches() && Integer.parseInt(range.group(1)) <= Integer.parseInt(range.group(2))) {
                    summary.append(" startLine=").append(range.group(1)).append(" endLine=").append(range.group(2));
                }
            }
        } else if ((event.stage() == Stage.MODEL || event.stage() == Stage.TASK)
                && (event.state() == State.FAILED || event.state() == State.CANCELLED)) {
            appendEnum(summary, "failure", event.resultSummary(), FailureKind.values());
        } else if (event.stage() == Stage.ARBITRATION || event.stage() == Stage.DIRECTED_REVIEW) {
            appendArbitrationCounts(summary, event);
        }
        if (event.progress() != null) {
            summary.append(" queuePosition=").append(event.progress().queuePosition())
                    .append(" waitedMillis=").append(event.progress().waitedMillis());
        }
        if (event.stage() == Stage.TASK && task.report != null) {
            summary.append(" result=").append(task.report.executionStatus().name())
                    .append(" gate=").append(task.report.gate().decision().name())
                    .append(" quality=").append(task.report.quality().name())
                    .append(" findingCount=").append(task.report.findings().size())
                    .append(" conflictCount=").append(task.report.conflicts().size());
        }
        return summary.toString();
    }

    private static void appendArbitrationCounts(StringBuilder summary, ExecutionEvent event) {
        if (event.parameterSummary() != null) {
            var conflicts = CONFLICTS.matcher(event.parameterSummary());
            if (conflicts.matches()) {
                summary.append(" conflictCount=").append(conflicts.group(1));
            }
        }
        if (event.resultSummary() != null) {
            var decisions = DECISIONS.matcher(event.resultSummary());
            if (decisions.matches() && Integer.parseInt(decisions.group(2)) <= Integer.parseInt(decisions.group(1))) {
                summary.append(" decisionCount=").append(decisions.group(1))
                        .append(" adoptedCount=").append(decisions.group(2));
            }
        }
    }

    private static void appendEnum(StringBuilder summary, String key, String value, Enum<?>[] allowed) {
        for (Enum<?> option : allowed) {
            if (option.name().equals(value)) {
                summary.append(' ').append(key).append('=').append(option.name());
                return;
            }
        }
    }

    private synchronized void removeExpired() {
        Instant now = Instant.now();
        tasks.values().removeIf(task -> task.expired(now, config.network().retainedFor()));
    }

    /** 停止接收任务，取消未完成的审查并等待工作线程退出。 */
    @Override
    public void close() {
        synchronized (closeLock) {
            synchronized (this) {
                if (closed) {
                    return;
                }
                closed = true;
                for (Task task : tasks.values()) {
                    cancel(task);
                }
                reaper.shutdownNow();
                workers.shutdown();
            }

            try {
                if (workers.awaitTermination(SHUTDOWN_GRACE.toMillis(), TimeUnit.MILLISECONDS)) {
                    return;
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }

            // Seal the terminal events before the caller drains the audit sink.
            synchronized (this) {
                for (Task task : tasks.values()) {
                    synchronized (task) {
                        if (!task.status.terminal()) {
                            finish(task, emptyReport(task, true, null), null, null);
                        }
                    }
                }
            }
            workers.shutdownNow();
        }
    }
}
