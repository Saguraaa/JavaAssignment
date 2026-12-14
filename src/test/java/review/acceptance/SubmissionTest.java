package review.acceptance;

import com.google.gson.Gson;
import review.api.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static review.api.ReviewReport.*;
import static review.api.SourceFile.Role.*;

/** 从外部调用者视角检查一次跨文件审查，避免依赖具体模型输出。 */
public final class SubmissionTest {
    public static void main(String[] args) {
        Gson json = JsonCodec.gson();
        SourceFile target = new SourceFile("app\\Cart.java", "int n = 0;\r\nint total = 9 / n;", TARGET);
        SourceFile reference = new SourceFile("lib/Cart.java", "// 旧版本\nint total = 9;", CONTEXT);
        var input = new ArrayList<>(List.of(target, reference));
        var request = new ReviewRequest(input);
        input.clear();
        var snapshot = request.snapshot();
        try {
            json.fromJson(json.toJson(request).replace("CONTEXT", "CONTXT"), ReviewRequest.class);
            throw new AssertionError("Misspelled reference role silently promoted to TARGET");
        } catch (com.google.gson.JsonParseException expected) {
            // Invalid input cannot silently change the review scope.
        }
        assert json.fromJson(json.toJson(request), ReviewRequest.class).equals(request);
        assert json.fromJson(json.toJson(snapshot), SourceSnapshot.class).equals(snapshot);
        var event = ExecutionEvent.of(UUID.randomUUID(), "worker", "batch-1", ExecutionEvent.Stage.EXPERT,
                ExecutionEvent.State.STARTED, "开始跨文件审查").withSequence(11);
        assert json.fromJson(json.toJson(event), ExecutionEvent.class).equals(event);
        var call = new SourceTools.Call(SourceTools.Name.READ_SOURCE, "app/Cart.java", 1, 2, null);
        assert json.fromJson(json.toJson(call), SourceTools.Call.class).equals(call);
        assert snapshot.files().size() == 2;
        assert snapshot.version().equals(SourceSnapshot.capture(List.of(reference, target)).version());
        var modified = new SourceFile(target.path(), target.content().replace("= 0", "= 3"), TARGET);
        assert !snapshot.version().equals(SourceSnapshot.capture(List.of(modified, reference)).version());

        var primary = new SourceLocation("app/Cart.java", 2, 2);
        var related = new SourceLocation("lib/Cart.java", 2, 2);
        var finding = new Finding("div", Agent.BUG, Severity.CRITICAL, "除数为零", "n 初始化后没有重新赋值",
                primary, List.of(new RelatedLocation(related, "旧实现直接赋值")), "对零值单独处理", null, Impact.GENERAL);
        var check = new Check("1", Agent.BUG, List.of(target.path()), CheckStatus.SUCCEEDED, null);
        var report = GatePolicy.defaults().report(UUID.randomUUID(), request, List.of(check), List.of(finding),
                List.of(), List.of(), List.of(), false);
        assert report.gate().decision() == Decision.BLOCK && report.gate().reasons().size() == 1;
        assert report.executionStatus() == ExecutionStatus.COMPLETED;
        var restored = json.fromJson(json.toJson(report), ReviewReport.class);
        restored.validateAgainst(snapshot);
        assert restored.equals(report);
        reject(() -> restored.validateAgainst(SourceSnapshot.capture(List.of(modified, reference))));
        reject(() -> snapshot.validate(related, true));
        reject(() -> snapshot.validate(new SourceLocation("app/Cart.java", 3, 3), true));
        reject(() -> new ReviewRequest(List.of(target, reference), ReviewRequest.Origin.GITHUB, List.of()));
        var pr = new ReviewRequest(List.of(target, reference), ReviewRequest.Origin.GITHUB,
                List.of(new ReviewRequest.DiffFile(target.path(), "@@ -1 +1,2 @@\n int n = 0;\n+int total = 9 / n;")));
        reject(() -> GatePolicy.defaults().report(UUID.randomUUID(), pr, List.of(check), List.of(finding),
                List.of(), List.of(), List.of(), false));
    }

    private static void reject(Runnable action) {
        try { action.run(); }
        catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("Expected a validation error");
    }
}
