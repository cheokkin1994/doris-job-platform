# 数据任务管理平台

用于 Doris Job 的研发、发布、运行管理和历史回填。Java 21 + Spring Boot + Vue 3，前后端打包为一个 JAR，支持 Docker 或直接 Java 启动。

## 主要功能

- **Job 管理**：新增和编辑任务，设置一次性或周期调度，支持暂停、恢复和删除。
- **SQL 查询与试跑**：浏览库表字段，执行只读查询，发布前检查 SQL 并确认结果。
- **版本发布**：保存发布备注和历史版本，支持回滚配置；仅成功发布时增加版本号。
- **历史回填**：多选任务，按业务日期覆盖分区，支持测试表自动创建、批次执行和失败日期重试。
- **记录查询**：分别查看发布、运行、回填和管理操作，筛选状态并查看完整错误。
- **标签与本日概览**：管理任务分类，统计本日成功 Job 和目标表分区有数情况。

## 快速启动

安装 Docker 和 Compose v2，在项目根目录执行：

```bash
docker compose up -d --build
```

默认以 demo 模式启动，访问 <http://localhost:8080>。若已有 `.env`，运行模式和端口按其中的配置生效。

| 模式 | 用途 |
| --- | --- |
| `demo` | 使用本地演示数据，不连接真实 Doris |
| `prod` | 连接配置的 MySQL 和 Doris，可用于联调或实际部署 |

prod 首次部署请参考 [部署与配置](docs/部署与配置.md)，填写平台账号及数据库连接，并建立独立的空 MySQL 库。prod 启动时使用 Flyway 管理表结构。**已部署 master 的服务器首次升级请先看 [MySQL 升級指南](docs/MySQL升級指南.md)**。

## 配置样例

- Docker：参考 [.env.example](.env.example)，实际值填写在 `.env`。
- 手动 JAR：参考 [application.example.yml](config/application.example.yml)，实际值填写在 `config/application.yml`；Java 不自动读取 `.env`。
- 真实配置、密码、运行数据及构建产物由 `.gitignore` 忽略，提交代码时保留配置样例。

## 文档

| 文档 | 内容 |
| --- | --- |
| [平台使用手册](docs/数据任务管理平台使用手册.docx) | 各功能入口与操作步骤 |
| [指标研发 Demo](docs/指标研发Demo操作指南.docx) | 建表、SQL 口径、Job 发布、多日回填及结果验证 |
| [Demo SQL](docs/sql/指标研发Demo.sql) | 可分段复制的 DDL、造数及查询 SQL |
| [部署与配置](docs/部署与配置.md) | Docker、JAR、数据库配置、systemd 与升级维护 |
| [功能与实现说明](docs/功能与实现说明.md) | 发布、版本、回填、重跑、状态采集及接入边界 |
| [开发与测试](docs/开发与测试.md) | 代码目录与测试方式 |
| [后端接口说明](backend/README.md) | API 与后端实现说明 |

原始 HTML 原型保留在 `prototype/`，独立于应用构建。
