package com.ruoyi.bid.core;

import com.ruoyi.common.constant.CacheConstants;
import com.ruoyi.common.core.redis.RedisCache;
import com.ruoyi.common.utils.SecurityUtils;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.ruoyi.bid.core.BidSupport.*;

@RestController
@RequestMapping("/bid/v1/projects/{projectId}/tasks")
public class BidTaskController {
    private final BidApi api;
    private final BidTasks tasks;
    private final BidAccess access;
    private final JdbcTemplate db;
    private final RedisCache sessions;
    private final ScheduledExecutorService scheduler;
    private final Semaphore subscriptions = new Semaphore(128);

    public BidTaskController(BidApi api, BidTasks tasks, BidAccess access, JdbcTemplate db, RedisCache sessions,
                             @Qualifier("scheduledExecutorService") ScheduledExecutorService scheduler) {
        this.api = api;
        this.tasks = tasks;
        this.access = access;
        this.db = db;
        this.sessions = sessions;
        this.scheduler = scheduler;
    }

    record Cancel(@NotNull Integer lockVersion, @NotBlank @Size(max=500) String reason) {}
    record Retry(@NotNull Integer lockVersion) {}

    /** 仅返回进度摘要。输入、错误及下载权限仍由各自的详情接口校验。 */
    @GetMapping
    public ResponseEntity<?> list(@PathVariable long projectId) {
        return api.read(projectId, "task:query", ctx -> {
            PageArgs page = PageArgs.current();
            var rows = db.queryForList("""
                    SELECT CAST(t.id AS CHAR) AS taskId,t.kind,t.status,t.progress,t.stage,t.attempts,
                           t.lock_version AS lockVersion,CAST(x.id AS CHAR) AS exportId,
                           CAST(r.id AS CHAR) AS reviewId,
                           DATE_FORMAT(t.created_at,'%Y-%m-%dT%H:%i:%s.%fZ') AS createdAt
                    FROM bid_task t
                    LEFT JOIN bid_export x ON x.project_id=t.project_id AND x.task_id=t.id
                    LEFT JOIN bid_review r ON r.project_id=t.project_id AND r.task_id=t.id
                    WHERE t.project_id=? ORDER BY t.id DESC LIMIT ? OFFSET ?
                    """, projectId, page.pageSize(), page.offset());
            return page.result(rows, db.queryForObject(
                    "SELECT COUNT(*) FROM bid_task WHERE project_id=?", Long.class, projectId));
        });
    }

    @GetMapping("/{taskId}")
    public ResponseEntity<?> get(@PathVariable long projectId, @PathVariable long taskId) {
        return api.read(projectId, "task:query", ctx -> {
            var task = tasks.row(projectId, taskId, false);
            var view = task.view();
            view.put("attempts", task.attempts());
            view.put("traceId", task.trace());
            return view;
        });
    }

    @PostMapping("/{taskId}/cancel")
    public ResponseEntity<?> cancel(@PathVariable long projectId, @PathVariable long taskId,
                                     @Valid @RequestBody Cancel body) {
        return api.write(projectId, "task:cancel", body, 200,
                ctx -> tasks.cancel(ctx, taskId, body.lockVersion(), body.reason()));
    }

    @PostMapping("/{taskId}/retry")
    public ResponseEntity<?> retry(@PathVariable long projectId, @PathVariable long taskId,
                                    @Valid @RequestBody Retry body) {
        return api.write(projectId, "task:retry", body, 202, ctx -> tasks.retry(ctx, taskId, body.lockVersion()));
    }

    @GetMapping("/{taskId}/events")
    public ResponseEntity<SseEmitter> events(@PathVariable long projectId, @PathVariable long taskId,
            @RequestHeader(name="Last-Event-ID", defaultValue="0") int last) {
        var user = SecurityUtils.getLoginUser();
        api.read(projectId, "task:query", ctx -> {
            var task = tasks.row(projectId, taskId, false);
            if (last < 0 || last > task.version()+1) throw invalid("事件序号超出范围。");
            Integer first = db.queryForObject("SELECT MIN(seq_no) FROM bid_task_event WHERE project_id=? AND task_id=?",
                    Integer.class,projectId,taskId);
            if (first == null || last+1 < first)
                throw new BidException(410, "EVENTS_EXPIRED", "事件已过期，请查询任务状态。");
            return task.view();
        });
        if (!subscriptions.tryAcquire()) throw new BidException(429, "RATE_LIMITED", "进度订阅已满，请稍后重试。");
        var stream = new Subscription(projectId, taskId, last, user.getUserId(),
                CacheConstants.LOGIN_TOKEN_KEY + user.getToken(), BidAudit.trace());
        stream.start();
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM)
                .header("Cache-Control", "no-store").header("X-Accel-Buffering","no").body(stream.emitter);
    }

    private class Subscription implements Runnable {
        final long project, task, user;
        final String session, trace;
        final SseEmitter emitter = new SseEmitter(180_000L);
        final AtomicBoolean closed = new AtomicBoolean();
        int last, idle;

        Subscription(long project, long task, int last, long user, String session, String trace) {
            this.project = project;
            this.task = task;
            this.last = last;
            this.user = user;
            this.session = session;
            this.trace = trace;
        }

        void start() {
            emitter.onCompletion(this::close);
            emitter.onTimeout(this::close);
            emitter.onError(e -> close());
            scheduler.execute(this);
        }

        void close() {
            if (closed.compareAndSet(false,true)) subscriptions.release();
        }

        void check() {
            if (!Boolean.TRUE.equals(sessions.hasKey(session))) throw BidAccess.forbidden();
            access.member(project,user,trace,false);
            access.permission(user,"task:query");
        }

        @Override public void run() {
            if (closed.get()) return;
            try {
                check();
                var events = db.queryForList("""
                        SELECT seq_no,event_type,payload FROM bid_task_event
                        WHERE project_id=? AND task_id=? AND seq_no>? ORDER BY seq_no
                        """, project,task,last);
                for (var event : events) {
                    check();
                    last = ((Number)event.get("seq_no")).intValue();
                    String type = event.get("event_type").toString();
                    emitter.send(SseEmitter.event().id(Integer.toString(last)).name(type)
                            .data(map(event.get("payload").toString()), MediaType.APPLICATION_JSON));
                    if ("complete".equals(type)) {
                        close();
                        emitter.complete();
                        return;
                    }
                }
                if (events.isEmpty() && tasks.row(project,task,false).terminal()) {
                    // 若任务恰在查完事件后完成，先等下一轮补发最后一条。
                    int finalId = db.queryForObject("SELECT MAX(seq_no) FROM bid_task_event WHERE project_id=? AND task_id=?",
                            Integer.class,project,task);
                    if (last == finalId) { close(); emitter.complete(); return; }
                }
                if (++idle % 20 == 0) emitter.send(SseEmitter.event().comment("keepalive"));
                if (!closed.get()) scheduler.schedule(this, 750, TimeUnit.MILLISECONDS);
            } catch (IOException | RuntimeException e) {
                close();
                emitter.complete();
            }
        }
    }
}
