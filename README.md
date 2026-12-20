# 在线 Java 代码审查助手

使用 JDK 21 的 HTTP 服务和编译器，配合 DeepSeek 兼容接口审查 Java 片段、方法或多个文件。审查任务保存在内存，默认仅监听本机。服务不会运行提交的 Java 程序。

## 从源码运行

在项目根目录使用完整 JDK 21。Windows 若有多个 Java 版本，先用 `java -version` 和 `javac -version` 核对。构建不要求 Maven，优先读取本地 Maven 缓存，其次使用 `build/gson-2.13.2.jar`，缺少时从 Maven Central 下载并校验 SHA-256。首次离线构建需要预先准备该依赖。版本、校验值和构建逻辑见 [Build.java](Build.java)。

推荐直接编辑项目根目录的 `.env`。若文件不存在，复制 [.env.example](.env.example) 为 `.env`。在 `DEEPSEEK_API_KEY=` 和 `REVIEW_MODEL=` 后分别填写密钥与模型 ID，用 UTF-8 保存。从项目根目录启动服务，IDEA 运行配置的工作目录也设为项目根目录。

服务只从启动时的工作目录读取 `.env`，只识别上述两项，同名环境变量优先。其余选项（包括 `REVIEW_MODEL_URL`）仍通过系统环境变量设置。修改后重启服务即可。请勿把密钥填写到模板或分享 `.env`。

```powershell
java Build.java test
java -jar build/java-review.jar --self-check
java -jar build/java-review.jar serve
```

示例使用 PowerShell 7。只打包可执行 `java Build.java package`。独立分发的 JAR 已包含 Gson 和 Web 资源，运行时使用 JDK 21。打开 [本机工作台](http://127.0.0.1:8080/)，结束服务用 Ctrl+C。未设置模型或密钥时仍可启动，提交将明确失败，门禁阻断。服务启动后修改环境变量需重启。

1. 载入示例，或导入 [测试文件](examples/cases/)。将辅助类设为参考文件，至少保留一个审查目标。审查时会将目标、上下文、工具结果以及 PR 差异发给配置的模型服务，请只提交允许发送的内容。
2. 开始审查后切到执行过程，展开工具节点核对行号、耗时和 Token。刷新原标签页可用会话恢复已提交快照，未提交的编辑不会持久化。任务终止后默认保留 30 分钟。
3. 点击报告位置，在左侧核对原文。勾选通过静态验证的修复，预览合并 Diff，确认后应用到浏览器编辑区。可整批撤销。继续手动编辑会关闭撤销入口。编辑区不写回磁盘，采用修复后需自行保存文本。
4. 日志页只展示当前任务的近期记录。服务每次启动创建独立的 `logs/audit-*.txt`，以 taskId 查找完整审计。审计写盘失败时会发出警告，仍保留有界的内存记录。生产使用前应确定日志清理周期。

[配置表与契约](docs/contracts.md) · [HTTP 接口](docs/http.md) · [IDEA 和 GitHub 接入](docs/clients.md) · [验收记录](docs/verification.md) · [设计决策](docs/Assignment-Decisions.md)

默认并发上限为 8 个审查、32 个等待任务和 8 个模型请求。可用 `REVIEW_HOST=0.0.0.0` 配合 `REVIEW_PASSWORD` 开启局域网访问。非回环请求需要先验证共享密码。服务自身使用 HTTP，只在可信网络内使用。工具仅访问本次提交，静态分析禁用注解处理。缺少依赖时编译器无法建立完整类型信息，取证及静态验证均可能受限。

## 回归与交付

```powershell
java Build.java test
node --test src/test/web/*.test.cjs
python -B src/test/ci/test_review_pr.py -v
node src/test/browser/workbench.cjs
```

Java 测试使用回环 HTTP 替身并清除外部模型配置。测试会故意触发一次审计写盘失败。Node 测试使用 Node 24，Python 测试使用 Python 3 和 Git。最后一项是可选浏览器回归，要求能从 Node 解析 Playwright 且已安装 Chrome，亦可用 `BROWSER_CHANNEL=msedge`。浏览器截图在 `build/browser`。工作台替身只编入测试目录，不进入 JAR。

从已提交版本制作源码包使用 `git archive --format=zip -o build/Assignment-source.zip HEAD`。解压到空目录，重新运行构建及自检。课程源码包、Word 报告和可执行 JAR 分开保存。请勿将密钥、日志、第三方 JAR、IDE 缓存或构建目录加入源码包。
