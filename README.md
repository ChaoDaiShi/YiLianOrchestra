# 忆涟·万象序 / YiLian ORCHESTRA

**V1.5.1 验收候选版** · Kotlin/Compose、FastAPI/PostgreSQL、Vue 3、Windows 执行代理。

Android 的高校履约工作台从「今日」进入计划、履约和个体化干预，从「事务」核对来源与变更。确认过的要求、行动步骤、提醒和执行凭证通过同一标识关联。使用方式、验收范围与限制见 [V1.5.1 高校个人履约验收](docs/v1.5.1-acceptance.md)。

Android 和 Web 首次启动进入空白助手。日程、待办和提醒保存在当前设备。登录后可在同一对话发起知涟搜索、报价比较、路线查询或电脑工程预览，核对对应执行卡后逐步批准。渲染使用实际查找到且由用户选定的工程，完成后可读回经过 SHA-256 校验的 PNG。关于页显示客户端和服务端的版本、环境与构建提交。

Android 在进入共享操作时先写本机队列。离线可读取上次同步的目标，重连后由 WorkManager 投递，失败及版本冲突的原因在同步记录中显示。升级迁移保留已经存在的本机草稿和忙碌时段。

**[本机启动与使用](快速开始.md)**

[V1.3 功能覆盖、验收方法与发布阻断](docs/v1.3-acceptance.md)

V1.4 的 Android「事务收件箱」承接经授权的新通知、用户主动分享的文字和本机文件。核对后进入助手原有的日程与提醒。Web 能读取用户主动选择的本机事务摘要。各格式的支持范围、实验采样与发布验收见 [V1.4 事务、日程与主动提醒](docs/v1.4-daily.md)。

## PID V3.0 功能入口

| 能力 | 使用方式 |
| --- | --- |
| 涟桥 | 在主助手提交工程文件名与渲染意图，或从 Android 系统分享进入涟桥。配对常驻 Windows 代理，选择真实候选与帧号，批准后接收带哈希的 PNG。[Windows 配对与运行](windows/README.md) |
| 知涟 | 在知涟检索带出处和有效期的影院、出行、数字生活及公共服务知识。练习状态保存在当前设备。 |
| 观影比较 | 在 Android 或 Web 助手询问普通厅、IMAX 和杜比影院的差异。可填总价和预算，也能在票务合作凭据就绪后查询实时场次。 |
| 言涟 | 填写本次草稿与个人改善目标，单次确认交给 DeepSeek，手动选择并复制原文或改写。 |
| 个人模型 | 在 Web 保存明确的本机目标、准则、观影偏好和私有记忆。推荐根据已记录的意愿，仅打开对应功能。 |

[Android 端侧语音输入](docs/android-sensevoice.md)

[V3.0 接入设计、部署与验收](docs/SDD-v3.0-integration.md)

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

从项目根目录运行启动脚本。脚本分别构建 API 和 Web 镜像，然后启动服务并显示本机访问地址。脚本默认使用 API 端口 `8176` 和 Web 端口 `8184`。

```powershell
.\start-local.cmd
docker compose -f infra/compose.yaml ps
```

需要调整端口时，把配置写入 `.local/compose.env`。启动脚本会自动读取该文件。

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

- `server` 下执行 `uv run --locked python -m pytest -q`。设置 `TEST_DATABASE_URL` 可对 PostgreSQL 执行同一组测试。
- `web` 下执行 `npm run build`。
- ASCII 路径下，在 `android` 执行 `.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug`。Windows 中文路径下，从项目根目录执行下面的命令。`Y:` 为示例，请使用空闲盘符。
- 本地 API 启动后执行 `python -X utf8 tests/live_collaboration.py`。
- 安装 APK 后执行 `python -X utf8 tests/android_smoke.py --serial emulator-5556`。脚本从新安装的空应用数据开始。

- 容器联调实例启动后执行 python -X utf8 tests/live_collaboration.py --base http://127.0.0.1:8184。
- 在独立的 API 36 模拟器上安装 v0.3 APK，执行 python -X utf8 tests/android_offline.py --serial emulator-5556，核对断网、重启、重连和冲突恢复。

```powershell
subst.exe Y: (Get-Location).Path
if ($LASTEXITCODE -ne 0) { throw 'Could not map Android build drive' }
Push-Location Y:\android
try {
    .\gradlew.bat :app:testDebugUnitTest :app:assembleDebug '-PorchestraApiUrl=http://10.0.2.2:8176'
} finally {
    Pop-Location
    subst.exe Y: /D
}
```

当前协作身份用于本地小规模验证。模型和地图接入、外部系统执行、真实用户实验和正式发布对应 PID 后续阶段。

## 开源许可

本仓库的原创代码和配套文档采用 [MIT 许可证](LICENSE)。

第三方依赖、模型与词表继续适用各自的上游许可。Android [SenseVoice](docs/android-sensevoice.md)、[本机记忆检索](docs/android-personal-memory.md)和[截图识别](docs/android-screen-assist.md)说明中列出了对应来源。
