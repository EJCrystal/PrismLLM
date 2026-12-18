# 按渠道模型可选覆盖出站协议

## 决策

在渠道授权模型表 `channel_models` 新增可空列 `protocols`（Flyway V100，`VARCHAR(100)`，逗号分隔协议值），并在渠道 API 的 `modelMappings[]` 中暴露可选字段 `protocols: string[] | null`。

- `null`（默认）：继承渠道级 `protocols`，既有渠道和模型行为保持不变。
- 非空列表：显式覆盖该上游模型在该渠道上允许使用的出站协议有序子集，顺序即跨协议转换优先级。列表中的每一项都必须是渠道已启用的协议；提交空数组 `[]`、未知协议或渠道未启用协议时返回 `400 invalid_channel`。

解析统一由 `ChannelRecord.protocolsFor(...)` 完成，覆盖数据面路由（`UpstreamModelCatalog` 与 `ProxyRoutes`）、`/v1beta/models` 曝光、模型路由候选元信息（`ModelCredentialRouteDirectory`）、实时路由（`RoutingLiveRoutes`）以及连通性、智商、指纹测试的目标列表与协议校验。

## 理由

单个上游接入点常同时承载多种模型族，并在不同协议路径下提供接口（例如在 `/v1` 提供 OpenAI 兼容协议、在 `/v1beta` 提供 Gemini 原生协议）。当渠道同时启用 `chat_completions` 和 `gemini` 时，数据面默认遵循“入站同协议优先”，导致客户端通过 `/v1/chat/completions` 调用只支持 Gemini 原生接口的模型（如 `gemini-4-neon`）时不会触发跨协议转换，也就无法命中 `protocolBaseUrls.gemini`。

将协议覆盖放在渠道模型层而不是全局模型层，因为同一模型在不同渠道上支持的协议不同；该能力属于“此渠道对此上游模型的协议约束”。

## 兼容与约束

- Flyway V100 新增可空列 `channel_models.protocols`，旧行全部为 `NULL`（继承渠道协议）。
- 定时同步上游模型时，若配置了协议覆盖的模型暂时从上游目录消失，与配置了 Canonical 映射的模型同样转为休眠（`catalog_active = false`）并保留覆盖配置，模型重新出现时自动恢复。
- 更新渠道时若修改 `protocols` 但未提交 `modelMappings`，后端会校验该渠道现有活跃模型的协议覆盖是否引用了被取消的协议，存在冲突时拒绝并返回 `400 invalid_channel`，不静默回退到其他协议；对用户不可见的休眠映射则在更新渠道协议时自动裁剪到合法子集（为空时恢复继承）。
- 渠道模型映射弹窗支持单模型点击覆盖/恢复继承，以及按当前筛选或勾选模型批量设置协议或恢复继承。
