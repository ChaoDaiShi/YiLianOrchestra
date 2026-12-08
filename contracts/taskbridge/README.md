# 涟桥跨端任务契约

手机、Web 与 Windows 共用 `/v1/taskbridge`。用户接口使用协作账号 Bearer，Windows 轮询和回执使用该电脑的设备 Bearer。一次性码分为设备配对与同一账号接续两种，十分钟有效。设备只能领取派给自身的任务。

| 用户接口 | 请求与行为 |
| --- | --- |
| `POST /pairings` | `kind` 为 `windows` 或 `account`，缺省为 Windows，返回 `code` 与 `expires_at` |
| `POST /account/pair` | 接续方提交 `code`，返回当前账号的会话 |
| `POST /devices/pair` | Windows 提交 `code`、`name` 和可选的 `capabilities`，获设备身份及一次返回的设备令牌 |
| `GET /devices` | 返回设备、心跳推导的在线状态与最近一次 `capabilities`。在线窗口为 45 秒 |
| `POST /devices/{id}/revoke` | 撤销设备凭据，取消待执行任务。已确认开始的任务进入结果未知 |
| `POST /tasks` | 提交 `device_id`、`filename`、可选的 `size_bytes` 和 UUID `request_id`。同一账号、同一请求 ID 与相同参数产生一个任务 |
| `GET /tasks`、`GET /tasks/{id}` | 读取账号私有快照和按版本记录的状态。[TaskView 结构](task.schema.json) |
| `POST /tasks/{id}/approve` | 提交 `candidate_id`、非负整数 `frame`、`expected_revision`。所有任务都需要明确选择候选和确认 |
| `POST /tasks/{id}/cancel` | 提交 `expected_revision`，允许取消到已派发但尚未确认开始为止 |
| `POST /tasks/{id}/retry-lookup` | 当 `can_retry_lookup` 为 `true` 时，操作者确认文件已复制到已授权 Windows 目录，再提交 `expected_revision` 重新查找 |
| `GET /tasks/{id}/artifact` | 下载同账号的已核验 `image/png`，ETag 对应回执产物 SHA-256 |

| Windows 接口 | 请求与行为 |
| --- | --- |
| `POST /worker/claim` | 返回 `job` 或 `null`，更新设备心跳。可选 `capabilities` 更新该设备的能力记录。任务通过 `id`、`lease` 绑定本次派发 |
| `GET /worker/status` | 使用本设备凭据读取状态、当前负载、最近成功与最近错误。读状态不会续心跳。 |
| `POST /worker/tasks/{id}/candidates` | 上传授权目录内同名工程的相对路径、大小和 SHA-256，或者可说明的查找失败 |
| `POST /worker/tasks/{id}/ack` | 绑定已批准渲染派发，服务确认 ACK 后才运行 Blender |
| `POST /worker/tasks/{id}/heartbeat` | 延长当前查找或已确认执行的租约。租约为 120 秒 |
| `POST /worker/tasks/{id}/result` | 上传同一租约的退出证据与 PNG，或执行失败原因。PNG 上限为 20 MiB |

成功路径为 `CREATED → LOCATING → APPROVAL_REQUIRED → AUTHORIZED → DISPATCHED → ACKNOWLEDGED → VERIFIED`。查找可以安全地重新派发。尚未 ACK 的过期派发可以领取新的租约。ACK 后失联进入 `UNKNOWN`，不重新执行原有动作。未撤销设备可以为未知任务补交同一租约的结果。端上收到 409 时刷新任务快照。

设备、任务、回执和 PNG 受账号权限约束。设备批准资源包含所选候选的摘要、大小和相对位置。服务收到成功回执时复核选定工程、帧、退出码及产物摘要再设为 `VERIFIED`。这条链路只传 .blend 的线索和渲染输出，工程文件在 Windows 目录中读取。网络部署通过 HTTPS 传输账号凭据、任务元数据和结果。

Windows 能力记录包含 `platform: "windows"`、`agent_version`、`blender_version` 与 `actions`。代理在配对和启动时执行本机 `blender --version`。查找能力为 `blend.lookup`，识别 Blender 版本时增加 `blend.render.preview`。能力记录只含版本与操作类型，旧代理继续按原方式领取任务，未上报设备的 `capabilities` 为 `null`。

V1.2 增加 `directory_ready` 和 `agent_commit_sha`。代理每 30 秒重查目录与 Blender。`last_seen_at` 等待首次运行时为 `null`。`execution` 汇总每个动作的支持、配置、授权、在线、版本与原因。`SUPPORTED` 表示服务支持但还缺设备报告，`READY` 表示有配置和授权且在线，`BUSY` 表示存在活动租约，`DEGRADED` 表示设备已登记但离线，`UNAVAILABLE` 表示权限失效或资源不可用。正式环境批准渲染前检查在线，离线时提交的查找只会进入 `CREATED` 排队。

原位查找未发现同名文件时，任务为 `FAILED` 且 `can_retry_lookup` 为 `true`。操作者可以选择原件，经系统分享选择接收方式，或手动复制到 Windows 已授权目录。服务只处理任务状态、候选和回执。确认复制完成后重试沿用任务 ID 和原设备，旧租约失效。新候选仍由操作者选择工程、帧号并批准。查找错误和渲染失败沿用各自的失败状态。

运行时 OpenAPI 由 `GET /openapi.json` 提供。端到端可复跑用例参见 [Windows 代理验收](../../windows/smoke_taskbridge_agent.py)。
