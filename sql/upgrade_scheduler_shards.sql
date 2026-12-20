-- 仅适用于已有四张业务表且 scheduler_job 尚无 shard_id 的库。停掉所有实例并备份，执行一次。
-- MySQL DDL 会自动提交。完成后执行 scheduler_job.sql 创建节点、Leader 和分片基础数据。
ALTER TABLE scheduler_job
    ADD COLUMN shard_id INT NULL,
    DROP INDEX idx_scheduler_job_due,
    ADD INDEX idx_scheduler_job_due (shard_id, enabled, next_fire_time, job_id);

-- 只有旧计划表的库可能已用新版建表脚本补出执行表，避免重复创建历史索引。
SET @historyIndexSql = IF(
    EXISTS (SELECT 1 FROM information_schema.statistics
            WHERE table_schema = DATABASE() AND table_name = 'job_execution'
              AND index_name = 'idx_job_execution_history'),
    'SELECT 1', 'ALTER TABLE job_execution ADD INDEX idx_job_execution_history (job_id, execution_id)');
PREPARE historyIndex FROM @historyIndexSql;
EXECUTE historyIndex;
DEALLOCATE PREPARE historyIndex;

START TRANSACTION;
UPDATE scheduler_job SET shard_id = MOD(CRC32(CAST(job_id AS CHAR)), 16);
UPDATE job_execution SET shard_id = MOD(CRC32(CAST(job_id AS CHAR)), 16);
UPDATE job_attempt a JOIN job_execution e ON a.execution_id = e.execution_id SET a.shard_id = e.shard_id;
COMMIT;
ALTER TABLE scheduler_job MODIFY COLUMN shard_id INT NOT NULL COMMENT '按任务编号的十进制文本计算 CRC32 后模 16';
