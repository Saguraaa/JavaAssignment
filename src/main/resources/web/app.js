/* global ReviewCore */
"use strict";

const core = ReviewCore;
const $ = id => document.getElementById(id);
const sample = core.freezeFiles([
    {path: "src/OrderCalculator.java", role: "TARGET", content: [
        "package samples;",
        "",
        "import java.util.List;",
        "",
        "public final class OrderCalculator {",
        "    private OrderCalculator() {}",
        "",
        "    public static double averagePrice(List<Integer> prices, int discountPercent) {",
        "        int total = 0;",
        "        for (int price : prices) {",
        "            total += price;",
        "        }",
        "",
        "        double average = total / prices.size();",
        "        return DiscountPolicy.applyDiscount(average, discountPercent);",
        "    }",
        "}", ""
    ].join("\n")},
    {path: "src/DiscountPolicy.java", role: "CONTEXT", content: [
        "package samples;",
        "",
        "final class DiscountPolicy {",
        "    private DiscountPolicy() {}",
        "",
        "    static double applyDiscount(double price, int percent) {",
        "        return price * (1.0 - percent / 100.0);",
        "    }",
        "}", ""
    ].join("\n")}
]);
const labels = Object.freeze({
    QUEUED: "排队中", RUNNING: "审查中", COMPLETED: "已完成", PARTIAL: "部分完成",
    FAILED: "失败", CANCELLED: "已取消", PASS: "通过", WARN: "警告", BLOCK: "阻断",
    UNKNOWN: "无法判定", ALLOW: "放行", INFO: "提示", LOW: "低", MEDIUM: "中",
    HIGH: "高", CRITICAL: "严重", BUG: "正确性", PERFORMANCE: "性能", STYLE: "代码质量",
    ARCHITECTURE: "架构", STARTED: "进行中", SUCCEEDED: "已完成", SKIPPED: "未选入",
    NOT_RUN: "未运行", DEGRADED: "已降级", VERIFIED: "静态验证通过",
    REFERENCE_ONLY: "仅供参考", CONFLICT: "范围冲突", STALE: "版本失效", INVALID: "无效修改",
    ERROR: "错误", WARNING: "警告", NOTE: "提示", USER_SOURCE: "用户源代码",
    MISSING_CONTEXT: "缺少上下文", WRAPPER: "编译包装", OTHER: "其他",
    TASK: "任务调度", STATIC_ANALYSIS: "静态分析", ROUTING: "路由决策", BATCH: "文件批次",
    EXPERT: "专家检查", MODEL: "模型调用", TOOL: "取证工具", ARBITRATION: "裁决汇总",
    DIRECTED_REVIEW: "定向复核", FIX_VALIDATION: "修复验证", ROUTER: "路由", ANALYSIS: "分析",
    CONTEXT: "上下文", GENERAL: "一般问题", INTRODUCED: "新引入", WORSENED: "已加重",
    READ_SOURCE: "读取源代码", GET_FILE_TREE: "读取文件树", GET_METHOD_SOURCE: "读取方法",
    FIND_REFERENCES: "查找引用", GET_DIAGNOSTICS: "读取诊断"
});
const label = value => (Object.hasOwn(labels, value) ? labels[value] : value) || "—";
const list = value => Array.isArray(value) ? value : [];
const fmt = new Intl.NumberFormat("zh-CN");
const time = new Intl.DateTimeFormat("zh-CN", {hour: "2-digit", minute: "2-digit", second: "2-digit", hour12: false});
const storageKey = "java-review-task";
const taskPath = id => "/api/v1/reviews/" + encodeURIComponent(id);
const state = {
    files: core.cloneFiles(sample), snapshot: null, snapshotMode: "editing", active: sample[0].path,
    focus: null, collapsed: new Set(), panel: "report", task: null, events: new Map(), selectedNode: null,
    expanded: new Set(), stream: null, link: "idle", poll: null, frame: 0, clockFrame: 0,
    pending: false, refreshing: false, restoring: false, cancelling: false,
    logs: null, logsPending: false, logsError: "",
    selection: new Set(), selectionRevision: 0, preview: null, validation: false, undo: null, applied: false
};

function el(tag, css, content) {
    const node = document.createElement(tag);
    if (css) node.className = css;
    if (content !== undefined && content !== null) node.textContent = content;
    return node;
}
function button(text, css, action) {
    const node = el("button", css, text);
    node.type = "button";
    node.addEventListener("click", action);
    return node;
}
function seconds(ms) {
    return ms < 1000 ? fmt.format(Math.round(ms)) + " 毫秒" : (ms / 1000).toFixed(1) + " 秒";
}
function notice(message, style = "") {
    const node = $("notice");
    node.textContent = message || "";
    node.hidden = !message;
    node.className = "notice " + style;
}
function isOld() {
    return !!state.snapshot && !core.filesEqual(state.files, state.snapshot);
}
function visibleFiles() {
    return state.snapshotMode === "snapshot" ? state.snapshot || [] : state.files;
}
function currentFile() {
    return visibleFiles().find(file => file.path === state.active);
}
function statusClass(status) {
    if (["PASS", "ALLOW", "VERIFIED", "SUCCEEDED", "COMPLETED"].includes(status)) return "good";
    if (["FAILED", "BLOCK", "CRITICAL", "HIGH", "INVALID", "CONFLICT", "ERROR"].includes(status)) return "bad";
    if (["WARN", "MEDIUM", "PARTIAL", "DEGRADED", "QUEUED", "STALE", "REFERENCE_ONLY", "WARNING"].includes(status)) return "warm";
    if (["STARTED", "RUNNING"].includes(status)) return "live";
    return "neutral";
}
function badge(status, text = label(status)) {
    return el("span", "pill " + statusClass(status), text);
}

class ApiError extends Error {
    constructor(status, message) {
        super(message);
        this.status = status;
    }
}
async function api(path, options = {}) {
    let response;
    try {
        response = await fetch(path, {
            method: options.method || "GET",
            credentials: "same-origin",
            cache: "no-store",
            headers: options.body ? {"Content-Type": "application/json"} : {},
            body: options.body ? JSON.stringify(options.body) : undefined
        });
    } catch {
        throw new ApiError(0, "无法连接审查服务。");
    }
    const body = await response.json().catch(() => null);
    if (!response.ok) {
        if (response.status === 401 && path !== "/api/v1/session") $("authorize").hidden = false;
        const fallbacks = {401: "当前会话需要授权。", 404: "任务已过期或当前会话无法访问。",
            409: "任务状态已变化，请刷新后重试。", 413: "请求内容过大，请缩小审查范围。",
            429: "审查队列已满，请稍后重试。"};
        throw new ApiError(response.status, body?.error || fallbacks[response.status] || "请求失败（" + response.status + "）。");
    }
    if (!body) throw new ApiError(response.status, "服务返回了无效响应。");
    return body;
}
function remember(id) {
    try {
        if (id) sessionStorage.setItem(storageKey, id);
        else sessionStorage.removeItem(storageKey);
    } catch {
        // The task remains usable until this tab is refreshed.
    }
}
function previousTask() {
    try {
        return sessionStorage.getItem(storageKey);
    } catch {
        return null;
    }
}
async function checkHealth() {
    try {
        await api("/api/v1/health");
        $("connection").className = "connection connected";
        $("connection").lastChild.textContent = " 服务在线";
    } catch (error) {
        $("connection").className = "connection disconnected";
        $("connection").lastChild.textContent = error.status === 401 ? " 等待授权" : " 服务不可用";
    }
}

function renderTask() {
    const task = state.task;
    const isActive = !!task && !core.terminal.has(task.status);
    const status = task?.status;
    const buttonLabel = state.pending ? "正在提交…" : state.restoring ? "正在恢复…" :
        isActive ? label(status) : task ? "重新审查" : "开始审查";
    $("submit").lastChild.textContent = " " + buttonLabel;
    $("submit").disabled = state.pending || state.restoring || isActive || !state.files.some(file => file.role === "TARGET");
    $("task-state").replaceChildren(badge(status, state.restoring ? "恢复任务中" : status ? label(status) : "待提交"));
    const details = [];
    if (task) {
        if (status === "QUEUED") {
            const position = task.queuePosition;
            details.push(position > 0 ? "队列第 " + position + " 位" : "正在分配排队位置");
            if (typeof task.waitedMs === "number") details.push("已等待 " + seconds(task.waitedMs));
        }
        details.push("任务 " + task.taskId.slice(0, 8));
        if (state.link === "retrying" && isActive) details.push("事件流重连中");
    } else {
        details.push(state.files.some(file => file.role === "TARGET") ? "审查将在提交后开始" : "至少需要一个审查目标");
    }
    $("task-info").textContent = details.join(" · ");
    $("refresh-task").hidden = !task;
    $("refresh-task").disabled = state.refreshing || state.restoring;
    $("cancel").hidden = !isActive;
    $("cancel").disabled = state.cancelling || state.restoring;
    $("cancel").textContent = state.cancelling ? "取消中…" : "取消任务";
    $("snapshot").disabled = !state.snapshot;
    $("stale").hidden = !isOld();
    $("view-snapshot").hidden = state.snapshotMode === "snapshot";
    $("load-example").disabled = state.restoring;
    for (const id of ["new-file", "open-files", "open-folder"]) {
        $(id).disabled = state.restoring || state.snapshotMode !== "editing";
    }
}

function ensureActive() {
    const files = visibleFiles();
    if (state.snapshotMode === "diff") return;
    if (!files.some(file => file.path === state.active)) state.active = files[0]?.path || null;
}
function reveal(path) {
    const segments = path.split("/");
    segments.pop();
    while (segments.length) {
        state.collapsed.delete(segments.join("/"));
        segments.pop();
    }
}
function setVersion(version, path = state.active, focus = null) {
    if (version === "snapshot" && !state.snapshot) return;
    if (version === "diff" && !state.preview) return;
    state.snapshotMode = version;
    state.active = path;
    state.focus = focus;
    if (path) reveal(path);
    ensureActive();
    renderTask();
    renderTree();
    renderSource();
}
function renderTree() {
    const files = visibleFiles();
    const root = {folders: new Map(), files: []};
    for (const file of files) {
        const pieces = file.path.split("/");
        const name = pieces.pop();
        let folder = root;
        for (const piece of pieces) {
            if (!folder.folders.has(piece)) folder.folders.set(piece, {folders: new Map(), files: []});
            folder = folder.folders.get(piece);
        }
        folder.files.push({file, name});
    }
    function branch(folder, parent, level) {
        const wrapper = el("div", "tree-group");
        for (const [name, child] of [...folder.folders].sort(([a], [b]) => a.localeCompare(b))) {
            const path = parent + name;
            const closed = state.collapsed.has(path);
            const toggle = button("", "tree-row folder", () => {
                if (closed) state.collapsed.delete(path);
                else state.collapsed.add(path);
                renderTree();
                document.getElementById("folder-" + path)?.focus();
            });
            toggle.id = "folder-" + path;
            toggle.setAttribute("aria-expanded", String(!closed));
            toggle.style.setProperty("--level", level);
            toggle.append(el("span", "tree-arrow", closed ? "›" : "⌄"), el("span", "folder-mark"),
                el("span", "tree-name", name));
            wrapper.append(toggle);
            if (!closed) wrapper.append(branch(child, path + "/", level + 1));
        }
        for (const {file, name} of folder.files) {
            const row = button("", "tree-row file" + (file.path === state.active ? " selected" : ""), () => {
                setVersion(state.snapshotMode === "snapshot" ? "snapshot" : "editing", file.path);
                $("code").focus();
            });
            row.style.setProperty("--level", level);
            row.title = file.path;
            if (file.path === state.active) row.setAttribute("aria-current", "true");
            const role = file.role === "TARGET" ? "目标" : "参考";
            row.append(el("span", "java-mark", "J"), el("span", "tree-name", name), el("span", "file-role " + file.role.toLowerCase(), role));
            wrapper.append(row);
        }
        return wrapper;
    }
    $("file-count").textContent = files.length;
    $("tree").replaceChildren(files.length ? branch(root, "", 0) : el("p", "tree-empty", "暂无 Java 文件"));
}

const keywords = new Set(("abstract assert boolean break byte case catch char class const continue default do double else enum extends final finally float for goto if implements import instanceof int interface long native new package private protected public record return sealed short static strictfp super switch synchronized this throw throws transient try var void volatile while yield").split(" "));
const tokens = /\/\/[^\n]*|\/\*[\s\S]*?(?:\*\/|$)|"""[\s\S]*?(?:"""|$)|"(?:\\.|[^"\\\n])*"?|'(?:\\.|[^'\\\n])*'?|@[A-Za-z_$][\w$]*|\b(?:0[xX][\dA-Fa-f_]+|\d[\d_]*(?:\.\d[\d_]*)?)(?:[dDfFlL])?\b|[A-Za-z_$][\w$]*/g;
function tokenType(value) {
    if (value.startsWith("//") || value.startsWith("/*")) return "comment";
    if (value.startsWith('"') || value.startsWith("'")) return "string";
    if (value.startsWith("@")) return "annotation";
    if (/^[0-9]/.test(value) || ["true", "false", "null"].includes(value)) return "literal";
    if (keywords.has(value)) return "keyword";
    if (/^[A-Z]/.test(value)) return "type";
    return "";
}
function highlight(content) {
    const rendered = [el("div", "code-line")];
    function appendToken(value, kind) {
        value.split("\n").forEach((part, index) => {
            if (index) rendered.push(el("div", "code-line"));
            if (part) rendered.at(-1).append(kind ? el("span", "syntax-" + kind, part) : document.createTextNode(part));
        });
    }
    if (content.length <= 300000) {
        let offset = 0;
        for (const match of content.matchAll(tokens)) {
            const value = match[0];
            appendToken(content.slice(offset, match.index), "");
            appendToken(value, tokenType(value));
            offset = match.index + value.length;
        }
        appendToken(content.slice(offset), "");
    } else {
        appendToken(content, "");
    }
    const focus = state.focus;
    const gutter = document.createDocumentFragment();
    const fragment = document.createDocumentFragment();
    rendered.forEach((line, index) => {
        if (focus && index + 1 >= focus.startLine && index + 1 <= focus.endLine) line.classList.add("line-selected");
        const number = el("div", "line-number", index + 1);
        if (line.classList.contains("line-selected")) number.classList.add("line-selected");
        gutter.append(number);
        fragment.append(line);
    });
    $("line-numbers").replaceChildren(gutter);
    $("code-lines").replaceChildren(fragment);
    syncScroll();
}
function syncScroll() {
    const code = $("code");
    $("code-lines").style.transform = "translate(" + (-code.scrollLeft) + "px," + (-code.scrollTop) + "px)";
    $("line-numbers").style.transform = "translateY(" + (-code.scrollTop) + "px)";
}
function updateCursor() {
    const code = $("code");
    const prefix = code.value.slice(0, code.selectionStart);
    const line = prefix.split("\n").length;
    const column = prefix.length - prefix.lastIndexOf("\n");
    $("cursor").textContent = "第 " + line + " 行，第 " + column + " 列";
}
function scheduleHighlight() {
    cancelAnimationFrame(state.frame);
    state.frame = requestAnimationFrame(() => {
        state.frame = 0;
        highlight($("code").value);
        updateCursor();
    });
}
function renderSource() {
    const mode = state.snapshotMode;
    const file = currentFile();
    const edit = mode === "editing";
    const diff = mode === "diff";
    const code = $("code");
    for (const [id, view] of [["editing", "editing"], ["snapshot", "snapshot"], ["diff-tab", "diff"]]) {
        $(id).classList.toggle("active", mode === view);
        $(id).setAttribute("aria-pressed", String(mode === view));
    }
    renderSourceTabs();
    $("active-path").textContent = diff ? "合并修复预览" : file?.path || "未选择文件";
    $("active-path").title = diff ? "" : file?.path || "";
    $("role-control").hidden = !file || !edit;
    $("readonly-role").hidden = !file || edit || diff;
    $("readonly-role").textContent = file?.role === "TARGET" ? "审查目标" : "参考文件";
    $("remove-file").hidden = !file || !edit;
    $("editor").hidden = !file || diff;
    $("editor-empty").hidden = !!file || diff;
    $("diff-view").hidden = !diff;
    $("cursor").hidden = !file || diff;
    $("encoding").hidden = diff;
    $("editor-mode").textContent = diff ? "统一 Diff" : mode === "snapshot" ? "只读快照" : "Java";
    code.readOnly = !edit || state.restoring;
    if (diff) {
        renderDiff();
        return;
    }
    $("role").value = file?.role || "TARGET";
    code.value = file?.content || "";
    code.setSelectionRange(0, 0);
    code.scrollTop = 0;
    code.scrollLeft = 0;
    highlight(code.value);
    if (file && state.focus) {
        const sourceLines = code.value.split("\n");
        const start = sourceLines.slice(0, state.focus.startLine - 1).reduce((length, line) => length + line.length + 1, 0);
        code.focus({preventScroll: true});
        code.setSelectionRange(start, start);
        code.scrollTop = Math.max(0, (state.focus.startLine - 3) * parseFloat(getComputedStyle(code).lineHeight));
        syncScroll();
    }
    updateCursor();
}
function editChanged(rebuildTree = false) {
    const wasStale = !$("stale").hidden;
    const hadUndo = !!state.undo;
    state.undo = null;
    state.applied = false;
    if (!wasStale && isOld()) setSelection(new Set());
    renderTask();
    if (rebuildTree) {
        ensureActive();
        renderTree();
        renderSource();
    }
    if (wasStale !== isOld() || hadUndo || rebuildTree) renderPanel();
}
function jump(location) {
    if (!state.snapshot?.some(file => file.path === location.path)) {
        notice("该位置的提交快照不可用。", "warning");
        return;
    }
    setVersion("snapshot", location.path, location);
    if (matchMedia("(max-width: 980px)").matches) $("editor").scrollIntoView({block: "center"});
}

function clearTaskData() {
    state.stream?.close();
    state.stream = null;
    clearTimeout(state.poll);
    cancelAnimationFrame(state.clockFrame);
    state.clockFrame = 0;
    state.link = "idle";
    state.events.clear();
    state.selectedNode = null;
    state.expanded.clear();
    state.logs = null;
    state.logsPending = false;
    state.logsError = "";
    state.selection.clear();
    state.selectionRevision++;
    state.preview = null;
    state.validation = false;
    state.undo = null;
    state.applied = false;
    state.refreshing = false;
}
function schedulePoll() {
    clearTimeout(state.poll);
    if (state.task && !core.terminal.has(state.task.status)) {
        state.poll = setTimeout(() => refreshTask(), state.task.status === "QUEUED" || state.link === "retrying" ? 1300 : 2600);
    }
}
function connectEvents(id) {
    const stream = new EventSource(taskPath(id) + "/events");
    state.stream?.close();
    state.stream = stream;
    state.link = "connecting";
    stream.onopen = () => {
        if (state.stream !== stream) return;
        state.link = "open";
        renderTask();
    };
    stream.onmessage = message => {
        if (state.stream !== stream || state.task?.taskId !== id) return;
        let event;
        try {
            event = JSON.parse(message.data);
        } catch {
            return;
        }
        if (!core.acceptEvent(state.events, id, event)) return;
        if (state.panel === "process") renderProcessSoon();
        if (event.stage === "TASK" && !["QUEUED", "STARTED"].includes(event.state)) refreshTask();
    };
    stream.onerror = () => {
        if (state.stream !== stream) return;
        if (core.terminal.has(state.task?.status)) {
            stream.close();
            state.stream = null;
            state.link = "closed";
        } else {
            state.link = "retrying";
        }
        refreshTask();
    };
}
async function refreshTask({restore = false, manual = false} = {}) {
    const id = state.task?.taskId;
    if (!id || state.refreshing) return;
    state.refreshing = true;
    renderTask();
    try {
        const data = await api(taskPath(id));
        if (state.task?.taskId !== id) return;
        const oldReport = state.task.report;
        const oldStatus = state.task.status;
        state.task = data;
        const recovered = !state.snapshot && !!data.snapshot?.files;
        if (data.snapshot?.files && (!state.snapshot || restore)) {
            state.snapshot = core.freezeFiles(data.snapshot.files);
        }
        if (state.snapshot && (restore || (recovered && core.filesEqual(state.files, sample)))) {
            state.files = core.cloneFiles(state.snapshot);
            setVersion("editing", state.files.find(file => file.role === "TARGET")?.path);
        }
        if (core.terminal.has(data.status) && (!core.terminal.has(oldStatus) || restore) && state.panel !== "logs") {
            state.panel = "report";
        }
        if (state.stream && state.link === "retrying" && core.terminal.has(data.status)) {
            state.stream.close();
            state.stream = null;
            state.link = "closed";
        }
        if (state.panel === "logs" && !core.terminal.has(oldStatus) && core.terminal.has(data.status)) fetchLogs();
        if (oldStatus !== data.status || !!oldReport !== !!data.report || restore || recovered) renderPanel();
        if (manual) notice("任务状态已更新。");
    } catch (error) {
        if (state.task?.taskId !== id) return;
        if (error.status === 404 || (error.status === 401 && restore)) {
            clearTaskData();
            state.task = null;
            state.snapshot = null;
            setVersion("editing");
            renderPanel();
            if (error.status === 404) remember(null);
            notice(error.message, "warning");
        } else if (manual || restore || error.status === 401) {
            notice(error.message, "warning");
        }
    } finally {
        if (state.task?.taskId === id) {
            state.refreshing = false;
            schedulePoll();
        }
        renderTask();
    }
}
async function restoreSaved() {
    const id = previousTask();
    if (!id) return;
    state.task = {taskId: id, status: "QUEUED"};
    state.restoring = true;
    renderSource();
    await refreshTask({restore: true});
    state.restoring = false;
    if (state.task?.taskId === id) {
        connectEvents(id);
        if (!core.terminal.has(state.task.status)) setPanel("process");
    }
    renderTask();
    renderSource();
}
async function submitReview() {
    if ($("submit").disabled) return;
    const captured = core.freezeFiles(state.files);
    state.pending = true;
    notice("");
    renderTask();
    try {
        const created = await api("/api/v1/reviews", {method: "POST", body: {origin: "WEB", files: captured}});
        clearTaskData();
        state.task = created;
        state.snapshot = captured;
        remember(created.taskId);
        setVersion("editing");
        setPanel("process");
        connectEvents(created.taskId);
        refreshTask();
    } catch (error) {
        notice(error.message, "warning");
    } finally {
        state.pending = false;
        renderTask();
    }
}
async function cancelReview() {
    const id = state.task?.taskId;
    if (!id || state.cancelling) return;
    state.cancelling = true;
    renderTask();
    try {
        await api(taskPath(id), {method: "DELETE"});
        notice("已请求取消，正在确认任务状态。");
    } catch (error) {
        notice(error.message, "warning");
    } finally {
        state.cancelling = false;
        renderTask();
        if (state.task?.taskId === id) refreshTask();
    }
}

function locationText(location) {
    const lines = location.startLine === location.endLine ? location.startLine :
        location.startLine + "–" + location.endLine;
    return location.path + ":" + lines;
}
function locationButton(location) {
    return button(locationText(location), "source-link", () => jump(location));
}
function section(title, count) {
    const container = el("section", "review-section");
    const heading = el("h3", "section-title", title);
    if (count !== undefined) heading.append(el("span", "count", count));
    container.append(heading);
    return container;
}
function disclosure(title, count) {
    const box = el("details", "disclosure");
    const summary = el("summary", "", title);
    summary.append(el("span", "count", count));
    const body = el("div", "disclosure-body");
    box.append(summary, body);
    return {box, body};
}
function emptyState(title, message, mark = "▤") {
    const box = el("div", "empty-state");
    const icon = el("span", "empty-mark", mark);
    icon.setAttribute("aria-hidden", "true");
    box.append(icon, el("h2", "", title), el("p", "", message));
    return box;
}
function field(name, value) {
    const box = el("div", "detail-field");
    box.append(el("strong", "", name), el("p", "", value));
    return box;
}
function locations(items) {
    const box = el("ul", "locations");
    for (const item of list(items)) {
        const row = el("li");
        row.append(locationButton(item.location), el("p", "", item.relationship));
        box.append(row);
    }
    return box;
}
function reportSummary(report) {
    const top = el("div", "panel-heading");
    top.append(el("h2", "", "审查报告"), el("p", "mono", "快照 " + report.sourceVersion.slice(0, 12)));
    const metrics = el("div", "metrics");
    for (const [name, value] of [["执行状态", report.executionStatus], ["质量结论", report.quality],
        ["门禁", report.gate?.decision]]) {
        const metric = el("div", "metric");
        metric.append(el("span", "muted", name), badge(value));
        metrics.append(metric);
    }
    const fragment = document.createDocumentFragment();
    fragment.append(top, metrics);
    return fragment;
}
function findingCard(finding, supportsFixes) {
    const card = el("article", "finding " + statusClass(finding.severity));
    const meta = el("div", "finding-meta");
    meta.append(badge(finding.severity, "严重度 " + label(finding.severity)), el("span", "muted", label(finding.agent)));
    if (finding.impact && finding.impact !== "GENERAL") meta.append(badge(finding.impact));
    card.append(meta, el("h4", "", finding.title), locationButton(finding.primary),
        el("p", "finding-copy", finding.explanation));
    if (finding.recommendation) card.append(field("修复建议", finding.recommendation));
    if (list(finding.related).length) {
        const {box, body} = disclosure("关联位置", finding.related.length);
        body.append(locations(finding.related));
        card.append(box);
    }
    const fix = finding.fix;
    if (fix) {
        const bar = el("div", "finding-actions");
        bar.append(badge(fix.status));
        if (fix.status === "VERIFIED" && fix.replacement) {
            const choice = el("label", "fix-choice");
            const check = el("input");
            check.type = "checkbox";
            check.checked = state.selection.has(finding.id);
            check.disabled = !supportsFixes;
            check.setAttribute("aria-label", "勾选修复：" + finding.title);
            check.addEventListener("change", () => {
                const selected = new Set(state.selection);
                if (check.checked) selected.add(finding.id);
                else selected.delete(finding.id);
                setSelection(selected);
                updateFixControls();
            });
            check.dataset.finding = finding.id;
            choice.append(check, document.createTextNode("加入批量修复"));
            const single = button("单独预览", "plain small", () => {
                setSelection(new Set([finding.id]));
                updateFixControls();
                requestPreview();
            });
            single.dataset.single = finding.id;
            single.disabled = !supportsFixes || state.validation;
            bar.append(choice, single);
        }
        card.append(bar);
        if (fix.reason) card.append(el("p", "muted", fix.reason));
    }
    return card;
}
function reportExtras(report) {
    const fragment = document.createDocumentFragment();
    const groups = [
        ["门禁依据", list(report.gate?.reasons), (item, row) => {
            row.append(el("p", "", item.message));
            if (item.location) row.append(locationButton(item.location));
            if (item.batchId) row.append(el("span", "muted", item.batchId + " · " + label(item.agent)));
        }],
        ["待核实", list(report.unverified), (item, row) => {
            row.append(locationButton(item.location), field("已知事实", item.knownFacts),
                field("缺失证据", item.missingEvidence), field("建议补充", item.suggestedEvidence));
        }],
        ["专家检查", list(report.checks), (item, row) => {
            row.append(badge(item.status), el("strong", "", label(item.agent) + " · " + item.batchId),
                el("p", "mono", list(item.targetPaths).join(" · ")));
            if (item.reason) row.append(el("p", "", item.reason));
        }],
        ["降级记录", list(report.degradations), (item, row) => {
            row.append(el("strong", "", label(item.type)), el("p", "", item.reason));
            if (item.batchId) row.append(el("span", "muted", item.batchId));
        }],
        ["专家分歧", list(report.conflicts), (item, row) => {
            row.append(locationButton(item.location),
                badge(item.reviewed ? "SUCCEEDED" : null, item.reviewed ? "已定向复核" : "未定向复核"));
            for (const view of list(item.viewpoints)) row.append(field(label(view.agent), view.recommendation));
            if (list(item.evidence).length) row.append(locations(item.evidence));
            row.append(field(item.adoptedAgent ? "采纳 " + label(item.adoptedAgent) : "保留分歧", item.rationale));
        }]
    ];
    for (const [title, items, render] of groups) {
        if (!items.length) continue;
        const {box, body} = disclosure(title, items.length);
        for (const item of items) {
            const row = el("article", "detail-row");
            render(item, row);
            body.append(row);
        }
        fragment.append(box);
    }
    return fragment;
}
function renderReport(container) {
    const report = state.task?.report;
    if (!report) {
        const task = state.task;
        if (task && core.terminal.has(task.status)) {
            container.append(emptyState("本次任务未生成报告", task.error || label(task.status), "!"));
        } else if (task) {
            const empty = emptyState("审查报告生成中", "报告将在任务结束后显示。");
            empty.append(button("查看执行过程", "plain", () => setPanel("process")));
            container.append(empty);
        } else {
            container.append(emptyState("准备开始审查", "确认目标文件后，点击「开始审查」。"));
            const config = section("审查配置");
            const chosen = state.files.filter(file => file.role === "TARGET").length;
            config.append(el("div", "config-row", "审查调度"), el("div", "config-value", "自动选择专家"),
                el("div", "config-row", "本次文件"), el("div", "config-value", chosen + " 个目标 · " +
                    (state.files.length - chosen) + " 个参考"));
            config.classList.add("config");
            container.append(config);
        }
        return;
    }
    container.append(reportSummary(report));
    if (state.task.error) container.append(el("p", "notice warning", state.task.error));
    const findings = list(report.findings);
    const supportsFixes = canPreview();
    if (findings.some(item => item.fix?.status === "VERIFIED") || state.undo) {
        container.append(el("div", "fix-controls"));
        updateFixControls();
    }
    const results = section("已确认问题", findings.length);
    if (!findings.length) results.append(el("p", "section-empty", "本次审查未确认代码问题。"));
    for (const finding of findings) results.append(findingCard(finding, supportsFixes));
    container.append(results, reportExtras(report));
}

function canPreview() {
    const task = state.task;
    return !!state.snapshot && !isOld() && !state.pending && !!task?.report &&
        task.sourceVersion === task.report.sourceVersion;
}
function setSelection(selection) {
    state.selection = selection;
    state.selectionRevision++;
    state.preview = null;
    state.validation = false;
    if (state.snapshotMode === "diff") setVersion("editing");
    else renderSourceTabs();
}
function renderSourceTabs() {
    $("diff-tab").hidden = !list(state.preview?.changes).length;
}
function updateFixControls() {
    const container = $("panel-content").querySelector(".fix-controls");
    if (!container) return;
    const supportsFixes = canPreview();
    const count = state.selection.size;
    const text = state.applied ? "已应用修复" : "已选 " + count + " 条修复";
    container.replaceChildren(el("strong", "", text));
    if (state.undo) {
        container.append(button("撤销整批", "plain small", undoFixes));
    } else {
        const preview = button(state.validation ? "正在复核…" : "预览所选", "primary small", requestPreview);
        preview.disabled = !count || !supportsFixes || state.validation;
        container.append(preview);
        if (state.preview) {
            const show = button("查看 Diff", "plain small", () => showDiff());
            if (list(state.preview.changes).length) container.append(show);
            const apply = button("应用修复", "plain small", confirmFixes);
            apply.disabled = !canApply();
            if (state.preview.status === "VERIFIED") container.append(apply);
            const status = el("div", "preview-status");
            status.append(badge(state.preview.status));
            if (state.preview.reason) status.append(el("p", "", state.preview.reason));
            if (list(state.preview.diagnostics).length) {
                const {box, body} = disclosure("静态复核诊断", state.preview.diagnostics.length);
                for (const diagnostic of state.preview.diagnostics) {
                    const row = el("div", "detail-row");
                    row.append(badge(diagnostic.level), el("p", "", diagnostic.message));
                    if (diagnostic.location) row.append(el("code", "mono muted", locationText(diagnostic.location)));
                    body.append(row);
                }
                status.append(box);
            }
            container.append(status);
        }
    }
    for (const check of $("panel-content").querySelectorAll("[data-finding]")) {
        check.checked = state.selection.has(check.dataset.finding);
        check.disabled = !supportsFixes;
    }
    for (const single of $("panel-content").querySelectorAll("[data-single]")) {
        single.disabled = !supportsFixes || state.validation;
    }
}
async function requestPreview() {
    if (!canPreview() || state.validation || !state.selection.size) return;
    const {taskId, sourceVersion, report} = state.task;
    const selected = list(report.findings).filter(item => state.selection.has(item.id));
    const collisions = core.overlaps(selected.map(item => ({
        id: item.id, location: item.fix?.replacement?.location
    })));
    if (collisions.length) {
        const [first, second] = collisions[0];
        state.preview = {status: "CONFLICT", reason: first.path + " 的第 " +
            Math.max(first.startLine, second.startLine) + " 行存在重叠，请调整勾选后重新预览。"};
        if (state.snapshotMode === "diff") setVersion("editing");
        renderSourceTabs();
        updateFixControls();
        return;
    }
    const revision = state.selectionRevision;
    state.validation = true;
    state.preview = null;
    if (state.snapshotMode === "diff") setVersion("editing");
    renderSourceTabs();
    updateFixControls();
    notice("");
    const isCurrent = () => state.task?.taskId === taskId && revision === state.selectionRevision;
    try {
        const preview = await api(taskPath(taskId) + "/preview", {method: "POST",
            body: {sourceVersion, findingIds: selected.map(item => item.id)}});
        if (!isCurrent() || !canPreview()) return;
        state.preview = preview;
        if (list(preview.changes).length) showDiff();
        renderSourceTabs();
    } catch (error) {
        if (isCurrent()) notice(error.message, "warning");
    } finally {
        if (isCurrent()) {
            state.validation = false;
            updateFixControls();
        }
    }
}
function showDiff() {
    if (!list(state.preview?.changes).length) return;
    setVersion("diff");
    if (matchMedia("(max-width: 980px)").matches) $("diff-view").scrollIntoView({block: "start"});
}
function renderDiff() {
    const container = $("diff-view");
    const fragment = document.createDocumentFragment();
    for (const change of list(state.preview?.changes)) {
        const box = el("section", "diff-file");
        const rows = core.diff(change.before, change.after);
        const added = rows.filter(row => row.kind === "add").length;
        const removed = rows.filter(row => row.kind === "remove").length;
        const head = el("h3", "diff-head");
        head.append(el("span", "mono", change.path), el("span", "diff-added", "+" + added),
            el("span", "diff-removed", "−" + removed));
        if (!added && !removed && change.before !== change.after) {
            head.append(el("span", "muted", "换行符变更"));
        }
        const content = el("div", "diff-body");
        for (const {kind, oldLine, newLine, text} of rows) {
            const row = el("div", "diff-row " + kind);
            row.append(el("span", "diff-number", oldLine), el("span", "diff-number", newLine),
                el("span", "diff-sign", kind === "add" ? "+" : kind === "remove" ? "−" : " "),
                el("code", "", text));
            content.append(row);
        }
        box.append(head, content);
        fragment.append(box);
    }
    container.replaceChildren(fragment);
}
function canApply() {
    return canPreview() && !state.validation && state.preview?.status === "VERIFIED" &&
        state.preview.sourceVersion === state.task.report.sourceVersion && !!list(state.preview.changes).length;
}
function confirmFixes() {
    if (!canApply()) return;
    $("apply-summary").textContent = "将 " + state.selection.size + " 条修复应用到 " +
        state.preview.changes.length + " 个文件。应用后可整批撤销。静态验证仅比较编译诊断。";
    $("apply-dialog").showModal();
}
function applyFixes(event) {
    event.preventDefault();
    $("apply-dialog").close();
    if (!canApply()) {
        notice("预览或源代码已更新，请重新验证修复。", "warning");
        return;
    }
    try {
        const files = core.applyPreview(state.files, state.snapshot, state.task.sourceVersion, state.preview);
        state.undo = {before: core.freezeFiles(state.files), after: core.freezeFiles(files)};
        state.files = files;
        state.applied = true;
        setSelection(new Set());
        setVersion("editing");
        renderPanel();
        notice("已应用整批修复。");
    } catch (error) {
        notice(error.message, "warning");
    }
}
function undoFixes() {
    if (!state.undo || !core.filesEqual(state.files, state.undo.after)) return;
    state.files = core.cloneFiles(state.undo.before);
    state.undo = null;
    state.applied = false;
    setVersion("editing");
    renderPanel();
    notice("已撤销整批修复。");
}

function nodeTitle(event) {
    if (event.stage === "TOOL") return label(event.tool) === "—" ? "取证工具" : label(event.tool);
    if (event.stage === "EXPERT" && event.agent) return label(event.agent) + "专家";
    if (event.stage === "BATCH" && event.batchId) return event.batchId;
    return label(event.stage);
}
function selectNode(node, view) {
    state.selectedNode = node.id;
    renderProcess();
    if (view) {
        [...$("panel-content").querySelectorAll("[data-node]")]
            .find(control => control.dataset.node === node.id && control.dataset.view === view)
            ?.focus({preventScroll: true});
    }
    $("node-detail")?.scrollIntoView({block: "nearest"});
}
function nodeButton(node, view, css) {
    const control = button(nodeTitle(node.event), css, () => selectNode(node, view));
    control.dataset.node = node.id;
    control.dataset.view = view;
    control.setAttribute("aria-pressed", String(state.selectedNode === node.id));
    control.setAttribute("aria-controls", "node-detail");
    return control;
}
function renderTopology(nodes) {
    const layout = section("执行拓扑");
    const groups = [
        ["任务", ["TASK"]],
        ["静态分析", ["STATIC_ANALYSIS"]],
        ["路由", ["ROUTING"]],
        ["并行检查", ["BATCH", "EXPERT"]]
    ];
    for (const [title, stage] of [["裁决", "ARBITRATION"], ["复核", "DIRECTED_REVIEW"],
        ["修复验证", "FIX_VALIDATION"]]) {
        if (nodes.some(node => node.event.stage === stage)) groups.push([title, [stage]]);
    }
    const flow = el("div", "topology");
    for (const [title, stages] of groups) {
        const group = el("div", "topology-stage");
        group.append(el("strong", "", title));
        const active = nodes.filter(node => stages.includes(node.event.stage));
        for (const node of active) {
            const control = nodeButton(node, "map", "map-node " + statusClass(node.event.state));
            control.append(el("i", "", ""));
            control.title = label(node.event.state);
            group.append(control);
        }
        if (!active.length) group.append(el("span", "muted", "暂无记录"));
        flow.append(group);
    }
    layout.append(flow);
    return layout;
}
function timeAt(value) {
    return value == null ? "—" : time.format(value);
}
function renderWaterfall(nodes, active) {
    const layout = section("时间瀑布");
    const times = nodes.flatMap(node => [node.queuedAt, node.start, node.end]).filter(Number.isFinite);
    const start = times.reduce((min, value) => Math.min(min, value), Infinity);
    const end = times.reduce((max, value) => Math.max(max, value), -Infinity);
    const span = Math.max(1, end - start);
    const header = el("div", "waterfall-head");
    const scale = el("div", "time-scale");
    scale.append(el("span", "", timeAt(start)), el("span", "", timeAt(end)));
    header.append(el("strong", "", "执行节点"), scale);
    layout.append(header);
    const hiddenStages = new Set(["TOOL", "MODEL"]);
    const nodesById = new Map(nodes.map(node => [node.id, node]));
    const controlsByParent = new Map();
    const orphaned = [];
    for (const node of nodes) {
        if (!hiddenStages.has(node.event.stage)) continue;
        const group = controlsByParent.get(node.parent) || [];
        group.push(node);
        controlsByParent.set(node.parent, group);
        if (!nodesById.has(node.parent)) orphaned.push(node);
    }
    function row(node, depth) {
        const control = nodeButton(node, "time", "waterfall-row");
        control.style.setProperty("--depth", Math.min(3, depth));
        const name = el("span", "waterfall-name", control.textContent);
        control.replaceChildren(name);
        const track = el("span", "time-track");
        const nodeStart = node.queuedAt ?? node.start ?? node.end;
        if (nodeStart !== null && Number.isFinite(start)) {
            const nodeEnd = node.end ?? (active ? end : node.start ?? nodeStart);
            const startPercent = (nodeStart - start) / span * 100;
            const widthPercent = Math.max(0, nodeEnd - nodeStart) / span * 100;
            const bar = el("span", "time-bar " + statusClass(node.event.state));
            bar.style.setProperty("--start", Math.min(99, startPercent) + "%");
            bar.style.setProperty("--duration", widthPercent + "%");
            bar.title = "从 " + timeAt(nodeStart) + " 到 " + timeAt(nodeEnd);
            track.append(bar);
        }
        track.append(el("span", "time-status", label(node.event.state)));
        control.title = nodeTitle(node.event) + " · " + label(node.event.state);
        control.append(track);
        return control;
    }
    function appendCalls(parent, children, depth) {
        const details = el("details", "call-group");
        details.open = state.expanded.has(parent);
        const summary = el("summary", "", "模型与工具调用");
        summary.append(el("span", "count", children.length));
        summary.addEventListener("click", () => {
            if (details.open) state.expanded.delete(parent);
            else state.expanded.add(parent);
        });
        details.append(summary);
        for (const child of children) details.append(row(child, depth));
        details.addEventListener("toggle", () => {
            if (!details.isConnected) return;
            if (details.open) state.expanded.add(parent);
            else state.expanded.delete(parent);
        });
        layout.append(details);
    }
    function depthOf(node) {
        let depth = 0;
        while (node.parent && nodesById.has(node.parent) && depth < 3) {
            node = nodesById.get(node.parent);
            depth++;
        }
        return depth;
    }
    for (const node of nodes) {
        if (hiddenStages.has(node.event.stage)) continue;
        const depth = depthOf(node);
        layout.append(row(node, depth));
        const calls = controlsByParent.get(node.id);
        if (calls) appendCalls(node.id, calls, depth + 1);
    }
    if (orphaned.length) appendCalls("unattached", orphaned, 0);
    return layout;
}
function nodeDetails(node) {
    const body = section("节点详情");
    body.id = "node-detail";
    if (!node) {
        body.append(el("p", "section-empty", "选择拓扑或瀑布图中的节点查看详情。"));
        return body;
    }
    const {event} = node;
    const title = el("div", "node-title");
    title.append(el("strong", "", nodeTitle(event)), badge(event.state));
    body.append(title);
    const meta = el("p", "muted");
    const timing = [];
    if (node.queuedAt !== null) {
        timing.push("排队 " + timeAt(node.queuedAt));
        if (node.start !== null) timing.push("等待 " + seconds(Math.max(0, node.start - node.queuedAt)));
    }
    if (node.start !== null) timing.push("开始 " + timeAt(node.start));
    if (node.end !== null && node.start !== null) {
        timing.push("耗时 " + seconds(Math.max(0, node.end - node.start)));
    }
    if (event.batchId) timing.push(event.batchId);
    if (timing.length) {
        meta.textContent = timing.join(" · ");
        body.append(meta);
    }
    const usage = [...node.events].reverse().find(item => item.usage)?.usage;
    if (usage) body.append(el("p", "muted", "Token · 输入 " + fmt.format(usage.inputTokens) +
        " · 输出 " + fmt.format(usage.outputTokens)));
    const associated = event.stage === "EXPERT" && list(state.task?.report?.checks).filter(check =>
        check.batchId === event.batchId && check.agent === event.agent);
    if (associated?.length) {
        const paths = new Set(associated.flatMap(check => list(check.targetPaths)));
        const opinions = list(state.task.report.findings).filter(item =>
            item.agent === event.agent && paths.has(item.primary.path));
        if (opinions.length) {
            const {box, body: items} = disclosure("专家意见", opinions.length);
            for (const opinion of opinions) {
                const row = el("div", "detail-row");
                row.append(el("strong", "", opinion.title), locationButton(opinion.primary));
                items.append(row);
            }
            body.append(box);
        }
    }
    for (const step of node.events) {
        const detail = el("div", "event-detail");
        detail.append(el("strong", "", "#" + step.sequence + " · " + label(step.state)),
            el("p", "", step.summary));
        if (step.parameterSummary) detail.append(field("参数摘要", step.parameterSummary));
        if (step.resultSummary) detail.append(field("结果摘要", step.resultSummary));
        if (step.progress) detail.append(el("p", "muted", "队列位置 " + step.progress.queuePosition +
            " · 已等待 " + seconds(step.progress.waitedMillis)));
        body.append(detail);
    }
    return body;
}
function renderProcess() {
    if (state.panel !== "process") return;
    const container = $("panel-content");
    const nodes = core.executionNodes(state.events);
    const savedFocus = document.activeElement?.dataset;
    if (!nodes.length) {
        const message = state.task ? "任务事件到达后将显示节点和耗时。" : "提交审查后，可跟踪专家检查和取证。";
        container.replaceChildren(emptyState(state.task ? "正在等待执行事件" : "暂无执行过程", message, "⌁"));
        return;
    }
    const heading = el("div", "panel-heading");
    heading.append(el("h2", "", "执行过程"), el("p", "", state.events.size + " 条事件"));
    const selected = nodes.find(node => node.id === state.selectedNode);
    container.replaceChildren(heading, renderTopology(nodes),
        renderWaterfall(nodes, !core.terminal.has(state.task?.status)), nodeDetails(selected));
    if (savedFocus?.node) {
        [...container.querySelectorAll("[data-node]")].find(control =>
            control.dataset.node === savedFocus.node && control.dataset.view === savedFocus.view)?.focus({preventScroll: true});
    }
}
function renderProcessSoon() {
    if (state.clockFrame) return;
    state.clockFrame = requestAnimationFrame(() => {
        state.clockFrame = 0;
        renderProcess();
    });
}
function renderLogs(container) {
    if (!state.task) {
        container.append(emptyState("暂无任务日志", "提交审查后，可读取当前会话的任务日志。", "›_"));
        return;
    }
    const heading = el("div", "panel-heading");
    const title = el("div");
    title.append(el("h2", "", "任务日志"), el("p", "", "任务 " + state.task.taskId.slice(0, 8)));
    const refresh = button(state.logsPending ? "正在读取…" : "刷新日志", "plain small", fetchLogs);
    refresh.disabled = state.logsPending;
    heading.append(title, refresh);
    container.append(heading);
    if (state.logsError) container.append(el("p", "section-empty", state.logsError));
    if (state.logs?.length) {
        const output = el("pre", "log-output", state.logs.join("\n"));
        output.tabIndex = 0;
        output.setAttribute("aria-label", "脱敏任务日志");
        container.append(output);
    } else if (!state.logsError) {
        container.append(el("p", "section-empty", state.logsPending ? "正在加载日志。" : "当前没有可读取的记录。"));
    }
}
async function fetchLogs() {
    const id = state.task?.taskId;
    if (!id || state.logsPending) return;
    state.logsPending = true;
    state.logsError = "";
    if (state.panel === "logs") renderPanel();
    try {
        const payload = await api(taskPath(id) + "/logs");
        if (state.task?.taskId === id) state.logs = list(payload.lines);
    } catch (error) {
        if (state.task?.taskId === id) state.logsError = error.message;
    } finally {
        if (state.task?.taskId === id) {
            state.logsPending = false;
            if (state.panel === "logs") renderPanel();
        }
    }
}
function renderPanel() {
    for (const control of document.querySelectorAll("[data-panel]")) {
        const active = state.panel === control.dataset.panel;
        control.classList.toggle("active", active);
        control.setAttribute("aria-pressed", String(active));
    }
    if (state.panel === "process") {
        renderProcess();
        return;
    }
    const container = $("panel-content");
    container.replaceChildren();
    if (state.panel === "logs") renderLogs(container);
    else renderReport(container);
}
function setPanel(panel) {
    state.panel = panel;
    $("panel-content").scrollTop = 0;
    renderPanel();
    if (panel === "logs" && state.task && state.logs === null) fetchLogs();
}

function showFileError(message) {
    $("file-error").textContent = message;
    $("file-error").hidden = !message;
}
function newFile(event) {
    event.preventDefault();
    try {
        const path = core.normalizePath($("file-path").value.trim());
        if (state.files.some(file => file.path === path)) throw new Error("该路径已存在。");
        state.files.push({path, role: "TARGET", content: ""});
        state.active = path;
        state.focus = null;
        reveal(path);
        $("file-dialog").close();
        editChanged(true);
        $("code").focus();
    } catch (error) {
        showFileError(error.message);
    }
}
async function importFiles(input) {
    const incoming = [...input.files];
    input.value = "";
    const imported = [];
    let skipped = 0;
    for (const file of incoming) {
        if (!file.name.endsWith(".java")) continue;
        try {
            const path = core.normalizePath(file.webkitRelativePath || file.name);
            imported.push({path, role: "TARGET", content: await file.text()});
        } catch {
            skipped++;
        }
    }
    if (state.snapshotMode !== "editing" || state.restoring) {
        notice("请返回编辑区后重新导入。", "warning");
        return;
    }
    const paths = new Set(state.files.map(file => file.path));
    const additions = imported.filter(file => {
        if (paths.has(file.path)) {
            skipped++;
            return false;
        }
        paths.add(file.path);
        return true;
    });
    if (!additions.length) {
        notice(skipped ? "未导入文件。请检查路径是否有效或已存在。" : "未找到 Java 文件。", "warning");
        return;
    }
    state.files.push(...additions);
    state.active = additions[0].path;
    state.focus = null;
    reveal(state.active);
    editChanged(true);
    notice("已导入 " + additions.length + " 个 Java 文件。" + (skipped ? " 已跳过 " + skipped + " 个文件。" : ""));
}
async function authorize(event) {
    event.preventDefault();
    const form = $("auth-form");
    const submit = form.querySelector("button[type=submit]");
    const error = $("auth-error");
    submit.disabled = true;
    error.hidden = true;
    try {
        await api("/api/v1/session", {method: "POST", body: {password: $("password").value}});
        $("password").value = "";
        $("auth-dialog").close();
        $("authorize").hidden = true;
        await checkHealth();
        if (!state.task) await restoreSaved();
        else refreshTask();
    } catch (failure) {
        error.textContent = failure.message;
        error.hidden = false;
    } finally {
        submit.disabled = false;
    }
}
function initialize() {
    $("submit").addEventListener("click", submitReview);
    $("cancel").addEventListener("click", cancelReview);
    $("refresh-task").addEventListener("click", () => refreshTask({manual: true}));
    $("load-example").addEventListener("click", () => {
        if (!core.filesEqual(state.files, sample)) {
            if (state.files.length && !window.confirm("载入示例将替换编辑区文件。继续载入？")) return;
            state.files = core.cloneFiles(sample);
            editChanged(true);
        }
        setVersion("editing", sample[0].path);
        notice("已载入示例。");
    });
    $("editing").addEventListener("click", () => setVersion("editing"));
    $("snapshot").addEventListener("click", () => setVersion("snapshot"));
    $("view-snapshot").addEventListener("click", () => setVersion("snapshot"));
    $("diff-tab").addEventListener("click", showDiff);
    $("role").addEventListener("change", () => {
        if (state.snapshotMode !== "editing" || !currentFile()) return;
        currentFile().role = $("role").value;
        editChanged(true);
    });
    $("remove-file").addEventListener("click", () => {
        if (state.snapshotMode !== "editing" || !currentFile()) return;
        state.files = state.files.filter(file => file.path !== state.active);
        state.focus = null;
        editChanged(true);
    });
    $("toggle-tree").addEventListener("click", () => {
        const hidden = $("tree").hidden;
        $("tree").hidden = !hidden;
        $("explorer").classList.toggle("folded", !hidden);
        $("toggle-tree").setAttribute("aria-expanded", String(hidden));
        $("toggle-tree").setAttribute("aria-label", hidden ? "折叠文件树" : "展开文件树");
    });
    $("new-file").addEventListener("click", () => {
        $("file-path").value = "";
        showFileError("");
        $("file-dialog").showModal();
    });
    $("close-file").addEventListener("click", () => $("file-dialog").close());
    $("file-form").addEventListener("submit", newFile);
    for (const [buttonId, inputId] of [["open-files", "file-input"], ["open-folder", "folder-input"]]) {
        $(buttonId).addEventListener("click", () => $(inputId).click());
        $(inputId).addEventListener("change", () => importFiles($(inputId)));
    }
    const code = $("code");
    code.addEventListener("input", () => {
        const file = currentFile();
        if (code.readOnly || !file) return;
        const entered = code.value;
        if (core.lines(file.content).join("\n") === entered) return;
        file.content = core.editedContent(file.content, entered);
        state.focus = null;
        scheduleHighlight();
        editChanged();
    });
    code.addEventListener("scroll", syncScroll);
    for (const event of ["select", "pointerup", "keyup"]) code.addEventListener(event, updateCursor);
    for (const control of document.querySelectorAll("[data-panel]")) {
        control.addEventListener("click", () => setPanel(control.dataset.panel));
    }
    $("authorize").addEventListener("click", () => {
        $("auth-error").hidden = true;
        $("auth-dialog").showModal();
    });
    $("close-auth").addEventListener("click", () => $("auth-dialog").close());
    $("auth-form").addEventListener("submit", authorize);
    $("close-apply").addEventListener("click", () => $("apply-dialog").close());
    $("apply-form").addEventListener("submit", applyFixes);
    renderTask();
    renderTree();
    renderSource();
    renderPanel();
    checkHealth();
    restoreSaved();
}

if (typeof document !== "undefined") initialize();
