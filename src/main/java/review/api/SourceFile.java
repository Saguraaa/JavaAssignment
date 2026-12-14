package review.api;

import java.util.Objects;

public record SourceFile(String path, String content, Role role) {
    public enum Role { TARGET, CONTEXT }

    public SourceFile {
        path = normalizePath(path);
        Objects.requireNonNull(content, "content");
        role = role == null ? Role.TARGET : role;
    }

    public int lineCount() {
        return Math.toIntExact(content.lines().count() + (content.isEmpty() || content.endsWith("\n")
                || content.endsWith("\r") ? 1 : 0));
    }

    public static String normalizePath(String path) {
        Objects.requireNonNull(path, "path");
        String normalized = path.replace('\\', '/');
        if (normalized.length() > 512 || !normalized.endsWith(".java")) {
            throw new IllegalArgumentException("Enter a relative .java file path");
        }
        for (String segment : normalized.split("/", -1)) {
            if (segment.isBlank() || segment.equals(".") || segment.equals("..")
                    || segment.chars().anyMatch(character -> Character.isISOControl(character)
                            || "<>:\"|?*".indexOf(character) >= 0)) {
                throw new IllegalArgumentException("Invalid relative Java source path");
            }
        }
        return normalized;
    }
}
