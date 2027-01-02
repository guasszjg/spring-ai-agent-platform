-- v4.0 步骤 07：来源设置（权威等级、有效期、能否用于深度检索）
CREATE TABLE IF NOT EXISTS rag_source_policy (
    id           VARCHAR(320) PRIMARY KEY,
    kb_id        VARCHAR(128) NOT NULL,
    source_kind  VARCHAR(24)  NOT NULL,
    source_id    VARCHAR(128) NOT NULL,
    authority    INTEGER      NOT NULL DEFAULT 50 CHECK (authority BETWEEN 0 AND 100),
    usable       BOOLEAN      NOT NULL DEFAULT TRUE,
    valid_from   TIMESTAMP,
    valid_until  TIMESTAMP,
    revision     BIGINT       NOT NULL DEFAULT 1,
    updated_at   TIMESTAMP,
    updated_by   VARCHAR(128)
);
CREATE INDEX IF NOT EXISTS idx_rag_source_policy_kb ON rag_source_policy (kb_id);
