package review.analysis;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import review.api.FixValidator;
import review.api.SourceFile;
import review.api.SourceLocation;
import review.api.SourceSnapshot;
import review.api.StaticAnalyzer;
import review.api.StaticAnalyzer.Analysis;
import review.api.StaticAnalyzer.Diagnostic;
import review.api.StaticAnalyzer.DiagnosticLevel;
import review.api.StaticAnalyzer.DiagnosticOrigin;
import review.api.StaticAnalyzer.SourceKind;
import review.api.TaskControl;

public final class JavaFixValidator implements FixValidator {
    // 修改前后共用同一分析器，便于对照诊断结果。
    private final StaticAnalyzer analyzer;

    public JavaFixValidator(StaticAnalyzer analyzer) {
        this.analyzer = Objects.requireNonNull(analyzer, "analyzer");
    }

    /** 核对源码版本和替换范围，排除冲突后对整批修改进行静态验证。 */
    @Override
    public Preview preview(SourceSnapshot snapshot, String expectedVersion, List<Replacement> replacements,
                           TaskControl control) {
        control.check();
        String version = snapshot.version();
        if (!version.equals(expectedVersion)) {
            return rejected(Status.STALE, version, "The replacement was prepared for a different source version.");
        }
        if (replacements == null || replacements.isEmpty()) {
            return rejected(Status.INVALID, version, "Select at least one replacement.");
        }
        var grouped = new LinkedHashMap<String, List<Replacement>>();
        for (Replacement replacement : replacements) {
            control.check();
            try {
                if (replacement == null) {
                    return rejected(Status.INVALID, version, "A replacement is missing.");
                }
                snapshot.validate(replacement.location(), true);
            } catch (IllegalArgumentException exception) {
                return rejected(Status.INVALID, version, exception.getMessage());
            }
            grouped.computeIfAbsent(replacement.location().path(), ignored -> new ArrayList<>()).add(replacement);
        }

        var updates = new ArrayList<SourceFile>();
        var changes = new ArrayList<FileChange>();
        var originalLines = new HashMap<String, int[]>();
        for (SourceFile file : snapshot.files()) {
            control.check();
            List<Replacement> edits = grouped.get(file.path());
            if (edits == null) {
                updates.add(file);
                continue;
            }
            edits.sort(Comparator.comparingInt(edit -> edit.location().startLine()));
            int previousEnd = 0;
            for (Replacement edit : edits) {
                if (edit.location().startLine() <= previousEnd) {
                    return rejected(Status.CONFLICT, version, "Replacement ranges overlap in " + file.path() + ".");
                }
                previousEnd = edit.location().endLine();
            }
            EditedFile edited = apply(file, edits, control);
            updates.add(edited.file());
            if (!file.content().equals(edited.file().content())) {
                changes.add(new FileChange(file.path(), file.content(), edited.file().content()));
                originalLines.put(file.path(), edited.originalLines());
            }
        }
        if (changes.isEmpty()) {
            return rejected(Status.INVALID, version, "The replacements do not change the submitted source.");
        }

        Analysis before = analyzer.analyze(snapshot, control);
        control.check();
        Analysis after = analyzer.analyze(SourceSnapshot.capture(updates), control);
        control.check();
        List<Diagnostic> added = addedDiagnostics(updates, before, after, originalLines, control);
        if (added.stream().anyMatch(diagnostic -> diagnostic.level() == DiagnosticLevel.ERROR)) {
            return new Preview(Status.REFERENCE_ONLY, version, changes, added,
                    "The merged replacements introduce javac errors.");
        }
        if (!after.compilationCompleted() || updates.stream().anyMatch(file -> !after.files().containsKey(file.path()))
                || changes.stream().anyMatch(change -> losesStructure(before, after, change.path()))) {
            return new Preview(Status.REFERENCE_ONLY, version, changes, added,
                    "javac could not fully verify the merged replacements.");
        }
        return new Preview(Status.VERIFIED, version, changes, added, null);
    }

    /** 在内存中按行合并替换内容，并记录未改动的行在原文件中的位置。 */
    private static EditedFile apply(SourceFile original, List<Replacement> edits, TaskControl control) {
        var lines = new SourceLines(original);
        var content = new StringBuilder(original.content().length());
        var originalOffsets = new int[lines.count() + 1];
        Arrays.fill(originalOffsets, -1);
        String separator = "";
        int editIndex = 0;
        for (int line = 1; line <= lines.count();) {
            control.check();
            Replacement edit = editIndex < edits.size() ? edits.get(editIndex) : null;
            if (edit != null && edit.location().startLine() == line) {
                int last = edit.location().endLine();
                if (edit.content().isEmpty() || !edit.content().equals(lines.slice(line, last))) {
                    if (!edit.content().isEmpty()) {
                        appendPart(content, separator);
                        appendPart(content, edit.content());
                        separator = lines.terminator(last);
                    }
                    line = last + 1;
                    editIndex++;
                    continue;
                }
                editIndex++;
            }
            appendPart(content, separator);
            originalOffsets[line] = content.length();
            content.append(lines.slice(line, line));
            separator = lines.terminator(line);
            line++;
        }

        var updated = new SourceFile(original.path(), content.toString(), original.role());
        var updatedLines = new SourceLines(updated);
        var lineMap = new int[updatedLines.count() + 1];
        for (int originalLine = 1; originalLine < originalOffsets.length; originalLine++) {
            int offset = originalOffsets[originalLine];
            if (offset >= 0) {
                int line = updatedLines.lineAt(offset);
                if (updatedLines.start(line) == offset && lines.slice(originalLine, originalLine)
                        .equals(updatedLines.slice(line, line))) {
                    lineMap[line] = originalLine;
                }
            }
        }
        return new EditedFile(updated, lineMap);
    }

    // A deletion may bring two independent line breaks together. Keep the empty
    // line between them even when the first ends in CR and the next starts in LF.
    private static void appendPart(StringBuilder content, String part) {
        if (!content.isEmpty() && content.charAt(content.length() - 1) == '\r' && part.startsWith("\n")) {
            content.append('\n');
        }
        content.append(part);
    }

    /** 按原行号比对各文件的诊断，筛出本次修改新增的问题。 */
    private static List<Diagnostic> addedDiagnostics(List<SourceFile> files, Analysis before, Analysis after,
                                                     Map<String, int[]> originalLines, TaskControl control) {
        var added = new ArrayList<Diagnostic>();
        for (SourceFile file : files) {
            control.check();
            var baseline = new HashMap<Diagnostic, Integer>();
            for (Diagnostic diagnostic : diagnostics(before, file.path())) {
                baseline.merge(diagnostic, 1, Integer::sum);
            }
            int[] lineMap = originalLines.get(file.path());
            for (Diagnostic diagnostic : diagnostics(after, file.path())) {
                Diagnostic candidate = originalDiagnostic(diagnostic, lineMap);
                Integer count = baseline.get(candidate);
                if (count == null) {
                    added.add(diagnostic);
                } else if (count == 1) {
                    baseline.remove(candidate);
                } else {
                    baseline.put(candidate, count - 1);
                }
            }
        }
        return added;
    }

    private static List<Diagnostic> diagnostics(Analysis analysis, String path) {
        var file = analysis.files().get(path);
        if (file == null) {
            return List.of();
        }
        return file.diagnostics().stream().filter(item -> item.origin() != DiagnosticOrigin.WRAPPER).toList();
    }

    private static Diagnostic originalDiagnostic(Diagnostic diagnostic, int[] lines) {
        SourceLocation location = diagnostic.location();
        if (lines == null) {
            return diagnostic;
        }
        if (location == null || location.endLine() >= lines.length || lines[location.startLine()] == 0) {
            return null;
        }
        int first = lines[location.startLine()];
        for (int line = location.startLine(); line <= location.endLine(); line++) {
            if (lines[line] != first + line - location.startLine()) {
                return null;
            }
        }
        return new Diagnostic(diagnostic.code(), diagnostic.level(), diagnostic.origin(), diagnostic.message(),
                new SourceLocation(location.path(), first, lines[location.endLine()]));
    }

    private static boolean losesStructure(Analysis before, Analysis after, String path) {
        var oldFile = before.files().get(path);
        var newFile = after.files().get(path);
        return oldFile != null && newFile != null && newFile.kind() != oldFile.kind()
                && (oldFile.kind() == SourceKind.FILE || newFile.kind() == SourceKind.SNIPPET);
    }

    private static Preview rejected(Status status, String version, String reason) {
        return new Preview(status, version, List.of(), List.of(), reason);
    }

    /** 修复后的文件及未改动行对应的原行号，用于识别因行号偏移而移动的旧诊断。 */
    private record EditedFile(SourceFile file, int[] originalLines) { }
}
