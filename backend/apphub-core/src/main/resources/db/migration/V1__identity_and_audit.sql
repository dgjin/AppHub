CREATE TABLE app_users (
    id BIGINT NOT NULL AUTO_INCREMENT,
    username VARCHAR(100) NOT NULL,
    password_hash VARCHAR(255) COLLATE utf8mb4_0900_as_cs NOT NULL,
    display_name VARCHAR(100) NOT NULL,
    global_role VARCHAR(16) COLLATE utf8mb4_0900_as_cs NOT NULL,
    enabled BIT(1) NOT NULL DEFAULT b'1',
    version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL,
    CONSTRAINT pk_app_users PRIMARY KEY (id),
    CONSTRAINT uk_app_users_username UNIQUE (username),
    CONSTRAINT ck_app_users_global_role CHECK (global_role IN ('ADMIN', 'USER')),
    INDEX ix_app_users_role_enabled (global_role, enabled)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE audit_events (
    id BIGINT NOT NULL AUTO_INCREMENT,
    actor_id BIGINT NULL,
    project_id BIGINT NULL,
    action VARCHAR(100) COLLATE utf8mb4_0900_as_cs NOT NULL,
    target_type VARCHAR(100) COLLATE utf8mb4_0900_as_cs NOT NULL,
    target_id VARCHAR(100) COLLATE utf8mb4_0900_as_cs NULL,
    outcome VARCHAR(32) COLLATE utf8mb4_0900_as_cs NOT NULL,
    details VARCHAR(4096) NULL,
    trace_id VARCHAR(64) COLLATE utf8mb4_0900_as_cs NULL,
    created_at DATETIME(6) NOT NULL,
    CONSTRAINT pk_audit_events PRIMARY KEY (id),
    CONSTRAINT fk_audit_events_actor FOREIGN KEY (actor_id) REFERENCES app_users (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_audit_events_project_created (project_id, created_at),
    INDEX ix_audit_events_actor_created (actor_id, created_at),
    INDEX ix_audit_events_trace (trace_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;
