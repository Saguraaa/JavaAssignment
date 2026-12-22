package review.api;

import java.util.List;
import java.util.Map;
import java.util.Objects;

@FunctionalInterface
public interface StaticAnalyzer {
    /** 提取快照中的代码结构和诊断信息，并说明分析范围的限制。 */
    Analysis analyze(SourceSnapshot snapshot, TaskControl control);

    /** 提交源码的组织形式。 */
    enum SourceKind {
        SNIPPET, // 独立语句或代码片段
        METHOD,  // 单独提交的方法
        FILE     // 完整的 Java 源文件
    }

    /** 编译器给出的诊断级别。 */
    enum DiagnosticLevel {
        ERROR,   // 编译错误
        WARNING, // 编译警告
        NOTE,    // 提示信息
        OTHER    // 其他诊断
    }

    /** 诊断信息对应的源码来源。 */
    enum DiagnosticOrigin {
        USER_SOURCE,     // 用户提交的源码
        MISSING_CONTEXT, // 缺少依赖或必要的上下文
        WRAPPER          // 为分析方法或片段临时添加的外层代码
    }

    /** 调用点与提交内声明的关联情况。 */
    enum Resolution {
        CONFIRMED, // 已定位到对应的声明
        UNRESOLVED // 无法确认对应的声明
    }

    /** 一条编译诊断，来源标记帮助区分源码问题、缺失的依赖和临时包装代码引起的错误。 */
    record Diagnostic(String code, DiagnosticLevel level, DiagnosticOrigin origin,
                      String message, SourceLocation location) {
        public Diagnostic {
            ReviewReport.requireText(code, "diagnostic code");
            Objects.requireNonNull(level, "level");
            Objects.requireNonNull(origin, "origin");
            ReviewReport.requireText(message, "diagnostic message");
        }
    }

    /** 类型、字段或方法的声明，保存签名和源码位置，便于区分同名成员。 */
    record Declaration(String name, String signature, SourceLocation location) {
        public Declaration {
            ReviewReport.requireText(name, "declaration name");
            ReviewReport.requireText(signature, "signature");
            Objects.requireNonNull(location, "location");
        }
    }

    /** 源码中的调用位置，仅在能确认调用目标时附上提交内的声明位置。 */
    record CallSite(String symbol, SourceLocation location, Resolution resolution, SourceLocation declaration) {
        public CallSite {
            ReviewReport.requireText(symbol, "symbol");
            Objects.requireNonNull(location, "location");
            Objects.requireNonNull(resolution, "resolution");
            if ((declaration != null) != (resolution == Resolution.CONFIRMED)) {
                throw new IllegalArgumentException("Confirmed source resolutions require a declaration location");
            }
        }
    }

    /** 单个文件的结构和诊断信息，供本地路由选择专家，也供工具查询源码。 */
    record FileAnalysis(SourceKind kind, List<Declaration> types, List<Declaration> fields,
                        List<Declaration> methods, List<SourceLocation> loops, List<CallSite> calls,
                        List<Diagnostic> diagnostics) {
        public FileAnalysis {
            Objects.requireNonNull(kind, "kind");
            types = ReviewReport.list(types);
            fields = ReviewReport.list(fields);
            methods = ReviewReport.list(methods);
            loops = ReviewReport.list(loops);
            calls = ReviewReport.list(calls);
            diagnostics = ReviewReport.list(diagnostics);
        }
    }

    /** 按文件路径汇总的静态分析结果，分析流程完成时仍可能存在编译错误。 */
    record Analysis(Map<String, FileAnalysis> files, List<String> limitations, boolean compilationCompleted) {
        public Analysis {
            files = Map.copyOf(files);
            limitations = ReviewReport.list(limitations);
        }
    }
}
