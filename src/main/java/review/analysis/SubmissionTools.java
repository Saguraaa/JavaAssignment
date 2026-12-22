package review.analysis;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import review.api.SourceFile;
import review.api.SourceLocation;
import review.api.SourceSnapshot;
import review.api.SourceTools;
import review.api.StaticAnalyzer.Analysis;
import review.api.StaticAnalyzer.Declaration;
import review.api.StaticAnalyzer.DiagnosticOrigin;
import review.api.StaticAnalyzer.FileAnalysis;
import review.api.TaskControl;

public final class SubmissionTools implements SourceTools {
    /** 根据工具名称分派查询，只读取本次提交的源码快照和静态分析结果。 */
    @Override
    public Result execute(SourceSnapshot snapshot, Analysis analysis, Call call, TaskControl control) {
        control.check();
        SourceFile file = null;
        if (call.path() != null) {
            try {
                file = snapshot.requireFile(call.path());
            } catch (IllegalArgumentException exception) {
                return unavailable(Status.NOT_FOUND, "The file is not in this submission.");
            }
        }
        Result result = switch (call.name()) {
            case GET_FILE_TREE -> fileTree(snapshot);
            case READ_SOURCE -> readSource(file, call);
            case GET_METHOD_SOURCE -> methodSource(file, analysis, call.symbol());
            case FIND_REFERENCES -> references(snapshot, analysis, call, control);
            case GET_DIAGNOSTICS -> diagnostics(file, analysis);
        };
        control.check();
        return result;
    }

    private static Result fileTree(SourceSnapshot snapshot) {
        List<SourceFile> files = snapshot.files();
        String tree = files.stream().map(file -> file.role() + " " + file.path())
                .collect(Collectors.joining("\n"));
        return ok(tree, "Listed " + files.size() + " submitted files.");
    }

    private static Result readSource(SourceFile file, Call call) {
        if (call.startLine() == null) {
            return ok(file.content(), "Read one submitted file.");
        }
        var lines = new SourceLines(file);
        if (call.endLine() > lines.count()) {
            return unavailable(Status.INVALID_ARGUMENT, "The line range exceeds the submitted file.");
        }
        return ok(lines.slice(call.startLine(), call.endLine()),
                "Read " + (call.endLine() - call.startLine() + 1) + " submitted source lines.");
    }

    /** 按方法名或签名提取源码，遇到多个匹配项时列出各自的位置和签名。 */
    private static Result methodSource(SourceFile file, Analysis analysis, String symbol) {
        FileAnalysis analyzed = fileAnalysis(file, analysis);
        if (analyzed == null) {
            return unavailable(Status.UNAVAILABLE, "Method analysis is unavailable for this file.");
        }
        var lines = new SourceLines(file);
        List<Declaration> declarations = analyzed.methods().stream()
                .filter(method -> matches(method, symbol))
                .filter(method -> method.location().path().equals(file.path())
                        && method.location().endLine() <= lines.count())
                .toList();
        if (declarations.isEmpty()) {
            return unavailable(Status.NOT_FOUND, "No matching method declaration was found.");
        }
        if (declarations.size() == 1) {
            SourceLocation location = declarations.getFirst().location();
            return ok(lines.slice(location.startLine(), location.endLine()), "Read one method declaration.");
        }
        String content = declarations.stream().map(method -> describe(method.location()) + " " + method.signature()
                + "\n" + lines.slice(method.location().startLine(), method.location().endLine()))
                .collect(Collectors.joining("\n\n"));
        return ok(content, "Read " + declarations.size() + " matching method declarations.");
    }

    /** 查找匹配的调用位置，区分已确认的引用和无法确定声明的调用。 */
    private static Result references(SourceSnapshot snapshot, Analysis analysis, Call query, TaskControl control) {
        if (analysis == null || analysis.files().isEmpty()) {
            return unavailable(Status.UNAVAILABLE, "Reference analysis is unavailable.");
        }
        String symbol = compact(query.symbol());
        int parameters = symbol.indexOf('(');
        String name = parameters < 0 ? symbol : symbol.substring(0, parameters);
        var results = new ArrayList<String>();
        boolean available = false;
        for (SourceFile file : snapshot.files()) {
            control.check();
            if (query.path() != null && !query.path().equals(file.path())) {
                continue;
            }
            FileAnalysis analyzed = fileAnalysis(file, analysis);
            if (analyzed == null) {
                continue;
            }
            available = true;
            for (var call : analyzed.calls()) {
                if (!call.symbol().equals(name) || !inSubmission(snapshot, call.location())
                        || !call.location().path().equals(file.path())) {
                    continue;
                }
                String match = describe(call.location()) + " " + file.role() + " " + call.symbol();
                if (!inSubmission(snapshot, call.declaration())) {
                    results.add(match + " UNRESOLVED");
                } else if (parameters < 0) {
                    results.add(match + " CONFIRMED → " + describe(call.declaration()));
                } else {
                    FileAnalysis owner = analysis.files().get(call.declaration().path());
                    List<Declaration> candidates = owner == null ? List.of() : owner.methods().stream()
                            .filter(method -> method.name().equals(name) && method.location().equals(call.declaration()))
                            .toList();
                    if (candidates.size() == 1 && matches(candidates.getFirst(), symbol)) {
                        results.add(match + " CONFIRMED → " + describe(call.declaration()));
                    } else if (candidates.isEmpty() || (candidates.size() > 1
                            && candidates.stream().anyMatch(method -> matches(method, symbol)))) {
                        results.add(match + " UNRESOLVED");
                    }
                }
            }
        }
        if (!available) {
            return unavailable(Status.UNAVAILABLE, "Reference analysis is unavailable for this file.");
        }
        if (results.isEmpty()) {
            return ok("No matching calls were located in the available submission analysis.", "Located no matching calls.");
        }
        return ok(String.join("\n", results), "Located " + results.size() + " matching calls.");
    }

    private static Result diagnostics(SourceFile file, Analysis analysis) {
        FileAnalysis analyzed = fileAnalysis(file, analysis);
        if (analyzed == null) {
            return unavailable(Status.UNAVAILABLE, "Compiler diagnostics are unavailable for this file.");
        }
        List<String> messages = analyzed.diagnostics().stream()
                .filter(diagnostic -> diagnostic.origin() != DiagnosticOrigin.WRAPPER)
                .filter(diagnostic -> diagnostic.location() == null
                        || (diagnostic.location().path().equals(file.path())
                        && diagnostic.location().endLine() <= file.lineCount()))
                .map(diagnostic -> (diagnostic.location() == null ? file.path() : describe(diagnostic.location()))
                        + " " + diagnostic.level() + " " + diagnostic.origin() + " " + diagnostic.code()
                        + "\n" + diagnostic.message()).toList();
        if (messages.isEmpty()) {
            return ok("No javac diagnostics were recorded for this file.", "Read no compiler diagnostics.");
        }
        return ok(String.join("\n\n", messages), "Read " + messages.size() + " compiler diagnostics.");
    }

    private static boolean matches(Declaration method, String symbol) {
        String query = compact(symbol);
        return method.name().equals(query) || compact(method.signature()).equals(query);
    }

    private static String compact(String symbol) {
        return symbol.replaceAll("\\s+", "");
    }

    private static boolean inSubmission(SourceSnapshot snapshot, SourceLocation location) {
        if (location == null) {
            return false;
        }
        try {
            snapshot.validate(location, false);
            return true;
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    private static FileAnalysis fileAnalysis(SourceFile file, Analysis analysis) {
        return analysis == null ? null : analysis.files().get(file.path());
    }

    private static String describe(SourceLocation location) {
        return location.path() + ":" + location.startLine() + "-" + location.endLine();
    }

    private static Result ok(String content, String summary) {
        return new Result(Status.OK, content, summary);
    }

    private static Result unavailable(Status status, String message) {
        return new Result(status, message, message);
    }
}
