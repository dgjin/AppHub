ALTER TABLE app_users
    ADD COLUMN session_version BIGINT NOT NULL DEFAULT 0,
    ADD CONSTRAINT ck_app_users_session_version CHECK (session_version >= 0);
