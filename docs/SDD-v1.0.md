# 忆涟·万象序——完整系统详细设计说明书

**SDD V1.0 · 2026 年 12 月 4 日**

产品 **忆涟·万象序 / YiLian ORCHESTRA**

核心运行时 **涟序引擎 · YiLian Flow Fabric**

对应 [PID V2.1](PID-v2.1.md) 与 [架构决策 D-001](decisions/D-001-flow-fabric.md)

PID V3.0 已纳入知涟底座和涟桥原位执行。当前工程增量见 [V3.0 接入设计](SDD-v3.0-integration.md)。

## 1. 设计基线与范围

项目按目标驱动、动态编排、端云协同、持续履约建设。目标契约描述人要完成的结果、约束和证据。模型把授权范围内的输入转换为候选计划，确定性校验器检查执行图，涟序引擎管理执行、等待、审批与恢复。将算法、智能体、地图和设备操作登记为可调用能力。

v0.3 已具备多人活动、候选版本、回执、Android 缓存和离线队列，以及 Compose 环境。相关实现以提交 `bcd5502` 和 [v0.3 同步说明](android-sync-v0.3.md) 为起点。本文定义 D-001 生效后的目标实现。六类节点的 DSL、节点消息与场景样例可静态校验。双端运行时、第三方接入和真实用户实验按第 12 节分阶段交付。

首个运行切片是三人活动协调。其后五个主场景共用控制图、能力注册、审批、回执和重规划机制。消费场景提供选项比较，旅行场景提供行程组织，首版保留人工控制的外部承诺。生活节奏作为复用日程和通知的模板。

| 要求 | 设计落点 | 验收 |
| --- | --- | --- |
| RQ1 目标可计算 | 目标契约、具名类型端口、图编译 | 候选准确率，DSL 拒绝非法图及缺失参数 |
| RQ2 端侧数据控制 | 本地执行器、共享投影、动作级授权 | 私有信息留端，授权撤销使下一次本地执行停止 |
| RQ3 多方协调 | 冻结参与者、最小投票、全员门槛 | 三名独立参与者及退出、拒绝、超时用例 |
| RQ4 运行中修复 | 影响键索引、子图替换和图修订 | 保留有效输出，比较全量与增量重规划 |
| RQ5 持续履约 | 持久命令、执行租约、回执和恢复 | 断网、重连、重复事件、结果不明和重启 |

## 2. 架构与模块责任

~~~mermaid
flowchart LR
    User["用户"] --> App["Android 本地执行器"]
    Guest["协作参与者"] --> Web["Web 协作界面"]
    App <-->|共享命令与回执| API["FastAPI / 工作流 API"]
    Web <-->|流程状态与审批| API
    App --> Room["Room 私有数据、日志与离线队列"]
    API --> Engine["云端编排器"]
    Engine --> Store["PostgreSQL 流程状态、事件与任务"]
    Engine --> Planner["模型和确定性规划"]
    Engine --> Worker["持久调度与云端能力"]
    Worker --> Store
~~~

继续采用模块化单体。Android 原生应用、Vue 协作 Web、FastAPI、Worker 与 PostgreSQL 通过同一 Monorepo 和 Compose 验收。API 和 Worker 可从同一服务镜像分别启动。Worker 在事务中声明可运行工作，执行和外部请求在事务外完成。地图、模型、天气和日历通过能力适配器接入。有公共 API 的本机功能优先通过原生能力实现。

| 模块建议位置 | 职责 | 输入与输出 |
| --- | --- | --- |
| `contracts/fabric/` | 版本化 DSL、能力注册表、端云消息与场景样例 | JSON Schema、注册项、原子节点与模板 |
| `server/orchestra/fabric/compiler` | 编译和连通性、类型、权限校验 | DSL + 注册版本 → 不可变编译图、摘要、诊断 |
| `server/orchestra/fabric/runs` | 处理命令、状态转换和投影 | RunCommand + 当前版本 → 状态事件、新快照 |
| `server/orchestra/fabric/scheduler` | 注入定时信号、持久任务、领取和租约 | ReadyNode → Dispatch 或云端租约 |
| `server/orchestra/fabric/repair` | 影响定位、候选图预览、修订提交 | Signal + 当前图 → RepairPreview → GraphRevision |
| `server/orchestra/fabric/policy` | 参与者范围、授权、审批与能力效果校验 | Actor、Node、Grant → Decision |
| `server/orchestra/fabric/planning` | 模型结构化建议、模板组合及约束求解 | 允许提交的目标摘要和约束 → 候选图 |
| `server/orchestra/fabric/adapters` | 调度地图、模型、协作者和其他云端提供方 | Schema 校验后的输入 → 结果或核验句柄 |
| `android/.../fabric/local` | 执行本机节点、检查权限、处理通知和回执 | 设备派发 + 本机授权 → 本机执行日志、最小回执 |
| `android/.../fabric/sync` | 本机队列、共享快照、到达游标与前后台同步 | 共享命令和消息 → Room 投影、同步结果 |
| `web/src/fabric` | 共享运行时间线、审批和受影响节点提示 | 共享投影和参与者身份 → 用户命令 |

业务层依赖注册表与协议。移动 UI 通过 ViewModel 调用本机仓库。模型接口只返回候选结构，消息校验和授权在确定性模块执行。运行结果从可信状态投影读取，界面收到的模型解释作为文本显示。

## 3. 领域对象、版本与权威

| 对象 | 标识和约束 | 权威 |
| --- | --- | --- |
| GoalContract | `goal_id`、所有者、参与者、约束、允许能力、成功判据、证据策略、`goal_revision` | 私人目标在 Room。共享目标在 PostgreSQL |
| WorkflowDefinition | `id + definition_version`，`dsl_version`，`authority`，类型端口、节点、边、登记的能力和子模板版本 | 定义发布库，发布后只读 |
| Run | `run_id`，目标、可选父运行、运行状态、`run_revision`、当前 `graph_revision`、`last_event_seq` | 共享运行由云端推进。本机运行由 Room 推进 |
| GraphRevision | `run_id + graph_revision`，定义、编译图、输入快照引用、差异摘要和值摘要 | 各自运行权威 |
| NodeInstance | `run_id + node_id + node_epoch`。结果输入摘要、依赖边状态和活跃执行 | 各自运行权威。设备执行详情在本机追加记录 |
| Dispatch | `dispatch_id`，设备、参与者、时代、尝试次数、租约、效果键、授权引用和冻结参数 | 共享派发由云端签发，本机派发由本机签发 |
| Approval | `approval_id`，具体目标节点、效果摘要、参与者集合、范围版本、到期时间和决定 | 共同确认在 PostgreSQL，本机确认及系统权限在 Android |
| Receipt | `evidence_id`、节点身份、来源、可信等级、最小结果和时间 | 由执行方落库，允许共享的字段才同步 |
| Signal | `signal_id`、`kind`、`source`、相关引用、影响键及到达时间 | 由运行权威持久化，设备只上传允许共享的部分 |

服务端命令接受后才递增 `run_revision`。改变运行图时递增 `graph_revision`。需要替换的节点递增 `node_epoch`。`event_seq` 在单一 run 内单调，安全接收依赖日志顺序，领域事件的发生时间用于展示和业务判断。先有版本快照，再发送命令抵达的版本。事件与缓存以服务端投影为准。持久时间用 UTC 或 RFC 3339 带偏移形式表示，涉及人为时间窗时另存 IANA 时区。钱用整数最小货币单位和 ISO 货币代码表示。节点键与 schema 使用稳定 ASCII 标识，中文文本供人阅读。

**数据可见性**分为 `private` 与 `shared`。共享定义、命令和回执只携带共享数据。Android 的日历、地址明细、偏好和令牌留在权限允许的本机范围。从本机原始数据得到的共享可行性结论，由明确登记的能力投影并经过授权检查。以私人条件选择路径的控制结果也属于私人信息，在本机运行图内处理。协商目录保存活动所需的参与者和最小判断，面向其他参与者提供聚合结果。

## 4. DSL 与控制图语义

机器契约见 [工作流 Schema](../contracts/fabric/workflow.schema.json)、[能力注册表](../contracts/fabric/capabilities.v1.json)、[节点消息](../contracts/fabric/node-message.schema.json)。DSL 分支的确定性原语只进行标量相等比较。复杂约束由有明确定义的能力求解，再把布尔值或枚举交给分支。

| 节点类型 | 必要配置 | 执行结果 |
| --- | --- | --- |
| `call` 能力调用 | `capability`、`target`、`args`，按需写 `approval`、`retry`、`impact_keys` | 类型化输出，或明确失败／不确定结果 |
| `branch` 条件 | 引用的标量、`cases` 与 `default_case` | 唯一命名结果。相同结果允许激活多条边 |
| `join` 汇合 | `policy = all_active` | 收齐全部已激活入边后输出 `results`，按来源节点标识填入允许读取的输出 |
| `wait` 等待 | `until`，或 `signal + correlation + expires_at` | 到时推进，或获得唯一持久信号并输出 `event_ref` |
| `approval` 审批 | `subject`、`summary`、`targets`、`expires_at` | `approved` 或 `rejected`。过期进入可解释的等待终止 |
| `subflow` 子流程 | 锁定定义的 `id + version` 与具名参数 | 子运行成功输出显式声明的端口，失败或阻塞沿父节点状态表达 |

控制图从一个无入边入口开始，可达节点均在同一无环图中。普通节点至多一条入边，显式汇合允许多条。每条边从 `PENDING` 进入 `ACTIVE` 或 `INACTIVE`。普通完成激活无条件边，分支与审批只激活匹配结果的边，跳过节点使所有出边失活。汇合等待所有入边获得结论，有任一活跃时运行，没有活跃边时跳过。失败、审批到期和不确定副作用保留阻塞原因，由恢复流程处理。并行按同时可执行的多个节点推进。

输入必须匹配注册端口。引用只读已确定先于自身完成且在所有控制路径上可用的节点输出。需要合并多个分支的结果时使用 `join.results`。必填流程输出在正常终止路径上都必须可计算。限额为单图 64 个节点、128 条边，子流程总深度 3 层含根。子流程固定版本、同一权威且无递归。首版运行的并行默认值为每个运行 4 个可派发动作，每个设备单个有外部效果的本机动作。运行时并发额度由配置控制，不更改 DSL 语义。

模型或模板产生的候选图依次经过 JSON Schema、图可达性与无环、端口校验、能力白名单与端侧位置、权限和审批必经性、子流程版本与递归校验。通过校验形成图摘要。动态运行期参数和真实授权在节点即将执行时重新校验。编译器可以在更早阶段拒绝样例验证器未覆盖的动态失效条件。审批通过边必须覆盖每一条可抵达效果节点的路径，满足节点内容和执行时的授权约束才允许派发。


## 5. 运行状态、双端调度与恢复

运行状态为 `READY`、`RUNNING`、`WAITING`、`PAUSED`、`REPAIR_PENDING`、`BLOCKED`、`SUCCEEDED`、`FAILED`、`CANCELLED`。运行成功表示指定路径执行完成。目标是否达成由 GoalContract 的成功条件和证据策略另行确认。预期的拒绝、无可行方案和超时都记录可理解的业务结果。

| 节点状态 | 入站条件 | 后续与负责方 |
| --- | --- | --- |
| `PENDING` | 当前运行图创建 | 边解析后进入 READY 或 SKIPPED |
| `READY` | 依赖满足、到达运行时条件 | 控制节点由权威进程处理。能力节点依目标方登记任务 |
| `WAITING` | 已登记审批、计时器、事件或子运行 | 持久信号或截止事件使节点解挂 |
| `DISPATCHED` / `ACKNOWLEDGED` | 已创建有效租约，执行方接收后 ACK | ACK 只证明接收 |
| `SUCCEEDED` | 类型校验及证据提交已通过 | 持久化输出，激活适用出边 |
| `FAILED` | 收到明确错误且未安排下一次尝试 | 执行进入阻塞或失败，保留错误详情 |
| `UNKNOWN` | 外部动作可能已执行，缺乏可信回执 | 进入核验。明确成功后补录证据，确认无效果后按授权继续 |
| `SKIPPED` / `CANCELLED` | 路径失活或操作被取消 | 屏蔽出边。已发生的外部效果进入核验或补偿 |

共享云端执行收到命令后，在单一事务内校验主体、幂等键和版本，追加事件并更新运行快照，再登记必要任务。Worker 只在领取任务的短事务内使用 `FOR UPDATE SKIP LOCKED`，提交后调用能力适配器。领取时写入 `lease_until` 和尝试号。Worker 回写时核对租约身份和节点时代。到期未完成的任务由扫描器重排或进入核验，具体决定由能力的效果分类得出。等待信号使用唯一匹配记录和持久定时任务，重复送达只消费一次。多个同时到达的信号以权威数据库首次成功提交的序号决定。

Android 先持久保存设备派发和本机意图日志，再读取私有信息或执行。共享节点由云端授予派发，本机再次核对账号、设备、系统权限、用户授权范围、节点状态及租约。须用户交互的能力展示待处理卡片，转到前台后执行。WorkManager 提供同步和可延后任务，本机闹钟、通知及系统动作依平台权限和生命周期。云端处理共享超时与超期回收。本机私有流程可离线推进，依赖共享写入的节点以已接收派发和可核验授权为边界。连接恢复时顺序发送已持久化的回执和命令。

### 5.1 副作用与幂等

- `Idempotency-Key` 标识用户命令。同一调用方与命令键的相同规范化载荷返回原业务结果。复用键提交不同载荷返回 409。
- `dispatch_id` 标识一次派发，`attempt` 标识尝试序次。`execution_key` 在同一逻辑外部效果的重传、同意后重试或换租约期间保持一致。其摘要输入包括运行、节点标识、节点时代、执行主体和已授权效果摘要。换图后仍有效的动作继续保留原键。发生新的材料性变化时，经授权生成新的效果身份。
- 能力效果分为 `read`、`idempotent`、`reconcile`。读操作或提供方认可幂等键的写入可依策略重试。无法证明幂等的写入在丢失响应后进入 UNKNOWN，通过资源引用、执行回执或用户核验确认。只在证明没有效果且授权有效时才允许再次执行。
- 重试上限含首次尝试，注册的策略上限优先。HTTP 408、425、429、5xx 和传输中断属于不确定结果。已确认拒绝与参数错误需要用户或编排器处理。请求允许的重试时由同一个效果键约束。
- 时间到期、用户暂停或退出时停止派发新动作。已经送出的动作根据实际回执处理。补偿动作独立登记权限和回执，原记录保留。部署不以跨系统的全局恰好一次承诺为验收口径。

### 5.2 共享等待、审批和多人可行性

候选至少包含 `candidate_ref`、开始、结束、参与者范围与可行性说明。首次评估后冻结参与名单。每个参与者设备自行评估私人约束，只提交登记的结论。`required_devices` 为同一注册能力的扇出，生成每个必需参与者的派发，默认一人绑定一台执行设备。账号其它设备可查看状态。`all_true` 在收到所有必需设备回答后才产生共享布尔值。缺席表示仍然等待，拒绝表示此次候选未通过，成员退出触发事件与新修订。成员拒绝或超时不能被模型用多数票覆盖。

审批冻结参与范围、具体目标、能力版本、操作参数摘要、有效期和策略版本。`owner` 由所有者决定。`required_members` 由冻结的成员集合分别决定。拒绝通过显式路径处理。过期需新审批请求。通过后的审批只用于原始效果范围，每次执行仍要求授权有效。

## 6. 授权、设备身份与证据

| 风险 | 示例 | 生效条件 |
| --- | --- | --- |
| L0 | 读取、评估、建议或规划 | 隐私范围、用户声明和持有能力 |
| L1 | 本机提醒、目标内可撤销的状态调整 | 局部授权、允许调度、退出或撤销通道 |
| L2 | 写日历、共享最终活动安排 | 目标节点匹配审批路径，动作级授权及适用系统权限 |
| L3 | 扣款、订票、不可逆对外承诺 | 首版能力注册禁止派发 |

鉴权从主体及设备绑定、运行成员、能力声明、作用域版本、到期和撤销、审批摘要依次判定。目标公开和私有字段按用途拆分。权限可撤销，端上先本地失效，云端收到后停止后续派发。对已交给提供方的指令需向其核验。账号令牌保存在相应凭据设施，云端不采集个人原始日历或完整地理历史。生产设备身份方案包含注册、绑定、撤销三个状态，v0.3 的临时身份保留给开发测试。授权引用不充当 bearer 凭据。

证据记录区分 `PROVIDER_CONFIRMED`、`DEVICE_OBSERVED`、`USER_REPORTED`。`DEVICE_OBSERVED` 反映本机适配器观察到的结果。用户回执使用 `USER_REPORTED`，协作界面显示来源。审批、撤销、拒绝、失败和图变化形成追加日志。原始数据在本机保留，云侧审计只含共享摘要、引用和版本。用户可以检查访问和执行记录。

## 7. 运行中的子图修复

输入为可信事件、当前图和运行快照。事件登记类型、来源、关联、时间和 `impact_keys`，例如路线变化、场地不可用和参与者条件调整。注册能力声明读取哪些资源及撤回影响。编译时生成反向影响索引及后继索引。

1. 事务接受事件并去重，按影响键定位候选节点，计算受影响节点及后继闭包。
2. 冻结边界输入、仍有效的已完成输出和已知外部效果。涉及正在派发或结果不明的受影响外部动作，先核验结果和是否允许补偿。未受影响的并行分支可继续推进。
3. 对闭包生成候选子图，先应用确定性的约束和保留规则，再按重规划算法选择候选。校验贴合原图的边界类型、硬约束、权限、依赖和共同确认。预览包含受影响节点、保留节点、需再确认的动作与证据。
4. 按预览的 `base_graph_revision` 和确认时的 `expected_revision` 原子提交。新增图修订及事件，只为效果、参数、目标或语义发生变化的节点更新 `node_epoch`。重新计算节点依赖及计时任务。
5. 保留能力版本、输入摘要和授权仍一致的有效输出。旧图但同节点时代、派发、租约和授权均匹配的未受影响回执仍可接收。受影响节点的旧回执作为审计证据登记，不能推进新节点。若晚到证据表明实际曾产生外部效果，进入核验并在需要时生成新的修复预览。

事件未影响活动时只留记录。没有满足全部硬约束的候选时保留当前可行部分，将受影响部分置为等待。比较指标包括保留的有效节点占比、无效执行数、可行解质量和从事件到可执行新版本的时间。


## 8. 存储、事务与迁移

新表使用 PostgreSQL 独立 `fabric` schema。UUID 为稳定标识，带时区时间为 `timestamptz`，状态和枚举用约束限制，结构化载荷采用 `jsonb`。外部回执、算法证据和私有数据遵循可见性分类。v0.3 的 SQLite 与 PostgreSQL 业务表沿用原主线，首次接入保留既有列及行为。

| PostgreSQL 表 | 主键与关系 | 关键字段和约束 |
| --- | --- | --- |
| `definitions` | `(definition_id, definition_version)` | DSL 版本、注册表版本、内容摘要、编译图、发布人和发布时间。相同版本不可覆写 |
| `runs` | `run_id`，`definition_id + definition_version`，可选父运行和父节点 | `goal_id`，`owner_id`，状态、`run_revision`、当前图修订、`last_event_seq`、截止时间。首条接入保持一个共享目标一个 Fabric 主运行 |
| `graph_revisions` | `(run_id, graph_revision)` | 来源事件、基图版本、定义、编译图、输入引用和影响集合 |
| `nodes` | `(run_id, node_id, node_epoch)` | 生命状态、当前性、版本摘要、尝试计数、输入输出引用、运行位置。部分唯一索引保证同一 node 只有一个当前时代 |
| `dispatches` | `dispatch_id`，外键引用节点时代 | `participant_id`、`device_id`、图修订、尝试、效果键、租约拥有者和到期。`(run_id,node_id,node_epoch,participant_id,attempt)` 唯一 |
| `approval_requests` | `approval_id`，关联运行和审批节点时代 | 冻结主体及其集合、目标效果摘要、范围版本、期限和决定 |
| `approval_votes` | `(approval_id, subject_id)` | 决定、请求摘要、发生时间和来源设备。并发票据更新与审批状态写入同一事务 |
| `devices` | `device_id` | `subject_id`、平台、绑定状态、能力版本及撤销时间 |
| `grants` | `grant_id` | 主体、设备或共享范围、能力版本、作用域、`scope_revision`、有效期和撤销 |
| `subscriptions` | `(run_id, node_id, node_epoch)` | 事件类型、关联键、到期、绑定的信号 ID。有效订阅按事件类型和相关键索引 |
| `events` | `(run_id, event_seq)`，信号源键唯一 | `event_id`、事件种类、作者、图修订和最小载荷，带发生和接收时间 |
| `evidence` | `evidence_id`，关联派发或用户报告 | 可信等级、来源、效果键、提供方引用、脱敏结果与时间。同一可信来源重复回执去重 |
| `jobs` | `job_id` | 任务类型、目标、去重键、`available_at`、租约、尝试和状态。待领取按 `(available_at, job_id)` 建索引，连接恢复后补扫到期租约 |
| `command_keys` | `(actor_id, command_key)` | 命令路径与载荷摘要、状态码、结果引用及保存期限 |
| `repair_previews` | `preview_id` | `run_id`、事件及基础图版本、闭包和边界摘要、候选图、确认要求、到期和提交状态 |

依赖边状态由图修订和当前节点投影决定，持久事件保留恢复所需的边变化。事务按运行锁 → 节点状态 → 任务登记的顺序更新共同资源。任务领取只锁任务行，释放后再调用云端或设备。读投影使用已提交状态。发布定义、图修订和审计证据采用追加模式。跨到既有业务表的标识通过适配器规范化，首迁移沿用已有 UUID 字符串主键。升级范围之外不改变现有表主键类型。

| Room 表或实体 | 键 | 本机权威字段 |
| --- | --- | --- |
| 既有 `private_drafts`、`private_schedule` | 草稿 ID、时段 ID | 私有目标原文和忙碌时段 |
| 既有 `shared_snapshots`、`sync_outbox` | 服务 + 账户 + 目标，命令 ID | 目标缓存及 v0.3 待同步命令 |
| `fabric_local_runs`、`fabric_local_nodes` | 运行 ID、运行 + 节点 + 时代 | 本机私有工作流状态、激活边、输出本机引用 |
| `fabric_inbox`、`fabric_device_journal` | 消息 ID、设备效果键 | 到达派发、持久租约、效果预留及实际状态 |
| `fabric_outbox`、`fabric_cursor` | 消息或命令 ID、服务 + 账号 + 流 | 待送 ACK／结果、服务端效力确认、增量事件位置 |
| `fabric_local_evidence`、`fabric_local_grants` | UUID | 本机核验材料与授权；共享只生成允许的投影 |

配套 [PostgreSQL 设计 DDL](../contracts/fabric/persistence-design.sql) 在独立 PostgreSQL 17 测试库的事务内创建了 15 张表，回滚后设计表数量为零。该文件作为后续迁移编写依据。数据库增量迁移同时记录结构版本和应用可用能力版本。Android 增量添加 Fabric 表，Room 原表保留。云端先建新表和索引，再启用只读影子投影，后逐个目标切换写入权威。兼容期保持旧路由及旧客户端回归。回滚优先关闭新入口并保留已写图修订和日志，已发生的外部效果依第 5 节核验。

## 9. REST 接口与设备消息

下列路径为 D-001 设计合同。已经运行的共享目标接口继续以仓库现有 `contracts/openapi.json` 为准。新接口依据独立 [Fabric OpenAPI 设计合同](../contracts/fabric/api-draft.openapi.json) 实现。命令都带 Bearer 身份和 `Idempotency-Key`。针对已有运行的用户命令在 JSON 中带 `expected_revision`，设备确认、结果及证据命令通过派发身份、节点时代、设备、授权和幂等键条件校验。消息使用 UTF-8 JSON。

| 方法与路径 | 请求和版本条件 | 返回 |
| --- | --- | --- |
| `GET /v1/workflow-capabilities` | 按当前主体和设备能力筛选 | 允许的能力、版本、执行侧、端口、授权及效果策略 |
| `GET /v1/workflow-definitions` | 已认证用户查看当前登记的共享工作流 | 定义、版本与调用者的可用状态。受限或不可用时给出接入说明 |
| `POST /v1/workflow-definitions` | 开发环境提交共享 DSL，服务器验证实际执行器和编译结果。正式环境使用版本登记表 | 201 定义版本和摘要。正式环境返回 403，无效定义返回 422 |
| `POST /v1/workflow-runs` | `goal_id`、定义引用、共享输入。目标所有者授权 | 201 `RunSnapshot`。首个事件序号为 1 |
| `GET /v1/workflow-runs/{run_id}` | 成员范围读取 | 快照、当前图版本、节点状态、最近事件序号 |
| `GET /v1/workflow-runs/{run_id}/events` | `after` 和 `limit`，默认 50，最大 100 | 事件序列、续读游标和最新序号 |
| `POST /v1/workflow-runs/{run_id}/commands` | `expected_revision` 和 `pause`、`resume`、`cancel` 或 `retry`。重试附 `node_id` | 200 新快照。UNKNOWN 的重试请求须在核验后允许 |
| `POST /v1/workflow-runs/{run_id}/approvals/{approval_id}/votes` | `expected_revision`、`decision`、效果摘要和允许时的简述 | 200 审批投影及运行版本 |
| `POST /v1/workflow-runs/{run_id}/signals` | `expected_revision`、信号 ID、类型、关联、影响键和允许共享的证据引用 | 202 持久接收及确认序号 |
| `POST /v1/workflow-runs/{run_id}/repair-previews` | `expected_revision`、`signal_id`、`base_graph_revision` | 202 预览标识，异步求解 |
| `GET /v1/workflow-runs/{run_id}/repair-previews/{preview_id}` | 成员读取受其角色允许的差异 | 200 状态、受影响集合、保留集合和审批要求 |
| `POST /v1/workflow-runs/{run_id}/repairs` | `preview_id`、`expected_revision`、`base_graph_revision` | 200 新的图修订与快照 |
| `POST /v1/devices` | 主体授权绑定 `device_id` 和能力版本 | 201 设备已绑定 |
| `GET /v1/devices/{device_id}/dispatches` | 同设备绑定、`after`、`limit` | 仅此设备的派发增量和游标 |
| `POST /v1/devices/{device_id}/dispatches/{dispatch_id}/ack` | 消息 Schema 中的 `ack` | 200 已接收和当前节点状态 |
| `POST /v1/devices/{device_id}/dispatches/{dispatch_id}/evidence` | 最小回执、派发和效果标识 | 201 `evidence_id`。重复回执返回同一结果 |
| `POST /v1/devices/{device_id}/dispatches/{dispatch_id}/result` | `result`，成功时提供已登记证据 | 200 结果已接收，重复提交不再推进节点 |
| `POST /v1/permissions/revoke` | 当前主体可撤销的授权引用和范围版本，由端云授权实现接续 | 200 撤销状态，向受影响运行发事件 |

`RunSnapshot` 至少包括 `run_id`、`goal_id`、`state`、`run_revision`、`graph_revision`、`last_event_seq` 和按角色投影的节点摘要。`WorkflowEvent` 包括 `event_id`、`event_seq`、`kind`、`graph_revision`、`occurred_at` 与允许共享的 `payload`。同步游标按运行日志推进，单个设备派发游标按其个人信箱推进，回放缺失时以当前有权读取的快照补齐。前台事件订阅后续可用 WebSocket 或 SSE，初版以拉取和刷新验证。

| HTTP | 业务语义 |
| --- | --- |
| 401 / 403 | 身份无效、作用域或动作权限不足 |
| 404 | 对目标、运行或派发无读取权限时使用统一不可见语义 |
| 409 | `STALE_REVISION`、`STALE_NODE`、`IDEMPOTENCY_MISMATCH`、`STATE_CONFLICT` 或 `RECOVERY_REQUIRED` |
| 410 | 可访问的增量游标已回收，取最新授权投影再同步 |
| 422 | 数据类型、依赖、可见性或权限图在编译期无效 |
| 429 / 5xx | 受限或服务暂不可达，保留原命令身份以重试 |

Fabric 错误体为 `{"code":"STALE_REVISION","detail":"目标已更新","current_revision":6}`，当前版本仅发给有权读取快照的主体。

### 9.1 事件标准

核心事件为 RUN_CREATED、NODE_READY、NODE_DISPATCHED、NODE_ACKED、NODE_RESULT_RECORDED、SIGNAL_ACCEPTED、APPROVAL_DECIDED、GRAPH_REPAIRED、GRANT_REVOKED 和 RUN_TERMINATED。事件按运行编号排序。NODE_RESULT_RECORDED 包含节点身份、效果键、执行结论和证据引用。GRAPH_REPAIRED 描述基础图修订、触发信号、影响节点和保留节点。GRANT_REVOKED 只保留必要的授权引用和作用域版本。每次接受命令先鉴权，再检查已存在的幂等记录，最后对新的写入检查预期版本。

### 9.2 节点消息协议

派发、接收确认和结果共用 `protocol_version`、`message_id`、`run_id`、`dispatch_id`、`device_id`、`graph_revision`、`node_id`、`node_epoch`、`attempt` 和 `execution_key`。派发还包含能力、主体与参与者、有效时窗、作用域版本、具名参数和授权、审批引用。设备 SDK 验证派发地址与主体后写 Room，再回 ACK。结果枚举为 `succeeded`、`failed`、`unknown`。成功消息授权共享字段才可出端，并引用已登记的证据。失败枚举为 `TRANSIENT`、`DENIED`、`INVALID_INPUT`、`TIMEOUT`、`INTERNAL`。不确定副作用单独使用 `UNKNOWN_EFFECT`。节点 JSON 约定及四条完整消息见 [样例](../contracts/fabric/examples/node-messages.json)。

ACK、结果或证据报文可由网络重复投递。服务端先按消息 ID 和派发身份去重，再核对节点时代和可接受的状态。ACK 后没有结果的节点在租约到期进入检查。事件和设备消息相互关联，通过 `dispatch_id`、`execution_key`、`run_id` 能追溯提交过程。客户端的网络超时不会被解释为执行成功。


## 10. 场景库与接入顺序

六份定义见 [场景样例目录](../contracts/fabric/examples/)。工作流定义可校验，可执行能力按阶段实现并接入。场景差异通过能力、约束、授权和 UI 表达。

| 场景 | 组合模式 | 本地与云端分工 | 完成证据 |
| --- | --- | --- | --- |
| 日程 | 端侧评估 → 条件 → 人工审批 → 日历写入 → 汇合 | 忙碌时段、权限和实际写入均在本机 | 获准写入的本机记录和可核验事件引用。拒绝时保留待安排状态 |
| 消费 | 准备 → 候选与路线并行查询 → 汇合 → 预算排名 | 云端归一化和比较，预算与偏好由用户显式输入 | 候选集、来源时间、星级或排序依据，支付由用户另行操作 |
| 出行 | 估算 → 分支 → 等待时间或变化事件 → 通知或重估 | 云端获取允许的路线参数和触发时间，手机发送获准提醒 | 路线预测版本与通知回执 |
| 多人协作 | 候选 → 设备侧扇出评估 → 全员审批 → 共享确认 → 等待回执 | 原始忙碌条件留在手机，共享流程在云端协调 | 共同确认及用户报告回执 |
| 旅行 | 固定版本路线子流程 → 组装行程 | 端侧管理可共享目的地，云端组合路线、时间和预算 | 可分享行程草案与数据来源快照 |

能力算法可以采用确定性调度、图优化或注册的智能体。模型生成前过滤字段，模型输出验证后进入确定性运行时。硬约束、时段半开区间边界、金额舍入以及各场景完成条件以能力端口和领域约束为准。日历、天气及路线能力应返回可追溯的数据时间和来源。替代提供方需维持相同输出语义并说明数据缺口。

## 11. 测试、试验设计与独立验收

| 层次 | 必测行为 | 验收产物 |
| --- | --- | --- |
| DSL 和注册表 | 结构、可达性、环、绑定类型、共享可见性、L2 审批、固定子流程及消息字段 | 可复跑的正反例和校验结果 |
| 状态与数据库 | 命令并发版本、重复键、租约交接、事件顺序、订阅超时、受影响节点时代 | 事务级测试、事件和预期结果 |
| 双端集成 | 进程重启、断线后重新上线、重复 ACK 或回执、端侧撤权、晚到工作、旧客户端读写 | Android 真机和模拟器记录、API、Docker 和 Web 回归 |
| 外部效果 | 提供方处理后响应丢失、核验返回成功／无结果、过期租约或取消 | 无重复的已核验效果，未知状态可见，授权审计 |
| 压力 | 多运行就绪队列、重连事件突发、多个独立成员同一时刻确认、数据库重建 | 记录 p50/p95、吞吐、队列积压、查询计划和硬件。以同环境基线比较 |
| 独立使用验收 | 五个场景的任务完成度，确认文本理解，三人协同，真机后台约束 | 匿名复测、复现脚本、原始结果摘要 |

故障注入以可控适配器和测试部署运行，注入点设在派发前、提供方提交后回执前、事务提交后网络响应前、Android 进程被杀、数据库容器重建和事件迟到。关注重复外部效果、过期图被错误推进、缓存回退、未授权写入及硬约束违规。日志中记录可复现标识、版本和时刻，原始敏感字段留在授权测试环境。

对照实验按 PID 的 RQ 展开。规划比较直接模型、确定性规则和混合求解。协商比较集中决策、普通投票和私有判断加共同确认。重规划比较全量与子图修复。使用相同输入集、硬约束和设备条件，记录失败及无可行解，计算命中率、约束违规数、保留率、响应时间和模型开销。样本量、设备条件和结果以真实记录为准。

本版随附的静态校验器验证六个工作流定义、四条设备消息，以及环、审批缺失、绕过批准边、私有值进入共享定义、类型错误、未发布子流程、递归引用和未登记消息字段八类反例。此项验证作用于设计合同。运行时功能、性能与研究比较以实际测试包记录为准。

## 12. 工程拆分和迁移验收

| 顺序 | 实现单元 | 进入下一步的验收条件 |
| --- | --- | --- |
| 01 | D-001、PID V2.1、SDD V1.0、DSL 与静态样例 | 设计可追溯到 RQ，静态验收可复现 |
| 02 | 云端编译器、不可变定义、PostgreSQL 迁移、运行状态及 Worker。先使用可控能力 | 编译同图结果一致。事务事件、断电恢复、两种等待和审批终止均可验证 |
| 03 | Android 增量 Room 迁移、设备消息、授权与本机日志。串联 Web 审批 | 同一活动运行从手机私有评估到三人确认，重连去重并能读取回执 |
| 04 | 活动修复预览及共享目标兼容适配 | 在现有样本回放旧状态机与新影子投影比对。抽样新建目标单写切换。测试迟到回执、受影响子图及容器重建 |
| 05 | 其他四类模板，实际日历、路线和通知适配器，逐项开放授权 | 五个主场景共用节点协议，核验数据可见性和外部执行边界 |
| 06 | 回归、真机矩阵、压力与故障注入、对照实验及独立测试 | 保存软件版本、部署说明、匿名记录、指标及复现实验命令 |

兼容迁移按目标归属判定写入口。旧目标初始继续由已有目标逻辑写入。影子运行从已允许读取的目标事件构造投影，禁止影子派发。新建目标切换时写明引擎归属，由 API 适配器将旧路由映射到其中一个权威。试点目标完成后回归旧客户端、读取旧回执、离线队列与 Docker 状态。架构人事分工为一位核心研发者负责代码、集成和修复，多名独立测试成员负责功能验收、故障复现和实验结果，不将未验收功能纳入决赛交付记录。

## 13. 引用与设计工件

- [架构决策 D-001](decisions/D-001-flow-fabric.md) 与 [项目启动文档 PID V2.1](PID-v2.1.md)。
- [工作流 DSL](../contracts/fabric/README.md)、[能力注册表](../contracts/fabric/capabilities.v1.json)、[设备消息 Schema](../contracts/fabric/node-message.schema.json) 与 [静态校验器](../tests/fabric/verify_contracts.py)。
- [JSON Schema Draft 2020-12](https://json-schema.org/draft/2020-12/json-schema-core) 与 [OpenAPI 3.1 规范](https://spec.openapis.org/oas/v3.1.2.html)。
- [Android WorkManager 调度约束](https://developer.android.com/develop/background-work/background-tasks/persistent/getting-started/define-work) 与 [PostgreSQL 17 队列表行锁语义](https://www.postgresql.org/docs/17/sql-select.html#SQL-FOR-UPDATE-SHARE)。
