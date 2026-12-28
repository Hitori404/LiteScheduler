-- 控制台新库与存量分片库共用。登记先于对象写入，同一请求只能获得一个对象位置。
CREATE TABLE IF NOT EXISTS program_resource (
    resource_id BIGINT AUTO_INCREMENT PRIMARY KEY,
    request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    file_name VARCHAR(255) CHARACTER SET utf8mb4 NOT NULL,
    entry_point VARCHAR(255) CHARACTER SET utf8mb4 NOT NULL,
    size_bytes BIGINT NOT NULL,
    sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    bucket VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    object_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'PREPARING',
    failure_reason VARCHAR(255) CHARACTER SET utf8mb4,
    verification_version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL,
    UNIQUE KEY uk_program_request (request_id),
    UNIQUE KEY uk_program_object (bucket, object_key),
    CHECK (size_bytes > 0),
    CHECK (status IN ('PREPARING', 'READY', 'FAILED'))
) ENGINE = InnoDB;

-- 与 job_attempt 同一对编号。只让挂载原卷的实例确认暂存结果。
CREATE TABLE IF NOT EXISTS attempt_output (
    execution_id BIGINT NOT NULL,
    attempt_no INT NOT NULL,
    volume_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    collecting BOOLEAN NOT NULL DEFAULT TRUE,
    reason VARCHAR(255) CHARACTER SET utf8mb4,
    volume_lost BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (execution_id, attempt_no),
    KEY idx_collect (volume_id, collecting)
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS attempt_file (
    file_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    execution_id BIGINT NOT NULL,
    attempt_no INT NOT NULL,
    kind VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    file_name TEXT CHARACTER SET utf8mb4 NOT NULL,
    bucket VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    object_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    size_bytes BIGINT NOT NULL,
    sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    preview MEDIUMTEXT CHARACTER SET utf8mb4,
    truncated BOOLEAN NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'PENDING',
    expires_at DATETIME(6) NOT NULL,
    local_clean BOOLEAN NOT NULL DEFAULT FALSE,
    object_clean BOOLEAN NOT NULL DEFAULT FALSE,
    UNIQUE KEY uk_file_object (bucket, object_key),
    KEY idx_attempt (execution_id, attempt_no),
    KEY idx_delivery (status, expires_at),
    KEY idx_cleanup (object_clean, expires_at),
    CHECK (size_bytes >= 0),
    CHECK (kind IN ('STDOUT', 'STDERR', 'ARTIFACT')),
    CHECK (status IN ('PENDING', 'READY', 'LOST', 'EXPIRED', 'DAMAGED'))
) ENGINE = InnoDB;
