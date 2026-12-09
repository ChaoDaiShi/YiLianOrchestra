# V1.5.1 履约数据边界

Android 本机以 `assistant_entries.id` 作为 `obligation_id`，任务的 `startAt` 表示经核对的准确截止时间，课程或排班的 `startAt/endAt` 表示占用时段。日期和区间证据可单独保留。

| Room 9 关系 | 含义 |
| --- | --- |
| `daily_intake.entryId` | 授权采集或主动提供的来源与核对结果，原始字段引用来源摘要。 |
| `obligation_revisions` | 按同一任务累计的核对版本，含前后字段、来源和确认方式。 |
| `obligation_workspaces` | 已保存的步骤、依赖、时间和资源输入。应用计划时同时保存用于课程冲突检查的区间。 |
| `obligation_proofs` | 本机文件摘要、用户报告或内部排程动作。文件副本保存在应用私有空间。 |

Room 8 → 9 只增加关联表，不重写旧任务或重新授权来源。三类关联表均引用原任务主键。系统通知已接收、本人报告提交、本人报告完成和可信机构回执各有独立含义。当前版本没有高校教务平台的外部回执接入。

共享协议仍为 1。路线使用已有 `POST /v1/daily/routes`，按实际返回的方式、时长、查询时间和可用性参与推演。公交使用用户填写的地区编码，模型推演和文件处理均由 Android 本机负责。 [路线 OpenAPI](daily-routes.openapi.json)
