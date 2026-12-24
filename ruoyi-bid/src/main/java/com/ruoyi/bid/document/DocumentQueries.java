package com.ruoyi.bid.document;

import com.ruoyi.bid.core.BidSupport;
import com.ruoyi.bid.core.PageArgs;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import static com.ruoyi.bid.core.BidSupport.*;

@Service
class DocumentQueries {
    private final JdbcTemplate db;

    DocumentQueries(JdbcTemplate db) {
        this.db = db;
    }

    record Document(String documentId, String kind, String title, String currentVersionId, int latestVersionNo,
                    String latestVersionId, String latestStatus, int lockVersion, String updatedAt) {}
    record Version(String versionId, int versionNo, String status, String contentHash, String textHash,
                   String parserVersion, Map<String, Object> metadata, int lockVersion, String taskId,
                   Map<String, Object> error, String createdAt, String publishedAt) {}
    record Chunk(String chunkId, String versionId, int seqNo, Integer page, String sectionPath,
                 Map<String, Object> locator, int charStart, int charEnd, String body,
                 String chunkHash, boolean superseded) {}

    static String time(ResultSet rs, String column) throws SQLException {
        var value = rs.getObject(column, LocalDateTime.class);
        return value == null ? null : value.toInstant(ZoneOffset.UTC).toString();
    }

    Object documents(long project, String kind, String keyword) {
        if (kind != null && !Set.of("TENDER", "EVIDENCE", "AMENDMENT").contains(kind)) throw invalid("文档类型不正确。");
        if (keyword != null && keyword.length() > 255) throw invalid("关键字过长。");
        var page = PageArgs.current();
        String filter = """
                FROM bid_document d JOIN bid_document_version v ON v.project_id=d.project_id
                AND v.document_id=d.id AND v.version_no=d.latest_version_no
                WHERE d.project_id=? AND (? IS NULL OR d.kind=?) AND (? IS NULL OR LOCATE(?,d.title)>0)
                """;
        Long total = db.queryForObject("SELECT COUNT(*) " + filter, Long.class, project, kind, kind, keyword, keyword);
        var rows = db.query("""
                SELECT d.id,d.kind,d.title,d.current_version_id,d.latest_version_no,v.id,v.status,d.lock_version,d.updated_at
                """ + filter + " ORDER BY d.updated_at DESC,d.id DESC LIMIT ? OFFSET ?", (rs, i) ->
                new Document(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getInt(5),
                        rs.getString(6), rs.getString(7), rs.getInt(8), time(rs, "updated_at")),
                project, kind, kind, keyword, keyword, page.pageSize(), page.offset());
        return page.result(rows, total);
    }

    Object versions(long project, long doc) {
        var page = PageArgs.current();
        Long total = db.queryForObject("""
                SELECT COUNT(*) FROM bid_document_version WHERE project_id=? AND document_id=?
                """, Long.class, project, doc);
        if (total == 0) throw missing();
        var rows = db.query("""
                SELECT v.id,v.version_no,v.status,v.content_hash,v.text_hash,v.parser_version,v.metadata,
                       v.lock_version,t.id,t.error_json,v.created_at,v.published_at
                FROM bid_document_version v LEFT JOIN bid_task t ON t.project_id=v.project_id AND t.id=(
                    SELECT MAX(j.id) FROM bid_task j WHERE j.project_id=v.project_id AND j.kind='INGEST'
                    AND j.input_json->>'$.versionId'=CAST(v.id AS CHAR))
                WHERE v.project_id=? AND v.document_id=? ORDER BY v.version_no DESC,v.id DESC LIMIT ? OFFSET ?
                """, (rs, i) -> new Version(rs.getString(1), rs.getInt(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getString(6), map(rs.getString(7)), rs.getInt(8), rs.getString(9),
                        rs.getString(10) == null ? null : map(rs.getString(10)), time(rs, "created_at"),
                        time(rs, "published_at")), project, doc, page.pageSize(), page.offset());
        return page.result(rows, total);
    }

    private static final String CHUNK_SQL = """
            SELECT c.id,c.version_id,c.seq_no,c.page_no,c.section_path,c.locator,c.char_start,c.char_end,
                   c.body,c.chunk_hash,v.status
            FROM bid_chunk c JOIN bid_document_version v ON v.project_id=c.project_id AND v.id=c.version_id
            WHERE c.project_id=? AND c.version_id=?
            """;

    private Chunk chunkRow(ResultSet rs, int index) throws SQLException {
        String body = rs.getString(9);
        if (!hash(body).equals(rs.getString(10))) throw conflict("INVALID_STATE", "原文片段摘要不一致。");
        return new Chunk(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getObject(4, Integer.class),
                rs.getString(5), map(rs.getString(6)), rs.getInt(7), rs.getInt(8), body, rs.getString(10),
                "SUPERSEDED".equals(rs.getString(11)));
    }

    Object chunks(long project, long version) {
        var page = PageArgs.current();
        if (db.queryForObject("SELECT COUNT(*) FROM bid_document_version WHERE project_id=? AND id=?",
                Integer.class, project, version) == 0) throw missing();
        Long total = db.queryForObject("SELECT COUNT(*) FROM bid_chunk WHERE project_id=? AND version_id=?",
                Long.class, project, version);
        var rows = db.query(CHUNK_SQL + " ORDER BY c.seq_no,c.id LIMIT ? OFFSET ?", this::chunkRow,
                project, version, page.pageSize(), page.offset());
        return page.result(rows, total);
    }

    Object chunk(long project, long version, long id) {
        return db.query(CHUNK_SQL + " AND c.id=?", this::chunkRow, project, version, id)
                .stream().findFirst().orElseThrow(BidSupport::missing);
    }
}
