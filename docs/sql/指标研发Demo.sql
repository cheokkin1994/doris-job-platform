-- 分段执行，不要整份执行。01 至 03 在 Doris FE UI 执行。
-- 04 至 08 为查询或平台编辑器内容。09 含平台日期占位符，不能直接在 FE 执行。
-- 多日扩展按文档第8至10节执行：03+10造数；11检查；09回填；12至14验证；15模拟修正。
-- T 为实际操作日，全部日期按 UTC+8。跨日演示时请先重新准备样例。

-- 01 FE 执行 建库及 ODS 建表
CREATE DATABASE IF NOT EXISTS demo_ods;
CREATE DATABASE IF NOT EXISTS demo_ads;

CREATE TABLE IF NOT EXISTS demo_ods.ods_trade_order_demo (
    dt DATE NOT NULL COMMENT '订单业务日期',
    order_id BIGINT NOT NULL COMMENT '订单编号',
    shop_id BIGINT NOT NULL COMMENT '门店编号',
    order_status VARCHAR(16) NOT NULL COMMENT '订单状态',
    order_amount DECIMAL(18, 2) NOT NULL COMMENT '实付金额'
)
UNIQUE KEY(dt, order_id)
AUTO PARTITION BY RANGE (date_trunc(dt, 'day')) ()
DISTRIBUTED BY HASH(order_id) BUCKETS 1
PROPERTIES (
    "replication_num" = "1",
    "enable_unique_key_merge_on_write" = "true"
);

-- 02 FE 执行 ADS 结果表建表
CREATE TABLE IF NOT EXISTS demo_ads.ads_trade_order_daily_demo (
    dt DATE NOT NULL COMMENT '订单业务日期',
    shop_id BIGINT NOT NULL COMMENT '门店编号',
    order_count BIGINT NOT NULL COMMENT '已支付订单数',
    paid_amount DECIMAL(28, 2) NOT NULL COMMENT '已支付订单实付总额'
)
UNIQUE KEY(dt, shop_id)
AUTO PARTITION BY RANGE (date_trunc(dt, 'day')) ()
DISTRIBUTED BY HASH(shop_id) BUCKETS 1
PROPERTIES (
    "replication_num" = "1",
    "enable_unique_key_merge_on_write" = "true"
);

-- 03 FE 执行 插入样例数据
SET time_zone = '+08:00';

INSERT INTO demo_ods.ods_trade_order_demo
    (dt, order_id, shop_id, order_status, order_amount)
SELECT DATE_SUB(CURRENT_DATE(), INTERVAL 1 DAY),
       1001, 101, 'PAID', 100.00
UNION ALL SELECT DATE_SUB(CURRENT_DATE(), INTERVAL 1 DAY),
       1002, 101, 'PAID', 50.00
UNION ALL SELECT DATE_SUB(CURRENT_DATE(), INTERVAL 1 DAY),
       1003, 102, 'PAID', 80.00
UNION ALL SELECT DATE_SUB(CURRENT_DATE(), INTERVAL 1 DAY),
       1004, 101, 'CANCELLED', 1000.00
UNION ALL SELECT DATE_SUB(CURRENT_DATE(), INTERVAL 1 DAY),
       1005, 102, 'UNPAID', 500.00
UNION ALL SELECT CURRENT_DATE(),
       1001, 101, 'PAID', 999.00;

-- 04 平台 SQL 查询 检查源数据
SELECT dt, order_status, COUNT(*) AS row_count,
       SUM(order_amount) AS amount
FROM demo_ods.ods_trade_order_demo
WHERE dt >= DATE_SUB(CURRENT_DATE(), INTERVAL 1 DAY)
GROUP BY dt, order_status
ORDER BY dt, order_status;

-- 05 平台计算 SQL 初始口径
SELECT
    dt,
    shop_id,
    COUNT(*) AS order_count,
    CAST(SUM(order_amount) AS DECIMAL(28, 2)) AS paid_amount
FROM demo_ods.ods_trade_order_demo
WHERE dt = DATE_SUB(CURRENT_DATE(), INTERVAL 1 DAY)
  AND order_status = 'PAID'
GROUP BY dt, shop_id;

-- 06 平台 SQL 查询 检查结果
SELECT dt, shop_id, order_count, paid_amount
FROM demo_ads.ads_trade_order_daily_demo
WHERE dt = DATE_SUB(CURRENT_DATE(), INTERVAL 1 DAY)
ORDER BY shop_id;

-- 07 平台 SQL 查询 检查合计
SELECT COUNT(*) AS result_rows,
       SUM(order_count) AS order_count,
       SUM(paid_amount) AS paid_amount
FROM demo_ads.ads_trade_order_daily_demo
WHERE dt = DATE_SUB(CURRENT_DATE(), INTERVAL 1 DAY);

-- 08 平台计算 SQL 修改口径
SELECT
    dt,
    shop_id,
    COUNT(*) AS order_count,
    CAST(SUM(order_amount) AS DECIMAL(28, 2)) AS paid_amount
FROM demo_ods.ods_trade_order_demo
WHERE dt = DATE_SUB(CURRENT_DATE(), INTERVAL 1 DAY)
  AND order_status = 'PAID'
  AND order_amount >= 80.00
GROUP BY dt, shop_id;

-- 09 平台回填模板 使用第7节v2口径
SELECT
    dt,
    shop_id,
    COUNT(*) AS order_count,
    CAST(SUM(order_amount) AS DECIMAL(28, 2)) AS paid_amount
FROM demo_ods.ods_trade_order_demo
WHERE dt = CAST('${dt}' AS DATE)
  AND order_status = 'PAID'
  AND order_amount >= 80.00
GROUP BY dt, shop_id;

-- 10 FE 执行 补充T减7至T减2的源数据
SET time_zone = '+08:00';

INSERT INTO demo_ods.ods_trade_order_demo
    (dt, order_id, shop_id, order_status, order_amount)
SELECT DATE_SUB(CURRENT_DATE(), INTERVAL d.n DAY),
       o.order_id, o.shop_id, o.order_status, o.order_amount
FROM (
    SELECT 2 AS n UNION ALL SELECT 3 UNION ALL SELECT 4
    UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7
) d
CROSS JOIN (
    SELECT 1001 AS order_id, 101 AS shop_id,
           'PAID' AS order_status, 100.00 AS order_amount
    UNION ALL SELECT 1002, 101, 'PAID', 50.00
    UNION ALL SELECT 1003, 102, 'PAID', 80.00
    UNION ALL SELECT 1004, 101, 'CANCELLED', 1000.00
    UNION ALL SELECT 1005, 102, 'UNPAID', 500.00
) o;

-- 11 平台 SQL 查询 检查7天源数据
SELECT COUNT(DISTINCT dt) AS business_days,
       COUNT(*) AS source_rows,
       SUM(CASE WHEN order_status = 'PAID' THEN 1 ELSE 0 END)
           AS paid_orders,
       SUM(CASE WHEN order_status = 'PAID'
                THEN order_amount ELSE 0 END) AS paid_amount
FROM demo_ods.ods_trade_order_demo
WHERE dt BETWEEN DATE_SUB(CURRENT_DATE(), INTERVAL 7 DAY)
             AND DATE_SUB(CURRENT_DATE(), INTERVAL 1 DAY);

-- 12 平台 SQL 查询 检查7天正式结果
SELECT dt, COUNT(*) AS shop_rows,
       SUM(order_count) AS order_count,
       SUM(paid_amount) AS paid_amount
FROM demo_ads.ads_trade_order_daily_demo
WHERE dt BETWEEN DATE_SUB(CURRENT_DATE(), INTERVAL 7 DAY)
             AND DATE_SUB(CURRENT_DATE(), INTERVAL 1 DAY)
GROUP BY dt ORDER BY dt;

-- 13 平台 SQL 查询 检查7天测试结果
SELECT dt, COUNT(*) AS shop_rows,
       SUM(order_count) AS order_count,
       SUM(paid_amount) AS paid_amount
FROM demo_ads_test.ads_trade_order_daily_demo
WHERE dt BETWEEN DATE_SUB(CURRENT_DATE(), INTERVAL 7 DAY)
             AND DATE_SUB(CURRENT_DATE(), INTERVAL 1 DAY)
GROUP BY dt ORDER BY dt;

-- 14 平台 SQL 查询 检查7天结果合计
SELECT COUNT(DISTINCT dt) AS business_days,
       COUNT(*) AS result_rows,
       SUM(order_count) AS order_count,
       SUM(paid_amount) AS paid_amount
FROM demo_ads.ads_trade_order_daily_demo
WHERE dt BETWEEN DATE_SUB(CURRENT_DATE(), INTERVAL 7 DAY)
             AND DATE_SUB(CURRENT_DATE(), INTERVAL 1 DAY);

-- 15 FE 执行 模拟T减3的上游金额修正
SET time_zone = '+08:00';
INSERT INTO demo_ods.ods_trade_order_demo
    (dt, order_id, shop_id, order_status, order_amount)
SELECT DATE_SUB(CURRENT_DATE(), INTERVAL 3 DAY),
       1001, 101, 'PAID', 120.00;
