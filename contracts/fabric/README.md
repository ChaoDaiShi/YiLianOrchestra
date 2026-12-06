# 涟序引擎工作流 DSL 1.0

本目录是 D-001 的设计合同。业务运行时按 [SDD V1.0](../../docs/SDD-v1.0.md) 落地。

| 文件 | 说明 |
| --- | --- |
| [workflow.schema.json](workflow.schema.json) | 工作流定义、六类节点与类型化数据绑定 |
| [capabilities.v1.json](capabilities.v1.json) | 首批能力接口、执行方、效果及授权范围 |
| [node-message.schema.json](node-message.schema.json) | 设备派发、接收确认与执行结果 |
| [api-draft.openapi.json](api-draft.openapi.json) | Fabric REST 接口设计合同 |
| [persistence-design.sql](persistence-design.sql) | PostgreSQL 15 张表的设计草案 |
| [examples](examples/) | 可运行的版本化工作流定义、路线子流程与设备消息验证数据 |

新建出发提醒使用 `mobility.departure@2`。创建者明确提供最晚到达时间、预计路程分钟和预留缓冲，设备在计算出的出发时点接收提醒。已有运行继续使用创建时的定义版本。

## 定义与依赖

定义由 `id`、`definition_version`、`dsl_version`、`authority`、输入和输出端口、入口、节点和边组成。`local` 定义只使用注册的本机能力。`shared` 图由云端主控，可按节点调度本机能力。公开模板内容不携带用户原始私有记录。

图只允许一个无入边入口。每个普通节点只有一条入边。多个路径显式通过 `join` 汇合。边的 `case` 只用于条件及审批结果。普通成功节点的多条无条件出边表达并行。`join.results` 以活动入边的来源节点 ID 为键，值为该来源的输出对象。跳过的分支不会进入结果对象。

输入和输出声明 `type` 和 `visibility`。绑定三选一：`{"input":"title"}`、`{"node_output":{"node":"plan","port":"candidate_ref"}}`、`{"literal":"可分享文字"}`。具名引用为顶层端口，复杂值由能力端口文档定义。`reference` 是授权域里的不透明标识。`timestamp` 必须含偏移。私有输入不能绑定共享端口。静态引用需要在所有可达控制路径上可用，跨互斥分支取值使用汇合结果。

## 能力、权限与失败

`call` 的 `capability` 包含固定版本。注册表给出允许的目标方、风险等级、最小授予项、效果策略、输入和输出。`required_devices` 按冻结成员集合派发，有汇总策略的能力才可使用。L2 动作在 DSL 给出 `approval`，并要求从入口抵达动作的每条路径都跨越对应 `approved` 边。派发与执行仍要按 SDD 再校验授权。`reconcile` 能力遇到未确认外部效果须核验。`retry` 只有次数和等待秒数两项，次数含首次执行。未定义自动重试时以一次派发为上限。

`wait` 支持时间点或事件。事件在有效期内以类型和关联键匹配，成功时输出 `event_ref`。`approval` 支持所有者或必需参与者确认，只有 `approved` 或 `rejected` 两条合法结果类型，过期进入等待终止处理。`subflow` 绑定已发布的定义版本，层数包含根且不超过三层。

能力执行和状态恢复的规范顺序在 SDD。样例校验不调用模型、地图、日历或真实第三方服务。

## 静态验证

在仓库根目录运行：

~~~powershell
uv run --with jsonschema --with openapi-spec-validator python -X utf8 tests/fabric/verify_contracts.py
~~~

校验器检查 JSON Schema、结构和类型、审批路径、子流程、设备消息及 OpenAPI。真实授权、调度、闭包修复以及平台操作由后续运行时验证。
