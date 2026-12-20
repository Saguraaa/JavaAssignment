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
from urllib.parse import quote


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


SEVERITIES = ("INFO", "LOW", "MEDIUM", "HIGH", "CRITICAL")


def annotation(level, title, message, location=None):
    # Escape runner command data separately from Markdown, including property delimiters.
    def safe(value):
        value = re.sub(r"[\x00-\x1f\x7f-\x9f\u2028\u2029]", " ", value)
        return value.replace("%", "%25").replace("::", "%3A%3A").replace("##[", "%23%23[")

    def prop(value):
        return safe(value).replace(",", "%2C").replace(":", "%3A")

    fields = f"title={prop(title)}"
    if location:
        fields += f",file={prop(location['path'])},line={int(location['startLine'])}"
    print(f"::{level} {fields}::{safe(message[:900])}", flush=True)


def actions_report(directory, head, number, report):
    """Persist the review before publishing PR feedback, including on a blocked gate."""
    repo = "https://github.com/" + os.environ["GITHUB_REPOSITORY"]
    threshold = os.getenv("REVIEW_GATE_BLOCK_AT") or "CRITICAL"
    gate = report["gate"]["decision"]
    blocked = gate == "BLOCK"
    findings = sorted(report["findings"], key=lambda f: SEVERITIES.index(f["severity"]), reverse=True)
    blockers = sum(SEVERITIES.index(f["severity"]) >= SEVERITIES.index(threshold) for f in findings)
    warned = gate == "WARN" or report["quality"] == "WARN"
    heading = "🔴 审查阻断" if blocked else "🟡 带警告放行" if warned else "🟢 审查通过"
    lines = [f"## {heading} · {gate}",
             f"[PR #{number}]({repo}/pull/{number}) · [提交 {head[:8]}]({repo}/commit/{head})"
             f" · 执行 {report['executionStatus']} · 质量 {report['quality']}",
             f"**{len(findings)} 条问题** · {blockers} 条达到阻断阈值 {threshold} · "
             f"{len(report['unverified'])} 条待核实"]
    for check in report["checks"]:
        if check["status"] in ("FAILED", "NOT_RUN"):
            reason = f"{check['batchId']} / {check['agent']} · {check['reason']}"
            lines.append(f"**检查未完成** · {plain(reason)}")
            annotation("error" if blocked else "warning", "检查未完成", reason)
    if blocked and not blockers:
        lines.append("**门禁未放行** · 请检查必需审查、服务配置和任务状态。")
    for index, finding in enumerate(findings):
        loc = finding["primary"]
        path, start = loc["path"], loc["startLine"]
        url = f"{repo}/blob/{head}/{quote(path, safe='/')}#L{start}"
        severity = finding["severity"]
        stops = SEVERITIES.index(severity) >= SEVERITIES.index(threshold)
        label = f"{severity} · {'阻断' if stops else '提示'}"
        title, explanation = finding["title"], finding["explanation"]
        suggestion = finding.get("recommendation")
        lines.extend([f"### {label} · {plain(title)}",
                      f"[{plain(path)} 第 {start} 行]({url}) · {finding['agent']}",
                      f"**原因**　{plain(explanation)}",
                      f"**修复建议**　{plain(suggestion) if suggestion else '模型未提供具体建议，请人工核对该行。'}"])
        if index < 10:
            level = "error" if stops else "notice" if severity == "INFO" else "warning"
            annotation(level, f"{label} · {title[:100]}", explanation + (" 建议：" + suggestion if suggestion else ""), loc)
    if report["unverified"]:
        lines.append("### 待核实（不计入门禁）")
        for item in report["unverified"]:
            loc = item["location"]
            lines.append(f"- {plain(loc['path'])} L{loc['startLine']} · {plain(item['knownFacts'])}")
    for item in report.get("degradations", []):
        lines.append(f"**降级** · {plain(item['reason'])}")
    directory.mkdir(parents=True, exist_ok=True)
    (directory / "review.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    (directory / "review.md").write_text("\n\n".join(lines) + "\n", encoding="utf-8")
    # Keep the Actions step below its 1 MiB limit, truncating only at paragraph boundaries.
    size = 0
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as stream:
        for line in lines:
            size += len(line.encode("utf-8")) + 2
            if size > 950_000:
                stream.write("摘要已截短，完整内容见下载报告。\n")
                break
            stream.write(line + "\n\n")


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
        if finding.get("recommendation"):
            body += "\n\n**修复建议**　" + plain(finding["recommendation"])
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
    parser.add_argument("--report-dir", type=Path, help="Write an Actions summary and downloadable review files")
    args = parser.parse_args()
    if args.report_dir and not args.publish:
        parser.error("--report-dir requires --publish")
    request = submission(args.base, args.head, args.context)
    if not request["changes"]:
        if args.report_dir:
            with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as stream:
                stream.write("## 跳过审查\n\n本次 PR 没有新增或修改的 Java 文件。\n")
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
        if args.report_dir:
            actions_report(args.report_dir, args.head, args.publish, report)
        if args.publish:
            try:
                publish(args.publish, args.head, summary, comments)
            except (OSError, ValueError, KeyError):
                if args.report_dir:
                    with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as stream:
                        stream.write("**PR 评论发布失败** · 检查提交是否已更新以及工作流写入权限。\n")
                raise
        else:
            Path("review-feedback.json").write_text(json.dumps(dict(summary=summary, comments=comments),
                ensure_ascii=False, indent=2), encoding="utf-8")
        return 1 if code or report["gate"]["decision"] == "BLOCK" else 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, KeyError, subprocess.CalledProcessError) as error:
        sys.exit("PR review failed: " + type(error).__name__)
