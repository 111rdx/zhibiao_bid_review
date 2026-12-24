package com.ruoyi.bid.approval;

import static com.ruoyi.bid.approval.ApprovalGuard.state;
import static com.ruoyi.bid.core.BidSupport.*;

import com.ruoyi.bid.core.*;
import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class ExportJob implements BidJob {
    private final JdbcTemplate db;
    private final ApprovalGuard guard;
    private final BidFiles files;

    ExportJob(JdbcTemplate db, ApprovalGuard guard, BidFiles files) {
        this.db = db;
        this.guard = guard;
        this.files = files;
    }

    @Override public String kind() { return "EXPORT"; }

    record Approval(ApprovalGuard.Snapshot snapshot, String reviewer, String approvedAt) {}
    record Rendered(String digest, byte[] bytes) {}

    Approval verify(BidContext ctx, long reviewId, long snapshotId, Integer expectedLock) {
        var review = guard.current(ctx, reviewId, expectedLock);
        review.match("APPROVED", snapshotId);
        var snapshot = guard.load(ctx.projectId(), reviewId, snapshotId);
        guard.revalidate(review, snapshot);
        var rows = db.query("""
                SELECT reviewer_id,DATE_FORMAT(decided_at,'%Y-%m-%dT%H:%i:%s.%fZ')
                  FROM bid_decision WHERE project_id=? AND snapshot_id=? AND decision='APPROVE'
                """, (rs, i) -> new Approval(snapshot, rs.getString(1), rs.getString(2)), ctx.projectId(), snapshotId);
        if (rows.size() != 1) throw state("当前快照缺少批准记录");
        Approval approval = rows.get(0);
        snapshot.independent(Long.parseLong(approval.reviewer()));
        return approval;
    }

    private Approval verify(BidTask task) {
        var input = task.input();
        task.context().checkRevision(((Number) input.get("knowledgeRevision")).intValue());
        return verify(task.context(), Long.parseLong(input.get("reviewId").toString()),
                Long.parseLong(input.get("snapshotId").toString()), ((Number)input.get("lockVersion")).intValue());
    }

    @Override
    public void validateRetry(BidTask failedTask) {
        verify(failedTask);
    }

    @Override
    public Object prepare(BidTask task) throws IOException {
        var approval = verify(task);
        var snapshot = approval.snapshot();
        byte[] bytes = ResponseWorkbook.generate(snapshot.tree(), Long.toString(snapshot.id()),
                approval.reviewer(), approval.approvedAt(), Long.toString(task.context().userId()), Instant.now().toString());
        return new Rendered(snapshot.digest(), bytes);
    }

    @Override
    public Map<String, ?> complete(BidTask task, Object prepared) {
        var rendered = (Rendered) prepared;
        var snapshot = verify(task).snapshot();
        if (!snapshot.digest().equals(rendered.digest())) throw state("文件生成期间快照已变化");
        String objectKey = files.put(rendered.bytes());
        int rows = db.update("""
                UPDATE bid_export SET object_key=?,file_hash=?,finished_at=UTC_TIMESTAMP(3)
                 WHERE project_id=? AND task_id=? AND snapshot_id=? AND requested_by=? AND object_key IS NULL
                """, objectKey, hash(rendered.bytes()), task.context().projectId(), task.id(),
                snapshot.id(), task.context().userId());
        if (rows != 1) throw state("导出记录与任务不一致");
        String id = db.queryForObject("SELECT id FROM bid_export WHERE project_id=? AND task_id=?",
                String.class, task.context().projectId(), task.id());
        return Map.of("exportId", id);
    }
}
