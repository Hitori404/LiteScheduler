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
