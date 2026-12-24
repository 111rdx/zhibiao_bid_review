# 智标研判 · 接口设计

**V1 后端接口**　[业务流程与边界](02-business-flow.md) · [数据库设计](01-database.md) · [项目首页](../README.md)

本设计覆盖项目成员、材料发布、技术审查、补证、整单审批和正式导出。示例使用虚构的项目 `42` 和产品 X1 3.2。

| 范围 | 当前状态 |
|---|---|
| 若依身份与菜单 | 已有 `GET /captchaImage`、`POST /login`、`GET /getInfo`、`GET /getRouters`。登录成功后读取响应顶层的 `token` |
| 受控模型客户端 | `BidAiConfiguration` 已关闭客户端自动执行工具，启用 `ai` 配置才创建 |
| `/bid/v1` 业务接口 | 已提供以下 36 个接口。先执行 [数据库脚本](../sql/bid/)，按 [README](../README.md#后端联调与验收) 授权并联调 |
| AI 与工具 | [首版范围](review-rules.md) 含可选向量检索和受控起草。第 8 节为后续外部工具设计 |

## 1. 调用约定

业务服务基址为 `/bid/v1`。本机开发通过前端代理时在前面加 `/dev-api`，例如 `GET /dev-api/bid/v1/projects/42`。下文表格用 `P` 缩写 `/bid/v1/projects/{projectId}`。

- 每次请求携带 `Authorization: Bearer <token>`。身份、部门、操作者、审批人、项目权限从服务端确定。不得从请求体接收操作者身份。
- 默认用 UTF-8 JSON。所有数据库 ID 用十进制字符串，版本号、页码与偏移量用整数，时间使用带时区的 ISO 8601 字符串，精确数值采用十进制字符串加单位，避免浮点误差。
- 同步操作返回 HTTP 200，异步受理返回 HTTP 202。两者 JSON 均为 `{code: 200, msg, data}`，与若依客户端的成功判断一致。受理成功仅表示任务已持久化。失败处理见第 7 节。
- 列表统一接收 `pageNum`、`pageSize`，默认 1、20，每页上限 100。返回 `data.rows` 和 `data.total`，在业务模块单独封装，区别于若依原有列表的顶层 `rows`。先按权限过滤，再分页，排序须带唯一 ID 作为最终排序键。
- 表格中 `?` 表示可选字段。所有业务写请求都要带 `Idempotency-Key`，同一次操作重试沿用原值。`POST P/search` 是只读例外，不要求幂等键。上传用 `multipart/form-data`，导出文件与事件流另有响应类型。
- 所有项目资源查询按 `projectId` 和资源 ID 联合限定，逐层验证所属关系。项目已归档时仅保留授权读取和历史查看，禁止新写入、任务执行及正式文件分发。

### 幂等和并发

| 条件 | 服务端行为 |
|---|---|
| 首次写入 | 在校验身份及权限后，以用户、请求方法、实际资源路径和幂等键定位操作。幂等键建议使用 UUID，每个键长度为 1–128 个可打印 ASCII 字符，受理后至少保留 24 小时。对规范化请求体生成摘要，上传摘要包含服务端计算的文件哈希与业务元数据 |
| 同键同参数重试 | 重验权限后返回原业务 ID 或任务 ID，无额外任务和审批记录。仍在处理且暂无结果时返回 `IDEMPOTENCY_IN_PROGRESS` |
| 同键不同参数 | 返回 `IDEMPOTENCY_CONFLICT`。新的业务操作使用新的键 |
| 同时修改 | 更新时比较资源的 `lockVersion`，成功后加一。失败返回 `VERSION_CONFLICT`，前端重新读取后由用户合并，不能盲目重试 |
| 依据发生变化 | `knowledgeRevision` 表示项目当前已发布知识版本。发布、启动审查、送审、审批和导出均校验该值。旧请求返回 `KNOWLEDGE_CHANGED`，不自动切换至新材料 |

先判断已完成的同键请求，再校验本次状态流转，避免成功请求因响应丢失而被误判为版本冲突。异步任务、业务写入、待发送事件和幂等结果在同一事务内提交。消息重投通过任务状态与执行令牌防止重复写回。

## 2. 项目和材料

以下权限码统一加前缀 `bid:`。例如 `review:submit` 对应 `bid:review:submit`。若依功能权限与项目成员角色取交集。表中“成员”指 `OWNER`、`EDITOR`、`REVIEWER`、`VIEWER`，“编辑”指 `OWNER`、`EDITOR`。项目创建人自动成为 `OWNER`。全局菜单权限不能代替项目成员授权。

| 方法与路径 | 角色 / 权限码后缀 | 输入 → 主要结果 |
|---|---|---|
| `POST /bid/v1/projects` | 有创建权限的登录用户 · `project:add` | `name`、`projectCode` → `projectId`、`status=ACTIVE`、`knowledgeRevision`、`lockVersion` |
| `GET /bid/v1/projects` | 登录用户 · `project:list` | `status?`、`keyword?` → 仅返回本人参加的项目 |
| `GET P` | 成员 · `project:query` | 项目资料、本人角色、两类版本号及 `ACTIVE/ARCHIVED` 状态 |
| `GET P/members` | 成员 · `member:list` | 成员 ID、显示名、角色 |
| `PUT P/members/{userId}` | OWNER · `member:edit` | `role`、项目 `lockVersion` → 新增或调整成员。显式传目标用户 ID，不能移除最后一名 OWNER |
| `POST P/members/{userId}/remove` | OWNER · `member:edit` | 项目 `lockVersion` → 立即撤销资源访问，终止该成员事件订阅 |
| `POST P/archive` | OWNER · `project:archive` | `lockVersion`、`reason` → `ARCHIVED`。有未结束流程时返回 `PROJECT_BUSY` 并给出阻塞项 |
| `POST P/documents` | 编辑 · `document:add` | `file`、`kind`、`title` 及分类元数据 → HTTP 202，返回 `documentId`、`versionId`、`taskId` |
| `POST P/documents/{documentId}/versions` | 编辑 · `document:add` | `file`、文档 `lockVersion`、分类元数据 → HTTP 202，保留原发布版本，生成新版本和任务 |
| `GET P/documents` | 成员 · `document:list` | `kind?`、`keyword?` → 文档、当前发布版本及最新处理状态 |
| `GET P/documents/{documentId}/versions` | 成员 · `document:query` | 版本 ID、状态、校验值、解析任务、版本 `lockVersion`、失败原因 |
| `POST P/versions/{versionId}/publish` | 编辑 · `document:publish` | 版本 `lockVersion`、`knowledgeRevision` → 新知识版本和失效审查单数量 |
| `GET P/versions/{versionId}/chunks` | 成员 · `evidence:query` | `pageNum`、`pageSize` → 按序号列出片段、页码与章节，供发布前核对解析完整性 |
| `GET P/versions/{versionId}/chunks/{chunkId}` | 成员 · `evidence:query` | 原文片段、定位字段、来源版本、是否已替代，历史引用始终读取原版本 |
| `POST P/search` | 成员 · `evidence:query` | `query`、`knowledgeRevision`、`productCode`、`productVersion`、`topK?` → 候选片段、排序、召回渠道和降级说明。只读检索，无写操作 |

上传沿用 `application.yml` 的单文件 10 MB、单请求 20 MB 上限。V1 约定每次仅传一个文件，支持文本型 PDF 和 DOCX。文件类型、文件头和解压后资源占用均须检查。扫描件无可提取正文时任务失败并提示重新上传可读文件。私有原文由授权接口读取，响应不暴露存储地址，禁止通过若依公开静态目录分发。

| `kind` | 上传元数据与发布规则 |
|---|---|
| `TENDER` 招标文件 | 提供招标文件正文。新修订沿用同一逻辑文档，校验替代关系 |
| `AMENDMENT` 更正公告 | 指定 `targetVersionId`、`effectiveAt` 和经确认的 `affectedClauseNos`，只接受本项目有效引用。目标版本已变更或生效时间未到时阻止发布 |
| `EVIDENCE` 证明材料 | 指定 `productCode`、`productVersion`、`evidenceType`，有有效期时提供 `validUntil`。第三方报告在示例中用 `THIRD_PARTY_REPORT` |

检索响应包括 `rows`、`knowledgeRevision`、`ranking`、`vectorScope`、`degraded`、`degradationReason`。每条候选保留 `channels`、`score` 和原文定位。默认使用本地 BM25，`topK` 默认为 10，范围 1–50。显式启用向量时，最多 8 条适用语料可独立召回（`FULL`），更多语料仅增强前八名（`BM25_TOP_8`），两路按片段 ID 去重后用 RRF 融合。向量调用失败或关闭时 `vectorScope=NONE`，返回本地关键词结果。检索排序不参与数值判定。

版本状态为 `PROCESSING → READY → PUBLISHED → SUPERSEDED`，解析或建索引失败进入 `FAILED`。只有明确调用发布接口才能启用 `READY` 版本。同一事务内更新发布指针、递增 `knowledgeRevision`、作废旧结论。旧索引清理期间仍按当前有效版本过滤检索。更正公告独立留档，按明确覆盖的条款处理。

### 上传与发布示例

以项目 42 的补充报告为例。先向 `POST /bid/v1/projects/42/documents` 发送 multipart 请求。每项分别作为表单字段传递，`file` 为二进制文件，`affectedClauseNos` 如需传递则为 JSON 数组字符串。

| 字段 | 示例 |
| --- | --- |
| `kind`、`title` | `EVIDENCE`、`X1 3.2 事务成功率补充检测报告` |
| `file` | `x1-success-rate.pdf` 文件内容 |
| `productCode`、`productVersion` | `X1`、`3.2` |
| `evidenceType` | `THIRD_PARTY_REPORT` |

上传响应示例为 HTTP 202。补充报告作为新文档保留原报告，替换原报告才使用同一文档的版本接口。

```json
{"code":200,"msg":"材料已受理","data":{"documentId":"202","versionId":"302","taskId":"502"}}
```

任务成功后查询版本列表，确认 302 为 `READY`，检查提取结果并关联补证任务。假设此时版本的 `lockVersion` 为 1，向 `POST /bid/v1/projects/42/versions/302/publish` 发送以下请求体。

```json
{"knowledgeRevision":7,"lockVersion":1}
```

```json
{"code":200,"msg":"材料已发布","data":{"versionId":"302","knowledgeRevision":8,"staleReviewCount":1}}
```

## 3. 审查、补证和审批

| 方法与路径 | 角色 / 权限码后缀 | 输入 → 主要结果 |
|---|---|---|
| `POST P/reviews` | 编辑 · `review:add` | `knowledgeRevision`、`productCode`、`productVersion` → HTTP 202，返回 `taskId`。服务端冻结已发布版本清单 |
| `GET P/reviews` | 成员 · `review:list` | `status?`、`knowledgeRevision?` → 历史审查单列表 |
| `GET P/reviews/{reviewId}` | 成员 · `review:query` | 知识版本、产品版本、状态、四种结论计数、`lockVersion`、当前快照、阻塞项及 `runConfig`（材料清单、规则版本、AI 起草采用情况和降级原因） |
| `GET P/reviews/{reviewId}/clauses` | 成员 · `review:query` | `clauseNo?`、`verdict?` → 原子条件、判定、引用、缺证原因、拟应答及偏差说明 |
| `PUT P/reviews/{reviewId}/clauses/{clauseId}` | 编辑 · `review:edit` | 整单 `lockVersion`、`responseText`、`citationIds`、`deviationNote?` → 复验后返回新版本号。不可直接写入判定结果 |
| `POST P/reviews/{reviewId}/gaps` | 编辑 · `gap:add` | `clauseId`、`requirementId`、`assigneeId`、`reason` → `gapId`、`OPEN`、`lockVersion` |
| `GET P/gaps` | 成员 · `gap:list` | `reviewId?`、`status?`、`assigneeId?` → 补证任务及关联材料 |
| `POST P/gaps/{gapId}/submit` | 编辑中的经办人 · `gap:submit` | `lockVersion`、`versionId`、`note?` → `SUBMITTED`，关联已就绪或已发布的材料。未解决时可继续追加材料，每次保留提交记录 |
| `POST P/gaps/{gapId}/resolve` | 编辑 · `gap:resolve` | `lockVersion`、`action`、`reason`、`newReviewId?` → `CLOSE` 要求新审查单证明原问题已解决，`CANCEL` 留存取消理由，`REOPEN` 将未解决的 SUBMITTED 退回 OPEN |
| `POST P/reviews/{reviewId}/submit` | 编辑 · `review:submit` | `knowledgeRevision`、`lockVersion` → 冻结整单并返回 `snapshotId`、`IN_REVIEW` 和新版本号 |
| `POST P/reviews/{reviewId}/decisions` | REVIEWER · `review:approve` | `snapshotId`、`knowledgeRevision`、`lockVersion`、`decision`、`comment` → `APPROVE` 通过或 `RETURN` 退回 |
| `GET P/reviews/{reviewId}/decisions` | 成员 · `review:query` | 逐轮返回提交人、快照、审批人、意见和时间。旧轮次不可覆盖 |
| `GET P/reviews/{reviewId}/snapshots/{snapshotId}` | 成员 · `review:query` | 读取该轮冻结的条款、证据、应答及偏差，支持逐条复核 |

一次审查仅对应一个项目和一个产品版本。任务成功后才从任务结果读取 `reviewId`。每个原子条件分别检验数值、比较符、单位、产品版本、材料类型和有效期。条款按 `CONFLICT > NOT_MET > INSUFFICIENT > MET` 汇总。证据不足时保留缺口，禁止根据相似度直接生成承诺。

- `DRAFT` 或 `RETURNED` 可编辑并重新送审，每次送审生成独立快照。`IN_REVIEW` 期间正文不可修改。审批人不得为提交人、审查发起人或该快照的内容作者，变更角色后仍核对历史作者身份。
- 送审、通过、正式导出均重新检查强制项全部 `MET`，非强制 `NOT_MET` 必须有明确偏差说明，任何 `CONFLICT` 或 `INSUFFICIENT` 均阻断。退回须提供理由。通过进入 `APPROVED`，退回进入 `RETURNED`。
- 材料发布后，旧审查单进入 `STALE`，历史保留。正在运行的旧任务不得覆盖新版本。补证任务可追踪至新审查单，仅提交材料不能关闭任务。`CLOSED` 和 `CANCELLED` 均不能修改原审查结论。

## 4. 异步任务和进度

| 方法与路径 | 角色 / 权限码后缀 | 约定 |
|---|---|---|
| `GET P/tasks` | 成员 · `task:query` | 按任务 ID 倒序分页返回项目任务的类型、状态、进度、尝试次数、创建时间和关联的审查单或导出 ID。下载权限由导出详情和文件接口另行校验 |
| `GET P/tasks/{taskId}` | 成员 · `task:query` | `status`、`stage`、`progress`、`attempts`、`traceId`、`lockVersion`、`result`、`error?`。结果按任务种类返回 `versionId`、`reviewId` 或 `exportId` |
| `GET P/tasks/{taskId}/events` | 成员 · `task:query` | 事件流，与轮询接口共享权限和任务状态 |
| `POST P/tasks/{taskId}/cancel` | 编辑 · `task:cancel` | `lockVersion`、`reason`。对排队或运行中的任务设置取消状态并使旧执行令牌失效 |
| `POST P/tasks/{taskId}/retry` | 编辑 · `task:retry` | `lockVersion`。仅允许可恢复的失败任务。重验输入版本后返回 HTTP 202 和新 `taskId`，导出重试同时返回新 `exportId`，保留原失败记录 |

`QUEUED → RUNNING → SUCCEEDED/FAILED`，排队或运行中均可转 `CANCELLED`。`progress` 范围 0–100，只有成功时发送 100。失败响应通过 `error.code`、`error.message`、`error.retryable` 区分可重试错误与必须修订输入的错误。取消和完成并发时，以先提交的有效终态为准。

事件流使用 `Accept: text/event-stream`。浏览器通过支持授权请求头的流式请求订阅，令牌不得放入 URL。`id` 在单任务内递增，只发送阶段和结果标识。示例为一次成功的审查任务。

```text
id: 18
event: progress
data: {"taskId":"501","status":"RUNNING","stage":"VERIFY","progress":80}

id: 19
event: complete
data: {"taskId":"501","status":"SUCCEEDED","result":{"reviewId":"601"}}

```

断开后用 `Last-Event-ID: 18` 请求后续事件，按 `taskId + id` 去重。若事件已过保留期，服务端在建立流之前回复 HTTP 410，客户端重新 GET 任务并回退至轮询。终态立即停止重连。服务端在续订和推送前检查访问权，令牌失效或成员被移除后关闭连接。心跳仅用于保活，不能代替查询结果。

## 5. 正式导出

| 方法与路径 | 角色 / 权限码后缀 | 约定 |
|---|---|---|
| `POST P/reviews/{reviewId}/exports` | 编辑 · `export:add` | `snapshotId`、`knowledgeRevision`、审查单 `lockVersion`、`format=XLSX` → HTTP 202，返回 `exportId` 和生成任务 `taskId` |
| `GET P/exports/{exportId}` | 成员 · `export:query` | 返回任务状态、审查单 ID、快照 ID、可下载标记及阻断原因 |
| `GET P/exports/{exportId}/file` | 编辑且有下载权限 · `export:download` | 成功返回 XLSX 文件流、`Content-Disposition: attachment` 和 `Cache-Control: no-store`。未就绪或已失效返回 JSON 错误 |

申请、生成完成和下载时分别复核当前知识版本、证据有效期、审批快照及项目状态。仅允许当前有效的已批准快照生成正式文件。下载时记录用户、导出 ID、快照和时间。导出内容包括技术响应表、偏差明细与引用页码。用户录入内容按纯文本写入。接口不负责签章、发送标书或向采购平台提交。

## 6. 示例联调路径

项目 `42` 已发布知识版本 7。客户端带上身份令牌和唯一幂等键，调用 `POST /bid/v1/projects/42/reviews`。

```json
{
  "knowledgeRevision": 7,
  "productCode": "X1",
  "productVersion": "3.2"
}
```

服务端受理后返回 HTTP 202。

```json
{
  "code": 200,
  "msg": "审查任务已受理",
  "data": {"taskId": "501", "status": "QUEUED"}
}
```

任务 `501` 完成后得到审查单 `601`。查询 `GET /bid/v1/projects/42/reviews/601/clauses?clauseNo=T-3.2`，以下为列表中一条记录的节选。

```json
{
  "clauseId": "701",
  "clauseNo": "T-3.2",
  "mandatory": true,
  "verdict": "INSUFFICIENT",
  "requirements": [
    {"requirementId":"801","metric":"concurrentUsers","operator":"GT","threshold":"20000","unit":"users","verdict":"MET","citationIds":["901"]},
    {"requirementId":"802","metric":"responseTime","operator":"LT","threshold":"1","unit":"s","verdict":"MET","citationIds":["902"]},
    {"requirementId":"803","metric":"successRate","operator":"GTE","threshold":"99.9","unit":"%","verdict":"INSUFFICIENT","citationIds":[]}
  ],
  "reason": "第三方报告未覆盖事务成功率",
  "citations": [
    {"citationId":"901","versionId":"301","chunkId":"401","page":12,"charStart":1840,"charEnd":1856},
    {"citationId":"902","versionId":"301","chunkId":"402","page":13,"charStart":1992,"charEnd":2010}
  ]
}
```

`charStart` 含起点，`charEnd` 不含终点，两者均为相对该版本不可变规范文本开头、以 Java UTF-16 代码单元计数的绝对偏移。页码从 1 开始，无法可靠定位时返回 `null` 并提供章节或表格位置。引用须落在关联片段内，服务端按原版本截取文本并核验，拒绝跨项目、错版及无效区间。

| 顺序 | 调用 | 应观察到的结果 |
|---|---|---|
| 1 | `POST P/reviews/601/gaps` 指向 `701`、`803` | 创建补证任务，不能将成功率缺失自动判为通过 |
| 2 | 上传补充报告，等待版本 `302` 就绪，提交补证关联，再调用 `POST P/versions/302/publish` | 项目知识版本升至 8，审查单 `601` 失效 |
| 3 | 重新调用 `POST P/reviews`，传版本 8 | 新任务生成审查单 `602`，新报告满足条件后关联新单关闭补证任务 |
| 4 | `POST P/reviews/602/submit` | 通过送审校验后冻结快照 `1002`，返回当前 `lockVersion`，假定为 4 |
| 5 | 独立复核人调用 `POST P/reviews/602/decisions` | 审批成功后方可用返回的新版本号创建导出任务 |
| 6 | 更正公告把并发要求改为严格大于 25,000 并发布 | 旧审查单及文件失效，旧版本请求返回 `KNOWLEDGE_CHANGED`，重新审查后按新阈值判定 |

第 5 步审批请求体如下。

```json
{
  "snapshotId": "1002",
  "knowledgeRevision": 8,
  "lockVersion": 4,
  "decision": "APPROVE",
  "comment": "已核对第三方报告的产品版本、三项指标及对应页码。"
}
```

## 7. 错误与恢复

业务接口失败时同时返回真实 HTTP 状态和 JSON 中同值的 `code`。`data.errorCode` 用于分支处理，`msg` 用于提示，`traceId` 用于关联脱敏日志。接入时需在前端请求封装 `ruoyi-ui/src/utils/request.js` 的非 2xx 处理路径解析错误体，文件下载失败时按响应类型解析 JSON。

```json
{
  "code": 409,
  "msg": "项目依据已更新，请按新版本重新审查。",
  "data": {
    "errorCode": "KNOWLEDGE_CHANGED",
    "expectedRevision": 8,
    "currentRevision": 9,
    "traceId": "bid-revision-demo"
  }
}
```

| HTTP | `data.errorCode` | 客户端措施 |
|---|---|---|
| 400 | `INVALID_ARGUMENT`、`IDEMPOTENCY_KEY_REQUIRED` | 修复字段、引用范围或缺失请求头 |
| 401 / 403 | `UNAUTHENTICATED`、`FORBIDDEN`、`SELF_APPROVAL` | 重新登录、检查权限或更换独立审批人 |
| 404 | `RESOURCE_NOT_FOUND` | 对不存在或无权获知其存在的项目资源返回相同结果 |
| 409 | `VERSION_CONFLICT`、`KNOWLEDGE_CHANGED`、`INVALID_STATE`、`PROJECT_BUSY`、`PROJECT_CODE_EXISTS` | 重新读取目标状态，按最新版本继续 |
| 409 | `IDEMPOTENCY_CONFLICT`、`IDEMPOTENCY_IN_PROGRESS` | 前者更正请求，后者稍后沿用同键查询结果 |
| 410 / 413 / 415 | `EVENTS_EXPIRED`、`FILE_TOO_LARGE`、`UNSUPPORTED_FILE` | 改用轮询，或调整上传文件 |
| 422 | `REVIEW_BLOCKED`、`EVIDENCE_EXPIRED` | 读取 `data.blockers` 中的条款编号、原因及缺失条件，补证后重审 |
| 429 / 503 | `RATE_LIMITED`、`SERVICE_UNAVAILABLE` | 按 `Retry-After` 有界退避，同一写操作保持原键 |
| 500 | `INTERNAL_ERROR` | 保留追踪编号，查询写入结果。禁止返回堆栈、内部路径或模型密钥 |

## 8. 工具和审计边界

内部工具只向服务端执行器注册。工具参数使用封闭的 JSON Schema，对未知字段一律拒绝。用户、项目和冻结版本由执行器注入，工具描述与返回内容不得覆盖这些上下文。外部工具经 MCP 发现后，服务端按名称和已审核的参数结构筛选。结构变化时先停用对应工具，复核通过再开放。

| 工具 | 模型可提供的参数 | 执行器使用的结果 |
| --- | --- | --- |
| `knowledge_search` | 查询文本、候选条数 | 来源版本、片段标识、定位信息、召回渠道 |
| `graph_search` | 实体关键词、关系类型 | 关系路径与来源片段，需重新核对原文 |
| `product_lookup` | 待查功能或指标 | 受审产品版本的能力声明和来源标识 |
| `report_lookup` | 报告类型、指标名 | 适用版本、有效期和报告编号。正式引用前须核对已发布材料 |

工具返回值在服务端校验后才进入模型上下文。遇到超时、工具不存在、授权失败或证据缺失时记录原因，不能将失败响应转换为否定事实。


浏览器通过业务接口表达审查意图。服务端从项目上下文确定用户、产品版本与可用证据。模型可建议检索和只读查询，调用前检查工具白名单、参数结构、权限、项目归属及剩余预算。每次审查最多 4 轮、8 次工具调用。拒绝未授权工具，超时或预算耗尽后仅使用已有有效证据，缺证标记 `INSUFFICIENT`。V1 不提供前端指定外部工具地址、任意执行工具或修改审批结果的接口。

审计以 `traceId` 关联任务、工具调用、审查快照、审批及导出，记录操作者、对象 ID、结果、耗时和拒绝原因。日志与进度事件排除访问令牌、模型密钥、完整提示词和标书正文。
