(function (root) {
    "use strict";

    function normalizePath(path) {
        const normalized = String(path).replace(/\\/g, "/");
        if (!normalized.endsWith(".java") || normalized.length > 512 || normalized.split("/").some(segment =>
            !segment.trim() || segment === "." || segment === ".." || /[\x00-\x1f\x7f-\x9f<>:"|?*]/.test(segment))) {
            throw new Error("请输入有效的 Java 文件相对路径，例如 src/Example.java。");
        }
        return normalized;
    }

    function cloneFiles(files) {
        return files.map(({path, role, content}) => ({path, role, content}));
    }

    function freezeFiles(files) {
        return Object.freeze(cloneFiles(files).map(Object.freeze));
    }

    function filesEqual(left, right) {
        if (!left || !right || left.length !== right.length) return false;
        const byPath = new Map(right.map(file => [file.path, file]));
        return left.every(({path, role, content}) => {
            const other = byPath.get(path);
            return other?.role === role && other.content === content;
        });
    }

    function overlaps(replacements) {
        const byPath = new Map();
        for (const {location, id} of replacements) {
            if (!location) continue;
            const ranges = byPath.get(location.path) || [];
            ranges.push({...location, id});
            byPath.set(location.path, ranges);
        }
        const collisions = [];
        for (const ranges of byPath.values()) {
            ranges.sort((a, b) => a.startLine - b.startLine);
            for (let i = 0; i < ranges.length; i++) {
                for (let j = i + 1; j < ranges.length && ranges[j].startLine <= ranges[i].endLine; j++) {
                    collisions.push([ranges[i], ranges[j]]);
                }
            }
        }
        return collisions;
    }

    function applyPreview(files, snapshot, version, preview) {
        if (!filesEqual(files, snapshot)) throw new Error("编辑区已更新，请重新审查后再应用修复。");
        if (preview?.status !== "VERIFIED" || preview.sourceVersion !== version || !preview.changes?.length) {
            throw new Error("当前预览尚未通过本次快照的静态验证。");
        }
        const byPath = new Map(files.map(file => [file.path, file]));
        const changes = new Map();
        for (const {path, before, after} of preview.changes) {
            const current = byPath.get(path);
            if (!current || current.role !== "TARGET" || changes.has(path) || current.content !== before || typeof after !== "string") {
                throw new Error("修复预览与提交快照不一致，请重新审查。");
            }
            changes.set(path, after);
        }
        return files.map(file => changes.has(file.path) ? {...file, content: changes.get(file.path)} : {...file});
    }

    const terminal = new Set(["COMPLETED", "PARTIAL", "FAILED", "CANCELLED"]);

    function acceptEvent(events, taskId, event) {
        if (event?.taskId !== taskId || !Number.isSafeInteger(event.sequence) || event.sequence < 1 ||
            typeof event.nodeId !== "string" || events.has(event.sequence)) return false;
        events.set(event.sequence, event);
        return true;
    }

    function executionNodes(events) {
        const nodes = new Map();
        for (const event of [...events.values()].sort((a, b) => a.sequence - b.sequence)) {
            let node = nodes.get(event.nodeId);
            if (!node) {
                node = {id: event.nodeId, parent: event.parentNodeId, events: [], queuedAt: null, start: null, end: null};
                nodes.set(node.id, node);
            }
            node.event = event;
            node.events.push(event);
            const time = Date.parse(event.timestamp);
            if (Number.isFinite(time)) {
                if (event.state === "QUEUED") node.queuedAt ??= time;
                else if (event.state === "STARTED") node.start ??= time;
                else {
                    node.start ??= node.queuedAt === null ? time : null;
                    node.end = time;
                }
            }
        }
        return [...nodes.values()];
    }

    function lines(content) {
        return content.split(/\r\n|\n|\r/);
    }

    function editedContent(previous, entered) {
        const endings = previous.match(/\r\n|\n|\r/g);
        if (!endings || endings[0] === "\n" || endings.some(ending => ending !== endings[0])) return entered;
        return entered.replaceAll("\n", endings[0]);
    }

    function diff(before, after) {
        const a = lines(before), b = lines(after), rows = [];
        let start = 0;
        while (start < a.length && start < b.length && a[start] === b[start]) start++;
        let aEnd = a.length, bEnd = b.length;
        while (aEnd > start && bEnd > start && a[aEnd - 1] === b[bEnd - 1]) {
            aEnd--;
            bEnd--;
        }
        const row = (kind, oldIndex, newIndex, text) => rows.push({
            kind, oldLine: oldIndex === null ? null : oldIndex + 1,
            newLine: newIndex === null ? null : newIndex + 1, text
        });
        for (let i = 0; i < start; i++) row("same", i, i, a[i]);

        const oldCount = aEnd - start, newCount = bEnd - start, stride = newCount + 1;
        if (oldCount * newCount <= 260000) {
            const lengths = new Uint32Array((oldCount + 1) * stride);
            for (let i = oldCount - 1; i >= 0; i--) {
                for (let j = newCount - 1; j >= 0; j--) {
                    lengths[i * stride + j] = a[start + i] === b[start + j]
                        ? 1 + lengths[(i + 1) * stride + j + 1]
                        : Math.max(lengths[(i + 1) * stride + j], lengths[i * stride + j + 1]);
                }
            }
            let i = 0, j = 0;
            while (i < oldCount || j < newCount) {
                if (i < oldCount && j < newCount && a[start + i] === b[start + j]) {
                    row("same", start + i, start + j, a[start + i]);
                    i++;
                    j++;
                } else if (i < oldCount && (j === newCount || lengths[(i + 1) * stride + j] >= lengths[i * stride + j + 1])) {
                    row("remove", start + i, null, a[start + i]);
                    i++;
                } else {
                    row("add", null, start + j, b[start + j]);
                    j++;
                }
            }
        } else {
            for (let i = start; i < aEnd; i++) row("remove", i, null, a[i]);
            for (let j = start; j < bEnd; j++) row("add", null, j, b[j]);
        }
        for (let i = aEnd, j = bEnd; i < a.length; i++, j++) row("same", i, j, a[i]);
        return rows;
    }

    const api = {normalizePath, cloneFiles, freezeFiles, filesEqual, overlaps, applyPreview,
        terminal, acceptEvent, executionNodes, lines, editedContent, diff};
    if (typeof module === "object" && module.exports) module.exports = api;
    else root.ReviewCore = api;
}(globalThis));
