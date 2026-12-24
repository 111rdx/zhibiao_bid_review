package com.ruoyi.bid.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;
import java.util.UUID;

/**
 * 本机模式下以数据库作为持久队列。首次投递、自动重试和宕机接管走同一个条件领取入口。
 * 固定锁序为项目、任务、业务子表。耗时阶段不占用数据库事务。
 */
@Component
@EnableScheduling
@ConditionalOnProperty(name="bid.worker.enabled", matchIfMissing=true)
public class BidWorker {
    private static final Logger LOG = LoggerFactory.getLogger(BidWorker.class);
    private static final int MAX_ATTEMPTS = 3;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final BidTasks tasks;
    private final BidAccess access;
    private final ApplicationEventPublisher publisher;

    public BidWorker(JdbcTemplate db, PlatformTransactionManager manager, BidTasks tasks, BidAccess access,
                     ApplicationEventPublisher publisher) {
        this.db = db;
        this.tx = new TransactionTemplate(manager);
        this.tasks = tasks;
        this.access = access;
        this.publisher = publisher;
    }

    public record Published(long projectId, int revision) {}
    record Candidate(long project, long id) {}
    record Claim(BidTask task, String kind, String token) {}

    @Scheduled(fixedDelayString="${bid.worker.delay-ms:500}", initialDelay=2000)
    public void dispatch() {
        var candidates = db.query("""
                SELECT project_id,id FROM bid_task
                WHERE (status='QUEUED' AND next_run_at<=UTC_TIMESTAMP(3))
                   OR (status='RUNNING' AND lease_until<=UTC_TIMESTAMP(3))
                ORDER BY id LIMIT 8
                """, (rs, i) -> new Candidate(rs.getLong(1), rs.getLong(2)));
        for (var candidate : candidates) {
            Claim claim = tx.execute(status -> claim(candidate));
            if (claim == null) continue;
            try {
                Object prepared = tasks.job(claim.kind()).prepare(claim.task());
                tx.executeWithoutResult(status -> complete(claim, prepared));
            } catch (Exception failure) {
                tx.executeWithoutResult(status -> fail(claim, failure));
            }
        }
    }

    private BidTasks.Row lock(long project, long id) {
        db.queryForObject("SELECT id FROM bid_project WHERE id=? FOR UPDATE", Long.class, project);
        return tasks.row(project, id, true);
    }

    private BidTask authorized(BidTasks.Row row) {
        var ctx = access.member(row.project(), row.actor(), row.trace(), false);
        String action = BidTasks.permission(row.kind());
        access.permission(row.actor(), action);
        access.requireRole(ctx, action);
        access.active(row.project());
        if (row.revision() != null) ctx.checkRevision(row.revision());
        return new BidTask(row.id(), ctx, row.input());
    }

    private Claim claim(Candidate item) {
        var row = lock(item.project(), item.id());
        if (row.terminal() || row.lease() != null) return null;
        if (row.attempts() >= MAX_ATTEMPTS) {
            tasks.finish(row, "FAILED", null, problem("LEASE_EXPIRED","执行超时，请重试。",true), row.actor());
            return null;
        }
        String token = UUID.randomUUID().toString();
        String stage = switch (row.kind()) {
            case "INGEST" -> "PARSE";
            case "REVIEW" -> "VERIFY";
            default -> "RENDER";
        };
        int changes = db.update("""
                UPDATE bid_task SET status='RUNNING',stage=?,progress=10,attempts=attempts+1,error_json=NULL,
                       lease_token=?,lease_until=UTC_TIMESTAMP(3)+INTERVAL 3 MINUTE,
                       lock_version=lock_version+1,updated_at=UTC_TIMESTAMP(3)
                WHERE project_id=? AND id=? AND ((status='QUEUED' AND next_run_at<=UTC_TIMESTAMP(3))
                    OR (status='RUNNING' AND lease_until<=UTC_TIMESTAMP(3)))
                """, stage, token, item.project(), item.id());
        if (changes != 1) return null;
        db.update("""
                UPDATE bid_outbox SET status='SENT',sent_at=UTC_TIMESTAMP(3),attempts=attempts+1
                WHERE project_id=? AND event_key=? AND status='PENDING'
                """, item.project(), "TASK_READY:" + item.id());
        tasks.event(item.project(), item.id());
        try {
            return new Claim(authorized(row), row.kind(), token);
        } catch (BidException denied) {
            tasks.finish(tasks.row(item.project(), item.id(), true), "FAILED", null,
                    problem(denied.code(), denied.getMessage(), false), row.actor());
            return null;
        }
    }

    private BidTasks.Row current(Claim claim) {
        return lock(claim.task().context().projectId(), claim.task().id());
    }

    private void complete(Claim claim, Object prepared) {
        var current = current(claim);
        if (!claim.token().equals(current.lease())) return;
        var result = tasks.job(claim.kind()).complete(authorized(current), prepared);
        tasks.finish(current, "SUCCEEDED", result, null, current.actor());
    }

    private void fail(Claim claim, Exception failure) {
        var row = current(claim);
        if (!claim.token().equals(row.lease())) return;
        boolean transientError = !(failure instanceof BidException e) || e.status() >= 500;
        var error = failure instanceof BidException e ? problem(e.code(),e.getMessage(),transientError)
                : problem("PROCESSING_ERROR", "处理暂时失败，请稍后重试。", true);
        if (transientError) {
            LOG.warn("任务 {} 第 {} 次执行失败 trace={} type={} at={}", row.id(),row.attempts(),row.trace(),
                    failure.getClass().getName(), failure.getStackTrace().length == 0 ? "-" : failure.getStackTrace()[0]);
        }
        if (!transientError || row.attempts() >= MAX_ATTEMPTS) {
            tasks.finish(row, "FAILED", null, error, row.actor());
            return;
        }
        db.update("""
                UPDATE bid_task SET status='QUEUED',stage='RETRY_WAIT',progress=0,lease_token=NULL,lease_until=NULL,
                       next_run_at=TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3)),lock_version=lock_version+1,updated_at=UTC_TIMESTAMP(3)
                WHERE project_id=? AND id=? AND lease_token=? AND status='RUNNING'
                """, 1 << row.attempts(),row.project(),row.id(),claim.token());
        tasks.event(row.project(),row.id());
    }

    private static Map<String,?> problem(String code, String message, boolean retryable) {
        return Map.of("code",code,"message",message,"retryable",retryable);
    }

    @Scheduled(fixedDelay=2000, initialDelay=3000)
    public void notifyPublished() {
        tx.executeWithoutResult(status -> {
            var events = db.queryForList("""
                    SELECT id,project_id,payload FROM bid_outbox WHERE status='PENDING'
                    AND event_type='KNOWLEDGE_PUBLISHED' ORDER BY id LIMIT 32 FOR UPDATE SKIP LOCKED
                    """);
            for (var event : events) {
                var data = BidSupport.map(event.get("payload").toString());
                publisher.publishEvent(new Published(((Number)event.get("project_id")).longValue(),
                        ((Number)data.get("knowledgeRevision")).intValue()));
                db.update("UPDATE bid_outbox SET status='SENT',sent_at=UTC_TIMESTAMP(3),attempts=attempts+1 WHERE id=?",
                        event.get("id"));
            }
        });
    }

    @Scheduled(fixedDelay=3600000, initialDelay=60000)
    public void expireKeys() {
        db.update("DELETE FROM bid_idempotency WHERE expires_at<UTC_TIMESTAMP(3) LIMIT 1000");
    }
}
