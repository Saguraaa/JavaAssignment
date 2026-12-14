package review.acceptance;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import review.App;

/** Test-only server for manual demos and browser tests. Close stdin to stop both listeners. */
public final class WorkbenchFixture {
    public static void main(String[] args) throws Exception {
        try (var model = new LoopbackModel();
             var app = App.start(Map.of("REVIEW_PORT", "0", "REVIEW_LOG_DIR",
                     Files.createTempDirectory(Path.of("build"), "workbench-").toString(),
                     "REVIEW_MODEL", "fixture", "REVIEW_MODEL_URL", model.baseUrl(),
                     "DEEPSEEK_API_KEY", "test-only"))) {
            System.out.println("Offline fixture http://127.0.0.1:" + app.port());
            System.in.read();
        }
    }
}
