# 助手工具计划

`/v1/assistant/tools` 与 `/v1/assistant/plans` 使用当前账号 Bearer。工具目录返回工具 ID、参数 JSON Schema、核验依据和可用描述。`configured` 表示已具备配置或登记条件，执行时仍需通过上游校验。目录中的 Windows 工具检查当前账号和设备在线状态。MCP 仅发现账号被授权的只读来源。

| 路径 | 请求与结果 |
| --- | --- |
| `POST /v1/assistant/turn` | 已登录客户端可传 `plan_tools: true` 与 UUID `request_id`。匹配的目标返回 `plan_id` 指向已保存的待审计划。其他响应沿用当前问答与草案合同。 |
| `GET /v1/assistant/tools` | 查询当前目录和各工具所需参数。 |
| `POST /v1/assistant/plans` | `intent`、可选 `steps` 和 `model_consent`。步骤包含 `tool`、`arguments`，可提供 `depends_on` 与 `bindings`。单次同意后 DeepSeek 只能提出目录工具和参数。 |
| `GET /v1/assistant/plans` | 当前账号的最近 50 项计划。 |
| `GET /v1/assistant/plans/{plan_id}` | 消费者可刷新真实执行器状态。计划和结果可在新进程读回。 |
| `POST /v1/assistant/plans/{plan_id}/advance` | `expected_revision`、`approve: true`、可选 `step_index`、`arguments` 与 UUID `request_id`。先核对版本，再验证参数与当前权限。重发同一审批键可读回当前状态。 |
| `POST /v1/assistant/plans/{plan_id}/revise` | `expected_revision`、新 `steps` 和 `mode`。`append` 追加，默认 `replace_pending` 替换未派发项。 |
| `POST /v1/assistant/plans/{plan_id}/pause` | `expected_revision` 和 `paused`。控制本计划能否批准后续步骤。 |
| `POST /v1/assistant/plans/{plan_id}/cancel` | `expected_revision`。停止未派发步骤。已提交的工作仍由涟桥或 Fabric 管理。 |

`depends_on` 使用从零开始的前置步骤序号。省略时沿用上一步为前置的规则，显式 `[]` 表示独立步骤。输入绑定的格式是 `"bindings": {"task_id": {"step": 0, "output": "task_id"}}`，绑定须引用已声明、类型兼容且已完成的前置输出。批准请求不得覆盖绑定字段。

服务端补充 `WAITING_PARAMETERS` 和 `WAITING_DEPENDENCIES` 投影，并通过 `form` 提供字段约束、服务器默认值和真实候选。报价比较来自本人提供的金额和耗时，结果为 `INTERNAL_COMPLETED`。已经派发的步骤保留执行器引用。渲染经过涟桥 PNG 核验后才回读为 `VERIFIED`，执行器证据还包含真实状态、时间和产物摘要。设备曾确认接收但结果无法判定时显示 `UNKNOWN`。已派发步骤的修复由对应执行器管理。

计划存储在服务端账号下，纳入账号导出与删除。用户选择的意图传给规划模型，设备令牌、个人生活事件和存储凭据均不会作为规划参数。共享目标、涟桥设备和 MCP 来源继续受各自权限限制。工具目录仅提供实现了适配器的业务动作。
