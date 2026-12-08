# 知涟公共知识接口

## 知识检索与详情

`GET /v1/lifeatlas/knowledge` 返回 [KnowledgeCatalog](knowledge.schema.json) 中的 `items` 数组。没有筛选条件时返回目录。`GET /v1/lifeatlas/knowledge/{knowledge_id}` 返回目录中的单个卡片，未知 ID 返回 `404`。两条接口均可匿名访问。

| 参数 | 含义 |
| --- | --- |
| `query` | 在标题、条目 ID、关键词和公开正文中搜索。标题命中优先于关键词和正文。 |
| `topic` | `cinema` 影院、`traffic` 交通、`digital` 数字生活、`public_service` 公共服务、`home_life` 居家生活与安全、`learning_work` 学习与工作、`social` 社交沟通、`health` 健康生活常识。 |
| `region` | `CN` 为中国大陆，并包含 `global` 资料。下级地区代码同时匹配上级地区与全球资料。只查全球时传 `global`。 |

正文含一句话解释 `summary`、`details`、`applies_when`、分步 `steps`、示例问答 `examples` 和可选练习 `interactive_spec`。当前练习使用 `single_choice`，`answer` 是从零开始的选项索引。

`availability` 反映当前是否可以展示教学正文。截止日期为 UTC 日历日，截止当日有效。超过复核期限、暂未完成人工审校及已撤回、废止的记录返回 `needs_review`。客户端展示标题、状态、来源和版本，正文、分步、示例和练习均以空值返回。用户学习证据由客户端保存在私人数据域，以条目 ID 和内容版本为键。

## 编辑与发布

在 `server` 目录运行 `uv run --locked python -m orchestra.lifeatlas_registry --help`。默认版本仓为 `server/lifeatlas.sqlite3`，通过 `LIFEATLAS_LIBRARY_DB` 可为服务和 CLI 配置同一绝对路径。公开查询只读版本仓。

下面命令说明一条来源已经核验、等待人工审校的交通条目如何进入正式版本仓。审校人依据记录的原始出处核对事实、地区、风险、图文示例及练习后，按实际身份和审核意见登记 `approve`。`--reviewer` 是维护者记录的审校身份，由操作者填写。

```powershell
uv run --locked python -m orchestra.lifeatlas_registry draft --seed traffic.pedestrian.signal --reason '整理交通法规出处'
uv run --locked python -m orchestra.lifeatlas_registry submit traffic.pedestrian.signal 1
uv run --locked python -m orchestra.lifeatlas_registry inspect traffic.pedestrian.signal 1
```

在实际人工审校之后运行下列发布命令，将变量设为真实审校记录。

```powershell
uv run --locked python -m orchestra.lifeatlas_registry approve traffic.pedestrian.signal 1 --reviewer $ReviewName --reason $ReviewNotes
uv run --locked python -m orchestra.lifeatlas_registry publish traffic.pedestrian.signal 1
uv run --locked python -m orchestra.lifeatlas_registry withdraw traffic.pedestrian.signal 1 --reason '来源有变化，等待重新核验'
```

编辑新条目和修订版使用 `draft --file <条目.json> --reason <修改说明>`。文件应为[种子文件](../../server/orchestra/lifeatlas_seeds.json)中单条对象的结构，修订号须高于同条目的已登记或随包发布版本。`history <id>` 显示版本列表，`inspect <id> <revision>` 显示保存的正文与状态。新版本发布时原已发布版本自动废止。维护者也可直接用 `deprecate <id> <revision> --reason <原因>` 或 `withdraw <id> <revision> --reason <原因>` 停用随包发布版本。公开查询不会退回到旧的已废止版本。

随服务交付的低风险条目带官方来源核验记录，`reviewer` 为 `null`。高风险交通、居家消防和用药安全种子带已核验的官方出处，按 PID 保留为待人工审校状态。来源改变、无法核验或复核结论变化时，维护者可使已发布版本废止或撤回，复核到期由查询自动处理。[生活常识来源种子](../../server/orchestra/lifeatlas_daily_seeds.json)

## 纠错与处理结果

使用应用账号 Bearer 令牌访问 `GET /v1/lifeatlas/knowledge/{knowledge_id}/corrections`，返回当前账号对该条目提交的 `items`。`POST` 至同一路径提交纠错，请求头需带 `Idempotency-Key`。请求体填写实际阅读的 `revision`、`category`、`description` 及选填 `source_url`。`category` 为 `fact`、`source`、`scope` 或 `other`，说明为 1 至 1000 字符。相同账号使用同一请求标识及内容得到原纠错，改变内容返回 `409`。

记录含 `id`、`knowledge_id`、提交字段、`status` 与 `submitted_at`。维护者处理后可读 `reviewer`、`reviewed_at`、`decision_reason` 和关联的 `resolution_revision`。纠错及处理说明仅作者与维护者可见。通过 Web 条目详情的「纠错与处理结果」可提交和查询，公共目录保持匿名可读。

维护者使用同一个 `LIFEATLAS_LIBRARY_DB` 查看待办。核实后走既有 `draft`、`submit`、`approve`、`publish` 编辑流程，或对已发布条目执行 `withdraw` 或 `deprecate`。采纳纠错时登记实际发布的新版本，或已撤回、废止的原版本。未采纳时登记核查原因。

```powershell
uv run --locked python -m orchestra.lifeatlas_registry corrections --status pending
uv run --locked python -m orchestra.lifeatlas_registry decide-correction $CorrectionId resolved --reviewer $ReviewName --reason $ReviewNotes --revision $ReleasedRevision
uv run --locked python -m orchestra.lifeatlas_registry decide-correction $CorrectionId dismissed --reviewer $ReviewName --reason $ReviewNotes
```

## 影院决策兼容接口

`GET /v1/lifeatlas/cinema` 返回 [CinemaCatalog](cinema.schema.json)。此接口读取公共资料，无需协作身份。

既有 `POST /v1/assistant/turn` 接收 `text`、带时区的 `now`、可选的 `draft`、`buffer` 和 `use_model`。命中观影比较时，响应在原有 `text`、`draft`、`action`、`links` 基础上附加 `cinema`，其结构与公共目录相同。此分支的 `action` 和 `draft` 为 `null`。

- `options` 为复核期内的影厅选项，允许为空。每项包含稳定的影厅 ID、界面名称和公共事实说明。
- `claim.review_due` 为 UTC 日历日，截止当日仍可用。保存历史响应的客户端按这个字段判断是否仍可展示该条资料。
- `pricing_status: "unavailable"` 表示当前无实时场次价格。每人总价、预算和偏好由客户端交互录入并计算，公共目录及助手响应均不包含这些输入。

[服务端验收](../../server/tests/test_assistant.py) 将助手结果与独立公共目录进行比对，并使用 JSON Schema 校验响应。

## 生活场景入口

`GET /v1/lifeatlas/situations` 列出可以从知识转到行动的场景。可用 `topic` 按现有四类筛选。该接口只接收分类，不接收用户画像、预算、聊天内容或位置；返回的是公共知识索引。

- 场景保存问题和引用 ID，**不复制知识正文**。系统在查询时解析知识版本、地区和状态；点击条目仍读取独立详情。未审校、已撤回或到期的条目只显示名称和状态，不输出教学内容。
- 低风险知识可以随版本发布，需有一手来源、适用条件和复核日期。高风险交通规则必须先登记人工审校，不能因为出现在场景入口而绕过发布流程。
- `action: "compare_cinema"` 表示可打开 Web 观影比较；它不会自动对外操作。以后接入新场景仍用已有知识仓、版本状态和审核流程，而不是在页面里硬编码答案。

### Web 观影比较

从「知涟 · 日常百科」选择观影场景并打开比较，或者继续使用原有助手入口。可以同时加入同一格式的多场放映。平台场次按来源、影院、场次 ID 和开场时间区分；手动报价使用本次比较的独立 ID。平台标注与场次体验证据分开。

总价为每人票价与交通费之和。用户可以记录自己核对过的本场画幅或音轨依据；该依据与对应场次绑定，既不会从影厅类型推断，也不代表系统独立核验。当有预算时先筛预算和有效价格，再按当次偏好选择。没有确认符合偏好的选项时，最低价仅作为备选。对本机预填预算或偏好的当次改动不写回个人模型。报价到期不纳入决策，不自动购票。

快速验收：手动加入假设的 A（IMAX，62 元，画幅未证实）、B（IMAX，78 元，有本场扩展画幅依据）、C（普通厅，54 元）；预算填 90 元，选画幅推荐 B，选省钱推荐 C；再选画幅并改为 75 元，应显示预算内没有证实符合的选项。手动示例不是实时票价。

```text
server: uv run --locked python -m pytest -q tests/test_lifeatlas.py
web:    node --test tests/cinema.test.mjs
web:    npm ci && npm run build
```
