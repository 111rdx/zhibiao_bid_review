# 智标研判 · 企业智能投标技术应答与偏差审查平台

系统面向售前工程师与技术审核人。给定一份招标文件和一个产品版本，逐条核对技术指标，输出带原文出处的响应表、偏差项与补证任务，供人工审批。

## V1 设计文档

| 阅读顺序 | 适用场景 |
| --- | --- |
| [业务流程与边界](docs/02-business-flow.md) | 从招标文件发布到正式导出，明确谁能操作、什么情况需补证、何时必须重审 |
| [数据库设计](docs/01-database.md) | 查看实体关系、表字段、版本快照、事务、索引和并发约束 |
| [接口设计](docs/03-api.md) | 对接项目与材料管理、异步任务、证据、审批和导出，核对请求及错误示例 |

三篇文档共用虚构项目 `42` 的条款 `T-3.2`。可以先看一份缺少事务成功率的检测报告为何不能判为满足，再追踪补证与招标更正分别如何改变结论。

**后端进度**　已实现 36 个 `/bid/v1` 业务接口、21 张业务表和 27 个若依权限点。首版支持项目隔离、异步解析、逐条判定、补证、独立审批和 XLSX 导出。已接入 Vue 3 投标工作台，业务联调也可使用 [Swagger UI](http://127.0.0.1:8080/swagger-ui/index.html) 或 [接口验收脚本](scripts/bid_acceptance.py)。

**适用范围**　先用 [三份样例材料](docs/review-rules.md) 验证并发用户数、响应时间和事务成功率。首版仅对结构明确的三种中文数值指标自动判定。歧义段落保留原文并阻断送审。正式使用前应复核解析完整性、检测来源及测试条件。

## 源码工作区启动说明

以下命令在含有 `pom.xml`、`ruoyi-ui/` 和 `compose.yaml` 的完整源码目录中使用。

后端需要 JDK 17、MySQL 8 与 Redis，仓库提供 Maven Wrapper。可以使用 Docker Compose v2 启动数据库和缓存。首次运行且尚无 `.env` 时，请将 `.env.example` 复制为 `.env`，为 `DB_PASSWORD` 和 `TOKEN_SECRET` 分别填写独立随机值。不要提交 `.env`。仅运行后端时无需 Node.js。

**已有数据库请先升级。** 首次创建 Compose 数据卷时会按顺序自动导入 SQL。已有若依数据库只需依次执行 [01 基础表](sql/bid/01_core.sql)、[02 材料](sql/bid/02_documents.sql)、[03 审查](sql/bid/03_review.sql)、[04 菜单权限](sql/bid/04_permissions.sql)。每个增量脚本仅执行一次。保留现有卷，不要重跑若依初始化脚本。

在项目根目录打开 PowerShell，确认 Docker 引擎运行后执行以下命令。容器仅用于 MySQL 和 Redis，Java、Node 在本机运行。

```powershell
docker compose up -d --wait
.\mvnw.cmd clean verify
& "$env:JAVA_HOME\bin\java.exe" -jar .\ruoyi-admin\target\ruoyi-admin.jar
```

投标工作台需要 Node.js 22.12+ 或 24。在另一个终端从根目录运行以下命令，首次运行前先执行 `npm --prefix ruoyi-ui ci`。

```powershell
npm --prefix ruoyi-ui run dev
```

打开 [智标研判](http://127.0.0.1:5173)，本地初始账号为 `admin`，密码为 `admin123`，登录后请在个人中心修改。若依示例账号 `ry` 已停用。前端通过 `/dev-api` 转发至 `127.0.0.1:8080`。后端端口改变时参考 `ruoyi-ui/README.md` 调整代理。

使用 IDEA 时导入根目录 `pom.xml`，选择 JDK 17，启动类为 `com.ruoyi.RuoYiApplication`。工作目录设为仓库根目录，以便加载 `.env`。前端生产构建命令为 `npm --prefix ruoyi-ui run build:prod`。

停止两个终端中的应用后执行 `docker compose stop` 即可停止基础服务。数据库保存在独立的命名卷中，只有首次初始化才会执行 SQL 脚本。初始化后修改 `.env` 不会自动更改已有数据库账号密码。

## 使用现有 MySQL 和 Redis

手动安装时使用 MySQL 8.0.16 及以上版本，选择下列一种方式。请用同一连接执行整个文件，遇错停止，避免跳过安装前检查。已通过 Compose 初始化的库无需再次导入。

| 目标库 | 执行文件 | 导入结果 |
| --- | --- | --- |
| 新库或空库 | [zhibiao.sql](sql/zhibiao.sql) | 自动创建并选中 `zhibiao`，导入若依、Quartz 和投标模块，共 52 张表 |
| 已有若依库，首次安装投标模块 | [zhibiao_bid.sql](sql/zhibiao_bid.sql) | 先选中目标库，新增 21 张业务表和 27 项功能权限，保留原有角色授权 |

可以在 Navicat 中选择「运行 SQL 文件」，编码选 UTF-8，取消勾选「遇到错误时继续」。执行结束后核对 `bid_tables = 21`、`bid_permissions = 27`。安装前检查需要创建临时表的权限。若依和 Quartz 的原始脚本包含删除同名表的语句，切勿在已有库上重跑。

两份安装文件由 `python scripts/build_sql.py` 从 Compose 使用的分文件生成。更新分文件后请同步生成。

在根目录 `.env` 配置 `DB_HOST`、`DB_PORT`、`DB_NAME`、`DB_USER`、`DB_PASSWORD`，以及 `REDIS_HOST`、`REDIS_PORT`、`REDIS_DATABASE`、`REDIS_PASSWORD`。默认地址为本机，默认端口分别为 13306 和 16379。使用已有 Redis 时给项目分配独立实例或独立逻辑库，避免若依的缓存键与其他应用重叠。

## 投标工作台

登录后在首页新建项目。拥有项目查询权限的成员可以从项目列表进入工作台。系统管理员在若依角色管理中为成员授予项目列表、项目详情及所需业务权限，项目负责人再在「项目成员」中按用户 ID 设置角色。

1. 在「项目材料」分别上传招标文件与证明材料，从「版本与发布」核对片段并发布。上传修订版后，旧版持续生效到新版本发布为止。
2. 用「证据检索」核对指定产品版本的证明材料。在「技术审查」发起研判，打开结果查看逐条判定、引用和阻塞原因。
3. 发现缺证时分派给编辑人或负责人。在「补证管理」提交材料版本 ID，发布材料后重新研判，再用新审查单 ID 办结。
4. 编辑应答并提交复核。独立复核人进入同一审查单，核对「查看送审快照」中的条款和证据后批准或退回。批准后由有权限的编辑人申请导出。
5. 在「任务与导出」查看历史任务、取消运行中任务、重试允许恢复的失败任务或下载有效的 XLSX。进度优先使用 SSE，断流后尝试续传，再回退到轮询。

## 后端联调与验收

1. 用若依的验证码和登录接口取得令牌。在 Swagger UI 选择 `Authorize`，填写 `Bearer <token>`。可通过 `GET /v3/api-docs/default` 获取 OpenAPI 规范。
2. 新建项目时在请求头填写 `Idempotency-Key`，正文可用 `{"projectCode":"DEMO-01","name":"技术应答验证"}`。每次新操作更换键，同一操作重试沿用原键。创建人自动成为项目负责人。
3. 在若依角色管理中为独立复核账号分配“智标研判”下相应权限，再将其加入项目并指定为 `REVIEWER`。普通账号须同时拥有若依功能权限和项目角色。即使是管理员也不能跳过成员校验或复核本人的应答。
4. 按 [审查样例](docs/review-rules.md) 上传材料。HTTP 202 表示受理，按 `taskId` 查询任务或订阅 SSE。确认片段无误后显式发布。上传新版本、解析失败或取消均不替换现有依据。
5. 在**独立测试库**可用 Python 3 标准库运行 `python scripts/bid_acceptance.py`。给当前进程提供两个不同测试账号的 `BID_OWNER_TOKEN`、`BID_REVIEWER_TOKEN`（不含 Bearer 前缀），按需设置 `BID_TEST_PORT`，默认 8080。脚本要求两个测试账号拥有全部投标功能权限，以覆盖项目内角色切换和越权拒绝。它只连接本机，创建测试项目、文档和任务，成功后归档，保留审计记录。生产角色按最小权限配置。

原件、规范文本和导出件默认写入用户目录下的 `.zhibiao/private`，可用 `BID_PRIVATE_DIR` 更改。请与公开上传目录分离，并与数据库一起备份。当前采用单机文件存储和 MySQL 持久任务调度。执行器领取时生成 3 分钟租约，临时错误最多尝试 3 次，退避 2 秒和 4 秒。取消或失去租约后不能提交结果。进度可按 `Last-Event-ID` 续订。

## 依赖及模块

| 路径 | 用途 |
| --- | --- |
| ruoyi-admin（`ruoyi-admin/src/main/resources/application.yml`） | Spring Boot 3.5.16 应用入口与配置，默认只监听本机 |
| ruoyi-bid（`ruoyi-bid/pom.xml`） | 投标业务模块，随 admin 打包。使用 Spring AI 1.1.8、RAG、MCP Client、Elasticsearch、AMQP、PDFBox 和 Actuator |
| ruoyi-common（`ruoyi-common/pom.xml`） | 复用若依的 MyBatis、PageHelper、Redis、POI 与公共类型 |
| ruoyi-framework、ruoyi-system | 身份认证、权限、数据范围、用户管理及日志 |
| ruoyi-quartz、ruoyi-generator | 定时任务与代码生成 |
| ruoyi-ui（`ruoyi-ui/README.md`） | Vue 3、Element Plus、Vite 管理端 |

## 可选服务

- **对话和向量模型**。默认关闭。根据 `.env.example` 在本机 `.env` 启用 `spring.profiles.active=ai`，填写兼容接口根地址（不含 `/v1`）、密钥、对话模型和向量模型，重启后加载 application-ai.yml（`ruoyi-admin/src/main/resources/application-ai.yml`）。当前配置假定两种模型共用服务地址和密钥。
- **向量增强**。启用 `ai` 后可设置 `BID_VECTOR_ENABLED=true`。检索时会向已配置的供应方发送查询词及最多 8 个授权证据片段，启用前确认材料可外发。小语料支持独立语义召回，大语料对本地 BM25 前八名做向量增强。结果按 RRF 融合去重，默认等待 1800 毫秒，异常时退回关键词排序。
- **辅助起草**。设置 `BID_DRAFTING_ENABLED=true` 且启用 `ai` 才请求模型。模型只选展示形式与批内引用编号，服务端使用已核验的原文生成应答。模型输出不合规时保留规则答复。详见 [起草边界](docs/review-rules.md#可选-ai-辅助起草)。
- **工具调用**。bidChatClient（`ruoyi-bid/src/main/java/com/ruoyi/bid/config/BidAiConfiguration.java`）关闭自动执行，模型提出工具调用时由应用层接收请求。MCP 客户端和自动注册工具默认关闭，尚未接入外部工具或实现审批执行器。
- **Elasticsearch 和 RabbitMQ**。已引入客户端依赖。当前检索和调度均不依赖外部索引或消息队列。后续可配置 `ES_URIS`、`RABBITMQ_HOST`、`RABBITMQ_PORT`、`RABBITMQ_USER`、`RABBITMQ_PASSWORD`。两个服务均不在基础 Compose 文件中。接入后设置 `ES_HEALTH_ENABLED=true`、`RABBITMQ_HEALTH_ENABLED=true` 可纳入健康检查。
- **运行状态**。登录后带 Authorization 访问 `GET /actuator/health`，默认不暴露详细信息。日志在 `logs/`。若依 `/profile/` 为公开静态资源，后续保密投标材料应使用私有存储和带权限的下载接口。

## 来源

基于若依 3.9.3 的 [RuoYi-Vue springboot3](https://github.com/yangzongzhuan/RuoYi-Vue/tree/72973e0687b1aa371c942cc7d7727c2f4d5635ce) 与 [RuoYi-Vue3](https://github.com/yangzongzhuan/RuoYi-Vue3/tree/2bdbc4b845194759001237fe0a0472509a057e52) 初始化。保留后端 MIT 许可（`LICENSE`）和前端 MIT 许可（`ruoyi-ui/LICENSE`）。
