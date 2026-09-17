-- Manual portal entries plus per-target visit and like records.
-- Manual apps are global display metadata: readable by every enabled account,
-- registered/edited/deleted by ADMIN only. They may be physically deleted and
-- cascade their visit and like rows; projects are never physically deleted.
CREATE TABLE portal_custom_apps (
    id BIGINT NOT NULL AUTO_INCREMENT,
    name VARCHAR(200) NOT NULL,
    description VARCHAR(4000) NOT NULL,
    url VARCHAR(2048) COLLATE utf8mb4_0900_as_cs NOT NULL,
    category VARCHAR(64) NOT NULL DEFAULT '',
    icon_type VARCHAR(16) COLLATE utf8mb4_0900_as_cs NOT NULL DEFAULT 'AUTO',
    icon_url VARCHAR(2048) COLLATE utf8mb4_0900_as_cs NULL,
    icon_content_type VARCHAR(100) CHARACTER SET ascii COLLATE ascii_bin NULL,
    icon_bytes MEDIUMBLOB NULL,
    created_by BIGINT NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    CONSTRAINT pk_portal_custom_apps PRIMARY KEY (id),
    CONSTRAINT ck_portal_custom_apps_name CHECK (CHAR_LENGTH(TRIM(name)) > 0),
    CONSTRAINT ck_portal_custom_apps_description CHECK (CHAR_LENGTH(TRIM(description)) > 0),
    CONSTRAINT ck_portal_custom_apps_url CHECK (REGEXP_LIKE(url, '^https?://', 'c')),
    CONSTRAINT ck_portal_custom_apps_icon CHECK (icon_type IN ('AUTO', 'URL', 'UPLOAD')),
    -- Icon data must sit exactly with its declared source: AUTO has none,
    -- URL needs icon_url only, UPLOAD needs stored bytes only. UPLOAD is
    -- produced solely by the icon endpoint, never declared in a JSON body.
    CONSTRAINT ck_portal_custom_apps_icon_source CHECK (
        (icon_type = 'AUTO' AND icon_url IS NULL AND icon_content_type IS NULL AND icon_bytes IS NULL)
        OR (icon_type = 'URL' AND icon_url IS NOT NULL AND icon_content_type IS NULL AND icon_bytes IS NULL)
        OR (icon_type = 'UPLOAD' AND icon_url IS NULL AND icon_content_type IS NOT NULL AND icon_bytes IS NOT NULL)
    ),
    CONSTRAINT ck_portal_custom_apps_icon_content_type CHECK (
        icon_content_type IS NULL OR icon_content_type IN ('image/png', 'image/jpeg', 'image/webp', 'image/gif', 'image/x-icon')
    ),
    -- 512 KiB upload ceiling; scriptable formats are refused by the server.
    CONSTRAINT ck_portal_custom_apps_icon_size CHECK (icon_bytes IS NULL OR OCTET_LENGTH(icon_bytes) <= 524288),
    CONSTRAINT ck_portal_custom_apps_version CHECK (version >= 0),
    CONSTRAINT fk_portal_custom_apps_creator FOREIGN KEY (created_by) REFERENCES app_users (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_portal_custom_apps_creator (created_by),
    INDEX ix_portal_custom_apps_created (created_at, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

-- One appended row per real portal open; never rewritten or synthesized.
CREATE TABLE portal_app_visits (
    id BIGINT NOT NULL AUTO_INCREMENT,
    project_id BIGINT NULL,
    custom_app_id BIGINT NULL,
    user_id BIGINT NOT NULL,
    visited_at DATETIME(6) NOT NULL,
    CONSTRAINT pk_portal_app_visits PRIMARY KEY (id),
    CONSTRAINT ck_portal_app_visits_target CHECK ((project_id IS NULL) <> (custom_app_id IS NULL)),
    CONSTRAINT fk_portal_app_visits_project FOREIGN KEY (project_id) REFERENCES projects (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_portal_app_visits_custom_app FOREIGN KEY (custom_app_id) REFERENCES portal_custom_apps (id)
        ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_portal_app_visits_user FOREIGN KEY (user_id) REFERENCES app_users (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_portal_app_visits_project (project_id, visited_at),
    INDEX ix_portal_app_visits_custom_app (custom_app_id, visited_at),
    INDEX ix_portal_app_visits_user (user_id, visited_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;

-- One like row per user and target. NULL never participates in a UNIQUE key,
-- so the two partial UNIQUE keys together enforce at-most-one like while the
-- target CHECK keeps exactly one of project_id/custom_app_id non-null.
CREATE TABLE portal_app_likes (
    id BIGINT NOT NULL AUTO_INCREMENT,
    project_id BIGINT NULL,
    custom_app_id BIGINT NULL,
    user_id BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    CONSTRAINT pk_portal_app_likes PRIMARY KEY (id),
    CONSTRAINT uk_portal_app_likes_project_user UNIQUE (project_id, user_id),
    CONSTRAINT uk_portal_app_likes_custom_app_user UNIQUE (custom_app_id, user_id),
    CONSTRAINT ck_portal_app_likes_target CHECK ((project_id IS NULL) <> (custom_app_id IS NULL)),
    CONSTRAINT fk_portal_app_likes_project FOREIGN KEY (project_id) REFERENCES projects (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_portal_app_likes_custom_app FOREIGN KEY (custom_app_id) REFERENCES portal_custom_apps (id)
        ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_portal_app_likes_user FOREIGN KEY (user_id) REFERENCES app_users (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    INDEX ix_portal_app_likes_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_ci;
