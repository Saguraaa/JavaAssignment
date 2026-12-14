import importlib.util
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from urllib.error import HTTPError

ROOT = Path(__file__).resolve().parents[3]
spec = importlib.util.spec_from_file_location("review_pr", ROOT / "src/main/resources/ci/review_pr.py")
pr = importlib.util.module_from_spec(spec)
spec.loader.exec_module(pr)


class PullRequestTest(unittest.TestCase):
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
