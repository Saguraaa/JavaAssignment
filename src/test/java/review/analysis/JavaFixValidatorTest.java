package review.analysis;

import java.time.Duration;
import java.util.List;

import review.api.FixValidator.Preview;
import review.api.FixValidator.Replacement;
import review.api.FixValidator.Status;
import review.api.SourceFile;
import review.api.SourceLocation;
import review.api.SourceSnapshot;
import review.api.TaskControl;

public final class JavaFixValidatorTest {
    private static final JavaFixValidator VALIDATOR = new JavaFixValidator(new JavaAnalyzer());

    public static void main(String[] args) {
        rejectInvalidSelections();
        mergeOriginalLineRanges();
        compareDiagnostics();
        checkMergedCompilation();
        System.out.println("JavaFixValidatorTest passed");
    }

    private static void rejectInvalidSelections() {
        var validator = new JavaFixValidator((snapshot, control) -> {
            throw new AssertionError("Invalid previews must not invoke javac");
        });
        var snapshot = capture("class Counter {\n    int value;\n}\n",
                new SourceFile("Helper.java", "class Helper {}", SourceFile.Role.CONTEXT));
        assert validator.preview(snapshot, "outdated", List.of(), control()).status() == Status.STALE;
        assert validator.preview(snapshot, snapshot.version(), List.of(), control()).status() == Status.INVALID;
        for (Replacement invalid : List.of(edit("Helper.java", 1, 1, "class Helper { int n; }"),
                edit("Missing.java", 1, 1, ""), edit("Counter.java", 1, 5, ""))) {
            assert validator.preview(snapshot, snapshot.version(), List.of(invalid), control()).status() == Status.INVALID;
        }
        var range = edit("Counter.java", 1, 2, "class Counter {\n    int amount;");
        var overlap = validator.preview(snapshot, snapshot.version(),
                List.of(edit("Counter.java", 2, 3, ""), range), control());
        assert overlap.status() == Status.CONFLICT && overlap.changes().isEmpty() : overlap;
    }

    private static void mergeOriginalLineRanges() {
        String source = "class Counter {\r\n    int n;\r\n\r\n    int drop;\r\n}\r\n";
        var snapshot = capture(source, new SourceFile("Other.java", "class Other { int n; }", null));
        var preview = preview(snapshot, edit("Counter.java", 6, 6, ""), edit("Counter.java", 4, 4, ""),
                edit("Other.java", 1, 1, "class Other { long n; }"), edit("Counter.java", 3, 3, ""),
                edit("Counter.java", 2, 2, "    long n;\r\n    byte b;"));
        assert preview.status() == Status.VERIFIED : preview;
        assert preview.sourceVersion().equals(snapshot.version()) && preview.changes().size() == 2 : preview;
        var first = preview.changes().getFirst();
        assert first.before().equals(source) && first.after().equals("class Counter {\r\n    long n;\r\n    byte b;\r\n}") : preview;
        assert preview.changes().getLast().after().equals("class Other { long n; }") : preview;
        assert snapshot.requireFile("Counter.java").content().equals(source);

        var adjacent = preview(capture("class Counter {\r    int a;\n    int b;\r\n}"),
                edit("Counter.java", 3, 3, "    long b;"), edit("Counter.java", 2, 2, "    byte a;"));
        assert adjacent.status() == Status.VERIFIED : adjacent;
        assert adjacent.changes().getFirst().after().equals("class Counter {\r    byte a;\n    long b;\r\n}") : adjacent;
        var mixed = preview(capture("class Counter {\r    int drop;\n\n}"), edit("Counter.java", 2, 2, ""));
        assert mixed.changes().getFirst().after().equals("class Counter {\r\n\n}") : mixed;
    }

    private static void compareDiagnostics() {
        var snapshot = capture("class Counter {\n    int n;\n    int existing = \"bad\";\n}\n");
        var shifted = preview(snapshot, edit("Counter.java", 2, 2, "    long n;\n    boolean ready;"));
        assert shifted.status() == Status.VERIFIED && shifted.diagnostics().isEmpty() : shifted;

        var traded = preview(snapshot, edit("Counter.java", 2, 2, "    int n = \"new\";"),
                edit("Counter.java", 3, 3, "    int existing = 2;"));
        assert traded.status() == Status.REFERENCE_ONLY : traded;
        assert traded.diagnostics().size() == 1 && traded.diagnostics().getFirst().location().startLine() == 2 : traded;

        var repaired = preview(capture("class Counter { int n = ; }"),
                edit("Counter.java", 1, 1, "class Counter { int n = 0; }"));
        assert repaired.status() == Status.VERIFIED : repaired;
        var malformed = preview(capture("class Counter {\n    int n;\n}\n"),
                edit("Counter.java", 2, 2, "    int n = ;"));
        assert malformed.status() == Status.REFERENCE_ONLY && !malformed.diagnostics().isEmpty() : malformed;
        var incomplete = preview(capture("class Counter {\n    int n = ;\n    int other;\n}\n"),
                edit("Counter.java", 3, 3, "    long other;"));
        assert incomplete.status() == Status.REFERENCE_ONLY : incomplete;
    }

    private static void checkMergedCompilation() {
        var snapshot = capture("class Counter {\n    void count() {\n        int a = 1;\n        int b = 2;\n    }\n}");
        var first = edit("Counter.java", 3, 3, "        int value = 1;");
        var second = edit("Counter.java", 4, 4, "        int value = 2;");
        assert preview(snapshot, first).status() == Status.VERIFIED;
        assert preview(snapshot, second).status() == Status.VERIFIED;
        var merged = preview(snapshot, first, second);
        assert merged.status() == Status.REFERENCE_ONLY && merged.diagnostics().getFirst().location().startLine() == 4
                : merged;

        var caller = capture("class Counter {\n    static int count() { return 1; }\n}",
                new SourceFile("Caller.java", "class Caller { int n = Counter.count(); }", SourceFile.Role.CONTEXT));
        var crossFile = preview(caller, edit("Counter.java", 2, 2, "    static int count(int n) { return n; }"));
        assert crossFile.status() == Status.REFERENCE_ONLY : crossFile;
        assert crossFile.diagnostics().getFirst().location().path().equals("Caller.java") : crossFile;
    }

    private static Preview preview(SourceSnapshot snapshot, Replacement... replacements) {
        return VALIDATOR.preview(snapshot, snapshot.version(), List.of(replacements), control());
    }

    private static SourceSnapshot capture(String source, SourceFile... otherFiles) {
        var files = new java.util.ArrayList<>(List.of(otherFiles));
        files.addFirst(new SourceFile("Counter.java", source, null));
        return SourceSnapshot.capture(files);
    }

    private static Replacement edit(String path, int start, int end, String content) {
        return new Replacement(new SourceLocation(path, start, end), content);
    }

    private static TaskControl control() {
        return TaskControl.forDuration(Duration.ofSeconds(15));
    }
}
