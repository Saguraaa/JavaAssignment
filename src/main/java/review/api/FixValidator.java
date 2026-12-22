package review.api;

import java.util.List;
import java.util.Objects;

@FunctionalInterface
public interface FixValidator {
    /** 在指定版本的快照上验证整批修改，返回预览而不改写原文件。 */
    Preview preview(SourceSnapshot snapshot, String expectedVersion, List<Replacement> replacements,
                    TaskControl control);

    /** 修复建议的静态验证结果。 */
    enum Status {
        VERIFIED,       // 通过静态复核，可供用户确认
        REFERENCE_ONLY, // 验证不充分或引入新错误，仅供参考
        CONFLICT,       // 多处修改的行范围重叠
        STALE,          // 建议对应的源码版本已过期
        INVALID         // 修改无效或未改变源码
    }

    /** 一处按行替换的修改，位置始终以本次快照中的原始行号为准。 */
    record Replacement(SourceLocation location, String content) {
        public Replacement {
            Objects.requireNonNull(location, "location");
            Objects.requireNonNull(content, "content");
        }
    }

    /** 单个问题的修复建议，未通过静态验证时须说明原因。 */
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

    /** 同一文件合并所有替换前后的完整源码，供工作台对照查看。 */
    record FileChange(String path, String before, String after) {
        public FileChange {
            path = SourceFile.normalizePath(path);
            Objects.requireNonNull(before, "before");
            Objects.requireNonNull(after, "after");
        }
    }

    /** 整批修复的预览结果，关联原始快照版本、文件变化和合并后新增的编译诊断。 */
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
