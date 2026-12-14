package review.analysis;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CancellationException;

import review.api.SourceFile;
import review.api.SourceLocation;
import review.api.SourceSnapshot;
import review.api.SourceTools;
import review.api.StaticAnalyzer.DiagnosticLevel;
import review.api.StaticAnalyzer.DiagnosticOrigin;
import review.api.StaticAnalyzer.Resolution;
import review.api.StaticAnalyzer.SourceKind;
import review.api.TaskControl;

public final class JavaAnalysisTest {
    private static final JavaAnalyzer ANALYZER = new JavaAnalyzer();
    private static final SubmissionTools TOOLS = new SubmissionTools();

    public static void main(String[] args) {
        fragmentDiagnostics();
        submittedEvidence();
        taskControl();
        System.out.println("JavaAnalysisTest passed");
    }

    private static void fragmentDiagnostics() {
        String snippet = "int total = 0;\r\nfor (int i = 0; i < 2; i++) {\r\n    total += i;\r\n}\r\n";
        String method = "int count() {\n    return missing();\n}\n";
        var snapshot = capture(new SourceFile("Snippet.java", snippet, null), new SourceFile("Method.java", method, null));
        var analysis = ANALYZER.analyze(snapshot, control());
        var fragment = analysis.files().get("Snippet.java");
        assert analysis.compilationCompleted() : analysis;
        assert fragment.kind() == SourceKind.SNIPPET : fragment;
        assert fragment.methods().isEmpty() && fragment.types().isEmpty() && fragment.fields().isEmpty() : fragment;
        assert fragment.loops().equals(List.of(new SourceLocation("Snippet.java", 2, 4))) : fragment;
        assert fragment.diagnostics().isEmpty() : fragment;
        var methodInfo = analysis.files().get("Method.java");
        assert methodInfo.kind() == SourceKind.METHOD : methodInfo;
        assert methodInfo.methods().getFirst().location().equals(new SourceLocation("Method.java", 1, 3)) : methodInfo;
        assert methodInfo.diagnostics().getFirst().origin() == DiagnosticOrigin.MISSING_CONTEXT : methodInfo;
        assert methodInfo.diagnostics().getFirst().location().equals(new SourceLocation("Method.java", 2, 2)) : methodInfo;
        assert !methodInfo.diagnostics().getFirst().message().contains("$ReviewFragment") : methodInfo;

        var broken = ANALYZER.analyze(capture(new SourceFile("Bad.java", "int n = 0;\nif (n == 0) {", null),
                new SourceFile("Call.java", "System.out.println(42)", null),
                new SourceFile("Return.java", "return 1;", null)), control());
        assert !broken.compilationCompleted() : broken;
        assert broken.files().get("Bad.java").diagnostics().stream().anyMatch(item ->
                item.origin() == DiagnosticOrigin.USER_SOURCE && item.level() == DiagnosticLevel.ERROR
                        && item.location().equals(new SourceLocation("Bad.java", 2, 2))) : broken;
        assert broken.files().get("Call.java").kind() == SourceKind.SNIPPET : broken;
        assert broken.files().get("Call.java").diagnostics().stream().anyMatch(item ->
                item.code().equals("compiler.err.expected") && item.location().startLine() == 1) : broken;
        var returnAnalysis = ANALYZER.analyze(capture(new SourceFile("Return.java", "return 1;", null)), control());
        assert returnAnalysis.files().get("Return.java").diagnostics().getFirst().origin()
                == DiagnosticOrigin.MISSING_CONTEXT : returnAnalysis;
    }

    private static void submittedEvidence() {
        String main = "package demo;\r\nclass Runner {\r\n    void run() {\r\n        Helper.run(1);\r\n"
                + "        Helper.run(\"text\");\r\n        absent();\r\n    }\r\n}\r\n";
        String helper = "package demo;\nclass Helper {\n    static void run(int n) {}\n"
                + "    static void run(String s) {}\n}\n";
        var snapshot = capture(new SourceFile("draft files/Runner.java", main, null),
                new SourceFile("demo/Helper.java", helper, SourceFile.Role.CONTEXT));
        var analysis = ANALYZER.analyze(snapshot, control());
        var caller = analysis.files().get("draft files/Runner.java");
        assert caller.kind() == SourceKind.FILE : caller;
        assert caller.types().getFirst().location().equals(new SourceLocation("draft files/Runner.java", 2, 8)) : caller;
        assert caller.calls().getFirst().resolution() == Resolution.CONFIRMED : caller;
        assert caller.calls().getFirst().location().startLine() == 4 : caller;
        assert caller.calls().getFirst().declaration().equals(new SourceLocation("demo/Helper.java", 3, 3)) : caller;

        var tree = TOOLS.execute(snapshot, analysis, call(SourceTools.Name.GET_FILE_TREE, null, null), control());
        assert tree.content().contains("TARGET draft files/Runner.java") && tree.content().contains("CONTEXT demo/Helper.java");
        var method = TOOLS.execute(snapshot, analysis,
                call(SourceTools.Name.GET_METHOD_SOURCE, "demo/Helper.java", "run( int )"), control());
        assert method.content().equals("    static void run(int n) {}") : method;
        var references = TOOLS.execute(snapshot, analysis,
                call(SourceTools.Name.FIND_REFERENCES, null, "run(int)"), control());
        assert references.content().contains("Runner.java:4-4 TARGET run CONFIRMED") : references;
        assert !references.content().contains("Runner.java:5") : references;
        var unresolved = TOOLS.execute(snapshot, analysis,
                call(SourceTools.Name.FIND_REFERENCES, null, "absent"), control());
        assert unresolved.content().contains("Runner.java:6-6 TARGET absent UNRESOLVED") : unresolved;
        var diagnostics = TOOLS.execute(snapshot, analysis,
                call(SourceTools.Name.GET_DIAGNOSTICS, "draft files/Runner.java", null), control());
        assert diagnostics.content().contains("Runner.java:6-6 ERROR MISSING_CONTEXT") : diagnostics;
        assert !diagnostics.summary().contains("absent") : diagnostics;

        var finalLine = new SourceTools.Call(SourceTools.Name.READ_SOURCE, "draft files/Runner.java", 9, 9, null);
        assert TOOLS.execute(snapshot, analysis, finalLine, control()).content().isEmpty();
        var beyond = new SourceTools.Call(SourceTools.Name.READ_SOURCE, "draft files/Runner.java", 10, 10, null);
        assert TOOLS.execute(snapshot, analysis, beyond, control()).status() == SourceTools.Status.INVALID_ARGUMENT;
        var outside = call(SourceTools.Name.READ_SOURCE, "other/Helper.java", null);
        assert TOOLS.execute(snapshot, analysis, outside, control()).status() == SourceTools.Status.NOT_FOUND;
        try {
            call(SourceTools.Name.READ_SOURCE, "../Helper.java", null);
            throw new AssertionError("Expected traversal path to be rejected");
        } catch (IllegalArgumentException expected) {
            // Validation rejects traversal before executing the tool.
        }
    }

    private static void taskControl() {
        var snapshot = capture(new SourceFile("Task.java", "class Task {}", null));
        var cancelled = new TaskControl(Instant.now().plusSeconds(10), () -> true);
        try {
            ANALYZER.analyze(snapshot, cancelled);
            throw new AssertionError("Expected analysis cancellation");
        } catch (CancellationException expected) {
            // Cancellation propagates to the task runner.
        }
        try {
            TOOLS.execute(snapshot, null, call(SourceTools.Name.GET_FILE_TREE, null, null),
                    new TaskControl(Instant.EPOCH, () -> false));
            throw new AssertionError("Expected tool deadline to propagate");
        } catch (TaskControl.DeadlineExceeded expected) {
            // The tool stops when the deadline expires.
        }
    }

    private static SourceSnapshot capture(SourceFile... files) {
        return SourceSnapshot.capture(List.of(files));
    }

    private static SourceTools.Call call(SourceTools.Name name, String path, String symbol) {
        return new SourceTools.Call(name, path, null, null, symbol);
    }

    private static TaskControl control() {
        return TaskControl.forDuration(Duration.ofSeconds(15));
    }
}
