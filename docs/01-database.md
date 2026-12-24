# 智标研判 · 数据库设计

**V1 数据库设计与落库说明**　[业务流程与边界](02-business-flow.md) · [接口设计](03-api.md) · [项目首页](../README.md)

一张响应表需要回答三个问题。审查依据是哪批材料？每个条件由哪一段原文证明？批准后有没有更换材料或修改答复？为此，系统分别保存已发布资料清单、逐条件证据和每轮送审快照。

已有工程使用 MySQL、MyBatis 和若依系统表。首版 `ruoyi-bid` 通过 Spring JdbcTemplate 和本地事务操作业务表。执行 [四个增量脚本](../sql/bid/) 后新增 21 张表及若依菜单权限。原数据库升级只执行增量脚本。下文中的独立 ES 索引、Redis 检索缓存、RabbitMQ 投递与三张图谱表为扩展设计。

首版以 MySQL 的 `bid_task` 为持久队列，任务领取事务同步确认本地投递，发布事件通过 `bid_outbox` 异步通知进程内向量缓存。任务轮询间隔默认 500 毫秒，租约 3 分钟，临时错误退避 2 秒、4 秒后重试，最多执行 3 次。未接入外部工具，`bid_tool_call` 仅预留结构。补证追加记录存放于 `bid_gap.submissions`，实际字段和约束以 SQL 为准。

## 1. 从一个审查结果反查来源

虚构项目 `42` 评审产品 `X1 3.2`。版本 7 的任务 `501` 生成审查单 `601`，强制条款 `701` 编号为 `T-3.2`。以下示例与[接口联调路径](03-api.md)共用标识。

| 条件 ID | 要求 | 对应证据 | 保存的判定 |
| --- | --- | --- | --- |
| 801 | 并发用户数 > 20,000 | 引用 901，版本 301，第 12 页，片段 401，实测 22,000 | `MET` |
| 802 | 响应时间 < 1 s | 引用 902，版本 301，第 13 页，片段 402，同负载实测 820 ms | `MET`，换算为 0.820 s |
| 803 | 事务成功率 ≥ 99.9% | 无符合要求的引用 | `INSUFFICIENT`，实测值留空 |

1. 版本 7 的整行保留三项判断。缺失值不能写成 0，原报告也不能作为第三项的依据。
2. 补充报告 302 以独立文档发布，与 301 共同进入版本 8。两份报告的产品、负载和测试条件一致。新审查单 602 满足要求，送审形成快照 1002。旧单 601 仍能还原当时的缺口。
3. 更正公告发布后进入版本 9，并发门槛改为 > 25,000。审查单 602 变为 `STALE`，原批准决定保留。22,000 的实测点只能证明已测负载，不能当作最大容量。

## 2. 数据归属和版本

| 位置 | 保存内容 | 失效或恢复策略 |
| --- | --- | --- |
| MySQL 8，InnoDB | 成员、发布清单、解析定位、事实、状态、快照、审计 | 业务判断以已提交数据为准。跨表写入使用本地事务 |
| 私有文件存储 | 原件、规范文本、正式导出件 | 使用不可预测的对象键和内容摘要，下载经过项目鉴权。与公开的 `/profile/` 隔离 |
| Elasticsearch | 标题、原文、BM25 字段、向量和筛选元数据 | 从规范文本及切块参数重建。索引不可用时保留原文查阅，不以空结果判不满足 |
| Redis | 带项目、版本和权限范围的候选 ID 缓存 | 可丢弃。读取时重验成员资格、版本及有效期 |
| RabbitMQ | 已持久化任务的调度消息 | 消息仅含标识及追踪信息，由 MySQL 决定任务是否仍可执行 |

| 字段 | 作用域 | 何时变化 |
| --- | --- | --- |
| `version_no` | 单份逻辑文档 | 上传新修订时加一。解析成功不会自动生效 |
| `knowledge_revision` | 项目 | 从 0 开始，每次成功发布材料加一。指向该时点完整的有效版本清单 |
| `lock_version` | 单条可变记录 | 从 0 开始，成功修改后加一。成员变更同时推进项目锁版本，编辑条款推进整单锁版本 |
| `round_no` | 单张审查单 | 从 1 开始，退回后再次送审产生新轮次，原快照保持不变 |
| `lease_token` | 任务的一次执行 | 每次领取或超时接管重新生成，取消或终结时清空，过期执行者无法写回 |

**字段约定**　业务表默认包含 `id BIGINT` 主键、`created_at DATETIME(3)`。项目内表另含 `project_id BIGINT`，项目主表自身用 `id`。可编辑记录另有 `updated_at`、`updated_by`、`lock_version INT`。数据库按 UTC 保存时间，接口 ID 序列化为十进制字符串。用户关联若依 `sys_user.user_id`，业务表不存账号密码。

下表省略以上公共字段。未标注类型的 `*_id` 和用户 ID 为 BIGINT，计数与序号为 INT，状态和枚举为 VARCHAR(32)，摘要为 CHAR(64) 的 SHA-256 十六进制串。时间字段为 DATETIME(3)，`?` 表示允许空值。U 表示唯一索引，I 表示普通索引。除项目主表、幂等表及注明全局的键外，索引均以前置列 `project_id` 开头。每一条子记录必须与父记录属于同一项目，核心父表增加 `UNIQUE(project_id,id)`，子表按相同两列建立外键。业务历史禁止级联删除。

## 3. 建项、入库和发布

```mermaid
erDiagram
    bid_project ||--o{ bid_member : "授权"
    bid_project ||--o{ bid_document : "管理"
    bid_document ||--|{ bid_document_version : "修订"
    bid_document_version ||--o{ bid_chunk : "原文定位"
    bid_document_version ||--o{ bid_revision_item : "参与发布"
    bid_project ||--o{ bid_revision_item : "冻结清单"
    bid_document_version ||--o{ bid_amendment : "修订条款"
```

| 表 | 业务字段 | 索引与约束 |
| --- | --- | --- |
| `bid_project` | `project_code VARCHAR(64)`、`name VARCHAR(160)`、`status`、`knowledge_revision`、`created_by`、`archived_at?`、`archive_reason VARCHAR(500)?` | U(project_code)，I(status,updated_at,id)。`ACTIVE` 可写，`ARCHIVED` 只读 |
| `bid_member` | `user_id`、`role_code`、`active TINYINT` | U(user_id)，另建全局 I(user_id,active,project_id) 查本人项目。项目内单角色，至少一名有效 OWNER |
| `bid_document` | `kind`、`title VARCHAR(255)`、`current_version_id?`、`latest_version_no` | I(kind,updated_at,id)。首发前指针为空，只允许指向本逻辑文档的已发布版本 |
| `bid_document_version` | `document_id`、`version_no`、`status`、`object_key VARCHAR(512)`、`content_hash`、`text_key VARCHAR(512)?`、`text_hash?`、`parser_version VARCHAR(64)?`、`metadata JSON`、`uploaded_by`、`published_by?`、`published_at?` | U(document_id,version_no)，I(document_id,status)，I(content_hash)。摘要辅助去重，不在跨项目间共享文件 |
| `bid_chunk` | `version_id`、`seq_no`、`section_path VARCHAR(512)?`、`page_no?`、`locator JSON?`、`char_start`、`char_end`、`body MEDIUMTEXT`、`chunk_hash` | U(version_id,seq_no)，I(version_id,char_start)。必须满足 `0 ≤ start < end` |
| `bid_amendment` | `amendment_version_id`、`target_version_id`、`clause_no VARCHAR(96)`、`source_chunk_id`、`effective_at`、`confirmed_by` | U(amendment_version_id,target_version_id,clause_no)，I(target_version_id,clause_no)。每个受影响条款一行 |
| `bid_revision_item` | `knowledge_revision`、`document_id`、`version_id`、`published_at`、`published_by` | U(knowledge_revision,document_id)，I(version_id,knowledge_revision)。每次发布写全量清单，旧清单只读 |

**版本内容。** `TENDER` 保存原始要求，`AMENDMENT` 记录更正对象和生效时间，`EVIDENCE` 的元数据必须包含 `productCode`、`productVersion`、`evidenceType`，可选 `validUntil`。版本与条款关系通过有类型的列关联。不得靠模糊标题推断更正对象。若新主文件替换了尚有生效更正的目标版本，先阻止发布，要求编辑人明确合并或重新映射更正条款，并按一次发布事务切换清单。

**文本坐标。** 保存原始字节摘要和不可变规范文本摘要。规范文本固定换行、段落和表格拼接规则后再切块。按 Java UTF-16 代码单元记录绝对区间 `[char_start, char_end)`，不在代理对中间切分。无稳定页码的 DOCX 保存章节、表格和行列位置。改变解析规则需新建版本，重建 ES 时继续使用旧版已存文本。

**发布事务。** 先构建仅当前任务可见的候选索引，确认文本、片段和检索条件就绪后标为 `READY`。显式发布按下列顺序执行。

1. 锁定项目，再锁文档和目标版本。复核成员权限、项目状态、预期知识版本、目标锁版本、同文档版本顺序和更正范围。同一文档不允许倒序发布。
2. 旧版转 `SUPERSEDED`，目标版转 `PUBLISHED`，更新文档指针。更正公告按独立文档发布，仅覆盖指定条款。基于旧清单复制未替换成员，再写入新版本。
3. 项目知识版本加一。项目下旧审查单统一置 `STALE` 并递增各自锁版本。保留审批历史、引用和补证任务，同事务追加审计、缓存失效事件及幂等结果。
4. 提交后异步失效旧缓存、回收无用索引。事务回滚时旧清单继续有效。历史引用直接读原文，不能依赖旧搜索索引仍在。

## 4. 逐条研判、送审与导出

```mermaid
erDiagram
    bid_task ||--o| bid_review : "审查完成"
    bid_review ||--|{ bid_clause : "逐条应答"
    bid_clause ||--|{ bid_requirement : "拆解条件"
    bid_requirement ||--o{ bid_citation : "引用事实"
    bid_chunk ||--o{ bid_citation : "定位"
    bid_requirement ||--o{ bid_gap : "补证"
    bid_review ||--o{ bid_snapshot : "每轮送审"
    bid_snapshot ||--o| bid_decision : "独立复核"
    bid_snapshot ||--o{ bid_export : "生成文件"
```

| 表 | 业务字段 | 索引与约束 |
| --- | --- | --- |
| `bid_review` | `task_id`、`knowledge_revision`、`product_code VARCHAR(64)`、`product_version VARCHAR(64)`、`status`、`current_snapshot_id?`、`created_by`、`run_config JSON` | U(task_id)，I(status,created_at,id)，I(knowledge_revision,status)。同一执行任务至多产出一单 |
| `bid_clause` | `review_id`、`source_version_id`、`source_chunk_id`、`clause_no VARCHAR(96)`、`mandatory TINYINT`、`rule_tree JSON`、`verdict`、`response_text TEXT?`、`deviation_note TEXT?`、`reason TEXT?` | U(review_id,source_version_id,clause_no)，I(review_id,verdict,id)。原文同号时用章节限定编号 |
| `bid_requirement` | `clause_id`、`seq_no`、`metric VARCHAR(96)`、`comparison_op`、`threshold DECIMAL(24,8)?`、`unit VARCHAR(32)?`、`expected_text TEXT?`、`constraints_json JSON`、`verdict`、`reason TEXT?` | U(clause_id,seq_no)。数值条件保留 GT、GTE、LT、LTE 或 EQ，文字条件保留原始限定语 |
| `bid_citation` | `requirement_id`、`version_id`、`chunk_id`、`char_start`、`char_end`、`quote_hash`、`fact_kind`、`observed_value DECIMAL(24,8)?`、`observed_unit VARCHAR(32)?`、`test_context JSON?`、`relation`、`selected TINYINT` | U(requirement_id,chunk_id,char_start,char_end)，I(version_id,requirement_id)。区分实测点、能力上限、文字说明，保存支持与反驳双方 |
| `bid_gap` | `review_id`、`requirement_id`、`assignee_id`、`reason TEXT`、`status`、`version_id?`、`new_review_id?`、`resolution_note TEXT?` | I(assignee_id,status,id)，I(review_id,requirement_id)。锁原子条件后检查是否已有未结任务 |
| `bid_snapshot` | `review_id`、`round_no`、`submitted_by`、`author_ids JSON`、`payload JSON`、`payload_hash`、`submitted_at` | U(review_id,round_no)。快照冻结有效要求、全部条件、引用、产品、应答、偏差和知识版本 |
| `bid_decision` | `snapshot_id`、`reviewer_id`、`decision`、`comment TEXT`、`decided_at` | U(snapshot_id)。每轮只允许一个 APPROVE 或 RETURN。退回后保留原轮次 |
| `bid_export` | `snapshot_id`、`task_id`、`requested_by`、`format`、`object_key VARCHAR(512)?`、`file_hash?`、`finished_at?` | U(task_id)，I(snapshot_id,created_at)。状态取自生成任务，下载资格按当下信息计算 |

`rule_tree` 的叶节点只引用本条款的条件 ID，父节点保存原文中的 AND 或 OR。先核验报告类型、产品版本、测试工况和有效期，再比较单位与数值。AND 按 `CONFLICT > NOT_MET > INSUFFICIENT > MET` 汇总。OR 选择完整得到证明的分支，无法确定分组时交人工澄清。

每条引用须落在对应 chunk 范围内，且来源版本属于本单发布清单。应答可选用已有引用，不能把反例从客观判定中移除。核验时重新截取规范文本计算 `quote_hash`。模型相似度只用于发现待核对片段。

**审批事务。** 锁定项目和审查单，校验 `knowledge_revision`、`lock_version` 与状态。送审时按确定的键顺序和数值格式序列化完整内容，存正文与摘要，写入当前快照指针。作者集合从创建人及各次编辑审计中汇总，不能只取最后编辑人。审批人须有 REVIEWER 角色和操作权限，且不在提交人和作者集合内。校验当前快照、引用时效、强制项、未决冲突和偏差披露后才可批准。退回需记录原因。

下面的更新用于批准路径，与新增决定、审计和幂等结果在同一事务执行。参数采用 MyBatis 占位符。受影响行数不等于 1 时回滚，按当前数据返回知识版本变化或并发冲突。

```sql
UPDATE bid_review
SET status = 'APPROVED',
    lock_version = lock_version + 1,
    updated_by = #{reviewerId},
    updated_at = UTC_TIMESTAMP(3)
WHERE project_id = #{projectId}
  AND id = #{reviewId}
  AND status = 'IN_REVIEW'
  AND current_snapshot_id = #{snapshotId}
  AND knowledge_revision = #{knowledgeRevision}
  AND lock_version = #{lockVersion};
```

导出任务只读已批准的冻结内容。受理时、文件生成完毕及每次下载前均重新校验当前成员、项目状态、知识版本、有效证据和批准快照。生成过程中若已失效，丢弃临时文件、记录失败原因。已发出的文件无法远程撤回，按导出与下载审计追溯接收人。

## 5. 异步任务、幂等与审计

| 表 | 业务字段 | 索引与约束 |
| --- | --- | --- |
| `bid_task` | `kind`、`requested_by`、`input_json JSON`、`knowledge_revision?`、`status`、`stage`、`progress`、`attempts`、`next_run_at`、`lease_until?`、`lease_token VARCHAR(64)?`、`retry_of_id?`、`result_json JSON?`、`error_json JSON?`、`trace_id VARCHAR(64)` | 全局 I(status,next_run_at,id)、I(status,lease_until,id)，I(requested_by,created_at,id)。类型为 INGEST、REVIEW、EXPORT |
| `bid_task_event` | `task_id`、`seq_no`、`event_type`、`payload JSON` | U(task_id,seq_no)。任务内递增序号作为 SSE 的 id，重连只取指定序号之后的事件 |
| `bid_outbox` | `event_key VARCHAR(128)`、`event_type`、`payload JSON`、`status`、`attempts`、`next_run_at`、`sent_at?` | U(event_key)，全局 I(status,next_run_at,id)。只传任务 ID、版本号或缓存失效范围 |
| `bid_idempotency` | `project_id?`、`user_id`、`method VARCHAR(8)`、`path_hash`、`key_hash`、`request_hash`、`http_status?`、`result_json JSON?`、`expires_at` | 全局 U(user_id,method,path_hash,key_hash)，I(expires_at)。建项前项目 ID 可空，不参与唯一键 |
| `bid_tool_call` | `task_id`、`round_no`、`call_no`、`tool_name VARCHAR(128)`、`schema_hash?`、`args_hash`、`outcome`、`reason_code VARCHAR(64)?`、`duration_ms`、`trace_id VARCHAR(64)` | U(task_id,call_no)，I(trace_id)。全任务累计最多 4 轮、8 次调用，拒绝与超时均有记录 |
| `bid_audit` | `actor_id?`、`action VARCHAR(64)`、`resource_type`、`resource_id?`、`before_state?`、`after_state?`、`outcome`、`summary JSON`、`trace_id VARCHAR(64)` | I(resource_type,resource_id,created_at,id)，I(trace_id)。系统动作标明来源，用户拒绝事件也要保留 |

- **受理。** 按已认证用户、方法、实际资源路径和幂等键插入唯一记录。重试先重验权限，再比较请求摘要。相同请求返回原标识，参数不同返回冲突。同一短事务写业务记录、任务、待发消息及幂等结果。解析、模型调用和文件生成均在事务外进行。
- **领取。** 投递器收到 RabbitMQ 确认才标记已发。确认丢失允许重投。消费者以状态和租约条件更新领取任务，生成新的执行令牌。仅领取成功者工作，重复消息不得增加结果。任务进度、事件和业务终态在各自事务内一并写入。
- **恢复。** 暂时性错误可在有界次数内退避重试。租约过期后调度器可重新排队，旧执行者的写回必须同时匹配令牌、租约与 RUNNING 状态。取消也使令牌失效。审查和导出还要重验项目版本、操作者资格，发生变化就终止并记录原因。手工重试产生新任务，`retry_of_id` 关联原失败任务。
- **各类副作用。** 入库失败或取消时，该候选版本标为 FAILED，已发布指针保持原值。相同输入重试可将失败版本重新置为 PROCESSING，先校验当前未有其他任务接管。导出重试指向原审批快照，新建导出记录并保留失败记录。审查成功才写入整单和条件明细。
- **追踪。** 任务、工具及审批使用 `trace_id` 关联若依操作日志。关键业务变更的审计与主写入同事务，拒绝事件在主事务外独立落库。仅存摘要、对象 ID 和原因码，排除模型密钥、访问令牌、完整提示词和标书正文。

## 6. 检索、图谱与重建

ES 文档标识由项目、版本、片段和索引代次生成。候选检索先限定当前项目、发布版本清单、产品与有效期，按 BM25 和向量两路召回。以片段 ID 合并重复候选，RRF 融合后按需重排。重排前、生成前均回查 MySQL 清单，防止旧索引或过期缓存进入新应答。检索缓存键包含项目、知识版本、权限摘要、产品版本、查询摘要和检索配置版本。

以下三表属于可选增强。初期可直接按条款和证据检索。图谱不可用时仍可完成基础核验。

| 表 | 主要字段 | 索引 |
| --- | --- | --- |
| `bid_graph_node` | `seed_version`、`node_type`、`business_key VARCHAR(160)`、`label VARCHAR(255)` | U(seed_version,node_type,business_key) |
| `bid_graph_edge` | `seed_version`、`from_node_id`、`to_node_id`、`relation`、`source_chunk_id` | U(seed_version,from_node_id,relation,to_node_id,source_chunk_id)，I(seed_version,to_node_id,relation) |
| `bid_chunk_node` | `seed_version`、`chunk_id`、`node_id` | U(seed_version,chunk_id,node_id)，I(seed_version,node_id,chunk_id) |

`seed_version` 为发布清单与构图规则版本的组合摘要。先在新代次生成“产品版本 → 功能 → 指标 → 报告”关系，校验来源片段及项目归属后再切换读指针。记录本次使用的代次、切块规则、Embedding 模型、向量维度、重排配置与提示词版本到 `run_config`。共现边只提供候选线索，任何正式结论仍须回到有效原文。

## 7. 落库顺序和验收

| 顺序 | 交付范围 | 验收重点 |
| --- | --- | --- |
| 1 | 项目、成员、文档、版本、片段、发布清单、更正与任务基础表 | 两个编辑人并发发布相同版本，仅一次成功，知识版本只加一。其他项目成员不能读取片段 |
| 2 | 审查、条件、引用、补证、工具记录 | 对照 B01–B04。按版本与区间能回放原证据，重复投递和迟到写回不能生成第二张同任务审查单 |
| 3 | 快照、决定、导出与审计 | 对照 B05–B09。审批和发布并发后，旧版本禁止下载。按快照可恢复当时的决定与偏差说明 |
| 4 | 可选关系图谱 | 固定清单和规则，对比构图前后候选证据及延迟，确认不会串项目或跨版本 |

迁移采用递增版本的增量脚本，先在独立测试库验证。生产升级不得复用若依清库初始化脚本。对过期的候选文件、缓存和临时索引采用延迟清理，清理前检查发布清单、送审快照和未完成任务引用。原始证据、审批及导出留存周期由企业项目策略确定。
