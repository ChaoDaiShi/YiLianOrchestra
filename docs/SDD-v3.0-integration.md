# PID V3.0 接入、使用与验收

本页记录万象序当前工作区的工程实现。现有活动协作、目标版本与工作流设计见 [SDD V1.0](SDD-v1.0.md)。

Life Twin V1.1 通过 Room 的本机评估版本连接来源变更、WorkManager 和 Compose。状态、证据权重、观察窗口与动作回执见 [V1.1 实施和验收矩阵](life-twin-v1.1.md)。

生活孪生原始证据、分析结果和私人执行日志保存在 Android 本机 Room 或当前浏览器。Android 的 Room 4→5 迁移添加事件、记录及私人运行表。端侧先评估证据，再由用户确认执行。仅在用户选择维度并提交口令时，StateMesh 保存摘要密文和版本。参见 [生活孪生契约](../contracts/life-twin/README.md) 与 [验收记录](life-twin-v1.md)。

助手接收用户自行描述的目标，按实际缺项询问。消费比较读取用户提供的候选名称和价格。行程保留用户给出的停靠顺序，并询问出发日期与时间。新建出发流程根据明确的最晚到达时间、路程用时和缓冲计算提醒。描述涉及多个工作流时，由操作者选择先处理的目标。

## 涟桥跨端原位渲染

1. 在 Android 或 Web 的涟桥创建协作身份。另一端用一次性账号接续码连接同一身份。
2. 在已登录的涟桥生成电脑配对码。在 Windows 运行代理，指定服务地址、授权根目录和 Blender 路径。[配对命令](../windows/README.md)
3. 从 Android 分享 .blend 附件，或手动输入文件名。分享采集文件名和可用的大小线索。Web 也能从本地文件选择器提取这两个字段。
4. 选择电脑并查找同名工程。核对候选相对路径、大小和 SHA-256，选中目标和帧号，再批准一次 PNG 预览。
5. 代理确认租约、核对源工程并用本机 Blender 渲染。Android 和 Web 下载账号私有的 PNG，核对回执中的 SHA-256 后显示预览。

服务端负责账号、设备、任务状态、批准版本和结果验证。代理断线恢复后补交已完成的回执。已确认开始但无法证明结果的任务进入结果未知，保留原租约供迟到的真实回执核对。原工程文件保留在授权目录，云端接收的是线索、执行证据和衍生预览。 [涟桥契约](../contracts/taskbridge/README.md)

Android 将用户已主动提交的查找写入账号专用的本机队列，联网后使用同一个请求 ID 投递。待发条目可取消，永久失败可查看原因。已获得的设备与任务快照保留在本机，批准渲染与撤销设备在当前在线操作中处理。

## 知涟和观影

知涟目录由影院、出行、数字生活和公共服务四个主题组成。知识条目展示结论、适用条件、步骤、练习、版本、复核期限和官方来源。学习进度留在当前设备。高风险交通条目由维护者登记实际人工审核后发布。已过复核期和已撤回内容从可用知识中移除。

观察到的影厅技术条件和实时排期分开。影院与场次查询使用影乐星只读接口。请在部署环境提供平台分配的 `YINGLEXING_APP_ID`、`YINGLEXING_APP_SECRET`，业务调用只查询影院和排期。页面显示网售参考原价、来源和有效时间。缺少实际价格时可填写个人取得的报价和交通费用。Web 可将选中场次及本次交通费带入观影比较，预算、画幅和音效偏好在当前客户端计算。 [知识接口与审核命令](../contracts/lifeatlas/README.md) · [票源契约](../contracts/lifeatlas/live-api.md)

## 言涟和个人模型

Android 和 Web 均可启用言涟并设定本人改善目标。个人目标与启用状态留在当前设备，草稿在当前页面处理。用户单次同意时，言涟把当次草稿和目标交给已配置的 DeepSeek。用户可复制原文、清晰坚定版或协作沟通版。Android 还可从系统分享导入经本人确认的文本，助手与言涟的语音按钮将识别结果填入草稿。

Android 可添加「助手」与「涟桥」快捷设置磁贴。在「本机 → 助手悬浮入口」可授权并开启悬浮按钮，点按打开助手。悬浮入口的停止控制位于本机设置与前台通知。

Web 的个人模型支持保存、编辑、停用和删除明确目标、准则、偏好、观察与私有记忆。主动搜索关键词可检索本机私有记忆。下一步建议以启用的目标与偏好为依据，受准则控制，由本人打开对应能力。观影偏好可单独启用预填。

## V1.2 助手与发布标识

助手的工具计划在当前账号保存。步骤可由用户选择，也可把本次目标单独授权给 DeepSeek 识别。每步在确认前显示所需参数和验证依据，批准后通过同一涟桥、涟序、知涟、地图和 MCP 实现运行。客户端刷新计划时回读原执行器状态。成功的本机查找、渲染提交和 PNG 核验分别通过涟桥展示。 [工具计划契约](../contracts/assistant-plans.md)

Android `versionCode=9` 使用原应用标识，并原地把 Room 6 升至 7。旧助手记录在未登录的设备档案下继续可见，来源标为 `UNKNOWN_PROVENANCE`。新记录归当前档案。Web 助手沿用旧未登录本机存储，并根据已登录账号使用独立键。生活事件导出在来源和证据之外增加 `data_provenance`，原始生活事件仍本机保留。

V1.2 四端从 [发布清单](../contracts/product-release.json) 读取 `1.2.0` 及协议范围。Android、Web 和 Windows 新客户端发送 `X-Orchestra-Protocol: 1`。显式版本不兼容的请求在业务执行前返回 `426`。旧客户端未发送该头时继续适用 `/v1` 合同。构建 SHA 不同时可在关于页核对。

## 部署用法

使用 [快速开始](../快速开始.md) 启动本机服务。Docker Compose 的账号和 TaskBridge 状态保存在 PostgreSQL 数据卷，知涟审核版本仓保存在独立的 `orchestra-lifeatlas` 数据卷。维护者可在 API 容器中用同一个 `LIFEATLAS_LIBRARY_DB` 运行知识审核命令。

跨设备访问请使用 HTTPS 与可访问的域名。可使用现有 HTTPS 反向代理，或在 DNS 与端口就绪后用 [HTTPS Compose 配置](../infra/compose.https.yaml)。为正式安装包设置 `-PorchestraApiUrl=https://实际域名`。Windows 代理和手机使用同一服务地址。开发调试包的 `10.0.2.2` 属于模拟器访问宿主的地址。

```powershell
$env:ORCHESTRA_PUBLIC_HOST = '你的已配置域名'
docker compose -f infra/compose.yaml -f infra/compose.https.yaml config --quiet
docker compose -f infra/compose.yaml -f infra/compose.https.yaml up -d --build
```

## 验收层级

| 范围 | 可复跑入口 |
| --- | --- |
| 账号、设备、任务、证据与恢复 | 在 `server` 运行 `uv run --locked python -m pytest -q`，按需设置独立验收数据库的 `TEST_DATABASE_URL` |
| Windows 原位执行 | `python -B -m unittest discover -s windows -v` 与 [真实 Blender 代理烟雾测试](../windows/smoke_taskbridge_agent.py) |
| Web | 在 `web` 执行 `npm run build`，用涟桥真实批准一次渲染并验证 PNG。知涟、言涟、个人模型和观影比较有独立入口 |
| Android | 构建 `testDebugUnitTest` 和 `assembleDebug`，真机通过正常安装渠道验证系统分享、快捷设置、语音与 PNG 展示 |

PID 的实验指标要基于实际样本与记录。票务生产场次需来自已授权的生产账号，真机回路需真实 Android 设备，交通高风险内容需人工审校。机型专属的默认助手或电源键、屏幕感知以及穿戴设备适配需要相应平台权限和设备单独验收。
