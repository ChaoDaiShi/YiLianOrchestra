# 言涟表达草稿契约

`POST /v1/socialmirror/suggestions` 接收 `draft`、`goal` 和 `consent`。客户端在用户确认本次草稿与改善目标可交给模型后设置 `consent: true`。缺少同意返回 403，空草稿或空目标返回 422。

响应包含 `original`、`status`、`suggestions` 与 `message`。模型给出可用结果时，`status` 为 `available`，包含 `clear_firm` 和 `collaborative` 两项建议。模型未配置或无法返回完整建议时，`status` 为 `unavailable`，客户端可以继续编辑或复制原稿。

草稿按当次操作处理。服务不保存文本或对外发送内容，客户端的启用状态和改善目标存于本机。接续协作账号不传输言涟草稿或本机目标。

正式环境需要正式账号的 Bearer，调用计入用户共享模型额度。服务在返回建议前比对可识别的显式数字、单位和相对日期，并检查部分新增的道歉、承诺以及原有否定边界。此检查覆盖可确定的字面差异，最终语义由用户核对。原稿中存在不明确条件时，接口可在 `message` 中附上补充提示。
