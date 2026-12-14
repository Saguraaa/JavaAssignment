# 工作台与客户端接口约定

请求和响应使用 UTF-8 JSON。浏览器同源请求携带匿名会话 Cookie。IDE、CI 在创建任务时使用请求头 `X-Review-Client: cli`，随后使用创建响应内的 `accessToken` 作为 Bearer 凭据，凭据不拼入 URL。除创建响应外，服务端不回显凭据。需要局域网密码的客户端先向 `POST /api/v1/session` 发送 `{"password":"…"}`，后续沿用 Cookie。

| 路由 | 请求 | 成功响应 |
| --- | --- | --- |
| POST /api/v1/reviews | ReviewRequest | HTTP 202，含 taskId、sourceVersion、status。仅 CLI 返回 accessToken |
| GET /api/v1/reviews/{id} | 无 | taskId、sourceVersion、status、queuePosition、waitedMs、snapshot、report、error。未生成的值可省略 |
| GET /api/v1/reviews/{id}/events | 可携带 Last-Event-ID | SSE，递增 id，默认 message 事件的 data 为 ExecutionEvent。重放后继续推送，终态关闭 |
| GET /api/v1/reviews/{id}/logs | 无 | JSON 对象，lines 字段为脱敏字符串数组 |
| POST /api/v1/reviews/{id}/preview | sourceVersion、findingIds 字符串数组 | FixValidator.Preview，后端仅从本任务已验证的修复中取值再整体校验 |
| DELETE /api/v1/reviews/{id} | 无 | 当前任务的 taskId 和 status |
| GET /api/v1/health | 无 | status 为 ok，不包含密钥或配置 |

任务状态依次为 QUEUED、RUNNING，再进入 COMPLETED、PARTIAL、FAILED、CANCELLED 之一。排队位置从 1 开始。终态以查询为准，收到事件流关闭通知后重新查询。客户端根据任务 ID 与事件序号去重。刷新后仅凭会话和任务 ID 恢复对应快照及任务结果。Web 工作台文件由 Java 从 classpath 的 /web/ 目录提供。

失败响应为 `{"error":"供用户阅读的摘要"}`。无效请求返回 400，缺少局域网授权返回 401，无权读取或不存在的任务统一返回 404，状态不符返回 409，超过请求大小返回 413，队列满返回 429。前端将服务端消息、代码和模型内容当作纯文本展示。所有路径使用提交内的相对路径，行号从 1 开始，首尾行均包含在内。

以上为模块间开发约定。实际运行和测试记录另行登记。
