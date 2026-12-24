-- 03 逐条审查、补证与独立审批。依赖 01 中的任务以及 02 中的文档和片段。
CREATE TABLE bid_review (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  project_id BIGINT NOT NULL,
  task_id BIGINT NOT NULL,
  knowledge_revision INT NOT NULL,
  product_code VARCHAR(64) NOT NULL,
  product_version VARCHAR(64) NOT NULL,
  status VARCHAR(32) NOT NULL,
  current_snapshot_id BIGINT,
  created_by BIGINT NOT NULL,
  run_config JSON NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  updated_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  updated_by BIGINT NOT NULL,
  lock_version INT NOT NULL DEFAULT 0,
  UNIQUE (project_id,id),
  UNIQUE (project_id,task_id),
  INDEX (project_id,status,created_at,id),
  INDEX (project_id,knowledge_revision,status),
  FOREIGN KEY (project_id,task_id) REFERENCES bid_task(project_id,id),
  CHECK (status IN ('DRAFT','IN_REVIEW','APPROVED','RETURNED','STALE'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE bid_clause (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  project_id BIGINT NOT NULL,
  review_id BIGINT NOT NULL,
  source_version_id BIGINT NOT NULL,
  source_chunk_id BIGINT NOT NULL,
  clause_no VARCHAR(96) COLLATE utf8mb4_bin NOT NULL,
  mandatory TINYINT NOT NULL,
  rule_tree JSON NOT NULL,
  verdict VARCHAR(32) NOT NULL,
  response_text TEXT,
  deviation_note TEXT,
  reason TEXT,
  created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  updated_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  updated_by BIGINT NOT NULL,
  lock_version INT NOT NULL DEFAULT 0,
  UNIQUE (project_id,id),
  UNIQUE (project_id,review_id,source_version_id,clause_no),
  INDEX (project_id,review_id,verdict,id),
  FOREIGN KEY (project_id,review_id) REFERENCES bid_review(project_id,id),
  FOREIGN KEY (project_id,source_version_id) REFERENCES bid_document_version(project_id,id),
  FOREIGN KEY (project_id,source_version_id,source_chunk_id) REFERENCES bid_chunk(project_id,version_id,id),
  CHECK (verdict IN ('MET','NOT_MET','CONFLICT','INSUFFICIENT'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE bid_requirement (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  project_id BIGINT NOT NULL,
  clause_id BIGINT NOT NULL,
  seq_no INT NOT NULL,
  metric VARCHAR(96) NOT NULL,
  comparison_op VARCHAR(32) NOT NULL,
  threshold DECIMAL(24,8),
  unit VARCHAR(32),
  expected_text TEXT,
  constraints_json JSON NOT NULL,
  verdict VARCHAR(32) NOT NULL,
  reason TEXT,
  created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  UNIQUE (project_id,id),
  UNIQUE (project_id,clause_id,seq_no),
  FOREIGN KEY (project_id,clause_id) REFERENCES bid_clause(project_id,id),
  CHECK (verdict IN ('MET','NOT_MET','CONFLICT','INSUFFICIENT'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE bid_citation (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  project_id BIGINT NOT NULL,
  requirement_id BIGINT NOT NULL,
  version_id BIGINT NOT NULL,
  chunk_id BIGINT NOT NULL,
  char_start INT NOT NULL,
  char_end INT NOT NULL,
  quote_hash CHAR(64) NOT NULL,
  fact_kind VARCHAR(32) NOT NULL,
  observed_value DECIMAL(24,8),
  observed_unit VARCHAR(32),
  test_context JSON,
  relation VARCHAR(32) NOT NULL,
  selected TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  UNIQUE (project_id,id),
  UNIQUE (project_id,requirement_id,chunk_id,char_start,char_end),
  INDEX (project_id,version_id,requirement_id),
  FOREIGN KEY (project_id,requirement_id) REFERENCES bid_requirement(project_id,id),
  FOREIGN KEY (project_id,version_id) REFERENCES bid_document_version(project_id,id),
  FOREIGN KEY (project_id,version_id,chunk_id) REFERENCES bid_chunk(project_id,version_id,id),
  CHECK (char_start >= 0 AND char_end > char_start),
  CHECK (relation IN ('SUPPORT','REFUTE','INCONCLUSIVE'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE bid_gap (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  project_id BIGINT NOT NULL,
  review_id BIGINT NOT NULL,
  requirement_id BIGINT NOT NULL,
  assignee_id BIGINT NOT NULL,
  reason TEXT NOT NULL,
  status VARCHAR(32) NOT NULL,
  version_id BIGINT,
  submissions JSON,
  new_review_id BIGINT,
  resolution_note TEXT,
  created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  updated_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  updated_by BIGINT NOT NULL,
  lock_version INT NOT NULL DEFAULT 0,
  UNIQUE (project_id,id),
  INDEX (project_id,assignee_id,status,id),
  INDEX (project_id,review_id,requirement_id),
  FOREIGN KEY (project_id,review_id) REFERENCES bid_review(project_id,id),
  FOREIGN KEY (project_id,new_review_id) REFERENCES bid_review(project_id,id),
  FOREIGN KEY (project_id,requirement_id) REFERENCES bid_requirement(project_id,id),
  FOREIGN KEY (project_id,version_id) REFERENCES bid_document_version(project_id,id),
  CHECK (status IN ('OPEN','SUBMITTED','CLOSED','CANCELLED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE bid_snapshot (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  project_id BIGINT NOT NULL,
  review_id BIGINT NOT NULL,
  round_no INT NOT NULL,
  submitted_by BIGINT NOT NULL,
  author_ids JSON NOT NULL,
  payload JSON NOT NULL,
  payload_hash CHAR(64) NOT NULL,
  submitted_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  UNIQUE (project_id,id),
  UNIQUE (project_id,review_id,id),
  UNIQUE (project_id,review_id,round_no),
  FOREIGN KEY (project_id,review_id) REFERENCES bid_review(project_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

ALTER TABLE bid_review ADD CONSTRAINT fk_review_snapshot
    FOREIGN KEY (project_id,id,current_snapshot_id) REFERENCES bid_snapshot(project_id,review_id,id);

CREATE TABLE bid_decision (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  project_id BIGINT NOT NULL,
  snapshot_id BIGINT NOT NULL,
  reviewer_id BIGINT NOT NULL,
  decision VARCHAR(32) NOT NULL,
  comment TEXT NOT NULL,
  decided_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  UNIQUE (project_id,id),
  UNIQUE (project_id,snapshot_id),
  FOREIGN KEY (project_id,snapshot_id) REFERENCES bid_snapshot(project_id,id),
  CHECK (decision IN ('APPROVE','RETURN'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE bid_export (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  project_id BIGINT NOT NULL,
  snapshot_id BIGINT NOT NULL,
  task_id BIGINT NOT NULL,
  requested_by BIGINT NOT NULL,
  format VARCHAR(32) NOT NULL,
  object_key VARCHAR(512),
  file_hash CHAR(64),
  finished_at DATETIME(3),
  created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  UNIQUE (project_id,id),
  UNIQUE (project_id,task_id),
  INDEX (project_id,snapshot_id,created_at),
  FOREIGN KEY (project_id,task_id) REFERENCES bid_task(project_id,id),
  FOREIGN KEY (project_id,snapshot_id) REFERENCES bid_snapshot(project_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
