# 涟序引擎工作流 DSL 1.0

本目录是 D-001 的设计合同。业务运行时按 [SDD V1.0](../../docs/SDD-v1.0.md) 落地。

| 文件 | 说明 |
| --- | --- |
| [workflow.schema.json](workflow.schema.json) | 工作流定义、六类节点与类型化数据绑定 |
| [capabilities.v1.json](capabilities.v1.json) | 首批能力接口、执行方、效果及授权范围 |
| [node-message.schema.json](node-message.schema.json) | 设备派发、接收确认与执行结果 |
| [action-state.schema.json](action-state.schema.json) | 私人和共享运行时共用的动作状态与回执语义 |
| [api-draft.openapi.json](api-draft.openapi.json) | Fabric REST 接口设计合同 |
| [persistence-design.sql](persistence-design.sql) | PostgreSQL 15 张表的设计草案 |
| [examples](examples/) | 工作流和设备消息契约用例，供静态验证及已登记定义读取 |

新建出发提醒使用 `mobility.departure@2`。创建者明确提供最晚到达时间、预计路程分钟和预留缓冲，设备在计算出的出发时点接收提醒。`mobility.departure@1` 保留历史记录和已确认派发的回执入口，停止启动及派发提醒。

`spending.compare@2`、`travel.weekend@2` 和 `travel.routes@2` 使用 `cloud.travel.driving_route@1` 查询道路路线。起终点使用已明确共享的详细地址或 `纬度,经度`（高德 GCJ-02），服务端配置 `FABRIC_AMAP_KEY` 或 `FABRIC_AMAP_KEY_FILE` 后请求高德地图。

- `route.status=available` 时提供 `mode`、`provider`、`source`、`fetched_at`、`distance_meters`、`distance_km`、`duration_min`、`basis` 和 `navigation`。预计车程基于查询时返回的规划路线。
- `route.status=unavailable` 时提供 `reason`。消费仍按已提交的价格比较，行程标为待补路线。

应用内的共同确认使用 `INTERNAL_CONFIRMATION`。人工评估与履约记录使用 `USER_REPORTED`。Android 系统受理通知使用 `SYSTEM_ACCEPTED`，连接到当前派发的记录。第三方路线读取得到有效数据时才记 `PROVIDER_OBSERVED`。受限路线节点公开 `UNAVAILABLE`，并保留供比较或草案继续使用的结果。

## 定义与依赖

定义由 `id`、`definition_version`、`dsl_version`、`authority`、输入和输出端口、入口、节点和边组成。`local` 定义只使用注册的本机能力。`shared` 图由云端主控，可按节点调度本机能力。公开模板内容不携带用户原始私有记录。

`personal` 供生活孪生本机执行。Android 随包使用 [私人模板](personal/) 的固定版本，以本机运行编号关联审批、调度和回执。个人提醒与本机计划改期要求分别批准。涟桥预览以本人选择设备并提交查找作为委托入口，随后由涟桥核对所选工程及帧号。生活证据标识留在原设备。服务端共享运行入口仍要求共享目标和 `shared` 定义。标记 `personal_only` 的能力只接受私人定义。

## 动作状态与回执

共享状态表达单项动作。一个图可以有多个并行状态，图级 `WAITING`、`BLOCKED` 和 `SUCCEEDED` 继续表达整次运行。共享节点的 `WAITING` 按节点类型表达 `WAITING_APPROVAL` 或 `SCHEDULED`，有效的批准票据表达 `AUTHORIZED`。共享设备节点 `DISPATCHED` 和 `ACKNOWLEDGED` 同义，含 `DEVICE_OBSERVED` 证据的成功结果表达该设备动作的 `VERIFIED`。已有 API 字段和节点状态继续供现有客户端使用。

| 阶段 | 语义 |
| --- | --- |
| `CREATED`、`WAITING_APPROVAL`、`AUTHORIZED` | 已接收请求、等待有效批准、已有当前动作批准 |
| `SCHEDULED`、`DISPATCHED` | 在队列或等待时点、执行已进入派发边界 |
| `ACKNOWLEDGED` | 系统或设备接口已受理。Android 通知调用回执为 `SYSTEM_ACCEPTED` |
| `VERIFIED` | 预先声明的动作结果已核验。万象序计划事务写入为 `LOCAL_STATE_VERIFIED`，涟桥校验 PNG 为 `BRIDGE_ARTIFACT_VERIFIED` |
| `FAILED`、`UNKNOWN` | 已知执行失败、外部效果无法确定。对 `UNKNOWN` 应先核对现有派发证据 |
| `CANCELLED`、`EXPIRED`、`PLAN_CHANGED` | 执行已取消、操作窗口已过、原始条件已变化 |
| `REVERTED` | 已执行的本机计划改动通过反向写入撤销 |

用户可以单独记录实际目标达成或未达成。系统通知回执仅记录接口受理，阅读提醒需用户反馈。本机计划写入的核验依据来自本机事务，外部日历使用自身的同步结果。涟桥排队、定位和设备接收保留涟桥状态，PNG 核验后才写入私人结果回执。

私人提醒须在创建后 24 小时内及目标时间前完成批准。已批准提醒的派发窗口自目标时间起计，满 5 分钟关闭，包含重启恢复。通知权限须在批准及派发时有效。本机撤销相关数据授权会取消受影响的待执行动作，暂停自动建议保留已经单独批准的安排。重复批准不会重新发起已安排的动作。Room 先保存 `DISPATCHED`，随后以相同运行编号作为通知标签提交系统。重启遇到已有派发记录时，用同一标签核对系统当前通知，匹配则恢复 `ACKNOWLEDGED`，缺少证据则记为 `UNKNOWN`。未有新批准的旧派发不会再次提交通知。改期的计划写入与执行结果同事务提交，撤销要求当前计划仍与此次改期写入一致。

图只允许一个无入边入口。每个普通节点只有一条入边。多个路径显式通过 `join` 汇合。边的 `case` 只用于条件及审批结果。普通成功节点的多条无条件出边表达并行。`join.results` 以活动入边的来源节点 ID 为键，值为该来源的输出对象。跳过的分支不会进入结果对象。

输入和输出声明 `type` 和 `visibility`。绑定三选一：`{"input":"title"}`、`{"node_output":{"node":"plan","port":"candidate_ref"}}`、`{"literal":"可分享文字"}`。具名引用为顶层端口，复杂值由能力端口文档定义。`reference` 是授权域里的不透明标识。`timestamp` 必须含偏移。私有输入不能绑定共享端口。静态引用需要在所有可达控制路径上可用，跨互斥分支取值使用汇合结果。

## 能力、权限与失败

`GET /v1/workflow-definitions` 返回当前登记的共享工作流及调用者的 `availability`。`available` 表示具备所需接入和权限，`limited` 表示可以执行部分步骤且有可读的受限原因，`unavailable` 表示需要按 `reason` 连接服务或完成授权。启动工作流时，服务端重新检查权限和依赖。正式环境读取显式登记且匹配版本的定义。已经启动的历史版本按持久化定义恢复。

历史运行的 `provenance=LEGACY_TEMPLATE_FIELDS` 表示输入组合与旧 Web 示例表单一致，原始记录仍保留。`RETIRED_ROUTE_ESTIMATE` 表示旧路线来自已停用的直线估算，界面显示当前不可用。

`call` 的 `capability` 包含固定版本。注册表给出允许的目标方、风险等级、最小授予项、效果策略、输入和输出。`required_devices` 按冻结成员集合派发，有汇总策略的能力才可使用。L2 动作在 DSL 给出 `approval`，并要求从入口抵达动作的每条路径都跨越对应 `approved` 边。派发与执行仍要按 SDD 再校验授权。`reconcile` 能力遇到未确认外部效果须核验。`retry` 只有次数和等待秒数两项，次数含首次执行。未定义自动重试时以一次派发为上限。

`wait` 支持时间点或事件。事件在有效期内以类型和关联键匹配，成功时输出 `event_ref`。`approval` 支持所有者或必需参与者确认，只有 `approved` 或 `rejected` 两条合法结果类型，过期进入等待终止处理。`subflow` 绑定已发布的定义版本，层数包含根且不超过三层。

能力执行和状态恢复的规范顺序在 SDD。样例校验不调用模型、地图、日历或真实第三方服务。

## 静态验证

在仓库根目录运行：

~~~powershell
uv run --with jsonschema --with openapi-spec-validator python -X utf8 tests/fabric/verify_contracts.py
~~~

校验器检查 JSON Schema、结构和类型、审批路径、子流程、设备消息及 OpenAPI。真实授权、调度、闭包修复以及平台操作由后续运行时验证。
