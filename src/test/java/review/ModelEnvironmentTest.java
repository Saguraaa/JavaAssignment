package review;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

public final class ModelEnvironmentTest {
    public static void main(String[] args) throws Exception {
        var file = Files.createTempDirectory(Path.of("build"), "env-test-").resolve(".env");
        var process = Map.of("REVIEW_MODEL", "system-model", "REVIEW_PORT", "9000");
        assert ModelEnvironment.load(file, process).equals(process);
        Files.writeString(file, "\uFEFFDEEPSEEK_API_KEY='fixture=#value' # local\r\n"
                + "export REVIEW_MODEL = \"test-model\"\r\n# comment\r\n\r\n"
                + "REVIEW_PORT=9001\r\nREVIEW_MODEL_URL=https://example.invalid\r\n");
        var local = ModelEnvironment.load(file, Map.of());
        assert local.equals(Map.of("DEEPSEEK_API_KEY", "fixture=#value", "REVIEW_MODEL", "test-model"));
        var merged = ModelEnvironment.load(file, process);
        assert merged.get("REVIEW_MODEL").equals("system-model");
        assert merged.get("REVIEW_PORT").equals("9000");
        assert merged.get("DEEPSEEK_API_KEY").equals("fixture=#value");
        Files.writeString(file, "DEEPSEEK_API_KEY=abc=123 # note\nREVIEW_MODEL=fixture\n");
        assert ModelEnvironment.load(file, Map.of()).get("DEEPSEEK_API_KEY").equals("abc=123");
        assert ModelEnvironment.load(file, Map.of("DEEPSEEK_API_KEY", "system"))
                .get("DEEPSEEK_API_KEY").equals("system");
        Files.writeString(file, "\nDEEPSEEK_API_KEY='private-test-value\n");
        try {
            ModelEnvironment.load(file, Map.of());
            throw new AssertionError("Unclosed quote accepted");
        } catch (IOException expected) {
            assert expected.getMessage().contains("line 2") && !expected.getMessage().contains("private-test-value");
        }
    }
}
