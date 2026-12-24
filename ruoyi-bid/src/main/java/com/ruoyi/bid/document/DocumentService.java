package com.ruoyi.bid.document;

import com.ruoyi.bid.core.*;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import static com.ruoyi.bid.core.BidSupport.*;

/** 入口持有项目锁。候选修订仅改变最新序号，显式发布才移动当前版本指针。 */
@Service
class DocumentService {
    private final JdbcTemplate db;
    private final BidTasks tasks;
    private final BidFiles files;

    DocumentService(JdbcTemplate db, BidTasks tasks, BidFiles files) {
        this.db = db;
        this.tasks = tasks;
        this.files = files;
    }

    private record Document(long id, String kind, Long current, int latest, int lock) {}
    private record Version(long document, int number, int lock, String status, Map<String, Object> meta) {}

    private Document lockDocument(long project, long id) {
        return db.query("""
                SELECT id,kind,current_version_id,latest_version_no,lock_version FROM bid_document
                WHERE project_id=? AND id=? FOR UPDATE
                """, (rs, i) -> new Document(rs.getLong(1), rs.getString(2), rs.getObject(3, Long.class),
                rs.getInt(4), rs.getInt(5)), project, id).stream().findFirst().orElseThrow(BidSupport::missing);
    }

    Object upload(BidContext ctx, Long documentId, MaterialUpload upload) {
        long project = ctx.projectId(), actor = ctx.userId();
        String kind;
        int number;
        if (documentId == null) {
            kind = upload.required("kind", 32);
            if (!Set.of("TENDER", "EVIDENCE", "AMENDMENT").contains(kind)) throw invalid("请核对文档类型。");
            if (upload.fields().containsKey("lockVersion")) throw invalid("新建文档无需 lockVersion。");
            documentId = insert(db, """
                    INSERT INTO bid_document(project_id,kind,title,latest_version_no,updated_by) VALUES(?,?,?,1,?)
                    """, project, kind, upload.required("title", 255), actor);
            number = 1;
        } else {
            var doc = lockDocument(project, documentId);
            checkLock(doc.lock(), upload.documentLock());
            kind = doc.kind();
            if (!kind.equals(upload.fields().getOrDefault("kind", kind)) || upload.fields().containsKey("title")) {
                throw invalid("新版本沿用原文档的标题与类型。");
            }
            number = doc.latest() + 1;
            db.update("""
                    UPDATE bid_document SET latest_version_no=?,updated_at=UTC_TIMESTAMP(3),
                    updated_by=?,lock_version=lock_version+1 WHERE project_id=? AND id=?
                    """, number, actor, project, documentId);
        }

        var meta = upload.metadata(kind);
        if ("AMENDMENT".equals(kind)) checkTarget(project, meta);
        long version = insert(db, """
                INSERT INTO bid_document_version(project_id,document_id,version_no,status,object_key,
                    content_hash,metadata,uploaded_by,updated_by) VALUES(?,?,?,'PROCESSING',?,?,?,?,?)
                """, project, documentId, number, files.put(upload.bytes()), upload.digest(), json(meta), actor, actor);
        long task = tasks.enqueue(ctx, "INGEST", Map.of("versionId", Long.toString(version)));
        return Map.of("documentId", documentId.toString(), "versionId", Long.toString(version),
                      "taskId", Long.toString(task));
    }

    Object publish(BidContext ctx, long id, Integer revision, Integer expectedLock) {
        if (revision == null) throw invalid("缺少知识版本。");
        ctx.checkRevision(revision);
        long project = ctx.projectId(), actor = ctx.userId();
        Long owner = db.query("""
                SELECT document_id FROM bid_document_version WHERE project_id=? AND id=?
                """, (rs,i) -> rs.getLong(1), project, id).stream().findFirst().orElseThrow(BidSupport::missing);
        Document doc = lockDocument(project, owner);
        Version version = db.query("""
                SELECT document_id,version_no,lock_version,status,metadata FROM bid_document_version
                WHERE project_id=? AND document_id=? AND id=? FOR UPDATE
                """, (rs, i) -> new Version(rs.getLong(1), rs.getInt(2), rs.getInt(3),
                rs.getString(4), map(rs.getString(5))), project, doc.id(), id)
                .stream().findFirst().orElseThrow(BidSupport::missing);
        checkLock(version.lock(), expectedLock);
        if (!"READY".equals(version.status())) throw conflict("INVALID_STATE", "只能发布已就绪的版本。");
        if ("AMENDMENT".equals(doc.kind())) bindAmendment(ctx, doc, id, version.meta());
        if (doc.current() != null) {
            if ("TENDER".equals(doc.kind()) && hasAmendments(project, doc.current())) {
                throw conflict("INVALID_STATE", "招标文件尚有关联的生效更正，须先合并更正或重新映射。");
            }
            int changed = db.update("""
                    UPDATE bid_document_version SET status='SUPERSEDED',lock_version=lock_version+1,
                    updated_at=UTC_TIMESTAMP(3),updated_by=? WHERE project_id=? AND document_id=? AND id=?
                    AND status='PUBLISHED' AND version_no<?
                    """, actor, project, doc.id(), doc.current(), version.number());
            if (changed != 1) throw conflict("INVALID_STATE", "不能倒序发布版本。");
        }
        db.update("""
                UPDATE bid_document_version SET status='PUBLISHED',published_at=UTC_TIMESTAMP(3),published_by=?,
                updated_at=UTC_TIMESTAMP(3),updated_by=?,lock_version=lock_version+1 WHERE project_id=? AND id=?
                """, actor, actor, project, id);
        db.update("""
                UPDATE bid_document SET current_version_id=?,updated_by=?,updated_at=UTC_TIMESTAMP(3),
                lock_version=lock_version+1 WHERE project_id=? AND id=?
                """, id, actor, project, doc.id());
        int next = revision + 1;
        // 在项目写锁内一次性冻结全部有效版本，沿用各材料自身的发布人和发布时间。
        db.update("""
                INSERT INTO bid_revision_item(project_id,knowledge_revision,document_id,version_id,published_at,published_by)
                SELECT d.project_id,?,d.id,v.id,v.published_at,v.published_by FROM bid_document d
                JOIN bid_document_version v ON d.project_id=v.project_id AND d.current_version_id=v.id
                WHERE d.project_id=? AND v.status='PUBLISHED'
                """, next, project);
        int count = db.update("""
                UPDATE bid_project SET knowledge_revision=?,lock_version=lock_version+1,updated_by=?,updated_at=UTC_TIMESTAMP(3)
                WHERE id=? AND knowledge_revision=? AND status='ACTIVE'
                """, next, actor, project, revision);
        if (count != 1) throw conflict("KNOWLEDGE_CHANGED", "项目依据已更新，请刷新。");
        int stale = db.update("""
                UPDATE bid_review SET status='STALE',lock_version=lock_version+1,updated_by=?,updated_at=UTC_TIMESTAMP(3)
                WHERE project_id=? AND knowledge_revision<? AND status<>'STALE'
                """, actor, project, next);
        tasks.published(ctx, next);
        return Map.of("versionId", Long.toString(id), "knowledgeRevision", next, "staleReviewCount", stale);
    }

    private long checkTarget(long project, Map<String, Object> metadata) {
        long target = Long.parseLong(metadata.get("targetVersionId").toString());
        if (db.queryForObject("""
                SELECT COUNT(*) FROM bid_document WHERE project_id=? AND current_version_id=? AND kind='TENDER'
                """, Integer.class, project, target) != 1) {
            throw conflict("INVALID_STATE", "请指定本项目当前已发布的招标文件版本。");
        }
        return target;
    }

    private boolean hasAmendments(long project, long target) {
        return db.queryForObject("""
                SELECT COUNT(*) FROM bid_amendment a JOIN bid_document d
                ON d.project_id=a.project_id AND d.current_version_id=a.amendment_version_id
                WHERE a.project_id=? AND a.target_version_id=?
                """, Integer.class, project, target) > 0;
    }

    private static final Pattern CLAUSE = Pattern.compile("^([A-Za-z0-9][A-Za-z0-9.\\-]{0,94})[\\s:：]+");

    private void bindAmendment(BidContext ctx, Document doc, long id, Map<String, Object> meta) {
        long project = ctx.projectId(), target = checkTarget(project, meta);
        Instant effective = Instant.parse(meta.get("effectiveAt").toString());
        if (effective.isAfter(Instant.now())) throw conflict("INVALID_STATE", "更正生效时间未到。");
        Set<?> required = new HashSet<>((List<?>) meta.get("affectedClauseNos"));
        List<String> overlaps = db.queryForList("""
                SELECT a.clause_no FROM bid_amendment a JOIN bid_document d
                ON d.project_id=a.project_id AND d.current_version_id=a.amendment_version_id
                WHERE a.project_id=? AND a.target_version_id=? AND d.id<>?
                """, String.class, project, target, doc.id());
        if (overlaps.stream().anyMatch(required::contains)) {
            throw conflict("INVALID_STATE", "同一条款已有有效更正，请修订原更正文档。");
        }
        Map<String, Long> changes = new HashMap<>();
        Map<String, Integer> originals = new HashMap<>();
        db.query("""
                SELECT version_id,id,body FROM bid_chunk WHERE project_id=? AND version_id IN (?,?)
                """, rs -> {
            boolean change = rs.getLong(1) == id;
            var matcher = CLAUSE.matcher(rs.getString(3).strip());
            if (!matcher.find() || !required.contains(matcher.group(1))) {
                if (change) throw invalid("更正请按每条一个段落列出明确声明的条款编号及替代正文。");
                return;
            }
            String number = matcher.group(1);
            if (change) {
                if (changes.put(number, rs.getLong(2)) != null) throw invalid("更正文档存在重复条款。");
            } else {
                originals.merge(number, 1, Integer::sum);
            }
        }, project, target, id);
        if (!changes.keySet().equals(required) || !originals.keySet().equals(required)
                || originals.values().stream().anyMatch(n -> n != 1)) {
            throw invalid("更正范围与原文中的唯一条款编号不一致。");
        }
        changes.forEach((number, chunk) -> db.update("""
                INSERT INTO bid_amendment(project_id,amendment_version_id,target_version_id,clause_no,
                    source_chunk_id,effective_at,confirmed_by) VALUES(?,?,?,?,?,?,?)
                """, project, id, target, number, chunk, LocalDateTime.ofInstant(effective, ZoneOffset.UTC), ctx.userId()));
    }
}
