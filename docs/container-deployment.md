# 镜像部署与更新

GitHub Actions 负责构建 Prism 的前端与后端，将完整运行镜像发布到 GHCR；服务器仅需 Docker Compose、部署配置和运行数据，不再需要源码、Maven 或 Node.js。

## 镜像发布

- `.github/workflows/publish-image.yml` 在本仓库 `main` 分支的 `CI` push 工作流成功后自动构建，不发布 PR 镜像，也不执行服务器部署。
- GitHub Actions 中可手动运行 `Publish GHCR image`，分支必须选择 `main`。手动发布也要求当前提交已有成功的 `main` push CI，不会绕过测试。过期提交会被跳过。
- 使用内置 `GITHUB_TOKEN` 登录 GHCR，写权限仅授予发布作业；无需配置长期推送令牌。组织策略或已有同名 package 必须允许本仓库 Actions 写入。
- 镜像名称自动使用小写仓库路径，本仓库为 `ghcr.io/ejcrystal/prismllm`；当前发布平台为 `linux/amd64`。
- 先发布 `sha-<完整 40 位提交 SHA>` 标签，构建完成后重新核对当前 `main`，仍与构建提交一致时才将该镜像 digest 标记为 `main`；构建期间分支已前移则只保留 SHA 标签。这会缩小检查与更新标签之间的窗口，但不锁定 Git 分支。服务器默认使用 `main`，生产部署建议固定提交标签或镜像 digest，避免更新时版本不明确。

发布文件合入默认分支、对应 CI 和首次镜像构建完成前，镜像可能尚不存在。Actions 的发布结果只能说明镜像可拉取，不表示服务器已经更新。

## 镜像可用后触发部署

`Publish GHCR image` 在成功推送并核对 GHCR 的 SHA 标签、digest、linux/amd64 和 revision 后，向 Cindy 的 `prism_image.available` Webhook 发送通知。发送前还会核对当前 `main` 与已合并 PR；直接 push、仅关闭 PR、旧提交、镜像不可读取或校验不符均不会发送部署通知。

Cindy 的 `github` preset 不保留原始正文，只提取固定元数据。通知通过 `repository.full_name`、`pull_request.number`、`check_suite.head_sha` 和 `check_suite.conclusion` 传递仓库、PR、SHA 与发布引用。接收后对应 `repository`、`number`、`headSha`、`conclusion`；其中引用格式为 `prism-image-v1:<run_id>:<run_attempt>:sha256:<64位digest>`，最大长度 128，低于单字段 200 字符的截断上限。这里只借用 preset 的字段映射，自定义事件不是真实 check suite。镜像仓库、标签和部署标识在接收端从固定配置与已验证引用重建。

接收端先将宿主元数据经标准输入交给 `.github/scripts/verify_image_ready.py`。脚本仅调用已认证 `gh api --method GET`，复核当前 `main`、精确 PR 的合并事实，以及发布工作流对应 attempt 的运行与成功构建步骤；返回 `github_verified` 才进入服务器镜像核验。它不会调用 Docker 或部署命令。通知步骤执行时工作流可能仍在运行，只要来源校验与构建步骤已成功就可通过，避免等待自身完成。已结束的发布必须成功。

通知遇到 HTTP 408/425/429、5xx、超时、断连或连接重置时，按 2、4、8、16 秒间隔重试，最多 5 次，body、签名和 delivery ID 不变；镜像检查的临时不可见和命令超时使用相同退避。鉴权、digest、平台或 revision 不符立即失败。新的 workflow attempt 使用新 delivery ID，同一 SHA/digest 的 `deployment_key` 保持一致。Webhook 返回 2xx 只表示接收成功，不表示部署完成。

当前 Cindy 接收端沿用已有未签名 Webhook，接收地址只通过 Actions secret `CINDY_DEPLOY_WEBHOOK_URL` 注入。仅在接收端也配置相同签名密钥并启用签名后才设置 `CINDY_DEPLOY_WEBHOOK_SECRET`；只配置发送端密钥不会使接收端开启验签。接收地址与密钥均不写入仓库或日志。

自动化提示词保存在 [cindy-image-ready-prompt.md](cindy-image-ready-prompt.md)。通过 GitHub 校验后，它仍独立核对服务器可读取的 SHA 标签、digest、平台与 revision，并继续执行健康去重、`/var/lock/prism-deploy.lock` 排他锁和部署前 `main` 复查，再调用 `/opt/prismllm/deploy-ghcr.sh --wait 60 <完整SHA>`。脚本比对镜像内 Flyway 迁移版本与数据库 `flyway_schema_history`：仅存在待应用迁移或无法确认时执行并行 PostgreSQL 目录备份（`pg_dump -Fd -j`，保留最新 1 个 `postgres-*.dump`），确认无待应用迁移时跳过备份并保留既有 dump；同时保留旧镜像和 compose。compose 配置失败自动恢复配置，重建或健康检查失败保留材料供检查兼容性后手动回滚，不自动恢复数据库。

### 触发切换与补发

切换期间保持自动化暂停，不能在发布端代码尚未上线时仅改成监听新事件并继续标记启用。提交或合并这些文件不会恢复 Cindy 任务；恢复由明确授权的发布操作按以下顺序完成：

1. 通过 Cindy 原生调度工具暂停既有任务，确认没有运行中的部署；保留既有接收地址、`github` preset 与 `prism_image.available` 事件订阅。不要另建 PR 触发器。
2. 将通知脚本、接收校验脚本、双端测试与工作流一起发布到 GitHub `main`，等待对应 CI 成功。只读核对线上 `main` 的发布工作流确实执行 `python3 .github/scripts/notify_image_ready.py`，且传入 token、image、主构建或重试构建的 digest、Webhook URL 和可选签名密钥；本地未提交的工作流不能作为线上已就绪的证据。
3. 通过原生调度工具写入受版本控制的接收提示词，核对本机固定脚本可用、`gh` 可读私有仓库、接收地址与发送端 secret 指向同一任务。只读检查当前 `main` 的已合并 PR、发布 attempt 与 GHCR 镜像，以及服务器健康；任何项未满足则继续暂停。
4. 获得恢复生产自动部署的授权后恢复既有任务，随后在当前 `main` 上重跑 `Publish GHCR image`，让工作流重新核验并发送镜像就绪通知。暂停期间的通知不能假设会排队或重放；补发必须覆盖恢复时的当前 `main`。如果分支又前移，等待新 `main` 的 CI 与镜像，再针对它补发。该步骤会触发已授权的自动部署，不能在仅审阅/测试时执行。
5. 核对补发已进入运行记录。相同 SHA/digest 已健康运行会被静默去重；新的有效目标才部署。传输重试、重复补发和并发事件仍分别受稳定 delivery ID、健康去重与远端排他锁保护。

## 私有镜像登录

镜像是否私有由 GHCR package 的可见性与访问权限决定，本工作流不会主动公开镜像。私有部署应保持 package 私有，并使用拥有该 package 读取权限的 GitHub 账号登录。

服务器使用 classic PAT，最小 scope 为 `read:packages`；不要将令牌放入 Compose、应用 `.env` 或仓库。将令牌安全地载入临时环境变量 `GHCR_TOKEN` 后执行：

~~~bash
printf '%s' "$GHCR_TOKEN" | docker login ghcr.io --username YOUR_GITHUB_LOGIN --password-stdin
unset GHCR_TOKEN
~~~

将 `YOUR_GITHUB_LOGIN` 替换为有权拉取镜像的账号。Docker 登录凭据也属于敏感数据，应限制服务器账号和 Docker 配置目录的访问权限。

## 新安装

部署目录保留 `docker-compose.yml`、填写完成的 `.env` 与 `plugins/` 即可。仅新安装时从 `.env.example` 生成 `.env`，并生成主密钥、设置管理员密码；已有部署不要覆盖原文件或重新生成主密钥。

~~~bash
mkdir -p plugins
docker compose pull
docker compose up -d --no-build
~~~

默认 Compose 仅引用镜像，不包含 `build:`，因此服务器不需要 Dockerfile 或源码。发布到其它仓库时，可在 `.env` 的 `PRISM_IMAGE` 中填写相应镜像地址。

## 保留现有数据更新

在原部署目录操作，保留现有 Compose override、端口、反向代理、出站代理和其它运行时配置；不要将本地开发用的 `docker-compose.build.yml` 加入服务器部署命令。若已有部署脚本执行源码构建，应改成下方拉取与重建 gateway 的步骤，保留原有备份和就绪检查。

**首次从源码构建迁移时，先编辑原部署的 Compose 配置。** 仅将 `gateway` 的 `build` 改为 `image`，其余已有字段保持原样，不要用示例文件覆盖整份生产配置或 `.env`：

~~~diff
 services:
   gateway:
-    build: .
+    image: ${PRISM_IMAGE:-ghcr.io/ejcrystal/prismllm:main}
~~~

若原 `build` 是多行配置，删除整个 `build` 块。检查所有实际启用的 override，确保它们不会重新加入 `gateway.build` 或覆盖成非预期的 `gateway.image`；保留原有其它生产覆盖。使用原部署相同的 `-f`、`--env-file` 等参数运行 `docker compose config --images`，确认配置包含目标 GHCR 镜像。后续拉取、启动及就绪检查也沿用这些参数。仅设置 `PRISM_IMAGE` 或执行 `pull` 不会自动修改旧的 `build: .` 配置。

更新前按[配置指南](configuration.md#生产部署与恢复边界)备份数据库及与之匹配的 `GATEWAY_MASTER_KEY`。需要固定版本时，仅修改现有 `.env` 中的 `PRISM_IMAGE`；例如 `ghcr.io/ejcrystal/prismllm:sha-<完整提交 SHA>`（替换占位符），也支持 `ghcr.io/ejcrystal/prismllm@sha256:<digest>`。

确认现有 PostgreSQL 正常运行后执行：

~~~bash
docker compose pull gateway
docker compose up -d --no-build --no-deps gateway
docker compose logs --tail=100 gateway
~~~

待启动完成后检查就绪状态；命令在容器内读取实际监听端口 `PORT`，未设置时使用 `8080`，返回成功后再恢复流量：

~~~bash
docker compose exec -T gateway sh -c 'curl --fail --silent --show-error "http://localhost:${PORT:-8080}/health/ready"'
~~~

这些命令仅替换 gateway 容器，不重建 PostgreSQL 服务，不删除卷。默认配置保留：

| 对象 | 保持不变的配置 |
| --- | --- |
| Compose 项目 | `prism-llm` |
| PostgreSQL 数据卷 | `prism-llm_pgdata`，挂载到 `/var/lib/postgresql/data` |
| Docker 网络 | `prism-llm_default` |
| 应用配置与加密密钥 | 原部署目录的 `.env`，尤其是原 `GATEWAY_MASTER_KEY` |
| 外部插件 | 原 `./plugins` 目录，只读挂载到 `/app/plugins` |
| 停机预算 | `stop_grace_period: 60s`，已有自定义值继续保留 |

**不要执行 `docker compose down -v`、删除 `prism-llm_pgdata`、重新生成主密钥或用示例配置覆盖原 `.env`。** 私有仓库下载失败时先排查 GHCR 登录和服务器网络，不回退到现场构建，也不清理现有数据来重试。

保留数据卷不等于没有数据库升级：新版本启动仍会执行 Flyway 迁移。自动部署脚本仅在检测到待应用迁移或无法确认迁移状态时生成备份（并行目录格式，可直接作为目录交给 `pg_restore`）；无待应用迁移的部署会跳过备份，因此最新备份可能早于当前数据。回退旧镜像前必须检查数据库兼容性；必要时在维护窗口恢复匹配的数据库备份与主密钥，不能假定修改镜像标签就能撤销表结构迁移。

## 本地源码构建

需要本地验证源码或构建尚未发布的版本时，额外指定构建覆盖文件：

~~~bash
docker compose -f docker-compose.yml -f docker-compose.build.yml up -d --build
~~~

此模式使用本地镜像 `prism-llm:local`，不尝试拉取私有 GHCR 镜像；数据库、网络和插件挂载与默认 Compose 一致。它仍使用同一个数据卷，切换运行版本前同样需要备份与检查迁移兼容性。
