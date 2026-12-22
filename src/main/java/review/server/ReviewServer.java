package review.server;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.regex.Pattern;

import com.google.gson.Gson;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import review.api.AuditSink;
import review.api.ExecutionEvent;
import review.api.FixValidator;
import review.api.FixValidator.Replacement;
import review.api.JsonCodec;
import review.api.ReviewConfig;
import review.api.ReviewEngine;
import review.api.ReviewRequest;
import review.api.TaskControl;

public final class ReviewServer implements AutoCloseable {
    private static final String PREFIX = "/api/v1/";
    private static final String COOKIE = "review_session";
    private static final String JSON = "application/json; charset=utf-8";
    private static final Duration SESSION_LIFETIME = Duration.ofDays(1);
    private static final Duration EVENT_HEARTBEAT = Duration.ofSeconds(15);
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final Pattern EVENT_ID = Pattern.compile("[0-9]{1,19}");
    // 仅开放工作台使用的静态资源。
    private static final Map<String, Resource> RESOURCES = Map.of(
            "/", new Resource("index.html", "text/html; charset=utf-8"),
            "/index.html", new Resource("index.html", "text/html; charset=utf-8"),
            "/styles.css", new Resource("styles.css", "text/css; charset=utf-8"),
            "/core.js", new Resource("core.js", "text/javascript; charset=utf-8"),
            "/app.js", new Resource("app.js", "text/javascript; charset=utf-8"));

    /** 工作台静态资源对应的包内文件名和 HTTP 响应类型。 */
    private record Resource(String filename, String type) { }

    /** 局域网用户为当前浏览器会话申请授权时提交的访问密码。 */
    private record Credentials(String password) { }

    /** 用快照版本和选中的问题编号指定本次要合并预览的修复。 */
    private record PreviewRequest(String sourceVersion, List<String> findingIds) { }

    /** 受理审查后返回的任务编号、版本和状态，只有命令行客户端会收到访问令牌。 */
    private record Created(UUID taskId, String sourceVersion, TaskStore.Status status, String accessToken) { }

    private static final class Session {
        final String id;
        volatile boolean verified;
        Instant lastUsed;

        Session(String id, Instant lastUsed) {
            this.id = id;
            this.lastUsed = lastUsed;
        }
    }

    private static final class HttpError extends RuntimeException {
        final int status;

        HttpError(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private final HttpServer server;
    // 每个 HTTP 请求由独立的虚拟线程处理，审查任务另行调度。
    private final ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor();
    private final ReviewConfig config;
    private final TaskStore tasks;
    private final FixValidator validator;
    private final Function<UUID, List<String>> logs;
    private final byte[] password;
    private final Gson gson = JsonCodec.gson();
    private final SecureRandom random = new SecureRandom();
    // 浏览器会话保存访问授权和最近使用时间。
    private final Map<String, Session> sessions = new HashMap<>();
    private Instant lastSessionCleanup = Instant.EPOCH;
    private boolean closed;

    public ReviewServer(ReviewConfig config, ReviewEngine engine, FixValidator validator, AuditSink audit,
                        Function<UUID, List<String>> logs, String password) throws IOException {
        this.config = Objects.requireNonNull(config, "config");
        Objects.requireNonNull(engine, "engine");
        Objects.requireNonNull(audit, "audit");
        this.validator = Objects.requireNonNull(validator, "validator");
        this.logs = Objects.requireNonNull(logs, "logs");
        this.password = password == null || password.isBlank() ? null : password.getBytes(StandardCharsets.UTF_8);
        server = HttpServer.create(new InetSocketAddress(config.network().host(), config.network().port()), 0);
        tasks = new TaskStore(config, engine, audit);
        server.setExecutor(requests);
        server.createContext("/", this::handle);
    }

    public void start() {
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    /** 校验请求来源，将请求交给路由并统一处理错误响应。 */
    private void handle(HttpExchange exchange) {
        try (exchange) {
            try {
                basicHeaders(exchange);
                validateHostAndOrigin(exchange);
                route(exchange);
            } catch (HttpError error) {
                sendJson(exchange, error.status, Map.of("error", error.getMessage()));
            } catch (TaskStore.CapacityExceeded error) {
                sendJson(exchange, 429, Map.of("error", "审查队列已满，请稍后重试"));
            } catch (RuntimeException error) {
                sendJson(exchange, 500, Map.of("error", "服务未能完成请求"));
            }
        } catch (IOException ignored) {
            // The response stream can close when the client disconnects.
        }
    }

    /** 区分工作台资源和服务接口，按路径分发请求。 */
    private void route(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getRawPath();
        String method = exchange.getRequestMethod();
        if (!path.startsWith(PREFIX)) {
            serveStatic(exchange, path, method);
            return;
        }
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        switch (path.substring(PREFIX.length())) {
            case "health" -> {
                allow(exchange, "GET");
                sendJson(exchange, 200, Map.of("status", "ok"));
            }
            case "session" -> {
                allow(exchange, "POST");
                authenticate(exchange);
            }
            case "reviews" -> {
                allow(exchange, "POST");
                create(exchange);
            }
            default -> routeTask(exchange, path, method);
        }
    }

    /** 核对任务归属后，处理查询、取消、进度订阅、日志和修复预览。 */
    private void routeTask(HttpExchange exchange, String path, String method) throws IOException {
        String[] parts = path.substring(PREFIX.length()).split("/", -1);
        if (parts.length < 2 || parts.length > 3 || !parts[0].equals("reviews")) {
            throw notFound();
        }
        TaskStore.Task task = ownedTask(exchange, parts[1]);
        if (parts.length == 2) {
            if (method.equals("DELETE")) {
                tasks.cancel(task);
                sendJson(exchange, 200, Map.of("taskId", task.id, "status", task.status()));
            } else {
                allow(exchange, "GET", "DELETE");
                sendJson(exchange, 200, tasks.view(task));
            }
            return;
        }
        switch (parts[2]) {
            case "events" -> {
                allow(exchange, "GET");
                streamEvents(exchange, task);
            }
            case "logs" -> {
                allow(exchange, "GET");
                sendJson(exchange, 200, Map.of("lines", List.copyOf(logs.apply(task.id))));
            }
            case "preview" -> {
                allow(exchange, "POST");
                preview(exchange, task);
            }
            default -> throw notFound();
        }
    }

    private void authenticate(HttpExchange exchange) throws IOException {
        Credentials credentials = readJson(exchange, Credentials.class);
        boolean passwordMatches = password != null && credentials.password() != null
                && MessageDigest.isEqual(password, credentials.password().getBytes(StandardCharsets.UTF_8));
        if (!isLoopback(exchange) && !passwordMatches) {
            throw new HttpError(401, "局域网访问密码无效");
        }
        Session session = session(exchange, true);
        if (passwordMatches) {
            session.verified = true;
        }
        sendJson(exchange, 200, Map.of("status", "ok"));
    }

    /** 提交审查并立即返回任务号，命令行客户端还会收到本次任务的访问令牌。 */
    private void create(HttpExchange exchange) throws IOException {
        Session session = session(exchange, isLoopback(exchange));
        if (session == null || (!isLoopback(exchange) && !session.verified)) {
            throw new HttpError(401, "请先验证局域网访问密码");
        }
        ReviewRequest request = readJson(exchange, ReviewRequest.class);
        boolean cli = "cli".equals(exchange.getRequestHeaders().getFirst("X-Review-Client"));
        String token = cli ? token() : null;
        TaskStore.Task task = tasks.submit(session.id, token == null ? null : tokenHash(token), request);
        sendJson(exchange, 202, new Created(task.id, task.snapshot.version(), task.status(), token));
    }

    /** 用浏览器会话或命令行令牌确认调用方有权访问该任务。 */
    private TaskStore.Task ownedTask(HttpExchange exchange, String value) {
        UUID id;
        try {
            id = UUID.fromString(value);
        } catch (IllegalArgumentException error) {
            throw notFound();
        }
        if (!id.toString().equals(value)) {
            throw notFound();
        }
        TaskStore.Task task = tasks.get(id);
        if (task == null) {
            throw notFound();
        }
        if (task.tokenHash != null) {
            String header = exchange.getRequestHeaders().getFirst("Authorization");
            if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7) || header.length() != 50
                    || !TOKEN.matcher(header.substring(7)).matches()
                    || !MessageDigest.isEqual(task.tokenHash.getBytes(StandardCharsets.US_ASCII),
                            tokenHash(header.substring(7)).getBytes(StandardCharsets.US_ASCII))) {
                throw notFound();
            }
        } else {
            Session session = session(exchange, false);
            if (session == null || !task.session.equals(session.id) || (!isLoopback(exchange) && !session.verified)) {
                throw notFound();
            }
        }
        return task;
    }

    /** 通过 SSE 推送审查进度，重连时按事件序号补发遗漏的消息。 */
    private void streamEvents(HttpExchange exchange, TaskStore.Task task) throws IOException {
        String cursor = exchange.getRequestHeaders().getFirst("Last-Event-ID");
        if (cursor != null && !cursor.isEmpty() && !EVENT_ID.matcher(cursor).matches()) {
            throw new HttpError(400, "事件序号无效");
        }
        long sequence;
        try {
            sequence = cursor == null || cursor.isEmpty() ? 0L : Long.parseLong(cursor);
        } catch (NumberFormatException error) {
            throw new HttpError(400, "事件序号无效");
        }
        if (sequence > task.lastSequence()) {
            throw new HttpError(400, "事件序号无效");
        }
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache, no-transform");
        exchange.getResponseHeaders().set("X-Accel-Buffering", "no");
        exchange.sendResponseHeaders(200, 0);
        try (OutputStream output = exchange.getResponseBody()) {
            while (true) {
                TaskStore.Replay replay = task.replay(sequence, EVENT_HEARTBEAT);
                for (ExecutionEvent event : replay.events()) {
                    output.write(("id: " + event.sequence() + "\ndata: " + gson.toJson(event) + "\n\n")
                            .getBytes(StandardCharsets.UTF_8));
                    sequence = event.sequence();
                }
                if (replay.events().isEmpty() && !replay.terminal()) {
                    output.write(": heartbeat\n\n".getBytes(StandardCharsets.UTF_8));
                }
                output.flush();
                if (replay.terminal()) {
                    return;
                }
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    /** 核对源码版本和所选问题，合并已验证的修复并复核整批改动。 */
    private void preview(HttpExchange exchange, TaskStore.Task task) throws IOException {
        PreviewRequest input = readJson(exchange, PreviewRequest.class);
        if (input.sourceVersion() == null || input.sourceVersion().isBlank() || input.findingIds() == null
                || input.findingIds().isEmpty()) {
            throw new HttpError(400, "需指定快照版本和待预览的问题");
        }
        var report = task.report();
        if (report == null) {
            throw new HttpError(409, "审查报告尚未生成");
        }
        if (!task.snapshot.version().equals(input.sourceVersion())) {
            sendJson(exchange, 200, new FixValidator.Preview(FixValidator.Status.STALE,
                    task.snapshot.version(), List.of(), List.of(), "代码版本已更新，请重新审查"));
            return;
        }
        var seen = new HashSet<String>();
        var edits = new ArrayList<Replacement>();
        for (String id : input.findingIds()) {
            if (id == null || id.isBlank() || !seen.add(id)) {
                throw new HttpError(400, "问题编号无效或重复");
            }
            var finding = report.findings().stream().filter(item -> item.id().equals(id)).findFirst();
            var fix = finding.isPresent() ? finding.get().fix() : null;
            if (fix == null || fix.status() != FixValidator.Status.VERIFIED) {
                throw new HttpError(400, "所选问题没有通过静态验证的修复");
            }
            edits.add(fix.replacement());
        }
        var result = validator.preview(task.snapshot, input.sourceVersion(), List.copyOf(edits),
                TaskControl.forDuration(config.limits().reviewTimeout()));
        sendJson(exchange, 200, result);
    }

    private void serveStatic(HttpExchange exchange, String path, String method) throws IOException {
        Resource resource = RESOURCES.get(path);
        if (resource == null) {
            throw notFound();
        }
        allow(exchange, "GET", "HEAD");
        if (path.equals("/") || path.equals("/index.html")) {
            session(exchange, true);
        }
        try (var input = ReviewServer.class.getResourceAsStream("/web/" + resource.filename())) {
            if (input == null) {
                throw notFound();
            }
            exchange.getResponseHeaders().set("Content-Type", resource.type());
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            if (method.equals("HEAD")) {
                exchange.sendResponseHeaders(200, -1);
            } else {
                byte[] content = input.readAllBytes();
                exchange.sendResponseHeaders(200, content.length);
                exchange.getResponseBody().write(content);
            }
        }
    }

    private <T> T readJson(HttpExchange exchange, Class<T> type) throws IOException {
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || !contentType.split(";", 2)[0].strip().equalsIgnoreCase("application/json")) {
            throw new HttpError(400, "请求必须使用 application/json");
        }
        var input = exchange.getRequestBody();
        byte[] content = input.readNBytes(config.limits().maxRequestBytes());
        if (input.read() != -1) {
            throw new HttpError(413, "请求内容超出大小限制");
        }
        T value;
        try {
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content)).toString();
            value = gson.fromJson(json, type);
        } catch (RuntimeException | CharacterCodingException error) {
            // Gson wraps exceptions thrown by validating record constructors in RuntimeException.
            throw new HttpError(400, "请求内容或文件字段无效");
        }
        if (value == null) throw new HttpError(400, "请求缺少 JSON 数据");
        return value;
    }

    private void sendJson(HttpExchange exchange, int status, Object result) throws IOException {
        byte[] bytes = gson.toJson(result).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", JSON);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    /** 按 Cookie 恢复有效会话，仅在调用方允许时创建新会话。 */
    private Session session(HttpExchange exchange, boolean create) {
        synchronized (sessions) {
            Instant now = Instant.now();
            Instant noEarlierThan = now.minus(SESSION_LIFETIME);
            if (lastSessionCleanup.isBefore(now.minusSeconds(60))) {
                lastSessionCleanup = now;
                sessions.values().removeIf(session -> session.lastUsed.isBefore(noEarlierThan));
            }
            for (String header : exchange.getRequestHeaders().getOrDefault("Cookie", List.of())) {
                for (String item : header.split(";")) {
                    String[] cookie = item.strip().split("=", 2);
                    if (cookie.length == 2 && cookie[0].equals(COOKIE)) {
                        Session session = sessions.get(cookie[1]);
                        if (session != null && !session.lastUsed.isBefore(noEarlierThan)) {
                            session.lastUsed = now;
                            return session;
                        }
                    }
                }
            }
            if (!create) {
                return null;
            }
            var session = new Session(token(), now);
            sessions.put(session.id, session);
            exchange.getResponseHeaders().add("Set-Cookie", COOKIE + "=" + session.id + "; Path=/; HttpOnly; SameSite=Strict");
            return session;
        }
    }

    private String token() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String tokenHash(String token) {
        try {
            return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    private static void basicHeaders(HttpExchange exchange) {
        var headers = exchange.getResponseHeaders();
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("Content-Security-Policy", "default-src 'self'; object-src 'none'; base-uri 'none'; "
                + "frame-ancestors 'none'; form-action 'self'; style-src 'self' 'unsafe-inline'");
    }

    private void validateHostAndOrigin(HttpExchange exchange) {
        String authority = exchange.getRequestHeaders().getFirst("Host");
        if (authority == null) {
            throw new HttpError(400, "请求缺少有效主机");
        }
        try {
            URI expected = URI.create("http://" + authority);
            String host = expected.getHost();
            if (host == null || expected.getRawUserInfo() != null || !expected.getRawPath().isEmpty()
                    || expected.getRawQuery() != null || expected.getRawFragment() != null
                    || !acceptsHost(exchange, host)) {
                throw new HttpError(400, "请求主机无效");
            }
            String origin = exchange.getRequestHeaders().getFirst("Origin");
            if (origin != null && !origin.equalsIgnoreCase(expected.toString())) {
                throw new HttpError(403, "仅允许同源请求");
            }
            if ("cross-site".equalsIgnoreCase(exchange.getRequestHeaders().getFirst("Sec-Fetch-Site"))) {
                throw new HttpError(403, "仅允许同源请求");
            }
        } catch (IllegalArgumentException error) {
            throw new HttpError(400, "请求主机无效");
        }
    }

    private boolean acceptsHost(HttpExchange exchange, String input) {
        String host = input.startsWith("[") ? input.substring(1, input.length() - 1) : input;
        var address = exchange.getLocalAddress().getAddress();
        return host.equalsIgnoreCase(address.getHostAddress()) || host.equalsIgnoreCase(config.network().host())
                || (address.isLoopbackAddress() && (host.equalsIgnoreCase("localhost")
                        || host.equals("127.0.0.1") || host.equals("::1")));
    }

    private static boolean isLoopback(HttpExchange exchange) {
        return exchange.getRemoteAddress().getAddress().isLoopbackAddress();
    }

    private static void allow(HttpExchange exchange, String... methods) {
        if (List.of(methods).contains(exchange.getRequestMethod())) {
            return;
        }
        exchange.getResponseHeaders().set("Allow", String.join(", ", methods));
        throw new HttpError(405, "此路径不支持当前请求方法");
    }

    private static HttpError notFound() {
        return new HttpError(404, "资源不存在");
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        server.stop(0);
        requests.shutdownNow();
        tasks.close();
    }
}
