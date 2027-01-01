-- v4.0 步骤 00：条目别名（英文名、别名、简称等）和错别字候选开关
ALTER TABLE knowledge_entities ADD COLUMN IF NOT EXISTS aliases TEXT;
ALTER TABLE knowledge_bases ADD COLUMN IF NOT EXISTS entity_alias_keys VARCHAR(300);
ALTER TABLE knowledge_bases ADD COLUMN IF NOT EXISTS entity_typo_suggest BOOLEAN NOT NULL DEFAULT FALSE;