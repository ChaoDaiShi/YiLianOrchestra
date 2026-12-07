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

## 本轮跨端闭环

| 能力 | 实现与实际证据 | 仍需外部条件 |
| --- | --- | --- |
| 原位缺失后继续渲染 | 任务可从找不到同名文件进入人工移交后重查。同一任务清除旧租约，仍需审核选中的工程和帧。正式账号、隔离 PostgreSQL、DPAPI 配对、真实 Blender 本机复制和回传已贯通 | Android 系统分享与手机到电脑的真机联调 |
| 个人模型加密同步 | Android 与 Web 使用同一 AES-GCM 封装，口令在本机使用。同账号的两个独立浏览器已实测过期版本 409、本机数据保留、重新核对合并及云端删除墓碑。Kotlin 与 Web Crypto 固定测试向量互通 | 两台真实设备的页面接续验收 |
| 本机记忆与候选建议 | Android 实现 BM25 和带版本的静态中文预训练字向量融合检索，过滤暂停和过期记录。已用下载并校验的真实向量验证无同字的查询召回。下一步候选列出上下文或本机记录依据，用户可关闭 | 真机延迟、耗电和独立用户样本；暂无校准概率 |
| 微涟、言涟与知识 | Web、Android 微涟支持显式登记、暂停、冷却、忽略和自愿效果反馈。言涟已有真实 DeepSeek 联调，建议增加可识别条件校验，反馈只在用户主动提交时入本机。Android 和 Web 知涟支持版本化纠错 | 微涟跨端同步及真实长期效果样本；正式票务凭据与高风险人工复核 |
| Android 入口 | 现有系统分享、磁贴与 SenseVoice，新增可拖动可隐藏悬浮球、系统助手选择入口、前台确认的本机截图 OCR。构建包核对 ML Kit 中文权重和四 ABI，41 项 JVM 单测通过 | 设备支持取决于系统；MediaProjection、兼容耳机与穿戴真机待验 |
| 页面、托管检查及正式工件 | 系统深浅色、减弱动效及键盘焦点已接入页面。托管 CI 基线 [e492143](https://github.com/ChaoDaiShi/YiLianOrchestra/actions/runs/47758880519) 8 个任务全通过。发布工作流以不可变 SHA 构建工件并核对签名和清单 | 实际生产 HTTPS 服务、正式签名和发布授权、独立真机验收 |

详细入口见 [个人同步契约](../contracts/personal-sync.md)、[Android 本机记忆](android-personal-memory.md)、[Android 屏幕辅助](android-screen-assist.md) 和 [正式发布工件](release-artifacts.md)。

本机正式模式的隔离 SQLite 密文同步持续测试运行 493.16 秒。服务在同一数据库上重启 3 次，共检查 120 个递增版本及 240 次读写请求，读回的密文与已提交内容一致。调用耗时 p50 为 31 ms，p95 为 47 ms。这组数据对应本机单账号的受控负载，不代表生产容量、长期用户效果或真实设备耗电。

## 行为候选的本机评估

取得明确授权的实际动作标签后，在 `server/` 运行 `uv run --locked python -m orchestra.prediction_metrics <本机样本.jsonl> --top-k 3 --bins 10`。每行包含当时按排序记录的 `candidates` 和同一观察窗口内核对的 `outcome`。如确有经定义的完整候选空间概率，可附 `probabilities` 对象，值总和为 1。脚本只对提供了有效概率的样本计算多分类 Brier 和分箱 ECE。样本缺失时对应指标为 `null`。当前单测只验证统计公式，尚无真实用户校准样本。

### Life Twin 前瞻结果评估

在 `server/` 运行 `uv run --locked python -m orchestra.prediction_metrics <决策快照.jsonl> --test-start 2027-01-03T00:00:00Z --as-of 2027-01-10T00:00:00Z`。以统一时点对同一预测目标保留每次实验决策，包括未告警的决策。每行记录参与者代号 `user_id`、场景 `scenario`、模型版本 `model_version`、生成时间 `generated_at`、当时可用证据的最晚观察时间 `evidence_observed_through`、训练标签最后可用时间 `trained_through`、结果窗口 `window_start` 至 `window_end`，以及布尔告警决策 `predicted_positive`。固定规则和未用标签训练的模型将 `trained_through` 填为 `null`。冷启动无可用证据时将 `evidence_observed_through` 填为 `null`。训练所用最后一个标签的可用时间必须早于测试起点，证据的观察时间必须早于或等于生成时间。

实际结果填写布尔 `actual_positive` 和首次可核对时间 `label_observed_at`。正例还填写事件真实发生时间 `actual_at`。实际事件必须发生在生成时间之后和结果窗口内，窗口结束时点不计入窗口。负例须待整个观察窗口结束后核实。标签延迟到截止日之后、证据先于结果失效、或实际标签缺失的记录计入不可评估数量。按同一窗口单独核对了实际动作类别时，可同时填 `outcome`、预测时排序的 `candidates`，以及实际提供的候选空间概率 `probabilities`。报告分别给出参与者、场景及两者交叉分组的有效标签量、混淆矩阵、比率和真阳性提前量。

Android 私人快照可用 `uv run --locked python -m orchestra.prediction_metrics <life-twin.json> --android-export --user-id P01 --test-start 2027-01-03T00:00:00Z --as-of 2027-01-10T00:00:00Z --labels <本机核对结果.jsonl>`。标签文件每行用 `prediction_id` 关联原始预测，并填写 `actual_positive`、`actual_at` 和 `label_observed_at`。参与者核对预测所指事件是否实际发生，干预回执和目标达成反馈另作干预效果记录。这个入口只统计保存了可追溯证据的前瞻告警。Android 未保存未告警窗口，因此召回、误报率、漏报率以及相应计数均为 `null`。截止时间最晚可设为快照导出的时间。

真实试验由自愿参加者先确认场景、观察窗口和退出方式。参与者留存本机快照及逐条核对的标签，登记无结果和撤回时点，并选择是否提供匿名汇总。另记录干预实际帮助、不必要打扰、任务完成、本机能耗和内存。发布结果按单元测试、合成场景、真实设备、真实参与者分别列出规模与观测窗口。真实预测表现目前无可发布的样本指标。
