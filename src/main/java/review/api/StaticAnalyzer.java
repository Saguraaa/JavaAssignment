package review.api;

import java.util.List;
import java.util.Map;
import java.util.Objects;

@FunctionalInterface
public interface StaticAnalyzer {
    Analysis analyze(SourceSnapshot snapshot, TaskControl control);

    enum SourceKind { SNIPPET, METHOD, FILE }
    enum DiagnosticLevel { ERROR, WARNING, NOTE, OTHER }
    enum DiagnosticOrigin { USER_SOURCE, MISSING_CONTEXT, WRAPPER }
    enum Resolution { CONFIRMED, UNRESOLVED }

    record Diagnostic(String code, DiagnosticLevel level, DiagnosticOrigin origin,
                      String message, SourceLocation location) {
        public Diagnostic {
            ReviewReport.requireText(code, "diagnostic code");
            Objects.requireNonNull(level, "level");
            Objects.requireNonNull(origin, "origin");
            ReviewReport.requireText(message, "diagnostic message");
        }
    }

    record Declaration(String name, String signature, SourceLocation location) {
        public Declaration {
            ReviewReport.requireText(name, "declaration name");
            ReviewReport.requireText(signature, "signature");
            Objects.requireNonNull(location, "location");
        }
    }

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

    record Analysis(Map<String, FileAnalysis> files, List<String> limitations, boolean compilationCompleted) {
        public Analysis {
            files = Map.copyOf(files);
            limitations = ReviewReport.list(limitations);
        }
    }
}
