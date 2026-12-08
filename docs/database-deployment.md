# PostgreSQL 迁移与 HTTPS 部署

## 结构版本

服务端以 Alembic 记录数据库版本。`0001_legacy_schema` 冻结 v0.7.1 的 14 张业务表及索引。旧版 PostgreSQL 和 SQLite 库可原地接管，已有表和索引继续使用。`0002_product_accounts` 新增账号资料、设备会话、使用量和审计表。`0003_taskbridge_capabilities` 增加 Windows 设备能力记录。`0004_personal_model_sync` 增加账号个人模型密文快照。数据库迁移保留旧协作身份、签名密钥、共享目标、幂等记录、Fabric 和 TaskBridge 数据。

Compose 的 `migrate` 服务先执行迁移，完成后启用 API，Worker 和 Web 在 API 健康后启动。正式环境的 API 启动时核对结构版本。直接运行的开发 API 使用同一套迁移。

```powershell
cd server
# DATABASE_URL 事先设置为本次操作的 PostgreSQL 或 SQLite URL。
uv run --locked python -m orchestra.migrations current
uv run --locked python -m orchestra.migrations upgrade
uv run --locked python -m orchestra.migrations current
```

`0005_life_twin_summary` 新增独立的生活孪生摘要密文表。`0006_fabric_provenance` 记录设备通知权限，旧绑定需要在 Android 重新确认。迁移识别旧直线估算结果，在工作流历史中保留原始值和来源，并以已停用状态展示。当前修订 `0007_assistant_plans` 新增账号隔离的助手计划表。发布前先备份数据库。恢复旧版时使用相应迁移前备份。

## 公网发布

使用 Docker Compose 2.24.4 或更高版本。将公网域名的 DNS 指向部署主机，放通 TCP 80 和 443。Caddy 负责 HTTP 跳转、公开证书申请和续期，并用同一域名提供 Web 和 API。数据库与 API 仅在 Compose 网络提供服务。

在项目根目录准备生产环境文件。

```powershell
New-Item -ItemType Directory -Path .local -Force | Out-Null
Copy-Item infra/production.env.example .local/production.env
```

填写实际的 `ORCHESTRA_PUBLIC_HOST`、十六进制随机密码 `ORCHESTRA_DB_PASSWORD` 和发布工件 README 中的完整 `ORCHESTRA_BUILD_SHA`。如果从 Git 工作区部署，使用干净工作区的 `git rev-parse HEAD`。后续命令从项目根目录运行。以下项目名用于新环境，升级时使用现有部署的 Compose 项目名以复用数据卷。

```powershell
$production = @('--project-name', 'orchestra-production', '--env-file', '.local/production.env',
    '-f', 'infra/compose.yaml', '-f', 'infra/compose.https.yaml')
docker compose @production config --quiet
docker compose @production build api web
docker compose @production up -d --no-build --wait
docker compose @production ps -a
docker compose @production logs --no-color migrate
```

需要启用高德或 DeepSeek 时，在 `$production` 后追加对应的 `-f infra/compose.amap.yaml` 或 `-f infra/compose.deepseek.yaml`，并提供配置引用的本机密钥文件。由发布机为 Android 正式构建传入 `-PorchestraApiUrl=https://实际域名`，使用授权的签名配置签署正式安装包。Windows 代理配置同一 HTTPS 入口。

在独立网络访问实际域名的 `/health` 和 `/v1/build-info`，检查 HTTP 跳转、TLS 信任链、健康状态、API 版本和提交 SHA。用 Web 和 Android 构建信息核对各自的 SHA，再用正式账号验证登录。实际域名、证书及签名工件由发布环境验收。

`/health` 反映 HTTP 进程存活，`/ready` 执行数据库查询，供 Compose 和反向代理就绪检查使用。部署测试环境可设 `ORCHESTRA_MODE=production` 与 `ORCHESTRA_BUILD_ENV=test`，保留生产账号限制并如实标记构建环境。

### 原地升级旧 PostgreSQL

先停止旧版 `web`、`worker`、`api`，按下节备份，再执行新版本的构建和启动命令。保留原 Compose 项目名。若同时从开发密码切换至新密码，先用正式配置启动 `db`，再在容器内执行 `psql -U orchestra -d orchestra`。在 psql 中运行 `\password orchestra`，输入与 `ORCHESTRA_DB_PASSWORD` 相同的密码后退出。现有数据卷的数据库密码由 PostgreSQL 角色持有，初始化用环境变量只应用于首次启动。

## PostgreSQL 备份与恢复演练

在数据库容器内写出 `pg_dump` 自定义格式文件，再用 `docker compose cp` 复制二进制文件。以下命令沿用上面的 `$production`。

```powershell
New-Item -ItemType Directory -Path .local/db-backups -Force | Out-Null
$backupFile = ".local/db-backups/orchestra-$(Get-Date -Format yyyyMMdd-HHmmss).dump"
docker compose @production exec -T db pg_dump -U orchestra -Fc -f /tmp/orchestra.dump orchestra
docker compose @production cp db:/tmp/orchestra.dump $backupFile
Get-FileHash -Algorithm SHA256 -LiteralPath $backupFile
```

新建隔离 Compose 项目使用独立数据卷。恢复目标须为尚未执行迁移的空 PostgreSQL 实例。先恢复，再按所部署的服务版本执行迁移。

```powershell
$restore = @('--project-name', "orchestra-restore-$(Get-Date -Format yyyyMMddHHmmss)",
    '--env-file', '.local/production.env',
    '-f', 'infra/compose.yaml', '-f', 'infra/compose.https.yaml')
docker compose @restore up -d --wait db
docker compose @restore cp $backupFile db:/tmp/orchestra.dump
docker compose @restore exec -T db pg_restore -U orchestra -d orchestra --no-owner --single-transaction /tmp/orchestra.dump
docker compose @restore run --rm migrate
docker compose @restore exec -T db psql -U orchestra -d orchestra -Atc 'SELECT version_num FROM alembic_version'
```

核对迁移头、共享记录数量，并抽查账号、共享目标、回执及对应二进制产物。知涟编辑库位于独立的 `orchestra-lifeatlas` 数据卷，其中的 SQLite 文件需随发布另行保存。Android 本机私有数据继续由 Android 管理。

## 独立数据库验收

SQLite 默认使用 pytest 的临时目录。准备独立 PostgreSQL 17 的空库后，将该库 URL 写入 `TEST_MIGRATION_DATABASE_URL`，从 `server` 目录运行以下命令。再次运行 PostgreSQL 用例时重新提供空库。

```powershell
uv run --locked python -m pytest -q tests/test_migrations.py
```

用例检查空库建表、旧库原地接管、SQLite 建表中断时回滚、重复执行迁移及旧账号、签名密钥、共享目标、TaskBridge 事件和 PNG 内容保留。备份演练使用同样的合成旧库，经 PostgreSQL 17 的 `pg_dump` 和 `pg_restore` 恢复到新库，再读取并比对同一批记录。
