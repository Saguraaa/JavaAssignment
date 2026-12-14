package review.api;

import java.util.List;
import java.util.Objects;

@FunctionalInterface
public interface FixValidator {
    Preview preview(SourceSnapshot snapshot, String expectedVersion, List<Replacement> replacements,
                    TaskControl control);

    enum Status { VERIFIED, REFERENCE_ONLY, CONFLICT, STALE, INVALID }

    record Replacement(SourceLocation location, String content) {
        public Replacement {
            Objects.requireNonNull(location, "location");
            Objects.requireNonNull(content, "content");
        }
    }

    record Suggestion(Status status, Replacement replacement, String reason) {
        public Suggestion {
            Objects.requireNonNull(status, "status");
            if (status == Status.VERIFIED) {
                Objects.requireNonNull(replacement, "replacement");
            } else {
                ReviewReport.requireText(reason, "fix verification reason");
            }
        }
    }

    record FileChange(String path, String before, String after) {
        public FileChange {
            path = SourceFile.normalizePath(path);
            Objects.requireNonNull(before, "before");
            Objects.requireNonNull(after, "after");
        }
    }

    record Preview(Status status, String sourceVersion, List<FileChange> changes,
                   List<StaticAnalyzer.Diagnostic> diagnostics, String reason) {
        public Preview {
            Objects.requireNonNull(status, "status");
            ReviewReport.requireText(sourceVersion, "source version");
            changes = ReviewReport.list(changes);
            diagnostics = ReviewReport.list(diagnostics);
            if (status != Status.VERIFIED) {
                ReviewReport.requireText(reason, "fix verification reason");
            }
        }
    }
}
