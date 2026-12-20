-- 在已建表的 MySQL 测试库中执行。每次运行都会新增一个独立批次。
-- 修改数量即可，取值为 1 到 1000 的整数。101 条可跨过默认的每页 100 条。
SET @jobCount = 10;
SET @batchId = REPLACE(UUID(), '-', '');
SET @firstFireTime = DATE_FORMAT(UTC_TIMESTAMP() + INTERVAL 1 MINUTE, '%Y-%m-%d %H:%i:00');

-- 所有任务从下一个整分钟开始，每分钟第 0 秒触发。表中保存 UTC 时间。
START TRANSACTION;
INSERT INTO scheduler_job (job_name, cron_expression, next_fire_time, enabled, version, shard_id)
WITH RECURSIVE jobNumbers AS (
    SELECT 1 AS jobNumber
    WHERE @jobCount BETWEEN 1 AND 1000 AND @jobCount = FLOOR(@jobCount)
    UNION ALL
    SELECT jobNumber + 1 FROM jobNumbers WHERE jobNumber < @jobCount
)
SELECT CONCAT('minute-', @batchId, '-', jobNumber), '0 * * * * *', @firstFireTime, TRUE, 0, -1
FROM jobNumbers;
UPDATE scheduler_job SET shard_id = MOD(CRC32(CAST(job_id AS CHAR)), 16)
WHERE job_name LIKE CONCAT('minute-', @batchId, '-%') AND shard_id = -1;
COMMIT;

-- 保存批次号和首次触发时间，后续可用 check_scheduler_jobs.sql 核对。
SELECT COUNT(*) AS insertedJobs, @batchId AS batchId,
       @firstFireTime AS firstFireUtc,
       @firstFireTime + INTERVAL 8 HOUR AS firstFireShanghai
FROM scheduler_job
WHERE job_name LIKE CONCAT('minute-', @batchId, '-%');
