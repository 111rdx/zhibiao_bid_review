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
