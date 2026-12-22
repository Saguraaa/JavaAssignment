package review;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import review.api.JsonCodec;
import review.api.ReviewConfig;
import review.api.ReviewReport;
import review.api.ReviewReport.Agent;
import review.api.ReviewReport.Check;
import review.api.ReviewReport.CheckStatus;
import review.api.ReviewRequest;
import review.api.SourceFile;
import review.client.ReviewCli;

public final class Main {
    private Main() { }

    /** 根据启动参数选择服务、命令行审查或自检模式。 */
    public static void main(String[] args) throws Exception {
        if (args.length > 0 && (args[0].equals("ide") || args[0].equals("review"))) {
            System.exit(ReviewCli.run(args, System.out, System.err));
            return;
        }
        if (args.length == 1 && args[0].equals("--self-check")) {
            selfCheck();
            return;
        }
        if (args.length > 0 && !(args.length == 1 && args[0].equals("serve"))) {
            System.out.println("Usage: java -jar java-review.jar [serve|--self-check|--help|ide FILE.java|review REQUEST.json REPORT.json]");
            if (args.length != 1 || !args[0].equals("--help")) System.exit(2);
            return;
        }
        var environment = ModelEnvironment.load(Path.of(".env"), System.getenv());
        var config = ReviewConfig.fromEnvironment(environment);
        App app = App.start(environment);
        Runtime.getRuntime().addShutdownHook(new Thread(app::close, "review-shutdown"));
        System.out.printf("Java Review: http://%s:%d/%n", config.network().host(), app.port());
        if (config.model().name() == null || environment.getOrDefault("DEEPSEEK_API_KEY", "").isBlank()) {
            System.out.println("Model unavailable. Set REVIEW_MODEL and DEEPSEEK_API_KEY in .env or the environment, then restart.");
        }
    }

    /** 用示例报告检查序列化和门禁结果，无需连接模型。 */
    private static void selfCheck() {
        ReviewConfig config = ReviewConfig.fromEnvironment(Map.of());
        var request = new ReviewRequest(List.of(new SourceFile("Sample.java", "int count = 0;", null)));
        var check = new Check("batch-1", Agent.BUG, List.of("Sample.java"), CheckStatus.SUCCEEDED, null);
        var report = config.gatePolicy().report(UUID.randomUUID(), request, List.of(check),
                List.of(), List.of(), List.of(), List.of(), false);
        var gson = JsonCodec.gson();
        ReviewReport restored = gson.fromJson(gson.toJson(report), ReviewReport.class);
        restored.validateAgainst(request.snapshot());
        if (!report.equals(restored) || restored.gate().decision() != ReviewReport.Decision.ALLOW) {
            throw new IllegalStateException("Review self-check failed");
        }
        System.out.println("Review self-check passed.");
    }
}
