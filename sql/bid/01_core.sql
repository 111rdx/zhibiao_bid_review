-- 智标研判 V1 基础表，按文件编号执行一次。所有业务时间采用 UTC。
CREATE TABLE bid_project (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  project_code VARCHAR(64) NOT NULL UNIQUE,
  name VARCHAR(160) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
  knowledge_revision INT NOT NULL DEFAULT 0,
  created_by BIGINT NOT NULL,
  archived_at DATETIME(3),
  archive_reason VARCHAR(500),
  created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  updated_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  updated_by BIGINT NOT NULL,
  lock_version INT NOT NULL DEFAULT 0,
  INDEX(status,updated_at,id),
  CHECK (status IN ('ACTIVE','ARCHIVED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE bid_member (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  project_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  role_code VARCHAR(32) NOT NULL,
  active TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  updated_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  updated_by BIGINT NOT NULL,
  lock_version INT NOT NULL DEFAULT 0,
  UNIQUE(project_id,user_id),
  INDEX(user_id,active,project_id),
  FOREIGN KEY(project_id) REFERENCES bid_project(id),
  FOREIGN KEY(user_id) REFERENCES sys_user(user_id),
  CHECK (role_code IN ('OWNER','EDITOR','REVIEWER','VIEWER'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE bid_task (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  project_id BIGINT NOT NULL,
  kind VARCHAR(32) NOT NULL,
  requested_by BIGINT NOT NULL,
  input_json JSON NOT NULL,
  knowledge_revision INT,
  status VARCHAR(32) NOT NULL DEFAULT 'QUEUED',
  stage VARCHAR(32) NOT NULL DEFAULT 'QUEUED',
  progress INT NOT NULL DEFAULT 0,
  attempts INT NOT NULL DEFAULT 0,
  next_run_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  lease_until DATETIME(3),
  lease_token VARCHAR(64),
  retry_of_id BIGINT,
  result_json JSON,
  error_json JSON,
  trace_id VARCHAR(64) NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  updated_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  updated_by BIGINT NOT NULL,
  lock_version INT NOT NULL DEFAULT 0,
  UNIQUE(project_id,id),
  INDEX(status,next_run_at,id),
  INDEX(status,lease_until,id),
  INDEX(project_id,requested_by,created_at,id),
  FOREIGN KEY(project_id) REFERENCES bid_project(id),
  FOREIGN KEY(project_id,retry_of_id) REFERENCES bid_task(project_id,id),
  CHECK (kind IN ('INGEST','REVIEW','EXPORT')),
  CHECK (status IN ('QUEUED','RUNNING','FAILED','SUCCEEDED','CANCELLED')),
  CHECK (progress BETWEEN 0 AND 100 AND (progress=100)=(status='SUCCEEDED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE bid_task_event (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  project_id BIGINT NOT NULL,
  task_id BIGINT NOT NULL,
  seq_no INT NOT NULL,
  event_type VARCHAR(32) NOT NULL,
  payload JSON NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  UNIQUE(project_id,task_id,seq_no),
  FOREIGN KEY(project_id,task_id) REFERENCES bid_task(project_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE bid_idempotency (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  project_id BIGINT,
  user_id BIGINT NOT NULL,
  method VARCHAR(8) NOT NULL,
  path_hash CHAR(64) NOT NULL,
  key_hash CHAR(64) NOT NULL,
  request_hash CHAR(64) NOT NULL,
  http_status INT,
  result_json JSON,
  expires_at DATETIME(3) NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  UNIQUE(user_id,method,path_hash,key_hash),
  INDEX(expires_at),
  FOREIGN KEY(project_id) REFERENCES bid_project(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE bid_audit (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  project_id BIGINT,
  actor_id BIGINT,
  action VARCHAR(64) NOT NULL,
  resource_type VARCHAR(32) NOT NULL,
  resource_id BIGINT,
  before_state VARCHAR(32),
  after_state VARCHAR(32),
  outcome VARCHAR(32) NOT NULL,
  summary JSON NOT NULL,
  trace_id VARCHAR(64) NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  INDEX(project_id,resource_type,resource_id,created_at,id),
  INDEX(trace_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE bid_outbox (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  project_id BIGINT NOT NULL,
  event_key VARCHAR(128) NOT NULL,
  event_type VARCHAR(32) NOT NULL,
  payload JSON NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
  attempts INT NOT NULL DEFAULT 0,
  next_run_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  sent_at DATETIME(3),
  created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  UNIQUE(project_id,event_key),
  INDEX(status,next_run_at,id),
  FOREIGN KEY(project_id) REFERENCES bid_project(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE bid_tool_call (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  project_id BIGINT NOT NULL,
  task_id BIGINT NOT NULL,
  round_no INT NOT NULL,
  call_no INT NOT NULL,
  tool_name VARCHAR(128) NOT NULL,
  schema_hash CHAR(64),
  args_hash CHAR(64) NOT NULL,
  outcome VARCHAR(32) NOT NULL,
  reason_code VARCHAR(64),
  duration_ms INT NOT NULL,
  trace_id VARCHAR(64) NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  UNIQUE(project_id,task_id,call_no),
  INDEX(trace_id),
  FOREIGN KEY(project_id,task_id) REFERENCES bid_task(project_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
