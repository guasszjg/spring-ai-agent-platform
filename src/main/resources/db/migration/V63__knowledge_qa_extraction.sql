-- V63: 文档问答对提取（后台任务 + 待审核候选）。候选通过审核后才写入 FAQ
CREATE TABLE IF NOT EXISTS knowledge_qa_jobs (
    id                VARCHAR(64)  PRIMARY KEY,
    knowledge_base_id VARCHAR(64)  NOT NULL,
    document_id       VARCHAR(64)  NOT NULL,
    document_name     VARCHAR(255),
    status            VARCHAR(16)  NOT NULL,          -- QUEUED / RUNNING / DONE / FAILED / CANCELLED
    provider_id       VARCHAR(64),
    provider_name     VARCHAR(120),
    model             VARCHAR(120),
    max_per_unit      INTEGER      NOT NULL DEFAULT 5,
    total_units       INTEGER      NOT NULL DEFAULT 0,
    done_units        INTEGER      NOT NULL DEFAULT 0,
    failed_units      INTEGER      NOT NULL DEFAULT 0,
    extracted         INTEGER      NOT NULL DEFAULT 0,
    prompt_tokens     BIGINT       NOT NULL DEFAULT 0,
    completion_tokens BIGINT       NOT NULL DEFAULT 0,
    error_message     TEXT,
    created_by        VARCHAR(64),
    created_at        TIMESTAMP    NOT NULL,
    started_at        TIMESTAMP,
    finished_at       TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_qa_jobs_kb ON knowledge_qa_jobs (knowledge_base_id, created_at);
CREATE INDEX IF NOT EXISTS idx_qa_jobs_doc ON knowledge_qa_jobs (document_id);

CREATE TABLE IF NOT EXISTS knowledge_qa_candidates (
    id                VARCHAR(64)  PRIMARY KEY,
    knowledge_base_id VARCHAR(64)  NOT NULL,
    document_id       VARCHAR(64)  NOT NULL,
    job_id            VARCHAR(64)  NOT NULL,
    question          TEXT         NOT NULL,
    answer            TEXT         NOT NULL,
    source_title      VARCHAR(500),
    source_excerpt    TEXT,
    status            VARCHAR(16)  NOT NULL,          -- PENDING / APPROVED / REJECTED
    duplicate_faq_id  VARCHAR(64),                    -- 提取时已有同问题的 FAQ
    faq_id            VARCHAR(64),                    -- 审核通过后写入的 FAQ
    reviewed_by       VARCHAR(64),
    reviewed_at       TIMESTAMP,
    created_at        TIMESTAMP    NOT NULL,
    updated_at        TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_qa_cand_kb_status ON knowledge_qa_candidates (knowledge_base_id, status, created_at);
CREATE INDEX IF NOT EXISTS idx_qa_cand_job ON knowledge_qa_candidates (job_id);
