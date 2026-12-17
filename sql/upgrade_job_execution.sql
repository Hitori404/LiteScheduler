-- 仅用于缺少 shard_id 和 next_retry_time 的旧执行表。停机备份后执行一次，再执行 scheduler_job.sql 创建 job_attempt。
ALTER TABLE job_execution
    MODIFY COLUMN status VARCHAR(24) NOT NULL COMMENT 'WAITING、RUNNING、SUCCESS、RETRY_WAIT、FAILED 或 CANCELLED',
    ADD COLUMN shard_id INT NOT NULL DEFAULT 0 COMMENT '执行所属分片，未分片时为 0' AFTER current_attempt,
    ADD COLUMN next_retry_time DATETIME(6) NULL COMMENT '允许安排下一次业务尝试的时间，UTC' AFTER shard_id,
    ADD INDEX idx_job_execution_retry (shard_id, status, next_retry_time, execution_id);
