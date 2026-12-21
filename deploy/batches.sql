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
