package review.acceptance;

import com.google.gson.*;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import review.api.JsonCodec;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** A loopback-only OpenAI protocol fixture. This class is excluded from the application JAR. */
public final class LoopbackModel implements AutoCloseable {
    private static final Gson JSON = JsonCodec.gson();
    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    final AtomicInteger requests = new AtomicInteger();
    final AtomicInteger peak = new AtomicInteger();
    private final AtomicInteger active = new AtomicInteger();

    public LoopbackModel() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        server.setExecutor(executor);
        server.createContext("/chat/completions", this::respond);
        server.start();
    }

    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void respond(HttpExchange exchange) throws IOException {
        int now = active.incrementAndGet();
        peak.accumulateAndGet(now, Math::max);
        requests.incrementAndGet();
        try (exchange) {
            var input = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8)).getAsJsonObject();
            if (!"Bearer test-only".equals(exchange.getRequestHeaders().getFirst("Authorization"))
                    || !"fixture".equals(input.get("model").getAsString())) {
                exchange.sendResponseHeaders(401, -1);
                return;
            }
            var messages = input.getAsJsonArray("messages");
            var prompt = messages.get(0).getAsJsonObject().get("content").getAsString();
            var user = messages.get(1).getAsJsonObject().get("content").getAsString();
            Map<String, Object> assistant = new HashMap<>();
            assistant.put("role", "assistant");
            boolean router = prompt.contains("focusHint");
            String result;
            String path = user.contains("samples/Metrics.java") ? "samples/Metrics.java" : "Metrics.java";
            if (router) {
                String specialist = user.contains("Labels.java") ? "STYLE" :
                        user.contains("Join.java") ? "PERFORMANCE" : "BUG";
                result = JSON.toJson(Map.of("experts", List.of(Map.of("agent", specialist,
                        "focusHint", "按示例核实行号与证据"))));
            } else if (prompt.contains("conflictId")) {
                result = "{\"decisions\":[]}";
            } else if (user.contains("Labels.java") && prompt.contains("Expert scope: Readability")) {
                result = example("Labels.java", 3, "String x =", "LOW", "变量名缺少含义",
                        "x 保存开关的显示文字，名称没有表达用途。", "将 x 改名为 label，或直接返回条件表达式。");
            } else if (user.contains("Join.java") && prompt.contains("Expert scope: Costs")) {
                result = example("Join.java", 4, "text += part;", "MEDIUM", "循环反复复制已拼接内容",
                        "每轮都要把此前的字符串复制到新结果中，片段越多，累计复制量越大。", "改用 StringBuilder 逐项追加。");
            } else if (user.contains(path) && user.contains("return total / count;")) {
                if (messages.size() == 2 && input.has("tools")) {
                    assistant.put("tool_calls", List.of(Map.of("type", "function", "id", "call01",
                            "function", Map.of("name", "readSource", "arguments",
                                    JSON.toJson(Map.of("path", path, "startLine", 3, "endLine", 3))))));
                    result = null;
                } else {
                    result = """
                            {"findings":[{"severity":"MEDIUM","title":"平均值丢失小数部分",
                             "issueKey":"integer-division","explanation":"两个 int 先整除，再转换为 double。",
                             "primary":{"path":"samples/Metrics.java","startLine":3,"endLine":3},
                             "impact":"INTRODUCED","change":{"location":{"path":"samples/Metrics.java","startLine":3,"endLine":3},
                               "quote":"return total / count;","reason":"新返回语句的除法在整数类型上求值。"},
                             "evidence":[{"location":{"path":"samples/Metrics.java","startLine":3,"endLine":3},
                               "quote":"return total / count;","relationship":"参与运算的参数均为 int"}],
                             "recommendation":"在除法前将分子转换为 double。",
                             "replacement":{"location":{"path":"samples/Metrics.java","startLine":3,"endLine":3},
                               "content":"        return (double) total / count;"}}],"unverified":[]}
                            """.replace("samples/Metrics.java", path);
                    if (user.contains("OtherMetrics.java") && user.contains("class OtherMetrics")) {
                        var review = JsonParser.parseString(result).getAsJsonObject();
                        var findings = review.getAsJsonArray("findings");
                        findings.add(JsonParser.parseString(findings.get(0).toString().replace("Metrics.java", "OtherMetrics.java")));
                        result = JSON.toJson(review);
                    }
                }
            } else {
                result = "{\"findings\":[],\"unverified\":[]}";
            }
            if (result != null) assistant.put("content", result);
            var response = Map.of("choices", List.of(Map.of("index", 0, "message", assistant,
                    "finish_reason", result == null ? "tool_calls" : "stop")),
                    "usage", Map.of("prompt_tokens", 90, "completion_tokens", 40, "total_tokens", 130));
            byte[] data = JSON.toJson(response).getBytes(StandardCharsets.UTF_8);
            try { Thread.sleep(175); }
            catch (InterruptedException ex) { Thread.currentThread().interrupt(); return; }
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
            exchange.sendResponseHeaders(200, data.length);
            exchange.getResponseBody().write(data);
        } finally {
            active.decrementAndGet();
        }
    }

    private static String example(String path, int line, String quote, String severity, String title,
                                  String explanation, String recommendation) {
        var location = Map.of("path", path, "startLine", line, "endLine", line);
        var evidence = Map.of("location", location, "quote", quote, "relationship", explanation);
        var finding = Map.of("primary", location, "title", title, "severity", severity,
                "explanation", explanation, "recommendation", recommendation, "evidence", List.of(evidence));
        return JSON.toJson(Map.of("findings", List.of(finding), "unverified", List.of()));
    }

    @Override public void close() {
        server.stop(0);
        executor.close();
    }

    public static void main(String[] args) throws Exception {
        try (var model = new LoopbackModel()) {
            System.out.println("Local test fixture only: " + model.baseUrl());
            new CountDownLatch(1).await();
        }
    }
}
