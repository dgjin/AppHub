-- Digests store the lowercase SHA-256 hex only; the API adds the sha256: prefix.
CREATE TABLE project_roots (
    id BIGINT NOT NULL AUTO_INCREMENT,
    name VARCHAR(100) NOT NULL,
    canonical_path VARCHAR(4096) COLLATE utf8mb4_0900_as_cs NOT NULL,
    path_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    enabled BIT(1) NOT NULL DEFAULT b'1',
    created_by BIGINT NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT pk_project_roots PRIMARY KEY (id),
    CONSTRAINT uk_project_roots_path_hash UNIQUE (path_hash),
    CONSTRAINT ck_project_roots_name CHECK (CHAR_LENGTH(TRIM(name)) > 0),
    CONSTRAINT ck_project_roots_path CHECK (CHAR_LENGTH(canonical_path) > 0),
    CONSTRAINT ck_project_roots_hash CHECK (REGEXP_LIKE(path_hash, '^[a-f0-9]{64}$', 'c')),
    CONSTRAINT ck_project_roots_version CHECK (version >= 0),
    CONSTRAINT fk_project_roots_creator FOREIGN KEY (created_by) REFERENCES app_users (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_project_roots_creator (created_by),
    INDEX ix_project_roots_enabled (enabled)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE projects (
    id BIGINT NOT NULL AUTO_INCREMENT,
    root_id BIGINT NOT NULL,
    name VARCHAR(200) NOT NULL,
    relative_path VARCHAR(1024) COLLATE utf8mb4_0900_as_cs NOT NULL,
    path_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    ecosystem VARCHAR(16) COLLATE utf8mb4_0900_as_cs NOT NULL DEFAULT 'UNKNOWN',
    framework VARCHAR(100) NULL,
    description VARCHAR(4000) NOT NULL DEFAULT '',
    detected_version VARCHAR(100) COLLATE utf8mb4_0900_as_cs NULL,
    git_branch VARCHAR(200) COLLATE utf8mb4_0900_as_cs NULL,
    archived BIT(1) NOT NULL DEFAULT b'0',
    scan_status VARCHAR(16) COLLATE utf8mb4_0900_as_cs NOT NULL DEFAULT 'PENDING',
    last_scanned_at DATETIME(6) NULL,
    version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT pk_projects PRIMARY KEY (id),
    CONSTRAINT uk_projects_root_path UNIQUE (root_id, path_hash),
    CONSTRAINT uk_projects_id_root UNIQUE (id, root_id),
    CONSTRAINT ck_projects_name CHECK (CHAR_LENGTH(TRIM(name)) > 0),
    CONSTRAINT ck_projects_path CHECK (CHAR_LENGTH(relative_path) > 0),
    CONSTRAINT ck_projects_hash CHECK (REGEXP_LIKE(path_hash, '^[a-f0-9]{64}$', 'c')),
    CONSTRAINT ck_projects_ecosystem CHECK (ecosystem IN ('NODE', 'JAVA', 'PYTHON', 'GO', 'RUST', 'OTHER', 'UNKNOWN')),
    CONSTRAINT ck_projects_scan_status CHECK (scan_status IN ('PENDING', 'SCANNING', 'SUCCEEDED', 'FAILED', 'UNKNOWN')),
    CONSTRAINT ck_projects_version CHECK (version >= 0),
    CONSTRAINT fk_projects_root FOREIGN KEY (root_id) REFERENCES project_roots (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_projects_ecosystem (ecosystem),
    INDEX ix_projects_archived (archived)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE project_members (
    id BIGINT NOT NULL AUTO_INCREMENT,
    project_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    project_role VARCHAR(16) COLLATE utf8mb4_0900_as_cs NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT pk_project_members PRIMARY KEY (id),
    CONSTRAINT uk_project_members_user UNIQUE (project_id, user_id),
    CONSTRAINT uk_project_members_project_id UNIQUE (project_id, id),
    CONSTRAINT ck_project_members_role CHECK (project_role IN ('VIEWER', 'OPERATOR', 'MAINTAINER')),
    CONSTRAINT ck_project_members_version CHECK (version >= 0),
    CONSTRAINT fk_project_members_project FOREIGN KEY (project_id) REFERENCES projects (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_project_members_user FOREIGN KEY (user_id) REFERENCES app_users (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_project_members_user (user_id, project_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE project_member_capabilities (
    member_id BIGINT NOT NULL,
    capability VARCHAR(32) COLLATE utf8mb4_0900_as_cs NOT NULL,
    CONSTRAINT pk_project_member_capabilities PRIMARY KEY (member_id, capability),
    CONSTRAINT ck_project_member_capabilities_value CHECK (capability IN (
        'SECRET_USE', 'SECRET_MANAGE', 'SECRET_REVEAL', 'DEPLOY_NONPROD', 'DEPLOY_PROD', 'CLEANUP'
    )),
    CONSTRAINT fk_project_member_capabilities_member FOREIGN KEY (member_id) REFERENCES project_members (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE project_scripts (
    id BIGINT NOT NULL AUTO_INCREMENT,
    project_id BIGINT NOT NULL,
    name VARCHAR(100) COLLATE utf8mb4_0900_as_cs NOT NULL,
    display_name VARCHAR(200) NOT NULL,
    current_version_id BIGINT NULL,
    enabled BIT(1) NOT NULL DEFAULT b'0',
    archived BIT(1) NOT NULL DEFAULT b'0',
    version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT pk_project_scripts PRIMARY KEY (id),
    CONSTRAINT uk_project_scripts_name UNIQUE (project_id, name),
    CONSTRAINT uk_project_scripts_project_id UNIQUE (project_id, id),
    CONSTRAINT ck_project_scripts_name CHECK (REGEXP_LIKE(name, '^[A-Za-z0-9][A-Za-z0-9._-]*$', 'c')),
    CONSTRAINT ck_project_scripts_display_name CHECK (CHAR_LENGTH(TRIM(display_name)) > 0),
    CONSTRAINT ck_project_scripts_version CHECK (version >= 0),
    CONSTRAINT ck_project_scripts_enabled_head CHECK (enabled = b'0' OR current_version_id IS NOT NULL),
    CONSTRAINT fk_project_scripts_project FOREIGN KEY (project_id) REFERENCES projects (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_project_scripts_head (project_id, id, current_version_id),
    INDEX ix_project_scripts_visibility (project_id, archived, enabled)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE script_versions (
    id BIGINT NOT NULL AUTO_INCREMENT,
    project_id BIGINT NOT NULL,
    script_id BIGINT NOT NULL,
    version_no BIGINT NOT NULL,
    executable VARCHAR(1024) COLLATE utf8mb4_0900_as_cs NOT NULL,
    args_template JSON NOT NULL,
    parameter_schema JSON NOT NULL,
    cwd_relative_path VARCHAR(1024) COLLATE utf8mb4_0900_as_cs NOT NULL,
    kind VARCHAR(16) COLLATE utf8mb4_0900_as_cs NOT NULL,
    sensitive_category VARCHAR(16) COLLATE utf8mb4_0900_as_cs NOT NULL,
    timeout_seconds INT NOT NULL,
    source_file VARCHAR(1024) COLLATE utf8mb4_0900_as_cs NULL,
    manifest_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    storage_key VARCHAR(255) COLLATE utf8mb4_0900_as_cs NOT NULL,
    created_by BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    CONSTRAINT pk_script_versions PRIMARY KEY (id),
    CONSTRAINT uk_script_versions_number UNIQUE (project_id, script_id, version_no),
    CONSTRAINT uk_script_versions_project_id UNIQUE (project_id, id),
    CONSTRAINT uk_script_versions_identity_id UNIQUE (project_id, script_id, id),
    CONSTRAINT ck_script_versions_number CHECK (version_no >= 1),
    CONSTRAINT ck_script_versions_executable CHECK (CHAR_LENGTH(executable) > 0),
    CONSTRAINT ck_script_versions_args CHECK (JSON_TYPE(args_template) = 'ARRAY' AND JSON_LENGTH(args_template) <= 128),
    CONSTRAINT ck_script_versions_parameters CHECK (JSON_TYPE(parameter_schema) = 'OBJECT'),
    CONSTRAINT ck_script_versions_cwd CHECK (CHAR_LENGTH(cwd_relative_path) > 0),
    CONSTRAINT ck_script_versions_source CHECK (source_file IS NULL OR CHAR_LENGTH(source_file) > 0),
    CONSTRAINT ck_script_versions_kind CHECK (kind IN ('COMMAND', 'SERVICE')),
    CONSTRAINT ck_script_versions_category CHECK (sensitive_category IN ('GENERAL', 'DEPLOY', 'CLEANUP')),
    CONSTRAINT ck_script_versions_timeout CHECK (timeout_seconds BETWEEN 1 AND 86400),
    CONSTRAINT ck_script_versions_digest CHECK (REGEXP_LIKE(manifest_digest, '^[a-f0-9]{64}$', 'c')),
    CONSTRAINT ck_script_versions_storage CHECK (CHAR_LENGTH(storage_key) > 0),
    CONSTRAINT fk_script_versions_project FOREIGN KEY (project_id) REFERENCES projects (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_script_versions_script FOREIGN KEY (project_id, script_id) REFERENCES project_scripts (project_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_script_versions_creator FOREIGN KEY (created_by) REFERENCES app_users (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_script_versions_creator (created_by)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE tags (
    id BIGINT NOT NULL AUTO_INCREMENT,
    name VARCHAR(40) NOT NULL,
    CONSTRAINT pk_tags PRIMARY KEY (id),
    CONSTRAINT uk_tags_name UNIQUE (name),
    CONSTRAINT ck_tags_name CHECK (CHAR_LENGTH(TRIM(name)) > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE project_tags (
    project_id BIGINT NOT NULL,
    tag_id BIGINT NOT NULL,
    CONSTRAINT pk_project_tags PRIMARY KEY (project_id, tag_id),
    CONSTRAINT fk_project_tags_project FOREIGN KEY (project_id) REFERENCES projects (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_project_tags_tag FOREIGN KEY (tag_id) REFERENCES tags (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_project_tags_tag (tag_id, project_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE user_favorites (
    user_id BIGINT NOT NULL,
    project_id BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    CONSTRAINT pk_user_favorites PRIMARY KEY (user_id, project_id),
    CONSTRAINT fk_user_favorites_user FOREIGN KEY (user_id) REFERENCES app_users (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_user_favorites_project FOREIGN KEY (project_id) REFERENCES projects (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_user_favorites_project (project_id, user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE portal_configs (
    project_id BIGINT NOT NULL,
    title VARCHAR(200) NOT NULL,
    description VARCHAR(4000) NOT NULL DEFAULT '',
    category VARCHAR(64) NOT NULL DEFAULT '',
    icon_type VARCHAR(16) COLLATE utf8mb4_0900_as_cs NOT NULL DEFAULT 'DEFAULT',
    external_url VARCHAR(2048) COLLATE utf8mb4_0900_as_cs NULL,
    doc_url VARCHAR(2048) COLLATE utf8mb4_0900_as_cs NULL,
    published BIT(1) NOT NULL DEFAULT b'0',
    access_level VARCHAR(32) COLLATE utf8mb4_0900_as_cs NOT NULL DEFAULT 'PROJECT_MEMBERS',
    badge VARCHAR(40) NULL,
    version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT pk_portal_configs PRIMARY KEY (project_id),
    CONSTRAINT ck_portal_configs_title CHECK (CHAR_LENGTH(TRIM(title)) > 0),
    CONSTRAINT ck_portal_configs_icon CHECK (icon_type IN ('DEFAULT', 'CODE', 'WEB', 'SERVICE', 'DATABASE')),
    CONSTRAINT ck_portal_configs_access CHECK (access_level = 'PROJECT_MEMBERS'),
    CONSTRAINT ck_portal_configs_version CHECK (version >= 0),
    CONSTRAINT fk_portal_configs_project FOREIGN KEY (project_id) REFERENCES projects (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_portal_configs_published_category (published, category, project_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE project_configs (
    id BIGINT NOT NULL AUTO_INCREMENT,
    project_id BIGINT NOT NULL,
    relative_path VARCHAR(1024) COLLATE utf8mb4_0900_as_cs NOT NULL,
    path_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    current_version_id BIGINT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT pk_project_configs PRIMARY KEY (id),
    CONSTRAINT uk_project_configs_path UNIQUE (project_id, path_hash),
    CONSTRAINT uk_project_configs_project_id UNIQUE (project_id, id),
    CONSTRAINT ck_project_configs_path CHECK (CHAR_LENGTH(relative_path) > 0),
    CONSTRAINT ck_project_configs_hash CHECK (REGEXP_LIKE(path_hash, '^[a-f0-9]{64}$', 'c')),
    CONSTRAINT ck_project_configs_version CHECK (version >= 0),
    CONSTRAINT ck_project_configs_head CHECK (version = 0 OR current_version_id IS NOT NULL),
    CONSTRAINT fk_project_configs_project FOREIGN KEY (project_id) REFERENCES projects (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_project_configs_head (project_id, id, current_version_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE config_versions (
    id BIGINT NOT NULL AUTO_INCREMENT,
    project_id BIGINT NOT NULL,
    config_id BIGINT NOT NULL,
    version_no BIGINT NOT NULL,
    content_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    storage_key VARCHAR(255) COLLATE utf8mb4_0900_as_cs NOT NULL,
    created_by BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    CONSTRAINT pk_config_versions PRIMARY KEY (id),
    CONSTRAINT uk_config_versions_number UNIQUE (project_id, config_id, version_no),
    CONSTRAINT uk_config_versions_project_id UNIQUE (project_id, id),
    CONSTRAINT uk_config_versions_identity_id UNIQUE (project_id, config_id, id),
    CONSTRAINT ck_config_versions_number CHECK (version_no >= 1),
    CONSTRAINT ck_config_versions_digest CHECK (REGEXP_LIKE(content_digest, '^[a-f0-9]{64}$', 'c')),
    CONSTRAINT ck_config_versions_storage CHECK (CHAR_LENGTH(storage_key) > 0),
    CONSTRAINT fk_config_versions_project FOREIGN KEY (project_id) REFERENCES projects (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_config_versions_config FOREIGN KEY (project_id, config_id) REFERENCES project_configs (project_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_config_versions_creator FOREIGN KEY (created_by) REFERENCES app_users (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_config_versions_creator (created_by)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE project_secrets (
    id BIGINT NOT NULL AUTO_INCREMENT,
    project_id BIGINT NOT NULL,
    name VARCHAR(128) COLLATE utf8mb4_0900_as_cs NOT NULL,
    current_version_id BIGINT NULL,
    deleted BIT(1) NOT NULL DEFAULT b'0',
    version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT pk_project_secrets PRIMARY KEY (id),
    CONSTRAINT uk_project_secrets_name UNIQUE (project_id, name),
    CONSTRAINT uk_project_secrets_project_id UNIQUE (project_id, id),
    CONSTRAINT ck_project_secrets_name CHECK (REGEXP_LIKE(name, '^[A-Za-z_][A-Za-z0-9_.-]*$', 'c')),
    CONSTRAINT ck_project_secrets_version CHECK (version >= 0),
    CONSTRAINT ck_project_secrets_head CHECK (version = 0 OR deleted = b'1' OR current_version_id IS NOT NULL),
    CONSTRAINT fk_project_secrets_project FOREIGN KEY (project_id) REFERENCES projects (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_project_secrets_head (project_id, id, current_version_id),
    INDEX ix_project_secrets_deleted (project_id, deleted)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE secret_versions (
    id BIGINT NOT NULL AUTO_INCREMENT,
    project_id BIGINT NOT NULL,
    secret_id BIGINT NOT NULL,
    version_no BIGINT NOT NULL,
    storage_key VARCHAR(255) COLLATE utf8mb4_0900_as_cs NOT NULL,
    ciphertext_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    encryption_key_ref VARCHAR(255) COLLATE utf8mb4_0900_as_cs NOT NULL,
    created_by BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    CONSTRAINT pk_secret_versions PRIMARY KEY (id),
    CONSTRAINT uk_secret_versions_number UNIQUE (project_id, secret_id, version_no),
    CONSTRAINT uk_secret_versions_project_id UNIQUE (project_id, id),
    CONSTRAINT uk_secret_versions_identity_id UNIQUE (project_id, secret_id, id),
    CONSTRAINT ck_secret_versions_number CHECK (version_no >= 1),
    CONSTRAINT ck_secret_versions_storage CHECK (CHAR_LENGTH(storage_key) > 0),
    CONSTRAINT ck_secret_versions_digest CHECK (REGEXP_LIKE(ciphertext_digest, '^[a-f0-9]{64}$', 'c')),
    CONSTRAINT ck_secret_versions_key_ref CHECK (CHAR_LENGTH(encryption_key_ref) > 0),
    CONSTRAINT fk_secret_versions_project FOREIGN KEY (project_id) REFERENCES projects (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_secret_versions_secret FOREIGN KEY (project_id, secret_id) REFERENCES project_secrets (project_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_secret_versions_creator FOREIGN KEY (created_by) REFERENCES app_users (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_secret_versions_creator (created_by)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE config_version_secret_refs (
    project_id BIGINT NOT NULL,
    config_version_id BIGINT NOT NULL,
    field_key VARCHAR(128) COLLATE utf8mb4_0900_as_cs NOT NULL,
    secret_id BIGINT NOT NULL,
    secret_version_id BIGINT NOT NULL,
    CONSTRAINT pk_config_version_secret_refs PRIMARY KEY (project_id, config_version_id, field_key),
    CONSTRAINT ck_config_version_secret_refs_field CHECK (REGEXP_LIKE(field_key, '^[A-Za-z_][A-Za-z0-9_.-]*$', 'c')),
    CONSTRAINT fk_config_version_secret_refs_project FOREIGN KEY (project_id) REFERENCES projects (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_config_version_secret_refs_config FOREIGN KEY (project_id, config_version_id) REFERENCES config_versions (project_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_config_version_secret_refs_secret FOREIGN KEY (project_id, secret_id, secret_version_id) REFERENCES secret_versions (project_id, secret_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_config_version_secret_refs_secret (project_id, secret_id, secret_version_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE deployment_targets (
    id BIGINT NOT NULL AUTO_INCREMENT,
    project_id BIGINT NOT NULL,
    environment VARCHAR(16) COLLATE utf8mb4_0900_as_cs NOT NULL,
    driver VARCHAR(16) COLLATE utf8mb4_0900_as_cs NOT NULL,
    build_script_version_id BIGINT NOT NULL,
    start_script_version_id BIGINT NOT NULL,
    artifact_path VARCHAR(1024) COLLATE utf8mb4_0900_as_cs NOT NULL,
    port INT NOT NULL,
    health_path VARCHAR(1024) COLLATE utf8mb4_0900_as_cs NOT NULL,
    health_timeout_seconds INT NOT NULL,
    active_release_id BIGINT NULL,
    active_job_id BIGINT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT pk_deployment_targets PRIMARY KEY (id),
    CONSTRAINT uk_deployment_targets_environment UNIQUE (project_id, environment),
    CONSTRAINT uk_deployment_targets_project_id UNIQUE (project_id, id),
    CONSTRAINT ck_deployment_targets_environment CHECK (environment IN ('DEVELOPMENT', 'STAGING', 'PRODUCTION')),
    CONSTRAINT ck_deployment_targets_driver CHECK (driver IN ('LOCAL_PROCESS', 'CONTAINER')),
    CONSTRAINT ck_deployment_targets_artifact CHECK (CHAR_LENGTH(artifact_path) > 0),
    CONSTRAINT ck_deployment_targets_port CHECK (port BETWEEN 1 AND 65535),
    CONSTRAINT ck_deployment_targets_health_path CHECK (CHAR_LENGTH(health_path) > 0 AND LEFT(health_path, 1) = '/' AND LEFT(health_path, 2) <> '//'),
    CONSTRAINT ck_deployment_targets_health_timeout CHECK (health_timeout_seconds BETWEEN 1 AND 300),
    CONSTRAINT ck_deployment_targets_version CHECK (version >= 0),
    CONSTRAINT fk_deployment_targets_project FOREIGN KEY (project_id) REFERENCES projects (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_deployment_targets_build FOREIGN KEY (project_id, build_script_version_id) REFERENCES script_versions (project_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_deployment_targets_start FOREIGN KEY (project_id, start_script_version_id) REFERENCES script_versions (project_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_deployment_targets_build (project_id, build_script_version_id),
    INDEX ix_deployment_targets_start (project_id, start_script_version_id),
    INDEX ix_deployment_targets_active_release (project_id, id, active_release_id),
    INDEX ix_deployment_targets_active_job (project_id, id, active_job_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE cleanup_plans (
    id BIGINT NOT NULL AUTO_INCREMENT,
    project_id BIGINT NOT NULL,
    created_by BIGINT NOT NULL,
    version CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    project_version BIGINT NOT NULL,
    estimated_bytes BIGINT NULL,
    created_at DATETIME(6) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    CONSTRAINT pk_cleanup_plans PRIMARY KEY (id),
    CONSTRAINT uk_cleanup_plans_project_id UNIQUE (project_id, id),
    CONSTRAINT ck_cleanup_plans_version CHECK (REGEXP_LIKE(version, '^[a-f0-9]{64}$', 'c')),
    CONSTRAINT ck_cleanup_plans_project_version CHECK (project_version >= 0),
    CONSTRAINT ck_cleanup_plans_estimate CHECK (estimated_bytes IS NULL OR estimated_bytes >= 0),
    CONSTRAINT ck_cleanup_plans_expiry CHECK (expires_at > created_at),
    CONSTRAINT fk_cleanup_plans_project FOREIGN KEY (project_id) REFERENCES projects (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_cleanup_plans_creator FOREIGN KEY (created_by) REFERENCES app_users (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_cleanup_plans_project_created (project_id, created_at),
    INDEX ix_cleanup_plans_creator (created_by),
    INDEX ix_cleanup_plans_expiry (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE cleanup_plan_items (
    project_id BIGINT NOT NULL,
    plan_id BIGINT NOT NULL,
    item_no INT NOT NULL,
    target VARCHAR(64) COLLATE utf8mb4_0900_as_cs NOT NULL,
    relative_path VARCHAR(1024) COLLATE utf8mb4_0900_as_cs NOT NULL,
    object_identity VARCHAR(256) COLLATE utf8mb4_0900_as_cs NULL,
    state_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    referenced_versions JSON NOT NULL,
    estimated_bytes BIGINT NULL,
    error_code VARCHAR(100) COLLATE utf8mb4_0900_as_cs NULL,
    CONSTRAINT pk_cleanup_plan_items PRIMARY KEY (project_id, plan_id, item_no),
    CONSTRAINT ck_cleanup_plan_items_number CHECK (item_no >= 0),
    CONSTRAINT ck_cleanup_plan_items_target CHECK (REGEXP_LIKE(target, '^[A-Za-z0-9_-]+$', 'c')),
    CONSTRAINT ck_cleanup_plan_items_path CHECK (CHAR_LENGTH(relative_path) > 0),
    CONSTRAINT ck_cleanup_plan_items_identity CHECK (object_identity IS NULL OR CHAR_LENGTH(object_identity) > 0),
    CONSTRAINT ck_cleanup_plan_items_digest CHECK (state_digest IS NULL OR REGEXP_LIKE(state_digest, '^[a-f0-9]{64}$', 'c')),
    CONSTRAINT ck_cleanup_plan_items_refs CHECK (JSON_TYPE(referenced_versions) = 'ARRAY'),
    CONSTRAINT ck_cleanup_plan_items_estimate CHECK (estimated_bytes IS NULL OR estimated_bytes >= 0),
    CONSTRAINT ck_cleanup_plan_items_measurement CHECK (
        error_code IS NOT NULL OR (object_identity IS NOT NULL AND state_digest IS NOT NULL AND estimated_bytes IS NOT NULL)
    ),
    CONSTRAINT fk_cleanup_plan_items_project FOREIGN KEY (project_id) REFERENCES projects (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_cleanup_plan_items_plan FOREIGN KEY (project_id, plan_id) REFERENCES cleanup_plans (project_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE runner_instances (
    id BIGINT NOT NULL AUTO_INCREMENT,
    identity_key VARCHAR(128) COLLATE utf8mb4_0900_as_cs NOT NULL,
    generation BIGINT NOT NULL DEFAULT 0,
    started_at DATETIME(6) NOT NULL,
    heartbeat_at DATETIME(6) NOT NULL,
    status VARCHAR(16) COLLATE utf8mb4_0900_as_cs NOT NULL,
    CONSTRAINT pk_runner_instances PRIMARY KEY (id),
    CONSTRAINT uk_runner_instances_identity UNIQUE (identity_key),
    CONSTRAINT ck_runner_instances_identity CHECK (CHAR_LENGTH(identity_key) > 0),
    CONSTRAINT ck_runner_instances_generation CHECK (generation >= 0),
    CONSTRAINT ck_runner_instances_status CHECK (status IN ('STARTING', 'RUNNING', 'STOPPING', 'STOPPED', 'FAILED', 'UNKNOWN')),
    CONSTRAINT ck_runner_instances_heartbeat CHECK (heartbeat_at >= started_at),
    INDEX ix_runner_instances_status_heartbeat (status, heartbeat_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE execution_jobs (
    id BIGINT NOT NULL AUTO_INCREMENT,
    project_id BIGINT NULL,
    root_id BIGINT NOT NULL,
    target_id BIGINT NULL,
    script_id BIGINT NULL,
    script_version_id BIGINT NULL,
    build_script_version_id BIGINT NULL,
    start_script_version_id BIGINT NULL,
    config_version_id BIGINT NULL,
    cleanup_plan_id BIGINT NULL,
    type VARCHAR(16) COLLATE utf8mb4_0900_as_cs NOT NULL,
    status VARCHAR(16) COLLATE utf8mb4_0900_as_cs NOT NULL DEFAULT 'QUEUED',
    payload JSON NOT NULL,
    requested_by BIGINT NOT NULL,
    idempotency_scope VARCHAR(32) COLLATE utf8mb4_0900_as_cs NOT NULL,
    idempotency_key VARCHAR(128) COLLATE utf8mb4_0900_as_cs NOT NULL,
    request_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    lease_owner VARCHAR(128) COLLATE utf8mb4_0900_as_cs NULL,
    lease_generation BIGINT NOT NULL DEFAULT 0,
    lease_until DATETIME(6) NULL,
    cancel_requested BIT(1) NOT NULL DEFAULT b'0',
    started_at DATETIME(6) NULL,
    finished_at DATETIME(6) NULL,
    exit_code INT NULL,
    error_code VARCHAR(100) COLLATE utf8mb4_0900_as_cs NULL,
    log_key VARCHAR(255) COLLATE utf8mb4_0900_as_cs NULL,
    trace_id VARCHAR(64) COLLATE utf8mb4_0900_as_cs NOT NULL,
    created_at DATETIME(6) NOT NULL,
    CONSTRAINT pk_execution_jobs PRIMARY KEY (id),
    CONSTRAINT uk_execution_jobs_project_id UNIQUE (project_id, id),
    CONSTRAINT uk_execution_jobs_target_id UNIQUE (project_id, target_id, id),
    CONSTRAINT uk_execution_jobs_idempotency UNIQUE (requested_by, idempotency_scope, type, idempotency_key),
    CONSTRAINT uk_execution_jobs_cleanup_plan UNIQUE (cleanup_plan_id),
    CONSTRAINT ck_execution_jobs_type CHECK (type IN ('SCAN', 'COMMAND', 'SERVICE', 'STOP', 'CLEANUP', 'DEPLOY', 'ROLLBACK', 'HEALTH_CHECK')),
    CONSTRAINT ck_execution_jobs_status CHECK (status IN ('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT', 'UNKNOWN')),
    CONSTRAINT ck_execution_jobs_project_scope CHECK (
        (type = 'SCAN' AND project_id IS NULL) OR (type <> 'SCAN' AND project_id IS NOT NULL)
    ),
    CONSTRAINT ck_execution_jobs_script_refs CHECK (
        (type IN ('COMMAND', 'SERVICE') AND script_id IS NOT NULL AND script_version_id IS NOT NULL)
        OR (type NOT IN ('COMMAND', 'SERVICE') AND script_id IS NULL AND script_version_id IS NULL)
    ),
    CONSTRAINT ck_execution_jobs_target_ref CHECK (
        (type IN ('DEPLOY', 'ROLLBACK', 'HEALTH_CHECK') AND target_id IS NOT NULL)
        OR (type IN ('SCAN', 'COMMAND', 'SERVICE', 'CLEANUP') AND target_id IS NULL)
        OR type = 'STOP'
    ),
    CONSTRAINT ck_execution_jobs_build_start_refs CHECK (
        (type IN ('DEPLOY', 'ROLLBACK') AND build_script_version_id IS NOT NULL AND start_script_version_id IS NOT NULL)
        OR (type NOT IN ('DEPLOY', 'ROLLBACK') AND build_script_version_id IS NULL AND start_script_version_id IS NULL)
    ),
    CONSTRAINT ck_execution_jobs_config_ref CHECK (
        (type IN ('DEPLOY', 'ROLLBACK') AND config_version_id IS NOT NULL)
        OR type IN ('COMMAND', 'SERVICE')
        OR (type IN ('SCAN', 'STOP', 'CLEANUP', 'HEALTH_CHECK') AND config_version_id IS NULL)
    ),
    CONSTRAINT ck_execution_jobs_cleanup_ref CHECK (
        (type = 'CLEANUP' AND cleanup_plan_id IS NOT NULL)
        OR (type <> 'CLEANUP' AND cleanup_plan_id IS NULL)
    ),
    CONSTRAINT ck_execution_jobs_idempotency_scope CHECK (
        (type = 'SCAN' AND project_id IS NULL AND idempotency_scope =
            CONCAT(_utf8mb4'root:', CAST(root_id AS CHAR CHARACTER SET utf8mb4)) COLLATE utf8mb4_0900_as_cs)
        OR (type <> 'SCAN' AND project_id IS NOT NULL AND idempotency_scope =
            CONCAT(_utf8mb4'project:', CAST(project_id AS CHAR CHARACTER SET utf8mb4)) COLLATE utf8mb4_0900_as_cs)
    ),
    CONSTRAINT ck_execution_jobs_idempotency_key CHECK (REGEXP_LIKE(idempotency_key, '^[A-Za-z0-9._:-]+$', 'c')),
    CONSTRAINT ck_execution_jobs_request_hash CHECK (REGEXP_LIKE(request_hash, '^[a-f0-9]{64}$', 'c')),
    CONSTRAINT ck_execution_jobs_payload CHECK (JSON_TYPE(payload) = 'OBJECT'),
    CONSTRAINT ck_execution_jobs_lease_generation CHECK (lease_generation >= 0),
    CONSTRAINT ck_execution_jobs_lease CHECK (
        (lease_owner IS NULL AND lease_until IS NULL)
        OR (lease_owner IS NOT NULL AND CHAR_LENGTH(lease_owner) > 0 AND lease_until IS NOT NULL)
    ),
    CONSTRAINT ck_execution_jobs_started CHECK (started_at IS NULL OR started_at >= created_at),
    CONSTRAINT ck_execution_jobs_finished CHECK (
        finished_at IS NULL OR (finished_at >= created_at AND (started_at IS NULL OR finished_at >= started_at))
    ),
    CONSTRAINT ck_execution_jobs_log CHECK (log_key IS NULL OR CHAR_LENGTH(log_key) > 0),
    CONSTRAINT ck_execution_jobs_trace CHECK (CHAR_LENGTH(trace_id) > 0),
    CONSTRAINT fk_execution_jobs_project FOREIGN KEY (project_id) REFERENCES projects (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_execution_jobs_root FOREIGN KEY (root_id) REFERENCES project_roots (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_execution_jobs_project_root FOREIGN KEY (project_id, root_id) REFERENCES projects (id, root_id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_execution_jobs_target FOREIGN KEY (project_id, target_id) REFERENCES deployment_targets (project_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_execution_jobs_script FOREIGN KEY (project_id, script_id, script_version_id) REFERENCES script_versions (project_id, script_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_execution_jobs_build FOREIGN KEY (project_id, build_script_version_id) REFERENCES script_versions (project_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_execution_jobs_start FOREIGN KEY (project_id, start_script_version_id) REFERENCES script_versions (project_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_execution_jobs_config FOREIGN KEY (project_id, config_version_id) REFERENCES config_versions (project_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_execution_jobs_cleanup FOREIGN KEY (project_id, cleanup_plan_id) REFERENCES cleanup_plans (project_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_execution_jobs_requester FOREIGN KEY (requested_by) REFERENCES app_users (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_execution_jobs_lease_owner FOREIGN KEY (lease_owner) REFERENCES runner_instances (identity_key)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_execution_jobs_queue (status, created_at, id),
    INDEX ix_execution_jobs_project_created (project_id, created_at),
    INDEX ix_execution_jobs_root_created (root_id, created_at),
    INDEX ix_execution_jobs_project_root (project_id, root_id),
    INDEX ix_execution_jobs_script (project_id, script_id, script_version_id),
    INDEX ix_execution_jobs_build (project_id, build_script_version_id),
    INDEX ix_execution_jobs_start (project_id, start_script_version_id),
    INDEX ix_execution_jobs_config (project_id, config_version_id),
    INDEX ix_execution_jobs_cleanup (project_id, cleanup_plan_id),
    INDEX ix_execution_jobs_lease_owner (lease_owner),
    INDEX ix_execution_jobs_lease_until (lease_until),
    INDEX ix_execution_jobs_trace (trace_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE service_instances (
    id BIGINT NOT NULL AUTO_INCREMENT,
    project_id BIGINT NOT NULL,
    target_id BIGINT NULL,
    job_id BIGINT NOT NULL,
    runner_id BIGINT NOT NULL,
    execution_token VARCHAR(128) COLLATE utf8mb4_0900_as_cs NOT NULL,
    pid BIGINT NULL,
    process_started_at DATETIME(6) NULL,
    host_boot_id VARCHAR(128) COLLATE utf8mb4_0900_as_cs NULL,
    process_group_id BIGINT NULL,
    run_as VARCHAR(128) COLLATE utf8mb4_0900_as_cs NOT NULL,
    desired_state VARCHAR(16) COLLATE utf8mb4_0900_as_cs NOT NULL DEFAULT 'RUNNING',
    status VARCHAR(16) COLLATE utf8mb4_0900_as_cs NOT NULL DEFAULT 'STARTING',
    port INT NULL,
    observed_at DATETIME(6) NULL,
    health_status VARCHAR(16) COLLATE utf8mb4_0900_as_cs NOT NULL DEFAULT 'UNKNOWN',
    health_checked_at DATETIME(6) NULL,
    health_latency_ms BIGINT NULL,
    health_error_code VARCHAR(100) COLLATE utf8mb4_0900_as_cs NULL,
    version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT pk_service_instances PRIMARY KEY (id),
    CONSTRAINT uk_service_instances_project_id UNIQUE (project_id, id),
    CONSTRAINT uk_service_instances_target_id UNIQUE (project_id, target_id, id),
    CONSTRAINT uk_service_instances_job_id UNIQUE (project_id, target_id, job_id, id),
    CONSTRAINT uk_service_instances_token UNIQUE (execution_token),
    CONSTRAINT ck_service_instances_token CHECK (CHAR_LENGTH(execution_token) > 0),
    CONSTRAINT ck_service_instances_pid CHECK (pid IS NULL OR pid > 0),
    CONSTRAINT ck_service_instances_process_group CHECK (process_group_id IS NULL OR process_group_id > 0),
    CONSTRAINT ck_service_instances_process_identity CHECK (
        (pid IS NULL AND process_started_at IS NULL AND host_boot_id IS NULL AND process_group_id IS NULL)
        OR (pid IS NOT NULL AND process_started_at IS NOT NULL AND host_boot_id IS NOT NULL
            AND CHAR_LENGTH(host_boot_id) > 0 AND process_group_id IS NOT NULL)
    ),
    CONSTRAINT ck_service_instances_run_as CHECK (CHAR_LENGTH(run_as) > 0),
    CONSTRAINT ck_service_instances_desired CHECK (desired_state IN ('RUNNING', 'STOPPED')),
    CONSTRAINT ck_service_instances_status CHECK (status IN ('STARTING', 'RUNNING', 'STOPPING', 'STOPPED', 'FAILED', 'UNKNOWN')),
    CONSTRAINT ck_service_instances_port CHECK (port IS NULL OR port BETWEEN 1 AND 65535),
    CONSTRAINT ck_service_instances_health CHECK (health_status IN ('UP', 'DOWN', 'UNKNOWN')),
    CONSTRAINT ck_service_instances_health_time CHECK (health_status = 'UNKNOWN' OR health_checked_at IS NOT NULL),
    CONSTRAINT ck_service_instances_latency CHECK (health_latency_ms IS NULL OR health_latency_ms >= 0),
    CONSTRAINT ck_service_instances_version CHECK (version >= 0),
    CONSTRAINT fk_service_instances_project FOREIGN KEY (project_id) REFERENCES projects (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_service_instances_target FOREIGN KEY (project_id, target_id) REFERENCES deployment_targets (project_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_service_instances_job FOREIGN KEY (project_id, job_id) REFERENCES execution_jobs (project_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_service_instances_target_job FOREIGN KEY (project_id, target_id, job_id) REFERENCES execution_jobs (project_id, target_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_service_instances_runner FOREIGN KEY (runner_id) REFERENCES runner_instances (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_service_instances_project_status (project_id, status),
    INDEX ix_service_instances_job (project_id, job_id),
    INDEX ix_service_instances_runner (runner_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE releases (
    id BIGINT NOT NULL AUTO_INCREMENT,
    project_id BIGINT NOT NULL,
    target_id BIGINT NOT NULL,
    version_label VARCHAR(128) COLLATE utf8mb4_0900_as_cs NOT NULL,
    source_revision VARCHAR(200) COLLATE utf8mb4_0900_as_cs NOT NULL,
    artifact_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    storage_key VARCHAR(255) COLLATE utf8mb4_0900_as_cs NOT NULL,
    build_script_version_id BIGINT NOT NULL,
    start_script_version_id BIGINT NOT NULL,
    config_version_id BIGINT NOT NULL,
    verified BIT(1) NOT NULL DEFAULT b'0',
    created_at DATETIME(6) NOT NULL,
    CONSTRAINT pk_releases PRIMARY KEY (id),
    CONSTRAINT uk_releases_target_version UNIQUE (target_id, version_label),
    CONSTRAINT uk_releases_project_id UNIQUE (project_id, id),
    CONSTRAINT uk_releases_target_id UNIQUE (project_id, target_id, id),
    CONSTRAINT uk_releases_target_config UNIQUE (project_id, target_id, id, config_version_id),
    CONSTRAINT ck_releases_label CHECK (REGEXP_LIKE(version_label, '^[A-Za-z0-9][A-Za-z0-9._-]*$', 'c')),
    CONSTRAINT ck_releases_revision CHECK (CHAR_LENGTH(source_revision) > 0),
    CONSTRAINT ck_releases_digest CHECK (REGEXP_LIKE(artifact_digest, '^[a-f0-9]{64}$', 'c')),
    CONSTRAINT ck_releases_storage CHECK (CHAR_LENGTH(storage_key) > 0),
    CONSTRAINT fk_releases_project FOREIGN KEY (project_id) REFERENCES projects (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_releases_target FOREIGN KEY (project_id, target_id) REFERENCES deployment_targets (project_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_releases_build FOREIGN KEY (project_id, build_script_version_id) REFERENCES script_versions (project_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_releases_start FOREIGN KEY (project_id, start_script_version_id) REFERENCES script_versions (project_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_releases_config FOREIGN KEY (project_id, config_version_id) REFERENCES config_versions (project_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_releases_build (project_id, build_script_version_id),
    INDEX ix_releases_start (project_id, start_script_version_id),
    INDEX ix_releases_config (project_id, config_version_id),
    INDEX ix_releases_target_created (target_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE deployments (
    id BIGINT NOT NULL AUTO_INCREMENT,
    project_id BIGINT NOT NULL,
    target_id BIGINT NOT NULL,
    job_id BIGINT NOT NULL,
    service_instance_id BIGINT NULL,
    release_id BIGINT NULL,
    config_version_id BIGINT NOT NULL,
    previous_release_id BIGINT NULL,
    operation VARCHAR(16) COLLATE utf8mb4_0900_as_cs NOT NULL,
    status VARCHAR(16) COLLATE utf8mb4_0900_as_cs NOT NULL DEFAULT 'QUEUED',
    requested_by BIGINT NOT NULL,
    started_at DATETIME(6) NULL,
    finished_at DATETIME(6) NULL,
    error_code VARCHAR(100) COLLATE utf8mb4_0900_as_cs NULL,
    created_at DATETIME(6) NOT NULL,
    CONSTRAINT pk_deployments PRIMARY KEY (id),
    CONSTRAINT uk_deployments_project_id UNIQUE (project_id, id),
    CONSTRAINT uk_deployments_job UNIQUE (job_id),
    CONSTRAINT ck_deployments_operation CHECK (operation IN ('DEPLOY', 'ROLLBACK')),
    CONSTRAINT ck_deployments_status CHECK (status IN ('QUEUED', 'BUILDING', 'STARTING', 'VERIFYING', 'SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT', 'UNKNOWN')),
    CONSTRAINT ck_deployments_release_config CHECK (release_id IS NULL OR config_version_id IS NOT NULL),
    CONSTRAINT ck_deployments_started CHECK (started_at IS NULL OR started_at >= created_at),
    CONSTRAINT ck_deployments_finished CHECK (
        finished_at IS NULL OR (finished_at >= created_at AND (started_at IS NULL OR finished_at >= started_at))
    ),
    CONSTRAINT fk_deployments_project FOREIGN KEY (project_id) REFERENCES projects (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_deployments_target FOREIGN KEY (project_id, target_id) REFERENCES deployment_targets (project_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_deployments_job FOREIGN KEY (project_id, target_id, job_id) REFERENCES execution_jobs (project_id, target_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_deployments_service FOREIGN KEY (project_id, target_id, service_instance_id) REFERENCES service_instances (project_id, target_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_deployments_job_service FOREIGN KEY (project_id, target_id, job_id, service_instance_id) REFERENCES service_instances (project_id, target_id, job_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_deployments_release FOREIGN KEY (project_id, target_id, release_id) REFERENCES releases (project_id, target_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_deployments_release_config FOREIGN KEY (project_id, target_id, release_id, config_version_id) REFERENCES releases (project_id, target_id, id, config_version_id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_deployments_config FOREIGN KEY (project_id, config_version_id) REFERENCES config_versions (project_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_deployments_previous_release FOREIGN KEY (project_id, target_id, previous_release_id) REFERENCES releases (project_id, target_id, id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_deployments_requester FOREIGN KEY (requested_by) REFERENCES app_users (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_deployments_target_created (target_id, created_at),
    INDEX ix_deployments_job_service (project_id, target_id, job_id, service_instance_id),
    INDEX ix_deployments_service (project_id, target_id, service_instance_id),
    INDEX ix_deployments_release_config (project_id, target_id, release_id, config_version_id),
    INDEX ix_deployments_config (project_id, config_version_id),
    INDEX ix_deployments_previous_release (project_id, target_id, previous_release_id),
    INDEX ix_deployments_requester (requested_by)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE legacy_imports (
    id BIGINT NOT NULL AUTO_INCREMENT,
    source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    requested_by BIGINT NOT NULL,
    status VARCHAR(16) COLLATE utf8mb4_0900_as_cs NOT NULL,
    summary JSON NOT NULL,
    created_at DATETIME(6) NOT NULL,
    CONSTRAINT pk_legacy_imports PRIMARY KEY (id),
    CONSTRAINT uk_legacy_imports_source_digest UNIQUE (source_digest),
    CONSTRAINT ck_legacy_imports_digest CHECK (REGEXP_LIKE(source_digest, '^[a-f0-9]{64}$', 'c')),
    CONSTRAINT ck_legacy_imports_status CHECK (status IN ('SUCCEEDED', 'PARTIAL', 'FAILED')),
    CONSTRAINT ck_legacy_imports_summary CHECK (JSON_TYPE(summary) = 'OBJECT'),
    CONSTRAINT fk_legacy_imports_requester FOREIGN KEY (requested_by) REFERENCES app_users (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_legacy_imports_requester_created (requested_by, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE legacy_project_mappings (
    id BIGINT NOT NULL AUTO_INCREMENT,
    import_id BIGINT NOT NULL,
    source_project_id VARCHAR(128) COLLATE utf8mb4_0900_as_cs NOT NULL,
    source_path_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    project_id BIGINT NOT NULL,
    CONSTRAINT pk_legacy_project_mappings PRIMARY KEY (id),
    CONSTRAINT uk_legacy_project_mappings_source UNIQUE (import_id, source_project_id),
    CONSTRAINT uk_legacy_project_mappings_project_id UNIQUE (project_id, id),
    CONSTRAINT ck_legacy_project_mappings_source CHECK (CHAR_LENGTH(source_project_id) > 0),
    CONSTRAINT ck_legacy_project_mappings_hash CHECK (REGEXP_LIKE(source_path_hash, '^[a-f0-9]{64}$', 'c')),
    CONSTRAINT fk_legacy_project_mappings_import FOREIGN KEY (import_id) REFERENCES legacy_imports (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_legacy_project_mappings_project FOREIGN KEY (project_id) REFERENCES projects (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_legacy_project_mappings_path (import_id, source_path_hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

CREATE TABLE legacy_records (
    id BIGINT NOT NULL AUTO_INCREMENT,
    import_id BIGINT NOT NULL,
    project_id BIGINT NOT NULL,
    source_record_id VARCHAR(128) COLLATE utf8mb4_0900_as_cs NOT NULL,
    kind VARCHAR(32) COLLATE utf8mb4_0900_as_cs NOT NULL,
    verified BIT(1) NOT NULL DEFAULT b'0',
    payload JSON NOT NULL,
    created_at DATETIME(6) NOT NULL,
    CONSTRAINT pk_legacy_records PRIMARY KEY (id),
    CONSTRAINT uk_legacy_records_source UNIQUE (import_id, kind, source_record_id),
    CONSTRAINT uk_legacy_records_project_id UNIQUE (project_id, id),
    CONSTRAINT ck_legacy_records_source CHECK (CHAR_LENGTH(source_record_id) > 0),
    CONSTRAINT ck_legacy_records_kind CHECK (REGEXP_LIKE(kind, '^[A-Z][A-Z0-9_]*$', 'c')),
    CONSTRAINT ck_legacy_records_unverified CHECK (verified = b'0'),
    CONSTRAINT ck_legacy_records_payload CHECK (JSON_TYPE(payload) = 'OBJECT'),
    CONSTRAINT fk_legacy_records_import FOREIGN KEY (import_id) REFERENCES legacy_imports (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_legacy_records_project FOREIGN KEY (project_id) REFERENCES projects (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_legacy_records_project_created (project_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

-- MySQL FKs are immediate: insert disabled script/version-zero heads or empty target pointers, then fill them in the same transaction.
ALTER TABLE project_scripts
    ADD CONSTRAINT fk_project_scripts_current_version FOREIGN KEY (project_id, id, current_version_id)
        REFERENCES script_versions (project_id, script_id, id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE project_configs
    ADD CONSTRAINT fk_project_configs_current_version FOREIGN KEY (project_id, id, current_version_id)
        REFERENCES config_versions (project_id, config_id, id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE project_secrets
    ADD CONSTRAINT fk_project_secrets_current_version FOREIGN KEY (project_id, id, current_version_id)
        REFERENCES secret_versions (project_id, secret_id, id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE deployment_targets
    ADD CONSTRAINT fk_deployment_targets_active_release FOREIGN KEY (project_id, id, active_release_id)
        REFERENCES releases (project_id, target_id, id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_deployment_targets_active_job FOREIGN KEY (project_id, id, active_job_id)
        REFERENCES execution_jobs (project_id, target_id, id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE audit_events
    ADD CONSTRAINT fk_audit_events_project FOREIGN KEY (project_id) REFERENCES projects (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;
