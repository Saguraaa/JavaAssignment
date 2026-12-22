package review.client;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

import review.api.JsonCodec;
import review.api.ReviewReport;
import review.api.ReviewRequest;
import review.api.SourceFile;

/** Synchronous entry points over the same task API as the workbench. */
public final class ReviewCli {
    private ReviewCli() { }

    /** 按运行模式输出 IDE 诊断或 JSON 报告，用退出码区分放行、阻断和客户端错误。 */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        boolean ide = args.length == 2 && args[0].equals("ide");
        if (!ide && !(args.length == 3 && args[0].equals("review"))) {
            err.println("Usage: ide FILE.java | review REQUEST.json REPORT.json");
            return 2;
        }
        try (var client = ReviewClient.local()) {
            Path file = Path.of(args[1]).toAbsolutePath().normalize();
            var json = JsonCodec.gson();
            var request = ide ? currentFile(file) : json.fromJson(Files.readString(file), ReviewRequest.class);
            ReviewReport report;
            if (ide) {
                out.printf("[Java Review] 正在提交 %s 到本地审查服务…%n", line(file.getFileName().toString()));
                report = client.review(request, progress -> {
                    if (progress.status().equals("ACCEPTED")) {
                        out.printf("[Java Review] 已受理，任务 ID %s%n", progress.taskId());
                    } else {
                        out.printf("[Java Review] %s，已等待 %d 秒%n",
                                progress.status().equals("QUEUED") ? "排队中" : "审查中", progress.seconds());
                    }
                });
                out.printf("[Java Review] %s，发现 %d 个问题%n", switch (report.executionStatus()) {
                    case COMPLETED -> "审查完成";
                    case PARTIAL -> "部分检查未完成";
                    case FAILED -> "审查失败";
                    case CANCELLED -> "审查已取消";
                }, report.findings().size());
                printDiagnostics(file, report, out);
            } else {
                report = client.review(request);
                // Keep untrusted model output out of CI command streams.
                Files.writeString(Path.of(args[2]), json.toJson(report), StandardOpenOption.CREATE_NEW);
            }
            out.printf("task=%s status=%s quality=%s gate=%s findings=%d%n", report.taskId(),
                    report.executionStatus(), report.quality(), report.gate().decision(), report.findings().size());
            return report.gate().decision() == ReviewReport.Decision.BLOCK ? 1 : 0;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            err.println("Review interrupted");
        } catch (java.net.ConnectException unavailable) {
            err.println(ide ? "无法连接本地审查服务，请先启动 java-review.jar serve 并核对 REVIEW_PORT。"
                    : "Cannot connect to the local review service.");
        } catch (java.net.http.HttpTimeoutException timeout) {
            err.println(ide ? "等待本地审查服务超时，请检查服务和审查日志。" : "Review timed out.");
        } catch (IOException failure) {
            err.println("Review I/O failed. Check the UTF-8 input, new output path and local review service.");
        } catch (RuntimeException invalid) {
            err.println("Invalid review input, configuration or response.");
        }
        return 2;
    }

    /** 将当前文件作为审查目标提交，绝对路径仅用于本地定位。 */
    static ReviewRequest currentFile(Path file) throws IOException {
        var target = new SourceFile(file.getFileName().toString(), Files.readString(file), SourceFile.Role.TARGET);
        return new ReviewRequest(List.of(target), ReviewRequest.Origin.IDE, List.of());
    }

    /** 输出可供 IDE 跳转的源码位置和审查意见，并列出未完成的检查及降级原因。 */
    static void printDiagnostics(Path file, ReviewReport report, PrintStream out) {
        for (var finding : report.findings()) {
            out.printf("%s:%d:1: [%s] %s — %s%n", file, finding.primary().startLine(), finding.severity(),
                    line(finding.title()), line(finding.explanation()));
        }
        for (var item : report.unverified()) {
            out.printf("%s:%d:1: [待核实] %s%n", file, item.location().startLine(), line(item.knownFacts()));
        }
        for (var check : report.checks()) {
            if (check.incomplete()) out.printf("[%s] %s%n", check.agent(), line(check.reason()));
        }
        for (var issue : report.degradations()) {
            out.printf("[%s] %s%n", issue.type(), line(issue.reason()));
        }
    }

    private static String line(String text) {
        return text.replaceAll("[\\p{Cc}\\p{Zl}\\p{Zp}]+", " ");
    }
}
