# 影乐星影院和实时场次

万象序服务从影乐星开放平台读取影院和排期。部署侧通过 `YINGLEXING_APP_ID` 和 `YINGLEXING_APP_SECRET` 配置商务分配的合作账号。应用只接收整理后的查询结果。 [接入与签名规范](https://yinglexing.com/web/open/index.html)

## 公开查询

| 方法与路径 | 参数 | 数据来源 |
| --- | --- | --- |
| `GET /v1/cinema-live/cinemas` | `city` 必填。支持城市名称、带或不带“市”的名称，以及影乐星城市 ID | [影院目录](https://yinglexing.com/web/open/getCinemaList.html) |
| `GET /v1/cinema-live/showtimes` | `cinema_id` 必填，取影院查询返回的专资编码。`film` 可选，使用片名包含匹配 | [按影院查询排期](https://yinglexing.com/web/open/getPlanList.html) |

两个接口使用相同的响应结构。`provider` 固定为 `yinglexing`，`provider_name` 为“影乐星”，`source_url` 指向相应开放平台文档。`items` 为对应的结果数组，`message` 为可空状态说明。

| `status` | 含义 |
| --- | --- |
| `fresh` | 取得时效内的官方响应并筛选出匹配结果 |
| `no_matches` | 取得时效内的官方响应，当前条件下没有匹配结果 |
| `unconfigured` | 合作账号凭据缺失，`items` 为空 |
| `unavailable` | 上游请求失败、响应无法解析或超过时效，`items` 为空 |

`updated_at` 是影乐星响应的公共时间戳，`fetched_at` 是万象序收到该响应的时间。`valid_until` 为万象序界面使用本次结果的期限，影院目录最多 24 小时，排期最多 5 分钟，并在第一条返回场次开场时失效。上游没有提供独立的单场次更新时刻、锁价时长或库存保证。未取得可解析的上游时间时，时间字段为 `null`。

## 影院与场次字段

影院结果包括 `cinema_id`（专资编码）、`provider_cinema_id`（影乐星影院 ID）、`name`、`city` 和可空 `address`。两个影院标识均以字符串返回。

场次结果包括 `showtime_id`、`cinema_id`、`provider_cinema_id`、`film_id`、`film`、`starts_at`、`hall_name`、可空 `format` 和下列价格字段。影乐星国内场次的无偏移 `show_time` 按北京时间 `UTC+08:00` 解析，已开场的排期不会返回。

| 字段 | 含义 |
| --- | --- |
| `price_minor` | 影乐星 `original_price` 网售原价的参考金额，整数分。上游缺失时为 `null` |
| `settlement_price_minor` | 影乐星 `price` 合作渠道含税结算金额，整数分。上游缺失时为 `null` |
| `currency`、`price_unit` | 固定为 `CNY`、`fen` |
| `book_url` | 本数据源的场次查询未提供购票入口，返回 `null` |

预算比较使用可用的网售原价，并注明最终成交价以实际购票渠道为准。合作结算价的单位换算依据影乐星票务文档的人民币元口径。该服务只提供影院与放映排期读取。 [排期返回字段](https://yinglexing.com/web/open/getPlanList.html) [影乐星金额单位说明](https://yinglexing.com/website/open/lockSeat.html)
