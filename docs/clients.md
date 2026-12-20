# IDEA 和 GitHub 接入

## IntelliJ IDEA 当前文件

先按 [运行指南](../README.md) 启动本地服务。确保工具使用同一 `REVIEW_PORT`，默认 8080。保存 UTF-8 的 Java 文件后，在 Settings → Tools → External Tools 添加工具。对照 [JetBrains 输出过滤器说明](https://www.jetbrains.com/help/idea/settings-tools-external-tools.html) 配置。

| 字段 | 值 |
| --- | --- |
| Name | Java Review |
| Program | 本机 JDK 21 的 java.exe 绝对路径 |
| Arguments | `-Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -jar "E:\impfile\imp\JAVA\Assignment\build\java-review.jar" ide "$FilePath$"` |
| Working directory | `$ProjectFileDir$` |
| Output filters | `$FILE_PATH$:$LINE$:$COLUMN$.*` |

换机器后修改 JAR 路径。启用 Console，打开 Java 文件后按 `Ctrl+Shift+A` 搜索并运行 `Java Review`，或从 Tools → External Tools 进入。

在运行控制台查看提交提示和任务 ID。客户端轮询到排队或审查状态时会打印进度，状态不变时约每 5 秒更新一次。等到末尾出现 `status=` 和 `gate=` 再判断结果，无需重复提交。点击诊断中的绝对路径和行号可跳转到源码，列固定为 1。若审查失败，可在服务的审计日志中按任务 ID 查找原因。

命令行等价测试为 `java -jar build/java-review.jar ide examples/cases/Metrics.java`。服务收到文件名和全文，机器绝对路径保留在本地。IDE 客户端使用独立 Bearer 凭据，浏览器无法凭任务 ID 打开 IDE 任务。

## GitHub PR

[工作流模板](../examples/github/java-review.yml) 供被审仓库的维护者安装。它会把 PR 的 Java 源码和差异提交给配置的模型，并在 PR 写入意见及提交状态。仅在已获授权、允许向模型发送相关源码的仓库中启用。

1. 从审过的固定版本构建可信 JAR，独立发布。将固定版本 HTTPS 下载地址填入仓库变量 `REVIEW_JAR_URL`，将 `(Get-FileHash build/java-review.jar).Hash.ToLowerInvariant()` 填入 `REVIEW_JAR_SHA256`。模板使用公开可下载的发布地址。
2. 在被审仓库设置变量 `REVIEW_MODEL` 和 Secret `DEEPSEEK_API_KEY`。复制模板到默认分支 `.github/workflows/java-review.yml`。给工作流开放读取内容、写 PR 意见及提交状态的权限，按需将 `java-review` 设为必需状态。建议限制可触发审查的仓库与参与者，避免不受控调用费用。
3. 工作流按 [GitHub 事件规则](https://docs.github.com/en/actions/reference/workflows-and-actions/events-that-trigger-workflows#pull_request_target) 使用基准分支的定义。Runner 校验下载的 JAR，从中提取受信脚本。Git 裸库只取对象和差异，不检出或执行 PR 内容。脚本按事件提交 SHA 读取合并基点至 PR 头的 Java 变化。新增或修改的文件提交全文，重命名按删除和新增处理，已删除文件没有可审查的目标。必要时在可信调用中反复传入 `--context src/Helper.java` 添加参考文件。
4. 只有证据能联系到变更且影响为 INTRODUCED 或 WORSENED 的意见进入正式报告。新增行使用 [PR Review 接口](https://docs.github.com/en/rest/pulls/reviews#create-a-review-for-a-pull-request) 发布行评，其余进入总结。若 GitHub 以 422 拒绝行定位，脚本尝试将意见合并到总结。发布前再次比较 PR 头。超出提交预算、模型关键检查失败或集成错误都会阻断。没有可审 Java 目标时跳过审查。
5. 在获准的演示仓库提交已知问题，检查状态、行评、历史问题排除，再向同一 PR 推送修复提交复查。详见[实测记录](verification.md)。

私有演示仓库使用 [JavaCICDLab 的工作流](https://github.com/Saguraaa/JavaCICDLab/blob/25f89b6579b83197aff19f4aec032534ac0ebc96/.github/workflows/java-review.yml)。它仅处理仓库所有者在同一仓库发起并触发的、目标为 main 的 PR。Runner 通过临时的 `GITHUB_TOKEN` 下载同仓库私有 Release `reviewer-de9a801`，再按工作流内固定的 SHA-256 校验。因此该演示无需配置公开下载地址。升级审查器时应同时更新发布标签和哈希。演示将 `REVIEW_GATE_BLOCK_AT` 设为 `MEDIUM`，原项目默认仍为 `CRITICAL`。

### 从失败通知定位问题

点开通知对应的 Actions 运行，在 **Summary** 中查看审查结论、阻断数量、原因和修复建议。点击文件行号打开被审提交的代码，后续修复不会改变链接指向。**Annotations** 优先标注严重程度最高的 10 条问题。若服务启动、JAR 校验或取数失败，摘要会提示应检查的流程步骤。若没有可审 Java 改动，摘要说明跳过原因。

在摘要末尾或 **Artifacts** 区域下载 `java-review-pr-…` 压缩包。门禁阻断也保留 7 天。包内的 `review.md` 适合直接阅读，`review.json` 是完整结构化报告，可能包含代码片段和修复内容，应按仓库代码的权限管理。模板仅上传这两个文件。已有工作流需同时升级受信 JAR 和模板，旧运行不会补写摘要。

本地仅生成反馈时，在存在两个提交的仓库执行以下命令。需先启动同一台机器上的审查服务。省略 `--publish` 不会向 GitHub 写入数据，结果为当前目录的 `review-feedback.json`。

```text
python -I <脚本路径>/review_pr.py <base的40位SHA> <head的40位SHA> --jar <路径>/java-review.jar
java -jar build/java-review.jar review examples/review-request.json build/report.json
```

第二条是同步 JSON 入口，输出路径必须尚不存在。两种 Java CLI 均只连接回环服务。退出码 0 表示放行或警告放行，1 表示阻断，2 表示客户端输入、通信或运行错误。
