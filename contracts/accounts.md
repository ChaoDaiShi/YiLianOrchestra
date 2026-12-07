# 正式账号与会话

正式部署使用 `ORCHESTRA_MODE=production`。开发环境保留临时协作身份。旧身份持有者可在注册时主动升级，同一 `user_id` 下的目标、设备和任务继续归本人访问。

| 操作 | 接口与字段 |
| --- | --- |
| 查询模式 | `GET /v1/accounts/config` 返回 `mode`、`legacy_sessions_enabled` |
| 注册 | `POST /v1/accounts/register` 提交 `handle`、`password`、`display_name`、`device_name`。升级旧身份另提交 `adopt_trial: true` 和旧 Bearer |
| 登录 | `POST /v1/accounts/login` 提交 `handle`、`password`、`device_name` |
| 续期 | `POST /v1/accounts/refresh` 提交 `refresh_token`。续期轮换访问和续期令牌 |
| 恢复 | `POST /v1/accounts/recover` 提交 `handle`、`recovery_code`、新 `password` 和 `device_name`。恢复码一次有效，恢复时撤销旧会话并返回新码 |
| 会话管理 | `GET /v1/accounts/sessions` 查看本人会话。以当前有效 Bearer 调用 `DELETE /v1/accounts/sessions/{id}` 撤销本人指定会话 |
| 数据管理 | `GET /v1/accounts/export` 导出本人服务端数据。以 Bearer 调用 `DELETE /v1/accounts/me`，提交原密码与 `confirm: true` 删除本人账号和服务端私人记录 |

授权结果包含 `user_id`、`display_name`、`token`、`session_id`、`expires_at`、`refresh_token` 和 `refresh_expires_at`。访问令牌有效 15 分钟，续期令牌有效 30 天。注册和恢复的一次性恢复码只返回一次。Android 用系统 Keystore 加密凭据，Web 的正式会话留在本标签页会话存储。账号接续码为同账号建立独立、可单独撤销的会话。

正式环境的助手、言涟及影讯请求使用 Bearer。每个已认证用户的生产 API 窗口限额为每分钟 180 次。模型请求共享 `ORCHESTRA_MODEL_DAILY_LIMIT` 的 UTC 日配额，默认 30 次。超额返回 429 与 `Retry-After`。审计只记录身份、操作类型、结果与时间。导出不含凭据。删除服务端账号后，共享协作记录保留匿名参与者引用，当前设备的私人本机资料由设备自行管理。
