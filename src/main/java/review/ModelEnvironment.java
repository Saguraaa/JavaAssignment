package review;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Local model defaults for the service only. A working directory cannot redirect a system API key. */
final class ModelEnvironment {
    // 仅允许本地文件补充模型名和密钥，避免覆盖服务地址等配置。
    private static final Set<String> KEYS = Set.of("DEEPSEEK_API_KEY", "REVIEW_MODEL");

    private ModelEnvironment() { }

    /** 从 .env 补充缺失的配置，保留进程环境中已有的值。 */
    static Map<String, String> load(Path file, Map<String, String> environment) throws IOException {
        if (Files.notExists(file)) return environment;
        var merged = new HashMap<>(environment);
        int number = 0;
        for (String raw : Files.readAllLines(file)) {
            number++;
            String line = raw.replaceFirst("^\uFEFF", "").strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (line.startsWith("export ")) line = line.substring(7).stripLeading();
            int equals = line.indexOf('=');
            String name = (equals < 0 ? line : line.substring(0, equals)).strip();
            if (!KEYS.contains(name) || environment.containsKey(name)) continue;
            if (equals < 0) throw invalid(number);
            String value = line.substring(equals + 1).strip();
            if (value.startsWith("\"") || value.startsWith("'")) {
                int end = value.indexOf(value.charAt(0), 1);
                if (end < 0) throw invalid(number);
                String suffix = value.substring(end + 1).stripLeading();
                if (!suffix.isEmpty() && !suffix.startsWith("#")) throw invalid(number);
                value = value.substring(1, end);
            } else {
                value = value.replaceFirst("\\s+#.*$", "").stripTrailing();
                if (value.startsWith("#")) value = "";
            }
            merged.put(name, value);
        }
        return Map.copyOf(merged);
    }

    private static IOException invalid(int line) {
        return new IOException("Invalid .env assignment on line " + line);
    }
}
