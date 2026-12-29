# 协议转换

## 入口与方向

支持 OpenAI Chat Completions、OpenAI Responses、Anthropic Messages 与 Google Gemini **四协议、六组双向（共 12 个有向请求方向）**的直接转换。这里的“互通”仅限下述可映射能力，不代表所有供应商扩展、思考签名或状态功能无损互转。

`ProtocolConversion` 保留代理层调用入口，跨协议时由 `ProtocolConverterRegistry` 按 `(inbound, outbound)` 精确选择转换器。同协议不经过注册表：请求仍经过模型改写、显式请求覆盖与公共出站规范化，响应和 SSE 保持原生透传。跨协议流按事件增量转换，存在事件与协议生命周期状态缓冲，不承诺零缓冲。

| 转换器 | 调用方请求 | 上游请求 | 返回给调用方 |
| --- | --- | --- | --- |
| MessagesToChatCompletion | Messages | Chat Completions | Messages |
| ChatCompletionToMessages | Chat Completions | Messages | Chat Completions |
| ResponsesToChatCompletion | Responses | Chat Completions | Responses |
| ChatCompletionToResponses | Chat Completions | Responses | Chat Completions |
| MessagesToResponses | Messages | Responses | Messages |
| ResponsesToMessages | Responses | Messages | Responses |
| ChatCompletionToGemini | Chat Completions | Gemini | Chat Completions |
| GeminiToChatCompletion | Gemini | Chat Completions | Gemini |
| MessagesToGemini | Messages | Gemini | Messages |
| GeminiToMessages | Gemini | Messages | Gemini |
| ResponsesToGemini | Responses | Gemini | Responses |
| GeminiToResponses | Gemini | Responses | Gemini |

转换器名称表示**请求方向**；同一转换器的 `convertResponse` 和 `streamConverter` 处理相反的返回方向。新增方向需实现 `ProtocolConverter` 并加入注册表，不允许自动组合其它方向形成隐式中转。

## 接口与职责

- `ProtocolConverter` 声明 `inbound`、`outbound`，提供 `convertRequest(request, upstreamModel)`、`convertResponse(response, model)`、`streamConverter(model)`。
- 请求转换使用实际上游模型名；跨协议响应使用调用方的对外模型 ID。转换只操作 JSON，不发网络请求，也不选择渠道。
- 每次调用 `streamConverter` 都创建独立会话，使用 `feed(line)` 输入 SSE 行，按空行分隔的完整事件解析，最后调用 `finish()` 冲刷尚无空行分隔的末尾事件；事件级缓冲、工具参数/生命周期状态与末尾用量处理不等于整流攒完后回放，也不是零缓冲。结束后再次输入或结束均不重复输出终止事件。
- 流式解析器与编码器按协议分别实现，共享协议中立的 `StreamEvent`、`FinishReason`、`TokenUsage`，不使用 Chat Completions JSON 或 Chat 事件作为中间协议。Messages ↔ Responses 的普通请求和响应也直接映射。
- 转换后的 Chat 工具索引按首次出现顺序连续编号；Responses 输出完整的项与内容生命周期，增量和完成事件复用稳定的项 ID，并提供递增事件序号。流式失败通过 `response.failed.response.error` 返回。
- 跨协议 SSE 单个事件最多累计 1 MiB UTF-8 数据（含多行数据间的换行）；上游行读取也有长度限制。超长行返回不可重试的 upstream_event_too_large；响应已提交时先通过流转换器的 fail(message) 输出调用方协议的失败帧，再关闭流，不伪造成功完成。fail、finish 与后续 feed 在会话结束后均不重复输出终止事件。原生透传不受本次限制变更影响。
- 认证、上游 URL、请求覆盖、限流、冷却、重试、响应提交时机、日志和计费仍属于现有代理层。HTTP 状态码与流内错误状态码继续分别记录。
- 流转换器通过只读的 failed 状态区分正常结束与失败。代理在前缀、增量输入及 EOF 冲刷后检查失败状态并停止继续读取；优先保留已识别的上游错误（如 messages_failed、responses_failed）及诊断，仅在没有具体错误时记录 protocol_conversion_failed，不被后来的正常终止行或 stream_interrupted 覆盖。
- 流式工具调用从未收到非空参数时，在结束前补齐 {} 增量，确保客户端累计结果与完成快照一致；Responses 项初始 arguments 仍为空，不提前伪造参数。上游流错误文本最多保留 2048 个字符。
- Responses 转 Messages 时忽略空文本消息，避免生成空 text 块；非空文本和工具调用、结果仍按原始顺序转换。

## 工具 Schema 出站规范化

- 四协议共用出站处理，在协议转换、全局及渠道请求覆盖之后，仅为工具对象 Schema 中缺失或为 `null` 的 `required` 补入 `[]`；不新增管理选项。新增字段计入最终请求体大小限制。
- [原生 Codex 的 Responses 请求](upstream-request-overrides.md#原生-codex-的-responses-请求)使用自动预设时，保留客户端的工具定义，避免补入 `required: []` 影响上游精确匹配。管理员通过 `body.tools` 改写工具时，仍按普通规则规范化替换后的定义。模型映射、其他请求覆盖和最终大小限制照常生效。
- 其余 Responses 请求也保留 `collaboration` 命名空间的工具 Schema，普通函数工具与自定义命名空间按上述规则补齐。
- 已有 `required` 数组及非 `null` 的错误类型均保持原样；不改写 `strict`、`additionalProperties`、工具说明、消息、调用参数或业务元数据，也不为缺失的整个参数 Schema 伪造对象。
- 只按工具声明和已知 Schema 关键字遍历。`$defs` 与 `definitions` 均视为跨方言的可复用 Schema 容器，包括未引用的定义；`default`、`examples`、`enum`、`const` 和未知扩展中的数据不递归清洗。不解析、展开或改写 `$ref`，不获取外部引用。
- 显式声明 draft-04 及更早版本的 JSON Schema 或 Hyper-Schema 时，保留该 Schema 子树，避免生成旧方言不接受的空 `required` 数组。
- 规范化仅作用于出站副本；原始请求日志沿用现有采集开关、大小限制和权限，保留规范化前的请求原文。

## 响应提交与失败边界

- 流式故障转移以**首数据触发的响应提交**为边界，而不是第一个有语义的文本 Token。首数据可能是角色、工具、思考或协议生命周期事件；即使转换器尚在缓冲事件、调用方还没有看到文本，响应一旦提交就不再切换候选或重放响应。
- 提交前的可重试上游失败可按代理规则回退；上游 Shape Refusal（422 或错误文本命中词表的 400）可换候选，但不触发故障冷却。常规参数错误、本地不支持的转换字段和超大事件等不可重试错误不做无条件回退。
- 提交后发生转换失败或流中断时，尽力输出调用方协议的失败事件或关闭流，不伪造成功终止；HTTP 状态与流内失败分开记录。末尾事件去重只保证当前转换会话的终止输出，不代表请求、日志或计费的 exactly-once。
- 转换会话和密封推理携带缓存均属单实例状态，不能因数据库共享而跨副本续接。日志异步 best effort，不是必达财务账本；每日额度按各密钥重置规则计算的准入周期归属、请求结束后使用单次取价费用快照结算，日志消费者不二次算价，结算失败只通过指标/日志/告警处置，不重放已完成响应或自动补账，详见 [计费与用量核算](billing.md)。

## 支持边界

不增加管理端选项或数据库字段，协议能力限定在四种协议本身能表达的范围内：

| 能力 | 行为 |
| --- | --- |
| 文本、系统提示、输出 token 上限、采样参数 | 按目标协议字段映射；转换到 Messages 时缺失 token 上限默认 4096，启用思考时必要时提高到预算加 1 |
| 系统消息 | Messages 的 `messages[].role=system/developer` 在转换到 Responses 时折叠：对话开始前并入 `instructions`，已出现 user/assistant 后转为当前位置的 user `<system-reminder>`，不把 `system/developer` 角色透传到 Responses `input` |
| 函数工具、选择工具、工具调用与结果 | 映射声明、调用 ID、参数及结果；直接转换保留文本和工具项目的原始顺序；Responses → Chat 将连续工具调用合并到同一条 assistant 消息，并保留其前置 assistant 文本，不跨工具结果或其它角色合并。Messages 的并行 tool_use 若被拆到连续多条 assistant 消息，转换前先合并成一条，避免第一条调用没有工具消息接住。工具结果里的 tool_reference 块（Claude Code 的 ToolSearch）没有对应表示，转成一句「Tool X is loaded and can be called now.」文本 |
| 并行工具开关 | Messages 的 `disable_parallel_tool_use` 与 Responses/Chat 的 `parallel_tool_calls` 对应 |
| 用量 | 统一计数后输出目标字段；Messages 缓存读写加入输入总量，Responses/Chat 输入量不重复增加缓存 |
| 思考参数 | 沿用已有 budget 与 effort 的分档近似映射，不声称无损；转换到 Messages 时保留显式 token 上限，将预算限制在上限减 1，且不低于 1024；启用思考但显式上限不大于 1024 时本地报错，不隐式提高调用方上限或关闭思考 |
| 推理响应 | Messages thinking 可转为 Responses reasoning；Responses reasoning 直转 Messages 时按可见文本还原为 thinking 块，`signature` 留空串而不伪造（对齐 magpie），没有文本也没有签名的项直接丢弃；无法表示的 redacted_thinking 仍明确报错 |
| 密封推理跨轮 | Responses 上游的 reasoning 项带 `encrypted_content` 时，转给 Messages/Chat 客户端前把该调用之前的密封推理挂到第一个工具调用 ID 上：`<call_id>__rk16__<key>`，载荷按内容哈希暂存在进程内（90 天未读取过期，最多 2048 条）。客户端把调用 ID 原样带回后还原调用 ID，并把 reasoning 项放回 assistant 轮之前；key 已丢失时只还原 ID、不补推理。载荷按渠道隔离，下一轮换到其它渠道时同样只还原 ID、不补推理——`encrypted_content` 由签发它的上游账号加密，换账号回放会被拒绝（magpie 以记住拒绝并重试处理同一问题）。Gemini 客户端没有可回传的调用 ID，不参与携带。非 Responses 客户端在带工具且要求思考时，向上游追加 `include: ["reasoning.encrypted_content"]` |
| 思考历史 | Messages → Chat 将 assistant 的 thinking 块合并为 `reasoning_content`，`redacted_thinking` 无对应表示直接丢弃；Messages → Responses 同时省略 thinking 与 `redacted_thinking`，因为 Responses 的 reasoning 项需要上游自己的加密内容，伪造会被拒绝；仅含被省略块的消息整条不输出。Messages → Gemini 将 thinking 转为 `thought` part，`redacted_thinking` 仍明确拒绝 |
| DeepSeek 工具轮 thinking | 上游为 Messages 协议且 host 或上游模型名含 `deepseek` 时，工具轮（assistant 带 `tool_use`，或紧跟只含 `tool_result` 的 user 消息）缺少 thinking 的，在内容开头补一个占位块（`thinking` 为单个空格、`signature` 为空串）；`redacted_thinking` 在该轮没有 thinking 时替换为占位，已有 thinking 时丢弃。官方 Anthropic 端点与 `claude-*` 模型不处理，按它们自己的签名规则校验 |
| 流式输出 | 文本、工具参数增量、思考增量、结束原因、末尾用量与错误；Responses reasoning 转为 Messages 的 thinking 块（`signature` 为空串，不发 `signature_delta`）、Chat 的 `reasoning_content` 增量，新的 reasoning 项开始或正文开始时收口上一个 thinking 块；`response.output_item.done` 带回 `encrypted_content` 的密封推理同样挂到下一个工具调用 ID 上；没有结束原因的 EOF 不伪造成功结束，代理层仍检测缺失终止事件的流中断 |
| 安全停止原因 | Chat `content_filter`、Responses `incomplete/content_filter` 与 Messages `refusal` 相互映射，普通响应与流式返回均不降级为自然结束 |
| Gemini | 四协议全矩阵；Gemini 的模型与 stream 位于 URL，转换后的请求体不携带 model/stream。`cachedContent`、非空 `safetySettings`、`responseModalities` 与非单候选仍明确拒绝。工具 schema 收敛到 Gemini Schema 子集：删除 `additionalProperties`、`$schema`、`$defs`、`x-*` 等字段，`const` 转 `enum`，`oneOf` 转 `anyOf`，`["string","null"]` 转 `nullable`，本地 `$ref` 展开、`allOf` 摊平成单个节点，tuple 形式的 `items`/`prefixItems` 近似为 `anyOf`，缺失 `type` 的节点按结构关键字和值域推断（Vertex 对缺 type 直接 400）。Gemini 的 `Schema.enum` 只接受字符串，非字符串枚举值放弃值域约束但保留原类型；`not`、外部或循环 `$ref`、分支全部无法转换的联合类型明确报错，不输出无类型节点；单次工具 schema 展开设有节点上限，防止引用放大耗尽资源 |
| 图片 | 用户消息和工具结果里的图片支持四协议互转：Messages `image`、Chat `image_url`、Responses `input_image`、Gemini `inlineData`/`fileData` 按 base64 或 URL 双向映射。Chat 的 tool 消息只能承载文本，工具返回的图片会移到随后的 user 消息并标注来源，紧跟用户自己的内容，避免连续两条 user 消息；Messages ↔ Responses 与 Gemini 直接把图片放进工具结果本身 |
| 文件、音频、内置工具 | 文件与音频仍不支持跨协议转换；普通模式的 Responses `web_search*` 可使用[网关搜索代理](configuration.md#web-搜索代理)。Messages 工具仅接受缺省 type 或 custom，Gemini 仅支持 functionDeclarations，其它内置工具在调用上游前明确拒绝 |
| Responses 内置 web_search | 在管理台「系统配置 → Web 搜索」或通过 `WEB_SEARCH_*` 启用搜索代理后，普通模式（`standard`）的 Responses 请求在支持 Chat 且未开启请求透传的渠道上转为 Chat 请求，包括双协议渠道。只支持 Responses 的渠道和开启请求透传的渠道保持透传。Ultra 和 Persistent 始终由原生 Responses 上游处理搜索，依赖上游的搜索能力。走代理时，网关注入普通 `web_search` 函数工具、执行搜索并多轮续写，最终编码为 `web_search_call`。客户端用 `tool_choice` 强制 `web_search*` 或未指定 `tool_choice` 时，首轮强制调用合成函数搜索一次，后续轮次降级为 `auto`；客户端显式指定其它 `tool_choice` 时保持原样。`filters.allowed_domains` 会传给搜索后端（Tavily `include_domains`、Exa `includeDomains`），并按域名后缀再过滤一次结果。上游返回的 `refusal` 保留为 Responses 的拒绝内容项。流式请求先发 `response.created`，搜索与文本产出时增量发送，不在最终回答完成后一次性回放。未配置搜索后端时，跨协议转换仍拒绝内置搜索工具 |
| Responses `additional_tools` | Codex "Responses Lite" 形状（gpt-6 / gpt-5.6 等）把全部工具放在 `input` 首项 `additional_tools`，不发 `tools` 字段；只有 OpenAI 后端认识该项，其它上游直接 400 且 Codex 不重试。跨协议转换前把该项抬升为请求级 `tools`：`functions` namespace 平铺、同名工具去重、同名 namespace 合并、历史调用项去掉 `namespace` 标记（参照 magpie 的 liftAdditionalTools）。搜索代理同样感知该形状：`additional_tools` 里的 `web_search` 参与搜索检测、`filters.allowed_domains` 读取与合成工具命名，剥离在抬升后统一执行 |
| Responses 状态续接与存储 | 拒绝 `previous_response_id`、`store=true`、非空 `include`、自动 `truncation`；允许原有无副作用默认值 |
| 结构化输出 | Chat ↔ Responses 保留已有映射；转换到 Messages 仍拒绝 |
| Messages 专有扩展 | `context_management`、`output_config` 等仍明确报错，不通过删除字段绕过 |

未知请求顶层字段及已知不可转换能力抛出带字段路径的 `ProtocolConversionException`。本地请求转换失败不发往上游，不消耗上游尝试次数；响应转换错误和流中断保持现有处理规则。这里不承诺所有供应商扩展字段、思考签名或不同协议特性之间能够无损互转。

## 验证

`ProtocolConversionTest` 保留既有回归；`ProtocolConversionContractTest` 覆盖十二方向接口、透传、末帧、错误、异常 EOF 和会话隔离；`MessagesResponsesConversionTest` 覆盖直转顺序、工具参数、缓存用量与不支持字段；`ReasoningCarryTest` 覆盖密封推理在调用 ID 上的跨轮往返（含流式）、`include` 注入时机与 key 丢失后的降级；`MessagesThinkingNormalizerTest` 覆盖 DeepSeek 工具轮占位 thinking 与其它厂商的逐字节不变；`ToolImageConversionTest` 覆盖工具结果图片的重定位、并行工具结果、历史轮次与各协议间图片映射；`AdditionalToolsTest` 覆盖 `additional_tools` 抬升、namespace 平铺、去重与 Responses→Chat/Messages/Gemini 全链路。`ProtocolConversionIntegrationTest` 覆盖非 Gemini 三协议间六方向的普通和流式请求、实际出站端点及尝试日志；`GeminiNativeIntegrationTest` 另覆盖 Gemini 原生流和 Chat ↔ Gemini 数据面转换。四协议 12 个方向的接口契约覆盖不等同于每个方向都有完整数据面集成测试。
