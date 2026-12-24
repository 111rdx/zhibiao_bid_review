package com.ruoyi.bid.approval;

import static com.ruoyi.bid.core.BidSupport.*;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.*;
import com.ruoyi.bid.core.*;
import com.ruoyi.bid.review.ReviewQueries;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 送审、批准、生成文件与下载共用同一套有效性检查。写路径由 BidApi 按项目串行化。 */
@Component
class ApprovalGuard {
    private static final ObjectMapper CANONICAL = new ObjectMapper()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private final JdbcTemplate db;
    private final ReviewQueries queries;
    private final BidFiles files;

    ApprovalGuard(JdbcTemplate db, ReviewQueries queries, BidFiles files) {
        this.db = db;
        this.queries = queries;
        this.files = files;
    }

    record Review(long projectId, long id, int revision, int lockVersion, String productCode, String productVersion,
                  String creator, String status, Long snapshotId, int clauseCount) {
        void editable() {
            if (!"DRAFT".equals(status) && !"RETURNED".equals(status)) throw state("当前审查单不可编辑");
        }

        void match(String requiredStatus, long expectedSnapshot) {
            if (!requiredStatus.equals(status) || !Objects.equals(snapshotId, expectedSnapshot))
                throw state("审查单状态或当前快照不符");
        }
    }

    record Snapshot(long id, int roundNo, long submitter, Map<String, Object> payload, String digest) {
        void independent(long reviewer) {
            if (reviewer == submitter || ((List<?>) payload.get("authorIds")).contains(Long.toString(reviewer)))
                throw new BidException(403, "SELF_APPROVAL", "提交人和历次内容作者不能复核本单");
        }

        JsonNode tree() {
            return CANONICAL.valueToTree(payload);
        }
    }

    static BidException state(String msg) {
        return conflict("INVALID_STATE", msg);
    }

    Review current(BidContext ctx, long id, Integer expectedLock) {
        var rows = db.query("""
                SELECT knowledge_revision,lock_version,product_code,product_version,created_by,status,
                       current_snapshot_id,JSON_UNQUOTE(JSON_EXTRACT(run_config,'$.clauseCount')) AS clause_count
                  FROM bid_review WHERE project_id=? AND id=?
                """, (rs, i) -> new Review(ctx.projectId(), id, rs.getInt(1), rs.getInt(2), rs.getString(3),
                rs.getString(4), rs.getString(5), rs.getString(6), rs.getObject(7, Long.class), rs.getInt(8)),
                ctx.projectId(), id);
        if (rows.isEmpty()) throw missing();
        Review r = rows.get(0);
        ctx.checkRevision(r.revision());
        if (expectedLock != null) checkLock(r.lockVersion(), expectedLock);
        return r;
    }

    Snapshot freeze(Review r, long actor) {
        int round = db.queryForObject("""
                SELECT COALESCE(MAX(round_no),0)+1 FROM bid_snapshot WHERE project_id=? AND review_id=?
                """, Integer.class, r.projectId(), r.id());
        Map<String, Object> payload = preparePayload(r, actor, round);
        String serialized = canonical(payload);
        String digest = hash(serialized);
        long id = insert(db, """
                INSERT INTO bid_snapshot(project_id,review_id,round_no,submitted_by,author_ids,payload,payload_hash)
                VALUES (?,?,?,?,?,?,?)
                """, r.projectId(), r.id(), round, actor, json(payload.get("authorIds")), serialized, digest);
        return new Snapshot(id, round, actor, payload, digest);
    }

    Snapshot load(long projectId, long reviewId, long id) {
        var rows = db.query("""
                SELECT round_no,submitted_by,payload,payload_hash FROM bid_snapshot
                 WHERE project_id=? AND review_id=? AND id=?
                """, (rs, i) -> new Snapshot(id, rs.getInt(1), rs.getLong(2), map(rs.getString(3)), rs.getString(4)),
                projectId, reviewId, id);
        if (rows.isEmpty()) throw missing();
        Snapshot s = rows.get(0);
        if (!hash(canonical(s.payload())).equals(s.digest())
                || !Long.toString(s.submitter()).equals(s.payload().get("submittedBy"))
                || !Long.toString(reviewId).equals(s.payload().get("reviewId"))
                || !Long.toString(projectId).equals(s.payload().get("projectId")))
            throw state("审查快照完整性校验未通过");
        return s;
    }

    void revalidate(Review r, Snapshot snapshot) {
        String actual = canonical(preparePayload(r, snapshot.submitter(), snapshot.roundNo()));
        if (!hash(actual).equals(snapshot.digest())) throw state("当前内容与送审快照不一致");
    }

    // MySQL JSON 会改变对象键顺序，统一转为普通 Map 后递归排序。十进制指标在查询层以字符串提供。
    static String canonical(Map<String, Object> payload) {
        try {
            return CANONICAL.writeValueAsString(CANONICAL.convertValue(payload, Object.class));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("审查内容无法序列化", e);
        }
    }

    private Map<String, Object> preparePayload(Review r, long submitter, int round) {
        List<Map<String,Object>> blockers = new ArrayList<>(queries.blockers(r.projectId(), r.id()));
        if (!blockers.isEmpty()) {
            String code = blockers.stream().anyMatch(b -> "EVIDENCE_EXPIRED".equals(b.get("code")))
                    ? "EVIDENCE_EXPIRED" : "REVIEW_BLOCKED";
            throw new BidException(422, code, "请先处理审查阻塞项", Map.of("blockers", blockers));
        }
        verifySources(r, null);
        List<Map<String,Object>> clauses = queries.clauses(r.projectId(), r.id());
        if (clauses.isEmpty() || clauses.size() != r.clauseCount())
            throw new BidException(422, "REVIEW_BLOCKED", "有效条款不完整",
                    Map.of("blockers", List.of(Map.of("code", "INCOMPLETE_CLAUSES"))));
        Set<String> authors = new TreeSet<>(db.queryForList("""
                SELECT DISTINCT actor_id FROM bid_audit
                 WHERE project_id=? AND resource_type='review' AND resource_id=? AND action='review:edit'
                   AND outcome='SUCCESS' AND actor_id IS NOT NULL
                """, String.class, r.projectId(), r.id()));
        authors.add(r.creator());
        return Map.of("projectId", Long.toString(r.projectId()), "reviewId", Long.toString(r.id()),
                "knowledgeRevision", r.revision(), "productCode", r.productCode(), "productVersion", r.productVersion(),
                "submittedBy", Long.toString(submitter), "roundNo", round, "authorIds", List.copyOf(authors),
                "clauses", clauses);
    }

    /** 对要求原文与正反两类引用都重新读取规范文本。按版本排序，同一时刻只保留一份原文。 */
    void verifySources(Review r, Long clauseId) {
        String sql = """
                SELECT src.*,k.char_start,k.char_end,k.chunk_hash,k.body,v.text_key,v.text_hash,v.status,
                       d.kind,i.version_id AS published_version,v.metadata
                  FROM (
                    SELECT c.project_id,c.id AS clause_id,c.source_version_id AS version_id,c.source_chunk_id AS chunk_id,
                           NULL AS q_start,NULL AS q_end,NULL AS quote_hash
                      FROM bid_clause c WHERE c.project_id=? AND c.review_id=?
                    UNION ALL
                    SELECT c.project_id,c.id,t.version_id,t.chunk_id,t.char_start,t.char_end,t.quote_hash
                      FROM bid_clause c JOIN bid_requirement q ON q.project_id=c.project_id AND q.clause_id=c.id
                      JOIN bid_citation t ON t.project_id=q.project_id AND t.requirement_id=q.id
                     WHERE c.project_id=? AND c.review_id=?
                  ) src
                  LEFT JOIN bid_chunk k ON k.project_id=src.project_id AND k.version_id=src.version_id AND k.id=src.chunk_id
                  LEFT JOIN bid_document_version v ON v.project_id=src.project_id AND v.id=src.version_id
                  LEFT JOIN bid_document d ON d.project_id=v.project_id AND d.id=v.document_id AND d.current_version_id=v.id
                  LEFT JOIN bid_revision_item i ON i.project_id=v.project_id AND i.knowledge_revision=? AND i.version_id=v.id
                 WHERE (? IS NULL OR src.clause_id=?) ORDER BY src.version_id,src.chunk_id
                """;
        db.query(sql, rs -> {
            String text = null;
            long previous = -1;
            while (rs.next()) {
                long id = rs.getLong("version_id");
                if (!"PUBLISHED".equals(rs.getString("status")) || rs.getObject("published_version") == null
                        || rs.getString("kind") == null || rs.getString("chunk_hash") == null)
                    throw state("来源版本不在当前有效清单");
                if (previous != id) {
                    byte[] data = files.get(rs.getString("text_key"));
                    if (!hash(data).equals(rs.getString("text_hash"))) throw state("规范文本摘要不一致");
                    text = new String(data, StandardCharsets.UTF_8);
                    previous = id;
                }
                int start = rs.getInt("char_start"), end = rs.getInt("char_end");
                if (!matches(text, 0, text.length(), start, end, rs.getString("chunk_hash"))
                        || !text.substring(start, end).equals(rs.getString("body")))
                    throw state("片段内容与原文不一致");
                if (rs.getString("quote_hash") == null) {
                    if ("EVIDENCE".equals(rs.getString("kind"))) throw state("证明材料不能作为原始要求");
                    continue;
                }
                Map<String,Object> meta = map(rs.getString("metadata"));
                if (!"EVIDENCE".equals(rs.getString("kind")) || !"THIRD_PARTY_REPORT".equals(meta.get("evidenceType"))
                        || !r.productCode().equals(meta.get("productCode"))
                        || !r.productVersion().equals(meta.get("productVersion")))
                    throw state("引用不属于指定产品版本");
                if (ReviewQueries.expired((String) meta.get("validUntil")))
                    throw new BidException(422, "EVIDENCE_EXPIRED", "部分证明材料已过期");
                if (!matches(text, start, end, rs.getInt("q_start"), rs.getInt("q_end"), rs.getString("quote_hash")))
                    throw state("引用区间或摘要与原文不一致");
            }
            return null;
        }, r.projectId(), r.id(), r.projectId(), r.id(), r.revision(), clauseId, clauseId);
    }

    static boolean matches(String text, int min, int max, int start, int end, String digest) {
        return start >= min && start < end && end <= max
                && !Character.isLowSurrogate(text.charAt(start)) && !Character.isHighSurrogate(text.charAt(end - 1))
                && hash(text.substring(start, end)).equals(digest);
    }
}
