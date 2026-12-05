# 忆涟·万象序 / YiLian ORCHESTRA

**v0.7.0 助手本机版** · Kotlin/Compose、FastAPI/PostgreSQL、Vue 3。

Android 和 Web 打开后先进入对话。助手可直接安排日程、待办、提醒、比价、实时交通、天气、旅行、订单复核和多人活动。确认共享时按需创建协作身份。Android 在本机保存私人目标和忙碌时段。组织者填写共享标题并邀请其他参与者。成员分别标记候选可行性并共同确认。候选失效后，系统保留仍有效的候选及其反馈，重新收集确认，最后由组织者登记履约回执。

Android 在进入共享操作时先写本机队列。离线可读取上次同步的目标，重连后由 WorkManager 投递，失败及版本冲突的原因在同步记录中显示。升级迁移保留已经存在的本机草稿和忙碌时段。

**[本机启动与使用](快速开始.md)**

## 涟序引擎工程基线

D-001 已确定采用 **涟序引擎 · YiLian Flow Fabric**。v0.3 的目标和离线队列是迁移起点。v0.5 新增工作流执行与设备回执，既有活动协作入口继续可用。

- [架构决策 D-001](docs/decisions/D-001-flow-fabric.md)
- [PID V2.1](docs/PID-v2.1.md) 与 [完整系统 SDD V1.0](docs/SDD-v1.0.md)
- [Fabric DSL、REST 设计合同和场景样例](contracts/fabric/README.md)

## 目录

- `android/` 为 Android Studio 工程。
- `server/` 为 FastAPI 应用及其测试。
- `web/` 为 Vue 3 协作端。
- `contracts/` 保存 OpenAPI 3.1、共享目标 JSON Schema 和人读协议。
- `docs/` 保存 PID、设计说明和实施计划。
- `infra/` 及 `tests/` 分别保存本地部署和联调脚本。

## 启动

从项目根目录执行以下命令。API 使用 `127.0.0.1:8174`，Web 使用 `127.0.0.1:8184`。

```powershell
docker compose -f infra/compose.yaml up -d --build
docker compose -f infra/compose.yaml ps
```

默认端口被上一轮本机服务占用时，可将下列两个参数写入 .local/compose.env，再在 Compose 命令上使用 --env-file .local/compose.env。

~~~dotenv
ORCHESTRA_API_PORT=8176
ORCHESTRA_DB_PORT=55436
~~~

这台机器上的 Docker 验收实例使用该配置。Web 入口为 http://127.0.0.1:8184，直连 API 为 http://127.0.0.1:8176。对应模拟器 APK 通过 Gradle 参数 -PorchestraApiUrl=http://10.0.2.2:8176 构建。

本地 PostgreSQL 已在 `127.0.0.1:55434` 启动时，可以在 `server` 目录直接运行 API。以下账号为本地开发配置。

```powershell
$env:DATABASE_URL = 'postgresql+psycopg://orchestra:orchestra-local@127.0.0.1:55434/orchestra'
uv run --locked uvicorn orchestra.api:create_app --factory --host 127.0.0.1 --port 8174
```

开发期间可在 `web` 目录执行 `npm ci` 和 `npm run dev -- --host 127.0.0.1 --port 5174`。Vite 同源代理将请求转发到 API。

在 Android Studio 打开 `android`，选择 `Pixel_7_API_36` 运行。也可在 `android` 下执行 `.\gradlew.bat :app:assembleDebug`。调试 APK 位于 `android/app/build/outputs/apk/debug/app-debug.apk`，通过 `http://10.0.2.2:8174` 访问模拟器宿主的 API。实际 HTTPS 服务地址通过 `-PorchestraApiUrl` 配置。

## 验收

- `server` 下执行 `uv run --locked pytest -q`。设置 `TEST_DATABASE_URL` 可对 PostgreSQL 执行同一组测试。
- `web` 下执行 `npm run build`。
- `android` 下执行 `.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug`。
- 本地 API 启动后执行 `python -X utf8 tests/live_collaboration.py`。
- 安装 APK 后执行 `python -X utf8 tests/android_smoke.py --serial emulator-5556`。脚本从新安装的空应用数据开始。

- 容器联调实例启动后执行 python -X utf8 tests/live_collaboration.py --base http://127.0.0.1:8184。
- 在独立的 API 36 模拟器上安装 v0.3 APK，执行 python -X utf8 tests/android_offline.py --serial emulator-5556，核对断网、重启、重连和冲突恢复。

当前协作身份用于本地小规模验证。模型和地图接入、外部系统执行、真实用户实验和正式发布对应 PID 后续阶段。
