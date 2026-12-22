package review.analysis;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TaskEvent;
import com.sun.source.util.TaskListener;
import com.sun.source.util.Trees;

import java.io.IOException;
import java.io.StringWriter;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;

import review.api.SourceFile;
import review.api.SourceLocation;
import review.api.SourceSnapshot;
import review.api.StaticAnalyzer;
import review.api.TaskControl;

public final class JavaAnalyzer implements StaticAnalyzer {
    private static final int DIAGNOSTIC_LIMIT = 1_000;
    // 按 Java 21 分析提交的源码，禁用注解处理和隐式编译。
    private static final List<String> OPTIONS = List.of("--release", "21", "-proc:none", "-implicit:none",
            "-Xmaxerrs", Integer.toString(DIAGNOSTIC_LIMIT), "-Xmaxwarns", Integer.toString(DIAGNOSTIC_LIMIT));
    private static final Set<String> SNIPPET_CONTEXT_ERRORS = Set.of(
            "compiler.err.break.outside.switch.loop", "compiler.err.cont.outside.loop",
            "compiler.err.undef.label", "compiler.err.ret.outside.meth",
            "compiler.err.call.must.be.first.stmt.in.ctor", "compiler.err.unreported.exception.need.to.catch.or.throw");

    /** 在内存中用 javac 分析整份源码快照，汇总各文件的结构、诊断和分析局限。 */
    @Override
    public Analysis analyze(SourceSnapshot snapshot, TaskControl control) {
        control.check();
        var files = new LinkedHashMap<String, FileAnalysis>();
        var limitations = new LinkedHashSet<String>();
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            return new Analysis(files, List.of("Java source analysis requires a JDK with javac."), false);
        }
        boolean completed = false;
        try (StandardJavaFileManager manager = compiler.getStandardFileManager(null, Locale.ROOT,
                StandardCharsets.UTF_8)) {
            manager.setLocationFromPaths(StandardLocation.CLASS_PATH, List.of());
            manager.setLocationFromPaths(StandardLocation.SOURCE_PATH, List.of());
            manager.setLocationFromPaths(StandardLocation.MODULE_PATH, List.of());
            var rawSources = new ArrayList<Input>();
            for (SourceFile file : snapshot.files()) {
                control.check();
                rawSources.add(new Input(file, SourceKind.FILE, ""));
            }
            Map<URI, Input> classified = classify(compiler, manager, rawSources, snapshot.version(), control);
            completed = analyzeSources(compiler, manager, classified, control, files, limitations);
        } catch (IOException | RuntimeException | StackOverflowError failure) {
            control.check();
            limitations.add("javac could not finish analyzing the submission.");
            completed = false;
        }
        control.check();
        return new Analysis(files, List.copyOf(limitations), completed);
    }

    /** 区分完整文件、独立方法和语句片段，为不完整的输入补上分析所需的类或方法。 */
    private static Map<URI, Input> classify(JavaCompiler compiler, StandardJavaFileManager manager,
                                            List<Input> rawSources, String version, TaskControl control) throws IOException {
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        JavacTask rawTask = task(compiler, manager, diagnostics, rawSources, control);
        var units = new LinkedHashMap<URI, CompilationUnitTree>();
        for (CompilationUnitTree unit : rawTask.parse()) {
            units.put(unit.getSourceFile().toUri(), unit);
        }
        var invalidFiles = new LinkedHashSet<URI>();
        diagnostics.getDiagnostics().stream()
                .filter(diagnostic -> diagnostic.getKind() == javax.tools.Diagnostic.Kind.ERROR)
                .filter(diagnostic -> diagnostic.getSource() != null)
                .forEach(diagnostic -> invalidFiles.add(diagnostic.getSource().toUri()));
        SourcePositions positions = Trees.instance(rawTask).getSourcePositions();

        var classified = new LinkedHashMap<URI, Input>();
        String wrapperBase = "$ReviewFragment$" + version.substring(0, 16) + "$";
        while (snapshotContains(rawSources, wrapperBase)) {
            control.check();
            wrapperBase += "$";
        }
        for (Input source : rawSources) {
            control.check();
            URI uri = source.toUri();
            CompilationUnitTree unit = units.get(uri);
            if (unit != null && (!invalidFiles.contains(uri) || isFile(unit, positions))) {
                classified.put(uri, source);
                continue;
            }
            String wrapper = wrapperBase + classified.size();
            var method = new Input(source.file, SourceKind.METHOD, wrapper);
            JavacTask methodTask = task(compiler, manager, new DiagnosticCollector<>(), List.of(method), control);
            boolean hasMethod = false;
            for (CompilationUnitTree wrapped : methodTask.parse()) {
                hasMethod = wrapped.getTypeDecls().stream().filter(ClassTree.class::isInstance)
                        .map(ClassTree.class::cast).filter(type -> type.getSimpleName().contentEquals(wrapper))
                        .flatMap(type -> type.getMembers().stream()).filter(MethodTree.class::isInstance)
                        .map(MethodTree.class::cast).anyMatch(member -> member.getReturnType() != null
                                && !member.getName().toString().startsWith("<"));
            }
            classified.put(uri, hasMethod ? method : new Input(source.file, SourceKind.SNIPPET, wrapper));
        }
        return classified;
    }

    private static boolean snapshotContains(List<Input> sources, String value) {
        return sources.stream().anyMatch(source -> source.file.content().contains(value));
    }

    private static boolean isFile(CompilationUnitTree unit, SourcePositions positions) {
        if (unit.getPackage() != null || unit.getModule() != null || !unit.getImports().isEmpty()) {
            return true;
        }
        // JDK 21 may synthesize an unnamed preview class for a top-level method or field.
        return unit.getTypeDecls().stream().filter(ClassTree.class::isInstance)
                .anyMatch(type -> positions.getEndPosition(unit, type) >= 0);
    }

    /** 统一解析各文件并检查类型，类型检查中断时仍保留可用的语法信息。 */
    private static boolean analyzeSources(JavaCompiler compiler, StandardJavaFileManager manager,
                                          Map<URI, Input> input, TaskControl control,
                                          Map<String, FileAnalysis> files, Set<String> limitations) throws IOException {
        var collector = new DiagnosticCollector<JavaFileObject>();
        JavacTask task = task(compiler, manager, collector, input.values(), control);
        var units = new LinkedHashMap<URI, CompilationUnitTree>();
        for (CompilationUnitTree unit : task.parse()) {
            units.put(unit.getSourceFile().toUri(), unit);
        }
        int parseDiagnosticCount = collector.getDiagnostics().size();
        boolean completed = true;
        try {
            task.analyze();
        } catch (IOException | RuntimeException | StackOverflowError failure) {
            control.check();
            limitations.add("Type checking did not finish. Available syntax information is retained.");
            completed = false;
        }
        List<javax.tools.Diagnostic<? extends JavaFileObject>> diagnostics = collector.getDiagnostics();
        var bySource = new LinkedHashMap<URI, List<Diagnostic>>();
        for (int index = 0; index < diagnostics.size(); index++) {
            var diagnostic = diagnostics.get(index);
            var uri = diagnostic.getSource() == null ? null : diagnostic.getSource().toUri();
            Input source = input.get(uri);
            if (source == null) {
                if (diagnostic.getKind() == javax.tools.Diagnostic.Kind.ERROR) {
                    completed = false;
                    limitations.add("javac reported an error without a submitted source location.");
                }
                continue;
            }
            Diagnostic mapped = mapDiagnostic(source, diagnostic, index < parseDiagnosticCount, limitations);
            if (mapped != null) {
                bySource.computeIfAbsent(uri, ignored -> new ArrayList<>()).add(mapped);
            }
            if (diagnostic.getKind() == javax.tools.Diagnostic.Kind.ERROR
                    && (mapped == null || mapped.location() == null || index < parseDiagnosticCount)) {
                completed = false;
                if (index < parseDiagnosticCount) {
                    limitations.add("Syntax errors can limit type checking in the submitted source.");
                }
            }
        }
        if (diagnostics.stream().filter(item -> item.getKind() == javax.tools.Diagnostic.Kind.ERROR).count()
                >= DIAGNOSTIC_LIMIT) {
            completed = false;
            limitations.add("The javac error limit was reached.");
        }
        Trees trees = Trees.instance(task);
        for (var entry : input.entrySet()) {
            control.check();
            Input source = entry.getValue();
            List<Diagnostic> fileDiagnostics = bySource.getOrDefault(entry.getKey(), List.of());
            CompilationUnitTree unit = units.get(entry.getKey());
            var features = new JavaFeatures(trees, input, source, control);
            if (unit != null) {
                features.scan(unit, null);
            }
            FileAnalysis analysis = features.result(fileDiagnostics);
            files.put(source.file.path(), analysis);
            if (source.kind != SourceKind.FILE) {
                limitations.add("Fragments are checked inside synthetic declarations and may require surrounding code.");
            }
            if (analysis.calls().stream().anyMatch(call -> call.resolution() == Resolution.UNRESOLVED)) {
                limitations.add("Only calls with a resolvable declaration in this submission are confirmed.");
            }
        }
        return completed;
    }

    /** 将编译器诊断映射到原始源码，标记可能由缺少依赖或上下文引起的问题。 */
    private static Diagnostic mapDiagnostic(Input source,
            javax.tools.Diagnostic<? extends JavaFileObject> diagnostic, boolean parsing, Set<String> limitations) {
        long position = diagnostic.getPosition();
        String code = diagnostic.getCode();
        String message = diagnostic.getMessage(Locale.ROOT);
        if (source.kind != SourceKind.FILE) {
            if (parsing && position > source.userEnd() && diagnostic.getKind() == javax.tools.Diagnostic.Kind.ERROR) {
                // Incomplete user syntax can make javac report an error at a synthetic closing brace.
                position = source.userEnd();
                if (code.equals("compiler.err.expected4")) {
                    message = "Unexpected closing brace in the fragment.";
                }
            } else if (position < source.offset || (!parsing && position >= source.userEnd())) {
                if (diagnostic.getKind() == javax.tools.Diagnostic.Kind.ERROR) {
                    limitations.add("A fragment could not be checked fully in its synthetic context.");
                }
                return null;
            }
        }
        DiagnosticOrigin origin = DiagnosticOrigin.USER_SOURCE;
        if (!parsing && (code.startsWith("compiler.err.cant.resolve") || code.equals("compiler.err.doesnt.exist")
                || code.equals("compiler.err.cant.access") || code.equals("compiler.err.module.not.found")
                || (source.kind == SourceKind.SNIPPET && (SNIPPET_CONTEXT_ERRORS.contains(code)
                || (code.equals("compiler.err.prob.found.req") && message.contains("unexpected return value")))))) {
            origin = DiagnosticOrigin.MISSING_CONTEXT;
            limitations.add("Some diagnostics require missing dependencies or surrounding source to confirm.");
        }
        DiagnosticLevel level = switch (diagnostic.getKind()) {
            case ERROR -> DiagnosticLevel.ERROR;
            case WARNING, MANDATORY_WARNING -> DiagnosticLevel.WARNING;
            case NOTE -> DiagnosticLevel.NOTE;
            default -> DiagnosticLevel.OTHER;
        };
        SourceLocation location = source.location(position, position, true);
        if (source.kind != SourceKind.FILE) {
            message = message.replace(source.wrapper, "the fragment wrapper").replace("$review$snippet", "the fragment");
        }
        return new Diagnostic(code, level, origin, message, location);
    }

    private static JavacTask task(JavaCompiler compiler, StandardJavaFileManager manager,
                                  DiagnosticCollector<JavaFileObject> diagnostics,
                                  Iterable<Input> input, TaskControl control) {
        var task = (JavacTask) compiler.getTask(new StringWriter(), manager, diagnostics, OPTIONS, null, input);
        task.addTaskListener(new TaskListener() {
            @Override
            public void started(TaskEvent event) {
                control.check();
            }

            @Override
            public void finished(TaskEvent event) {
                control.check();
            }
        });
        return task;
    }

    static final class Input extends SimpleJavaFileObject {
        final SourceFile file;
        final SourceKind kind;
        final String wrapper;
        // 用户源码在补全后的文本中的起始偏移量。
        final int offset;
        private final String text;
        private final SourceLines lines;

        Input(SourceFile file, SourceKind kind, String wrapper) {
            super(uri(file.path()), Kind.SOURCE);
            this.file = file;
            this.kind = kind;
            this.wrapper = wrapper;
            String prefix = switch (kind) {
                case FILE -> "";
                case METHOD -> "class " + wrapper + " {\n";
                case SNIPPET -> "class " + wrapper + " {\nvoid $review$snippet() {\n";
            };
            String suffix = switch (kind) {
                case FILE -> "";
                case METHOD -> "\n}\n";
                case SNIPPET -> "\n}\n}\n";
            };
            this.offset = prefix.length();
            this.text = prefix + file.content() + suffix;
            this.lines = new SourceLines(file);
        }

        int userEnd() {
            return offset + file.content().length();
        }

        SourceLocation location(long start, long end, boolean allowEnd) {
            if (start < offset || start > userEnd() || (!allowEnd && start == userEnd())) {
                return null;
            }
            return lines.location((int) start - offset, (int) Math.max(start, Math.min(userEnd(), end)) - offset);
        }

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return text;
        }

        private static URI uri(String path) {
            try {
                return new URI("memory", null, "/" + path, null);
            } catch (URISyntaxException exception) {
                throw new IllegalArgumentException("Invalid submitted Java source path", exception);
            }
        }
    }
}
