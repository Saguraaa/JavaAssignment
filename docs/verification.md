# 本地验收记录

2026-12-14，Windows，JDK 21.0.12。下列模型结果来自 `LoopbackModel` 或单元测试替身，网络、任务调度、javac、磁盘和浏览器交互为实际运行。替身会按预定样例返回意见，不代表 DeepSeek 的识别效果或服务延时。

| 项目 | 已核对结果 |
| --- | --- |
| Java | `java Build.java test` 通过 11 组测试。独立 JAR 自检通过。构建器使用 -ea 运行每组测试，运行期间清除模型与服务配置。 |
| 服务端 | 同会话 FIFO、跨会话轮转、队列容量和 429、SSE 断开后继续执行与断点重放、会话隔离、取消、到期、关停排空、非法输入 400 和 413。 |
| 诊断与修复 | 片段、独立方法、整文件、多文件引用、工具范围、换行映射、旧版本、交叠、单项成功但组合失败、跨文件调用失效。 |
| 模型与编排 | 请求及工具消息、超时、鉴权、限流、生成中断、取消、预算、路由降级、关键检查、去重、一次定向复核及 PR 影响判定。 |
| 审计 | 8 个生产线程各写 75 条，逐任务核对 600 条顺序与完整性。另测写盘故障、脱敏、缓存上限和关闭排空。 |
| 前端 | Node 24 通过 12 项测试。无头 Chrome 实际跑通提交、刷新恢复、日志、旧报告禁用、预览、确认、两文件批量应用及撤销。检查 1440 和 390 像素宽度。 |
| 接入 | CLI 子进程验证绝对路径及行号、成功与阻断退出码、GITHUB 请求的新增问题。Python 通过 2 组临时 Git 仓库及模拟反馈测试，工作流 YAML 可解析。 |

## 并发实测

`ReviewFlowTest` 使用两个 Cookie 存储并行提交，参考类名不同。2026-12-14 的一轮审计记录如下，时刻为 UTC，任务号仅展示前八位。此轮独立于工作台截图。两个任务均为 COMPLETED / WARN / ALLOW，互相读取状态、事件和日志均返回 404。

| taskId 前缀 | 请求线程 | 完成线程 | 开始 | 结束 | 耗时 |
| --- | ---: | ---: | --- | --- | ---: |
| 53ca35ce | 44 | 63 | 15:27:32.5977628 | 15:27:33.8765803 | 1278 ms |
| f877f587 | 46 | 64 | 15:27:32.5987618 | 15:27:33.8765803 | 1277 ms |

两任务重叠约 1.278 秒。替身共收到 6 次模型请求，同时在途峰值 2。首任务记录 24 个有序事件，包含读取第 3 行的工具调用。预览未增加调用次数。该样例每任务仅选 BUG，峰值来自不同用户任务。

## 2026-12-20 DeepSeek 响应解析复测

使用工作台内置的 OrderCalculator 和 DiscountPolicy 示例，调用 DeepSeek 官方接口的 `deepseek-flash`。仅在复测进程中设置 `REVIEW_MODEL_RETRIES=0`。定向测试预置两次 `readSource` 请求，由本地工具实际读取两个文件，再将包含工具结果的会话发给真实模型。完整测试直接运行 `AgentEngine`，由模型决定路由及工具调用。

| 轮次 | 真实请求 | 模型调用失败 | 定向 STYLE 完成 | 完整审查完成 |
| --- | ---: | ---: | ---: | ---: |
| 启用 JSON 输出与逐条校验 | 16 | 2 | 5/5 | 0/2，均为 PARTIAL |
| 加入行号与完整 JSON 示例 | 17 | 0 | 5/5 | 3/3 |
| 加强目标范围提示，单独校验可选替换 | 17 | 0 | 6/6 | 3/3 |

最后一轮的定向测试和完整审查各过滤 1 条主位置与证据位置不重叠的意见。3 次完整审查分别保留 5、8、7 条问题。上述统计限于该示例和本次模型输出。离线回归通过 12 组 Java、12 项 Node 和 2 项 Python 测试。

## 2026-12-20 GitHub PR 多 Agent 实测

在私有仓库 [JavaCICDLab 的 PR #1](https://github.com/Saguraaa/JavaCICDLab/pull/1) 使用 [Assignment 审查器 4f0cf3a](https://github.com/Saguraaa/JavaCICDLab/releases/tag/reviewer-4f0cf3a) 和 `deepseek-flash`。工作流从 main 读取配置，在 Runner 内启动服务。模型密钥由 Actions Secret 注入。普通 CI 负责测试并生成运费计算器 JAR，独立的 Agent 工作流审查 Java 变更，在 PR 头提交上写入 `java-review` 状态。

| PR 提交 | 普通 CI | Agent 审查 | 证据 |
| --- | --- | --- | --- |
| `a19c198` | [通过](https://github.com/Saguraaa/JavaCICDLab/actions/runs/50619652329) | [BLOCK](https://github.com/Saguraaa/JavaCICDLab/actions/runs/50619652385) | [第 20 行](https://github.com/Saguraaa/JavaCICDLab/pull/1#discussion_r4992732084) 把加收 12 元写成减去 12 元，得到负运费。 |
| `e03e5e2` | [通过](https://github.com/Saguraaa/JavaCICDLab/actions/runs/50619783874) | [BLOCK](https://github.com/Saguraaa/JavaCICDLab/actions/runs/50619780604) | 运费修正后，[新加的命令行参数判断](https://github.com/Saguraaa/JavaCICDLab/pull/1#discussion_r4992737967) 被评为 MEDIUM，达到演示阈值。 |
| `db472a6` | [通过](https://github.com/Saguraaa/JavaCICDLab/actions/runs/50619902211) | [ALLOW](https://github.com/Saguraaa/JavaCICDLab/actions/runs/50619900561) | 分离参数校验并补充边界测试。[复查总结](https://github.com/Saguraaa/JavaCICDLab/pull/1#pullrequestreview-6429942332) 为 COMPLETED / WARN / ALLOW，保留一条关于 CLI 职责划分的 LOW 意见。 |

三轮在同一个草稿 PR 中完成，后两轮由推送修复自动触发。阻断阈值始终为 MEDIUM。实测确认状态从 failure 变为 success。演示仓库 main 未开启分支保护，未强制限制合并。PR 保持未合并，未触发运费计算器的版本标签发布。链接仅对有该仓库访问权限的用户可见。

## GitHub Actions 失败原因展示复测

[PR #2](https://github.com/Saguraaa/JavaCICDLab/pull/2) 使用 [审查器 de9a801](https://github.com/Saguraaa/JavaCICDLab/releases/tag/reviewer-de9a801) 和相同的 MEDIUM 门槛。运行 Summary 显示门禁结论、问题位置、原因和修复建议，源码链接指向被审提交。新输出只适用于升级后的运行。

| 提交 | Actions 运行 | 核对结果 |
| --- | --- | --- |
| `889f2ac` | [阻断](https://github.com/Saguraaa/JavaCICDLab/actions/runs/50624459476) | 两条问题。Shipping.java 第 20 行的减法导致负运费，标注为 HIGH，另有一条 LOW。 |
| `9522792` | [阻断](https://github.com/Saguraaa/JavaCICDLab/actions/runs/50624558092) | 两条 MEDIUM 和一条 LOW。模型指出命令行和计费职责混合、测试依赖错误文案前缀。它把英文文案误称为中文，人工核对后仅采纳了关于文案依赖的判断。 |
| `b5431cc` | [放行](https://github.com/Saguraaa/JavaCICDLab/actions/runs/50624727818) | 独立 CLI、按异常类型断言后，剩余三条 LOW 和五条待核实意见。普通 CI 通过，提交状态 java-review 为 success。 |

三次均通过 GitHub API 核对了行号标注、提交状态和报告上传结果，实际下载并校验了压缩包的 SHA-256、Markdown 及 JSON 门禁结论。第三次使用升级后的上传组件，未再出现旧运行环境告警。仓库为私有，在线报告保留 7 天。离线回归通过 12 组 Java 和 5 项 Python 测试。

## 复现和待验收

按 [README](../README.md) 运行测试。审查平均值示例时用 5 和 2 说明整除丢失小数。风格示例 Labels 第 3 行变量名含义不清。性能示例 Join 第 4 行循环拼接字符串。Positive 为正常对照。多文件场景见 [请求样例](../examples/review-request.json)。

- **DeepSeek 工作台截图待补。** 已完成上述真实客户端和编排引擎测试。浏览器截图使用替身。提交报告前可在工作台用真实模型运行其他样例，核对任务 ID、返回意见、用量和日志并保存脱敏截图。
- **IDEA 待验证。** 已测等价 CLI 子进程。仍需在实际 External Tools 中点击诊断，确认文件与行号。
- **报告提交前。** 由本人复核内容、补个人资料及真实联调证据，按课程要求重命名报告，分开提交报告和源码压缩包。
