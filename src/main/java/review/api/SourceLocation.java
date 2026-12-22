package review.api;

/** 用快照中的文件路径和行范围定位一段源码，供问题引用和修复替换共用。 */
public record SourceLocation(String path, int startLine, int endLine) {
    /** 校验源码位置，行号从 1 开始，范围包含首尾两行。 */
    public SourceLocation {
        path = SourceFile.normalizePath(path);
        if (startLine < 1 || endLine < startLine) {
            throw new IllegalArgumentException("Expected an inclusive, one-based line range");
        }
    }
}
