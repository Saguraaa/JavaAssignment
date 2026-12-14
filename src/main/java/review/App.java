package review;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

import review.analysis.JavaAnalyzer;
import review.analysis.JavaFixValidator;
import review.analysis.SubmissionTools;
import review.api.ReviewConfig;
import review.audit.TextAuditLog;
import review.engine.AgentEngine;
import review.model.DeepSeekClient;
import review.server.ReviewServer;

/** Owns the lifetime of the HTTP service and the independent audit writer. */
public final class App implements AutoCloseable {
    private final ReviewServer server;
    private final TextAuditLog audit;
    private final DeepSeekClient model;

    private App(ReviewServer server, TextAuditLog audit, DeepSeekClient model) {
        this.server = server;
        this.audit = audit;
        this.model = model;
    }

    public static App start(Map<String, String> environment) throws IOException {
        var config = ReviewConfig.fromEnvironment(environment);
        var analyzer = new JavaAnalyzer();
        var validator = new JavaFixValidator(analyzer);
        var directory = Path.of(environment.getOrDefault("REVIEW_LOG_DIR", "logs"));
        var model = new DeepSeekClient(config.model(), environment.get("DEEPSEEK_API_KEY"));
        try {
            var engine = new AgentEngine(config, analyzer, new SubmissionTools(), validator, model);
            return startServer(config, environment.get("REVIEW_PASSWORD"), directory, model, engine, validator);
        } catch (Exception failure) {
            model.close();
            throw failure;
        }
    }

    private static App startServer(ReviewConfig config, String password, Path directory, DeepSeekClient model,
                                   AgentEngine engine, JavaFixValidator validator) throws IOException {
        var audit = new TextAuditLog(directory);
        try {
            var server = new ReviewServer(config, engine, validator, audit, audit::lines,
                    password);
            try {
                server.start();
                return new App(server, audit, model);
            } catch (Exception failure) {
                server.close();
                throw failure;
            }
        } catch (Exception failure) {
            audit.close();
            throw failure;
        }
    }

    public int port() {
        return server.port();
    }

    @Override public void close() {
        // Let pending tasks finish their last audit records before draining the writer.
        try (audit; model; server) {
            // Reverse resource order stops producers before closing the model and audit writer.
        }
    }
}
