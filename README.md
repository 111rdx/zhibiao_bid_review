# 智标研判 · 企业智能投标技术应答与偏差审查平台

系统面向售前工程师与技术审核人。给定一份招标文件和一个产品版本，逐条核对技术指标，输出带原文出处的响应表、偏差项与补证任务，供人工审批。

## V1 设计文档

| 阅读顺序 | 适用场景 |
| --- | --- |
| [业务流程与边界](docs/02-business-flow.md) | 从招标文件发布到正式导出，明确谁能操作、什么情况需补证、何时必须重审 |
| [数据库设计](docs/01-database.md) | 查看实体关系、表字段、版本快照、事务、索引和并发约束 |
| [接口设计](docs/03-api.md) | 对接项目与材料管理、异步任务、证据、审批和导出，核对请求及错误示例 |

三篇文档共用虚构项目 `42` 的条款 `T-3.2`。可以先看一份缺少事务成功率的检测报告为何不能判为满足，再追踪补证与招标更正分别如何改变结论。

**实现进度**　当前发布的是设计文档。源码工作区已有若依前后端基础工程、登录和权限管理、AI 客户端配置。文中的投标业务表、审查流程和 `/bid/v1` 接口属于拟实现范围。

## 源码工作区启动说明

以下命令在含有 `pom.xml`、`ruoyi-ui/` 和 `compose.yaml` 的完整源码目录中使用。

需要 JDK 17、Node.js 22.12+ 或 24、Docker Compose v2。Maven Wrapper 随仓库提供。首次运行且尚无 `.env` 时，请将 `.env.example` 复制为 `.env`，为 `DB_PASSWORD` 和 `TOKEN_SECRET` 分别填写独立随机值，并在 `ruoyi-ui` 中先运行 `npm ci`。不要提交 `.env`。

在项目根目录打开 PowerShell，确认 Docker 引擎运行后执行以下命令。容器仅用于 MySQL 和 Redis，Java、Node 在本机运行。

```powershell
docker compose up -d --wait
.\mvnw.cmd clean verify
java -jar .\ruoyi-admin\target\ruoyi-admin.jar
```

在另一个终端从根目录启动前端。

```powershell
npm --prefix ruoyi-ui run dev
```

打开 [智标研判](http://127.0.0.1:5173)，本地初始账号为 `admin`，密码为 `admin123`，登录后请在个人中心修改。若依示例账号 `ry` 已停用。前端通过 `/dev-api` 转发至 `127.0.0.1:8080`。后端端口改变时参考 `ruoyi-ui/README.md` 调整代理。

使用 IDEA 时导入根目录 `pom.xml`，选择 JDK 17，启动类为 `com.ruoyi.RuoYiApplication`。工作目录设为仓库根目录，以便加载 `.env`。前端生产构建命令为 `npm --prefix ruoyi-ui run build:prod`。

停止两个终端中的应用后执行 `docker compose stop` 即可停止基础服务。数据库保存在独立的命名卷中，只有首次初始化才会执行 SQL 脚本。初始化后修改 `.env` 不会自动更改已有数据库账号密码。

## 使用现有 MySQL 和 Redis

可以跳过 Compose。为本项目创建独立的 MySQL 8 数据库 `zhibiao`，字符集选 `utf8mb4`。在新库依次执行若依基础表（`sql/ry_20261117.sql`）和 Quartz 表（`sql/quartz.sql`）。脚本包含建表前删除同名表的语句，只用于新库初始化。

在根目录 `.env` 配置 `DB_HOST`、`DB_PORT`、`DB_NAME`、`DB_USER`、`DB_PASSWORD`，以及 `REDIS_HOST`、`REDIS_PORT`、`REDIS_DATABASE`、`REDIS_PASSWORD`。默认地址为本机，默认端口分别为 13306 和 16379。使用已有 Redis 时给项目分配独立实例或独立逻辑库，避免若依的缓存键与其他应用重叠。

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
- **工具调用**。bidChatClient（`ruoyi-bid/src/main/java/com/ruoyi/bid/config/BidAiConfiguration.java`）关闭自动执行，模型提出工具调用时由应用层接收请求。MCP 客户端和自动注册工具默认关闭，尚未接入外部工具或实现审批执行器。
- **Elasticsearch 和 RabbitMQ**。已引入客户端依赖，默认无需启动服务。后续可配置 `ES_URIS`、`RABBITMQ_HOST`、`RABBITMQ_PORT`、`RABBITMQ_USER`、`RABBITMQ_PASSWORD`。两个服务均不在基础 Compose 文件中。接入后设置 `ES_HEALTH_ENABLED=true`、`RABBITMQ_HEALTH_ENABLED=true` 可纳入健康检查。
- **运行状态**。登录后带 Authorization 访问 `GET /actuator/health`，默认不暴露详细信息。日志在 `logs/`。若依 `/profile/` 为公开静态资源，后续保密投标材料应使用私有存储和带权限的下载接口。

## 来源

基于若依 3.9.3 的 [RuoYi-Vue springboot3](https://github.com/yangzongzhuan/RuoYi-Vue/tree/72973e0687b1aa371c942cc7d7727c2f4d5635ce) 与 [RuoYi-Vue3](https://github.com/yangzongzhuan/RuoYi-Vue3/tree/2bdbc4b845194759001237fe0a0472509a057e52) 初始化。保留后端 MIT 许可（`LICENSE`）和前端 MIT 许可（`ruoyi-ui/LICENSE`）。
