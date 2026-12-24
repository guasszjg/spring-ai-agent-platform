-- V73（v2.2 F）：智能体端到端问答评测。题目按智能体管理；每次运行把题目和配置快照写进结果，
-- 之后改题、改知识都不影响历史报告。评测不写会话、不计调用统计。

CREATE TABLE IF NOT EXISTS agent_qa_cases (
    id VARCHAR(64) PRIMARY KEY,
    agent_id VARCHAR(64) NOT NULL,
    question TEXT NOT NULL,
    group_name VARCHAR(200),
    holdout BOOLEAN NOT NULL DEFAULT FALSE,
    knowledge_base_ids TEXT,
    expect_path VARCHAR(16) NOT NULL DEFAULT 'ANY',
    expect_faq_id VARCHAR(64),
    forbid_faq_ids TEXT,
    must_contain TEXT,
    must_not_contain TEXT,
    expect_media VARCHAR(8) NOT NULL DEFAULT 'ANY',
    note VARCHAR(500),
    source VARCHAR(16) NOT NULL DEFAULT 'MANUAL',
    source_ref VARCHAR(64),
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_by VARCHAR(64),
    created_at TIMESTAMP,
    updated_at TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_qa_cases_agent ON agent_qa_cases (agent_id, created_at);

CREATE TABLE IF NOT EXISTS agent_qa_runs (
    id VARCHAR(64) PRIMARY KEY,
    agent_id VARCHAR(64) NOT NULL,
    mode VARCHAR(8) NOT NULL,
    status VARCHAR(16) NOT NULL,
    label VARCHAR(200),
    total INTEGER NOT NULL DEFAULT 0,
    done INTEGER NOT NULL DEFAULT 0,
    passed INTEGER NOT NULL DEFAULT 0,
    failed INTEGER NOT NULL DEFAULT 0,
    errors INTEGER NOT NULL DEFAULT 0,
    review INTEGER NOT NULL DEFAULT 0,
    config_json TEXT,
    drift VARCHAR(300),
    prompt_tokens BIGINT NOT NULL DEFAULT 0,
    completion_tokens BIGINT NOT NULL DEFAULT 0,
    error_message VARCHAR(500),
    created_by VARCHAR(64),
    created_at TIMESTAMP,
    started_at TIMESTAMP,
    finished_at TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_qa_runs_agent ON agent_qa_runs (agent_id, created_at);

CREATE TABLE IF NOT EXISTS agent_qa_results (
    id VARCHAR(64) PRIMARY KEY,
    run_id VARCHAR(64) NOT NULL,
    case_id VARCHAR(64) NOT NULL,
    seq INTEGER NOT NULL,
    status VARCHAR(16) NOT NULL,
    case_json TEXT NOT NULL,
    path VARCHAR(16),
    faq_id VARCHAR(64),
    faq_question TEXT,
    faq_method VARCHAR(16),
    similarity DOUBLE PRECISION,
    reply TEXT,
    image_count INTEGER NOT NULL DEFAULT 0,
    video_count INTEGER NOT NULL DEFAULT 0,
    latency_ms BIGINT,
    prompt_tokens INTEGER NOT NULL DEFAULT 0,
    completion_tokens INTEGER NOT NULL DEFAULT 0,
    checks_json TEXT,
    error VARCHAR(500),
    trace_json TEXT,
    created_at TIMESTAMP
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_qa_results_run_case ON agent_qa_results (run_id, case_id);
CREATE INDEX IF NOT EXISTS idx_qa_results_run ON agent_qa_results (run_id, seq);
