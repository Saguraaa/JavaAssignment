"use strict";

const assert = require("node:assert/strict");
const test = require("node:test");
const core = require("../../main/resources/web/core.js");
const recordedEvents = require("../../../examples/review-events.json");

const first = {path: "src/First.java", content: "return 2 / n;\r\n", role: "TARGET"};
const second = {path: "src/Second.java", content: "return n + 2;\n", role: "TARGET"};
const reference = {path: "src/Reference.java", content: "class Reference {}", role: "CONTEXT"};
const snapshot = core.freezeFiles([first, second, reference]);
const version = "submitted-version";

function preview(overrides = {}) {
    return {
        status: "VERIFIED", sourceVersion: version,
        changes: [
            {path: first.path, before: first.content, after: "return 2.0 / n;\r\n"},
            {path: second.path, before: second.content, after: "return Math.addExact(n, 2);\n"}
        ],
        ...overrides
    };
}

test("understands relative Java paths and rejects ambiguous or escaping paths", () => {
    assert.equal(core.normalizePath("src\\Example.java"), "src/Example.java");
    assert.equal(core.normalizePath("src/资料/有空格 示例.java"), "src/资料/有空格 示例.java");
    for (const path of ["/A.java", "../A.java", "folder//A.java", "folder/./A.java",
        "C:\\A.java", "folder/ /A.java", "folder/A?.java", "folder/\u0001A.java", "x.JAVA", "x.txt"]) {
        assert.throws(() => core.normalizePath(path), /相对路径/);
    }
});

test("snapshots survive further edits and compare content and roles independently of ordering", () => {
    const draft = core.cloneFiles(snapshot);
    assert.ok(Object.isFrozen(snapshot) && snapshot.every(Object.isFrozen));
    assert.ok(core.filesEqual(draft.toReversed(), snapshot));
    draft[0].role = "CONTEXT";
    assert.ok(!core.filesEqual(draft, snapshot));
    draft[0].role = "TARGET";
    draft[0].content = "return 2 / n;\n";
    assert.ok(!core.filesEqual(draft, snapshot));
    assert.equal(snapshot[0].content, first.content);
    assert.ok(!core.filesEqual(draft.slice(0, 2), snapshot));
});

test("applies every change in a verified batch and preserves the pre-apply snapshot for undo", () => {
    const draft = core.cloneFiles(snapshot);
    const batch = preview();
    const undo = core.freezeFiles(draft);
    const updated = core.applyPreview(draft, snapshot, version, batch);
    assert.deepEqual(updated.map(file => file.content),
        [batch.changes[0].after, batch.changes[1].after, reference.content]);
    assert.deepEqual(draft, snapshot);
    assert.ok(!core.filesEqual(updated, snapshot));
    assert.ok(core.filesEqual(core.cloneFiles(undo), snapshot));
});

test("refuses an outdated, unverified, or inconsistent batch without changing any file", () => {
    const draft = core.cloneFiles(snapshot);
    assert.throws(() => core.applyPreview(draft, snapshot, "new-version", preview()), /静态验证/);
    assert.throws(() => core.applyPreview(draft, snapshot, version, preview({status: "REFERENCE_ONLY"})), /静态验证/);
    for (const adjustment of [
        {...preview().changes[1], before: "changed"},
        {...preview().changes[1], path: first.path, before: first.content},
        {path: reference.path, before: reference.content, after: "class Reference2 {}"}
    ]) {
        const batch = preview({changes: [preview().changes[0], adjustment]});
        assert.throws(() => core.applyPreview(draft, snapshot, version, batch), /不一致/);
        assert.deepEqual(draft, snapshot);
    }
    draft[1].content += "// edited";
    assert.throws(() => core.applyPreview(draft, snapshot, version, preview()), /编辑区已更新/);
    assert.equal(draft[0].content, first.content);
});

test("finds inclusive range overlaps only within each file", () => {
    const item = (id, path, startLine, endLine) => ({id, location: {path, startLine, endLine}});
    const replacements = [item("long", first.path, 2, 9), item("inside", first.path, 3, 4),
        item("boundary", first.path, 9, 14), item("next", first.path, 15, 16),
        item("reference", reference.path, 2, 16)];
    assert.deepEqual(core.overlaps(replacements).map(pair => pair.map(value => value.id)),
        [["long", "inside"], ["long", "boundary"]]);
});

test("replayed events ignore other tasks and duplicates and preserve timings and tool evidence", () => {
    const events = new Map();
    const id = recordedEvents[0].taskId;
    for (const event of recordedEvents.toReversed()) assert.ok(core.acceptEvent(events, id, event));
    assert.ok(!core.acceptEvent(events, id, recordedEvents[0]));
    assert.ok(!core.acceptEvent(events, "another-task", {...recordedEvents[0], sequence: 12}));
    assert.ok(!core.acceptEvent(events, id, {...recordedEvents[0], sequence: 0}));
    const [task, batch, expert, tool] = core.executionNodes(events);
    assert.equal(task.start - task.queuedAt, 500);
    assert.equal(task.end - task.start, 1900);
    assert.equal(batch.parent, task.id);
    assert.equal(expert.parent, batch.id);
    assert.equal(expert.event.usage.outputTokens, 176);
    assert.equal(tool.parent, expert.id);
    assert.equal(tool.end - tool.start, 100);
    assert.equal(tool.events[0].parameterSummary, "One target file, line 3");
    assert.equal(tool.event.resultSummary, "1 line returned");
});

test("preserves pending and cancelled queue states independently of execution", () => {
    const events = new Map([[1, recordedEvents[0]]]);
    const [pending] = core.executionNodes(events);
    assert.equal(pending.start, null);
    assert.equal(pending.end, null);
    const cancelled = {...recordedEvents[8], state: "CANCELLED"};
    events.set(cancelled.sequence, cancelled);
    const [finished] = core.executionNodes(events);
    assert.equal(finished.start, null);
    assert.equal(finished.end, Date.parse(cancelled.timestamp));
});

test("diff tracks before and after line numbers including a final empty source line", () => {
    const before = "class A {\r\n    int n = 0;\r\n    int obsolete = 2;\r\n}\r\n";
    const after = "class A {\n    int n = 1;\n}\n";
    assert.deepEqual(core.diff(before, after), [
        {kind: "same", oldLine: 1, newLine: 1, text: "class A {"},
        {kind: "remove", oldLine: 2, newLine: null, text: "    int n = 0;"},
        {kind: "remove", oldLine: 3, newLine: null, text: "    int obsolete = 2;"},
        {kind: "add", oldLine: null, newLine: 2, text: "    int n = 1;"},
        {kind: "same", oldLine: 4, newLine: 3, text: "}"},
        {kind: "same", oldLine: 5, newLine: 4, text: ""}
    ]);
    assert.equal(core.editedContent(before, after), after.replaceAll("\n", "\r\n"));
    assert.deepEqual(core.lines("one\rtwo\r\nthree\n"), ["one", "two", "three", ""]);
});
