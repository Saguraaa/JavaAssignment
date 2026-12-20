import importlib.util
import io
import json
import os
from pathlib import Path
import tempfile
import unittest
from contextlib import redirect_stdout
from unittest.mock import patch
from urllib.error import HTTPError

ROOT = Path(__file__).resolve().parents[3]
spec = importlib.util.spec_from_file_location("review_pr", ROOT / "src/main/resources/ci/review_pr.py")
pr = importlib.util.module_from_spec(spec)
spec.loader.exec_module(pr)


class PullRequestTest(unittest.TestCase):
    def test_actions_summary_and_safe_annotations(self):
        path = "src/费用,  100% (test)#1.java"
        issue = dict(title="运费错误\n::error::test", agent="BUG", impact="INTRODUCED",
                     primary=dict(path=path, startLine=20), recommendation="改为加法",
                     explanation="扣减了附加费\r\n::warning::%0A ##[error] @user ![image](x)")
        report = dict(executionStatus="COMPLETED", quality="BLOCK", gate=dict(decision="BLOCK"),
                      findings=[dict(issue, severity=s) for s in ("LOW", "MEDIUM", "HIGH")],
                      checks=[], unverified=[])
        with tempfile.TemporaryDirectory() as folder, redirect_stdout(io.StringIO()) as out:
            summary = Path(folder) / "step"
            target = Path(folder) / "report"
            with patch.object(os, "environ", dict(GITHUB_REPOSITORY="test/repo", GITHUB_STEP_SUMMARY=str(summary),
                                                  REVIEW_GATE_BLOCK_AT="MEDIUM")):
                pr.actions_report(target, "b" * 40, 17, report)
            text = summary.read_text(encoding="utf-8")
            self.assertIn("2 条达到阻断阈值 MEDIUM", text)
            self.assertIn("/pull/17", text)
            self.assertIn("/blob/" + "b" * 40 + "/src/%E8%B4%B9%E7%94%A8%2C%20%20100%25%20%28test%29%231.java#L20", text)
            self.assertIn("改为加法", text)
            self.assertNotIn("@user", text)
            self.assertNotIn("![image](x)", text)
            self.assertEqual(json.loads((target / "review.json").read_text(encoding="utf-8")), report)
            self.assertEqual(text.strip(), (target / "review.md").read_text(encoding="utf-8").strip())
            commands = out.getvalue().splitlines()
            self.assertEqual([s.split(" ")[0] for s in commands], ["::error", "::error", "::warning"])
            self.assertIn("file=src/费用%2C  100%25 (test)#1.java,line=20", commands[0])
            self.assertNotIn("::warning::", commands[0])
            self.assertNotIn("##[error]", commands[0])

    def test_actions_gate_status_and_limit(self):
        with tempfile.TemporaryDirectory() as folder, redirect_stdout(io.StringIO()) as out:
            summary = Path(folder) / "step"
            target = Path(folder) / "out"
            report = dict(executionStatus="PARTIAL", quality="UNKNOWN", gate=dict(decision="BLOCK"),
                          findings=[], checks=[dict(batchId="b", agent="BUG", status="FAILED", reason="timeout")],
                          unverified=[])
            with patch.object(os, "environ", dict(GITHUB_REPOSITORY="a/b", GITHUB_STEP_SUMMARY=str(summary))):
                pr.actions_report(target, "a" * 40, 1, report)
                self.assertIn("BUG · timeout", summary.read_text(encoding="utf-8"))
                self.assertIn("::error", out.getvalue())
                summary.write_text("", encoding="utf-8")
                report.update(executionStatus="COMPLETED", quality="PASS", gate=dict(decision="ALLOW"), checks=[],
                              unverified=[dict(location=dict(path="A.java", startLine=1), knownFacts="文"*1500)]*300)
                pr.actions_report(target, "a" * 40, 1, report)
                self.assertIn("审查通过", summary.read_text(encoding="utf-8"))
                self.assertIn("摘要已截短", summary.read_text(encoding="utf-8"))
                self.assertLess(summary.stat().st_size, 1024*1024)
                self.assertGreater((target / "review.md").stat().st_size, summary.stat().st_size)

    def test_actions_skip_and_publish_failure(self):
        argv = ["review_pr.py", "a"*40, "b"*40, "--jar", "test.jar", "--publish", "3"]
        with tempfile.TemporaryDirectory() as folder, redirect_stdout(io.StringIO()), patch.object(pr, "submission") as submit:
            target = Path(folder) / "files"
            summary = Path(folder) / "step"
            argv.extend(["--report-dir", str(target)])
            with patch.object(os, "environ", dict(GITHUB_STEP_SUMMARY=str(summary), GITHUB_REPOSITORY="a/b")), \
                    patch.object(pr.sys, "argv", argv):
                submit.return_value = dict(changes=[])
                self.assertEqual(pr.main(), 0)
                self.assertIn("跳过审查", summary.read_text(encoding="utf-8"))
                self.assertFalse(target.exists())
                submit.return_value = dict(changes=[dict(path="A.java", unifiedDiff="")])
                def review(cmd, env):
                    Path(cmd[-1]).write_text(json.dumps(dict(executionStatus="COMPLETED", quality="WARN",
                        gate=dict(decision="ALLOW"), findings=[], checks=[], unverified=[])), encoding="utf-8")
                    return pr.subprocess.CompletedProcess(cmd, 0)
                with patch.object(pr.subprocess, "run", side_effect=review), patch.object(pr, "publish", side_effect=OSError):
                    with self.assertRaises(OSError):
                        pr.main()
                self.assertTrue((target / "review.json").exists())
                self.assertIn("PR 评论发布失败", summary.read_text(encoding="utf-8"))

    def test_data_only(self):
        with tempfile.TemporaryDirectory() as folder:
            original = os.getcwd()
            os.chdir(folder)
            try:
                pr.git("init", "-q")
                def commit():
                    pr.git("add", ".")
                    pr.git("-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid",
                           "-c", "commit.gpgsign=false", "commit", "-qm", "fixture")
                    return pr.git("rev-parse", "HEAD").strip()

                Path("Help.java").write_text("class Help {}\n")
                Path("Gone.java").write_text("class Gone {}\n")
                base = commit()
                Path("Gone.java").unlink()
                Path("A file.java").write_text("class Sample {\n    int n;\n}\n")
                Path("skip.txt").write_text("ignored")
                head = commit()
                request = pr.submission(base, head, ["Help.java"])
                self.assertEqual([f["role"] for f in request["files"]], ["TARGET", "CONTEXT"])
                self.assertEqual(request["files"][0]["content"].splitlines()[1], "    int n;")
                self.assertEqual(list(pr.added_lines(request["changes"][0]["unifiedDiff"])), [1, 2, 3])
                self.assertEqual(pr.submission(head, head, [])["changes"], [])
                with self.assertRaises(ValueError):
                    pr.submission("--help", head, [])
            finally:
                os.chdir(original)

    def test_feedback(self):
        req = dict(changes=[dict(path="A.java", unifiedDiff="@@ -1,2 +1,2 @@\n a\n-b\n+c\n")])
        finding = dict(severity="HIGH", title="@team", explanation="x\n::warning::", impact="INTRODUCED")
        report = dict(executionStatus="COMPLETED", gate=dict(decision="ALLOW"), quality="WARN",
                      findings=[dict(finding, primary=dict(path="A.java", startLine=i)) for i in [1, 2]],
                      checks=[], unverified=[])
        summary, comments = pr.feedback(req, report)
        self.assertIn("A.java L1", summary)
        self.assertEqual([c["line"] for c in comments], [2])
        self.assertNotIn("@team", str(comments))
        report["findings"][0]["impact"] = "GENERAL"
        with self.assertRaises(ValueError):
            pr.feedback(req, report)
        with patch.object(pr, "github", side_effect=[{"head": {"sha": "old"}}]) as api:
            with self.assertRaises(ValueError):
                pr.publish(5, "new", summary, comments)
            self.assertEqual(api.call_count, 1)
        with patch.object(pr, "github", side_effect=[{"head": {"sha": "head"}},
                HTTPError("test", 422, "", {}, None), {}]) as api:
            pr.publish(5, "head", summary, comments)
            self.assertIn("A.java L2", api.call_args.args[1]["body"])


if __name__ == "__main__":
    unittest.main()
