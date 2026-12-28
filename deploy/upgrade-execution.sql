-- 升级前备份数据库并停机。每张表的新增列和约束一起提交，可从中断处重新运行。

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
    AND table_name='scheduler_job' AND column_name='resource_id'
), 'DO 0', 'ALTER TABLE scheduler_job
    ADD last_edit_version BIGINT NOT NULL DEFAULT 0,
    ADD resource_id BIGINT NULL,
    ADD program_arguments JSON NULL,
    ADD timeout_seconds INT NULL,
    ADD max_attempts INT NOT NULL DEFAULT 3,
    ADD INDEX idx_job_resource (resource_id, job_id)');
PREPARE upgrade_execution FROM @ddl;
EXECUTE upgrade_execution;
DEALLOCATE PREPARE upgrade_execution;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
    AND table_name='job_execution' AND column_name='manual_request_id'
) OR NOT EXISTS (
    SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
    AND table_name='job_execution' AND column_name='scheduled_time'
    AND column_type='datetime' AND is_nullable='NO' AND column_default IS NULL AND extra=''
), 'DO 0', 'ALTER TABLE job_execution
    MODIFY scheduled_time DATETIME(0) NULL COMMENT ''定时执行的原定时间，手动执行取 created_at'',
    ADD manual_request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD program_claim INT NOT NULL DEFAULT 0,
    ADD resource_id BIGINT NULL,
    ADD program_arguments JSON NULL,
    ADD timeout_seconds INT NULL,
    ADD max_attempts INT NOT NULL DEFAULT 3,
    ADD UNIQUE KEY uk_job_execution_manual (job_id, manual_request_id),
    ADD CONSTRAINT chk_execution_source CHECK ((scheduled_time IS NULL) = (manual_request_id IS NOT NULL)),
    ADD CONSTRAINT chk_program_claim CHECK (resource_id IS NULL OR status NOT IN (''RUNNING'',''SUCCESS'') OR program_claim = current_attempt)');
PREPARE upgrade_execution FROM @ddl;
EXECUTE upgrade_execution;
DEALLOCATE PREPARE upgrade_execution;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
    AND table_name='job_attempt' AND column_name='exit_code'
), 'DO 0', 'ALTER TABLE job_attempt
    ADD node_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD exit_code INT NULL,
    ADD started_at DATETIME(6) NULL,
    ADD ended_at DATETIME(6) NULL');
PREPARE upgrade_execution FROM @ddl;
EXECUTE upgrade_execution;
DEALLOCATE PREPARE upgrade_execution;
