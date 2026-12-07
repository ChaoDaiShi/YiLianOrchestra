# 个人模型密文同步

Android 和 Web 使用相同的 `/v1/personal-model/sync`。接口要求正式账号 Bearer，每个账号独立保存一份快照及其版本。个人模型明文与同步口令在端上处理。服务端保存密文封装、所属账号、版本和更新时间。

| 方法 | 请求 | 成功返回 |
| --- | --- | --- |
| `GET` | 无请求体 | 当前快照。首次返回 `{"revision":0,"envelope":null,"updated_at":null}` |
| `PUT` | `{"expected_revision":0,"envelope":{...}}` | 新快照和递增后的版本 |
| `DELETE` | `{"expected_revision":1}` | 递增后的版本、`envelope:null` 及更新时间 |

`updated_at` 为 UTC 时间。提交的 `expected_revision` 要与当前版本一致。冲突返回 HTTP 409，原快照保留。客户端重新获取快照并确认采用哪份内容后，再用读到的版本提交。删除保留递增后的版本，以阻止旧客户端把已删除的密文重新提交。未认证返回 401，开发环境的试用身份返回 403。错误的封装字段或长度返回 422。

## 密文封装

| JSON 字段 | 格式 |
| --- | --- |
| `alg` | 固定为 `A256GCM-PBKDF2-SHA256` |
| `salt` | 16 字节随机盐，以标准 Base64 编码 |
| `nonce` | 12 字节 AES-GCM nonce，以标准 Base64 编码 |
| `ciphertext` | 密文后接 16 字节认证标签，再整体进行标准 Base64 编码。编码前上限为 1 MiB，含标签 |

客户端以 UTF-8 同步口令和 16 字节盐运行 PBKDF2-HMAC-SHA256，固定 600000 次迭代，派生 32 字节 AES 密钥。AES-256-GCM 的附加认证数据为 `YiLian ORCHESTRA personal model v1` 的 UTF-8 字节，认证标签为 128 位。每次加密生成新盐与 nonce。

接收端使用同一口令和封装参数解密，再交给本机的个人模型导入流程。认证失败时继续保留本机数据，并提示用户核对同步口令。密文封装无需附带口令、派生密钥或迭代次数字段。
