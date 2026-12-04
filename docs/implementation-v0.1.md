# v0.1 工程实施计划

**目标** 在 F 盘同一 Monorepo 中交付原生 Android、本地可部署 API 和协作 Web，对多人活动安排的一条真实流程做端到端验证。

**架构** Android 本地保存原文和私有窗口，使用共享 API 参与协商。FastAPI 和 PostgreSQL 维护共享权威状态。Vue 3 是独立参与终端，通过同源代理进入 API。

## 实施顺序

1. 固定 contracts/mvp-api.md、OpenAPI 和 Goal JSON Schema，明确请求字段、独立会话、版本冲突与幂等语义。
2. 并行实现 android/、server/、web/。各端从协议取用共享状态，互不写入对方目录。
3. 在 infra/ 提供 Compose 配置和前端代理。后端先跑 PostgreSQL 迁移和业务测试，再与 Android、Web 联调。
4. 在 tests/ 固化三人从创建、拒绝、共同确认、重规划到履约的测试，读取重启后的最终回执。
5. 将构建和运行方法放入根 README。区分本轮验证与 PID 的后续正式交付节点。

## 验收命令

- 服务端在 server/ 执行 uv run --locked pytest。
- Android 在 android/ 使用 gradlew.bat --console=plain testDebugUnitTest assembleDebug，安装调试构建到 Pixel_7_API_36。
- Web 在 web/ 使用 npm ci 后执行 npm run build。
- Compose 从根目录执行 docker compose -f infra/compose.yaml up -d --build。
- 在服务端准备完成后，从根目录执行 python tests/live_collaboration.py。
