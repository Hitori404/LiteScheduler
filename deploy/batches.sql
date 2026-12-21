-- 控制台新库和已有分片库共用的增量升级。使用建库账号在目标库执行，授权见 init.sh。
CREATE TABLE IF NOT EXISTS benchmark_batch (
    batch_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    registered INT NOT NULL,
    cron_expression VARCHAR(128) CHARACTER SET utf8mb4 NOT NULL,
    first_fire_time DATETIME NOT NULL,
    started_at DATETIME(6) NOT NULL,
    stopped_at DATETIME(6),
    cleaned_at DATETIME(6)
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS benchmark_job (
    job_id BIGINT PRIMARY KEY,
    batch_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    INDEX idx_benchmark_job_batch (batch_id, job_id)
) ENGINE = InnoDB;

-- 只为本事务刚创建的计划登记归属。调用账号不能向关联表写入指定的任务编号。
DROP PROCEDURE IF EXISTS register_benchmark;
DELIMITER $$
CREATE PROCEDURE register_benchmark(IN run_id VARCHAR(36), IN total INT, IN cron VARCHAR(128), IN first_fire DATETIME)
SQL SECURITY DEFINER
register_batch: BEGIN
    DECLARE ordinal_no INT DEFAULT 1;
    DECLARE new_id BIGINT;
    IF total IS NULL OR total NOT BETWEEN 1 AND 500 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Invalid batch size';
    END IF;

    INSERT INTO benchmark_batch (batch_id, registered, cron_expression, first_fire_time, started_at)
    VALUES (run_id, total, cron, first_fire, UTC_TIMESTAMP(6))
    ON DUPLICATE KEY UPDATE batch_id = batch_id;
    IF EXISTS (SELECT 1 FROM benchmark_batch WHERE batch_id = run_id AND cleaned_at IS NOT NULL)
        OR EXISTS (SELECT 1 FROM benchmark_job WHERE batch_id = run_id) THEN
        LEAVE register_batch;
    END IF;

    WHILE ordinal_no <= total DO
        INSERT INTO scheduler_job (job_name, cron_expression, next_fire_time, shard_id)
        VALUES (CONCAT('压测-', LEFT(run_id, 8), '-', ordinal_no), cron, first_fire, -1);
        SET new_id = LAST_INSERT_ID();
        UPDATE scheduler_job SET shard_id = MOD(CRC32(CAST(new_id AS CHAR)), 16) WHERE job_id = new_id;
        INSERT INTO benchmark_job (job_id, batch_id) VALUES (new_id, run_id);
        SET ordinal_no = ordinal_no + 1;
    END WHILE;
END$$
DELIMITER ;

-- 记录每一次实际发送前的领取凭证。重发不会用后一次消费确认覆盖先前未知的投递。
CREATE TABLE IF NOT EXISTS benchmark_delivery (
    message_id BIGINT NOT NULL,
    claim_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    acked_at DATETIME(6),
    PRIMARY KEY (message_id, claim_token)
) ENGINE = InnoDB;

-- 调用方在同一事务中核验报告凭据并锁定批次。应用账号无任意 DELETE 权限。
DROP PROCEDURE IF EXISTS clean_benchmark;
DELIMITER $$
CREATE PROCEDURE clean_benchmark(IN run_id VARCHAR(36))
SQL SECURITY DEFINER
cleanup: BEGIN
    DECLARE expected_jobs, removed_jobs, messages_count, attempts_count, execution_count BIGINT;
    DECLARE cutoff, cleaned DATETIME(6);
    SELECT registered, stopped_at, cleaned_at INTO expected_jobs, cutoff, cleaned
    FROM benchmark_batch WHERE batch_id = run_id FOR UPDATE;
    IF cutoff IS NULL THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = '批次尚未停止';
    END IF;
    IF cleaned IS NOT NULL THEN
        SELECT 0 AS jobs, 0 AS executions, 0 AS attempts, 0 AS messages;
        LEAVE cleanup;
    END IF;
    SELECT COUNT(*) INTO removed_jobs FROM benchmark_job b JOIN scheduler_job j USING (job_id)
    WHERE b.batch_id = run_id AND j.enabled = FALSE FOR UPDATE;
    IF removed_jobs <> expected_jobs OR expected_jobs < 1
        OR (SELECT COUNT(*) FROM benchmark_job WHERE batch_id = run_id) <> expected_jobs THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = '计划归属不清或仍有启用计划';
    END IF;
    IF EXISTS (
        SELECT 1 FROM benchmark_job b JOIN job_execution e USING (job_id)
        WHERE b.batch_id = run_id AND (
            e.status NOT IN ('SUCCESS','FAILED','CANCELLED')
            OR (SELECT COUNT(*) FROM job_outbox o WHERE o.execution_id = e.execution_id) <> e.current_attempt
            OR EXISTS (SELECT 1 FROM job_attempt a WHERE a.execution_id = e.execution_id AND a.finished_at IS NULL)
        )
    ) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = '仍有未结束的执行或尝试，或消息记录不全';
    END IF;
    IF EXISTS (
        SELECT 1 FROM benchmark_job b JOIN job_execution e USING (job_id)
        JOIN job_outbox o USING (execution_id) LEFT JOIN benchmark_delivery d USING (message_id)
        WHERE b.batch_id = run_id AND (o.status <> 'SENT' OR d.acked_at IS NULL)
    ) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = '仍有待发布消息或无法确认所有投递已消费';
    END IF;

    DELETE d FROM benchmark_job b JOIN job_execution e USING (job_id)
        JOIN job_outbox o USING (execution_id) JOIN benchmark_delivery d USING (message_id)
        WHERE b.batch_id = run_id;
    DELETE o FROM benchmark_job b JOIN job_execution e USING (job_id)
        JOIN job_outbox o USING (execution_id) WHERE b.batch_id = run_id;
    SET messages_count = ROW_COUNT();
    DELETE a FROM benchmark_job b JOIN job_execution e USING (job_id)
        JOIN job_attempt a USING (execution_id) WHERE b.batch_id = run_id;
    SET attempts_count = ROW_COUNT();
    DELETE e FROM benchmark_job b JOIN job_execution e USING (job_id) WHERE b.batch_id = run_id;
    SET execution_count = ROW_COUNT();
    DELETE j FROM benchmark_job b JOIN scheduler_job j USING (job_id) WHERE b.batch_id = run_id;
    SET removed_jobs = ROW_COUNT();
    DELETE FROM benchmark_job WHERE batch_id = run_id;
    UPDATE benchmark_batch SET cleaned_at = UTC_TIMESTAMP(6) WHERE batch_id = run_id;
    SELECT removed_jobs AS jobs, execution_count AS executions, attempts_count AS attempts, messages_count AS messages;
END$$
DELIMITER ;
