# Antigravity 账号测试的断线恢复

管理台对官方 agy 账号采用短请求提交、只读轮询取结果。模型只执行一次；提交响应或查询连接中断不会自动重发模型请求。其他 OAuth 账号及未请求异步处理的调用方继续使用原同步接口，模型授权校验不变。

## 异步接口

- 提交：POST /admin/api/oauth-accounts/{accountId}/model-test，正文仍为原模型测试请求。
- 请求头：Prefer: respond-async；X-Model-Test-Id 为本次用户操作生成的 UUID（非安全上下文用 getRandomValues 生成）。提交仍要求管理员会话和 CSRF。
- 返回：202 和 jobId、status；Preference-Applied: respond-async。status 为 running、completed 或 failed。
- 查询：GET /admin/api/oauth-accounts/{accountId}/model-tests/{jobId}。仅提交者可读取相同账号下的任务；响应禁止缓存。
- 完成：completed 响应的 result 为原 ChannelModelTestResponse；模型执行失败仍通过 result.success 表达，不与查询失败混淆。

相同进程内，相同 ID、账号、提交者和规范化请求返回同一任务；ID 被不同请求复用时返回 409，不启动第二次执行。校验发生在创建任务前，异步处理不扩大账号的模型授权。

执行限时 45 秒；退出页面只停止查询，已提交任务继续完成。网关关闭时取消并等待所属任务退出，再关闭 agy 环境。

## 保留与未知结果

最多暂存 64 个任务，完成结果在当前进程保留 10 分钟；运行中的任务不因保留期而被淘汰。结果不落库，重启后不能恢复；缓存满时拒绝新任务，不挤掉尚可查询的结果。不要把此缓存当作跨重启的持久幂等保证。

浏览器提交响应丢失（网络中断，或反向代理/边缘网关返回 502、503、504、52x）时，仅使用已生成的 ID 查询状态，不重发 POST；带结构化错误码的提交拒绝仍按明确失败处理。查询断线只重试 GET；查询返回其他 HTTP 错误、结果过期、服务重启、持续断线或查询超时应显示“执行结果未确认”，而非宣称账号测试失败或服务未启动。

## 2026-11-30 的诊断依据

在部署环境复现时，浏览器在约 0.883 秒报 Failed to fetch，未提供 AbortSignal；Nginx 记录 499、响应体为零。同一请求在后台约 9 秒后完成，审计 details.success 为 true。服务容器健康，入口读写超时为 600 秒。后续 XHR 和 fetch 均有完整返回 OK 的样本，因此没有证据将问题归因于 fetch 本身或账号授权。

证据将中断定位在浏览器收到响应之前的下游传输链路，尚不能仅凭 499 区分浏览器到 Cloudflare 与 Cloudflare 到源站的具体断点。异步交付修复的是长请求断开后结果不可查询、界面误报及可能重复执行的问题，不声称已修复底层网络故障；没有修改部署环境的代理或网络配置。
