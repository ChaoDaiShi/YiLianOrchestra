# 助手工具计划

`/v1/assistant/tools` 与 `/v1/assistant/plans` 使用当前账号 Bearer。工具目录返回工具 ID、参数 JSON Schema、核验依据和可用描述。`configured` 表示已具备配置或登记条件，执行时仍需通过上游校验。目录中的 Windows 工具检查当前账号和设备在线状态。MCP 仅发现账号被授权的只读来源。

| 路径 | 请求与结果 |
| --- | --- |
| `GET /v1/assistant/tools` | 查询当前目录和各工具所需参数。 |
| `POST /v1/assistant/plans` | `intent`、可选 `steps` 和 `model_consent`。手工步骤包含 `tool` 与 `arguments`。单次同意后 DeepSeek 只能提出目录工具和参数。保存后在 `WAITING_APPROVAL`。 |
| `GET /v1/assistant/plans` | 当前账号的最近 50 项计划。 |
| `GET /v1/assistant/plans/{plan_id}` | 消费者可刷新真实执行器状态。计划和结果可在新进程读回。 |
| `POST /v1/assistant/plans/{plan_id}/advance` | `expected_revision`、`approve: true`、可选 `arguments`。先核对版本，再验证参数与当前权限，一次执行一个步骤。 |
| `POST /v1/assistant/plans/{plan_id}/revise` | `expected_revision`、新 `steps` 和 `mode`。`append` 追加，默认 `replace_pending` 替换未派发项。 |
| `POST /v1/assistant/plans/{plan_id}/pause` | `expected_revision` 和 `paused`。控制本计划能否批准后续步骤。 |
| `POST /v1/assistant/plans/{plan_id}/cancel` | `expected_revision`。停止未派发步骤。已提交的工作仍由涟桥或 Fabric 管理。 |

步骤按顺序执行，`depends_on` 使用步骤序号表示直接前置步骤。A 步骤实际完成后，B 步骤才开放审批。工作流的 `INTERNAL_COMPLETED` 保留原节点各自的证据。涟桥活动为 `SUBMITTED` 时只记录任务关联；直到涟桥实际校验 PNG 后，助手才回读 `VERIFIED` 和回执。结果未知、失败、取消及不可用可分别在原执行器核对。

计划存储在服务端账号下，纳入账号导出与删除。用户选择的意图传给规划模型，设备令牌、个人生活事件和存储凭据均不会作为规划参数。共享目标、涟桥设备和 MCP 来源继续受各自权限限制。工具目录仅提供实现了适配器的业务动作。
