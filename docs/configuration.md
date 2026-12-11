# PrismLLM 配置指南

本文档包含 PrismLLM 的全部环境变量配置项、容器代理网络设置与数据库迁移注意事项。

---

## 环境变量配置项

通过 `.env` 或容器环境变量提供以下配置。生成主密钥：

```bash
openssl rand -base64 32
```

### 基础与安全配置

| 变量 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `PORT` | `8080` | HTTP 服务监听端口。注意：默认 `docker-compose.yml` 端口映射固定为 `8080:8080`，若修改此变量需同步调整 Compose 的 `ports` 映射 |
| `DATABASE_URL` | `jdbc:postgresql://localhost:5432/llm_gateway` | PostgreSQL JDBC 连接 URL。注意：默认 Compose 模式下已固定连接容器内 `postgres`，修改需同步调整 `docker-compose.yml` |
| `DATABASE_USER` | `llm_gateway` | 数据库用户名（Compose 模式下需与 `postgres` 容器配置同步修改） |
| `DATABASE_PASSWORD` | `llm_gateway` | 数据库密码（Compose 模式下需与 `postgres` 容器配置同步修改） |
| `GATEWAY_MASTER_KEY` | *(无)* | Base64 编码的 32 字节 AES 密钥（必填，用于加密上游密钥与保存的搜索 API 密钥；须与数据库配套备份，更换变量不等于轮换） |
| `ADMIN_USERNAME` | `admin` | 首次启动创建的管理员用户名 |
| `ADMIN_PASSWORD` | *(无)* | 首次启动创建的管理员密码（必填；后续修改以数据库为准） |
| `COOKIE_SECURE` | `false` | 管理面 Session Cookie 是否只走 HTTPS；生产环境必须设为 `true` 并提供 TLS |
| `CORS_ORIGINS` | 空 | 允许的跨域浏览器来源（逗号分隔） |
| `TRUSTED_PROXY_CIDRS` | 空 | 可信反向代理 IP/CIDR（逗号分隔）；仅来自这些网段的连接会采用转发头。`X-Forwarded-For` 和 `Forwarded` 从右向左跳过可信代理地址 |
| `STATIC_DIR` | `web/dist` | 管理界面静态资源目录 |

### 请求控制与网络超时

| 变量 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `REQUEST_BODY_LIMIT_BYTES` | `10485760` | 请求体体积上限（默认 10 MB） |
| `CONNECT_TIMEOUT_MS` | `30000` | 连接上游超时时间（毫秒，默认 30 秒） |
| `FIRST_TOKEN_TIMEOUT_MS` | `120000` | 流式首数据等待超时（默认 120 秒；变量名沿用，不是等待有语义的文本 Token） |
| `IDLE_TIMEOUT_MS` | `60000` | 流式传输空闲帧超时时间（默认 60 秒） |
| `TOTAL_TIMEOUT_MS` | `600000` | 单请求总耗时上限（默认 10 分钟） |
| `MAX_ATTEMPTS` | `2` | 响应提交前最多尝试的候选上游数量；首数据触发提交后不再回退 |
| `DRAIN_TIMEOUT_MS` | `30000` | 优雅停机的在途请求 Drain 等待预算（默认 30 秒；不含完整 server/队列/资源关闭耗时） |

流式故障转移以**首数据触发的响应提交**为边界，而不是第一个有语义的文本 Token。跨协议转换可能缓存单个 SSE 事件与协议生命周期状态，不是零缓冲；四协议、12 个方向的能力边界见 [协议转换](protocol-conversion.md)。

### 故障冷却与自动恢复

| 变量 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `COOLDOWN_TRANSIENT_BASE_MS` | `30000` | 瞬时错误（连接失败、超时、空流、5xx）冷却起步时长 |
| `COOLDOWN_TRANSIENT_MAX_MS` | `600000` | 瞬时错误冷却上限（连续失败翻倍递增，最高 10 分钟） |
| `COOLDOWN_RATE_LIMIT_DEFAULT_MS`| `30000` | 上游 429 无 `Retry-After` 响应头时的默认冷却时长 |
| `COOLDOWN_RATE_LIMIT_MAX_MS` | `60000` | 上游 429 冷却上限（遵循 `Retry-After` 但封顶 60 秒） |
| `COOLDOWN_AUTH_FAILURE_MS` | `600000` | 401/403 鉴权失败时的密钥级冷却时长 |
| `KEY_AUTO_RECOVERY_INTERVAL_MS`| `30000` | 自动临时停用密钥的到期扫描与恢复清理间隔 |
| `TTFT_SLOW_THRESHOLD_MS` | `10000` | 流式首数据耗时软阈值（毫秒；沿用 TTFT 名称，不代表语义 Token） |
| `TTFT_SLOW_STREAK` | `3` | 首数据连续超过软阈值的次数，达到后触发候选临时冷却 |
| `HEALTH_SLOW_FIRST_TOKEN_MS` | `30000` | 渠道健康度用首数据 P95 判定阈值（毫秒）；只影响「需关注」提示，不触发冷却 |
| `HEALTH_SLOW_P50_FIRST_TOKEN_MS` | `10000` | 渠道健康度用首数据 P50 提示阈值（毫秒）；需不大于 P95 阈值，只影响「需关注」提示 |

### 缓存亲和路由

| 变量 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `ROUTING_AFFINITY_ENABLED` | `true` | 是否启用显式 `prompt_cache_key`/稳定会话的进程内亲和；没有稳定键的请求仍严格按保存顺序路由 |
| `ROUTING_AFFINITY_TTL_MS` | `900000` | 亲和键的空闲过期时间；持续使用的会话会刷新，闲置到期后重新按保存顺序选择，范围 `10000..86400000` |
| `ROUTING_AFFINITY_MAX_ENTRIES` | `20000` | 单实例最多保留的缓存键数量，范围 `100..1000000`；进程重启即清空 |

亲和只调整已保存候选中的首个尝试顺序，不扩大候选集合；路由 revision 变化、当前 home 上游失败或 TTL 到期都会使旧亲和失效。

### 上游请求预设与插件

| 变量 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `UPSTREAM_HEADER_REFRESH_ENABLED`| `true` | 是否定时自动刷新 Claude、Codex 与 Google GenAI 请求头预设 |
| `UPSTREAM_HEADER_REFRESH_INTERVAL_MS` | `3600000` | 请求头预设刷新轮询周期（默认 1 小时） |
| `UPSTREAM_HEADER_CATALOG_URL` | 空 | 可选的 HTTPS Manifest 链接，用于自定义覆盖全局请求头模板 |
| `QUOTA_PLUGIN_DIR` | `plugins` | 渠道额度插件 JAR 所在目录；目录不存在时不加载扩展 |

渠道和密钥的兼容性优先级字段不重排模型请求。模型路由通过管理台和 [模型路由 API](api.md#21-模型路由公共模型凭据顺序) 配置，不由环境变量生成；显式缓存键或稳定会话只在已选候选中启用缓存亲和。

### 智商检测

| 变量 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `IQ_DEFAULT_JUDGE` | `local` | 默认判分器 ID；不存在时退回 `local`，再退回第一个可用判分器 |
| `IQ_JUDGE_TIMEOUT_MS` | `60000` | 单次判分的总超时（毫秒，1000–300000） |
| `IQ_JUDGE_PLUGIN_DIR` | `plugins/iq-judges` | 外部判分器 JAR 所在目录；目录不存在时不加载扩展 |
| `IQ_TEST_TIMEOUT_MS` | 空 | 智商检测等待上游的默认超时（毫秒，1000–600000）；留空时按题目默认值（图形题 180 秒、推理题 120 秒）。管理台可为单次检测单独传 `timeoutMs` 覆盖，任何来源都不超过 600000 毫秒 |
| `MANXUE_ENABLED` | `true` | 是否注册满血AI HTML 分类判分器 |
| `MANXUE_API_BASE_URL` | `https://manxue.ai` | 满血 API 基础地址 |
| `MANXUE_TIMEOUT_MS` | `60000` | 满血 POST + 轮询的总超时（毫秒） |

### Webhook 与飞书通知

管理台「系统配置 → 通知」可配置多个通用 Webhook 或飞书机器人目标，默认关闭。接收端 URL、Bearer 令牌和签名密钥直接在管理台录入，使用 `GATEWAY_MASTER_KEY` 以 AES-256-GCM 加密保存，接口不回显明文；修改后立即生效，无需重启。通知仅允许公网 HTTP/HTTPS 地址，不跟随重定向或继承代理。

触发规则、凭据管理、签名协议及重试边界见 [通知指南](notifications.md)。

### Web 搜索代理

启用后，网关会把 Responses 请求里的内置 `web_search` 改写成普通 `web_search` 函数工具，由网关调用搜索 API 代跑搜索，再以 `web_search_call` 返回给调用方。同时支持原生 Responses 与 Chat 的渠道也会改走该代理，保证配置搜索后端后内置 `web_search` 一定被执行；只支持 Responses 的渠道保持透传。`filters.allowed_domains` 会传给搜索后端并再次过滤结果；上游的 `refusal` 会保留为 Responses 拒绝内容项；流式请求在搜索和文本产出时增量发送事件。未启用时保留原有协议转换行为。

搜索后端可以在管理台「系统配置 → Web 搜索」中直接编辑，保存后立即生效，无需重启。下面的环境变量是该页面的默认值：管理台保存过设置后以管理台为准；管理台未保存的密钥或地址回退到环境变量。

| 变量 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `WEB_SEARCH_ENABLED` | 配置了 `WEB_SEARCH_API_KEY` 或 SearXNG 地址时为 `true` | 搜索代理默认开关 |
| `WEB_SEARCH_PROVIDER` | `tavily` | `tavily`、`brave`、`exa`、`deepseek` 或 `searxng` |
| `WEB_SEARCH_API_KEY` | 空 | 搜索 API 密钥；SearXNG 不需要 |
| `WEB_SEARCH_BASE_URL` | 空 | 覆盖搜索 API 地址；SearXNG 必填 |
| `WEB_SEARCH_MAX_RESULTS` | `6` | 每次搜索返回的页面数，范围 1..20 |
| `WEB_SEARCH_TIMEOUT_MS` | `15000` | 单次搜索超时时间，范围 1000..120000 |
| `WEB_SEARCH_MAX_ROUNDS` | `6` | 单次请求最多搜索轮数，范围 1..10 |
| `WEB_SEARCH_MAX_PAGE_CHARS` | `1500` | 每个页面喂给模型的最大字符数，范围 100..10000 |

携带 API 密钥的搜索地址必须使用 HTTPS，本机回环地址（`localhost`、`127.0.0.1`、`::1`）保留 HTTP 例外；SearXNG 不携带密钥，可以使用 HTTP。切换搜索后端时需要重新填写该后端的密钥，网关不会把旧后端的密钥发给新后端。

搜索 API 密钥在数据库中使用 AES-256-GCM 加密，管理台只显示是否已配置，不返回密钥内容。若部署使用的主密钥与现有密文不匹配导致已保存的密钥无法解密，管理台会提示重新填写，不影响页面读取和关闭开关；留空保存其他设置会保留原密文，只有重新填写密钥或勾选清除才会替换或删除。这个局部重新填写行为不是主密钥轮换，不能迁移其它加密凭据。搜索 API 的费用由对应供应商单独计费，网关只把多轮模型调用的 token 用量计入请求日志；搜索查询默认不写入请求日志。

对应接口为 `GET/PUT /admin/api/web-search-settings`，仅管理员会话可访问。

## 管理台系统配置

管理台「系统配置」页集中管理所有可修改的全局设置，保存后立即生效：

- **模型测试**：全局默认测试提示词。
- **模型目录同步**：定时同步上游模型目录的五段式 cron 表达式，默认 `*/5 * * * *`，保存时校验并按新计划重新排期。
- **上游请求**：请求头预设与全局覆盖。
- **Web 搜索**：内置 `web_search` 的搜索后端、密钥与调用参数。
- **密钥自动禁用**：渠道密钥失败保护规则。
- **通知**：多目标 Webhook / 飞书通知、连续失败阈值、测试投递及记录。
- **请求日志**：请求正文记录开关、自动清理开关与立即清理操作。

模型默认价属于渠道价格配置，仍在「渠道」页管理。部署级环境变量不在管理台展示，需修改部署配置并重启网关后生效。

## 渠道与密钥出口代理

渠道可配置多个 HTTP 或 SOCKS5 代理，每个静态密钥最多选择一个，同一代理可供多个密钥使用。未绑定的密钥沿用原有出口。绑定适用于对话、模型发现、协议探测和模型检测，代理失败不会回退直连。

代理地址使用 `http://主机:端口` 或 `socks5://主机:端口`；HTTP 默认端口为 80，SOCKS5 为 1080。账号密码单独填写，不放入 URL。默认只允许回环主机，其他主机须在管理台「系统配置 → 渠道出口代理」放行，保存后立即生效，无需重启。支持精确主机、IPv4 和 `*.example.com` 通配。多实例部署时各实例通过 30 秒周期刷新收敛，撤销或新增放行最多延迟 30 秒；数据面仍只读内存快照，不逐请求查库。

密码加密保存且不回显。编辑同一代理时，只有协议、主机和有效端口均未变化，留空密码才会保留原值；主机名大小写、默认端口省略和末尾 `/` 不算端点变化。变更端点必须重填账号密码，或关闭认证后保存。未启用认证的 SOCKS5 仅协商无认证方式，不读取 JVM 全局认证器。

渠道代理客户端按单次操作创建并在结束后关闭，不跨请求保留连接池或认证信息；因此连续请求需要重新建立代理连接。代理主机名在建立连接时解析，避免长期复用旧地址。

## 容器出站代理配置（可选）

镜像与默认 `docker-compose.yml` 默认直连上游，不开启代理。若网关部署在需要经过正向代理访问上游外网的服务器上，可在 `.env` 中按以下规则配置：

网关使用 Ktor Java 异步 HTTP 引擎。仅设置 Linux 环境变量 `HTTP_PROXY` 不足以影响 JVM 底层出站连接；**必须配合 `JAVA_TOOL_OPTIONS`** 注入 Java 网络属性：

```dotenv
HTTP_PROXY=http://proxy.example:8080
HTTPS_PROXY=http://proxy.example:8080
NO_PROXY=localhost,127.0.0.1,::1,postgres
JAVA_TOOL_OPTIONS=-Dhttp.proxyHost=proxy.example -Dhttp.proxyPort=8080 -Dhttps.proxyHost=proxy.example -Dhttps.proxyPort=8080 -Dhttp.nonProxyHosts=localhost|127.*|[::1]|postgres
```

- `http.nonProxyHosts` 使用 `|` 分隔；必须包含数据库（如 `postgres`）以及私网内网主机。
- 宿主机代理连接：若代理在宿主机上运行，可利用 Compose 提供的 `host.docker.internal:host-gateway` 映射连接。
- 使配置生效：`docker compose up -d --no-build --no-deps gateway`。

---

## 请求日志保留与自动清理

请求日志清理遵循批处理设计，避免大事务锁表影响数据面转发：

| 变量 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `REQUEST_LOG_RETENTION_DAYS` | `30` | 请求日志保留天数（范围：1 ~ 3650 天） |
| `REQUEST_LOG_CLEANUP_ENABLED` | `true` | 是否启用后台定时自动清理（仅作为初始默认值；首次通过管理 API 修改后，以数据库持久化设置为准） |
| `REQUEST_LOG_CLEANUP_INTERVAL_MS`| `3600000` | 自动清理触发间隔（默认 1 小时） |
| `REQUEST_LOG_CLEANUP_BATCH_SIZE` | `5000` | 单批次清理删除的最大记录数 |

- 管理端可通过 `GET /admin/api/request-log-retention` 查看，`PUT /admin/api/request-log-retention` 动态开关。
- 管理台「系统配置 → 请求日志」提供「记录请求正文」开关，默认关闭，仅存数据库配置、不新增环境变量。保存后对本实例新开始的常规模型代理请求生效，重启保留；旧客户端仅提交 `cleanupEnabled` 时不会重置正文开关。
- 开启后，在鉴权与请求额度准入通过后，保存实际读取的原始请求正文（包括 JSON 解析失败的内容），每条最多保留前 **64 KiB 原始字节**。不会为了采集正文绕过鉴权或主动读取已提前拒绝的请求。成功响应正文、完整 SSE 流和 Authorization/Cookie 请求头不采集；此功能不是全站 HTTP 流量录制。
- **敏感信息风险**：请求正文可能包含提示词、个人信息、业务秘密或正文内凭据，**不自动脱敏、未额外加密**；数据库列使用 Base64 编码以容纳任意 NUL 字符（Base64 不是加密，并增加约三分之一存储量）。仅在排障确有需要时开启，并限制管理员与数据库/备份的访问权限。UTF-8 前缀截断或非法 UTF-8 会以替换字符显示；正文不是原始二进制取证副本。
- 请求日志列表只返回请求正文大小、精确度、是否已采集及是否截断等元数据，正文独立存表。管理员在详情点击「查看请求正文」后，才调用 GET /admin/api/request-logs/{id}/body；接口只接受管理员会话，并返回 Cache-Control: no-store，未记录/已清理则为 404。覆盖四种协议的模型代理入口。
- 请求体大小为实际读取的字节数，不使用客户端声明的 Content-Length 冒充实际大小。读取未完成（如断连、取消或流式上传超过大小限制）时标为下限；鉴权失败、提前拒绝或历史日志中未读取/未计量时为 null。关闭正文开关仍记录实际读取字节数。
- 关闭开关仅停止后续新请求的正文采集，不补录历史，也不删除已保存正文。正文与所属请求日志在同一事务入库，自动或手动清理日志时级联删除；与现有异步日志一样是 best effort，不保证每条必达。启用前评估额外磁盘与备份容量。
- 每日额度账本（`client_key_quota_usage`）不受日志保留期影响，独立持久化；每日 Token 与费用按 UTC 准入日期归属，费用统一 USD，准入检查已结算用量、请求结束后结算，是可超出的软预算。
- 本次请求单次解析价格、计算费用并固定快照，额度账本与请求日志共用，日志消费者不重新读取价格或二次算价。请求日志使用异步 best effort 队列，满队列、写入失败或强制停机可能丢失记录，不是必达财务账本；用量报表可能因此不完整。
- 额度结算失败通过指标、日志和告警交给运维处置，不修改已完成的响应，也不重放上游请求；不承诺 exactly-once 或自动补账。

---

## 生产部署与恢复边界

- **TLS 与访问面隔离**：生产环境必须通过受控反向代理等入口提供 TLS，并设置 `COOKIE_SECURE=true`；将 `/admin/`、`/admin/api/*` 与 `/metrics` 限制在私网或经过认证的运维入口。默认 Compose 的公开 `8080:8080` 映射不提供 TLS 或访问隔离；Cookie/CSRF 校验不能代替网络边界，`/metrics` 不应直接暴露到公网。只为实际反向代理设置 `TRUSTED_PROXY_CIDRS`。
- **单实例限制**：管理会话、调用方 RPM 固定分钟窗口、上游密钥 RPM 令牌桶和并发计数均为进程内状态。共用 PostgreSQL 或简单增加副本不能实现共享会话、全局 RPM 或全局并发。
- **数据库与主密钥备份**：备份 PostgreSQL 数据库（包括额度账本、加密凭据和配置）并保留对应版本的 `GATEWAY_MASTER_KEY`，建立配套恢复记录；数据库备份和主密钥应分开安全存储、限制访问，并验证恢复。数据库备份不能代替主密钥备份，丢失匹配密钥将无法解密既有凭据。
- **不是环境变量轮换**：仅替换 `GATEWAY_MASTER_KEY` 后重启不会重新加密数据库中的密文，不是受支持的主密钥轮换流程，反而会使旧凭据无法解密。需要变更时必须安排受控迁移，保留旧密钥与数据库配套备份并验证恢复，不要把“重新填写某个搜索密钥”等同于迁移所有凭据。

### 优雅停机预算

收到停止信号后由单一停机入口原子关闭新数据面准入，使 readiness 不再就绪；在 server 仍运行时显式等待请求终结、日志提交和 Netty 下游响应末帧写入，而不是把 Netty 的 quiet period 当成 Drain。末帧写入完成只表示服务端传输写入结束，不保证客户端已消费数据；当前网关监听 HTTP/1，TLS/HTTP2 由入口反向代理处理。`DRAIN_TIMEOUT_MS` 默认 `30000`，只表示在途请求的等待预算；超预算后取消尚未终结的请求，再给非取消结算与收尾最多 5 秒（不继续等待慢客户端输出），随后关闭 server、排空后台写入队列并释放资源。完整停机还需引擎、日志、冷却队列和数据库资源关闭的余量，**30 秒不是绝对停机上界**。

默认 `docker-compose.yml` 的 gateway 使用 `stop_grace_period: 60s`，给默认 30 秒 Drain 及上述清理留出运维余量。**增大 `DRAIN_TIMEOUT_MS` 时，必须同步增大 Compose 或编排器的停止预算，并保留额外清理余量**；60 秒也不是所有环境的严格完成保证。超过容器停止预算可能被强制终止，不能依靠优雅停机保证日志必达或自动补账。

---

## 数据库升级与迁移注意事项

PrismLLM 在启动时自动通过 Flyway 执行表结构迁移。

- 从 V44 或更早版本升级时，V45 会为 `request_logs` 添加列并创建索引。
- Flyway 迁移在网关启动时自动执行。PostgreSQL 在迁移期间会持有排他表锁，建议在业务维护窗口停止旧实例，启动新版本网关并等待启动时执行的迁移自动完成，确认 `/health/ready` 健康检查就绪后再恢复流量。
- 详细迁移背景请参考 [V45 渠道健康度迁移注意事项](migrations/V45-channel-health.md)。
