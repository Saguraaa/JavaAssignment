package review.analysis;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.DoWhileLoopTree;
import com.sun.source.tree.EnhancedForLoopTree;
import com.sun.source.tree.ForLoopTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParameterizedTypeTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.tree.WhileLoopTree;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import javax.lang.model.element.ExecutableElement;

import review.api.SourceLocation;
import review.api.StaticAnalyzer.CallSite;
import review.api.StaticAnalyzer.Declaration;
import review.api.StaticAnalyzer.Diagnostic;
import review.api.StaticAnalyzer.FileAnalysis;
import review.api.StaticAnalyzer.Resolution;
import review.api.TaskControl;

final class JavaFeatures extends TreePathScanner<Void, Void> {
    private final Trees trees;
    private final SourcePositions positions;
    // 按文件定位本次提交中的源码，供跨文件查找声明时使用。
    private final Map<URI, JavaAnalyzer.Input> sources;
    private final JavaAnalyzer.Input source;
    private final TaskControl control;
    // 遍历当前文件的语法树时收集声明、循环和调用位置。
    private final List<Declaration> types = new ArrayList<>();
    private final List<Declaration> fields = new ArrayList<>();
    private final List<Declaration> methods = new ArrayList<>();
    private final List<SourceLocation> loops = new ArrayList<>();
    private final List<CallSite> calls = new ArrayList<>();

    JavaFeatures(Trees trees, Map<URI, JavaAnalyzer.Input> sources, JavaAnalyzer.Input source, TaskControl control) {
        this.trees = trees;
        this.positions = trees.getSourcePositions();
        this.sources = sources;
        this.source = source;
        this.control = control;
    }

    FileAnalysis result(List<Diagnostic> diagnostics) {
        return new FileAnalysis(source.kind, types, fields, methods, loops, calls, diagnostics);
    }

    @Override
    public Void scan(Tree tree, Void unused) {
        control.check();
        return super.scan(tree, unused);
    }

    @Override
    public Void visitClass(ClassTree tree, Void unused) {
        add(types, tree, tree.getSimpleName().toString(),
                tree.getKind().name().toLowerCase(java.util.Locale.ROOT) + " " + tree.getSimpleName());
        return super.visitClass(tree, unused);
    }

    @Override
    public Void visitVariable(VariableTree tree, Void unused) {
        if (getCurrentPath().getParentPath().getLeaf() instanceof ClassTree) {
            add(fields, tree, tree.getName().toString(), tree.getType() + " " + tree.getName());
        }
        return super.visitVariable(tree, unused);
    }

    @Override
    public Void visitMethod(MethodTree tree, Void unused) {
        String name = methodName(getCurrentPath(), tree);
        String parameters = tree.getParameters().stream().map(parameter -> parameter.getType().toString())
                .collect(Collectors.joining(", "));
        add(methods, tree, name, name + "(" + parameters + ")");
        return super.visitMethod(tree, unused);
    }

    @Override
    public Void visitForLoop(ForLoopTree tree, Void unused) {
        addLoop(tree);
        return super.visitForLoop(tree, unused);
    }

    @Override
    public Void visitEnhancedForLoop(EnhancedForLoopTree tree, Void unused) {
        addLoop(tree);
        return super.visitEnhancedForLoop(tree, unused);
    }

    @Override
    public Void visitWhileLoop(WhileLoopTree tree, Void unused) {
        addLoop(tree);
        return super.visitWhileLoop(tree, unused);
    }

    @Override
    public Void visitDoWhileLoop(DoWhileLoopTree tree, Void unused) {
        addLoop(tree);
        return super.visitDoWhileLoop(tree, unused);
    }

    @Override
    public Void visitMethodInvocation(MethodInvocationTree tree, Void unused) {
        addCall(tree, simpleName(tree.getMethodSelect()));
        return super.visitMethodInvocation(tree, unused);
    }

    @Override
    public Void visitNewClass(NewClassTree tree, Void unused) {
        addCall(tree, simpleName(tree.getIdentifier()));
        return super.visitNewClass(tree, unused);
    }

    @Override
    public Void visitMemberReference(MemberReferenceTree tree, Void unused) {
        String name = tree.getMode() == MemberReferenceTree.ReferenceMode.NEW
                ? simpleName(tree.getQualifierExpression()) : tree.getName().toString();
        addCall(tree, name);
        return super.visitMemberReference(tree, unused);
    }

    private void add(List<Declaration> declarations, Tree tree, String name, String signature) {
        SourceLocation location = location(getCurrentPath(), tree, source);
        if (location != null && !name.isBlank() && !name.startsWith("<")) {
            declarations.add(new Declaration(name, signature, location));
        }
    }

    private void addLoop(Tree tree) {
        SourceLocation location = location(getCurrentPath(), tree, source);
        if (location != null) {
            loops.add(location);
        }
    }

    /** 记录调用位置，只有在本次提交中找到对应声明时才确认调用关系。 */
    private void addCall(Tree tree, String name) {
        TreePath callPath = getCurrentPath();
        SourceLocation location = location(callPath, tree, source);
        if (location == null || name.isBlank() || name.startsWith("<")) {
            return;
        }
        SourceLocation declaration = null;
        if (trees.getElement(callPath) instanceof ExecutableElement method) {
            TreePath path = trees.getPath(method);
            if (path != null && path.getLeaf() instanceof MethodTree target) {
                JavaAnalyzer.Input targetSource = sources.get(path.getCompilationUnit().getSourceFile().toUri());
                if (targetSource != null) {
                    declaration = location(path, target, targetSource);
                    if (declaration != null) {
                        name = methodName(path, target);
                    }
                }
            }
        }
        calls.add(new CallSite(name, location, declaration == null ? Resolution.UNRESOLVED : Resolution.CONFIRMED,
                declaration));
    }

    private SourceLocation location(TreePath path, Tree tree, JavaAnalyzer.Input input) {
        long start = positions.getStartPosition(path.getCompilationUnit(), tree);
        long end = positions.getEndPosition(path.getCompilationUnit(), tree);
        if (start < 0 || end <= start) {
            return null;
        }
        return input.location(start, end - 1, false);
    }

    private static String methodName(TreePath path, MethodTree tree) {
        if (tree.getReturnType() == null && path.getParentPath().getLeaf() instanceof ClassTree owner) {
            return owner.getSimpleName().toString();
        }
        return tree.getName().toString();
    }

    private static String simpleName(Tree tree) {
        return switch (tree) {
            case IdentifierTree identifier -> identifier.getName().toString();
            case MemberSelectTree select -> select.getIdentifier().toString();
            case ParameterizedTypeTree parameterized -> simpleName(parameterized.getType());
            default -> tree.toString();
        };
    }
}
