# 工程持续集成

[GitHub Actions 工作流](../.github/workflows/ci.yml)会在向 `main`、`codex/**` 推送，以及向这些分支打开或更新 PR 时运行。工作流进入默认分支后，可从 Actions 手动运行。PR 的工件对应 GitHub 测试的合并提交，分支推送的工件对应本次推送的提交。[GitHub Actions 触发器与分支规则](https://docs.github.com/en/actions/reference/workflows-and-actions/workflow-syntax)

| 检查 | 准入条件 |
| --- | --- |
| 服务端 | 按 `server/uv.lock` 安装依赖，通过 SQLite 测试和 PostgreSQL 17 验收。服务与迁移验收分别使用 `TEST_DATABASE_URL` 和 `TEST_MIGRATION_DATABASE_URL` 连接独立数据库。 |
| 共享契约 | 校验仓库内的 OpenAPI 和 JSON Schema，检查已声明的路径及 HTTP 方法在 FastAPI 中存在。Fabric 检查同时验证工作流示例、消息格式和无效定义。 |
| Web | 使用 Node.js 24 和 npm 锁文件运行 `node --test`，再执行 TypeScript 类型检查和 Vite 构建。 |
| Android | 使用 JDK 21、SDK 36 和项目 Gradle Wrapper，运行 JUnit 和 `assembleDebug`。构建期间下载 [sherpa-onnx v2.0.3 官方 AAR](https://github.com/k2-fsa/sherpa-onnx/releases/tag/v2.0.3)并验证 SHA-256。 |
| 生产真实性 | 正式模式的临时数据库、全新浏览器与新建 Android 模拟器一起验证零个人数据起步、受限能力不可直接执行、结果具有真实来源和可读回记录。常规 CI 与正式工件流程都运行候选提交的同一门禁。 |
| V1.2 覆盖安装 | 单独的模拟器先安装固定 V0.7.1 APK，用旧版本实际写入待办、提醒和生活记录，再覆盖安装候选。比较 Room 迁移、原记录及对话摘要。保留源提交与各次验收输出。 |
| Windows 涟桥 | 在 Windows runner 上执行 `windows/` 的代理单元测试。 |
| 依赖与密钥 | OSV-Scanner 检查 `uv.lock`、`package-lock.json` 及 Android 构建时生成的 Gradle 依赖锁文件。Gitleaks 扫描提交历史，另查找被 Git 跟踪的签名密钥库。 |

## 下载和核验工件

从相应 Actions 运行下载 `android-debug-<提交>-<重跑次数>` 或 `web-<提交>-<重跑次数>`。解包后在同一目录执行 `sha256sum -c SHA256SUMS.txt`，并用 `COMMIT.txt` 对照该次运行的提交。Web 构建归档解压后包含 `index.html` 和静态资源，接入 API 时沿用项目现有反向代理配置。

Android 工件采用 runner 生成的调试签名。发布签名密钥由正式发布流程在仓库外保管。Android 真机安装升级、真实会话、Windows 原位 Blender 执行以及其他需要设备或第三方服务的验收按 [集成设计和验收说明](SDD-v3.0-integration.md)单独记录。
