package com.ruoyi.bid.approval;

import static com.ruoyi.bid.approval.ApprovalGuard.state;
import static com.ruoyi.bid.core.BidSupport.*;

import com.ruoyi.bid.core.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/bid/v1/projects/{projectId}")
public class ExportController {
    private static final MediaType XLSX = MediaType.parseMediaType(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
    private final BidApi api;
    private final BidAccess access;
    private final JdbcTemplate db;
    private final BidTasks tasks;
    private final ExportJob job;
    private final BidFiles files;

    public ExportController(BidApi api, BidAccess access, JdbcTemplate db, BidTasks tasks, ExportJob job, BidFiles files) {
        this.api = api;
        this.access = access;
        this.db = db;
        this.tasks = tasks;
        this.job = job;
        this.files = files;
    }

    record ExportRequest(@NotNull @Positive Long snapshotId, @NotNull @PositiveOrZero Integer knowledgeRevision,
                   @NotNull @PositiveOrZero Integer lockVersion, @NotNull @Pattern(regexp="XLSX") String format)
            implements ApprovalController.StrictInput {}

    @PostMapping("/reviews/{reviewId}/exports")
    public ResponseEntity<?> create(@PathVariable long projectId, @PathVariable long reviewId,
                                    @Valid @RequestBody ExportRequest body) {
        return api.write(projectId, "export:add", body, 202, ctx -> {
            ctx.checkRevision(body.knowledgeRevision());
            job.verify(ctx, reviewId, body.snapshotId(), body.lockVersion());
            long taskId = tasks.enqueue(ctx, job.kind(), Map.of("reviewId", Long.toString(reviewId),
                    "snapshotId", body.snapshotId().toString(), "lockVersion", body.lockVersion(),
                    "knowledgeRevision", body.knowledgeRevision(), "format", body.format()));
            long id = insert(db, """
                    INSERT INTO bid_export(project_id,snapshot_id,task_id,requested_by,format) VALUES(?,?,?,?,?)
                    """, projectId, body.snapshotId(), taskId, ctx.userId(), body.format());
            return Map.of("exportId", Long.toString(id), "taskId", Long.toString(taskId), "status", "QUEUED");
        });
    }

    record Export(long reviewId, long snapshotId, String taskId, String status, String key, String digest) {}

    private Export find(long projectId, long exportId) {
        var rows = db.query("""
                SELECT s.review_id,s.id,t.id,t.status,e.object_key,e.file_hash
                  FROM bid_export e JOIN bid_task t ON t.project_id=e.project_id AND t.id=e.task_id
                  JOIN bid_snapshot s ON s.project_id=e.project_id AND s.id=e.snapshot_id
                 WHERE e.project_id=? AND e.id=?
                """, (rs,i) -> new Export(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getString(6)), projectId, exportId);
        if (rows.isEmpty()) throw missing();
        return rows.get(0);
    }

    private void ready(BidContext ctx, Export export) {
        if (!"SUCCEEDED".equals(export.status()) || export.key() == null) throw state("导出文件尚未就绪");
        job.verify(ctx, export.reviewId(), export.snapshotId(), null);
    }

    @GetMapping("/exports/{exportId}")
    public ResponseEntity<?> status(@PathVariable long projectId, @PathVariable long exportId) {
        return api.read(projectId, "export:query", ctx -> {
            Export export = find(projectId, exportId);
            var data = new LinkedHashMap<String,Object>();
            data.put("exportId", Long.toString(exportId));
            data.put("reviewId", Long.toString(export.reviewId()));
            data.put("snapshotId", Long.toString(export.snapshotId()));
            data.put("taskId", export.taskId());
            data.put("status", export.status());
            try {
                access.active(projectId);
                access.permission(ctx.userId(), "export:download");
                access.requireRole(ctx, "export:download");
                ready(ctx, export);
                data.put("downloadable", true);
            } catch (BidException e) {
                data.put("downloadable", false);
                data.put("blocker", e.code());
                data.put("reason", e.getMessage());
            }
            return data;
        });
    }

    @GetMapping("/exports/{exportId}/file")
    public ResponseEntity<?> download(@PathVariable long projectId, @PathVariable long exportId) {
        return api.download(projectId, ctx -> {
            Export export = find(projectId, exportId);
            ready(ctx, export);
            byte[] content = files.get(export.key());
            if (!hash(content).equals(export.digest())) throw state("导出件完整性校验未通过");
            return ResponseEntity.ok().contentType(XLSX).cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=bid-response-" + exportId + ".xlsx")
                    .body(content);
        });
    }
}
