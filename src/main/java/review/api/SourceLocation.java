package review.api;

public record SourceLocation(String path, int startLine, int endLine) {
    public SourceLocation {
        path = SourceFile.normalizePath(path);
        if (startLine < 1 || endLine < startLine) {
            throw new IllegalArgumentException("Expected an inclusive, one-based line range");
        }
    }
}
