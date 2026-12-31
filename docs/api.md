# PrismLLM API 手册

PrismLLM 分为面向客户端调用的**数据面接口**和由管理员专用的**管理面 API**。

---

## 一、数据面接口（Data Plane）

所有数据面调用需通过调用方密钥（Client Key，前缀 `sk-gw-...`）鉴权。

### 1. OpenAI Chat Completions

```bash
curl http://localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer sk-gw-..." \
  -H "Content-Type: application/json" \
  -d '{
    "model": "fast-chat",
    "stream": true,
    "messages": [{"role": "user", "content": "你好"}]
  }'
```

### 2. OpenAI Responses

```bash
curl http://localhost:8080/v1/responses \
  -H "Authorization: Bearer sk-gw-..." \
  -H "Content-Type: application/json" \
  -d '{
    "model": "fast-chat",
    "stream": true,
    "input": "你好"
  }'
```

#### 原生 WebSocket

向 `GET /v1/responses` 发起 WebSocket 升级，握手使用调用方 Bearer 密钥。无可用 WebSocket 渠道时返回 426。升级成功后发送 UTF-8 文本消息，例如 `{"type":"response.create","model":"m1","input":"你好"}`。使用与上游相同的模型名，等待当前响应结束后再发下一轮。连接内可用 `previous_response_id` 续接，也可发送 `response.cancel` 取消正在生成的响应。详见[原生 Responses WebSocket](upstream-request-overrides.md#原生-responses-websocket)。

### 3. Anthropic Messages

支持 Bearer Token 或 `x-api-key` 鉴权头：

```bash
curl http://localhost:8080/v1/messages \
  -H "x-api-key: sk-gw-..." \
  -H "anthropic-version: 2023-06-01" \
  -H "Content-Type: application/json" \
  -d '{
    "model": "claude-fast",
    "max_tokens": 128,
    "messages": [{"role": "user", "content": "你好"}]
  }'
```

### 4. Google Gemini 格式调用

Gemini 原生路由端点支持 Bearer 鉴权、`x-goog-api-key` 或 `?key=`：

```bash
curl "http://localhost:8080/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse" \
  -H "x-goog-api-key: sk-gw-..." \
  -H "Content-Type: application/json" \
  -d '{
    "contents": [{"role": "user", "parts": [{"text": "你好"}]}]
  }'
```

### 推理强度与运行模式

标准推理强度包括 `none`、`minimal`、`low`、`medium`、`high`、`xhigh`、`max`。匹配时忽略大小写，转发时保留原值。缺失或 `null` 表示不指定。未知档位、空字符串、首尾空白或非字符串值会在转发前返回 HTTP 400。OpenAI 格式错误码为 `invalid_reasoning_effort`，Messages 和 Gemini 使用各自的原生错误格式。

| 入站协议 | 强度字段 | 可原样转发的模式别名 |
| --- | --- | --- |
| Chat Completions | `reasoning_effort` | `ultra`、`persistent`、`persistence` |
| Responses | `reasoning.effort` | 同上，另兼容 Codex 使用的 `disabled` |
| Messages | `output_config.effort`、`thinking.effort` | 无 |
| Gemini | `generationConfig.thinkingConfig.thinkingLevel` | 无 |

#### Persistent

[OpenAI Responses 的 Persistent 请求](https://developers.openai.com/api/docs/guides/persistent-reasoning)使用 `reasoning.experimental.persistent.deadline` 和 `clock` 工具，省略固定强度。下面的请求需要支持此能力的原生 Responses 渠道。

```json
{
  "model": "gpt-6.3-astra",
  "input": "检查给定的实现，反复验证直到所有验收用例都通过。",
  "reasoning": { "experimental": { "persistent": { "deadline": "24h" } } },
  "tools": [{ "type": "clock" }]
}
```

`deadline` 由上游解释。Prism 默认沿用 `TOTAL_TIMEOUT_MS`（10 分钟），可通过 [`PERSISTENT_TOTAL_TIMEOUT_MS`](configuration.md) 单独设置这类请求的总超时。每次 HTTP 请求或 WebSocket 每轮独立计时和计费，重试共享本轮时间预算。首数据、空闲、额度和并发限制照常生效。网关不会在断线后后台续跑或自动重放已开始输出的请求。

#### Ultra

Prism 在日志中将显式开启的 [Responses 多代理请求](https://developers.openai.com/api/docs/guides/responses-multi-agent)归为 Ultra。调用方需要发送 `OpenAI-Beta: responses_multi_agent=v1`，WebSocket 在握手时发送。标准原生 Responses 渠道仅转发该已知 beta 标记，显式请求头覆盖优先。透传渠道沿用原有的请求头白名单。

```json
{
  "model": "gpt-6.3-astra",
  "input": "并行检查数据层和 API 的一致性，再汇总问题。",
  "reasoning": { "effort": "high" },
  "multi_agent": { "enabled": true }
}
```

Codex 在客户端启用 Ultra 时，可能将 `reasoning.effort` 映射为 `max` 或 `xhigh`，同时在[本轮元数据](https://github.com/openai/codex/blob/rust-v0.180.0-alpha.5.1/codex-rs/core/src/turn_metadata.rs#L61-L110)中保留用户选择的档位。

Prism 优先从 Responses 请求体的 `client_metadata["x-codex-turn-metadata"]` 读取 `reasoning_effort`，兼容 JSON 字符串和对象。若未读到档位，HTTP 请求和 WebSocket 首帧可使用 `X-Codex-Turn-Metadata` 请求头。后续帧只使用本帧元数据，避免沿用握手时的档位。为限制解析开销，网关会忽略超过 262,144 个字符的内嵌 JSON 字符串或超过 8,192 个字符的元数据请求头。

当元数据明确标记 `ultra`、请求未指定其他原生模式时，日志会同时显示 `Ultra` 和实际强度，例如 `推理 max`。仅有 `max` 的普通请求仍归为 Standard。网关不会从提示词、模型名或工具名猜测模式。从元数据读出的档位只用于日志识别，不改变原请求、协议转换、工具处理或超时策略。

#### 转发与日志

- 部分兼容上游使用上表的别名，或 Responses 的 `reasoning.mode`（`ultra`、`persistent`、`persistence`）。Prism 保留原字段，支持情况由上游决定。网关不会把别名改写成公开 API 参数或自行创建代理。
- 使用原生 Ultra、Persistent 字段或模式别名的请求要求同协议渠道。若只有跨协议候选，返回 HTTP 400 和 `protocol_conversion_unsupported`。含 `web_search` 的此类请求也由原生 Responses 上游处理。
- `GET /admin/api/request-logs` 的 `reasoningMode` 记录入站请求的 `standard`、`ultra` 或 `persistent`，`reasoningEffort` 单独记录强度。模式别名不重复计为强度。上例会记录 `ultra` 和 `high`。可用 `q=ultra` 或 `q=persistent` 搜索。历史日志缺少模式时保留为空。
- Responses 的 `input` 中若有携带 `reasoning` 的 `configuration_update`，取最后一次更新识别模式和强度。顶层和本次更新中的强度都须通过校验。模式仅依据当前请求判断，不推测未随请求发来的历史设置。Persistent 专用字段优先于多代理标记。

### 5. 可用模型发现

- `GET /v1/models`：以 OpenAI 标准格式返回符合路由、授权及目录规则的对外模型 ID，附带 `owned_by: "PrismLLM"`。
- `GET /v1beta/models`：以 Gemini 格式返回模型列表。

模型只有在**自动候选池中至少一条可路由凭据**支持其活跃映射，且符合调用方访问范围及列表端点的原生协议要求时才会列出。候选池由启用渠道的活跃模型映射与密钥模型授权自动求交集；模型级首选密钥或渠道只调整顺序，不改变池成员。请求仍须通过额度、密钥 RPM 和并发等准入检查。

请求一个未列出的模型时，按原因返回不同状态：

| 场景 | 状态码 | 错误码 |
| :--- | :--- | :--- |
| 模型在当前配置范围内不存在，或请求使用未对外暴露的上游 ID | `404` | `model_not_found` |
| 模型已配置且协议可达，但未解析到有效路由、路由为空或候选凭据均不可用 | `503` | `model_credentials_unavailable` |
| 模型已配置，但当前协议不受支持且无法转换 | `400` | `protocol_not_supported` |

`model_credentials_unavailable` 不表示可以使用未选凭据兜底。候选池为空时应检查有效的渠道模型映射、密钥模型授权和可用状态；凭据停用时需等待自动恢复或人工处理。只有模型池中存在符合本次授权及协议范围的临时停用静态密钥时才会返回 `Retry-After`，取这些密钥中最早的可路由时间；密钥被探测租约占用时，重试提示同样等到租约结束。人工与永久停用不会自行恢复，因此不给出重试提示。

---

## 二、管理面接口（Admin API）

管理面接口均挂载在 `/admin/api/*`，由会话 Cookie 与 CSRF 令牌保护。

### 通知管理

| 方法与路径 | 行为 |
| --- | --- |
| `GET /admin/api/notification-settings` | 返回 `enabled`、`consecutiveFailureThreshold`、`updatedAt` |
| `PUT /admin/api/notification-settings` | 完整保存全局开关和连续失败阈值（1..100） |
| `GET /admin/api/notification-targets` | 列出目标、凭据状态（是否配置/是否可解密）和最近投递结果 |
| `POST /admin/api/notification-targets` | 新建目标，返回 201 |
| `PUT /admin/api/notification-targets/{id}` | 替换目标配置并可写入或清除加密凭据；必须携带此前 GET 返回的 `revision`，版本冲突返回 409 |
| `DELETE /admin/api/notification-targets/{id}` | 删除目标，取消待投递任务，保留历史，返回 204 |
| `POST /admin/api/notification-targets/{id}/test` | 在全局及目标启用时排队测试通知，返回 202 `{deliveryId,eventId}` |
| `GET /admin/api/notification-deliveries?targetId=&page=1&pageSize=20` | 可选目标筛选，返回 `{items,total,page,pageSize}`；pageSize 上限 100 |

目标输入包含 `name`（最多 100 字符）、`type`（webhook/feishu）、`enabled`、`events`（非空事件类型列表）、`channelIds`（最多 100 个；空列表为全部）、可选的 `templateTitle`（≤100 字符、不能换行）与 `templateBody`（≤4096 字符、支持换行和 Markdown，仅飞书目标使用，留空为默认卡片；未知变量返回 400 `invalid_notification_template`），以及只写字段 `credentials`：`url`、`bearerToken`、`signingSecret` 及对应 `clearUrl`、`clearBearerToken`、`clearSigningSecret`。凭据在服务端加密保存，接口不回显明文或密文；字段留空表示保持原值，`clear` 标记表示删除，同一字段同时填写并清除返回 400 `invalid_notification_credentials`，非法 URL 返回 400 `invalid_notification_url`。创建无需提交 `revision`；更新必须提交编辑时读取的正整数 `revision`，缺省或非正数返回 400，版本已变化返回 409 `notification_target_changed`，不覆盖当前配置。发生冲突时，编辑器保留草稿并显示错误，但不会更新 `revision`。编辑器打开时，“刷新状态”和“添加目标”不可用，取消编辑会丢弃草稿。请先复制草稿内容并取消编辑，刷新通知目标后重新打开编辑器，核对配置并再保存。输出增加 `id`、`templateTitle`、`templateBody`、`revision`、`updatedAt`、`credentials`（`urlConfigured`、`bearerTokenConfigured`、`signingSecretConfigured` 及 `urlUnreadable`、`bearerTokenUnreadable`、`signingSecretUnreadable`）和 `latestDelivery`。投递状态为 pending、in_flight、succeeded、failed、cancelled。

所有接口要求管理员会话，写接口要求 CSRF。测试通知会实际发送消息；保存配置本身不发送测试消息，测试按钮不可盲目重试。完整事件与签名契约见 [通知指南](notifications.md)。

### 1. 登录与 CSRF 机制

```bash
curl -c cookies.txt -X POST http://localhost:8080/admin/api/login \
  -H "Content-Type: application/json" \
  -d '{"username": "admin", "password": "your-password"}'
```

- 登录成功后返回 `HttpOnly` 的会话 Cookie 以及一个 `gw_csrf` Cookie。
- **所有后续写操作（POST / PUT / DELETE）** 必须在请求头中附带：
  `X-CSRF-Token: <gw_csrf 的值>`。

### 1.1. 管理面实时事件（SSE）

`GET /admin/api/events` 使用与其他管理面 GET 相同的会话 Cookie 鉴权，不接收 URL 中的凭据，也不提供写操作。响应为 `text/event-stream`，设置 `Cache-Control: no-store` 和 `X-Accel-Buffering: no`。每个实例最多同时保留 32 条管理面事件连接，超出返回 429；未登录返回 401。

- `ready` 在首次连接和重连时携带 `providerVersion`。提供商页首次连接时，将它与 `channels`、`model-prices`、`model-default-prices` 三个 GET 响应的 `X-Prism-Provider-Version` 逐一比较。只有三份数据都读取成功且版本与握手一致时才复用。版本缺失、不同或重连时重新校准。版本包含实例标识，仅用于相等性比较。
- `request-logs`：异步日志成功提交数据库后递增变更版本，约一秒合并通知一次；数据为 `{}`，不推送请求正文、错误正文或凭据。
- `providers` 在已鉴权的管理面写操作成功或后台定时同步模型目录提交后发送，客户端按原有接口重新读取配置。
- `occupancy`：约每秒采样一次内存占用，仅在计数变化时发送与 `GET /admin/api/occupancy` 相同结构的完整快照，包括归零后的空列表。不查询数据库，没有订阅连接时不采样。
- `heartbeat`：每 10 秒发送心跳；`session-expired` 表示会话失效，客户端应关闭连接并返回登录页。服务端每秒检查会话，停机时关闭事件流，不把它计入数据面 Drain。

事件是可丢失的刷新提示，不是持久化消息队列，不支持按 `Last-Event-ID` 重放。重连时的 `ready` 和原有 GET 查询负责补齐状态；事件版本与会话均不跨实例共享。

提供商和请求日志页面新增「实时推送」，新浏览器默认启用；已保存的关闭或定时刷新偏好保持不变。连接正常时每 30 秒校准一次，断线时每 5 秒轮询兜底；页面隐藏时断开 SSE 并暂停轮询，返回页面后重连。日志只在落库后可见，不代表进行中的模型输出。阅读详情、向下滚动或加载历史日志时暂停自动替换列表，改为显示「有新日志，点击刷新」；编辑提供商时延后配置更新，关闭编辑后补刷。

反向代理应关闭该端点的响应缓冲、缓存及会缓冲数据的压缩，并允许持续连接和及时转发心跳。客户端同一标签页复用一条连接，离开相关页面或退出登录时清理。

### 2. 渠道上游与密钥池配置

渠道提交采用多密钥池（Key Pool）模型：

```json
{
  "name": "openai-primary",
  "baseUrl": "https://api.openai.com/v1",
  "authType": "bearer",
  "protocolAuthTypes": { "responses": "anthropic" },
  "protocolBaseUrls": { "gemini": "https://api.example.com/v1beta" },
  "protocols": ["chat_completions", "responses"],
  "requestPassthrough": false,
  "requestPassthroughHeaders": [],
  "responsesWebSocket": false,
  "enabled": true,
  "modelMappings": [
    { "upstreamModel": "gpt-4o-mini", "canonicalModelId": "fast-chat" }
  ],
  "keys": [
    {
      "name": "primary-key",
      "credential": "sk-upstream-1",
      "state": "ACTIVE",
      "models": ["gpt-4o-mini"],
      "rateLimit": {
        "enabled": true,
        "requestsPerMinute": 60,
        "maxConcurrentRequests": 3,
        "dailyRequestLimit": 1000,
        "dailyTokenLimit": 2000000,
        "dailyUsdLimit": "5.00",
        "dailyResetTimezone": "Asia/Shanghai",
        "dailyResetTime": "08:30"
      }
    },
    {
      "name": "backup-key",
      "credential": "sk-upstream-2",
      "state": "ACTIVE",
      "models": ["gpt-4o-mini"]
    }
  ]
}
```

- `state`：密钥状态。
  - **客户端可提交状态**：`ACTIVE`（正常启用）、`MANUAL_DISABLED`（人工停用）。
  - **接口可返回的状态**：包含上述人工状态，以及由网关容灾规则自动触发的 `AUTO_TEMPORARY`（自动临时停用，到期后通过单探测抢占租约自愈）与 `AUTO_PERMANENT`（自动永久停用，需管理员人工重新启用）。客户端提交 `AUTO_*` 自动状态会被拒绝。
- 显式提交 `keys: []` 会返回 400。最后一把密钥可以替换或停用。省略 `keys` 时沿用旧版单凭据规则。开启自动同步的密钥或提交了版本号的表单清空模型目录时，需显式提供密钥配置。
- 单独启停使用 `PUT /admin/api/channels/{id}/enabled`，提交 `{"enabled":false,"expectedModelMappingRevision":3}`，版本取自渠道响应，成功后返回更新后的渠道。
- 凭据加密：网关入库前使用 `GATEWAY_MASTER_KEY` 进行 AES-256-GCM 加密，前端界面和读取接口永不回显明文。
- `requestPassthrough` 默认关闭。开启后仅使用原生协议和同名模型，网关用渠道密钥鉴权，保留原始请求体及过滤后的查询串。
- `requestPassthroughHeaders` 是按完整名称匹配的额外业务头名单，默认空数组。凭据、Cookie 和逐跳头等受保护字段不能放行。
- `responsesWebSocket` 默认关闭，仅在启用透传且支持 Responses 时生效。以上三个字段在更新时省略会保留原配置。
- `protocolBaseUrls`：可选的按协议基础地址覆盖，键为 `chat_completions`、`responses`、`messages` 或 `gemini`。未配置的协议继续使用渠道 `baseUrl`；模型发现、协议探测、连通性测试和数据面都使用解析后的地址。值必须以 `http://` 或 `https://` 开头，最长 500 个字符。更新时省略该字段保留原配置，传 `{}` 清除。
- `keys[].rateLimit`：可选的渠道密钥主动限流规则，字段与调用方密钥的每日规则保持一致：`requestsPerMinute`、`maxConcurrentRequests`、`dailyRequestLimit`、`dailyTokenLimit`、`dailyUsdLimit`、`dailyResetTimezone`、`dailyResetTime`。`enabled=true` 时至少配置一项；默认时区 `UTC`、重置时刻 `00:00`，非法时区/时刻、负数或超过 `numeric(18,8)` 范围的金额返回 400 `invalid_channel`。每日请求数按实际上游尝试准入时原子占用；每日 token 与 USD 在响应结束后按准入周期结算。任一每日上限耗尽时密钥临时停用至下一次重置时间（`AUTO_TEMPORARY`，`autoDisableReason` 标明具体上限）。响应中的 `dailyUsage` 返回当前周期已用 `{requests, tokens, usdCost}`，渠道列表接口按各密钥重置规则计算周期。
- 渠道密钥响应包含 `configVersion`；更新时提交该版本可拒绝基于旧快照覆盖规则（不匹配返回 409 `channel_key_config_changed`）。更新时省略 `rateLimit` 或其中的子字段沿用已有值；显式提交 `rateLimit: null` 需同时提交匹配的 `configVersion` 才会清除整条规则（旧客户端未带版本时仍保留原规则）；在已提交的 `rateLimit` 对象中显式将某子字段设为 `null` 会清空该限额；只提交 `dailyResetTimezone` 或 `dailyResetTime` 中的一项时，另一项沿用已有重置计划。
- `modelMappings[].protocols`：可选的渠道模型级协议覆盖。省略或传 `null` 时，创建渠道继承渠道 `protocols`，更新渠道保留该模型原有覆盖（兼容旧管理台）；传 `[]` 明确恢复继承；传非空数组时，每项都必须是渠道已启用的协议，数组顺序即跨协议转换优先级。数据面转发、路由候选与连通性/智商/指纹测试都会遵循该模型的有效协议列表。

#### 定时同步上游模型

默认关闭。自建渠道可在「密钥 → 管理模型」开启当前密钥的「定时同步上游模型」。系统按管理台「系统配置 → 模型目录同步」中的五段式 cron 表达式执行，默认 `*/5 * * * *`（每 5 分钟，按网关服务器时区）；每次用该密钥自己的鉴权和出口读取上游目录，成功后以返回的模型更新该密钥授权，其他密钥不受影响。关闭后保留当前授权供手动编辑。

渠道或凭据停用时暂停；请求失败、超时、响应无效或空目录时保留上次结果。已配置的 Canonical 映射会保留，模型回归后可继续使用原映射和路由。同步不会创建新路由、修改调用方访问范围或配置价格；模型池按有效渠道映射与密钥模型授权自动生成。

已启用并保存定时同步后，可在密钥的「管理模型」点击「立即同步」。只刷新这条凭据，沿用定时同步的规则，不改动定时任务。自建渠道需要先保存未提交的编辑，同步使用已保存的地址、凭据和出口。相同凭据已在同步时不重复请求上游。

渠道 API 在每个密钥对象接受可选 `autoSyncModels`，开启时允许初始模型列表为空。响应提供 `autoSyncModels`、`modelsSyncedAt`（最近成功同步的毫秒时间戳）。渠道的 `modelMappingRevision` 在保存密钥池或变更渠道名称、地址、鉴权、启用状态、协议、请求覆盖、模型映射、渠道和密钥的额度查询设置、渠道内旧版出口代理、透传策略或 WebSocket 开关时递增。编辑时建议提交打开表单时的 `expectedModelMappingRevision`，过期版本返回 `409 channel_models_changed`，需要重新加载后再编辑。更新时省略密钥同步开关字段保留原值。

- `POST /admin/api/channels/{id}/keys/{keyId}/models/refresh`：立即同步一个已经启用定时同步的静态密钥，成功后返回最新渠道及模型版本，无需提交请求体。

模型目录同步计划通过管理台系统配置维护：

- `GET /admin/api/upstream-model-sync-settings`：返回 `cronExpression`、服务器时区 `timeZone` 与 `updatedAt`。
- `PUT /admin/api/upstream-model-sync-settings`：保存五段式 cron 表达式（分 时 日 月 周），默认 `*/5 * * * *`。支持 `*`、数字、列表、范围和步长；日与周按标准语义组合（任一方以 `*` 开头时取交集，否则取并集），`*/2` 这类带步长的通配仍按步长过滤；非法语法或未来 8 年内没有执行时间返回 400 `invalid_model_sync_cron`。保存后立即按新计划重新排期，不会立即触发一次同步。
- 同一凭据正在同步时，立即同步接口返回 `409 model_sync_in_progress`；抓取期间配置变更时返回 `409 model_sync_source_changed`，不写入过期结果。

#### 创建供应商时配置上游额度查询

创建和编辑供应商时，可在「上游密钥」中展开「上游额度查询（可选）」，随供应商一次保存。默认不启用；沿用已安装的额度查询插件、认证方式与专用查询凭据，不因创建供应商而请求上游余额。保存后仍可使用供应商菜单中的额度查询入口。

渠道创建与更新请求支持在每个密钥对象中传入可选的 quota 对象，结构与该密钥的独立额度设置接口一致。额度配置、加密后的专用凭据和渠道/密钥在同一事务中保存；任意配置无效则整体失败，不产生部分创建的记录。

- 省略 quota 或传 null：新密钥不启用，已有密钥保留原设置及凭据。
- providerId 为空字符串：显式禁用当前密钥的额度查询。
- 同一插件下，省略或留空 credential 会保留已保存的专用凭据；非空值替换，clearCredential 为 true 时清除，不可同时替换和清除。
- 切换插件时不复用原插件的专用凭据。不同密钥分别保存其上游账户配置；同一账户的多个密钥余额不可相加，也不会自动复制旧渠道级额度配置。
- New API 系统令牌模式仍需对应账户的用户 ID，令牌独立加密保存，不放入非敏感 JSON 配置或模型调用凭据。

#### 渠道出口代理

管理台在「系统配置 → 出口代理池」维护跨渠道共享的代理。所有接口需要管理员会话，写操作遵循管理台的 CSRF 校验规则。

| 请求 | 行为 |
| --- | --- |
| `GET /admin/api/egress-proxies` | 返回 `id`、`name`、`url`、`username`、`passwordSet` 和 `revision`。加 `?bindings=true` 时，`bindings` 列出关联密钥的 `channelId`、`channelName`、`keyId`、`keyName` 和 `state`。默认不查询绑定。 |
| `POST /admin/api/egress-proxies` | 提交 `{"name":"东京出口","url":"socks5://127.0.0.1:1080"}`。返回 `201` 和含服务端生成 ID 的代理对象。 |
| `PUT /admin/api/egress-proxies/{id}` | 提交名称、地址和 `expectedRevision`，其值取最近一次读取的 `revision`。成功返回更新后的代理，版本加一。缺少版本或版本冲突返回 `409 egress_proxy_conflict`。更新影响所有关联密钥。 |
| `DELETE /admin/api/egress-proxies/{id}` | 删除无绑定的代理，成功返回 `204`。仍有关联密钥时返回 `400 invalid_channel_proxy`。 |
| `POST /admin/api/egress-proxies/{id}/test` | 通过代理向 `https://example.com/` 发送 HEAD 请求，无需上游密钥。成功返回 `204`，连接测试失败返回 `502 proxy_test_failed`。 |

名称长度为 1..100，地址最多 500 个字符，支持 HTTP 与 SOCKS5。出口代理池本身即为信任边界，加入代理池的代理保存后立即可供绑定，不再需要单独的主机白名单或 `channel-egress-settings` 接口。

认证字段 `username`、`password` 单独提交，不能嵌入 URL。账号和密码各为 1..255 个 UTF-8 字节，不允许控制字符，HTTP 代理账号不能包含冒号。密码保留原始首尾空格。开启认证须同时提供账号和密码。更新同一端点时省略账号可保留原账号，省略密码或留空可保留原密码。更换协议、主机或有效端口后须重新填写密码或提交 `clearAuthentication: true` 关闭认证。清除时不能同时提交非空账号或密码。密码加密保存，响应不返回明文或密文。HTTP Basic 和 SOCKS5 认证本身不提供链路加密，请使用可信代理或安全隧道。

**密钥绑定**

- 创建或更新渠道时在 `keys[]` 中指定 `egressProxyId`，不要随渠道提交代理池列表。每个密钥最多绑定一个代理，不同渠道的密钥可共用。未绑定的新密钥沿用网关原出口，池内代理不会自动轮换。
- 更新已有密钥时，省略 `egressProxyId` 或传 `null` 保留原绑定。提交 `clearEgressProxy: true` 显式解绑，不能同时指定非空 ID。绑定不存在的代理会返回 `400 invalid_channel_proxy`，渠道写入整体回滚。
- 流式及非流式转发、模型目录读取、模型发现、连通性测试和协议探测都使用所选密钥的出口。代理配置无效或连接失败时，该密钥不会回退直连。转发仍可按当前路由顺序尝试自动池内的其他合格凭据。
- `POST /admin/api/channels/model-discovery` 仅支持 `egressProxyId` 或 `clearEgressProxy: true`（两者互斥）。都省略时沿用已选密钥的绑定。提交旧版临时草稿 `egressProxy` 会返回 `400 invalid_channel_proxy`。详见 [V106 移除渠道出口代理主机白名单](configuration.md#v106-移除渠道出口代理主机白名单)。

**旧版兼容**

渠道响应中的 `egressProxies` 仅包含该渠道引用或保留的旧代理。旧客户端仍可提交渠道内的 `egressProxies`，创建渠道时遇到重复 ID 会分配新 ID，并同步替换密钥引用。更新渠道时，旧客户端可以原样回传共享代理。实际绑定由 `keys[].egressProxyId` 决定，回传代理配置会保留原渠道的归属。全局共享的代理请通过代理池接口修改。从渠道列表移除代理不会删除全局池中的记录。升级后请重新读取密钥绑定并按 ID 引用，详见 [V93 迁移与回退](configuration.md#v93-全局出口代理池)。

### 2.1. 模型路由与自动密钥池

模型池由启用渠道的有效模型映射与静态密钥的模型授权自动求交集。新增候选无需单独保存路由列表。每个模型可设置最多 3 个首选顺位，每个顺位可指定一把密钥或整个渠道，并可在该模型池内单独调整密钥权重或禁用密钥；这些偏好只影响当前模型的尝试顺序和候选资格，不授予访问权限，也不影响同一密钥支持的其他模型。

| 方法与路径 | 参数与响应 |
| --- | --- |
| GET /admin/api/model-routes?q=&offset=&limit= | 搜索与分页有模型映射或仍设有首选渠道的对外模型，包括当前离线的模型。q 为模型 ID 子串，最长 200 字符；offset 默认 0，limit 默认 100、范围 1..500。返回 {items,total,offset,limit}；每项含 modelId、preferredTargets、preferredChannelIds、pinnedChannelId（首个首选渠道）、availableCount、totalCount、revision。 |
| GET /admin/api/model-routes/options | 调用方访问范围编辑器使用的自动池目录。返回 models[]，每项含 modelId、revision 与 entries[]，候选项仅含 channelId、credentialType、credentialId、selectable 和 reason。 |
| GET /admin/api/model-routes/detail?modelId= | 精确读取模型自动池。返回 modelId、revision、effectiveRevision、preferredTargets、preferredChannelIds、preferredChannels、pinnedChannelId、availableCredentials。凭据项包含只读渠道和密钥名称、credentialState、upstreamModels、protocols、selectable、reason、routeWeight 与 routeDisabled。 |
| PUT /admin/api/model-routes | 管理员会话与 CSRF 必需。提交 {modelId,preferredTargets,expectedRevision}，其中 preferredTargets 最多 3 项，清除时传 []。成功返回同一快照的详情并递增 revision。 |
| PUT /admin/api/model-routes/credential-policy | 调整单个密钥在当前模型的权重或禁用状态。请求为 {modelId,channelId,credentialType,credentialId,weight,disabled,expectedRevision}；weight 范围 1..100（默认 100），disabled 为布尔值。仅影响指定模型，不影响该密钥支持的其他模型。成功返回同一快照的详情并递增 revision。 |

模型 ID 在查询参数或 JSON 字段中传递，不作为路径段。expectedRevision 使用详情 revision；新模型初始为 0。版本冲突返回 HTTP 409 model_route_pin_revision_changed。删除指定密钥时只移除指向该密钥的顺位并递增 revision。首选渠道被删除时，数据库会从 preferredChannelIds 中移除该渠道、把 pinnedChannelId 更新为剩余列表的首个渠道（无剩余时为空）并递增 revision。模型离线或失去映射时仍可清除已有首选渠道，没有可用渠道映射时 effectiveRevision 为空。模型既无映射也未设首选时返回 404 model_route_not_found；指定密钥无法参与该模型或指定渠道没有可用模型密钥时返回 400 invalid_model_route_pin；密钥不属于模型候选池、权重无效或类型不支持时返回 400 invalid_model_route_policy。池成员来自渠道有效映射与密钥模型授权，不返回密钥明文或密文。availableCount 统计当前可选且未被该模型禁用的密钥，totalCount 包含池中不可用密钥。

详情及两个 PUT 成功响应中的 `preferredChannels` 按已保存的首选顺序返回 `channelId`、`channelName`、`enabled`、`totalKeys`（渠道全部密钥数）和可选的 `reason`。当首选渠道不可用时，按顺序检查渠道停用（`channel_disabled`）、模型无有效映射（`model_unmapped`）、渠道没有密钥（`credential_missing`）、没有密钥获授权使用映射中的上游模型（`model_unsupported`）。已启用且存在候选的渠道省略 `reason`。逐项查看 `availableCredentials` 中的 `selectable` 和 `reason` 即可判断密钥可用性。`credentialState` 记录密钥的存储状态（`ACTIVE`、`MANUAL_DISABLED`、`AUTO_TEMPORARY` 或 `AUTO_PERMANENT`），临时停用及探测租约到期后密钥即可恢复参与路由。

每个目标包含 `channelId`，可选 `credentialId` 指定该渠道内的一把密钥。密钥只进入首个匹配顺位，整渠道包含尚未排入前序顺位的密钥。重复目标、渠道和密钥归属不符、整渠道排在该渠道指定密钥之前均返回 HTTP 400 `invalid_model_route_pin`。

下面的配置优先使用福利密钥，其次尝试同渠道其余密钥，最后尝试备用渠道。

```json
{
  "modelId": "team/chat",
  "expectedRevision": 0,
  "preferredTargets": [
    { "channelId": "club", "credentialId": "gift" },
    { "channelId": "club" },
    { "channelId": "backup" }
  ]
}
```

响应中的 `preferredChannelIds` 为按首次出现顺序去重的渠道 ID，`pinnedChannelId` 为首个渠道。旧客户端可继续用 `preferredChannelIds` 或 `pinnedChannelId` 管理纯渠道顺序。省略列表时单渠道字段传 null 即清除。新旧格式混用返回 HTTP 400。模型已有指定密钥时，用旧格式覆盖返回 HTTP 409 `model_route_targets_required`。

### 2.2. 评分与运行状态

每个模型的候选密钥池使用统一质量评分：成功率与延迟按 4:3 归一化，分别约占 57.1% 和 42.9%，再乘以该模型给密钥配置的权重（1..100，默认 100）；空闲度不计入质量分，仅在质量分相同时优先选择在途请求更少的候选。首选顺位优先于加权质量分，同一顺位内与未命中首选的候选各自按评分排序。冷启动时样本不足的成功率与延迟使用中性值。失败请求在响应提交前按当前候选顺序故障回退。仅对当前模型禁用的密钥会从该模型候选池中排除，但继续服务其他模型。渠道优先级、渠道标签、密钥全局优先级和调度权重已移除，管理 API 不再接收或返回这些字段。

已移除旧路由列表、路由模式/模板/规则、全局自动开关、topK 与离线模拟 API。数据库迁移会删除旧配置表并新建模型首选渠道表；V107 将单首选渠道回填为 preferredChannelIds，并新增按模型的密钥权重/禁用策略表。旧候选列表不会迁移，升级后模型池立即按当前渠道映射和密钥授权重建。部署前请查看 [V99 升级与回退](configuration.md#v99-自动模型池)。

### 3. 模型发现与协议探测

- **保存前发现上游模型**：
  ```bash
  curl -b cookies.txt -X POST http://localhost:8080/admin/api/channels/model-discovery \
    -H "X-CSRF-Token: <csrf>" -H "Content-Type: application/json" \
    -d '{"baseUrl": "https://api.openai.com/v1", "credential": "sk-..."}'
  ```
- **探测渠道协议支持度**：
  ```bash
  curl -b cookies.txt -X POST http://localhost:8080/admin/api/channels/<channel-id>/probe-protocols \
    -H "X-CSRF-Token: <csrf>" -H "Content-Type: application/json" \
    -d '{"model": "gpt-4o-mini"}'
  ```
- **单模型快速连通性测试**：
  ```bash
  curl -b cookies.txt -X POST http://localhost:8080/admin/api/channels/<channel-id>/model-test \
    -H "X-CSRF-Token: <csrf>" -H "Content-Type: application/json" \
    -d '{"model": "gpt-4o-mini", "protocol": "chat_completions", "prompt": "请只回复 OK"}'
  ```

对于透传渠道，单模型测试默认使用 `transport: "http"`，Responses 发送 SSE 流式请求并检查结束事件。启用了原生 WebSocket 的透传渠道可以传 `{"model":"gpt-4o-mini","protocol":"responses","transport":"websocket"}`，检查握手和一轮生成。测试使用已保存的渠道凭据及出口配置，跳过请求覆盖，可能产生上游费用。测试不消耗调用方密钥配额。

显式指定 `transport: "websocket_session"` 可在同一条连接上执行四轮检测。首轮确认返回非空文本后空闲 2 秒，使用 `previous_response_id` 续接并请求固定工具，下一轮回送固定结果，最后一轮收到创建事件即取消并验证取消确认。工具仅用于协议检查，不执行上游返回的代码。全程限时 45 秒，累计接收上限 4 MiB。结果显示首轮用量，失败时注明所处阶段。该检测默认关闭，实际费用可能覆盖多轮。

### 4. 模型检测

连通性、智商与指纹检测共用的可测试目标：`GET /admin/api/model-tests/targets`。返回值与
`/admin/api/iq-tests/targets` 相同，包含渠道、已授权模型、可用协议与凭据摘要。

#### 智商检测

- 题目定义：`GET /admin/api/iq-tests/benchmarks`
- 判分器列表：`GET /admin/api/iq-tests/judges`
- 可测试目标：`GET /admin/api/iq-tests/targets`
- 运行检测：`POST /admin/api/iq-tests`
- 人工判定：`PUT /admin/api/iq-tests/<id>/manual-verdict`
- 历史与详情：`GET /admin/api/iq-tests?limit=200`、`GET /admin/api/iq-tests/<id>`

```bash
curl -b cookies.txt -X POST http://localhost:8080/admin/api/iq-tests \
  -H "X-CSRF-Token: <csrf>" -H "Content-Type: application/json" \
  -d '{"channelId":"<channel-id>","model":"gpt-4o-mini","benchmark":"pelican","judgeId":"local"}'
```

`benchmark` 支持 `pelican`（鹈鹕骑行）与 `candy`（糖果测试）。可选的 `prompt` 用于替换本次提示词，
留空时使用题目内置提示词；实际使用的提示词会随记录保存，最长 20000 个字符。鹈鹕题通过渠道已保存的凭据在本地生成
SVG/HTML，再由 `judgeId` 指定的判分器判分；省略时使用 `IQ_DEFAULT_JUDGE`。内置判分器为 `local`（本地结构检查 + 人工评分）
与 `manxue`（把 HTML 发送到满血AI 分类）。生成请求不写入请求日志，也不消耗调用方密钥额度。
糖果题只要求模型返回 `{"answer": <整数>, "reason": "<推导过程>"}`，由本地规则按 `answer` 是否等于 21 判分，
不调用判分器，`judgeId` 会被忽略。鹈鹕题的最终判定顺序为人工判定 > 判分器结果 > 本地结构兜底。
结果保留最近 200 次。详细说明见 `docs/iq-test.md`。

#### 指纹检测

- 参考库信息：`GET /admin/api/model-tests/fingerprint/info`
- 运行检测：`POST /admin/api/model-tests/fingerprint`
- 查询后台任务：`GET /admin/api/model-tests/fingerprint/jobs/<jobId>`
- 历史与详情：`GET /admin/api/model-tests/fingerprint?limit=100`、
  `GET /admin/api/model-tests/fingerprint/<id>`

```bash
curl -b cookies.txt -X POST http://localhost:8080/admin/api/model-tests/fingerprint \
  -H "X-CSRF-Token: <csrf>" -H "Content-Type: application/json" \
  -d '{"channelId":"<channel-id>","model":"claude-haiku-4.5","protocol":"messages"}'
```

提交立即返回 HTTP 202 和 `{jobId,status,runId,error}`，不再同步返回完整检测结果。
可传入可选 `jobId`（16..64 位字母、数字、下划线或连字符）；调用方应在首次提交前生成并保存，
同一编号和相同参数只受理一次，不同参数复用编号返回 409。省略编号时服务端生成，此时提交结果未知不能安全地重新 POST。
前端每 2 秒查询原任务；连接中断、响应正文读取中断或临时 502/503/504 后继续查询，不自动重发 POST。
若提交响应丢失，也只查询预先保存的编号；查询超时后可“继续获取结果”。同一浏览器标签页刷新或重新打开面板后续查。
任务 `completed` 时用 `runId` 读取详情，`failed` 时展示 `error`。任务状态持久化；超过 8 分钟仍未完成的任务会在查询时标记失败，
服务重启只清理超过该时限的遗留任务，不会中断其他实例仍在执行的采样，也不会自动重跑上游采样，以免重复计费。任务编号保留用于防重，不随最近 100 条结果淘汰；已淘汰结果的详情返回 404。

后台一次运行生成三道随机数字题并并行请求上游，每条采样最长等待 4 分钟。`keyId` 省略时按渠道凭据名称和 id 稳定选择，
`protocol` 省略时使用渠道首选协议。详情包含判定（`scored` / `partial` / `not_model` / `unscorable`）、
81 个候选模型的分数与相对概率、逐样本诊断和原始回答。结果保存在 `fingerprint_test_runs`，保留最近 100 次；
单条回答最多保存 20000 字符。参考库随应用打包，比对过程不联网。详细说明见 `docs/model-detection.md`。

### 5. 冷却可见性与手动解除

- `GET /admin/api/channel-health?window=24h` 的每个渠道摘要包含 `cooldownUntil`、`cooldownReason`、`coolingCandidates` 和 `totalCandidates`，用于渠道列表展示冷却剩余时间与主因。
- 渠道摘要中的 `metrics`、`state`、`reason` 按所选窗口 `[from, to)` 计算。`recent` 有独立的 `from`、`to`、`metrics`、`state`、`reason`，固定覆盖近 1 小时。报告的 `staleAfterMs` 仅适用于近期快照。近 1 小时没有有效尝试时，更长窗口仍按各自的有效样本判定。
- `recentAttempts` 返回所选窗口与最近 24 小时交集内、每渠道最近 30 次有效上游尝试，按完成时间、日志 ID、尝试序号升序。客户端取消、跳过及其他排除项不进入趋势。每条包含 `logId`、`attemptIndex`、`createdAt`、`outcome`、`statusCode`、`errorCode`、`upstreamModel`、`elapsedMs`、`firstTokenMs`。
- `GET /admin/api/channels/<id>/health` 的 `availability` 列表给出每个密钥/模型组合的状态、冷却原因和截止时间。
- 渠道列表使用 `window=24h&compact=true`。此模式只提供尝试指标、首 token 延迟、近期尝试与状态。请求级汇总、总耗时和吞吐量使用空值或默认值，读取这些指标时请使用完整报告。历史统计最多复用 5 秒，启用状态、凭据数量有变化时重算，冷却每次实时读取。可附加 `refresh=true` 强制更新。详情和告警独立查询。
- 查询窗口支持 `15m`、`1h`、`6h`、`24h`、`7d`、`15d`、`30d`。详情的 `trend` 包含每段请求数及重试率，`byModelKey` 按上游模型和渠道密钥组合拆分，`cooldownEvents` 仅包含本实例近期冷却变更。指标的 `failureKinds` 统计各类失败次数，`outputLimited` 记录达到输出上限的排除项。
- 请求日志接口支持按 `failedAttemptChannel` 筛选失败尝试，可与 `attemptModel`、`attemptKeyId`、`attemptError` 组合。所有条件必须匹配同一次尝试。传入 `logId` 可定位单条请求。
- 手动解除冷却：

  ```bash
  curl -b cookies.txt -X POST http://localhost:8080/admin/api/channels/<channel-id>/cooldown/clear \
    -H "X-CSRF-Token: <csrf>" -H "Content-Type: application/json" \
    -d '{"scope": "channel"}'
  ```

  - `scope=channel`：清除该渠道下渠道键、密钥键和候选键的全部冷却。
  - `scope=key`：需同时提供 `keyId`，清除该密钥及其候选冷却。
  - `scope=candidate`：需同时提供 `keyId` 与 `upstreamModel`，只清除该候选。
  - 操作写入管理操作审计，动作为 `channel.cooldown.clear`。

### 6. 实时占用与运行状态

`GET /admin/api/occupancy` 返回当前实例内存中的实际在途请求数，管理台通过实时推送展示，断线时每 5 秒轮询兜底：

```json
{
  "sampledAt": 1762400000000,
  "channels": [
    {
      "channelId": "ch_...",
      "concurrentRequests": 3,
      "keys": [{
        "keyId": "ck_...",
        "concurrentRequests": 3,
        "models": [
          { "upstreamModel": "gpt-4o-mini", "concurrentRequests": 2 },
          { "upstreamModel": "gpt-4o", "concurrentRequests": 1 }
        ]
      }]
    }
  ],
  "clientKeys": [{ "clientKeyId": "ck_...", "concurrentRequests": 1 }]
}
```

- 渠道的 `concurrentRequests` 是该渠道下各密钥实际在途尝试数之和；仅在途数大于零的渠道和密钥出现在快照中。
- 渠道密钥计数覆盖所有实际发往上游的尝试，与是否配置并发上限无关；它只用于展示，不改变限流判定。
- 未发往上游的请求不计入渠道在途数。密钥并发或 RPM 达到上限时尝试其他可用候选，全部候选受限时立即返回 429 与 `Retry-After`，不等待上游容量。
- 调用方密钥计数从请求通过鉴权与额度检查开始，到响应结束、失败或客户端断开后释放。
- 计数只保存在单实例进程内存中，进程重启或切换实例后归零，不做跨实例聚合。

`GET /admin/api/readiness` 需管理员会话，复用网关健康检查。响应字段 `status` 为 `READY`、`SHUTTING_DOWN`、`DATABASE_UNAVAILABLE` 或 `STORAGE_UNAVAILABLE`。

`GET /admin/api/runtime-status` 需管理员会话，返回当前实例的运行快照并设置 `Cache-Control: no-store`。在管理台「系统设置」展开「网关运行状态」或点击刷新时读取。响应不包含数据库地址、磁盘路径或补偿内容。

| 字段 | 语义 |
| --- | --- |
| `sampledAt` / `uptimeMs` | 采样的 Unix 毫秒时间戳与进程运行毫秒数 |
| `heapUsedBytes` / `heapMaxBytes` / `gcTimeMs` | 已用堆、堆上限和进程启动以来累计 GC 毫秒数 |
| `activeConnections` / `maxConnections` / `waitingConnections` | 已借出连接数、连接池上限和等待连接的线程数 |
| `activeStreams` | 在途的流式请求数，含等待首数据的请求 |
| `pendingWrites` / `oldestPendingMs` | 待回放事件数和队首事件的等待毫秒数，队列为空时均为 0 |
| `unpersistedWrites` / `storageReady` / `diskFreeBytes` | 未确认持久化的事件数、补偿存储就绪状态与该文件系统的可用字节数 |

堆上限、GC 时间或可用磁盘空间无法采集时字段可为空或省略。磁盘空间为 `0` 表示确实没有可用空间。`unpersistedWrites` 大于零时请勿强制停止网关，应先恢复数据库或补偿存储并确认积压已处理。

### 7. 请求日志查询

`GET /admin/api/request-logs` 返回按记录 ID 倒序排列的日志数组，需管理员会话。所有筛选先在服务端执行，再应用游标与条数限制：

| 参数 | 语义 |
| --- | --- |
| `limit` / `beforeId` | 单页条数与上一页末条 ID；翻页时保持其他查询参数不变 |
| `from` / `to` | 毫秒时间戳，开始包含、结束不包含；不传表示全部保留日志 |
| `q` | 不区分大小写的字面子串，最长 2000 字符；覆盖请求与追踪 ID、模型、渠道与密钥名称、错误信息、IP 和 User-Agent；`%` / `_` 不作为通配符 |
| `channelId` / `model` | 渠道 ID 与请求模型精确匹配；`channelId=__unrouted__` 仅查询未路由请求 |
| `clientKeyId` / `upstreamModel` / `protocol` | 依次按调用方密钥 ID、上游模型与入站协议精确筛选，与用量报表维度对应 |
| `errorCode` | 按用量报表 `byErrorCode` 的分组 ID 精确筛选，包含失败和取消请求 |
| `httpStatus` | 精确 HTTP 状态码、`2xx` 或 `4xx_5xx` |
| `outcome` | `success`、`recovered`、`failed`、`cancelled`、`other` 或 `abnormal`（失败与取消） |

返回的 `outcome` 区分最终请求结果与 HTTP 状态：HTTP 200 后发生流式错误仍为 `failed`；重试后成功为 `recovered`，冷却跳过不算上游调用；客户端取消或断开为 `cancelled`。

`GET /admin/api/request-logs/filter-options` 返回 `{channels, models, statuses}`，每项为 `{value, label}`。选项仅受 `from` / `to` 限制，覆盖该范围内的全部日志，不限于当前已加载页。名称优先使用当前配置，删除后回退到历史快照。

管理台默认最近 24 小时，并提供最近 15 分钟、1 小时、自定义时间与全部保留日志。自定义结束时间包含所选整分钟，界面显示浏览器本地时区。查看详情时暂停自动刷新，关闭后恢复原间隔。

---

### 8. 用量报表

`GET /admin/api/usage-report` 返回 `from` / `to` 毫秒时间戳范围内的请求、token、费用、趋势和维度聚合（当前接口两端均包含，最长 30 天）。可按 `clientKeyId`、`channelId`、`model`（上游模型）、`protocol` 精确筛选，并用 `timezoneOffsetMinutes` 指定趋势桶的固定 UTC 分钟偏移（范围 -840 至 840）。管理台提供 15 分钟刻度的 UTC 偏移，选定偏移用于「今天」「昨天」、趋势分桶和显示时间。

`summaryOnly` 默认 `false`，仅接受小写 `true` 和 `false`。传 `true` 时仍按相同条件计算 `total`，跳过耗时分位数、趋势和维度聚合，分位数样本数为 `0`，分位值为空，趋势与分组数组为空。管理台环比查询采用此模式，上一周期与当前周期等长，结束于当前 `from` 前 1 毫秒。

完整报表的 `total` 包含以下耗时字段。

| 字段 | 语义 |
| --- | --- |
| `successfulLatencySamples` | 有效成功总耗时样本数；没有样本时为 `0` |
| `p50TotalMs` / `p90TotalMs` / `p99TotalMs` | 成功总耗时的连续分位数，单位毫秒，可包含插值小数；没有样本时为空，按现有 JSON 配置省略字段 |

样本仅包含最终 HTTP 2xx、没有网关或上游错误码且总耗时非负的请求，包含重试后成功；失败、取消、中断及其他结果不参与。数据库按当前完整筛选条件聚合，不在前端估算。真实 `0 ms` 不视为空值；既有平均耗时的统计口径不变。

管理台的错误率为每个时间桶的错误数 / 请求数，无请求桶显示为空并断线；错误分布百分比以全部错误数为分母，前六类以外合并为“其他”。费用仍按 USD 返回原始十进制字符串；界面舍入不改变 API 或 CSV 精度，悬停、聚焦或点按金额可查看原始值。

报表的错误总数、趋势和 `byErrorCode` 分组均统计 HTTP 400 及以上、网关错误码非空或上游错误码非空的请求。日志中单列为 `cancelled` 的请求（包括 HTTP 499）也计入报表错误，对应日志筛选 `outcome=abnormal`。

分组 ID 优先使用去除首尾空白的网关错误码。网关错误码为 `NULL` 或空串时，HTTP 400 及以上使用状态码，仅有上游错误码的其他请求归为 `unknown_error`。只含空格的网关错误码沿用日志的非空判定，归为 `unknown_error`。各组包含实际用量、故障转移次数、平均耗时与已知 USD 费用。组内所有金额均缺失时，`costUsd` 为空。

分组和趋势点的 `costCoverageComplete` 仅当组内每条请求均有 USD 费用和总 Token 数时为 `true`。管理台为覆盖完整且总 Token 数大于零的渠道、模型和趋势点计算每百万 Token 混合单价。选择单一上游模型并查看渠道维度时，至少有两个可比渠道才估算差额，未路由请求不参与。差额按各渠道历史用量乘以其单价与最低可比单价之差再求和。输入、输出和缓存占比会影响混合单价，该数值只供回顾历史费用。

---

## 三、调用方密钥生命周期与审计

### 严格透传与诊断

- 在调用方密钥的完整 `accessPolicy` 对象中传 `strictPassthrough: true`，可限定该密钥只能使用已开启请求透传的渠道。新建默认关闭，更新省略时保留，显式传 `false` 关闭。响应省略该字段表示关闭。无匹配授权时可返回 `403 route_access_denied`。
- `GET /admin/api/client-keys/{id}/route-preview?model=m1&protocol=responses` 返回模型、候选列表和无候选原因。可传 `transport=http|sse|websocket`，默认 HTTP。后两项用于 Responses。`excluded` 列出不符合配置或当前限制的候选与原因。预览按保存的配置和当前实例的并发、RPM、每日额度及连接数计算，冷却候选单独标记。当前周期有待结算用量且设有相应额度时，预览会提示额度暂未确认。预览不消耗名额，不补写账本，也不请求上游。未模拟客户端 IP、请求体、并发竞争或最终调度顺序。
- 请求日志的每次上游尝试可包含 `forwardingMode`（`standard`、`conversion`、`search`、`passthrough` 或 `websocket`）和 `modelRewritten`。`forwarding` 记录传输方式、查询处理方式和正文处理方式，透传时额外提供按名称统计的请求头数量，WebSocket 对应握手请求头。`billing` 保存本次尝试的用量、配置单价与 USD 金额快照。新增字段不保存头名称、头值、查询原文或请求正文。历史记录缺少字段表示未知。
- `GET /admin/api/responses-connections` 返回当前实例的连接上限、每密钥配置上限和会话清单。实际每密钥上限还受该密钥并发数约束。使用会话 ID 调用 `DELETE /admin/api/responses-connections/{id}` 可中断当前生成并断开连接。需要管理员会话及 CSRF 令牌，已结束的连接返回 404。多实例环境应向列出该会话的实例发送断开请求。
- Prometheus 指标 `gateway_responses_ws_connections`、`gateway_responses_ws_active`、`gateway_responses_ws_limit` 分别表示实例当前连接数、生成中的连接数和总上限。拒绝计数 `gateway_responses_ws_rejections_total` 按 `reason=key|instance` 区分限制来源。

### 1. 密钥创建与配额

`POST /admin/api/client-keys` 支持配置精细化限制：
- `requestsPerMinute`：按 UTC 固定分钟窗口限制单密钥每分钟请求数。
- `maxConcurrentRequests`：单密钥同时处理并发上限。
- `dailyTokenLimit`：按密钥每日重置周期限制总 Token 数（软预算，请求结束后结算）。
- `dailyUsdLimit`：按密钥每日重置周期限制 USD 费用（软预算）。
- `dailyRequestLimit`：按密钥每日重置周期限制准入请求数；准入时原子占用名额，超限直接返回 429 `daily_request_quota_exceeded`，被其他准入条件拒绝的请求不消耗名额。
- `dailyResetTimezone`：每日重置时区，IANA 时区名（如 `Asia/Shanghai`）；留空或 `null` 默认 `UTC`。
- `dailyResetTime`：每日重置时刻，`HH:mm`（00:00–23:59）；留空或 `null` 默认 `00:00`。
- `ipPolicy`：调用来源 IP 白名单和黑名单，支持 IPv4、IPv6 单个地址及 CIDR 网段，每份名单最多 256 条。

配置每日限额后，密钥列表的 `quotaUsage` 会带上毫秒时间戳 `sampledAt`、`periodStart` 和 `nextResetAt`。统计起点取本期开始和密钥创建时间中的较晚者。管理台按本期平均速度估算各项额度耗尽时间，展示下次重置或密钥到期前最早耗尽的一项。

每日重置规则按密钥单独生效：`dailyTokenLimit`、`dailyUsdLimit` 与 `dailyRequestLimit` 共享 `dailyResetTimezone` + `dailyResetTime` 计算的本地日窗口。响应始终回显规范化后的 `dailyResetTimezone` 与 `dailyResetTime`（未配置时为 `UTC` 与 `00:00`）；`quotaUsage` 增加 `dailyRequests`，仅在配置 `dailyRequestLimit` 时随准入累加。修改时区或时刻立即按新规则计算当前周期；若新旧规则对应当前周期不同，则递增该密钥的重置规则代次，旧代次账本保留审计、新窗口从空账本开始，旧请求的迟到结算仍写入原代次，不会污染新窗口。非法时区或时刻返回 400 `invalid_client_key`。

调用方密钥响应包含 `configVersion`；更新时提交读取到的 `configVersion` 可防止旧页面快照覆盖并发修改（版本不匹配返回 409 `client_key_update_conflict`）。省略 `configVersion` 的旧版客户端在启停或编辑时，未提交的额度与重置字段保留原值；新版客户端提交 `configVersion` 后可显式置空以清除对应每日规则。

创建和 `PUT /admin/api/client-keys/<id>` 更新示例：

~~~json
{
  "name": "internal-service",
  "ipPolicy": {
    "allowlist": ["203.0.113.0/24", "2001:db8::/32"],
    "denylist": ["203.0.113.9"]
  }
}
~~~

白名单为空表示不限制来源，非空时只允许匹配地址；黑名单匹配即拒绝，优先于白名单。
两份名单都为空时不增加 IP 限制。创建时省略或传入 `null` 保持默认不限制；更新时省略或传入 `null`
保留已有配置，传入完整对象替换两份名单，传入 `{}` 或两个空数组清除 IP 限制。
主机名、端口、非法地址及非法 CIDR 前缀返回 400（`invalid_client_key_ip_policy`），不保存任何部分更新。
列表、创建、更新、轮换和撤销响应均包含 `ipPolicy`；轮换或单独启停不改变 IP 限制。

所有数据面模型列表及四协议请求统一执行 IP 校验，不匹配时在请求上游或消耗配额前返回 403，
响应头为 `X-Prism-Error-Code: ip_access_denied`；错误体保持对应协议的原生格式。
来源 IP 沿用网关可信代理解析，仅当直接连接来自 `TRUSTED_PROXY_CIDRS` 时信任转发头，
未配置可信代理时只使用直接连接 IP。反向代理部署需正确配置该环境变量，不能把任意客户端网段列为可信代理。

### 2. 密钥轮换（Rotate）与永久撤销（Revoke）

- **原子轮换**：
  ```bash
  POST /admin/api/client-keys/<id>/rotate
  ```
  立即生成新明文与哈希，旧密钥即刻失效；新明文仅在响应中返回一次。
- **永久注销**：
  ```bash
  POST /admin/api/client-keys/<id>/revoke
  ```
  永久阻断此密钥所有请求并标记撤销时间，不可恢复，避免安全隐患。

### 3. 管理操作审计日志

```bash
GET /admin/api/audit-logs?limit=50&beforeId=<cursor>
```
记录所有管理写操作（POST / PUT / PATCH / DELETE）及系统自动停用事件，包含时间戳、操作人、接口动作、目标 ID、状态与来源 IP（GET 只读操作不入审计库）。
