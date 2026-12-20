package review.model;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import review.api.ModelClient.FailureKind;
import review.api.ModelClient.Message;
import review.api.ModelClient.ModelFailure;
import review.api.ModelClient.Purpose;
import review.api.ModelClient.Request;
import review.api.ModelClient.Response;
import review.api.ModelClient.Role;
import review.api.ModelClient.ToolCall;
import review.api.ModelClient.ToolSpec;
import review.api.ModelClient.Usage;
import review.api.ReviewConfig;
import review.api.TaskControl;

public final class DeepSeekClientTest {
    private static final String KEY = "loopback-test-only";
    private static final String PROMPT = "本机测试源代码";
    private static final String TEXT_RESPONSE = """
            {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"完成"}}]}
            """;
    private static final Request BASIC = new Request(Purpose.BUG, List.of(new Message(Role.USER, PROMPT)),
            List.of(), 256);

    public static void main(String[] args) throws Exception {
        configurationFailsOnlyOnCall();
        exchangesToolCallsAndUsage();
        classifiesFailuresWithoutSensitiveData();
        limitsConcurrencyAndCancelsQueuedCalls();
        timesOutAndCancelsInFlightCalls();
        System.out.println("DeepSeekClientTest passed");
    }

    private static void configurationFailsOnlyOnCall() throws Exception {
        try (Stub stub = new Stub(exchange -> {
            throw new AssertionError("Invalid configuration must not cause an HTTP request");
        })) {
            ReviewConfig.Model named = new ReviewConfig.Model(stub.url(""), "configured", 1, Duration.ofSeconds(1));
            ReviewConfig.Model unnamed = new ReviewConfig.Model(stub.url(""), "  ", 1, Duration.ofSeconds(1));
            for (DeepSeekClient client : List.of(new DeepSeekClient(named, null), new DeepSeekClient(unnamed, KEY),
                    new DeepSeekClient(named, "injected\r\nheader"))) {
                expectFailure(FailureKind.CONFIGURATION, false, true, () -> client.complete(BASIC, control()));
            }
            DeepSeekClient client = new DeepSeekClient(named, KEY);
            Request badSchema = new Request(BASIC.purpose(), BASIC.messages(),
                    List.of(new ToolSpec("readSource", "Read source", "['invalid secret']")), 100);
            expectFailure(FailureKind.CONFIGURATION, false, true, () -> client.complete(badSchema, control()));
        }
    }

    private static void exchangesToolCallsAndUsage() throws Exception {
        String arguments = "{\"path\":\"示例.java\"}";
        AtomicInteger rounds = new AtomicInteger();
        try (Stub stub = new Stub(exchange -> {
            equal("POST", exchange.getRequestMethod());
            equal("/v1/chat/completions", exchange.getRequestURI().getPath());
            equal("Bearer " + KEY, exchange.getRequestHeaders().getFirst("Authorization"));
            equal("application/json", exchange.getRequestHeaders().getFirst("Content-Type"));
            JsonObject body = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8)).getAsJsonObject();
            equal("configured", body.get("model").getAsString());
            equal(256, body.get("max_tokens").getAsInt());
            equal(false, body.get("stream").getAsBoolean());
            equal(false, body.has("thinking"));
            equal(false, body.has("response_format"));
            var messages = body.getAsJsonArray("messages");
            equal("system", messages.get(0).getAsJsonObject().get("role").getAsString());
            equal(PROMPT, messages.get(1).getAsJsonObject().get("content").getAsString());
            var function = body.getAsJsonArray("tools").get(0).getAsJsonObject().getAsJsonObject("function");
            equal("readSource", function.get("name").getAsString());
            equal("object", function.getAsJsonObject("parameters").get("type").getAsString());
            if (rounds.getAndIncrement() == 0) {
                equal(2, messages.size());
                reply(exchange, 200, """
                        {"choices":[{"finish_reason":"tool_calls","message":{"content":null,"tool_calls":[
                          {"id":"call-1","type":"function","function":{"name":"readSource",
                           "arguments":"{\\"path\\":\\"示例.java\\"}"}},
                          {"id":"call-2","type":"function","function":{"name":"getFileTree","arguments":"{}"}}
                        ]}}],"usage":{"prompt_tokens":42,"completion_tokens":7,"total_tokens":49}}
                        """);
            } else {
                equal(5, messages.size());
                JsonObject assistant = messages.get(2).getAsJsonObject();
                equal("assistant", assistant.get("role").getAsString());
                equal(true, assistant.get("content").isJsonNull());
                JsonObject call = assistant.getAsJsonArray("tool_calls").get(0).getAsJsonObject();
                equal("call-1", call.get("id").getAsString());
                equal(arguments, call.getAsJsonObject("function").get("arguments").getAsString());
                JsonObject tool = messages.get(3).getAsJsonObject();
                equal("tool", tool.get("role").getAsString());
                equal("call-1", tool.get("tool_call_id").getAsString());
                equal("来源", tool.get("content").getAsString());
                equal("call-2", messages.get(4).getAsJsonObject().get("tool_call_id").getAsString());
                reply(exchange, 200, TEXT_RESPONSE);
            }
        })) {
            List<Message> messages = new ArrayList<>(List.of(new Message(Role.SYSTEM, "Check Java"),
                    new Message(Role.USER, PROMPT)));
            List<ToolSpec> tools = List.of(new ToolSpec("readSource", "Read source", "{\"type\":\"object\"}"),
                    new ToolSpec("getFileTree", "List source files", "{\"type\":\"object\"}"));
            Request first = new Request(Purpose.BUG, messages, tools, 256);
            DeepSeekClient client = stub.client("/v1/", 2, Duration.ofSeconds(2));
            Response response = client.complete(first, control());
            equal(null, response.content());
            equal(List.of(new ToolCall("call-1", "readSource", arguments), new ToolCall("call-2", "getFileTree", "{}")),
                    response.toolCalls());
            equal(new Usage(42, 7), response.usage());
            messages.add(new Message(Role.ASSISTANT, response.content(), response.toolCalls(), null));
            messages.add(new Message(Role.TOOL, "来源", List.of(), "call-1"));
            messages.add(new Message(Role.TOOL, "示例.java", List.of(), "call-2"));
            Response second = client.complete(new Request(Purpose.BUG, messages, tools, 256), control());
            equal(new Response("完成", List.of(), null), second);
            equal(2, rounds.get());

            JsonObject officialPayload = JsonParser.parseString(ChatCompletionJson.encode(first, "configured", true))
                    .getAsJsonObject();
            equal("disabled", officialPayload.getAsJsonObject("thinking").get("type").getAsString());
            equal("json_object", officialPayload.getAsJsonObject("response_format").get("type").getAsString());
        }
    }

    private static void classifiesFailuresWithoutSensitiveData() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger status = new AtomicInteger();
        AtomicReference<String> retryAfter = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>(KEY + PROMPT);
        try (Stub stub = new Stub(exchange -> {
            calls.incrementAndGet();
            equal("/chat/completions", exchange.getRequestURI().getPath());
            if (retryAfter.get() != null) {
                exchange.getResponseHeaders().set("Retry-After", retryAfter.get());
            }
            exchange.getResponseHeaders().set("Location", "/should-not-follow");
            reply(exchange, status.get(), body.get());
        })) {
            DeepSeekClient client = stub.client("/chat/completions/", 1, Duration.ofSeconds(2));
            Callable<Response> call = () -> client.complete(BASIC, control());
            for (int code : new int[]{401, 403}) {
                status.set(code);
                expectFailure(FailureKind.AUTHENTICATION, false, true, call);
            }
            for (int code : new int[]{402, 404}) {
                status.set(code);
                expectFailure(FailureKind.CONFIGURATION, false, true, call);
            }
            for (int code : new int[]{307, 400, 422}) {
                status.set(code);
                expectFailure(FailureKind.RESPONSE, false, false, call);
            }
            for (int code : new int[]{408, 504}) {
                status.set(code);
                expectFailure(FailureKind.TIMEOUT, true, false, call);
            }
            status.set(429);
            retryAfter.set("7");
            equal(Duration.ofSeconds(7), expectFailure(FailureKind.RATE_LIMIT, true, false, call).retryAfter());
            retryAfter.set("invalid");
            equal(null, expectFailure(FailureKind.RATE_LIMIT, true, false, call).retryAfter());
            status.set(503);
            retryAfter.set(DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.now().plusSeconds(30)
                    .atZone(ZoneOffset.UTC)));
            Duration delay = expectFailure(FailureKind.TRANSPORT, true, false, call).retryAfter();
            check(delay != null && delay.toSeconds() >= 25 && delay.toSeconds() <= 30, "HTTP date retry delay");
            status.set(200);
            expectFailure(FailureKind.RESPONSE, false, false, call);
            body.set("{\"choices\":[{\"finish_reason\":\"length\",\"message\":{\"content\":\"truncated\"}}]}");
            expectFailure(FailureKind.RESPONSE, false, false, call);
            body.set("{\"choices\":[{\"message\":{\"content\":65}}]}");
            expectFailure(FailureKind.RESPONSE, false, false, call);
            body.set("{\"choices\":[{\"message\":{\"content\":\"text\"}}],\"usage\":{\"prompt_tokens\":-1,\"completion_tokens\":2}}");
            expectFailure(FailureKind.RESPONSE, false, false, call);
            body.set("{\"error\":{\"message\":\"private\"},\"choices\":[{\"message\":{\"content\":\"partial\"}}]}");
            expectFailure(FailureKind.RESPONSE, true, false, call);
            body.set("{\"choices\":[{\"finish_reason\":\"aborted\",\"message\":{\"content\":\"partial\"}}]}");
            expectFailure(FailureKind.RESPONSE, true, false, call);
            body.set("{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"  \"}}]}");
            expectFailure(FailureKind.RESPONSE, true, false, call);
            body.set("{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":null}}]}");
            expectFailure(FailureKind.RESPONSE, true, false, call);
            equal(20, calls.get());
        }
        var release = new CountDownLatch(1);
        try (Stub stub = new Stub(exchange -> {
            exchange.sendResponseHeaders(401, 100);
            exchange.getResponseBody().flush();
            await(release);
        }); var client = stub.client("", 1, Duration.ofSeconds(2))) {
            try {
                expectFailure(FailureKind.AUTHENTICATION, false, true, () -> client.complete(BASIC, control()));
            } finally {
                release.countDown();
            }
        }
    }

    private static void limitsConcurrencyAndCancelsQueuedCalls() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch started = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        try (Stub stub = new Stub(exchange -> {
            if (calls.incrementAndGet() <= 2) {
                started.countDown();
                await(release);
            }
            reply(exchange, 200, TEXT_RESPONSE);
        }); ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            DeepSeekClient client = stub.client("", 2, Duration.ofSeconds(4));
            Future<Response> first = executor.submit(() -> client.complete(BASIC, control()));
            Future<Response> second = executor.submit(() -> client.complete(BASIC, control()));
            try {
                await(started);
                TaskControl shortDeadline = TaskControl.forDuration(Duration.ofMillis(170));
                expectFailure(FailureKind.TIMEOUT, false, false, () -> client.complete(BASIC, shortDeadline));
                CountDownLatch waiting = new CountDownLatch(1);
                AtomicBoolean cancel = new AtomicBoolean();
                Future<ModelFailure> queued = executor.submit(() -> expectFailure(FailureKind.CANCELLED, false, false,
                        () -> client.complete(BASIC, new TaskControl(Instant.now().plusSeconds(5), () -> {
                            waiting.countDown();
                            return cancel.get();
                        }))));
                await(waiting);
                cancel.set(true);
                queued.get(2, TimeUnit.SECONDS);
                equal(2, calls.get());
            } finally {
                release.countDown();
            }
            equal("完成", first.get(2, TimeUnit.SECONDS).content());
            equal("完成", second.get(2, TimeUnit.SECONDS).content());
            equal("完成", client.complete(BASIC, control()).content());
            equal(3, calls.get());
        }
    }

    private static void timesOutAndCancelsInFlightCalls() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch cancellationStarted = new CountDownLatch(1);
        try (Stub stub = new Stub(exchange -> {
            switch (calls.incrementAndGet()) {
                case 1 -> {
                    byte[] data = TEXT_RESPONSE.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, data.length);
                    exchange.getResponseBody().write(data[0]);
                    exchange.getResponseBody().flush();
                    await(release);
                }
                case 2 -> {
                    cancellationStarted.countDown();
                    await(release);
                }
                default -> reply(exchange, 200, TEXT_RESPONSE);
            }
        }); ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                DeepSeekClient timed = stub.client("", 1, Duration.ofMillis(800));
                expectFailure(FailureKind.TIMEOUT, true, false, () -> timed.complete(BASIC, control()));
                equal(1, calls.get());
                DeepSeekClient client = stub.client("", 1, Duration.ofSeconds(4));
                AtomicBoolean cancel = new AtomicBoolean();
                Future<ModelFailure> inflight = executor.submit(() -> expectFailure(FailureKind.CANCELLED, false, false,
                        () -> client.complete(BASIC, new TaskControl(Instant.now().plusSeconds(5), cancel::get))));
                await(cancellationStarted);
                cancel.set(true);
                inflight.get(2, TimeUnit.SECONDS);
                equal("完成", client.complete(BASIC, control()).content());
                equal(3, calls.get());
            } finally {
                release.countDown();
            }
            try {
                Thread.currentThread().interrupt();
                expectFailure(FailureKind.CANCELLED, false, false,
                        () -> stub.client("", 1, Duration.ofSeconds(1)).complete(BASIC, control()));
                check(Thread.currentThread().isInterrupted(), "interrupt flag retained");
            } finally {
                Thread.interrupted();
            }
        }
    }

    private static TaskControl control() {
        return TaskControl.forDuration(Duration.ofSeconds(5));
    }

    private static ModelFailure expectFailure(FailureKind kind, boolean retryable, boolean global,
                                              Callable<Response> call) throws Exception {
        try {
            call.call();
        } catch (ModelFailure failure) {
            equal(kind, failure.kind());
            equal(retryable, failure.retryable());
            equal(global, failure.global());
            check(!failure.getMessage().contains(KEY) && !failure.getMessage().contains(PROMPT), "safe failure text");
            equal(null, failure.getCause());
            return failure;
        }
        throw new AssertionError("Expected " + kind);
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static void await(CountDownLatch latch) {
        try {
            check(latch.await(5, TimeUnit.SECONDS), "latch timed out");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    private static void equal(Object expected, Object actual) {
        check(java.util.Objects.equals(expected, actual), "expected " + expected + ", got " + actual);
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static final class Stub implements AutoCloseable {
        private final HttpServer server;
        private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        private final AtomicReference<Throwable> failure = new AtomicReference<>();

        Stub(HttpHandler handler) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(executor);
            server.createContext("/", exchange -> {
                try (exchange) {
                    handler.handle(exchange);
                } catch (AssertionError | RuntimeException exception) {
                    failure.compareAndSet(null, exception);
                }
            });
            server.start();
        }

        URI url(String path) {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path);
        }

        DeepSeekClient client(String path, int parallelRequests, Duration timeout) {
            return new DeepSeekClient(new ReviewConfig.Model(url(path), "configured", parallelRequests, timeout), KEY);
        }

        @Override
        public void close() {
            server.stop(0);
            executor.close();
            if (failure.get() != null) {
                throw new AssertionError("Loopback handler failed", failure.get());
            }
        }
    }
}
