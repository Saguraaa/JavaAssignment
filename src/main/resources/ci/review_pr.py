"""Trusted helper bundled with the reviewer. Never check out, build or import PR files."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import urllib.request
from urllib.error import HTTPError


def git(*args):
    return subprocess.run(["git", *args], check=True, stdout=subprocess.PIPE).stdout.decode("utf-8")


def read_java(commit, path):
    if not path.endswith(".java") or any(p in ("", ".", "..") for p in path.split("/")):
        raise ValueError("Invalid Java path")
    mode = git("ls-tree", "-z", commit, "--", ":(literal)" + path).split(" ", 1)[0]
    spec = commit + ":" + path
    if mode not in ("100644", "100755") or int(git("cat-file", "-s", spec)) > 1048576:
        raise ValueError("Unsupported Java file or oversized blob")
    return git("cat-file", "blob", spec)


def submission(base, head, context):
    if not all(re.fullmatch("[0-9a-f]{40}", sha) for sha in (base, head)):
        raise ValueError("Expected pinned commit identifiers")
    ancestor = git("merge-base", base, head).strip()
    diff = ["diff", "--no-ext-diff", "--no-textconv", "--no-renames", "--diff-filter=AMT"]
    names = git(*diff, "--name-only", "-z", ancestor, head, "--", "*.java").split("\0")
    files, changes = [], []
    size = 0
    for path in dict.fromkeys([p for p in names if p] + context):
        content = read_java(head, path)
        target = path in names
        files.append(dict(path=path, content=content, role="TARGET" if target else "CONTEXT"))
        size += len(content.encode())
        if target:
            patch = git(*diff, "--text", "-U3", ancestor, head, "--", ":(literal)" + path)
            changes.append(dict(path=path, unifiedDiff=patch))
            size += len(patch.encode())
        if size > 1048576:
            raise ValueError("PR exceeds the review budget. Split the change.")
    return dict(origin="GITHUB", files=files, changes=changes)


def added_lines(patch):
    line = None
    for row in patch.split("\n"):
        hunk = re.match(r"^@@ -\d+(?:,\d+)? \+(\d+)(?:,\d+)? @@", row)
        if hunk:
            line = int(hunk[1])
        elif line is not None and row.startswith(("+", " ")):
            if row.startswith("+"):
                yield line
            line += 1


def plain(text):
    # Model output is never an Actions command or active Markdown.
    text = " ".join(text.split()).replace("@", "＠")
    return re.sub(r"([\\\x60*_{}\[\]()<>#+!|~])", r"\\\1", text)[:1400]


def feedback(request, report):
    lines = {d["path"]: set(added_lines(d["unifiedDiff"])) for d in request["changes"]}
    summary = ["Java Review · {} · {} · {}".format(
        report["executionStatus"], report["quality"], report["gate"]["decision"])]
    comments = []
    for finding in report["findings"]:
        if finding["impact"] not in ("INTRODUCED", "WORSENED"):
            raise ValueError("Missing causal evidence")
        loc = finding["primary"]
        path, start = loc["path"], loc["startLine"]
        body = plain("[{}] {} — {}".format(finding["severity"], finding["title"], finding["explanation"]))
        if start in lines[path] and len(comments) < 40:
            comments.append(dict(path=path, line=start, side="RIGHT", body=body))
        else:
            summary.append(f"{plain(path)} L{start} · {body}")
    for item in report["unverified"]:
        loc = item["location"]
        summary.append(f"待核实 · {plain(loc['path'])} L{loc['startLine']} · {plain(item['knownFacts'])}")
    for check in report["checks"]:
        if check["status"] in ("FAILED", "NOT_RUN"):
            summary.append(f"{check['batchId']} {check['agent']} · {plain(check['reason'])}")
    summary.append(f"共 {len(report['findings'])} 条问题，{len(comments)} 条定位到新增行。")
    return "\n\n".join(summary), comments


def github(url, payload=None):
    data = None if payload is None else json.dumps(payload).encode()
    request = urllib.request.Request("https://api.github.com/repos/" + os.environ["GITHUB_REPOSITORY"] + url,
        data, headers={"Authorization": "Bearer " + os.environ["GH_TOKEN"],
                       "Accept": "application/vnd.github+json", "Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=30) as response:
        return json.load(response)


def publish(number, head, summary, comments):
    path = f"/pulls/{number}"
    if github(path)["head"]["sha"] != head:
        raise ValueError("PR head changed. Re-run the review.")
    payload = dict(commit_id=head, event="COMMENT", body=summary)
    if comments:
        try:
            github(path + "/reviews", dict(**payload, comments=comments))
            return
        except HTTPError as error:
            if error.code != 422:
                raise
            # GitHub can use different diff anchors for renames. Keep every opinion.
            payload["body"] += "".join(f"\n\n{plain(c['path'])} L{c['line']} · {c['body']}" for c in comments)
    github(path + "/reviews", payload)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("base")
    parser.add_argument("head")
    parser.add_argument("--jar", required=True)
    parser.add_argument("--context", action="append", default=[])
    parser.add_argument("--publish", type=int)
    args = parser.parse_args()
    request = submission(args.base, args.head, args.context)
    if not request["changes"]:
        print("No changed Java targets.")
        return 0
    with tempfile.TemporaryDirectory() as folder:
        source, output = Path(folder) / "request.json", Path(folder) / "report.json"
        source.write_text(json.dumps(request, ensure_ascii=False), encoding="utf-8")
        env = {k: v for k, v in os.environ.items() if k not in ("GH_TOKEN", "DEEPSEEK_API_KEY")}
        code = subprocess.run(["java", "-jar", args.jar, "review", source, output], env=env).returncode
        if code not in (0, 1) or not output.exists():
            return 2
        report = json.loads(output.read_text(encoding="utf-8"))
        summary, comments = feedback(request, report)
        if args.publish:
            publish(args.publish, args.head, summary, comments)
        else:
            Path("review-feedback.json").write_text(json.dumps(dict(summary=summary, comments=comments),
                ensure_ascii=False, indent=2), encoding="utf-8")
        return 1 if code or report["gate"]["decision"] == "BLOCK" else 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, KeyError, subprocess.CalledProcessError) as error:
        sys.exit("PR review failed: " + type(error).__name__)
