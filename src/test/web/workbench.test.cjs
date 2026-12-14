"use strict";

const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");
const core = require("../../main/resources/web/core.js");
const events = require("../../../examples/review-events.json");

const app = fs.readFileSync(path.join(__dirname, "../../main/resources/web/app.js"), "utf8");
const file = {path: "Example.java", role: "TARGET", content: "return 1;"};
const fix = {id: "fix-1", fix: {status: "VERIFIED", replacement: {
    location: {path: file.path, startLine: 1, endLine: 1}, content: "return 2;"
}}};
const task = {taskId: events[0].taskId, status: "COMPLETED", sourceVersion: "v1",
    report: {sourceVersion: "v1", findings: [fix]}};
const preview = {status: "VERIFIED", sourceVersion: task.sourceVersion,
    changes: [{path: file.path, before: file.content, after: "return 2;"}]};

function workbench(extra = {}) {
    const stale = {hidden: true};
    const apply = {close() {}};
    const nodes = {stale, "apply-dialog": apply, submit: {disabled: false}, "diff-tab": {hidden: true}};
    const updates = [];
    const context = vm.createContext({ReviewCore: core, file, task, preview, updates, ...extra});
    const run = code => vm.runInContext(code, context, {filename: "workbench-test"});
    vm.runInContext(app, context, {filename: "app.js"});
    context.document = {getElementById: id => nodes[id]};
    run(`
        state.files = core.cloneFiles([file]);
        renderTask = () => { $("stale").hidden = !isOld(); };
        notice = message => updates.push(message);
        renderPanel = () => {};
        updateFixControls = () => {};
        renderProcessSoon = () => {};
        showDiff = () => { state.snapshotMode = "diff"; };
        setVersion = mode => { state.snapshotMode = mode; };
    `);
    return {run, updates};
}

function pending() {
    let resolve;
    const promise = new Promise(done => { resolve = done; });
    return {promise, resolve};
}

test("a delayed submission keeps the captured version when the editor changes", async () => {
    const response = pending();
    const requests = [];
    const {run} = workbench({request: (url, options) => {
        requests.push({url, options});
        return response.promise;
    }});
    run(`
        api = request;
        clearTaskData = () => {};
        remember = () => {};
        setPanel = () => {};
        connectEvents = () => {};
        refreshTask = () => {};
    `);
    const inbox = run("submitReview()");
    run('state.files[0].content = "return 3;";');
    assert.equal(requests[0].url, "/api/v1/reviews");
    assert.equal(requests[0].options.body.files[0].content, file.content);
    response.resolve({taskId: task.taskId, status: "QUEUED", sourceVersion: "v1"});
    await inbox;
    assert.equal(run("state.snapshot[0].content"), file.content);
    assert.equal(run("state.files[0].content"), "return 3;");
    assert.equal(run("isOld()"), true);
});

test("an editor change invalidates an outstanding preview, even if the text is restored", async () => {
    const response = pending();
    let requests = 0;
    const {run} = workbench({request: () => {
        requests++;
        return response.promise;
    }});
    run(`
        state.task = task;
        state.snapshot = core.freezeFiles(state.files);
        setSelection(new Set(["fix-1"]));
        api = request;
    `);
    const inbox = run("requestPreview()");
    assert.equal(requests, 1);
    assert.equal(run("state.validation"), true);
    run(`
        state.files[0].content = "return 3;";
        editChanged();
        state.files[0].content = file.content;
        editChanged();
    `);
    response.resolve(preview);
    await inbox;
    assert.equal(run("isOld()"), false);
    assert.equal(run("state.preview"), null);
    assert.equal(run("state.selection.size"), 0);
    assert.equal(run("canApply()"), false);
});

test("applying a verified batch preserves its submitted version and supports whole-batch undo", () => {
    const {run, updates} = workbench();
    run(`
        state.task = task;
        state.snapshot = core.freezeFiles(state.files);
        setSelection(new Set(["fix-1"]));
        state.preview = preview;
        applyFixes({preventDefault() {}});
    `);
    assert.equal(run("state.files[0].content"), "return 2;");
    assert.equal(run("state.snapshot[0].content"), file.content);
    assert.equal(run("isOld()"), true);
    assert.equal(run("canPreview()"), false);
    run("undoFixes()");
    assert.equal(run("state.files[0].content"), file.content);
    assert.equal(run("canPreview()"), true);
    assert.equal(run("canApply()"), false);
    assert.match(updates.at(-1), /撤销整批/);
});

test("the event stream ignores replaced connections, replay duplicates, and messages for other tasks", () => {
    const streams = [];
    class EventSource {
        constructor(url) {
            this.url = url;
            this.closed = false;
            streams.push(this);
        }
        close() { this.closed = true; }
    }
    const {run, updates} = workbench({EventSource});
    run(`
        refreshTask = () => updates.push("refresh");
        state.task = {...task, status: "RUNNING"};
        connectEvents(task.taskId);
        connectEvents(task.taskId);
    `);
    const send = (stream, event) => stream.onmessage({data: JSON.stringify(event)});
    assert.equal(streams[0].closed, true);
    assert.equal(streams[1].url, "/api/v1/reviews/" + task.taskId + "/events");
    send(streams[0], events[0]);
    send(streams[1], {...events[0], taskId: "another-task"});
    assert.equal(run("state.events.size"), 0);
    send(streams[1], events[1]);
    send(streams[1], events[1]);
    send(streams[1], events.at(-1));
    assert.equal(run("state.events.size"), 2);
    assert.deepEqual(updates, ["refresh"]);
    run("state.task.status = 'COMPLETED';");
    streams[1].onerror();
    assert.equal(streams[1].closed, true);
    assert.equal(run("state.link"), "closed");
});
