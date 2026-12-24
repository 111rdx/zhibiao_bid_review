-- 由 scripts/build_sql.py 生成。修改分文件后请重新生成。
SET NAMES utf8mb4;

-- 智标研判 V1 · 在当前若依库首次安装投标模块。先选择目标库。
-- 需已有 sys_user 和 sys_menu。已经安装投标模块的库无需执行。

-- 仅用于本次连接的安装前检查。请在同一连接执行整个文件，遇错立即停止。
CREATE TEMPORARY TABLE zhibiao_install_check (
    conflicts BIGINT NOT NULL,
    CONSTRAINT zhibiao_bid_already_installed CHECK (conflicts = 0)
);
INSERT INTO zhibiao_install_check (conflicts)
SELECT COUNT(*) FROM information_schema.tables
WHERE table_schema = DATABASE() AND LEFT(table_name, 4) = 'bid_'
UNION ALL
SELECT COUNT(*) FROM sys_menu WHERE perms LIKE 'bid:%' OR (parent_id = 0 AND path = 'bid')
UNION ALL
SELECT COUNT(user_id) FROM sys_user WHERE 1 = 0;
DROP TEMPORARY TABLE zhibiao_install_check;

-- ===== bid/01_core.sql =====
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

-- ===== bid/02_documents.sql =====
-- 智标研判 / 材料与发布清单。先创建项目、成员与任务表。
CREATE TABLE bid_document (
    id BIGINT NOT NULL AUTO_INCREMENT,
    project_id BIGINT NOT NULL,
    kind VARCHAR(32) NOT NULL,
    title VARCHAR(255) NOT NULL,
    current_version_id BIGINT,
    latest_version_no INT NOT NULL,
    lock_version INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    updated_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    updated_by BIGINT NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_document_scope (project_id,id),
    KEY ix_document_list (project_id,kind,updated_at,id),
    FOREIGN KEY (project_id) REFERENCES bid_project(id),
    CHECK (kind IN ('TENDER','EVIDENCE','AMENDMENT'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE bid_document_version (
    id BIGINT NOT NULL AUTO_INCREMENT,
    project_id BIGINT NOT NULL,
    document_id BIGINT NOT NULL,
    version_no INT NOT NULL,
    status VARCHAR(32) NOT NULL,
    object_key VARCHAR(512) NOT NULL,
    content_hash CHAR(64) NOT NULL,
    text_key VARCHAR(512),
    text_hash CHAR(64),
    parser_version VARCHAR(64),
    metadata JSON NOT NULL,
    uploaded_by BIGINT NOT NULL,
    published_by BIGINT,
    published_at DATETIME(3),
    lock_version INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    updated_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    updated_by BIGINT NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_version_scope (project_id,id),
    UNIQUE KEY uk_version_document (project_id,document_id,id),
    UNIQUE KEY uk_version_number (project_id,document_id,version_no),
    KEY ix_version_status (project_id,document_id,status),
    KEY ix_version_hash (project_id,content_hash),
    FOREIGN KEY (project_id,document_id) REFERENCES bid_document(project_id,id),
    CHECK (status IN ('PROCESSING','READY','FAILED','PUBLISHED','SUPERSEDED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 指针还需与本逻辑文档的 ID 一致，不能跨文档指派。
ALTER TABLE bid_document ADD CONSTRAINT fk_document_active
    FOREIGN KEY (project_id,id,current_version_id) REFERENCES bid_document_version(project_id,document_id,id);

CREATE TABLE bid_chunk (
    id BIGINT NOT NULL AUTO_INCREMENT,
    project_id BIGINT NOT NULL,
    version_id BIGINT NOT NULL,
    seq_no INT NOT NULL,
    section_path VARCHAR(512),
    page_no INT,
    locator JSON NOT NULL,
    char_start INT NOT NULL,
    char_end INT NOT NULL,
    body MEDIUMTEXT NOT NULL,
    chunk_hash CHAR(64) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    PRIMARY KEY (id),
    UNIQUE KEY uk_chunk_scope (project_id,id),
    UNIQUE KEY uk_chunk_version (project_id,version_id,id),
    UNIQUE KEY uk_chunk_seq (project_id,version_id,seq_no),
    KEY ix_chunk_pos (project_id,version_id,char_start),
    FOREIGN KEY (project_id,version_id) REFERENCES bid_document_version(project_id,id),
    CHECK (char_start >= 0 AND char_end > char_start)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE bid_amendment (
    id BIGINT NOT NULL AUTO_INCREMENT,
    project_id BIGINT NOT NULL,
    amendment_version_id BIGINT NOT NULL,
    target_version_id BIGINT NOT NULL,
    clause_no VARCHAR(96) COLLATE utf8mb4_bin NOT NULL,
    source_chunk_id BIGINT NOT NULL,
    effective_at DATETIME(3) NOT NULL,
    confirmed_by BIGINT NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    PRIMARY KEY (id),
    UNIQUE KEY uk_amendment_scope (project_id,id),
    UNIQUE KEY uk_amendment_clause (project_id,amendment_version_id,target_version_id,clause_no),
    KEY ix_amendment_target (project_id,target_version_id,clause_no),
    FOREIGN KEY (project_id,amendment_version_id,source_chunk_id) REFERENCES bid_chunk(project_id,version_id,id),
    FOREIGN KEY (project_id,target_version_id) REFERENCES bid_document_version(project_id,id),
    CHECK (amendment_version_id <> target_version_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE bid_revision_item (
    id BIGINT NOT NULL AUTO_INCREMENT,
    project_id BIGINT NOT NULL,
    knowledge_revision INT NOT NULL,
    document_id BIGINT NOT NULL,
    version_id BIGINT NOT NULL,
    published_at DATETIME(3) NOT NULL,
    published_by BIGINT NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    PRIMARY KEY (id),
    UNIQUE KEY uk_revision_document (project_id,knowledge_revision,document_id),
    KEY ix_revision_lookup (project_id,version_id,knowledge_revision),
    FOREIGN KEY (project_id,document_id,version_id) REFERENCES bid_document_version(project_id,document_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ===== bid/03_review.sql =====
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

START TRANSACTION;

-- ===== bid/04_permissions.sql =====
-- 首次安装时在若依角色管理中提供可勾选的功能权限，不自动授权现有角色。
INSERT INTO sys_menu(menu_name,parent_id,order_num,path,menu_type,visible,status,create_by,create_time)
VALUES ('智标研判',0,10,'bid','M','1','0','admin',UTC_TIMESTAMP());
SET @bid_root = LAST_INSERT_ID();
INSERT INTO sys_menu(menu_name,parent_id,order_num,menu_type,perms,create_by,create_time) VALUES
('新建项目',@bid_root,1,'F','bid:project:add','admin',UTC_TIMESTAMP()),
('项目列表',@bid_root,2,'F','bid:project:list','admin',UTC_TIMESTAMP()),
('项目详情',@bid_root,3,'F','bid:project:query','admin',UTC_TIMESTAMP()),
('项目归档',@bid_root,4,'F','bid:project:archive','admin',UTC_TIMESTAMP()),
('成员列表',@bid_root,5,'F','bid:member:list','admin',UTC_TIMESTAMP()),
('管理成员',@bid_root,6,'F','bid:member:edit','admin',UTC_TIMESTAMP()),
('上传材料',@bid_root,7,'F','bid:document:add','admin',UTC_TIMESTAMP()),
('材料列表',@bid_root,8,'F','bid:document:list','admin',UTC_TIMESTAMP()),
('材料版本',@bid_root,9,'F','bid:document:query','admin',UTC_TIMESTAMP()),
('发布材料',@bid_root,10,'F','bid:document:publish','admin',UTC_TIMESTAMP()),
('查看与检索原文',@bid_root,11,'F','bid:evidence:query','admin',UTC_TIMESTAMP()),
('发起研判',@bid_root,12,'F','bid:review:add','admin',UTC_TIMESTAMP()),
('审查列表',@bid_root,13,'F','bid:review:list','admin',UTC_TIMESTAMP()),
('审查详情',@bid_root,14,'F','bid:review:query','admin',UTC_TIMESTAMP()),
('编辑应答',@bid_root,15,'F','bid:review:edit','admin',UTC_TIMESTAMP()),
('提交复核',@bid_root,16,'F','bid:review:submit','admin',UTC_TIMESTAMP()),
('独立复核',@bid_root,17,'F','bid:review:approve','admin',UTC_TIMESTAMP()),
('发起补证',@bid_root,18,'F','bid:gap:add','admin',UTC_TIMESTAMP()),
('补证列表',@bid_root,19,'F','bid:gap:list','admin',UTC_TIMESTAMP()),
('提交补证',@bid_root,20,'F','bid:gap:submit','admin',UTC_TIMESTAMP()),
('处理补证',@bid_root,21,'F','bid:gap:resolve','admin',UTC_TIMESTAMP()),
('任务进度',@bid_root,22,'F','bid:task:query','admin',UTC_TIMESTAMP()),
('取消任务',@bid_root,23,'F','bid:task:cancel','admin',UTC_TIMESTAMP()),
('重试任务',@bid_root,24,'F','bid:task:retry','admin',UTC_TIMESTAMP()),
('申请导出',@bid_root,25,'F','bid:export:add','admin',UTC_TIMESTAMP()),
('导出记录',@bid_root,26,'F','bid:export:query','admin',UTC_TIMESTAMP()),
('下载正式应答',@bid_root,27,'F','bid:export:download','admin',UTC_TIMESTAMP());

COMMIT;

-- 安装结果，投标业务表应为 21 张，功能权限应为 27 项。
SELECT DATABASE() AS db_name, COUNT(*) AS total_tables,
       SUM(LEFT(table_name, 4) = 'bid_') AS bid_tables,
       (SELECT COUNT(DISTINCT perms) FROM sys_menu WHERE perms LIKE 'bid:%') AS bid_permissions
FROM information_schema.tables
WHERE table_schema = DATABASE() AND table_type = 'BASE TABLE';
