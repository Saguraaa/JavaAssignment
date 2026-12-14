// Optional browser regression. Run from the repository root with Playwright and a built JAR.
const { chromium } = require("playwright");
const { spawn, execFileSync } = require("node:child_process");
const { once } = require("node:events");
const fs = require("node:fs");
const path = require("node:path");
const assert = require("node:assert/strict");
const dir = "build/browser";
fs.mkdirSync(dir, {recursive:true});
execFileSync("javac", ["--release", "21", "-encoding", "UTF-8", "-cp", "build/java-review.jar",
    "-d", dir, ...["WorkbenchFixture", "LoopbackModel"].map(n => "src/test/java/review/acceptance/" + n + ".java")]);
const server = spawn("java", ["-cp", dir + path.delimiter + "build/java-review.jar", "review.acceptance.WorkbenchFixture"],
    {stdio: ["pipe", "pipe", "inherit"]});

async function test() {
    const [line] = await once(server.stdout, "data");
    const base = String(line).match(/http:\/\/127.0.0.1:\d+/)[0];
    const browser = await chromium.launch({channel: process.env.BROWSER_CHANNEL || "chrome", headless: true});
    try {
        const page = await browser.newPage({viewport: {width: 1440, height: 1024}, locale: "zh-CN"});
        page.setDefaultTimeout(8000);
        const errors = [];
        page.on("pageerror", e => errors.push(e.message));
        const shot = name => page.screenshot({path: dir + "/" + name + ".png", fullPage:true});
        const text = s => page.getByText(s, {exact: true}).first();
        const view = section => page.locator('[data-panel="' + section + '"]').click();
        await page.goto(base);
        await shot("editor");
        for (const [file, title] of [["Labels", "变量名缺少含义"], ["Join", "循环反复复制已拼接内容"],
                ["Positive", "本次审查未确认代码问题。"], ["Metrics", "平均值丢失小数部分"]]) {
            const data = {origin:"WEB", files:[{path:file+".java",
                content:fs.readFileSync("examples/cases/" + file + ".java","utf8")}]};
            const response = await page.request.post(base + "/api/v1/reviews", {data});
            assert.equal(response.status(), 202);
            await page.evaluate(id => sessionStorage.setItem("java-review-task", id), (await response.json()).taskId);
            await page.reload();
            await text(title).waitFor();
            await shot(file);
            console.log("PASS", file);
        }
        const created = page.waitForResponse(res => res.request().method() === "POST" &&
            res.url() === base + "/api/v1/reviews" && res.status() === 202);
        await page.locator("#submit").click();
        const nextId = (await (await created).json()).taskId;
        await page.locator("#task-info").filter({hasText:nextId.slice(0, 8)}).waitFor();
        await page.locator("#task-state").getByText("已完成").waitFor();
        await text("平均值丢失小数部分").waitFor();
        await view("process");
        await text("24 条事件").waitFor();
        await shot("events");
        await view("logs");
        await page.getByText(/threadId=/).first().waitFor();
        await shot("logs");
        await view("report");
        const code = page.locator("#code");
        const original = await code.inputValue();
        await code.fill(original + "// changed");
        await page.locator("#stale").waitFor();
        assert.ok(await text("单独预览").isDisabled());
        await code.fill(original);
        await text("单独预览").click();
        await text("应用修复").click();
        await text("应用到编辑区").waitFor();
        await shot("confirm");
        await text("继续查看").click();
        await shot("diff");
        await text("应用修复").click();
        await text("应用到编辑区").click();
        assert.match(await code.inputValue(), /\(double\) total/);
        await text("撤销整批").click();
        assert.equal(await code.inputValue(), original);
        await page.reload();
        await text("平均值丢失小数部分").waitFor();
        const batch = {origin:"WEB", files:[{path:"Metrics.java", content:original},
            {path:"OtherMetrics.java", content:original.replace("class Metrics", "class OtherMetrics")}]};
        const response = await page.request.post(base + "/api/v1/reviews", {data:batch});
        assert.equal(response.status(), 202);
        await page.evaluate(id => sessionStorage.setItem("java-review-task", id), (await response.json()).taskId);
        await page.reload();
        const fixes = page.locator("[data-finding]");
        await fixes.nth(1).waitFor();
        await fixes.first().check();
        await fixes.nth(1).check();
        await text("预览所选").click();
        await text("应用修复").waitFor();
        await shot("batch");
        await text("应用修复").click();
        await text("应用到编辑区").click();
        assert.match(await code.inputValue(), /\(double\) total/);
        await page.locator("#tree").getByText("OtherMetrics.java").click();
        assert.match(await code.inputValue(), /\(double\) total/);
        await text("撤销整批").click();
        assert.doesNotMatch(await code.inputValue(), /\(double\) total/);
        console.log("PASS two-file batch and undo");
        await page.setViewportSize({width:390, height:844});
        await shot("mobile");
        assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
        assert.deepEqual(errors, []);
        console.log("PASS browser submission, task recovery, logs, stale guard, diff, apply, undo, mobile layout");
    } finally {
        await browser.close();
    }
}
test().catch(e => {console.error(e); process.exitCode=1;}).finally(() => server.stdin.end());
