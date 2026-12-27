# 上游请求配置：优先级与示例

上游请求配置用于设置 UA、客户端请求头、JSON 请求体补丁（`body`）和 Magpie 风格的请求体补充（`extraBody`）。两者是并列的 JSON 对象，通用层和各协议层均可配置。它作用于实际发往上游的请求，不会将 Chat、Responses、Anthropic 或 Gemini 请求互相转换。

## 渠道请求透传

在新建或编辑渠道的「协议与请求」中打开「请求透传」。新渠道和已有渠道默认关闭。管理 API 在渠道对象顶层读写 `requestPassthrough` 布尔值，更新时省略该字段会保留当前状态。开关只影响该渠道的推理请求。关闭后恢复使用已保存的请求覆盖和转换配置。

- 若某个调用方只允许原生透传，请在调用方密钥上同时启用「严格透传」。模型列表、首次选路、重试与切换渠道均会排除未开启透传的渠道。该设置沿用请求头过滤和渠道鉴权规则，不模拟客户端身份。可在密钥编辑页预览已保存的路由。
- 透传要求渠道或模型已启用客户端请求的原生协议，且对外模型 ID 与上游模型名一致。网关会从候选中排除需要转换协议或改写模型名的透传渠道。没有其他可用映射时，协议不匹配返回 `protocol_not_supported`，模型名不匹配返回 `passthrough_model_mismatch`。
- 支持 Chat Completions、Responses、Messages 和 Gemini 的流式与非流式请求。网关仍解析 JSON 做路由和校验，向上游发送原始请求体字节。请求头预设、全局与渠道请求覆盖、系统提示词替换、工具格式调整和内置搜索代理不参与透传。
- 普通查询参数保留原顺序、大小写、重复项、空值、无值项和百分号编码。例如 `a=one&b=x%20y&a=two&Flag&flag=` 保持原样。网关只解码参数名用于过滤，忽略大小写，剔除 `key`、`api_key`、`apikey`、`api-key`、`x-api-key`、`x-goog-api-key`、`token`、`access_token`、`auth`、`authorization`、`signature` 以及与上游端点已有参数同名的项。Gemini 流式端点只保留网关生成的 `alt=sse`。
- 直连、HTTP 和 SOCKS5 代理渠道都保留查询串中原有的单引号。例如 `q='a%27b'&q=%2527` 会原样转发。网关在发送前校验查询串，编码无效或代理客户端无法保留原始形式时返回 400 和 `invalid_passthrough_query`。代理渠道的单引号处理依赖 OkHttp 5.5 的内部构造接口，升级依赖时应重跑两种代理的透传回归测试。
- `Content-Type` 保留 `application/json` 和 `application/*+json` 的原始大小写、参数、引号与顺序。未提供或被 `Connection` 指定为逐跳头时使用 `application/json`。重复的类型头、非 JSON 类型和与 UTF-8 不兼容的字符集会在转发前返回 400 和 `invalid_passthrough_content_type`。
- 目标地址、渠道凭据、链路追踪和 HTTP 传输字段由网关管理。客户端鉴权、Cookie、代理来源、逐跳头和未列出的自定义请求头不会转发。请求体、允许的业务头和普通查询参数中不要放入不希望上游看到的敏感信息。
- 调用方访问范围、请求大小限制、限流、计费和日志继续生效。
- 重试按每个候选渠道自己的开关处理。如只允许原样请求，请用调用方密钥白名单限定可选渠道。此开关不验证客户端身份，模型同步、协议探测和连通性测试仍按原配置运行。

### 原生 Responses WebSocket

在渠道的「协议与请求」中启用 Responses 和「请求透传」，再打开「原生 Responses WebSocket」。管理 API 使用渠道顶层布尔字段 `responsesWebSocket`，默认关闭，更新时省略会保留原值。此开关只影响 WebSocket 连接，原有 `POST /v1/responses` 和 SSE 行为不变。

客户端向 `GET /v1/responses` 发起 WebSocket 升级，使用网关 Bearer 密钥。若前面还有反向代理，需要允许 WebSocket 升级和长连接。Codex 自定义提供商可设置 `wire_api = "responses"` 和 `supports_websockets = true`。上游使用渠道的 Responses 基础地址并追加 `/responses`，HTTP 对应 WS，HTTPS 对应 WSS。

- 网关先鉴权。调用方没有可用 WebSocket 渠道时，握手返回 426。客户端发出首个 `response.create` 后，网关才能按模型选定渠道并连接上游。两端独立握手，使用渠道凭据和下表的业务请求头白名单。上游握手响应头无法追加到已经完成的下游握手。
- 等待首条消息和轮次之间的空闲连接均计入[连接上限](configuration.md)。默认每个实例最多 128 条连接，单个密钥最多 8 条，如果密钥的并发请求上限更低则取较小值。密钥连接已满时握手返回 429，实例连接已满时返回 503。连接名额与每轮生成的请求配额分开计算。
- 每条连接固定一个同名模型、一条渠道和一个上游凭据。每轮都要求提供 `model`，检查权限、限流和额度。每个 `response.create` 单独记请求次数和用量，包含 `generate:false` 预热，按次定价的渠道会对成功预热计费。仅转发通过校验的原始 JSON 文本，单条客户端消息受 `REQUEST_BODY_LIMIT_BYTES` 限制。
- 同时只允许一轮生成。支持 `response.cancel` 取消当前响应。使用 `previous_response_id` 时只能引用本连接最近 64 个成功响应。断线后需要重新连接并提供完整上下文。上游中断时网关不会重放请求、切换凭据或转成 HTTP。
- 上游文本事件按原文回传。网关不协商上游消息压缩，读取帧头时按单条消息累计分片字节数，超过 `UPSTREAM_BODY_LIMIT_BYTES` 即断开上游。网关本地拒绝会发送 `type=error` 事件并关闭连接。空闲连接受 `IDLE_TIMEOUT_MS` 限制，每轮受现有连接、首事件、空闲和总超时限制。

### 透传请求头与响应头

在「协议与请求」打开透传后，可在「额外请求头白名单」中填写业务头名称，用逗号或换行分隔。默认留空，只使用下表的内置白名单。配置按完整名称匹配，忽略大小写。只有客户端实际提供的字段才会复制，任何被 `Connection` 指定为逐跳的字段都会排除。

例如上游要求客户端携带 `X-Agent-Feature: beta`，只需在该渠道填写 `X-Agent-Feature`。客户端传入什么值，上游就收到什么值。客户端没有发送这个头时，网关也不会补上。其他渠道的配置不受影响。

管理 API 使用顶层字段 `"requestPassthroughHeaders": ["X-Agent-Feature", "X-App-Version"]`。更新时省略该字段会保留配置，传 `[]` 清空。关闭透传后，名单保留但不生效。重试会使用新渠道的名单。每个渠道最多配置 64 个名称，每个名称最多 128 个字符，以字母或数字开头，可包含英文字母、数字、点、连字符和下划线。保存时转为小写并去重。

通配符、鉴权及 Cookie、代理来源、追踪、内部身份和网关管理的请求头不能加入额外白名单，否则保存时返回 `invalid_passthrough_headers`。仅放行确认不携带敏感信息的业务头，网关无法根据任意自定义名称判断其值是否保密。

| 适用范围 | 允许透传的请求头 |
| --- | --- |
| 全部协议 | `Accept`、`User-Agent`、`Idempotency-Key`、`X-Client-Request-Id` |
| Chat Completions 与 Responses | `OpenAI-Beta`、`Session-Id`、`Session_Id`、`Thread-Id` |
| 仅 Responses | `Originator`、`Version`、`X-Codex-Window-Id`、`X-Codex-Turn-Metadata`、`X-Codex-Turn-State`、`X-Codex-Beta-Features`、`X-Codex-Exclude`、`X-Codex-Exclude-Stream-Fields` |
| 仅 Messages | `anthropic-version`、`anthropic-beta`，透传时不会补齐缺失的版本头 |
| 仅 Gemini | `x-goog-api-client` |

Responses 透传在返回 JSON 或开始发送 SSE 时，仅回传最终选定上游的单个有效 `X-Codex-Turn-State` 和明确为 `true` 的 `X-Reasoning-Included`。失败重试的响应头不会沿用。网关不缓存轮次状态，客户端可在同一轮后续请求中携带该状态。已经发出的 SSE 响应头无法因后续流中断而撤回。

## 配置入口与保存行为

| 范围 | 管理面入口 | API 配置字段 |
| --- | --- | --- |
| 全局默认 | 系统配置 → 上游请求与系统提示词 → 请求头与请求体覆盖 | `PUT /admin/api/upstream-request-settings` 的 `overrides` |
| 渠道覆盖 | 新建/编辑渠道 → 上游请求配置 | 渠道创建/更新请求中的 `requestOverrides` |

两处均可选择通用配置或某个协议。协议键为 `chat_completions`、`responses`、`messages`、`gemini`；通用配置直接放在 `overrides` / `requestOverrides` 顶层，协议配置放在 `protocols` 下。

「配置范围」只决定正在编辑哪一层，不会切换或限制渠道路由：

- **通用配置**：应用于全部出站协议、连通性测试和协议探测。模型发现只使用请求头规则，不应用 `body` 或 `extraBody`。适合团队标识、通用 UA 等所有协议都能接受的请求头。
- **协议专用配置**：只在实际出站协议匹配时应用。可以分别给 Chat、Responses、Messages 和 Gemini 设置不同 UA、请求头和请求体参数，例如 Responses 的 `reasoning`、Messages 的 `anthropic-beta`、Gemini 的 `generationConfig`。

同一层的协议专用配置高于通用配置。完整的全局/渠道组合顺序仍是：最终预设 → 全局通用 → 全局协议 → 渠道通用 → 渠道协议。

保存后新请求立即使用新配置，重启后保留。全局写入会整体替换 `overrides`；渠道写入时，省略整个 `requestOverrides` 字段会保留原配置，传入该字段则整体替换渠道请求配置。修改其中一个协议时，也要保留还需要的其他协议规则。仅配置非空 `extraBody` 的协议也会保留；管理面切换范围不丢草稿，无效或未完成的 JSON 仍计入未保存状态，修正前不能保存。

全局配置在单实例网关启动时加载到进程内缓存，后续请求复用该快照。通过管理接口保存并完成数据库提交后立即更新缓存；保存失败时继续使用原快照，重启后重新读取持久化配置。正在进行的请求保持自己的快照，下一次请求使用新配置。

全局提交 `{"overrides":{}}` 清除全局自定义规则，恢复按协议自动预设。渠道提交 `"requestOverrides":{}` 清除渠道自定义规则并恢复全局继承；继承的全局规则仍会生效。

## 生效顺序：先选预设，再应用覆盖

### 1. 选择一个最终请求头预设

`headerProfile` 从高到低查找第一个已配置的值：

1. 渠道当前协议
2. 渠道通用
3. 全局当前协议
4. 全局通用
5. 都未配置时使用 `auto`

只选择一次预设，不会先叠加 Claude 预设再叠加 Codex 预设。因此渠道把全局的 Claude 预设改为 Codex 后，不会遗留 Claude 预设中的 `x-stainless-*` 头。管理员显式配置的自定义头仍会按下一步应用。

`auto` 也是一个明确的覆盖值。例如全局 Responses 选择 `claude`，渠道通用选择 `auto`，该渠道的 Responses 请求就恢复使用自动匹配的 Codex 预设。

### 2. 应用 UA、请求头和请求体补丁

请求头从选定的预设开始；请求体从调用方原始 JSON 和网关完成的模型映射开始。覆盖顺序如下，后面的层优先：

| 顺序（低 → 高） | 配置来源 | 应用条件 |
| --- | --- | --- |
| 1 | 选定的协议请求头预设 | 只提供请求头默认值，`none` 不提供预设头 |
| 2 | 全局通用 | 渠道继承全局时 |
| 3 | 全局当前协议 | 渠道继承全局，且存在当前协议规则时 |
| 4 | 渠道通用 | 存在对应配置时 |
| 5 | 渠道当前协议 | 存在当前协议规则时 |

**渠道通用也高于全局当前协议。** 例如全局 UA 是 A、全局 Responses UA 是 B、渠道 UA 是 C、渠道 Responses UA 是 D，则 Responses 最终使用 D；删掉渠道 Responses 的 UA 后使用 C，而不是 B。渠道两处 UA 都未设置时，才使用 B。

**预设低于所有显式 UA 和请求头配置。** 全局通用设置自定义 UA 后，单独在渠道切换 `headerProfile` 并不会清除这个 UA。要使用新预设的 UA，应清除相关自定义 UA、在更高层指定目标 UA，或关闭全局继承。

同一层先设置 `userAgent`，再设置 `headers`。因此同层 `headers` 中的 `User-Agent` 比 `userAgent` 优先；请求头名称不区分大小写。不要在两处重复配置 UA，除非确实需要这个顺序。

`inheritGlobal:false` 只跳过全局通用和全局协议两层，仍会使用渠道配置及默认协议预设。`headerProfile:"none"` 只关闭预设，仍会应用继承的自定义规则；两者作用不同。

### 3. 最后应用 extraBody

先按 **全局通用 → 全局协议 → 渠道通用 → 渠道协议** 合并 `extraBody` 规则，以字段名去除首尾空格、开头的一个 `!` 再去除首尾空格后的目标名匹配，高层规则整体取代低层规则，包括是否强制替换。随后完成所有层的 `body` 补丁，最后才将合并后的 `extraBody` 应用一次：

- 普通顶层键只补充不存在的字段。已有值即使是 `""`、`null`、`false` 或 `0` 也保留；已有对象不再递归补充其成员。
- `!字段名` 强制替换整个顶层值，不合并旧对象；`null` 是发送给上游的显式值，普通补充和强制替换都不会将它解释为删除。
- `body` 补丁写入的值也视为已有值，普通补充保留它，`!` 才能替换它。`body` 删除字段后，普通补充可以重新添加该字段。
- 未配置 `extraBody` 或配置为空对象时，不自动补充任何字段或缓存键。

例如全局 `extraBody:{"!metadata":{"source":"global"}}` 被渠道 `extraBody:{"metadata":{"source":"channel"}}` 覆盖后，最终规则是普通补充，已有 `metadata` 会被保留。若最终规则是 `{"!metadata":null}`，则整个 `metadata` 变为 JSON `null`。

## 各协议自动预设

`auto` 按实际出站协议选择，不根据模型名称猜测，也不受渠道使用 Bearer 或 API key 鉴权的影响。

| 出站协议 | `auto` 选择 | 内置默认 UA |
| --- | --- | --- |
| `messages` | `claude`（Claude Code） | `claude-cli/2.1.312 (external, cli)` |
| `chat_completions` | `codex` | `codex-tui/0.180.0 (Ubuntu 26.4.0; x86_64) VTE/8400 (codex-tui; 0.180.0)` |
| `responses` | `codex`，原生 Codex 请求优先保留客户端头 | `codex-tui/0.180.0 (Ubuntu 26.4.0; x86_64) VTE/8400 (codex-tui; 0.180.0)` |
| `gemini` | `google`（Google Gen AI SDK） | `google-genai-sdk/2.32.0` |

Claude 预设还提供 `x-app` 和 `x-stainless-*`；Codex 提供 `originator` / `version`；Google SDK 提供 `x-goog-api-client`。完整预设头可在管理面展开查看，也可从 `GET /admin/api/upstream-request-settings` 响应的 `profiles` 获取。

### 原生 Codex 的 Responses 请求

入站和出站都是 Responses，且最终 `headerProfile` 为 `auto`（默认）时，网关会检查 `User-Agent` 和 `originator`。UA 以 Codex 开头且来源为已知的 Codex 客户端（如 `codex-tui`、`codex_exec`、`Codex Desktop`）时，流式和非流式请求都保留原始 UA 和来源。没有显式覆盖时，客户端未发送 `version`，网关也不会从预设或 UA 补入版本号。客户端声明仅用于判断协议兼容性，不能证明调用方身份。

Codex 自动透传只额外读取下列请求头，原样转发其中合法、非空、单值且未在 `Connection` 中声明的字段。客户端值里的模板变量不会被展开。已有的会话亲和和渠道鉴权规则保持不变。例如，使用 `anthropic` 鉴权的渠道仍可从客户端读取 `anthropic-version`。

- 会话和请求关联使用 `session-id`、`session_id`、`thread-id`、`x-client-request-id`、`x-codex-window-id`、`x-codex-turn-metadata`、`x-openai-subagent` 和 `x-codex-parent-thread-id`。
- 版本及功能协商使用 `version`、`x-codex-beta-features`、`x-codex-exclude`、`x-codex-exclude-stream-fields` 和 `x-openai-internal-codex-responses-lite`。

全局和渠道的显式覆盖、删除仍然优先。要关闭自动透传，可在 Responses 层显式选择 `codex` 使用预设，或选择 `none` 关闭预设。跨协议转换、模型发现和连通性测试均不会自动透传这些客户端头。原生工具定义的处理见[工具 Schema 出站规范化](protocol-conversion.md#工具-schema-出站规范化)。

网关继续使用渠道密钥和自身的传输配置，不透传调用方凭据、Cookie、账号头或独立的安装 ID 头。`x-codex-turn-metadata` 和请求体中的 `client_metadata` 可能包含会话、安装标识等信息。可通过 `headers` 将对应请求头设为 `null`，该操作不会删除请求体中的同名字段。

### 动态预设目录

网关每小时检查 Claude Code npm 包、Codex GitHub Release 和 Google Gen AI SDK npm 包的最新版本，并将版本写入完整请求头模板。刷新结果持久化到 PostgreSQL；远端失败时继续使用最近成功快照，进程重启后也不会丢失。当前请求只在开始时读取一次快照，因此同一请求的所有故障转移尝试共用该目录快照。

内置 Codex 预设自动刷新时，只更新 UA 中的两处 Codex 版本号和 `version` 请求头。`originator` 固定为 `codex-tui`，系统、架构和终端信息保持不变。例如升级到 `0.181.1` 后，UA 为 `codex-tui/0.181.1 (Ubuntu 26.4.0; x86_64) VTE/8400 (codex-tui; 0.181.1)`。

管理面的「动态预设目录」可以立即刷新、查看当前与历史版本，并固定某个完整请求头快照。固定版本不会随自动刷新变化；恢复「跟随最新版本」后会立即采用历史中按抓取时间排序的最新快照，无需等待下一次刷新。每个 profile 保留最近 20 个版本。

刷新配置：

| 环境变量 | 默认值 | 说明 |
| --- | --- | --- |
| `UPSTREAM_HEADER_REFRESH_ENABLED` | `true` | 是否启动后台自动刷新 |
| `UPSTREAM_HEADER_REFRESH_INTERVAL_MS` | `3600000` | 刷新间隔，范围 60000..604800000 毫秒 |

| `UPSTREAM_HEADER_CATALOG_URL` | 空 | 可选的 HTTPS manifest，用于覆盖完整请求头 |

manifest 格式如下。只接受已知的 `claude`、`codex`、`google` ID；每个 profile 必须包含 `User-Agent`，且不能覆盖鉴权、Host、长度、编码、连接和 Trace 等网关管理头：

```json
{
  "schemaVersion": 1,
  "profiles": [
    {
      "id": "codex",
      "name": "Codex",
      "version": "0.150.0",
      "headers": {
        "User-Agent": "codex_cli_rs/0.150.0 (Linux; x86_64)"
      },
      "source": "github:openai/codex"
    }
  ]
}
```

管理 API：`POST /admin/api/upstream-request-settings/header-catalog/refresh` 立即刷新；`PUT /admin/api/upstream-request-settings/header-profiles/{id}/pin` 以 `{"version":"..."}` 固定版本；`DELETE` 同一路径恢复最新版本。

规范 Codex UA（例如 `codex_cli_rs/0.150.0 (Linux; x86_64)`）更新版本时，Codex 预设会自动配对 `originator` / `version`；任何层显式设置或删除这两个头时，以显式配置为准。其他预设的版本头需要按需单独覆盖。

模型发现请求不属于生成协议，其协议上下文按以下顺序选择：

1. 渠道已声明且配置了鉴权覆盖的 Gemini 协议，其次是 Messages 协议。
2. 旧版渠道级特殊鉴权：`authType=google` 选择 Gemini，`authType=anthropic` 选择 Messages。
3. 按渠道声明的协议顺序，选择第一个配置了鉴权覆盖的其他协议。例如渠道默认 `authType=bearer`，仅配置 `responses: google` 覆盖时，模型发现选择 Responses，并使用 Google 鉴权。
4. 渠道唯一声明的协议；多个协议仍无法确定时，只应用通用覆盖。

确定上下文后，使用该协议的鉴权覆盖，未覆盖时继承渠道级 `authType`；自动预设按实际选择的鉴权类型识别。Gemini 上下文仍保留分页与 `models/` 前缀处理，普通协议覆盖不会抢占旧版 Google / Anthropic 渠道的模型发现。

模型发现 API 中省略 `protocols` 或提交 `protocols:[]` 都表示未指定，回退到已保存渠道的协议；新渠道没有已保存协议时，按上述鉴权规则判断。非空列表仍会校验协议名称，并优先使用这次提交的协议。保存渠道时仍要求至少勾选一个协议。

## 模型发现、协议探测与地址约定

`baseUrl` 是包含上游要求的版本路径的基础地址，不包含 `/models`、`/chat/completions` 等端点。生成与模型发现都在它后面追加端点，不会猜测或补充版本；兼容上游可使用其自身要求的路径。

| 上游 | `baseUrl` 示例 | 模型发现 URL |
| --- | --- | --- |
| OpenAI | `https://api.openai.com/v1` | `https://api.openai.com/v1/models` |
| Anthropic | `https://api.anthropic.com/v1` | `https://api.anthropic.com/v1/models` |
| Google Gemini | `https://generativelanguage.googleapis.com/v1beta` | `https://generativelanguage.googleapis.com/v1beta/models` |

Google 官方根地址 `https://generativelanguage.googleapis.com` 和完整模型列表地址 `https://generativelanguage.googleapis.com/v1beta/models` 都不应填入 `baseUrl`；前者缺少版本，后者会重复追加端点。使用其他版本时需确认上游支持该版本。

Gemini 模型发现每页请求 `pageSize=1000`，通过 `nextPageToken` 拉取后续页面，去掉模型 ID 的 `models/` 前缀后跨页去重并排序。每页使用相同的渠道凭据及请求头覆盖。整个发现过程共享 15 秒超时和 2 MB 响应大小上限；后续页失败、累计超限或返回重复分页标记时，整个发现返回错误，不返回不完整列表。GET 模型发现不应用 `body` 或 `extraBody`，只为请求头变量创建独立会话；同次发现的分页复用该会话。

例如保存前发现 Google 模型：

```bash
curl -b cookies.txt -X POST http://localhost:8080/admin/api/channels/model-discovery \
  -H 'X-CSRF-Token: <csrf>' -H 'Content-Type: application/json' \
  -d '{"baseUrl":"https://generativelanguage.googleapis.com/v1beta","credential":"<google-api-key>","authType":"google","protocols":["gemini"],"requestOverrides":{"protocols":{"gemini":{"headerProfile":"google"}}}}'
```

管理面「探测协议」是主动发现操作：会请求 Chat、Responses、Messages、Gemini 四种端点，包括尚未勾选的协议，帮助填写渠道支持协议。每个协议最多输出 1 token，可能产生少量费用；结果在编辑界面预选支持协议，保存后才修改渠道配置。数据面请求始终只选择声明了对应协议的渠道。

Gemini 入站兼容 `?key=<gateway-key>`，出站仅使用渠道凭据。标准模式不转发调用方查询参数，透传模式会过滤 `key` 等鉴权参数并保留普通参数。应用访问日志只记录方法、路径、状态和耗时。使用反向代理或外部追踪时，也应将访问日志配置为不记录查询参数。支持请求头的调用方可使用 `x-goog-api-key` 或 Bearer 鉴权。

## 字段如何继承、覆盖和删除

| 配置 | 含义 |
| --- | --- |
| `headerProfile` / `userAgent` 省略或为 `null` | 本层不覆盖，继续使用较低层的值 |
| `userAgent:""` | 显式清空 UA；管理面对应「清空 User-Agent」 |
| `headers:{"X-App":"cli"}` | 设置或替换该请求头 |
| `headers:{"X-App":null}` | 删除较低层设置的该请求头；更高层仍可重新设置 |
| `headers:{}` / `body:{}` / `extraBody:{}` | 本层没有对应规则，保留较低层效果 |
| `body:{"store":false}` | 将请求体的 `store` 改为布尔值 `false` |
| `body:{"store":null}` | 删除请求体的 `store` 字段，而不是发送 JSON `null` |
| `extraBody:{"store":false}` | 仅当所有 `body` 补丁完成后仍无 `store` 字段时补充 `false` |
| `extraBody:{"!metadata":{"source":"gateway"}}` | 整体替换顶层 `metadata`，不递归合并 |
| `extraBody:{"!store":null}` | 将 `store` 显式设置为 JSON `null`，不删除 |

`body` 采用 RFC 7396 JSON Merge Patch：对象逐层合并，数组和标量整体替换，`null` 删除对象成员。各层依次对当前请求体应用补丁，不会先把所有补丁简单拼成一个对象。每次故障转移都会从原始请求重新应用全局规则与本次渠道规则，不携带上一个渠道的改写。

UA 删除有特殊处理：`userAgent:""` 或 `headers:{"User-Agent":null}` 都会发送空 UA 值，避免 Java HTTP 客户端补回默认 UA。只选 `none` 不等于清空 UA。

管理面 UA 输入框留空表示本层不覆盖，不表示删除。通用请求体补丁会作用于全部协议；`reasoning`、`max_tokens`、`generationConfig` 等协议专用字段应放在相应的 `protocols` 规则中，以免其他协议拒绝参数。

## 会话变量与 prompt_cache_key

`headers` 的字符串值，以及 `extraBody` 值中的字符串（包括嵌套对象和数组），支持 `${sessionId}`、`${threadId}`、`${subagentId}`。字段名不展开，`body` 仍按原来的 RFC 7396 补丁语义处理；管理面只保存模板，变量由后端按请求展开。

| 变量 | 来源 |
| --- | --- |
| `${sessionId}` | 优先沿用原生客户端会话头的值，不再哈希；没有会话头时，由最早的用户消息与 `clientKey.id` 通过 SHA-256 稳定派生，不发送消息明文，并按调用方隔离；也没有用户消息时生成随机会话 |
| `${threadId}` | 优先解析 `x-codex-turn-metadata` 头（缺省时取 `client_metadata["x-codex-turn-metadata"]` JSON 字符串）中的 `thread_id`；其次使用 `thread-id` 头，否则使用 `sessionId` |
| `${subagentId}` | 使用 `x-claude-code-agent-id`，没有时为空串 |

同一个出站请求的请求头与 `extraBody` 共用变量值，故障转移继续使用该请求的会话。连通性测试、协议探测每次使用独立随机会话，请求头和请求体保持一致；模型发现也使用独立会话，但只展开请求头变量，不发送 `extraBody`。

**`prompt_cache_key` 是请求体字段，不是请求头。** 建议仅在 Responses 层的「请求体补充（extraBody）」填写：

```json
{"prompt_cache_key":"${sessionId}"}
```

这样仅在调用方和 `body` 补丁均未设置该字段时补充会话键。若确实需要覆盖已有值，使用 `{"!prompt_cache_key":"${sessionId}"}`。

网关选路也会使用请求体中显式提供的 `prompt_cache_key`，或在没有它时使用稳定会话标识（显式会话头或按首条用户消息派生的调用方会话）；只由 `extraBody` 注入的字面键不参与选路。两者通常都指向同一个 `${sessionId}`，因此缓存亲和与上游缓存键能保持一致。

## reasoning_content 与 developer 角色（自动处理，无配置项）

这两项曾经是可选的渠道级策略，现在与 magpie 一致，由网关按上游自动判断，不再出现在请求覆盖配置里。

**reasoning_content**：DeepSeek 等思考模型要求工具调用轮回传 assistant 的 `reasoning_content`，缺失时上游直接返回 400。网关在发往 Chat Completions 上游前处理：

- 触发条件：上游 host 含 `deepseek`，或模型名含 `deepseek`、`reasoner`、`r1`、`qwq`、`thinking`；host 指向 Mistral 时完全不处理（它会以 `extra_forbidden` 拒绝该字段）。
- 作用范围：只有工具轮——assistant 消息带非空 `tool_calls`，或紧跟在 `tool` 消息之后的那一条回答。普通问答轮不改写，DeepSeek 并不要求它们的思考内容。
- 取值优先级：已有 `reasoning_content` → `reasoning` → `reasoning_details[].text` / `summary` → `content` 中的 `<think>` 标签 → 回退为单个空格 `" "`（空串会被中转丢弃）。
- 从 `reasoning` 搬移时删除 `reasoning` 字段：把它和 `reasoning_content` 当同一个读的自建 DeepSeek 会以 `duplicate field reasoning` 拒绝。

**developer 角色**：`developer` 是 OpenAI 替代 `system` 的新角色，部分 OpenAI 兼容上游只接受 `system`、`user`、`assistant`、`tool`。网关对 Chat Completions 上游无条件把 `messages[].role=developer` 改写为 `system`；Responses 保持原样，因为 Codex 客户端与中转依赖这个形状。

两类的拒绝（思考内容未回传、`developer is not one of …`）都计入[形状拒绝](routing-and-resilience.md#四候选故障转移与冷却机制candidate-cooldown)：请求会故障转移到下一个候选渠道，但不会让当前渠道进入冷却。

## 示例 1：全局保留自动预设，只覆盖 Responses 参数

完整请求见 [upstream-request-global.json](examples/upstream-request-global.json)。该配置保留各协议自动 UA，为全部请求加入团队标识，仅为 Responses 设置推理强度与 `store`，并在缺少 `prompt_cache_key` 时补充会话键。

```json
{
  "overrides": {
    "headerProfile": "auto",
    "headers": {
      "X-Gateway-Team": "platform",
      "X-Remove": "global-default"
    },
    "protocols": {
      "responses": {
        "headers": {
          "X-Client": "global-responses"
        },
        "body": {
          "store": false,
          "reasoning": {
            "effort": "high",
            "summary": "auto"
          }
        },
        "extraBody": {
          "prompt_cache_key": "${sessionId}"
        }
      }
    }
  }
}
```

以下命令从仓库根目录运行。先登录管理面取得 `cookies.txt`，把 `gw_csrf` Cookie 值替换到 `<csrf>`；登录示例见 [README](../README.md)。

```bash
curl -b cookies.txt -X PUT http://localhost:8080/admin/api/upstream-request-settings \
  -H 'X-CSRF-Token: <csrf>' -H 'Content-Type: application/json' \
  --data-binary @docs/examples/upstream-request-global.json
```

## 示例 2：渠道继承全局，再覆盖 UA、请求头和嵌套参数

[upstream-request-channel.json](examples/upstream-request-channel.json) 是可用于创建渠道的完整请求，包含基础地址、协议、模型映射与密钥。先将上游地址、凭据和模型名替换成实际值；`codex_cli_rs/0.150.0` 是自定义版本示例，不是当前默认预设版本。

其中的请求覆盖为：

```json
{
  "requestOverrides": {
    "inheritGlobal": true,
    "userAgent": "my-channel-client/1.0",
    "headers": {
      "X-Gateway-Team": "channel-a",
      "X-Remove": null
    },
    "protocols": {
      "responses": {
        "userAgent": "codex_cli_rs/0.150.0 (Linux; x86_64)",
        "headers": {
          "x-client": "channel-responses"
        },
        "body": {
          "store": null,
          "reasoning": {
            "effort": "medium",
            "summary": null
          }
        }
      }
    }
  }
}
```

```bash
curl -b cookies.txt -X POST http://localhost:8080/admin/api/channels \
  -H 'X-CSRF-Token: <csrf>' -H 'Content-Type: application/json' \
  --data-binary @docs/examples/upstream-request-channel.json
```

结合示例 1，发往该渠道的 Responses 请求最终包含：

| 字段 | 最终值 | 原因 |
| --- | --- | --- |
| `User-Agent` | `codex_cli_rs/0.150.0 (Linux; x86_64)` | 渠道 Responses 高于渠道通用及预设 |
| `originator` / `version` | `codex_cli_rs` / `0.150.0` | 与规范 Codex UA 自动配对 |
| `X-Gateway-Team` | `channel-a` | 渠道通用覆盖全局通用 |
| `X-Client` | `channel-responses` | 渠道协议覆盖全局协议，名称大小写不影响匹配 |
| `X-Remove` | 不发送 | 渠道通用显式删除 |
| `reasoning.effort` | `medium` | 渠道协议覆盖全局协议 |
| `reasoning.summary`、`store` | 请求体中不包含 | 渠道协议补丁删除这些字段 |
| `prompt_cache_key` | 原值；缺失时为本次 `sessionId` | 全局 Responses 的普通补充保留已有值 |

`model` 仍按渠道映射从 `custom-reasoner` 改为 `upstream-model`；其他未命中的请求体字段保留。

## 示例 3：渠道关闭全局继承与预设，并清空 UA

[upstream-request-isolated-channel.json](examples/upstream-request-isolated-channel.json) 提供完整创建请求，其覆盖配置为：

```json
{
  "requestOverrides": {
    "inheritGlobal": false,
    "headerProfile": "none",
    "userAgent": "",
    "headers": {
      "X-Client": "isolated"
    },
    "protocols": {
      "responses": {
        "body": {
          "store": false
        }
      }
    }
  }
}
```

该渠道不会收到示例 1 的全局团队头、全局 Responses 推理参数或客户端预设头，只应用自己的请求覆盖；UA 发送空值。网关仍使用渠道密钥鉴权，并管理必要的传输头与 `traceparent`。创建命令与示例 2 相同，将文件路径换成 `docs/examples/upstream-request-isolated-channel.json`。

## 校验与管理测试

- 请求头与 UA 必须合法；每层最多 64 个请求头，每个值最多 8192 字符。包含所有 `extraBody` 在内的整体请求覆盖配置最多 64KB（UTF-8），`body` 和 `extraBody` 均最多嵌套 32 层。
- `body` 补丁仍只禁止修改顶层 `model` / `stream`。`extraBody` 额外拒绝空字段名、规范化后重复目标名（如 `foo` / `!foo` 或首尾空格变体），以及保留字段 `model`、`stream`、`messages`、`input`、`contents`、`system`、`systemInstruction`、`system_instruction`、`instructions`、`tools`；`!` 和空格不能绕过校验，嵌套对象的成员不受这份顶层保留名单限制。
- 请求头不能覆盖鉴权、Cookie、Host、连接/长度/类型/编码头及 `traceparent`。`Content-Encoding` 和 `Accept-Encoding` 均禁止设置或删除：网关发送明文 JSON，并按明文解析上游 JSON/SSE，不支持通过覆盖请求头要求压缩。凭据通过渠道密钥配置，模型名通过模型映射配置。
- 生成请求、连通性测试和协议探测均先完成所有 `body` 补丁，再应用合并后的 `extraBody`；模型列表只使用请求头规则。改写后的生成请求仍受请求体大小上限约束。
- 模型发现支持尚未保存的渠道请求头规则；连通性测试和协议探测使用已保存规则，编辑后先保存再测试。输出预算仍分别限制为 128 / 1 token，包括 Chat 的 `max_completion_tokens`。
- 上游必须兼容当前请求协议与渠道配置的静态 API 密钥鉴权方式。
