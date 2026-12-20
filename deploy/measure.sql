-- 只在隔离压测库启用。保留每次发送和业务入口事件，不能用唯一键掩盖重复。
CREATE TABLE benchmark_event (
    event_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    event_type VARCHAR(16) NOT NULL,
    execution_id BIGINT NOT NULL,
    message_id BIGINT NOT NULL,
    attempt_no INT NOT NULL,
    observed_at DATETIME(6) NOT NULL,
    INDEX idx_event_execution (execution_id, attempt_no, message_id, event_type)
) ENGINE=InnoDB;
