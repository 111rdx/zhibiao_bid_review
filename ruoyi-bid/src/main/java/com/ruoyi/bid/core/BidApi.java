package com.ruoyi.bid.core;

import com.ruoyi.common.utils.SecurityUtils;
import com.ruoyi.common.utils.ServletUtils;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;
import java.util.function.Function;

import static com.ruoyi.bid.core.BidSupport.*;

/** 统一入口。项目写入串行化，业务记录、审计和幂等结果共同提交或回滚。 */
@Component
public class BidApi {
    private final JdbcTemplate db;
    private final BidAccess access;
    private final BidAudit audit;
    private final TransactionTemplate tx;

    public BidApi(JdbcTemplate db, BidAccess access, BidAudit audit, PlatformTransactionManager manager) {
        this.db = db;
        this.access = access;
        this.audit = audit;
        this.tx = new TransactionTemplate(manager);
    }

    public ResponseEntity<?> read(long projectId, String permission, Function<BidContext, Object> fn) {
        return execute(projectId, permission, false, c -> ok(200, fn.apply(c)));
    }

    public ResponseEntity<?> write(long projectId, String permission, Object request, int status,
                                   Function<BidContext, Object> fn) {
        return execute(projectId, permission, true, c -> accept(c, permission, request, status, fn));
    }

    public ResponseEntity<?> download(long projectId, Function<BidContext, ResponseEntity<?>> fn) {
        return execute(projectId, "export:download", true, c -> {
            access.active(projectId);
            var result = fn.apply(c);
            audit.request(projectId, c.userId(), "export:download", "SUCCESS", Map.of());
            return result;
        });
    }

    /** 仅返回已授权的检索输入。事务外的计算结束后，经 read 再次核验结果范围。 */
    public <T> T prepareRead(long projectId, String permission, Function<BidContext, T> fn) {
        return execute(projectId, permission, false, fn);
    }

    private <T> T execute(long projectId, String permission, boolean write, Function<BidContext, T> action) {
        long user = SecurityUtils.getUserId();
        String trace = BidAudit.trace();
        boolean global = permission.equals("project:list") || permission.equals("project:add");
        try {
            return tx.execute(status -> {
                // 写事务的第一条读取即锁定项目，避免在等待期间建立过期的一致性视图。
                var context = global ? new BidContext(0, user, "", 0, 0, trace)
                        : access.member(projectId, user, trace, write);
                access.permission(user, permission);
                if (write && !global) access.requireRole(context, permission);
                return action.apply(context);
            });
        } catch (BidException e) {
            audit.request(global ? null : projectId, user, permission, "REJECTED", Map.of("reason", e.code()));
            throw e;
        }
    }

    private ResponseEntity<?> accept(BidContext c, String action, Object body, int httpStatus,
                                     Function<BidContext, Object> work) {
        var request = ServletUtils.getRequest();
        String key = request.getHeader("Idempotency-Key");
        if (key == null || key.isBlank())
            throw new BidException(400, "IDEMPOTENCY_KEY_REQUIRED", "写操作须提供 Idempotency-Key。");
        if (!key.matches("[ -~]{1,128}") || java.util.Collections.list(request.getHeaders("Idempotency-Key")).size() != 1)
            throw invalid("请提供一个 1 至 128 位可打印 ASCII 幂等键。");
        String method = request.getMethod();
        String path = hash(request.getRequestURI());
        String digest = hash(json(body));
        Long project = c.projectId() == 0 ? null : c.projectId();
        long operation;
        try {
            operation = insert(db, """
                INSERT INTO bid_idempotency(project_id,user_id,method,path_hash,key_hash,request_hash,expires_at)
                VALUES(?,?,?,?,?,?,UTC_TIMESTAMP(3)+INTERVAL 24 HOUR)
                """, project, c.userId(), method, path, hash(key), digest);
        } catch (DuplicateKeyException duplicate) {
            return replay(c, method, path, hash(key), digest);
        }
        if (project != null) access.active(project);
        Object result = work.apply(c);
        if (project == null) project = Long.parseLong(((Map<?, ?>) result).get("projectId").toString());
        db.update("UPDATE bid_idempotency SET project_id=?,http_status=?,result_json=? WHERE id=?",
                project, httpStatus, json(result), operation);
        audit.request(project, c.userId(), action, "SUCCESS", Map.of("operationId", String.valueOf(operation)));
        return ok(httpStatus, result);
    }

    private ResponseEntity<?> replay(BidContext c, String method, String path, String keyHash, String digest) {
        var row = db.queryForMap("""
                SELECT project_id,request_hash,http_status,result_json FROM bid_idempotency
                WHERE user_id=? AND method=? AND path_hash=? AND key_hash=? FOR UPDATE
                """, c.userId(), method, path, keyHash);
        if (c.projectId() == 0 && row.get("project_id") instanceof Number id)
            access.member(id.longValue(), c.userId(), c.traceId(), true);
        if (!digest.equals(row.get("request_hash")))
            throw conflict("IDEMPOTENCY_CONFLICT", "同一幂等键不能用于不同的请求内容。");
        if (row.get("result_json") == null)
            throw conflict("IDEMPOTENCY_IN_PROGRESS", "请求仍在处理，请稍后沿用原键重试。");
        return ok(((Number) row.get("http_status")).intValue(), map(row.get("result_json").toString()));
    }

    static ResponseEntity<?> ok(int status, Object data) {
        return ResponseEntity.status(status).header("Cache-Control", "no-store")
                .body(Map.of("code", 200, "msg", status == 202 ? "任务已受理" : "操作成功", "data", data));
    }
}
