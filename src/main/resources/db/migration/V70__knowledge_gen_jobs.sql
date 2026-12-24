-- V70（v2.1.0 C）：AI 生成任务与待审核候选。首期生成 FAQ 相似问法（kind = FAQ_ALIAS），以后的文档分块补充索引共用这两张表。
-- 候选只有审核通过才写进 knowledge_faq_aliases，未审核的不参与检索、直答和导出。

CREATE TABLE IF NOT EXISTS knowledge_gen_jobs (
    id VARCHAR(64) PRIMARY KEY,
    knowledge_base_id VARCHAR(64) NOT NULL,
    kind VARCHAR(32) NOT NULL,
    status VARCHAR(16) NOT NULL,
    provider_id VARCHAR(64),
    provider_name VARCHAR(128),
    model VARCHAR(128),
    per_target INTEGER NOT NULL DEFAULT 3,
    target_ids TEXT,
    total_units INTEGER NOT NULL DEFAULT 0,
    done_units INTEGER NOT NULL DEFAULT 0,
    failed_units INTEGER NOT NULL DEFAULT 0,
    generated INTEGER NOT NULL DEFAULT 0,
    prompt_tokens BIGINT NOT NULL DEFAULT 0,
    completion_tokens BIGINT NOT NULL DEFAULT 0,
    error_message VARCHAR(500),
    created_by VARCHAR(64),
    created_at TIMESTAMP,
    started_at TIMESTAMP,
    finished_at TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_gen_jobs_kb ON knowledge_gen_jobs (knowledge_base_id, kind, created_at);

CREATE TABLE IF NOT EXISTS knowledge_gen_candidates (
    id VARCHAR(64) PRIMARY KEY,
    job_id VARCHAR(64),
    knowledge_base_id VARCHAR(64) NOT NULL,
    kind VARCHAR(32) NOT NULL,
    target_id VARCHAR(64) NOT NULL,
    source_hash VARCHAR(64),
    text VARCHAR(200) NOT NULL,
    strict_key VARCHAR(400) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    note VARCHAR(300),
    created_at TIMESTAMP,
    reviewed_by VARCHAR(64),
    reviewed_at TIMESTAMP
);

-- 同一条 FAQ 的同一个问法只留一条候选（重试、重新生成都不会重复出现，丢弃过的也不会再冒出来）
CREATE UNIQUE INDEX IF NOT EXISTS uq_gen_cand_target_key ON knowledge_gen_candidates (knowledge_base_id, kind, target_id, strict_key);
CREATE INDEX IF NOT EXISTS idx_gen_cand_status ON knowledge_gen_candidates (knowledge_base_id, kind, status);
