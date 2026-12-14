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
            ReviewReport report = client.review(request);
            if (ide) {
                printDiagnostics(file, report, out);
            } else {
                // Keep untrusted model output out of CI command streams.
                Files.writeString(Path.of(args[2]), json.toJson(report), StandardOpenOption.CREATE_NEW);
            }
            out.printf("task=%s status=%s quality=%s gate=%s findings=%d%n", report.taskId(),
                    report.executionStatus(), report.quality(), report.gate().decision(), report.findings().size());
            return report.gate().decision() == ReviewReport.Decision.BLOCK ? 1 : 0;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            err.println("Review interrupted");
        } catch (IOException failure) {
            err.println("Review I/O failed. Check the UTF-8 input, new output path and local review service.");
        } catch (RuntimeException invalid) {
            err.println("Invalid review input, configuration or response.");
        }
        return 2;
    }

    static ReviewRequest currentFile(Path file) throws IOException {
        var target = new SourceFile(file.getFileName().toString(), Files.readString(file), SourceFile.Role.TARGET);
        return new ReviewRequest(List.of(target), ReviewRequest.Origin.IDE, List.of());
    }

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
