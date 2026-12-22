package review.api;

import java.util.Objects;

/** 提交中的一份 Java 源码，以相对路径标识，角色决定它能否作为修复目标。 */
public record SourceFile(String path, String content, Role role) {
    /** 文件在本次审查中的用途。 */
    public enum Role {
        TARGET, // 待审文件，可作为问题主位置和修复目标
        CONTEXT // 参考文件，仅用于理解代码和提供证据
    }

    public SourceFile {
        path = normalizePath(path);
        Objects.requireNonNull(content, "content");
        role = role == null ? Role.TARGET : role;
    }

    public int lineCount() {
        return Math.toIntExact(content.lines().count() + (content.isEmpty() || content.endsWith("\n")
                || content.endsWith("\r") ? 1 : 0));
    }

    /** 统一路径分隔符，只接受提交范围内的 Java 相对路径。 */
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
