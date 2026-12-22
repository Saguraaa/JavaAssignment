package review.api;

import java.util.Objects;

@FunctionalInterface
public interface SourceTools {
    /** 在本次提交的范围内查询源码或静态分析结果。 */
    Result execute(SourceSnapshot snapshot, StaticAnalyzer.Analysis analysis, Call call, TaskControl control);

    /** 只读工具的执行结果。 */
    enum Status {
        OK,               // 查询成功
        INVALID_ARGUMENT, // 工具参数不符合要求
        NOT_FOUND,        // 未找到请求的文件或符号
        UNAVAILABLE       // 缺少完成查询所需的信息
    }

    /** 模型可以在当前提交中使用的只读工具。 */
    enum Name {
        GET_FILE_TREE("getFileTree"),         // 列出本次提交的文件
        READ_SOURCE("readSource"),            // 读取文件全文或指定行
        GET_METHOD_SOURCE("getMethodSource"), // 读取指定方法的源码
        FIND_REFERENCES("findReferences"),    // 查询符号的引用位置
        GET_DIAGNOSTICS("getDiagnostics");    // 获取指定文件的静态诊断

        // 模型在工具调用中使用的名称。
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

    /** 将模型提供的参数整理成只读查询，工具类型决定需要提供哪些定位信息。 */
    record Call(Name name, String path, Integer startLine, Integer endLine, String symbol) {
        /** 根据工具用途校验路径、行号和符号等参数的组合。 */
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

    /** 一次源码查询的结果，供模型读取的详细内容与简短摘要分开保存。 */
    record Result(Status status, String content, String summary) {
        public Result {
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(content, "content");
            ReviewReport.requireText(summary, "tool summary");
        }
    }
}
