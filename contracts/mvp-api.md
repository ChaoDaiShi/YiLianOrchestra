# v0.1 共享活动目标 API 实现基线

JSON 字段使用 snake_case。UUID 使用字符串。时间用带偏移的 RFC 3339。请求和响应为 JSON。开发服务监听 127.0.0.1:8174，Android 模拟器使用 http://10.0.2.2:8174；Web 使用同源 /v1 并由 Vite 转发。按部署环境配置监听和反向代理。

## 请求通则

GET /health 返回 {"status":"ok"}。首次调用 POST /v1/sessions 提交 {"display_name":"林一"}，返回 201 {"user_id":"uuid","display_name":"林一","token":"opaque"}。这是临时协作身份，令牌为随机值，保存其哈希。其余 /v1 请求需要 Authorization: Bearer <token>。每个 POST 含 Idempotency-Key；会话创建和目标创建没有既存目标版本。其他 POST JSON 均携带 expected_revision。成功重试返回原有副作用的结果，变更同一幂等键的请求载荷返回 409。过期版本返回 409。未认证为 401，非参与者读目标返回 404，角色越权为 403，非法状态为 409，验证失败为 422。只向有资格的参与者返回共享视图。FastAPI 参数错误 detail 可为列表，业务错误 detail 为简洁字符串。

## 共享目标流程

- GET /v1/goals 返回当前用户可访问的目标快照数组。GET /v1/goals/{id} 返回单个快照。
- POST /v1/goals，JSON {"title":"周末活动"}，返回 201 Goal。title 是用户主动同意共享的标题。
- POST /v1/goals/{id}/join，JSON {"expected_revision":0,"invite_code":"opaque"}，返回 200 Goal。邀请能力抵达参与者时，对尚无读权限者 expected_revision 用 0 作为引导值，加入在服务端以当前版本原子处理；邀请码只在所有者视图展示。目标活动开始投票后冻结参与者名单。
- POST /v1/goals/{id}/plan，JSON {"expected_revision":n,"slots":[{"start_at":"...","end_at":"..."}]}，返回 200 Goal。仅所有者。创建稳定候选 ID，至少两个有效且互异的时间段。CREATED 和 REPLANNING 可规划。重规划保留未失效的候选及其已收反馈，再加入新时间段；旧计划确认失效。方案版本 plan_revision 增加。
- POST /v1/goals/{id}/evaluate，JSON {"expected_revision":n,"candidate_id":"uuid","acceptable":true}，返回 200 Goal。参与者只能提交自己的布尔判断。候选需有效，状态 PROPOSED。返回的个人投票只有本人可读，其余为聚合计数。
- POST /v1/goals/{id}/approve，JSON {"expected_revision":n,"candidate_id":"uuid"}，返回 200 Goal。PROPOSED 且全员已标记该候选可行才可确认。一个参与者仅有一份当前版本的确认。全体确认同一候选后 APPROVED 并冻结 active_candidate_id。
- POST /v1/goals/{id}/events，JSON {"expected_revision":n,"candidate_id":"uuid","reason":"场地时间变化"}，返回 200 Goal。仅所有者，PROPOSED 或 APPROVED。无效候选从可选方案排除。若已确认的有效计划未受到影响则保持原安排；若确认的候选受到影响或还处于提案期则 REPLANNING。
- POST /v1/goals/{id}/receipt，JSON {"expected_revision":n,"candidate_id":"uuid","note":"本次活动已完成"}，返回 200 Goal。仅所有者，当前有效已确认候选方可登记。此命令落库共享回执和事件，进入 COMPLETED。证据类型为用户报告，时间由服务端记录。

## Goal 响应

| 字段 | 类型 |
| --- | --- |
| id | UUID |
| title | string |
| status | CREATED、PROPOSED、APPROVED、REPLANNING、COMPLETED |
| revision | integer，从 1 开始，每次成功状态变更增加 |
| plan_revision | integer，从 0 开始 |
| invite_code | string 或 null，只有所有者可以看到 |
| participants | [{id, display_name, role}]，role 为 owner 或 member |
| candidates | [{id, start_at, end_at, invalidated, accepted_count, rejected_count, my_evaluation, approval_count, my_approved}]，my_evaluation 为 true、false 或 null，my_approved 为 boolean |
| active_candidate_id | UUID 或 null |
| events | [{kind, created_at, description}] |
| receipt | {kind: USER_REPORTED, candidate_id, note, recorded_at, actor_id} 或 null |

客户端的私有目标原文、本地忙碌时间窗独立保存。共享请求只提交显式标题、候选时间、可行性布尔值和动作执行所需的数据。共享事件的原因只填愿意披露的内容。
