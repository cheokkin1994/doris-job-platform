# Doris Job 研发及管理平台

Java 21 + Spring Boot + Vue 3。前端构建后打包进同一个 JAR，支持 Docker 或直接 Java 启动。`prototype/doris-job-console.html` 独立保留，不作为构建输出。

## 目录

```text
backend/          后端 API、持久化、Doris JDBC 和测试
frontend/         正式 Vue 页面和浏览器测试
config/           外部配置示例
mysql/init.sql    新建平台库的单一初始化脚本
prototype/        原 HTML 原型，不修改
docs/            PRD 和平台后端系统设计
Dockerfile        前后端构建与运行镜像
compose.yml       应用容器
compose.test.yml  可选 MySQL 测试容器
```

## 模式与数据保存

| 模式 | Doris | 平台数据 | 用途 |
| --- | --- | --- | --- |
| `demo`（默认） | 不连接，使用本地示例业务库 | 文件 H2 | 无数据库时查看页面、验证交互 |
| `prod` | 配置中的 Doris | 配置中的 MySQL | Docker 联调或实际部署 |

`prod` 表示使用真实数据库连接，连接测试容器还是正式服务器取决于地址。

- 从 `backend/` 启动时，Job、版本、标签和操作记录保存在 `backend/data/platform.mv.db`，重启后保留。
- demo 查询源表在内存里，每次启动重新生成；查询在示例 H2 库实际执行，不运行真正的定时调度。仅对示例的 `DATE_SUB(CURRENT_DATE(), INTERVAL n DAY)` 做兼容转换，不能替代 Doris 语法验收。
- Docker 文件数据库位于 `/app/data`，挂载 `platform-data` 持久化卷。更新应用不需要删除卷。
- prod 不自动初始化数据库。在独立的新平台库执行 `mysql/init.sql`，不要对同步业务库执行。`CREATE TABLE IF NOT EXISTS` 不升级既有旧表。

## 配置样例与 Git 忽略

从项目根目录复制：

```bash
cp .env.example .env
cp config/application.example.yml config/application.yml
```

可以直接在 `config/application.yml` 填写真实连接参数，也可保留 `${变量名:默认值}`，在 `.env` 填写变量，由 Docker Compose 传入容器。**直接 Java 启动不自动读取 `.env`**，应使用外部 YAML 或进程环境变量。

| YAML 配置 / 环境变量 | 用途 |
| --- | --- |
| `SPRING_PROFILES_ACTIVE` | `demo` / `prod` |
| `spring.datasource.url` / `MYSQL_JDBC_URL` | 平台 MySQL，连接 `doris_job_platform` |
| `spring.datasource.username/password` / `MYSQL_USERNAME/PASSWORD` | 平台库账号 |
| `platform.doris.url` / `DORIS_JDBC_URL` | Doris FE JDBC 查询地址，通常 9030 |
| `platform.doris.username/password` / `DORIS_USERNAME/PASSWORD` | Job 管理、回填写入账号 |
| `platform.doris.read-username/read-password` / `DORIS_READ_USERNAME/PASSWORD` | prod 必填，需实际只读权限 |
| `platform.doris.test-database-suffix` | 测试库后缀，默认 `_test` |
| `platform.query-timeout-seconds` | SQL 超时，默认 30 秒 |
| `platform.query-max-rows` | 返回上限，默认 1000 行 |
| `platform.max-backfill-days` | 日期上限，默认 366 天 |
| `platform.job-retry.enabled` / `JOB_RETRY_ENABLED` | 定时 Job 自动重跑开关，默认 true；只在 prod 工作 |
| `platform.job-retry.max-attempts` / `JOB_RETRY_MAX_ATTEMPTS` | 最多重跑次数，默认 3，不含首次执行；0 关闭 |
| `platform.job-retry.delay-seconds` / `JOB_RETRY_DELAY_SECONDS` | 每次重跑前等待秒数，默认 60 |
| `platform.job-retry.poll-interval-seconds` / `JOB_RETRY_POLL_INTERVAL_SECONDS` | 当日 Task 发现间隔，默认 1800 秒（30 分钟） |
| `PLATFORM_USERNAME/PASSWORD` | 页面/API 登录账号；prod 密码至少 12 位，demo 配置非空密码后也启用 平台登录页验证 |

Docker 中 `localhost` 指容器自己。宿主机数据库用 `host.docker.internal`，同一 Compose 网络使用服务名，例如 `mysql:3306`。修改配置后重新创建应用容器即可，不需要重建镜像。

Git 忽略真实 `.env`、`config/application.yml`、本地配置、H2 数据库、依赖、构建产物、测试截图、日志、备份和私钥。**提交配置样例、源码、锁文件、Docker 文件和 `mysql/init.sql`。** 不要在已跟踪的 `application*.yml` 或示例文件里填写真实密码；ignore 无法隐藏已提交过的密钥。

prod 的目标表清单通过 Doris 只读账号执行 `SHOW DATABASES` 自动发现数据库，再读取各库的表与字段，无需配置库名列表。系统库 `information_schema`、`mysql`、`__internal_schema` 不作为目标表来源；可见范围由 Doris 账号权限决定。

Doris 账号分工：SQL 查询页面、版本试跑和 `EXPLAIN SELECT` 使用 `DORIS_READ_USERNAME/PASSWORD`，连接或查询失败直接返回错误，不回退到管理账号。Job 管理、回填写入、写入计划验证（`EXPLAIN INSERT`）及 Job/Task/Load 状态核对使用 `DORIS_USERNAME/PASSWORD`。只读账号的实际权限需在 Doris 侧配置；prod 缺少只读账号时拒绝启动，平台登录账号与这两组数据库账号无关。

## Docker 启动

需要 Docker Compose v2。项目根目录执行：

```bash
docker compose up -d --build
docker compose logs -f platform
```

默认 demo，访问 http://localhost:8080。`.env` 中的 `APP_PORT`、`APP_BIND_ADDRESS` 控制宿主机端口和绑定地址。Docker 默认仍只映射到宿主机回环地址；如需局域网访问，将 `APP_BIND_ADDRESS=0.0.0.0` 后重新创建容器。

连接已有 Doris/MySQL：设置 `SPRING_PROFILES_ACTIVE=prod`，填写数据库参数及平台登录密码，然后：

```bash
docker compose up -d --force-recreate platform
```

若想附带空 MySQL 测试实例，填写 `MYSQL_ROOT_PASSWORD`、`MYSQL_PASSWORD`、`PLATFORM_PASSWORD` 及 Doris 账号后：

```bash
docker compose -f compose.yml -f compose.test.yml up -d --build
```

MySQL 测试端口为宿主机 `3307`，应用内部连接 `mysql:3306`。首次创建空数据卷时自动执行同一份 `mysql/init.sql`。Doris 需自行准备，地址从配置读取；本项目不自动安装 Doris，也不自动创建业务表。

## 手动构建与 Java 启动

需要 Java 21+、Maven 3.9+、Node.js 22.12+。在项目根目录分别执行：

```bash
npm --prefix frontend ci
npm --prefix frontend run build
mvn -f backend/pom.xml clean package
```

生成已含前端的 `backend/target/app.jar`。demo 启动：

```bash
cd backend
java -jar target/app.jar
```

手动启动的 demo 默认监听 `0.0.0.0`（所有 IPv4 网卡），同一局域网可通过 `http://电脑的局域网IP:8080` 访问。demo 未配置密码时无登录验证；配置非空的 `platform.auth.password` 或 `PLATFORM_PASSWORD` 后，页面与 API 均要求 平台登录页验证。可用 `--server.address=127.0.0.1` 限制为本机访问；指定其他端口时，访问地址相应更改。修改源码配置后需重新打包并重启 JAR，也可直接用启动参数 `--server.address=0.0.0.0` 覆盖旧 JAR 的监听配置。

demo 使用外部配置中的登录密码时，在 `backend/` 执行 `java -jar target/app.jar --spring.config.additional-location=file:../config/`。修改密码后需重启；Docker 使用 `.env`，修改后需重新创建容器。

prod 启动，先填好外部 YAML，以下路径相对于 `backend/`：

```bash
java -jar target/app.jar --spring.profiles.active=prod --spring.config.additional-location=file:../config/
```

开发时后端在 `backend/` 执行 `mvn spring-boot:run`，前端在 `frontend/` 执行 `npm run dev`。前端 http://127.0.0.1:5173 将 `/api` 代理到后端 8080。

## 使用 systemd 部署（Linux）

适用于使用 systemd 的 Linux 服务器。先按上面的构建步骤生成 `backend/target/app.jar`；服务器只需安装 Java 21+，不需要安装 Node.js 和 Maven。以下安装命令在服务器的项目根目录执行，需要 sudo 权限。

### 1. 准备账号、JAR 和配置

```bash
java -version
command -v java
sudo useradd --system --user-group --home-dir /var/lib/doris-job-platform --shell /usr/sbin/nologin doris-platform
sudo install -d -o root -g root -m 755 /opt/doris-job-platform
sudo install -d -o root -g doris-platform -m 750 /etc/doris-job-platform
sudo install -d -o doris-platform -g doris-platform -m 750 /var/lib/doris-job-platform
sudo install -o root -g root -m 644 backend/target/app.jar /opt/doris-job-platform/app.jar
sudo install -o root -g doris-platform -m 640 config/application.example.yml /etc/doris-job-platform/application.yml
sudoedit /etc/doris-job-platform/application.yml
```

账号已存在时跳过 `useradd`。确认本机的 `nologin` 路径，部分发行版使用 `/sbin/nologin`。

在外部 YAML 中填写实际 MySQL 和 Doris 地址、管理账号、独立只读账号，以及 `platform.auth.username/password`。示例中的 `host.docker.internal` 是 Docker 场景地址，直接部署到 Linux 时应改成服务器实际可访问的地址。prod 登录密码至少 12 位；先在新建的平台 MySQL 库执行 `mysql/init.sql`，再启动服务。

### 2. 设置运行模式和端口

创建环境文件：

```bash
sudo install -o root -g root -m 600 /dev/null /etc/doris-job-platform/platform.env
sudoedit /etc/doris-job-platform/platform.env
```

写入以下内容，端口按需修改：

```dotenv
SPRING_PROFILES_ACTIVE=prod
SERVER_ADDRESS=0.0.0.0
SERVER_PORT=8080
```

systemd 通过下面的 `EnvironmentFile` 读取这个文件，不会自动读取项目根目录的 `.env`。环境文件每行使用 `名称=值`，不要写 `export`。密码可填写在外部 YAML 中，也可在这个环境文件里设置 `PLATFORM_USERNAME` 和 `PLATFORM_PASSWORD`。

若只部署 demo，将模式改为 `SPRING_PROFILES_ACTIVE=demo`，并添加 `PLATFORM_USERNAME=developer`、`PLATFORM_PASSWORD=developer`，即可使用当前 demo 账号密码登录。复制的示例 YAML 只在 prod 下生效，demo 的登录参数需通过环境文件提供。demo 的 H2 数据会保存在 `/var/lib/doris-job-platform/data/`；如需保留原有 demo 数据，先停止旧实例，再将原 `backend/data/` 复制到此目录，并将其所有者设为 `doris-platform:doris-platform`。

### 3. 创建服务并启动

用 `sudoedit /etc/systemd/system/doris-job-platform.service` 创建文件：

```ini
[Unit]
Description=Doris Job Platform
Wants=network-online.target
After=network-online.target

[Service]
Type=simple
User=doris-platform
Group=doris-platform
WorkingDirectory=/var/lib/doris-job-platform
EnvironmentFile=/etc/doris-job-platform/platform.env
ExecStart=/usr/bin/java -jar /opt/doris-job-platform/app.jar --spring.config.additional-location=file:/etc/doris-job-platform/
Restart=on-failure
RestartSec=5
TimeoutStopSec=60
UMask=0027
StandardOutput=journal
StandardError=journal

[Install]
WantedBy=multi-user.target
```

将 `ExecStart` 中的 `/usr/bin/java` 替换为服务器上 Java 21+ 的实际绝对路径。Java 直接在前台运行，由 systemd 管理，不要添加 `nohup` 或 `&`。工作目录固定在 `/var/lib/doris-job-platform`，避免相对路径的数据文件随启动位置变化。相关选项见官方 [systemd.service](https://www.freedesktop.org/software/systemd/man/252/systemd.service.html) 和 [systemd.exec](https://www.freedesktop.org/software/systemd/man/250/systemd.exec.html)。

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now doris-job-platform
sudo systemctl status doris-job-platform --no-pager
sudo journalctl -u doris-job-platform -n 100 --no-pager
curl --fail http://127.0.0.1:8080/api/health
```

访问 `http://服务器IP:8080`，按浏览器弹窗输入平台帐密；端口须与环境文件一致。若只需本机访问或通过同机反向代理访问，可设置 `SERVER_ADDRESS=127.0.0.1`。`/api/health` 仅表示进程存活，真实数据库连接是否正常需结合页面操作和日志确认。

### 4. 日常操作和更新

```bash
sudo journalctl -u doris-job-platform -f
sudo systemctl restart doris-job-platform
sudo systemctl stop doris-job-platform
```

更新 JAR 时，先重新构建，再在服务器的项目根目录执行：

```bash
sudo systemctl stop doris-job-platform
sudo cp /opt/doris-job-platform/app.jar /opt/doris-job-platform/app.jar.bak
sudo install -o root -g root -m 644 backend/target/app.jar /opt/doris-job-platform/app.jar
sudo systemctl start doris-job-platform
sudo systemctl status doris-job-platform --no-pager
```

修改 YAML 或环境文件后执行 `systemctl restart`；修改 `.service` 文件后先执行 `systemctl daemon-reload`，再重启。更新 JAR 不需要删除数据目录；仅保留一个平台实例连接同一平台库。停机前先确认没有正在执行的发布或回填操作，中断后需核对远端执行结果。

## 定时 Job 失败自动重跑

仅对平台纳管的当前发布版本的 Doris 定时 Job 生效（AT / EVERY）；回填失败仍在回填记录手动处理，SQL 查询和试跑也不自动重跑。

- prod 后台每 30 分钟扫描一次当前纳管版本的当日 Task，按 `Asia/Shanghai` 的当天 00:00 到次日 00:00 过滤 `CreateTime`；过滤条件放在查询 Doris 的 SQL 中，减少返回平台的数据。启动约 5 秒后进行首次扫描，后续按 30 分钟间隔运行，不依赖页面是否打开。只处理最新一次明确返回 `FAILED` 的 Task；成功、取消、仍在执行或状态查询失败都不会触发重跑。旧版本及已被更新 Task 取代的失败记录不会补跑。
- **发现失败后最多重跑 3 次，每次至少间隔 1 分钟**，不包含原始执行。已经发现的重跑记录由独立的 30 秒定时器追踪，不再遍历全部原定时 Job；跨日仍未结束的重跑按其已保存的 ID/名称核对到结束。成功立即停止重试，结束记录不再反复查询 Doris；3 次都失败后保留失败记录。30 分钟是发现新失败的间隔，不会让已排队重试也等待 30 分钟。
- 平台保存失败 Task、原版本 SQL、重试预算与每次的原始结果，再使用 `CREATE JOB ... ON SCHEDULE AT CURRENT_TIMESTAMP DO INSERT ...` 创建一次性重跑 Job。每次使用独立且持久化的名称，并向 Doris 查询它的 Task 结果。原始 Task 的失败历史保留，重跑成功单独显示。
- 检测到失败后，平台临时暂停原周期 Job，等待期间及重跑期间保持暂停，避免新的排程与重跑同时写入。重跑结束或停止后恢复平台临时暂停的原调度；原来已由用户暂停的 Job 不会被自动恢复。暂停期间不会补发错过的周期；如遇恢复失败，运行记录显示错误，可重载后再次核对。
- 在「运行记录」选择「Job 重跑」，展开查看原 Task ID、每次重跑 SQL、Doris Job ID、结果及下次重试时间；可点击「停止自动重跑」，取消尚未下发的重试。已经提交的 Job 继续按 Doris 的结果更新。
- 重跑意图先持久化，再发送命令。连接中断或服务重启后只查询已经记录的 Job 名称，不重复创建；不能查到时保持运行中并显示说明，可停止后人工核查。同一原 Task 只建立一条重跑记录，重复加载不会增加重试预算。
- SQL 中存在 `CURRENT_DATE`、`NOW` 等相对时间表达式时，不跨业务日自动补跑，避免算到另一天；转为停止并提示手动回填。Doris 的 Task 保留数量、已完成 Job 的清理周期也会影响历史结果查询。

默认配置：

```yaml
platform:
  job-retry:
    enabled: true
    max-attempts: 3
    delay-seconds: 60
    poll-interval-seconds: 1800
```

Docker 可在 `.env` 设置对应的 `JOB_RETRY_*` 变量，修改后重新创建容器；直接 Java / systemd 部署使用进程环境变量或外部 YAML，修改后重启。设置 `enabled: false` 或 `max-attempts: 0` 可关闭后续自动重跑，已提交的重跑仍核对结果并尝试恢复原调度。策略保存在每条重跑记录中，原有记录保留其次数与间隔。demo 不自动制造定时失败或重跑任务。

上述扫描频率只控制后台发现新失败；页面手动重载、记录页已有未完成任务的状态更新仍按原规则按需查询。日期条件限制返回数据量，Doris 内部是否提前过滤取决于其实现。

重跑使用 Doris 管理账号，不使用只读查询账号。实现采用官方 [一次性 Job 调度](https://doris.apache.org/docs/4.x/admin-manual/workload-management/job-scheduler/) 与 [Task 结果查询](https://doris.apache.org/docs/4.x/sql-manual/sql-functions/table-valued-functions/tasks/)。记录保存在现有 `operation_request` 请求 JSON 中，本功能不需要新增数据库表或列；平台仍按单实例运行。

## 历史回填：分批、停止与状态更新

定时 Job 使用 `INSERT INTO`；历史回填使用 `INSERT OVERWRITE TABLE ... PARTITION (...)`，按所选业务日期整体替换对应的现有分区。页面只需填写带日期参数的 SELECT，预览展示平台生成的完整覆盖 SQL，确认后才执行。回填结果中不再出现的旧记录也会从被覆盖分区移除。

- **逐日回填**：按业务日期从早到晚执行，每次只下发一天；前一天成功后才继续。某天失败则暂停后续日期，可在回填记录选择失败日期重试；原未下发日期不会随失败重试自动执行，需重新创建回填请求。
- **批次回填**：在页面填写「每批天数」，支持 1～100，默认 10。例如 25 天、每批 10 天，会分成 10、10、5 三批。每个业务日仍有独立的 SQL、Label 和结果；每批使用 JDBC `addBatch/executeBatch` 下发，不使用 UNION ALL，不保证整批原子性，也不承诺批内完成顺序。前一批返回后再下发下一批；若仍有未返回结果，先查询 Doris，当前批全部结束后才继续后续批次。
- **停止整个任务**：在回填记录点击「停止后续下发」，按日和分批均适用。停止标记会持久化，尚未下发的所有日期改为「已停止」，当前已交给 JDBC 的批次继续执行并记录真实结果。停止不回滚已成功的日期，也不取消已经下发给 Doris 的 SQL；再次点击停止不会重新执行任何 SQL。
- **自动更新**：每次加载回填记录都会查询尚未完成日期的 Doris 状态；页面有未完成任务时自动刷新。展开「日期明细与完整执行日志」后，也可点击「重载」。查询成功即更新为成功，Doris 返回失败则更新为失败；仍在执行或尚未查到记录时保留「运行中」并显示说明。回填不再使用「待确认」状态。
- **查询失败**：Doris 不可达或查询失败时保留已有结果并显示「状态更新失败」，不会把连接错误当成业务失败。重载不重发已经下发的 SQL；尚未停止的任务在当前批次结果全部返回后，可继续原计划中未下发的批次。
- **汇总与重试**：仍有执行中的日期时，整条记录显示「运行中」；结束后成功与失败并存统一显示「失败」，在明细查看各日期的实际结果。存在被停止的日期时显示「已停止」，展开可查看成功、失败和停止的数量。每个失败日期提供「重试这一天」；也可勾选多个失败日期后点击「批量重试」，或点击「重试全部失败日期」。只有选中的失败日期会生成新 Label、增加尝试次数，未选中的失败日期、成功日期和已停止日期均不重发。可按日期／状态筛选后选择当前筛选下的失败日期。原未下发日期在发起失败重试时标为已停止；若要执行这些日期，请重新创建回填请求。仍有日期执行中时暂不可发起新一轮重试，避免重叠写入。
- **重启恢复**：服务重启后，不自动重发任何写入。原未下发日期标为「已停止」，已下发且未结束的日期继续在加载记录时向 Doris 查询。平台为回填临时暂停的调度，在已下发日期全部结束后尝试恢复，恢复失败会在记录中提示。

prod 按目标库及每个日期的 Label 执行 `SHOW LOAD FROM 库名 WHERE LABEL = '标签'` 查询；`FINISHED` 对应成功，`CANCELLED` 对应失败，其余或无记录保持运行中。管理账号需要查询对应库导入状态的权限。Doris 的记录保留周期、版本对 INSERT OVERWRITE Label 的支持及真实环境联调会影响是否能查到历史结果；demo 使用本地模拟执行结果。参见官方 [SHOW LOAD](https://doris.apache.org/docs/4.x/sql-manual/sql-statements/data-modification/load-and-export/SHOW-LOAD/)。

### 在 demo 中体验失败重试

进入「执行记录」，找到「回填失败重试演示」。demo 启动时会在没有未完成操作的情况下准备一条可操作记录，日期明细默认展开，包含两个失败日期；每一天可点击「重试这一天」，也可勾选后点击「批量重试」，或使用「重试全部失败日期」。这些重试在本地 H2 示例表实际执行，不连接 Doris。

如演示已经全部重试成功，可点击执行记录顶部的「创建失败重试演示」生成新记录。旧的「示例数据：回填失败」仍是静态日志展示，不提供执行按钮；请使用带有「可操作的本地演示」说明的新记录。

### 已有平台库升级

新建 MySQL 平台库仍执行 `mysql/init.sql`。已有库请先停止平台，再执行本次新增的状态扩展脚本，随后启动新 JAR：

```bash
mysql -h MYSQL_HOST -u MYSQL_USERNAME -p doris_job_platform < mysql/migrations/001_backfill_stop.sql
```

脚本只扩展 `operation_request`、`backfill_attempt` 的状态枚举，加入 `STOPPED`，不清除已有数据；请在平台库执行。demo 的 H2 状态枚举在启动时自动升级。`batchSize` 和停止标记保存在请求 JSON 中，不需要额外新增字段。

## 已实现

- Job 列表、模板/完整 SQL、AT/EVERY 调度、暂停/恢复/确认删除；定时失败 Task 自动重跑 3 次、每次间隔 1 分钟，记录与停止控制。
- 后端验证、异步只读查询、取消、行数/超时限制；发布绑定当前版本的成功试跑结果。
- 版本发布、备注、历史配置回滚为新版本；标签增删改、启停、多选、引用弹窗。
- 按 Job/版本/环境/日期回填，SQL 预览、逐日执行、自定义每批天数、停止整个任务的后续下发、Doris 状态重载与失败日期重试。
- 发布和执行记录筛选、完整 SQL/原始错误、默认失败示例及平台记录持久化。
- 使用配置的一个共享研发账号，启用登录时通过平台登录页验证（API 兼容 HTTP Basic）；写请求使用 CSRF 校验，没有查看者角色。prod 强制配置密码，demo 配置非空密码后也启用登录。

## 当前接入边界

- 首个开发版本，真实 Doris 4.1.5/MySQL 仍需联调，demo 测试不能替代真实环境验收。
- 管理平台创建的 Job，尚未自动导入外部创建的 Job。查询账号需具实际只读权限，管理账号需具 Doris 对应权限。
- 回填支持单列日期、一个业务日对应一个独立范围分区；日分区缺失时，预览展示建分区 SQL，确认提交后自动创建并核对实际边界。支持单列 DATE / DATETIME 日范围表及按天自动分区表，不自动拆分已有月分区、小时分区或复合分区。测试表须预先准备，自动建测试表和换表发布尚未实现。
- 批次按配置的每批天数使用 JDBC `addBatch/executeBatch` 下发，各业务日独立 SQL/Label，不使用 UNION ALL，不保证整批原子性。停止仅拦截未下发的后续批次，当前批次继续执行。
- 替换旧 Job 后新建失败，或远端结果未知，保留待确认并阻止冲突操作；“确认远端结果”只核对已有结果，不重新执行写入。当前不自动补偿重建旧 Job。
- 回填通过 Label 查询 Doris 的导入结果，查不到记录时保持运行中，不猜测成功或失败；不自动重发结果尚未返回的日期。重启后停止未下发日期，不自动续跑写入。
- 单实例运行；平台之外的同时写入需要自行协调。

## 验证

```bash
mvn -f backend/pom.xml test
npm --prefix frontend run build
```

浏览器测试先启动 demo 后端 8080 和前端 5173，再在 `frontend/` 执行：

```bash
npx playwright install chromium
npm run test:e2e
```

测试会创建演示数据，请使用 demo 实例。接口说明见 `backend/README.md`。


## 记录分类、时间与任务标签

- 发布记录：版本发布及历史版本回滚；回滚仍生成新版本，保留来源版本说明。
- 运行记录：仅 Job Task 与失败自动重跑。
- 回填记录：回填进度、分日期结果、完整错误、停止与失败日期重试。
- 操作记录：暂停、恢复、删除调度与任务标签修改。删除指删除 Doris Job 调度，不删除业务表、业务数据或平台历史版本。
- 上述记录按发生时间倒序展示；页面统一 UTC+8，支持开始/结束时间筛选，精确到分钟，结束分钟包含其全部秒数。平台数据库时间以 UTC 保存并返回显式时区；Doris Task 时间按 FE `system_time_zone` 转换，保留原始时间字段。
- 新增 Job 的业务日期字段默认为 `dt`；回填沿用来源版本配置，已有 `biz_date` 等自定义字段不被改写。
- 已有 Job 可在编辑页点击“保存任务标签”，调用 `PUT /api/jobs/{id}/tags`，仅更新 MySQL 当前关联并写操作记录，不创建版本、不验证 SQL、不调用 Doris。发布时仍保存当时标签快照；独立标签修改不改写历史快照。

## 发布与 Doris 的交互

1. 验证：校验配置与 SQL，向 Doris 查询目标结构并执行 EXPLAIN；验证结果和候选版本保存在 MySQL。
2. 试跑：只读账号执行计算 SELECT，展示结果，用户确认后才能发布。
3. 首次发布：管理账号执行 CREATE JOB，查询确认远端 Job，再在 MySQL 激活版本。
4. 编辑/回滚发布：保存旧 Task 快照；旧 Job 正在运行时先 PAUSE；查询确认没有运行中的 Task 后 DROP 旧 Job，再 CREATE 新 Job，查询确认后激活新版本。若还有运行中的 Task，本次发布停止，需结束后重试。
5. 超时或新建失败时保留实际状态和错误；旧调度已删除而新调度结果不确定时，先确认远端结果，不自动重复创建。回滚采用相同发布流程，只是配置来自历史版本。

回填预览不会创建分区；确认提交后，平台在每批覆盖前执行必要的 ADD PARTITION IF NOT EXISTS，并重新核对真实日范围。建分区语句记录在操作步骤中，失败原因进入回填日期日志；预览已展示的建分区 SQL 也保存在回填请求中。


## 正式版本号：仅发布成功时递增

验证和试跑只创建验证草稿，不分配正式版本号；发布失败、重复提交及独立标签保存不会占号。Doris Job 创建并核实成功后，平台在激活版本的同一事务中，按该 Job 已发布的最大版本号加一。超时后确认成功也只分配一次；回滚成功发布同样生成下一个正式版本。

已有发布历史不重编号。例如已发布 v1、v2、v5，升级后下一次成功发布为 v6。验证草稿的 `version_no` 为 NULL（API 的 `number=0` 表示草稿），通过独立的 `version_id` 绑定验证及试跑结果。

旧 MySQL 库升级时，先停止管理服务并确认没有未完成的平台操作，再对平台库执行一次：

```sql
ALTER TABLE job_version
    MODIFY COLUMN version_no INT UNSIGNED NULL
    COMMENT '发布成功后分配，验证草稿为空';
UPDATE job_version SET version_no = NULL WHERE published_at IS NULL;
```

只清除未发布草稿占用的版本号，保留草稿内容、试跑关联、历史发布号和 Doris 绑定。新库直接使用更新后的 `mysql/init.sql`。demo 启动时会调整 H2 对应字段，不需要手动执行 MySQL 语句。


## Job 立即执行

在 Job 管理点击“立即执行”，弹窗展示当前生效版本、目标表和完整 INSERT SQL（带独立 Label）。此时只读取配置并 EXPLAIN，不提交写入；核对 SQL、勾选确认后，再点击“确认执行”才提交。取消或返回不会执行。未发布、已删除的任务不能立即执行；预览有效期为 10 分钟，生效版本发生变化后必须重新预览。

立即执行直接使用已发布版本的 INSERT SQL，不创建新 Job、不增加版本、不修改原调度配置。若原 Job 正在执行 Task，则拒绝本次写入；原调度为运行状态时会临时暂停，并在手动执行结果确认后恢复。原本已暂停的 Job 保持暂停。CURRENT_DATE / NOW 等表达式按实际执行时间计算。

在“运行记录”按类型“立即执行”查询请求、来源版本、完整 SQL、Label、状态和 Doris 错误码 / SQLState。提交超时后保留运行中并按 Label 查询结果，不自动重发 SQL；仍未确认时保持临时暂停，避免重叠写入。结果确认后恢复失败会在记录中提示，可加载执行结果再次核对。

同一请求键重复提交只执行一次；同一个预览不能通过更换请求键再次提交。服务重启后，只查询已标记提交的请求，不自动重发；未提交请求会结束并要求重新确认。


## 本日概览与每日统计

“本日概览”分别展示未删除 Job 总数、已发布 Job 数、今日成功 Job 数、去重目标表数及今日分区有数的表数。成功按 Job 去重，包含定时 Task、立即执行、自动重跑，排除回填、发布及管理操作；以 UTC+8 的成功完成日期为准。成功率以当前已发布且未删除的 Job 为分母。

目标表按当前已发布 Job 的完整表名去重。先识别所选业务日期字段对应的今日独立日分区，再使用只读账号执行 `SELECT 1 FROM 表 PARTITION (...) LIMIT 1` 检查实际是否有行；不使用可能延迟的 RowCount 估计，不将空分区算作产出。表有数率以去重目标表数为分母。缺少分区按无数据统计，查询失败或不支持的分区结构显示“未能确认”，不误报有数据；页面单独显示无法确认的数量。最新分区字段来自 Doris 元数据，可能为空分区，独立于今日分区实际有数的判断。

统计保存在平台 MySQL 的 `daily_overview_snapshot`，每小时自动采集一次，首次后台采集在启动约 1 分钟后；页面也可手动更新本日统计。每个业务日期只保留最新结果，再次采集覆盖当天汇总和明细；可按业务日期查看各日最后一次统计，不再选择快照时间。升级时自动清理同一天的旧快照及其明细，仅保留最后一次结果。统计记录的是采集时实际观察到的状态，表内数据可能来自回填或其他写入，因此表有数据不能证明某次 Job 成功。模板为 DATE / DATETIME 单列独立日范围分区的目标表。

已有平台库增加一次以下表即可，无需重建原有表；新库已包含在 `mysql/init.sql`：

```sql
CREATE TABLE IF NOT EXISTS daily_overview_snapshot (
    snapshot_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    business_date DATE NOT NULL,
    captured_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    snapshot_json JSON NOT NULL,
    PRIMARY KEY (snapshot_id),
    UNIQUE KEY uq_daily_overview_date (business_date)
) ENGINE=InnoDB;
```

## 多 Job 回填

历史回填页面支持按 Job 名称、目标表和标签筛选，多选并一键全选当前筛选结果；清空筛选即可全选所有可回填 Job。筛选不会取消已选 Job。“回填记录”和“本日概览”的“批量回填今日”入口默认全选当前已发布且未删除的 Job，并将起止业务日期设为今天。每次最多 50 个 Job、10000 个 Job 日期组合；每个 Job 的日期跨度沿用平台原有上限。

各 Job 独立使用自己的生效版本、目标表和业务日期字段。平台仅为识别到的日期字段等值条件生成 `${dt}` 模板，支持 CURRENT_DATE / CURDATE 和前一天 DATE_SUB，支持 UNION 分支；不会盲目替换字符串或其他 NOW 表达式。可逐个检查、修改模板和来源版本，不能自动识别时需手动填写日期参数。正式环境仍要求当前生效版本。预览日期可输入搜索，适用于较长日期范围。

先预览所有 Job：任意一个验证失败，整批不提交。全部通过并确认目标表、完整 SQL 和覆盖范围后，平台在同一个数据库事务中创建各 Job 的回填请求，再按 Job 顺序执行；创建请求时若某个 Job 有冲突或版本变化，整批请求回滚，不提前执行其他 Job。实际 SQL 执行仍为每个 Job、每个日期独立结果，不保证跨 Job 原子性。

请求使用统一批次 ID，回填记录可查看各 Job 明细、完整错误和失败日期重试。重复提交同一请求键返回原批次，不重复下发 SQL；服务重启后也可查回原批次。日期覆盖与建分区、停止及失败重试沿用原有规则。批量回填不会修改 Job SQL、调度或版本，也不计入“今日成功 Job”。


## 草稿 Job 与删除

只验证、未成功发布的 Job 显示“发布状态：未发布（草稿）”，尚无生效版本，也没有创建对应的 Doris 调度。草稿卡片提供“删除草稿”入口，输入完整 Job 名称确认后，仅在平台标记删除并记录操作，不调用 Doris，不删除业务表或数据；历史草稿配置保留。

已有未确认发布或其他未完成操作时，不能直接删除草稿，须先核对远端结果。已发布 Job 的删除仍删除对应的 Doris 调度。Job 列表默认显示未删除任务，可用“已删除”或“全部（含已删除）”筛选查看历史记录。

测试环境回填：写入原库名加配置后缀的同名表（默认 `_test`）。测试库或表缺失时，预览展示 `CREATE DATABASE IF NOT EXISTS` 和 `CREATE TABLE IF NOT EXISTS … LIKE …`，确认提交后才执行，仅复制结构，不复制数据；已有测试表复用，不自动替换。正式表继续作为查询来源。建表失败或结构不兼容时停止该 Job 的回填并记录错误。需为管理账号配置建库、建表权限，并让只读账号能够读取测试库元数据；测试后缀不得为空。

## 列表分页与状态采集

页面列表使用 `/api/browse` 接口在数据库中筛选、计数和分页，默认每页 20 条，最多 100 条。Job 卡片只返回当前配置摘要和批量查询的标签；编辑、原生 SQL、版本详情和操作完整日志按需读取。运行、发布、回填和操作记录分别查询，不再由页面合并全部历史。旧接口保留兼容用途，不作为页面默认加载路径。

回填选择器支持分页和“全选匹配任务”，选择跨页保留；单批最多 50 个 Job，超过时要求缩小筛选范围，不会静默截断。回填日期明细独立分页，按状态、日期在数据库筛选；预览只返回日期索引和首个 SQL，切换日期时读取对应 SQL。

本日概览每小时采集，手动采集保留。采集以每批 100 个 Job 的必要元数据推进，不读取历史 SQL；成功统计只读取本日 Task 和立即执行/重跑操作。每日只保存一份最新统计，明细独立分页；旧 JSON 结果首次查看时转换对应结果的明细，不批量读入全部历史数据。

后台重跑提交后，5 分钟内不查询该尝试的远端状态；到期后核对，仍未结束时再间隔 5 分钟。下次检查时间写入操作载荷，页面刷新和重启不绕过这个间隔。原来的失败发现周期、最多尝试次数和两次下发之间的等待配置不变。

升级时，启动程序会补充操作记录的 `platform_job_id` 生成列、必要读取索引、`job_runtime_state` 和 `overview_job_detail` 表，并分批修复旧 Task 的时间列。平台 MySQL 账号需有本库的 CREATE、ALTER、INDEX 权限；首次升级应安排维护窗口，生成列和索引创建可能需要时间。此过程不改变 Doris 业务表和数据。当前实现为单实例。

验证：`node --test frontend/tests/pagination-state.test.mjs` 检查真实组件的分页加载与跨页选择状态；`mvn -f backend/pom.xml test` 检查后端行为。前端状态测试不启动浏览器，Vue 生命周期警告不表示用例失败。
