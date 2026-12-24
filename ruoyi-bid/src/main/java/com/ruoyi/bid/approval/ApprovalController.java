package com.ruoyi.bid.approval;

import static com.ruoyi.bid.core.BidSupport.*;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.ruoyi.bid.core.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.*;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/bid/v1/projects/{projectId}/reviews/{reviewId}")
public class ApprovalController {
    private final BidApi api;
    private final JdbcTemplate db;
    private final ApprovalGuard guard;

    public ApprovalController(BidApi api, JdbcTemplate db, ApprovalGuard guard) {
        this.api = api;
        this.db = db;
        this.guard = guard;
    }

    interface StrictInput {
        @JsonAnySetter
        default void reject(String name, Object ignored) {
            throw invalid("请求含未定义的字段");
        }
    }

    record EditClause(@NotNull @PositiveOrZero Integer lockVersion, @NotBlank @Size(max=12000) String responseText,
                @NotNull @Size(max=2048) List<@NotNull @Positive Long> citationIds,
                @Size(max=8000) String deviationNote) implements StrictInput {}

    record SubmitReview(@NotNull @PositiveOrZero Integer lockVersion,
                  @NotNull @PositiveOrZero Integer knowledgeRevision) implements StrictInput {}

    record ReviewDecision(@NotNull @PositiveOrZero Integer lockVersion, @NotNull @PositiveOrZero Integer knowledgeRevision,
                    @NotNull @Positive Long snapshotId, @NotNull @Pattern(regexp="APPROVE|RETURN") String decision,
                    @NotBlank @Size(max=4000) String comment) implements StrictInput {}

    @PutMapping("/clauses/{clauseId}")
    public ResponseEntity<?> edit(@PathVariable long projectId, @PathVariable long reviewId,
                                  @PathVariable long clauseId, @Valid @RequestBody EditClause body) {
        return api.write(projectId, "review:edit", body, 200, ctx -> {
            var review = guard.current(ctx, reviewId, body.lockVersion());
            review.editable();
            if (db.queryForObject("SELECT COUNT(*) FROM bid_clause WHERE project_id=? AND review_id=? AND id=?",
                    Integer.class, projectId, reviewId, clauseId) != 1) throw missing();
            var allowed = db.queryForList("""
                    SELECT t.id FROM bid_citation t JOIN bid_requirement q
                      ON q.project_id=t.project_id AND q.id=t.requirement_id WHERE q.project_id=? AND q.clause_id=?
                    """, Long.class, projectId, clauseId);
            Set<Long> selected = new HashSet<>(body.citationIds());
            if (selected.size() != body.citationIds().size() || !new HashSet<>(allowed).containsAll(selected))
                throw invalid("引用重复或不属于本条款");
            guard.verifySources(review, clauseId);
            db.batchUpdate("UPDATE bid_citation SET selected=? WHERE project_id=? AND id=?",
                    allowed, 100, (ps, id) -> {
                        ps.setBoolean(1, selected.contains(id));
                        ps.setLong(2, projectId);
                        ps.setLong(3, id);
                    });
            db.update("""
                    UPDATE bid_clause SET response_text=?,deviation_note=?,updated_by=?,updated_at=UTC_TIMESTAMP(3),
                           lock_version=lock_version+1 WHERE project_id=? AND review_id=? AND id=?
                    """, body.responseText(), body.deviationNote(), ctx.userId(), projectId, reviewId, clauseId);
            advance(review, review.status(), review.snapshotId(), ctx.userId());
            return Map.of("reviewId", Long.toString(reviewId), "clauseId", Long.toString(clauseId),
                    "lockVersion", review.lockVersion() + 1);
        });
    }

    @PostMapping("/submit")
    public ResponseEntity<?> submit(@PathVariable long projectId, @PathVariable long reviewId,
                                    @Valid @RequestBody SubmitReview body) {
        return api.write(projectId, "review:submit", body, 200, ctx -> {
            ctx.checkRevision(body.knowledgeRevision());
            var review = guard.current(ctx, reviewId, body.lockVersion());
            review.editable();
            var snapshot = guard.freeze(review, ctx.userId());
            advance(review, "IN_REVIEW", snapshot.id(), ctx.userId());
            return Map.of("reviewId", Long.toString(reviewId), "snapshotId", Long.toString(snapshot.id()),
                    "status", "IN_REVIEW", "roundNo", snapshot.roundNo(), "lockVersion", review.lockVersion() + 1);
        });
    }

    @PostMapping("/decisions")
    public ResponseEntity<?> decide(@PathVariable long projectId, @PathVariable long reviewId,
                                    @Valid @RequestBody ReviewDecision body) {
        return api.write(projectId, "review:approve", body, 200, ctx -> {
            ctx.checkRevision(body.knowledgeRevision());
            var review = guard.current(ctx, reviewId, body.lockVersion());
            review.match("IN_REVIEW", body.snapshotId());
            var snapshot = guard.load(projectId, reviewId, body.snapshotId());
            snapshot.independent(ctx.userId());
            boolean approve = "APPROVE".equals(body.decision());
            // 引用到期仍允许退回处理，只有批准路径要求证据全部有效。
            if (approve) guard.revalidate(review, snapshot);
            long decision = insert(db, """
                    INSERT INTO bid_decision(project_id,snapshot_id,reviewer_id,decision,comment)
                    VALUES (?,?,?,?,?)
                    """, projectId, snapshot.id(), ctx.userId(), body.decision(), body.comment());
            String status = approve ? "APPROVED" : "RETURNED";
            advance(review, status, snapshot.id(), ctx.userId());
            return Map.of("decisionId", Long.toString(decision), "reviewId", Long.toString(reviewId),
                    "snapshotId", Long.toString(snapshot.id()), "status", status, "lockVersion", review.lockVersion()+1);
        });
    }

    private void advance(ApprovalGuard.Review r, String status, Long snapshot, long actor) {
        int changed = db.update("""
                UPDATE bid_review SET status=?,current_snapshot_id=?,updated_by=?,updated_at=UTC_TIMESTAMP(3),
                       lock_version=lock_version+1
                 WHERE project_id=? AND id=? AND lock_version=? AND status=? AND knowledge_revision=?
                   AND (current_snapshot_id <=> ?)
                """, status, snapshot, actor, r.projectId(), r.id(), r.lockVersion(), r.status(), r.revision(), r.snapshotId());
        if (changed != 1) throw conflict("VERSION_CONFLICT", "审查单版本已变化");
    }

    @GetMapping("/snapshots/{snapshotId}")
    public ResponseEntity<?> snapshot(@PathVariable long projectId, @PathVariable long reviewId,
                                      @PathVariable long snapshotId) {
        return api.read(projectId, "review:query", ctx -> {
            var snapshot = guard.load(projectId, reviewId, snapshotId);
            return Map.of("snapshotId", Long.toString(snapshotId), "roundNo", snapshot.roundNo(),
                    "payload", snapshot.payload(), "payloadHash", snapshot.digest());
        });
    }

    @GetMapping("/decisions")
    public ResponseEntity<?> decisions(@PathVariable long projectId, @PathVariable long reviewId) {
        return api.read(projectId, "review:query", ctx -> {
            if (db.queryForObject("SELECT COUNT(*) FROM bid_review WHERE project_id=? AND id=?",
                    Integer.class, projectId, reviewId) != 1) throw missing();
            PageArgs page = PageArgs.current();
            long count = db.queryForObject("SELECT COUNT(*) FROM bid_snapshot WHERE project_id=? AND review_id=?",
                    Long.class, projectId, reviewId);
            var rows = db.queryForList("""
                    SELECT s.round_no AS roundNo,CAST(s.id AS CHAR) AS snapshotId,CAST(s.submitted_by AS CHAR) AS submittedBy,
                           DATE_FORMAT(s.submitted_at,'%Y-%m-%dT%H:%i:%s.%fZ') AS submittedAt,
                           CAST(d.id AS CHAR) AS decisionId,CAST(d.reviewer_id AS CHAR) AS reviewerId,d.decision,d.comment,
                           DATE_FORMAT(d.decided_at,'%Y-%m-%dT%H:%i:%s.%fZ') AS decidedAt
                      FROM bid_snapshot s LEFT JOIN bid_decision d ON d.project_id=s.project_id AND d.snapshot_id=s.id
                     WHERE s.project_id=? AND s.review_id=? ORDER BY s.round_no DESC,s.id DESC LIMIT ? OFFSET ?
                    """, projectId, reviewId, page.pageSize(), page.offset());
            return page.result(rows, count);
        });
    }
}
