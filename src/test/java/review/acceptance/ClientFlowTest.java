package review.acceptance;

import review.App;
import review.api.JsonCodec;
import review.api.ReviewReport;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** The same process boundary and output format used by External Tools and CI. */
public final class ClientFlowTest {
    public static void main(String[] args) throws Exception {
        var dir = Files.createTempDirectory(Path.of("build"), "cli-test-");
        try (var fixture = new LoopbackModel();
             var app = App.start(Map.of("REVIEW_PORT", "0", "REVIEW_LOG_DIR", dir.toString(),
                     "REVIEW_MODEL", "fixture", "REVIEW_MODEL_URL", fixture.baseUrl(), "DEEPSEEK_API_KEY", "test-only"))) {
            var file = Path.of("examples/cases/Metrics.java").toAbsolutePath();
            String output = cli(app.port(), 0, "ide", file.toString());
            assert output.startsWith("[Java Review] 正在提交 Metrics.java") : output;
            assert output.contains("已受理，任务 ID ") && output.contains("审查完成，发现 1 个问题") : output;
            assert output.indexOf("已受理") < output.indexOf("审查完成") : output;
            assert output.contains(file + ":3:1: [MEDIUM]") : output;
            assert output.contains("quality=WARN gate=ALLOW findings=1");
            assert cli(app.port(), 0, "ide", "examples/cases/Labels.java").contains(":3:1: [LOW]");
            assert cli(app.port(), 0, "ide", "examples/cases/Join.java").contains(":4:1: [MEDIUM]");
            assert cli(app.port(), 0, "ide", "examples/cases/Positive.java").contains("quality=PASS gate=ALLOW findings=0");
            assert cli(app.port(), 2, "ide", "pom.xml").contains("Invalid");
            var report = dir.resolve("output.json");
            String ciOutput = cli(app.port(), 0, "review", "examples/review-request.json", report.toString());
            assert ciOutput.startsWith("task=") && !ciOutput.contains("[Java Review]") : ciOutput;
            var result = JsonCodec.gson().fromJson(Files.readString(report), ReviewReport.class);
            assert result.findings().getFirst().primary().path().equals("samples/Metrics.java");
            assert !Files.readString(report).contains("accessToken");
            var pr = dir.resolve("pr.json");
            var prReport = dir.resolve("pr-report.json");
            String source = Files.readString(file);
            var change = new review.api.ReviewRequest.DiffFile("Metrics.java",
                    "@@ -3 +3 @@\n-        return (double) total / count;\n+        return total / count;");
            var github = new review.api.ReviewRequest(List.of(new review.api.SourceFile("Metrics.java", source, null)),
                    review.api.ReviewRequest.Origin.GITHUB, List.of(change));
            Files.writeString(pr, JsonCodec.gson().toJson(github));
            cli(app.port(), 0, "review", pr.toString(), prReport.toString());
            var feedback = JsonCodec.gson().fromJson(Files.readString(prReport), ReviewReport.class);
            assert feedback.findings().getFirst().impact() == ReviewReport.Impact.INTRODUCED;
        }
        try (var app = App.start(Map.of("REVIEW_PORT", "0", "REVIEW_LOG_DIR", dir.toString()))) {
            var error = cli(app.port(), 1, "ide", "examples/cases/Positive.java");
            assert error.contains("gate=BLOCK") && error.contains("FAILED") : error;
            assert error.contains("审查失败") && !error.contains("审查完成") : error;
            assert error.contains("DEEPSEEK_API_KEY") || error.contains("配置") : error;
        }
    }

    private static String cli(int port, int code, String... args) throws Exception {
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                "-cp", System.getProperty("java.class.path"), "review.Main"));
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("REVIEW_PORT", Integer.toString(port));
        var child = builder.start();
        try {
            assert child.waitFor(25, TimeUnit.SECONDS) : "CLI timeout";
            var output = new String(child.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assert child.exitValue() == code : output;
            assert !output.contains("test-only") && !output.contains("accessToken") : output;
            return output;
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }
}
