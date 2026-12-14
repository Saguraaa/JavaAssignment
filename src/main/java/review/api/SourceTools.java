package review.api;

import java.util.Objects;

@FunctionalInterface
public interface SourceTools {
    Result execute(SourceSnapshot snapshot, StaticAnalyzer.Analysis analysis, Call call, TaskControl control);

    enum Status { OK, INVALID_ARGUMENT, NOT_FOUND, UNAVAILABLE }

    enum Name {
        GET_FILE_TREE("getFileTree"), READ_SOURCE("readSource"), GET_METHOD_SOURCE("getMethodSource"),
        FIND_REFERENCES("findReferences"), GET_DIAGNOSTICS("getDiagnostics");

        private final String wireName;

        Name(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        public static Name fromWireName(String wireName) {
            for (Name name : values()) {
                if (name.wireName.equals(wireName)) {
                    return name;
                }
            }
            throw new IllegalArgumentException("Unknown source tool");
        }
    }

    record Call(Name name, String path, Integer startLine, Integer endLine, String symbol) {
        public Call {
            Objects.requireNonNull(name, "name");
            if (path != null) {
                path = SourceFile.normalizePath(path);
            }
            if ((startLine == null) != (endLine == null)
                    || (startLine != null && (startLine < 1 || endLine < startLine))) {
                throw new IllegalArgumentException("Specify a complete one-based inclusive line range");
            }
            switch (name) {
                case GET_FILE_TREE -> {
                    if (path != null || startLine != null || symbol != null) {
                        throw new IllegalArgumentException("getFileTree takes no arguments");
                    }
                }
                case READ_SOURCE -> {
                    if (path == null || symbol != null) {
                        throw new IllegalArgumentException("readSource requires a file path and optional lines");
                    }
                }
                case GET_METHOD_SOURCE -> {
                    if (path == null || startLine != null || symbol == null || symbol.isBlank()) {
                        throw new IllegalArgumentException("getMethodSource requires a file path and method symbol");
                    }
                }
                case FIND_REFERENCES -> {
                    if (startLine != null || symbol == null || symbol.isBlank()) {
                        throw new IllegalArgumentException("findReferences requires a symbol and optional file path");
                    }
                }
                case GET_DIAGNOSTICS -> {
                    if (path == null || startLine != null || symbol != null) {
                        throw new IllegalArgumentException("getDiagnostics requires a file path");
                    }
                }
            }
        }
    }

    record Result(Status status, String content, String summary) {
        public Result {
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(content, "content");
            ReviewReport.requireText(summary, "tool summary");
        }
    }
}
