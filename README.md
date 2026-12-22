# 在线 Java 代码审查助手

## 1. 如何运行

安装 **JDK 21**。在项目根目录编辑 `.env`，首次使用可从 [.env.example](.env.example) 复制。

```dotenv
DEEPSEEK_API_KEY=你的密钥
REVIEW_MODEL=你的模型ID
```

在项目根目录打包并启动服务。

```powershell
java Build.java package
java -jar build/java-review.jar serve
```

打开[本地工作台](http://127.0.0.1:8080/)，点击 **载入示例 → 开始审查**。按 `Ctrl+C` 停止服务。修改 `.env` 后重启服务，切勿提交密钥。

## 2. 如何在 IDEA 里使用 Java Review

按第 1 节启动服务并保持运行。Java Review 通过 IDEA 的[外部工具](https://www.jetbrains.com/help/idea/configuring-third-party-tools.html)接入，无需在 **Plugins** 中安装。

**首次配置**时按 `Ctrl+Alt+S`，进入 **Tools → External Tools**，点击 **+**。下表以 Windows 为例，请替换本机的 Java 和 JAR 路径，保留 `$FilePath$` 和 `$ProjectFileDir$`。

| 字段 | 值 |
| --- | --- |
| Name | `Java Review` |
| Program | `C:\Program Files\Java\jdk-21.0.12\bin\java.exe` |
| Arguments | `-Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -jar "E:\impfile\imp\JAVA\Assignment\build\java-review.jar" ide "$FilePath$"` |
| Working directory | `$ProjectFileDir$` |
| Output filters | `$FILE_PATH$:$LINE$:$COLUMN$.*` |

在 **Advanced Options** 勾选 **Open console for tool output**，点击 **OK → Apply**。

**审查当前文件**时，打开并保存 `.java` 文件，选择 **Tools → External Tools → Java Review**，或按 `Ctrl+Shift+A` 搜索并运行 `Java Review`。在控制台查看结果，点击问题行号跳转到源码。

## 3. 如何在自己的仓库接入

1. 将 `build/java-review.jar` 上传到固定版本的 GitHub Release。以下步骤使用公开的 HTTPS 下载直链。私有 Release 需按[私有仓库示例](docs/clients.md#github-pr)调整下载步骤。
2. 在目标仓库的 **Settings → Secrets and variables → Actions** 中配置密钥和变量。

   | 类型 | 名称 | 值 |
   | --- | --- | --- |
   | Secret | `DEEPSEEK_API_KEY` | 模型 API 密钥 |
   | Variable | `REVIEW_MODEL` | 模型 ID |
   | Variable | `REVIEW_JAR_URL` | JAR 下载直链 |
   | Variable | `REVIEW_JAR_SHA256` | 在 PowerShell 运行下方命令得到的小写校验值 |

   ```powershell
   (Get-FileHash build/java-review.jar -Algorithm SHA256).Hash.ToLowerInvariant()
   ```

3. 将[工作流模板](examples/github/java-review.yml)复制到目标仓库的 `.github/workflows/java-review.yml`，提交到默认分支。保留模板中的内容读取、PR 评论和提交状态写入权限。
4. 创建一个新增或修改 Java 文件的 PR，在 PR 评论和 **Actions → Java review → Summary** 查看结果。若要阻止未通过审查的 PR 合并，将 `java-review` 设为必需状态检查。

审查会将源码和变更内容发送给模型。请限制可触发审查的人员，勿在持有密钥的工作流中执行 PR 代码。
