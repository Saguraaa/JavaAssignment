package review;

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

public final class Main {
    private Main() { }

    public static void main(String[] args) {
        if (args.length > 1 || (args.length == 1 && !args[0].equals("--self-check"))) {
            throw new IllegalArgumentException("Usage: java -jar java-review.jar [--self-check]");
        }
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
