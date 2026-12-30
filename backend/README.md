# 平台后端

Java 21 / Spring Boot，默认端口 `8080`。demo 默认监听 `0.0.0.0`，prod 默认监听 `127.0.0.1`；可通过 `SERVER_ADDRESS` 或 `--server.address` 覆盖。启动、Docker 与配置样例见根目录 README。

## 后端测试

在项目根目录运行全部后端测试：

```bash
mvn -f backend/pom.xml test
```

只运行发布、回填异常和重复提交测试：

```bash
mvn -f backend/pom.xml -Dtest=OperationFailureTest test
```

`OperationFailureTest` 通过模拟 Doris 失败、超时和响应丢失，验证发布中途失败不切换生效版本、原请求查回不重新建 Job、同名新 Job 不被误删、并发重复请求只执行一次，以及部分失败只重试失败日期。测试同时检查保存的逐日状态、完整错误和历史尝试。

测试使用隔离的内存 H2 数据库，不连接真实 Doris/MySQL，不读取 demo 文件数据库。发布/管理操作结果未知时保留待确认；回填结果未知时按当前产品规则保持执行中、查询远端状态后再推进，不因超时直接重发 SQL。真实 Doris 的兼容性仍需联调验证。

## 职责

- `PlatformController`：HTTP API。
- `PlatformService`：验证、发布、管理操作、回填与请求去重。
- `PlatformStore`：MySQL/H2 元数据与操作历史持久化。
- `SqlPolicy`：只读解析、调度、标识符与日期参数检查。
- `QueryService`：异步查询、取消、结果缓存与试跑确认。
- `JobRetryService`：后台发现定时失败 Task，延迟自动重跑、结果核对及原调度恢复；不处理回填。
- `JdbcDorisGateway`：prod 的 Doris JDBC 接入。
- `DemoDorisGateway`：本地示例业务库与模拟原生任务。

## API

| 接口 | 用途 |
| --- | --- |
| `GET /api/session` | 模式、示例 SQL、CSRF header/token |
| `GET /api/health` | 存活状态，不代表数据库健康 |
| `GET /api/tables` | 目标表和字段 |
| `GET /api/databases` | 当前只读账号可访问的业务库，包含没有表的库 |
| `GET /api/jobs?reload=true` | Job 列表，重载时核对 Doris |
| `POST /api/jobs/validate` | 验证、保存候选版本并返回凭证 |
| `POST /api/queries` | 普通只读查询或绑定版本的试跑 |
| `GET/DELETE /api/queries/{id}` | 查询结果或取消 |
| `POST /api/jobs/publish` | 绑定成功试跑及用户确认发布 |
| `POST /api/jobs/{id}/actions` | PAUSE / RESUME / DELETE |
| `GET/POST /api/tags` | 标签查询/新增 |
| `PUT/DELETE /api/tags/{id}` | 改名、启停、删除 |
| `GET /api/tags/{id}/jobs` | 标签引用 Job |
| `POST /api/backfills/preview` | 验证模板和分区，预览 SQL |
| `POST /api/backfills` | 确认后回填 |
| `POST /api/demo/backfill-retry-example` | 仅 demo：创建带两个失败日期的可操作重试演示 |
| `GET /api/operations/{id}?reload=true` | 请求状态和步骤；回填向 Doris 重载运行中日期 |
| `POST /api/operations/{id}/retry` | 支持指定单日／多日失败重试；无请求体时重试全部失败日期 |
| `POST /api/operations/{id}/stop` | 停止回填的后续下发，或停止定时 Job 后续自动重跑；已下发任务继续执行 |
| `POST /api/operations/{id}/reconcile` | 核对待确认的 Job 管理/发布结果 |
| `GET /api/runs?reload=true` | 操作历史与 Doris Task 快照；每次读取都会更新未完成回填 |

写请求携带 `/api/session` 返回的 CSRF header/token。发布、管理与回填提交须提供 `requestKey`，同一请求重发应复用原 key。查询结果和回填预览保留 10 分钟，大结果集不持久化。

prod 启动时由 Flyway 执行 `platform-web/src/main/resources/db/migration` 中的版本脚本，已有库请阅读 [MySQL 升級指南](../docs/MySQL升級指南.md)。`platform-web/src/main/resources/demo-schema.sql` 仅为 H2 演示建表，不是 MySQL 升级脚本。

## 回填请求

`POST /api/backfills/preview` 的定义新增可选整数 `batchSize`。`mode=BATCH` 时默认 10，范围 1～100；`mode=DAILY` 时固定为 1。预览返回的 `definition.batchSize` 是实际采用的大小。提交预览 token 后，平台按这个大小分批下发。

停止接口需要 CSRF 凭证，按操作 ID 幂等设置持久化的停止标记，将未下发日期设为 `STOPPED`；已下发日期继续查询 Doris，成功就记为 `SUCCEEDED`。读取或重载不重发已下发 SQL，尚未停止的任务可继续尚未下发的后续批次。查询失败保留原状态并返回 `payload.refreshError`。回填结果不使用 `PENDING_CONFIRMATION`；这个状态仍用于原有发布和管理操作。

新建 MySQL 平台库时，Flyway V1 已包含回填所用的 `STOPPED` 状态。demo 的 H2 枚举在启动时自动升级。具体停止、重试与恢复规则见[功能与实现说明](../docs/功能与实现说明.md)。

## 定时 Job 自动重跑

prod 默认开启，后台每 30 分钟查询当前纳管版本的当日 Task（`Asia/Shanghai`，按 `CreateTime` 过滤），仅 `FAILED` 触发 `TASK_RETRY` 类型操作。最多自动重跑 3 次，每次至少间隔 60 秒；不改变回填的手动重试方式，也不重跑只读查询或试跑。

配置位于 `platform.job-retry`，包含 `enabled`、`max-attempts`、`delay-seconds`、`poll-interval-seconds`。每条记录在请求 JSON 中保存策略、原 Task、原版本 SQL、独立命名的一次性重跑 Job 和各次结果。重启后核对同一个名称，不重发无法确认的创建命令。

`GET /api/runs` 返回重跑操作；`GET /api/operations/{id}?reload=true` 核对重跑状态，`POST /api/operations/{id}/stop` 停止后续重试，需 CSRF 凭证。暂停原调度、跨日保护与停止细节见根目录 README。

发现新失败与推进重试使用独立定时器：`poll-interval-seconds` 默认 1800，首次启动约 5 秒后扫描；已发现的记录每 30 秒按 ID/名称追踪，保留至少 60 秒的重试间隔。结束记录从跟踪集合移除，不再反复查询 Doris；启动时仅恢复已有未完成重跑或仍需恢复原调度的记录。页面历史查询不受当日扫描范围限制。

### 选择回填失败日期重试

向 `POST /api/operations/{id}/retry` 提交 `{"dates":["2026-11-24","2026-11-25"]}`，列表只有一天即单独重试，多天即批量重试。无请求体或 `dates=null` 保留全部失败日期重试；显式空数组、非法日期、非失败日期或不属于该请求的日期返回 400，整次请求不修改尝试记录。仅在原回填无正在执行日期、无冲突操作时接受重试。

每个选中日期使用新 Label，未选择的日期不重发，历史尝试保留。已排队但未执行的日期不会混入失败重试，改为停止；如需执行，重新创建回填。按日重试按日期顺序，批次重试仍采用原每批天数，原有未选中失败日期不会阻断本次选中日期的执行。


### 标签独立保存与回填分区

`PUT /api/jobs/{id}/tags` 接受 `baseVersion`、`tagIds`、`requestKey`。标签保存只写平台库与 `TAG_UPDATE` 操作，不调用 Doris；检查版本、幂等键及停用标签关联规则。历史版本标签快照不变。

回填预览返回 `partitionCreates`（业务日期到建分区 SQL 的映射），此时只读取元数据。确认提交后，批次执行前创建缺失日分区并核对边界，之后执行原有 INSERT OVERWRITE。已有跨日范围、非日粒度自动分区及复合分区不自动转换。

平台持久化时间通过显式 UTC 时间字符串返回；prod MySQL 连接初始化为 UTC，demo H2 同样以 UTC 生成时间。Doris Task 自带的无时区字符串按 FE 系统时区转换，页面按 UTC+8 显示与筛选。


### 正式版本与验证草稿

验证草稿使用 `version_id` 标识，`version_no` 为 NULL；API `Version.number=0` 表示尚无正式版本。验证、试跑、失败发布、独立标签更新不消耗正式版本号。`activate` 在锁定 Job 后以已发布最大号加一，与生效绑定更新一并提交；发布操作记录在成功或远端确认成功后保存实际正式号。旧库字段升级 SQL 见根目录 README。


### 立即执行 API

- `POST /api/jobs/{id}/run-preview`：只读校验当前生效版本，返回 `token`、版本、目标表、带 Label 的完整 `sql` 和过期时间。
- `POST /api/jobs/{id}/run`：接收 `token`、`confirmed: true`、`requestKey`。仅提交服务端预览保存的 SQL，不接受客户端改写 SQL；校验预览所属用户、Job、有效期和生效版本。
- 记录类型为 `MANUAL_RUN`，保存在现有操作表及步骤表中，无需改表。`GET /api/operations/{id}?reload=true` 查询原 Label 的状态；后台每 30 秒追踪未完成的手动执行，页面加载记录也会更新。

使用 Doris 管理账号提交 INSERT，保留完整字段列表。预览及取消不写业务数据，只有二次确认后才执行。并发或重复提交受请求键、预览单次使用和已有未完成操作约束保护。


### 今日概览与批量回填 API

- `GET /api/overview?date=YYYY-MM-DD`：读取该业务日期的最新统计，兼容返回列表但最多一条。
- `POST /api/overview/refresh`：只读采集今日 Doris Task 和目标表分区实际数据状态，覆盖当日统计及明细；后台每小时也会更新，每天仅保留一份最新结果。
- `GET /api/jobs/{id}/backfill-template?version=N`：生成可检查的日期模板，未知条件保留原 SQL，后续预览会要求正确的日期参数。
- `POST /api/backfills/batch-preview`：接收 `{jobs: [Backfill, ...]}`，返回所有可预览 SQL 和逐 Job issues；有任何 issue 时不可提交。
- `POST /api/backfills/batch`：接收 `token`、`confirmed`、`requestKey`。先事务性创建批次主记录和所有子请求，再排队执行，返回子请求列表。主类型 `BACKFILL_BATCH` 表示已接收批次，子类型 `BACKFILL` 保存实际执行结果。

每日统计使用表 `daily_overview_snapshot`，业务日期唯一；Flyway V1 定义日期唯一索引；demo 初始化会自动建表。所有产出数据探测只使用只读账号，当前日分区实际有行才算有数，空分区、缺少分区、查询失败分别保留其真实状态。


`POST /api/jobs/{id}/actions` 的 DELETE 同时支持未发布草稿；草稿删除操作带 `draftOnly: true`，仅事务性写平台 DELETE 操作记录。草稿不可暂停、恢复；未完成发布会阻止删除。已发布 Job 仍走原有 Doris DROP 流程。两种删除均保留历史配置，需完整名称确认且支持请求键幂等。

页面分页入口为 `BrowseController`；单 Job 配置与版本历史分开读取。`ReadIndexes` 分批补齐旧 Task 时间列。prod 表和索引由 Flyway 管理，H2 保留启动兼容处理。升级权限与维护窗口要求见根目录 README。
