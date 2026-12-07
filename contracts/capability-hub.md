# 能力枢纽只读 MCP 接口

服务端使用 MCP `2025-11-25` Streamable HTTP。操作者登录后选择已配置的来源和只读工具，并显式提交参数。读取结果供操作者查看。Android 私有数据留在设备上，用户亲自提交的工具参数才会发往所选来源。[MCP 生命周期](https://modelcontextprotocol.io/specification/2025-11-25/basic/lifecycle) · [MCP HTTP 传输](https://modelcontextprotocol.io/specification/2025-11-25/basic/transports) · [MCP 工具协议](https://modelcontextprotocol.io/specification/2025-11-25/server/tools)

## 部署配置

`ORCHESTRA_MCP_SOURCES_FILE` 指向服务端配置文件，内容为来源对象数组。下面的域名和工具用于说明字段。

```json
[
  {
    "id": "public-weather",
    "label": "公开天气观测",
    "endpoint": "https://weather.example.com/mcp",
    "tools": ["get_current_weather"],
    "auth_file": "/run/secrets/mcp_weather"
  }
]
```

- `endpoint` 是固定 HTTPS 地址，回环端点也可使用 HTTP。请求在路径中指定来源标识，实际连接地址来自服务端配置。
- `tools` 由部署者确认实际只读后加入。工具还须出现在该来源的 `tools/list` 结果中。来源显式标注 `readOnlyHint=false` 的工具无法调用。
- `auth_file` 是来源所需的 Bearer 令牌文件。相对路径以配置文件所在目录为基准。公开来源可省略该字段。
- `actor_ids` 可填授权账号 ID 数组。包含账号专属或参与者数据的来源按账号配置。省略表示对当前部署内所有已登录账号开放。应把凭据授予该来源的只读数据范围。

服务端为每次目录读取或工具调用建立独立的 MCP 会话。它按顺序发送 `initialize`、`notifications/initialized`，处理 `tools/list` 分页，并在显式调用时发送 `tools/call`。服务端接收 JSON 或 SSE 中匹配请求 ID 的响应，使用协商的协议头和由提供方签发的会话头。完成后关闭会话。协议不对接语言模型及 Fabric，也不订阅后台 SSE 事件。

## HTTP 接口

所有接口都使用应用账号 Bearer 凭据。来源目录仅展示当前账号有权访问的来源，填写工具参数时按该来源实际返回的 `input_schema` 校验。

| 方法与路径 | 响应 |
| --- | --- |
| `GET /v1/capability-hub/sources` | `status` 和含 `id`、`label` 的 `sources` |
| `GET /v1/capability-hub/sources/{source_id}/tools` | `status`、`source` 和含 `name`、`title`、`description`、`input_schema` 的 `tools` |
| `POST /v1/capability-hub/sources/{source_id}/calls` | 请求体含 `tool` 和 `arguments`。有实际工具响应时返回 `status`、`source`、`result` 和 `receipt` |

- `available` 表示来源或工具结果可用。工具结果保留结构化内容和内容块。`receipt` 记录匹配的 JSON-RPC 请求 ID、工具名、上游服务自报名称、协议版本和本服务观察到响应的时间。
- `tool_error` 对应工具结果中的 `isError`，仍返回实际工具结果和响应记录。
- `unconfigured` 表示缺少来源配置，或该来源的授权文件不可用。`unavailable` 表示配置、连接或协议响应不可用。
- 当前账号无法访问该来源时返回 HTTP 404。工具未获准或参数不符合该工具定义时返回 HTTP 422。

本仓库用本机 HTTP 协议替身验证 JSON 与 SSE、会话头、分页、用户授权、参数和工具失败语义。部署的外部来源可用性以实际提供方凭据和查询结果为准。
