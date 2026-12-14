package review.audit;

import java.util.HashSet;
import java.util.Set;
import java.util.StringJoiner;
import java.util.regex.Pattern;

import review.api.AuditSink;
import review.api.ModelClient;
import review.api.ReviewReport;
import review.api.SourceTools;

final class AuditLine {
    private static final int MAX_SUMMARY_LENGTH = 512;
    private static final Pattern CONTROL = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]");
    private static final Pattern COUNT = Pattern.compile("[0-9]{1,9}");
    private static final Pattern DURATION = Pattern.compile("[0-9]{1,18}");

    private AuditLine() { }

    static String format(AuditSink.Entry entry) {
        StringBuilder line = new StringBuilder()
                .append("time=").append(entry.timestamp())
                .append(" taskId=").append(entry.taskId())
                .append(" threadId=").append(entry.threadId())
                .append(" stage=").append(entry.stage().name())
                .append(" state=").append(entry.state().name())
                .append(" action=").append(action(entry))
                .append(" summary=[").append(summary(entry)).append(']');
        if (entry.elapsedMillis() != null) {
            line.append(" elapsedMillis=").append(entry.elapsedMillis());
        }
        if (entry.usage() != null) {
            line.append(" inputTokens=").append(entry.usage().inputTokens())
                    .append(" outputTokens=").append(entry.usage().outputTokens());
        }
        return line.toString();
    }

    private static String action(AuditSink.Entry entry) {
        String tool = toolName(entry.action());
        return tool == null ? entry.stage().name() : tool;
    }

    private static String summary(AuditSink.Entry entry) {
        // A free-text scanner cannot reliably identify source, exception messages or credentials.
        // Accept only a state followed by known field names and tightly constrained values.
        String raw = entry.summary();
        if (raw.length() > MAX_SUMMARY_LENGTH || CONTROL.matcher(raw).find()) {
            return "摘要已省略";
        }
        String[] parts = raw.split(" ");
        String state = entry.state().name();
        if (!state.equals(parts[0])) {
            return "摘要已省略";
        }
        StringJoiner safe = new StringJoiner(" ").add(state);
        Set<String> emitted = new HashSet<>();
        for (int index = 1; index < parts.length; index++) {
            String field = parts[index];
            int at = field.indexOf('=');
            if (at < 1) {
                continue;
            }
            String key = field.substring(0, at);
            String value = safeValue(key, field.substring(at + 1));
            if (value != null && emitted.add(key)) {
                safe.add(key + '=' + value);
            }
        }
        return safe.toString();
    }

    private static String safeValue(String key, String value) {
        return switch (key) {
            case "agent", "adoptedAgent" -> enumName(ReviewReport.Agent.class, value);
            case "tool" -> toolName(value);
            case "toolStatus" -> enumName(SourceTools.Status.class, value);
            case "failure" -> enumName(ModelClient.FailureKind.class, value);
            case "result" -> enumName(ReviewReport.ExecutionStatus.class, value);
            case "gate" -> enumName(ReviewReport.Decision.class, value);
            case "quality" -> enumName(ReviewReport.Quality.class, value);
            case "hasPath", "hasSymbol", "reviewed" -> "true".equals(value) || "false".equals(value) ? value : null;
            case "queuePosition", "startLine", "endLine", "findingCount", "conflictCount", "fileCount",
                    "decisionCount", "adoptedCount" ->
                    count(COUNT, value);
            case "waitedMillis" -> count(DURATION, value);
            default -> null;
        };
    }

    private static String toolName(String value) {
        for (SourceTools.Name tool : SourceTools.Name.values()) {
            if (tool.wireName().equals(value)) {
                return tool.wireName();
            }
        }
        return null;
    }

    private static <E extends Enum<E>> String enumName(Class<E> type, String value) {
        try {
            return Enum.valueOf(type, value).name();
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static String count(Pattern pattern, String value) {
        return pattern.matcher(value).matches() ? Long.toString(Long.parseLong(value)) : null;
    }
}
