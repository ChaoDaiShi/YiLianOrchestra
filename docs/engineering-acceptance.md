# 万象序工程实现与验收矩阵

基线为 GitHub `main` 的 `5b315b49300e6a713bee9dd417f04442292f7558`。本轮在 `codex/product-foundation` 工作，保留基线之后已落盘的 SenseVoice 本机实现。以下初始状态依据源码和测试入口记录，实测结论随实际验收更新。

| 能力 | 现有实现与数据来源 | 权限和测试入口 | 基线状态 |
| --- | --- | --- | --- |
| 账号与状态 | FastAPI 通过 users 表识别临时协作身份，Room 保存本机状态和待发请求，TaskBridge 有设备配对和撤销 | Bearer、任务及目标隔离，`server/tests/test_api.py`、`test_taskbridge.py` | 共享状态已持久化，正式账号、续期和恢复缺失 |
| 工作流执行 | Fabric 具有节点类型、审批、版本、等待、修复和执行回执。旧路线能力使用直线距离与固定速度 | 已认证共享目标、节点权限，`server/tests/test_fabric.py`、契约验收脚本 | 真实地图能力未接入旧 Fabric 路线，证据类型有缺口 |
| 数据库与部署 | 服务启动按 ORM 创建表，Compose 使用 PostgreSQL，已有可配置 Caddy HTTPS | 独立测试数据库，`infra/` 和 `server/tests/` | 版本化升级与恢复未落地，正式域名及签名待配置 |
| 涟桥与 Windows | Android 分享文件名及大小，Windows 授权目录、SHA 核对、Blender CLI 和 PNG 回传就绪 | 设备令牌和用户批准，`windows/smoke_taskbridge_agent.py` | 有实现与 Windows 联调入口，手机到电脑到手机的真机验收未运行 |
| 语音与入口 | 分享、快捷设置、悬浮唤起、系统语音和本机 SenseVoice。当前悬浮入口打开应用 | 麦克风及系统权限，Android 单测和调试包 | 屏幕辅助、连续上下文、穿戴设备待实现或受硬件限制 |
| 个人模型 | Web 本机持久化显式记录与关键词检索，Android 各模块保存私人状态 | 本机存储，`web/tests/lifeModel.test.mjs` | 缺统一模型协议、Android Embedding、混合检索与证据预测 |
| 知涟与观影 | 公开来源种子、SQLite 编辑登记、版本筛选与影乐星适配器 | 高风险发布需人工审校，`test_lifeatlas.py`、`test_cinema_live.py` | 有真实知识与可配置服务，生产票源须平台凭据，领域与纠错同步待补 |
| 言涟和微涟 | 原稿加单次明示同意才调用模型，用户手动复制。改善目标仅本机 | `test_socialmirror.py` 覆盖同意、结果和错误分支 | 有改写环节，配额、语义反馈和持续介入待补 |
| 静序界面 | Figma 原稿及 Android/Web 可用入口已建立，各端仍有差异 | 各端渲染与交互检查 | 多端一致主题、无障碍和异常状态待验 |
| MCP 与外部软件 | 现有 Fabric、Blender、地图、票源及模型适配 | 用户授权和固定能力 | 缺统一 MCP 客户端/注册管理 |
| CI 与正式发布 | 当前基线包含本机验收记录和测试脚本 | GitHub Actions 运行与安装验收 | 缺持续集成记录和正式签名工件 |

每轮依次验证实现、异常状态、跨端契约与实际依赖。涉及设备、第三方凭据或人工数据的项目分别登记实测条件。以验证结果替换本表状态，不以界面或接口存在证明业务闭环。

## 基础工程改动的本机复验

- 正式账号按 [账号契约](../contracts/accounts.md) 接入 Web 与 Android。独立正式模式浏览器通过了注册、一次性恢复码展示、自动续期、授权调用与会话撤销。Android 包含 Keystore 和后台续期，已通过 26 项单测及调试构建，系统权限和真机联调另行验收。
- 隔离 PostgreSQL 17 首次迁移、已有库升级、备份与恢复通过。临时 CA 环境通过 HTTPS 与 HTTP 跳转校验，正式部署按 [数据库与 HTTPS 说明](database-deployment.md) 配置。
- Fabric 的真实道路测试取自高德。成都天府广场到成都东站的一次实际结果为 9,990 米、23 分钟。结果以查询时刻和提供方为准。
- 正式账号在独立 PostgreSQL 注册登录后完成 Windows 设备配对、同名工程选择、实际 Blender 渲染与 PNG 回传，回传摘要与本机文件一致。Android 真机回路待验。
- 只读 MCP 已通过官方 SDK 的 HTTP JSON 与 SSE 互操作。部署尚待提供者实际配置，契约见 [能力中心](../contracts/capability-hub.md)。
- Android 建置依赖升级后，26 项单测和调试包构建通过。OSV 对运行时及构建脚本两个解析图共 272 个条目扫描，未报告漏洞。APK 通过 v2 调试签名校验。
- 知涟增至 8 个主题、29 张卡片，新增 7 张低风险正文与 2 张待人工审校卡。Web 实际提交版本化纠错，获得 201 和可查询的待审核记录。触及高风险的卡片公开状态和来源，发布正文须登记实际人工复核。
