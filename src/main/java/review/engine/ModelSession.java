package review.engine;

import static review.api.ExecutionEvent.Stage.MODEL;
import static review.api.ExecutionEvent.Stage.TOOL;
import static review.api.ExecutionEvent.State.CANCELLED;
import static review.api.ExecutionEvent.State.FAILED;
import static review.api.ExecutionEvent.State.SUCCEEDED;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.IntSupplier;

import com.google.gson.JsonObject;
import com.google.gson.JsonSyntaxException;

import review.api.ModelClient;
import review.api.ModelClient.FailureKind;
import review.api.ModelClient.Message;
import review.api.ModelClient.ModelFailure;
import review.api.ModelClient.Purpose;
import review.api.ModelClient.Response;
import review.api.ModelClient.Role;
import review.api.ModelClient.ToolCall;
import review.api.ModelClient.ToolSpec;
import review.api.ReviewConfig;
import review.api.SourceLocation;
import review.api.SourceSnapshot;
import review.api.SourceTools;
import review.api.SourceTools.Call;
import review.api.SourceTools.Name;
import review.api.SourceTools.Result;
import review.api.SourceTools.Status;
import review.api.StaticAnalyzer.Analysis;
import review.api.TaskControl;
import review.engine.EngineEvents.Node;
import review.engine.ReviewEvidence.Visibility;

final class ModelSession {
    private static final int MAX_TOOLS_PER_ROUND = 5;
    private static final int MAX_TOOL_RESULT_CHARS = 12_000;

    /** 调用方提供解析规则，决定本次对话最终返回的类型 T。 */
    @FunctionalInterface
    interface Parser<T> {
        T parse(String text);
    }

    /** 申请模型调用时，给后续必做检查预留次数，并通知当前检查已发起调用。 */
    record Allowance(IntSupplier reserved, Runnable firstCall) {
        static Allowance reserving(int calls) {
            return new Allowance(() -> calls, () -> { });
        }
    }

    static final class Problem extends RuntimeException {
        private final boolean global;

        Problem(String reason, boolean global) {
            super(reason);
            this.global = global;
        }
    }

    /** 一轮模型回复及其解析结果。模型要求调用工具时，暂不生成类型 T 的结果。 */
    private record Step<T>(Response response, T parsed) { }

    private final ModelClient model;
    private final SourceTools tools;
    private final SourceSnapshot snapshot;
    private final Analysis analysis;
    private final TaskControl control;
    private final EngineEvents events;
    private final ReviewConfig config;
    // 同一任务的路由、专家审查和仲裁共用模型调用额度。
    private int calls;
    // 鉴权或配置错误会阻止本任务继续发起模型调用。
    private volatile Problem global;

    ModelSession(ModelClient model, SourceTools tools, SourceSnapshot snapshot, Analysis analysis,
                 TaskControl control, EngineEvents events, ReviewConfig config) {
        this.model = model;
        this.tools = tools;
        this.snapshot = snapshot;
        this.analysis = analysis;
        this.control = control;
        this.events = events;
        this.config = config;
    }

    Problem global() {
        return global;
    }

    /** 维护当前角色的对话，按需向模型返回工具结果，直到得到结构化回复。 */
    <T> T run(Node parent, Purpose purpose, List<Message> initial, Visibility visibility,
              Allowance allowance, Parser<T> parser) {
        List<Message> conversation = new ArrayList<>(initial);
        int rounds = visibility == null ? 0 : config.limits().maxToolRounds();
        Set<String> usedIds = new HashSet<>();
        for (int round = 0; ; round++) {
            List<ToolSpec> specs = round < rounds ? ReviewPrompts.TOOLS : List.of();
            List<ToolSpec> nextSpecs = round + 1 < rounds ? ReviewPrompts.TOOLS : List.of();
            Step<T> step = call(parent, purpose, conversation, specs, nextSpecs, usedIds, allowance, parser);
            if (step.response().toolCalls().isEmpty()) {
                return step.parsed();
            }
            List<ToolCall> requests = step.response().toolCalls();
            conversation.add(assistant(step.response()));
            requests.forEach(request -> usedIds.add(request.id()));
            long reserved = requests.stream().mapToLong(request -> toolTokens(request, unavailableResult())).sum();
            for (int index = 0; index < requests.size(); index++) {
                ToolCall request = requests.get(index);
                int requestCount = requests.size() - index;
                long available = inputBudget() - ReviewPrompts.estimate(conversation, nextSpecs);
                long minimum = toolTokens(request, unavailableResult());
                String result = tool(parent, request, visibility, minimum + (available - reserved) / requestCount);
                conversation.add(new Message(Role.TOOL, result, List.of(), request.id()));
                reserved -= minimum;
            }
        }
    }

    /** 调用模型并校验回复，遇到可恢复的请求或解析错误时按配置重试。 */
    private <T> Step<T> call(Node parent, Purpose purpose, List<Message> messages, List<ToolSpec> specs,
                             List<ToolSpec> nextSpecs, Set<String> usedIds, Allowance allowance, Parser<T> parser) {
        if (ReviewPrompts.estimate(messages, specs) > inputBudget()) {
            throw new Problem("The model conversation exceeds the configured context budget.", false);
        }
        List<Message> input = messages;
        for (int attempt = 0; ; attempt++) {
            claim(allowance);
            Node node = events.start(parent, MODEL, parent.batch(), parent.agent(), null,
                    "Calling model.", "Purpose " + purpose + ", attempt " + (attempt + 1));
            Response response = null;
            try {
                response = model.complete(new ModelClient.Request(purpose, input, specs, config.limits().outputTokens()),
                        modelControl());
                control.check();
                T parsed = null;
                if (response.toolCalls().isEmpty()) {
                    parsed = parser.parse(response.content());
                } else {
                    validateCalls(response, specs, usedIds);
                    var minimal = new ArrayList<>(messages);
                    minimal.add(assistant(response));
                    for (ToolCall request : response.toolCalls()) {
                        minimal.add(new Message(Role.TOOL, unavailableResult(), List.of(), request.id()));
                    }
                    if (ReviewPrompts.estimate(minimal, nextSpecs) > inputBudget()) {
                        throw new IllegalArgumentException("Tool responses cannot fit the conversation budget");
                    }
                }
                events.finish(node, SUCCEEDED, "Model response received.",
                        response.toolCalls().isEmpty() ? "Structured response" : "Requested tools: " + response.toolCalls().size(),
                        response.usage());
                return new Step<>(response, parsed);
            } catch (ModelFailure failure) {
                String reason = failureReason(failure.kind());
                if (failure.global()) {
                    stop(reason);
                }
                events.finish(node, failure.kind() == FailureKind.CANCELLED ? CANCELLED : FAILED,
                        reason, failure.kind().toString(), null);
                if (failure.global()) {
                    throw global;
                }
                if (failure.kind() == FailureKind.CANCELLED && control.isCancelled()) {
                    throw new CancellationException();
                }
                if (!failure.retryable() || attempt >= config.limits().modelRetries()) {
                    throw new Problem(reason, false);
                }
                pause(failure.retryAfter());
            } catch (CancellationException | TaskControl.DeadlineExceeded stopped) {
                events.finish(node, stopped instanceof CancellationException ? CANCELLED : FAILED,
                        stopped instanceof CancellationException ? "Model call cancelled." : "Review deadline exceeded.",
                        null, null);
                throw stopped;
            } catch (RuntimeException malformed) {
                String reason = response == null ? "The model client failed."
                        : !response.toolCalls().isEmpty() ? "Invalid or oversized tool request."
                        : malformed instanceof JsonSyntaxException ? "Invalid JSON in the model response."
                        : malformed instanceof ReviewEvidence.NoUsableItems ? "No review item passed evidence and field validation."
                        : "The model response did not match the required JSON schema.";
                events.finish(node, FAILED, reason, FailureKind.RESPONSE.name(), response == null ? null : response.usage());
                if (attempt >= config.limits().modelRetries()) {
                    throw new Problem(reason, false);
                }
                if (response != null && response.toolCalls().isEmpty()) {
                    var corrected = new ArrayList<>(messages);
                    corrected.set(0, new Message(Role.SYSTEM, messages.getFirst().content() + "\n" + reason
                            + " Regenerate one JSON object following the schema. Check required fields, "
                            + "escaping and exact source quotes at the stated lines."));
                    if (ReviewPrompts.estimate(corrected, specs) <= inputBudget()) {
                        input = corrected;
                    }
                }
            }
        }
    }

    private static Message assistant(Response response) {
        return new Message(Role.ASSISTANT, response.content(), response.toolCalls(), null);
    }

    private static void validateCalls(Response response, List<ToolSpec> specs, Set<String> usedIds) {
        List<ToolCall> calls = response.toolCalls();
        if (specs.isEmpty() || calls.size() > MAX_TOOLS_PER_ROUND) {
            throw new IllegalArgumentException("Tool round limit");
        }
        Set<String> ids = new HashSet<>(usedIds);
        for (ToolCall call : calls) {
            if (call.id().length() > 256 || !ids.add(call.id()) || call.name().length() > 100
                    || call.argumentsJson().length() > 8192) {
                throw new IllegalArgumentException("Invalid tool request");
            }
        }
    }

    /** 在提交范围内执行只读查询，记录模型实际读到的源码供后续核验。 */
    private String tool(Node parent, ToolCall request, Visibility visibility, long tokenLimit) {
        ready();
        Call call;
        try {
            call = parseCall(request);
        } catch (RuntimeException invalid) {
            Name known = null;
            try {
                known = Name.fromWireName(request.name());
            } catch (IllegalArgumentException ignored) {
                // Keep arbitrary model strings out of execution events.
            }
            Node node = events.start(parent, TOOL, parent.batch(), parent.agent(), known,
                    "Validating source tool request.", null);
            events.finish(node, FAILED, "Invalid tool name, path or arguments.", Status.INVALID_ARGUMENT.toString(), null);
            return toolResult(Status.INVALID_ARGUMENT, "Invalid tool arguments.");
        }
        Node node = events.start(parent, TOOL, parent.batch(), parent.agent(), call.name(), "Reading review evidence.",
                call.startLine() == null ? "Read-only submission lookup"
                        : "Line range " + call.startLine() + "–" + call.endLine());
        try {
            Result result = tools.execute(snapshot, analysis, call, control);
            control.check();
            String content = result.content();
            String message = content.length() > MAX_TOOL_RESULT_CHARS ? null : toolResult(result.status(), content);
            if (message != null && result.status() == Status.OK && call.name() == Name.READ_SOURCE) {
                String numbered = toolResult(result.status(), ReviewPrompts.numbered(content,
                        call.startLine() == null ? 1 : call.startLine()));
                if (toolTokens(request, numbered) <= tokenLimit) {
                    message = numbered;
                }
            }
            if (message == null || toolTokens(request, message) > tokenLimit) {
                events.finish(node, FAILED, "Tool result exceeds its response budget.", Status.UNAVAILABLE.toString(), null);
                return unavailableResult();
            }
            if (result.status() == Status.OK && call.name() == Name.READ_SOURCE) {
                var range = new SourceLocation(call.path(), call.startLine() == null ? 1 : call.startLine(),
                        call.endLine() == null ? snapshot.requireFile(call.path()).lineCount() : call.endLine());
                visibility.record(range, content);
            } else if (result.status() == Status.OK && call.name() == Name.GET_METHOD_SOURCE) {
                var file = analysis.files().get(call.path());
                if (file != null) {
                    String symbol = call.symbol().replaceAll("\\s+", "");
                    file.methods().stream().filter(method -> method.name().equals(symbol)
                            || method.signature().replaceAll("\\s+", "").equals(symbol))
                            .forEach(method -> visibility.record(method.location(), content));
                }
            }
            events.finish(node, result.status() == Status.OK ? SUCCEEDED : FAILED,
                    "Source tool finished.", result.status().toString(), null);
            return message;
        } catch (CancellationException | TaskControl.DeadlineExceeded stopped) {
            events.finish(node, stopped instanceof CancellationException ? CANCELLED : FAILED, "Tool call stopped.", null, null);
            throw stopped;
        } catch (RuntimeException failure) {
            events.finish(node, FAILED, "Source tool unavailable.", Status.UNAVAILABLE.toString(), null);
            return toolResult(Status.UNAVAILABLE, "Source tool unavailable.");
        }
    }

    private Call parseCall(ToolCall request) {
        JsonObject args = ReviewEvidence.object(request.argumentsJson());
        if (!Set.of("path", "startLine", "endLine", "symbol").containsAll(args.keySet())
                || args.entrySet().stream().anyMatch(entry -> entry.getValue().isJsonNull())) {
            throw new IllegalArgumentException("Unexpected tool arguments");
        }
        Name name = Name.fromWireName(request.name());
        String path = ReviewEvidence.optional(args, "path");
        Integer start = args.has("startLine") ? ReviewEvidence.integer(args.get("startLine")) : null;
        Integer end = args.has("endLine") ? ReviewEvidence.integer(args.get("endLine")) : null;
        Call call = new Call(name, path, start, end, ReviewEvidence.optional(args, "symbol"));
        if (call.path() != null) {
            snapshot.requireFile(call.path());
            if (start != null) {
                snapshot.validate(new SourceLocation(call.path(), start, end), false);
            }
        }
        return call;
    }

    private static String toolResult(Status status, String content) {
        return ReviewPrompts.JSON.toJson(Map.of("status", status, "content", content));
    }

    private static String unavailableResult() {
        return toolResult(Status.UNAVAILABLE, "Result exceeds budget. Request a narrower source range.");
    }

    private static long toolTokens(ToolCall request, String content) {
        return ReviewPrompts.estimate(List.of(new Message(Role.TOOL, content, List.of(), request.id())), List.of());
    }

    /** 为本次调用分配额度，确保必做检查的预留次数不被占用。 */
    private synchronized void claim(Allowance allowance) {
        ready();
        if (config.limits().maxModelCalls() - calls <= allowance.reserved().getAsInt()) {
            throw new Problem("The review model-call budget is exhausted or reserved for required checks.", false);
        }
        calls++;
        allowance.firstCall().run();
    }

    private synchronized void stop(String reason) {
        if (global == null) {
            global = new Problem(reason, true);
        }
    }

    private void ready() {
        control.check();
        if (global != null) {
            throw global;
        }
    }

    private long inputBudget() {
        return config.limits().contextTokens() - (long) config.limits().outputTokens();
    }

    private TaskControl modelControl() {
        Instant modelDeadline = Instant.now().plus(config.model().requestTimeout());
        return new TaskControl(modelDeadline.isBefore(control.deadline()) ? modelDeadline : control.deadline(),
                control::isCancelled);
    }

    private void pause(Duration delay) {
        if (delay == null || delay.isNegative() || delay.isZero()) {
            return;
        }
        if (delay.compareTo(control.remaining()) >= 0) {
            throw new Problem("The model retry delay exceeds the remaining review time.", false);
        }
        try {
            Duration remaining = delay;
            while (!remaining.isZero()) {
                Duration pause = remaining.compareTo(Duration.ofMillis(100)) > 0 ? Duration.ofMillis(100) : remaining;
                Thread.sleep(pause);
                ready();
                remaining = remaining.minus(pause);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException();
        }
    }

    private static String failureReason(FailureKind failure) {
        return switch (failure) {
            case AUTHENTICATION -> "Model authentication failed. Check DEEPSEEK_API_KEY.";
            case CONFIGURATION -> "Model configuration is unavailable or invalid. Check REVIEW_MODEL and DEEPSEEK_API_KEY.";
            case RATE_LIMIT -> "The model service rate limit prevented this check.";
            case TIMEOUT -> "The model service timed out.";
            case TRANSPORT -> "The model service could not be reached.";
            case RESPONSE -> "The model service returned an invalid response.";
            case CANCELLED -> "The model call was cancelled.";
        };
    }
}
