# 平台 MySQL 升級指南

## 從現有 master 升級

沿用原有 prod 設定和 systemd 使用者服務。無需添加環境變量、修改 unit、執行 init.sql 或手工建立基線。首次啟動新版前確認連線指向平台專用 MySQL 庫，帳號具備讀寫、建表、建索引、ALTER 和外鍵引用權限。

1. 確認沒有進行中的寫入，停止舊服務。保留原 JAR 和設定，備份平台庫並確認備份可恢復。
2. 用新版 JAR 替換原檔，保持檔名和位置。首次只啟動一個實例。
3. 核對日誌及下方 SQL，再檢查既有 Job、發布記錄、主題域、數據集、指標管理及表管理頁面。

以下命令中的服務名請換成現有 unit 名稱。

```sh
unit='你的服務名.service'
systemctl --user stop "$unit"
# 完成備份及 JAR 替換後再啟動
systemctl --user start "$unit"
journalctl --user -u "$unit" -n 100 --no-pager
```

## 啟動時的判斷

| 平台庫狀態 | 程式操作 |
|---|---|
| 空庫 | 依次執行 V1 平台表、V2 指標中心、V3 表變更紀錄、V4 任務進度、V5 表與欄位註釋 |
| 非空且沒有 flyway_schema_history | 比對 master 的 18 張表、必要欄位和 5 組唯一鍵。通過後登記 V1 基線，執行 V2 至 V5 |
| 舊庫檢查失敗 | 中止啟動，不登記基線。核對庫名、權限及結構差異 |
| 已有 flyway_schema_history | Flyway 校驗紀錄，僅執行待套用版本 |

[接入檢查](../backend/platform-web/src/main/java/com/dorisjobs/config/MasterSchemaAdoption.java)不逐一比較欄位型別和預設值。曾手工修改的庫應先在備份副本試升級。新環境可用 [init.sql](../mysql/init.sql) 建立 MySQL 8.4 空庫。

```sql
SELECT DATABASE();
SELECT installed_rank, version, type, description, success
FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank;
SHOW TABLES LIKE 'metric%';
SHOW COLUMNS FROM table_change;
```

從未使用 Flyway 的舊版升級時 V1 為 BASELINE，新庫為 SQL。兩者的 V2 都是 `V2__metric_center.sql`，success 均為 1。舊版平台資料及 Job 標籤關聯保留，現有標籤預設為 COMMON（通用）。

[V2 指標中心](../backend/platform-web/src/main/resources/db/migration/V2__metric_center.sql) 一次建立 13 張指標相關表，涵蓋主題域、數據集、欄位用途、草稿、標籤、發布快照、依賴鎖及操作紀錄，並加入邏輯刪除欄位。指標本身的發布版號與 Flyway 版本互相獨立。

已部署合併版 V2 的庫會執行 V3 建立 table_change，V4 加入 previous_job、doris_job_id、progress 和查詢索引。已套用 V3__table_changes.sql 的驗收庫執行 V4 和 V5。核對各版本 success 為 1，歷史紀錄保留原有提交狀態。

[V5 遷移](../backend/platform-web/src/main/java/db/migration/V5__metadata_comments.java) 依照 [繁體中文註釋清單](../backend/platform-web/src/main/resources/db/v5-comments.properties) 更新 32 張平台表和 260 個欄位，會取代這些表與欄位已有的註釋。遷移讀取現有表定義後逐表執行 ALTER TABLE，可能等待中繼資料鎖，宜在低峰期部署。可用以下命令抽查。

```sql
SHOW CREATE TABLE job_definition;
SHOW FULL COLUMNS FROM metric_definition;
```

**曾使用分支測試版的開發庫**　舊測試版曾拆成 V2 至 V7，或獨立執行 V3 數據集邏輯刪除。這些歷史紀錄與合併版不相容，不能直接覆蓋 JAR 啟動。保留舊庫及備份，在獨立新庫套用合併版，核對結構後遷入業務資料，保留新庫自行產生的 Flyway 歷史與唯一的鎖定列。一般 master 部署無需此步驟。

## 異常處理及後續版本

遷移失敗時停止新版，保留日誌。MySQL DDL 可能已部分生效，先核對實際結構和歷史，不要直接刪表、改校驗碼或重跑初始化。若遷移完整且只有應用異常，回退前先核對標籤引用。舊版不識別標籤範圍，且已套用 V2 的庫可能無法通過舊版 Flyway 校驗，請先在副本演練。

後續在[遷移目錄](../backend/platform-web/src/main/resources/db/migration)新增 V5 起的 SQL，保留已發布檔案。H2 演示庫使用獨立腳本。
