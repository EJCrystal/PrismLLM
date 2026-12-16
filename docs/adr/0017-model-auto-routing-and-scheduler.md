# ADR 0017：自动路由、规则模板与调度策略

## 状态

已采纳（2026-12-13）。

## 背景

ADR 0011 把模型路由定义为每个对外模型显式保存的有序凭据列表。该设计保证授权边界和确定性，但模型/密钥数量增长后需要按模型重复维护 N×M 条目；渠道同步新增模型或密钥时不会进入已有路由。

## 决策

1. `model_credential_routes.mode` 支持 `manual/auto/rules/augment/disabled`。现有行默认 `manual`，行为不变。
2. 新增全局 `auto_route_enabled`。开启后，未单独配置路由的模型按渠道 `priority`、名称、ID，再按密钥 `priority`、名称、ID 自动展开；模型可显式设 `auto` 或 `disabled` 覆盖全局。
3. 新增路由模板与规则。模板是有序的渠道/渠道密钥/渠道标签选择器；规则按 exact/prefix/glob/regex 匹配模型，支持 `priority` 和 `stop`。规则只按模型匹配，不引入请求条件。
4. 新增按模型调度策略：`ordered/weighted/adaptive/round_robin/least_busy`，默认 `adaptive`。策略只能在已授权候选内重排，不能扩大候选集合；`priority_mode=hard/soft`，`soft` 仅用于 `weighted/adaptive`。
5. `adaptive` 使用 `request_attempts` 24 小时聚合冷启动与进程内 EWMA；历史样本 <20、实时样本 <5 时使用中性分，保持路由顺序。
6. 管理 API 详情中的 `revision` 继续表示手动路由保存版本；`effectiveRevision` 表示有效路由哈希，实时接口另以 `routeFingerprint` 字符串返回。保存仍使用 `revision` 做乐观锁。

## 后果

- 新模型/新密钥在自动路由开启时可自动生效；手动路由仍作为精确覆盖和授权边界。
- 自动路由开启后新模型可能对 unrestricted 调用方可见；通过 `disabled`、访问范围和审计控制。
- 调度策略增加运行时评分与指标缓存；`scheduler_enabled=false` 可回到 `ordered`。
- 迁移只新增 V90/V91/V92 与断库补偿收据 V94，不修改历史迁移。
