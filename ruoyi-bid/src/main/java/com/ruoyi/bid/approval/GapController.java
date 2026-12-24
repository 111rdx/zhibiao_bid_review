package com.ruoyi.bid.approval;

import static com.ruoyi.bid.approval.ApprovalGuard.state;
import static com.ruoyi.bid.core.BidSupport.*;

import com.ruoyi.bid.core.*;
import com.ruoyi.bid.review.ReviewQueries;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.*;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/bid/v1/projects/{projectId}")
public class GapController {
    private final BidApi api;
    private final JdbcTemplate db;
    private final ApprovalGuard guard;

    public GapController(BidApi api, JdbcTemplate db, ApprovalGuard guard) {
        this.api = api;
        this.db = db;
        this.guard = guard;
    }

    record OpenGap(@NotNull @Positive Long clauseId, @NotNull @Positive Long requirementId,
                  @NotNull @Positive Long assigneeId, @NotBlank @Size(max=4000) String reason)
            implements ApprovalController.StrictInput {}
    record SubmitEvidence(@NotNull @PositiveOrZero Integer lockVersion, @NotNull @Positive Long versionId,
                  @Size(max=4000) String note) implements ApprovalController.StrictInput {}
    record ResolveGap(@NotNull @PositiveOrZero Integer lockVersion, @NotNull @Pattern(regexp="CLOSE|CANCEL|REOPEN") String action,
                   @NotBlank @Size(max=4000) String reason, @Positive Long newReviewId)
            implements ApprovalController.StrictInput {}

    @PostMapping("/reviews/{reviewId}/gaps")
    public ResponseEntity<?> create(@PathVariable long projectId, @PathVariable long reviewId,
                                    @Valid @RequestBody OpenGap body) {
        return api.write(projectId, "gap:add", body, 200, ctx -> {
            guard.current(ctx, reviewId, null).editable();
            var requirement = db.queryForList("""
                    SELECT q.verdict FROM bid_requirement q JOIN bid_clause c ON c.project_id=q.project_id AND c.id=q.clause_id
                     WHERE c.project_id=? AND c.review_id=? AND c.id=? AND q.id=? FOR UPDATE
                    """, String.class, projectId, reviewId, body.clauseId(), body.requirementId());
            if (requirement.isEmpty()) throw missing();
            if ("MET".equals(requirement.get(0))) throw state("已满足的条件无需补证");
            if (db.queryForObject("""
                    SELECT COUNT(*) FROM bid_member m JOIN sys_user u ON u.user_id=m.user_id
                     WHERE m.project_id=? AND m.user_id=? AND m.active=1 AND m.role_code IN ('OWNER','EDITOR')
                       AND u.status='0' AND u.del_flag='0'
                    """, Integer.class, projectId, body.assigneeId()) == 0) throw invalid("请指定本项目的有效编辑人员");
            if (db.queryForObject("""
                    SELECT COUNT(*) FROM bid_gap WHERE project_id=? AND review_id=? AND requirement_id=?
                       AND status IN ('OPEN','SUBMITTED')
                    """, Integer.class, projectId, reviewId, body.requirementId()) != 0) throw state("该条件已有未结补证任务");
            long id = insert(db, """
                    INSERT INTO bid_gap(project_id,review_id,requirement_id,assignee_id,reason,status,updated_by)
                    VALUES (?,?,?,?,?,'OPEN',?)
                    """, projectId, reviewId, body.requirementId(), body.assigneeId(), body.reason(), ctx.userId());
            return response(id, "OPEN", 0);
        });
    }

    @GetMapping("/gaps")
    public ResponseEntity<?> list(@PathVariable long projectId, @RequestParam(required=false) Long reviewId,
                                  @RequestParam(required=false) Long assigneeId, @RequestParam(required=false) String status) {
        return api.read(projectId, "gap:list", ctx -> {
            if (status != null && !Set.of("OPEN","SUBMITTED","CLOSED","CANCELLED").contains(status))
                throw invalid("无效的补证状态");
            PageArgs page = PageArgs.current();
            String where = """
                     FROM bid_gap g JOIN bid_requirement q ON q.project_id=g.project_id AND q.id=g.requirement_id
                    WHERE g.project_id=? AND (? IS NULL OR g.review_id=?) AND (? IS NULL OR g.assignee_id=?)
                      AND (? IS NULL OR g.status=?)
                    """;
            long count = db.queryForObject("SELECT COUNT(*) " + where, Long.class,
                    projectId, reviewId, reviewId, assigneeId, assigneeId, status, status);
            var rows = db.queryForList("""
                    SELECT CAST(g.id AS CHAR) AS gapId,CAST(g.review_id AS CHAR) AS reviewId,CAST(q.clause_id AS CHAR) AS clauseId,
                           CAST(g.requirement_id AS CHAR) AS requirementId,CAST(g.assignee_id AS CHAR) AS assigneeId,
                           g.reason,g.status,g.lock_version AS lockVersion,CAST(g.version_id AS CHAR) AS versionId,
                           CAST(g.new_review_id AS CHAR) AS newReviewId,g.resolution_note AS resolutionNote,
                           CAST(JSON_OBJECT('items',g.submissions) AS CHAR) AS submissions
                    """ + where + " ORDER BY g.id DESC LIMIT ? OFFSET ?", projectId, reviewId, reviewId,
                    assigneeId, assigneeId, status, status, page.pageSize(), page.offset());
            rows.forEach(row -> {
                Object history = map((String) row.get("submissions")).get("items");
                row.put("submissions", history == null ? List.of() : history);
            });
            return page.result(rows, count);
        });
    }

    record Gap(long id, long reviewId, long assignee, String status, int lockVersion) {}

    private Gap open(long projectId, long id, int expected) {
        var rows = db.query("""
                SELECT review_id,assignee_id,status,lock_version FROM bid_gap WHERE project_id=? AND id=? FOR UPDATE
                """, (rs, i) -> new Gap(id, rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getInt(4)), projectId, id);
        if (rows.isEmpty()) throw missing();
        Gap gap = rows.get(0);
        checkLock(gap.lockVersion(), expected);
        if (!Set.of("OPEN","SUBMITTED").contains(gap.status())) throw state("补证任务已结束");
        return gap;
    }

    @PostMapping("/gaps/{gapId}/submit")
    public ResponseEntity<?> submit(@PathVariable long projectId, @PathVariable long gapId,
                                    @Valid @RequestBody SubmitEvidence body) {
        return api.write(projectId, "gap:submit", body, 200, ctx -> {
            Gap gap = open(projectId, gapId, body.lockVersion());
            if (gap.assignee() != ctx.userId()) throw new BidException(403,"FORBIDDEN","仅经办人可提交补证材料");
            var valid = db.queryForList("""
                    SELECT v.metadata FROM bid_document_version v
                      JOIN bid_document d ON d.project_id=v.project_id AND d.id=v.document_id
                      JOIN bid_review r ON r.project_id=v.project_id AND r.id=?
                      JOIN bid_gap g ON g.project_id=r.project_id AND g.review_id=r.id AND g.id=?
                      JOIN bid_requirement q ON q.project_id=g.project_id AND q.id=g.requirement_id
                     WHERE v.project_id=? AND v.id=? AND v.status IN ('READY','PUBLISHED') AND d.kind='EVIDENCE'
                       AND v.metadata->>'$.evidenceType'=q.constraints_json->>'$.evidenceType'
                       AND (v.metadata->>'$.testContext' IS NULL
                            OR v.metadata->>'$.testContext'=q.constraints_json->>'$.testContext')
                       AND BINARY JSON_UNQUOTE(JSON_EXTRACT(v.metadata,'$.productCode'))=BINARY r.product_code
                       AND BINARY JSON_UNQUOTE(JSON_EXTRACT(v.metadata,'$.productVersion'))=BINARY r.product_version
                    """, String.class, gap.reviewId(), gapId, projectId, body.versionId());
            if (valid.isEmpty()) throw invalid("请提交本项目已就绪或已发布且产品版本、证明类型及工况匹配的材料");
            if (ReviewQueries.expired((String)map(valid.get(0)).get("validUntil")))
                throw new BidException(422, "EVIDENCE_EXPIRED", "证明材料已过期");
            db.update("""
                    UPDATE bid_gap SET version_id=?,status='SUBMITTED',updated_by=?,updated_at=UTC_TIMESTAMP(3),
                           lock_version=lock_version+1,submissions=JSON_ARRAY_APPEND(COALESCE(submissions,JSON_ARRAY()),'$',
                           JSON_OBJECT('versionId',?,'submittedBy',?,'note',?,
                           'submittedAt',DATE_FORMAT(UTC_TIMESTAMP(3),'%Y-%m-%dT%H:%i:%s.%fZ')))
                     WHERE project_id=? AND id=?
                    """, body.versionId(), ctx.userId(), body.versionId().toString(), Long.toString(ctx.userId()),
                    body.note(), projectId, gapId);
            return response(gapId, "SUBMITTED", gap.lockVersion()+1);
        });
    }

    @PostMapping("/gaps/{gapId}/resolve")
    public ResponseEntity<?> resolve(@PathVariable long projectId, @PathVariable long gapId,
                                     @Valid @RequestBody ResolveGap body) {
        return api.write(projectId, "gap:resolve", body, 200, ctx -> {
            Gap gap = open(projectId, gapId, body.lockVersion());
            if (!"CANCEL".equals(body.action()) && !"SUBMITTED".equals(gap.status()))
                throw state("当前操作要求经办人已提交补证材料");
            String next = switch (body.action()) {
                case "CANCEL" -> "CANCELLED";
                case "REOPEN" -> "OPEN";
                case "CLOSE" -> {
                    if (body.newReviewId() == null) throw invalid("结案需关联新的审查单");
                    proveResolution(ctx, gap, body.newReviewId());
                    yield "CLOSED";
                }
                default -> throw invalid("无效的处理动作");
            };
            db.update("""
                    UPDATE bid_gap SET status=?,resolution_note=?,new_review_id=?,updated_by=?,updated_at=UTC_TIMESTAMP(3),
                           lock_version=lock_version+1 WHERE project_id=? AND id=?
                    """, next, body.reason(), "CLOSED".equals(next) ? body.newReviewId() : null, ctx.userId(), projectId, gapId);
            return response(gapId, next, gap.lockVersion()+1);
        });
    }

    /** 结案必须回到同一产品、同一来源条款、同一条件和已提交的证明。更正替代的要求须撤销重建。 */
    private void proveResolution(BidContext ctx, Gap gap, long newId) {
        var current = guard.current(ctx, newId, null);
        var clauses = db.queryForList("""
                SELECT DISTINCT nc.id FROM bid_gap g
                  JOIN bid_review oldr ON oldr.project_id=g.project_id AND oldr.id=g.review_id
                  JOIN bid_requirement oq ON oq.project_id=g.project_id AND oq.id=g.requirement_id
                  JOIN bid_clause oc ON oc.project_id=g.project_id AND oc.id=oq.clause_id
                  JOIN bid_review nr ON nr.project_id=g.project_id AND nr.id=? AND nr.status<>'STALE'
                    AND nr.knowledge_revision>oldr.knowledge_revision
                    AND BINARY nr.product_code=BINARY oldr.product_code AND BINARY nr.product_version=BINARY oldr.product_version
                  JOIN bid_clause nc ON nc.project_id=g.project_id AND nc.review_id=nr.id AND nc.source_version_id=oc.source_version_id
                    AND nc.source_chunk_id=oc.source_chunk_id AND nc.clause_no=oc.clause_no
                  JOIN bid_requirement nq ON nq.project_id=g.project_id AND nq.clause_id=nc.id AND nq.seq_no=oq.seq_no
                    AND nq.metric=oq.metric AND nq.comparison_op=oq.comparison_op AND (nq.threshold <=> oq.threshold)
                    AND (nq.unit <=> oq.unit) AND (nq.expected_text <=> oq.expected_text) AND nq.constraints_json=oq.constraints_json
                  JOIN bid_citation t ON t.project_id=g.project_id AND t.requirement_id=nq.id AND t.relation='SUPPORT'
                 WHERE g.project_id=? AND g.id=? AND nq.verdict='MET'
                   AND JSON_CONTAINS(g.submissions,JSON_OBJECT('versionId',CAST(t.version_id AS CHAR)))
                """, Long.class, newId, ctx.projectId(), gap.id());
        if (clauses.size() != 1) throw state("新审查单尚未以已提交材料证明原条件满足");
        guard.verifySources(current, clauses.get(0));
    }

    private static Map<String,Object> response(long id, String status, int lock) {
        return Map.of("gapId", Long.toString(id), "status", status, "lockVersion", lock);
    }
}
