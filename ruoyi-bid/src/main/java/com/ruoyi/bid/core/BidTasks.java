package com.ruoyi.bid.core;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

import static com.ruoyi.bid.core.BidSupport.*;

/** 同事务登记任务、首条进度及投递事件。事件序号与 lock_version 一一对应。 */
@Service
public class BidTasks {
    private final JdbcTemplate db;
    private final BidAudit audit;
    private final BidAccess access;
    private final Map<String,BidJob> jobs = new HashMap<>();

    public BidTasks(JdbcTemplate db, BidAudit audit, BidAccess access, List<BidJob> handlers) {
        this.db = db;
        this.audit = audit;
        this.access = access;
        for (BidJob job : handlers) {
            if (jobs.put(job.kind(), job) != null) throw new IllegalStateException("重复任务处理器");
        }
    }

    BidJob job(String kind) {
        BidJob handler = jobs.get(kind);
        if (handler == null) throw new IllegalStateException("缺少任务处理器");
        return handler;
    }

    static String permission(String kind) {
        return switch (kind) {
            case "INGEST" -> "document:add";
            case "REVIEW" -> "review:add";
            case "EXPORT" -> "export:add";
            default -> throw new IllegalArgumentException("未知任务类型");
        };
    }

    public long enqueue(BidContext ctx, String kind, Map<String,?> input) {
        return enqueue(ctx, kind, input, null);
    }

    private long enqueue(BidContext ctx, String kind, Map<String,?> input, Long retryOf) {
        job(kind);
        long id = insert(db, """
                INSERT INTO bid_task(project_id,kind,requested_by,input_json,knowledge_revision,trace_id,updated_by,retry_of_id)
                VALUES(?,?,?,?,?,?,?,?)
                """, ctx.projectId(), kind, ctx.userId(), json(input), kind.equals("INGEST") ? null : ctx.knowledgeRevision(),
                ctx.traceId(), ctx.userId(), retryOf);
        event(ctx.projectId(), id);
        outbox(ctx.projectId(), "TASK_READY", id, Map.of("taskId", String.valueOf(id)));
        return id;
    }

    public void published(BidContext ctx, int revision) {
        outbox(ctx.projectId(), "KNOWLEDGE_PUBLISHED", revision, Map.of("knowledgeRevision", revision));
    }

    private void outbox(long project, String type, long id, Object payload) {
        db.update("INSERT INTO bid_outbox(project_id,event_key,event_type,payload) VALUES(?,?,?,?)",
                project, type + ":" + id, type, json(payload));
    }

    record Row(long project, long id, long actor, String kind, String status, String stage, int progress,
               int version, int attempts, Integer revision, Map<String,Object> input, String trace,
               String result, String error, String lease) {
        boolean terminal() { return !status.equals("RUNNING") && !status.equals("QUEUED"); }

        Map<String,Object> view() {
            Map<String,Object> data = new LinkedHashMap<>();
            data.put("taskId", String.valueOf(id));
            data.put("kind", kind);
            data.put("status", status);
            data.put("stage", stage);
            data.put("progress", progress);
            data.put("lockVersion", version);
            data.put("result", result == null ? null : map(result));
            if (error != null) data.put("error", map(error));
            return data;
        }
    }

    Row row(long project, long id, boolean lock) {
        return db.query("""
              SELECT *,IF(lease_until>UTC_TIMESTAMP(3),lease_token,NULL) AS active_lease
              FROM bid_task WHERE project_id=? AND id=?
              """ + (lock ? " FOR UPDATE" : ""), (rs,n) -> new Row(project, id, rs.getLong("requested_by"),
                rs.getString("kind"),rs.getString("status"),rs.getString("stage"),rs.getInt("progress"),
                rs.getInt("lock_version"),rs.getInt("attempts"),rs.getObject("knowledge_revision", Integer.class),
                map(rs.getString("input_json")),rs.getString("trace_id"),rs.getString("result_json"),
                rs.getString("error_json"),rs.getString("active_lease")), project,id)
                .stream().findFirst().orElseThrow(BidSupport::missing);
    }

    void event(long project, long id) {
        Row task = row(project,id,false);
        db.update("INSERT INTO bid_task_event(project_id,task_id,seq_no,event_type,payload) VALUES(?,?,?,?,?)",
                project, id, task.version()+1, task.terminal() ? "complete" : "progress", json(task.view()));
    }

    Map<String,?> cancel(BidContext ctx, long id, int expected, String reason) {
        Row task = row(ctx.projectId(), id, true);
        checkLock(task.version(), expected);
        if (task.terminal()) throw conflict("INVALID_STATE", "任务已结束。");
        finish(task, "CANCELLED", null, Map.of("code","CANCELLED","message",reason,"retryable",false), ctx.userId());
        return row(ctx.projectId(), id, false).view();
    }

    Map<String,?> retry(BidContext ctx, long id, int expected) {
        Row old = row(ctx.projectId(), id, true);
        checkLock(old.version(), expected);
        if (!"FAILED".equals(old.status()) || old.error() == null || !Boolean.TRUE.equals(map(old.error()).get("retryable")))
            throw conflict("INVALID_STATE", "仅可恢复的失败任务支持重试。");
        access.permission(ctx.userId(), permission(old.kind()));
        if (old.revision() != null) ctx.checkRevision(old.revision());
        if (db.queryForObject("SELECT COUNT(*) FROM bid_task WHERE project_id=? AND retry_of_id=?",
                Integer.class, ctx.projectId(), id) != 0) throw conflict("INVALID_STATE", "该失败任务已有重试记录。");
        job(old.kind()).validateRetry(new BidTask(id, ctx, old.input()));
        if ("INGEST".equals(old.kind())) version(old, "FAILED", "PROCESSING", ctx.userId());
        long next = enqueue(ctx, old.kind(), old.input(), id);
        if (!"EXPORT".equals(old.kind())) return Map.of("taskId", String.valueOf(next), "status", "QUEUED");
        long export = insert(db, """
                INSERT INTO bid_export(project_id,task_id,snapshot_id,requested_by,format) VALUES(?,?,?,?,'XLSX')
                """, ctx.projectId(), next, old.input().get("snapshotId"), ctx.userId());
        return Map.of("taskId", String.valueOf(next), "exportId", String.valueOf(export), "status", "QUEUED");
    }

    private void version(Row task, String from, String to, long actor) {
        int count = db.update("""
                UPDATE bid_document_version SET status=?,lock_version=lock_version+1,updated_by=?,updated_at=UTC_TIMESTAMP(3)
                WHERE project_id=? AND id=? AND status=?
                """, to, actor, task.project(), task.input().get("versionId"), from);
        if (count != 1) throw conflict("INVALID_STATE","文档状态已变化。");
    }

    // 调用方已按项目、任务的顺序持锁。租约在业务落库期间过期也必须回滚。
    void finish(Row task, String status, Map<String,?> result, Map<String,?> error, long actor) {
        boolean success = status.equals("SUCCEEDED");
        int count = db.update("""
                UPDATE bid_task SET status=?,stage=?,progress=?,lease_token=NULL,lease_until=NULL,
                    lock_version=lock_version+1,result_json=?,error_json=?,updated_by=?,updated_at=UTC_TIMESTAMP(3)
                WHERE project_id=? AND id=? AND lock_version=? AND status IN ('RUNNING','QUEUED')
                  AND (? OR (lease_token=? AND lease_until>UTC_TIMESTAMP(3)))
                """, status,status,success ? 100 : task.progress(),result == null ? null : json(result),
                error == null ? null : json(error), actor,task.project(),task.id(),task.version(),
                !success,task.lease());
        if (count != 1) throw conflict("INVALID_STATE", "任务已终止或租约已失效。");
        if ("CANCELLED".equals(status)) {
            db.update("""
                    UPDATE bid_outbox SET status='CANCELLED' WHERE project_id=? AND event_key=? AND status='PENDING'
                    """, task.project(), "TASK_READY:" + task.id());
        }
        if (!success && "INGEST".equals(task.kind())) version(task, "PROCESSING", "FAILED", actor);
        event(task.project(), task.id());
        audit.record(task.project(), actor, "task:finish", "task", task.id(), status,
                Map.of("kind", task.kind(), "attempts", task.attempts()), task.trace());
    }
}
