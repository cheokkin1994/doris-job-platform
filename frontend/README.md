# 正式前端

Vue 3 + Vite，通过同源 `/api` 访问后端，不把数据库凭证放到浏览器，也不读取原型 localStorage。

SQL 查询页提供库表浏览器：搜索库名、表名或字段，展开数据库后选择表查看字段，可在光标处插入表名/字段，或生成带 `LIMIT 100` 的 SELECT。生成查询不自动执行，刷新库表不修改编辑中的 SQL；prod 默认查询为 `SELECT 1`。

```bash
npm ci
npm run dev
```

默认 `127.0.0.1:5173`，开发代理指向后端 `127.0.0.1:8080`，可通过进程环境变量 `API_PROXY_TARGET` 调整。

`npm run build` 输出 `dist/`，Maven 打包时将其放入后端 JAR。正式页面和 API 由同一服务提供，不修改 `../prototype/`。

浏览器测试：启动 demo 后端及前端后，执行 `npx playwright install chromium` 和 `npm run test:e2e`。测试会创建演示数据，请勿对正式实例运行。
