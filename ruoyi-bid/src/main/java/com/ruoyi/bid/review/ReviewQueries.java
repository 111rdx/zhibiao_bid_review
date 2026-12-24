package com.ruoyi.bid.review;

import com.ruoyi.bid.core.PageArgs;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.ruoyi.bid.core.BidSupport.*;

@Service
public class ReviewQueries {
    private final JdbcTemplate db;

    public ReviewQueries(JdbcTemplate db) {
        this.db = db;
    }

    private static final String FILTER = """
            FROM bid_review WHERE project_id=? AND (? IS NULL OR status=?)
                AND (? IS NULL OR knowledge_revision=?)
            """;

    public static boolean expired(String validUntil) {
        return validUntil != null && !Instant.parse(validUntil).isAfter(Instant.now());
    }

    Map<String, Object> list(long project, String status, Integer revision, PageArgs page) {
        if (status != null && !Set.of("DRAFT","IN_REVIEW","RETURNED","APPROVED","STALE").contains(status)) {
            throw invalid("审查单状态无效");
        }
        if (revision != null && revision < 0) throw invalid("知识版本无效");
        long count = db.queryForObject("SELECT COUNT(*) " + FILTER, Long.class,
                project, status, status, revision, revision);
        var rows = db.query("SELECT * " + FILTER + " ORDER BY created_at DESC,id DESC LIMIT ? OFFSET ?",
                (rs, i) -> review(rs), project, status, status, revision, revision, page.pageSize(), page.offset());
        return page.result(rows, count);
    }

    private Map<String, Object> review(ResultSet rs) throws SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("reviewId", rs.getString("id"));
        row.put("taskId", rs.getString("task_id"));
        row.put("productCode", rs.getString("product_code"));
        row.put("productVersion", rs.getString("product_version"));
        row.put("knowledgeRevision", rs.getInt("knowledge_revision"));
        row.put("lockVersion", rs.getInt("lock_version"));
        row.put("createdBy", rs.getString("created_by"));
        row.put("createdAt", rs.getObject("created_at", LocalDateTime.class).toInstant(ZoneOffset.UTC).toString());
        row.put("status", rs.getString("status"));
        row.put("currentSnapshotId", rs.getString("current_snapshot_id"));
        return row;
    }

    Map<String, Object> detail(long project, long id) {
        var row = db.query("SELECT * FROM bid_review WHERE project_id=? AND id=?",
                (rs, i) -> {
                    var detail = review(rs);
                    detail.put("runConfig", map(rs.getString("run_config")));
                    return detail;
                }, project, id).stream().findFirst().orElseThrow(() -> missing());
        var counts = new LinkedHashMap<String,Integer>();
        for (var verdict : ReviewRules.Verdict.values()) counts.put(verdict.name(), 0);
        db.query("SELECT verdict,COUNT(*) FROM bid_clause WHERE project_id=? AND review_id=? GROUP BY verdict",
                rs -> { counts.put(rs.getString(1), rs.getInt(2)); }, project, id);
        row.put("counts", counts);
        var blockers = blockers(project, id);
        if ("STALE".equals(row.get("status"))) blockers.add(Map.of("code", "KNOWLEDGE_CHANGED"));
        row.put("blockers", blockers);
        return row;
    }

    /** 单独核对每个原子条件，防止非强制 NOT_MET 掩盖同条内的缺证。 */
    public List<Map<String,Object>> blockers(long project, long reviewId) {
        List<Map<String,Object>> blockers = new ArrayList<>();
        db.query("""
                SELECT c.clause_no,c.mandatory,c.deviation_note,c.response_text,
                  r.id,r.verdict,r.reason,x.selected,x.relation,v.metadata->>'$.validUntil' AS expiry
                FROM bid_clause c JOIN bid_requirement r ON r.project_id=c.project_id AND r.clause_id=c.id
                LEFT JOIN bid_citation x ON x.project_id=r.project_id AND x.requirement_id=r.id
                LEFT JOIN bid_document_version v ON v.project_id=x.project_id AND v.id=x.version_id
                WHERE c.project_id=? AND c.review_id=? ORDER BY c.id,r.seq_no,x.id
                """, rs -> {
            boolean more = rs.next();
            if (!more) blockers.add(Map.of("code", "NO_CLAUSES"));
            while (more) {
                String no = rs.getString("clause_no");
                String id = rs.getString("id");
                String verdict = rs.getString("verdict");
                String note = rs.getString("deviation_note");
                String response = rs.getString("response_text");
                String reason = rs.getString("reason");
                String code = switch (verdict) {
                    case "MET" -> null;
                    case "NOT_MET" -> rs.getBoolean("mandatory") ? "MANDATORY_NOT_MET"
                            : note == null || note.isBlank() ? "DEVIATION_REQUIRED" : null;
                    default -> verdict;
                };
                boolean supported = false;
                do {
                    if (expired(rs.getString("expiry"))) code = "EVIDENCE_EXPIRED";
                    String expected = "MET".equals(verdict) ? "SUPPORT" : "REFUTE";
                    supported |= rs.getBoolean("selected") && expected.equals(rs.getString("relation"));
                    more = rs.next();
                } while (more && id.equals(rs.getString("id")));
                if (code == null && !supported) code = "CITATION_REQUIRED";
                if (code == null && (response == null || response.isBlank())) code = "RESPONSE_REQUIRED";
                if (code != null) blockers.add(Map.of("clauseNo", no, "requirementId", id, "code", code,
                        "reason", reason == null ? "" : reason));
            }
            return null;
        }, project, reviewId);
        return blockers;
    }

    private static final String MATCH = """
            FROM bid_clause WHERE project_id=? AND review_id=? AND (? IS NULL OR clause_no=?)
              AND (? IS NULL OR verdict=?)
            """;

    Map<String, Object> page(long project, long review, String no, String verdict, PageArgs page) {
        if (verdict != null && !Set.of("MET","NOT_MET","INSUFFICIENT","CONFLICT").contains(verdict)) {
            throw invalid("无效的条款判定");
        }
        if (db.queryForObject("SELECT COUNT(*) FROM bid_review WHERE project_id=? AND id=?",
                Integer.class, project, review) == 0) throw missing();
        long count = db.queryForObject("SELECT COUNT(*) " + MATCH, Long.class, project, review, no, no, verdict, verdict);
        return page.result(fetch(project, review, no, verdict, page.pageSize(), page.offset()), count);
    }

    public List<Map<String,Object>> clauses(long project, long review) {
        return fetch(project, review, null, null, Integer.MAX_VALUE, 0);
    }

    // 先按条款分页，再一次连接所有条件和引用。不能直接在连接结果上 LIMIT。
    private List<Map<String,Object>> fetch(long project, long review, String no, String verdict, int limit, int offset) {
        return db.query("""
                SELECT c.*,s.body AS source_text,s.page_no AS source_page,
                  r.id AS rid,r.metric,r.comparison_op,r.threshold,r.unit,r.expected_text,r.constraints_json,
                  r.verdict AS req_verdict,r.reason AS req_reason,
                  x.id AS xid,x.version_id,x.chunk_id,x.char_start,x.char_end,x.quote_hash,x.fact_kind,
                  x.observed_value,x.observed_unit,x.test_context,x.relation,x.selected,
                  e.page_no,e.locator,e.char_start AS base_offset,e.body,v.metadata->>'$.validUntil' AS expiry
                FROM (SELECT * %s ORDER BY id LIMIT ? OFFSET ?) c
                JOIN bid_chunk s ON s.project_id=c.project_id AND s.id=c.source_chunk_id AND s.version_id=c.source_version_id
                JOIN bid_requirement r ON r.project_id=c.project_id AND r.clause_id=c.id
                LEFT JOIN bid_citation x ON x.project_id=r.project_id AND x.requirement_id=r.id
                LEFT JOIN bid_chunk e ON e.project_id=x.project_id AND e.id=x.chunk_id AND e.version_id=x.version_id
                LEFT JOIN bid_document_version v ON v.project_id=x.project_id AND v.id=x.version_id
                ORDER BY c.id,r.seq_no,x.id
                """.formatted(MATCH), rs -> {
            List<Map<String,Object>> rows = new ArrayList<>();
            boolean more = rs.next();
            while (more) {
                String clauseId = rs.getString("id");
                Map<String,Object> clause = new LinkedHashMap<>();
                clause.put("clauseId", clauseId);
                clause.put("clauseNo", rs.getString("clause_no"));
                clause.put("sourceText", rs.getString("source_text"));
                clause.put("sourcePage", rs.getObject("source_page"));
                clause.put("sourceVersionId", rs.getString("source_version_id"));
                clause.put("sourceChunkId", rs.getString("source_chunk_id"));
                clause.put("mandatory", rs.getBoolean("mandatory"));
                clause.put("ruleTree", map(rs.getString("rule_tree")));
                clause.put("verdict", rs.getString("verdict"));
                clause.put("responseText", rs.getString("response_text"));
                clause.put("deviationNote", rs.getString("deviation_note"));
                clause.put("reason", rs.getString("reason"));
                List<Map<String,Object>> requirements = new ArrayList<>();
                List<Map<String,Object>> citations = new ArrayList<>();
                do {
                    String reqId = rs.getString("rid");
                    Map<String,Object> requirement = new LinkedHashMap<>();
                    requirement.put("requirementId", reqId);
                    requirement.put("metric", rs.getString("metric"));
                    requirement.put("operator", rs.getString("comparison_op"));
                    requirement.put("threshold", decimal(rs.getBigDecimal("threshold")));
                    requirement.put("unit", rs.getString("unit"));
                    requirement.put("expectedText", rs.getString("expected_text"));
                    requirement.put("constraints", map(rs.getString("constraints_json")));
                    requirement.put("verdict", rs.getString("req_verdict"));
                    requirement.put("reason", rs.getString("req_reason"));
                    List<String> ids = new ArrayList<>();
                    do {
                        if (rs.getString("xid") != null) {
                            ids.add(rs.getString("xid"));
                            citations.add(citation(rs));
                        }
                        more = rs.next();
                    } while (more && reqId.equals(rs.getString("rid")));
                    requirement.put("citationIds", ids);
                    requirements.add(requirement);
                } while (more && clauseId.equals(rs.getString("id")));
                clause.put("requirements", requirements);
                clause.put("citations", citations);
                rows.add(clause);
            }
            return rows;
        }, project, review, no, no, verdict, verdict, limit, offset);
    }

    private Map<String,Object> citation(ResultSet rs) throws SQLException {
        int start = rs.getInt("char_start"), end = rs.getInt("char_end"), base = rs.getInt("base_offset");
        Map<String,Object> item = new LinkedHashMap<>();
        item.put("citationId", rs.getString("xid"));
        item.put("requirementId", rs.getString("rid"));
        item.put("versionId", rs.getString("version_id"));
        item.put("chunkId", rs.getString("chunk_id"));
        item.put("charStart", start);
        item.put("charEnd", end);
        String body = rs.getString("body");
        if (body == null || start < base || end <= start || end - base > body.length())
            throw conflict("INVALID_STATE", "引用区间超出原片段。");
        String quote = body.substring(start - base, end - base);
        String digest = rs.getString("quote_hash");
        if (!hash(quote).equals(digest)) throw conflict("INVALID_STATE", "引用摘要与原文不符。");
        item.put("quote", quote);
        item.put("quoteHash", digest);
        item.put("page", rs.getObject("page_no"));
        item.put("locator", map(rs.getString("locator")));
        item.put("factKind", rs.getString("fact_kind"));
        item.put("observedValue", decimal(rs.getBigDecimal("observed_value")));
        item.put("observedUnit", rs.getString("observed_unit"));
        item.put("testContext", map(rs.getString("test_context")));
        item.put("relation", rs.getString("relation"));
        item.put("selected", rs.getBoolean("selected"));
        item.put("validUntil", rs.getString("expiry"));
        return item;
    }

    private static String decimal(BigDecimal value) {
        return value == null ? null : value.stripTrailingZeros().toPlainString();
    }
}
