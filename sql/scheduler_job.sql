-- 旧库按启动文档升级。已有四张业务表且计划未分片时，先执行 upgrade_scheduler_shards.sql。
CREATE TABLE IF NOT EXISTS scheduler_node (
    node_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    heartbeat_at DATETIME(6) NOT NULL COMMENT '最后一次心跳，UTC',
    capacity INT NOT NULL COMMENT '最多同时持有的分片数',
    INDEX idx_scheduler_node_heartbeat (heartbeat_at)
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS leader_lease (
    lease_id TINYINT NOT NULL PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    term BIGINT NOT NULL DEFAULT 0,
    lease_until DATETIME(6) NOT NULL
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS scheduler_shard (
    shard_id INT NOT NULL PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    epoch BIGINT NOT NULL DEFAULT 0,
    lease_until DATETIME(6) NOT NULL DEFAULT '1970-01-01 00:00:00',
    handing_over BOOLEAN NOT NULL DEFAULT FALSE COMMENT '交接中禁止续租和接新工作',
    INDEX idx_scheduler_shard_owner (owner_id, handing_over, lease_until)
) ENGINE = InnoDB;

-- 重复执行建表脚本不改变已有任期、租约或分片归属。
INSERT INTO leader_lease (lease_id, lease_until) VALUES (1, '1970-01-01 00:00:00')
ON DUPLICATE KEY UPDATE lease_id = lease_id;
INSERT INTO scheduler_shard (shard_id)
VALUES (0),(1),(2),(3),(4),(5),(6),(7),(8),(9),(10),(11),(12),(13),(14),(15)
ON DUPLICATE KEY UPDATE shard_id = shard_id;

CREATE TABLE IF NOT EXISTS scheduler_job (
    job_id BIGINT NOT NULL AUTO_INCREMENT COMMENT '任务编号',
    job_name VARCHAR(128) NOT NULL COMMENT '任务名称',
    cron_expression VARCHAR(128) NOT NULL COMMENT '按上海时间计算的六段 Cron 表达式',
    next_fire_time DATETIME(0) NOT NULL COMMENT '下次计划时间，按 UTC 存储，精确到秒',
    enabled BOOLEAN NOT NULL DEFAULT TRUE COMMENT '是否允许调度',
    version BIGINT NOT NULL DEFAULT 0 COMMENT '抢占时校验的版本号，由更新语句显式递增',
    last_edit_version BIGINT NOT NULL DEFAULT 0 COMMENT '最近一次人工修改后的版本，纯定时推进不变',
    shard_id INT NOT NULL COMMENT '按任务编号的十进制文本计算 CRC32 后模 16',
    resource_id BIGINT NULL COMMENT '为空时模拟执行',
    program_arguments JSON NULL,
    timeout_seconds INT NULL,
    max_attempts INT NOT NULL DEFAULT 3,
    INDEX idx_job_resource (resource_id, job_id),
    PRIMARY KEY (job_id),
    INDEX idx_scheduler_job_due (shard_id, enabled, next_fire_time, job_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '任务定义和下一次调度计划';

CREATE TABLE IF NOT EXISTS job_execution (
    execution_id BIGINT NOT NULL AUTO_INCREMENT COMMENT '本次执行编号',
    job_id BIGINT NOT NULL COMMENT '任务编号',
    job_name VARCHAR(128) NOT NULL COMMENT '触发时的任务名称',
    scheduled_time DATETIME(0) NULL COMMENT '定时执行的原定时间，手动执行取 created_at',
    manual_request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    program_claim INT NOT NULL DEFAULT 0 COMMENT '新版执行器领取程序时原子写入当前尝试号',
    resource_id BIGINT NULL,
    program_arguments JSON NULL,
    timeout_seconds INT NULL,
    max_attempts INT NOT NULL DEFAULT 3,
    status VARCHAR(24) NOT NULL COMMENT 'WAITING、RUNNING、SUCCESS、RETRY_WAIT、FAILED 或 CANCELLED',
    current_attempt INT NOT NULL COMMENT '当前尝试编号，从 1 开始',
    shard_id INT NOT NULL DEFAULT 0 COMMENT '执行所属分片，未分片时为 0',
    next_retry_time DATETIME(6) NULL COMMENT '允许安排下一次业务尝试的时间，UTC',
    created_at DATETIME(6) NOT NULL COMMENT '写入执行记录的时间，UTC',
    PRIMARY KEY (execution_id),
    UNIQUE KEY uk_job_execution_time (job_id, scheduled_time),
    UNIQUE KEY uk_job_execution_manual (job_id, manual_request_id),
    CONSTRAINT chk_execution_source CHECK ((scheduled_time IS NULL) = (manual_request_id IS NOT NULL)),
    CONSTRAINT chk_program_claim CHECK (resource_id IS NULL OR status NOT IN ('RUNNING','SUCCESS') OR program_claim = current_attempt),
    INDEX idx_job_execution_history (job_id, execution_id),
    INDEX idx_job_execution_retry (shard_id, status, next_retry_time, execution_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '每次计划触发对应的执行记录';

CREATE TABLE IF NOT EXISTS job_attempt (
    execution_id BIGINT NOT NULL COMMENT '本次执行编号',
    attempt_no INT NOT NULL COMMENT '执行尝试编号',
    shard_id INT NOT NULL COMMENT '领取时复制的执行分片',
    executor_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '执行器实例编号',
    node_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    exit_code INT NULL,
    started_at DATETIME(6) NULL COMMENT '程序进程开始时间，UTC',
    ended_at DATETIME(6) NULL COMMENT '程序进程结束时间，UTC',
    delivery_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '领取提交结果不明时核对本次投递',
    claimed_at DATETIME(6) NOT NULL COMMENT '领取时间，UTC',
    lease_until DATETIME(6) NOT NULL COMMENT '执行租约截止时间，UTC',
    max_run_until DATETIME(6) NOT NULL COMMENT '本次尝试最长运行截止时间，UTC',
    finished_at DATETIME(6) NULL COMMENT '结束时间，未结束时为空，UTC',
    result VARCHAR(24) NULL COMMENT '尝试结果，成功 SUCCESS，失败 FAILED',
    error_message VARCHAR(512) NULL COMMENT '失败原因',
    PRIMARY KEY (execution_id, attempt_no),
    INDEX idx_job_attempt_timeout (shard_id, finished_at, lease_until)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '执行尝试、执行租约及处理结果';

CREATE TABLE IF NOT EXISTS job_outbox (
    message_id BIGINT NOT NULL AUTO_INCREMENT COMMENT '消息编号，重投时复用',
    execution_id BIGINT NOT NULL COMMENT '待执行的记录编号',
    attempt_no INT NOT NULL COMMENT '本次消息对应的尝试编号',
    status VARCHAR(24) NOT NULL COMMENT 'PENDING 待发，CLAIMED 领取中，SENT 已确认发布',
    created_at DATETIME(6) NOT NULL COMMENT '写入待发消息的时间，UTC',
    claim_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '本轮领取凭证',
    lease_until DATETIME(6) NULL COMMENT '领取租约截止时间，UTC',
    failure_count BIGINT NOT NULL DEFAULT 0 COMMENT '连续发布失败次数',
    last_error VARCHAR(512) NULL COMMENT '最近一次发布失败原因',
    next_send_at DATETIME(6) NULL COMMENT '发布失败后允许重发的时间，UTC',
    sent_at DATETIME(6) NULL COMMENT '确认发布并写回的时间，UTC',
    dispatch_at DATETIME(6) GENERATED ALWAYS AS (
        CASE status
            WHEN 'PENDING' THEN COALESCE(next_send_at, created_at)
            WHEN 'CLAIMED' THEN lease_until
        END
    ) VIRTUAL COMMENT '下一次可领取时间，已发送消息为空',
    PRIMARY KEY (message_id),
    UNIQUE KEY uk_job_outbox_attempt (execution_id, attempt_no),
    INDEX idx_job_outbox_dispatch (dispatch_at, message_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '事务内写入的待发执行消息';
