package com.ruoyi.bid.project;

import com.ruoyi.bid.core.BidApi;
import com.ruoyi.bid.core.BidContext;
import com.ruoyi.bid.core.BidException;
import com.ruoyi.bid.core.PageArgs;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

import static com.ruoyi.bid.core.BidSupport.*;

@RestController
@RequestMapping("/bid/v1/projects")
public class ProjectController {
    private final BidApi api;
    private final JdbcTemplate db;

    public ProjectController(BidApi api, JdbcTemplate db) {
        this.api = api;
        this.db = db;
    }

    record Create(@NotBlank @Size(max=160) String name, @NotBlank @Size(max=64) String projectCode) {}
    record Role(@NotNull @Pattern(regexp="OWNER|EDITOR|REVIEWER|VIEWER") String role, @NotNull Integer lockVersion) {}
    record Remove(@NotNull Integer lockVersion) {}
    record Archive(@NotNull Integer lockVersion, @NotBlank @Size(max=500) String reason) {}

    @PostMapping
    public ResponseEntity<?> create(@Valid @RequestBody Create body) {
        return api.write(0, "project:add", body, 200, c -> {
            long id;
            try {
                id = insert(db, "INSERT INTO bid_project(project_code,name,created_by,updated_by) VALUES(?,?,?,?)",
                        body.projectCode().strip(), body.name().strip(), c.userId(), c.userId());
            } catch (DuplicateKeyException e) {
                throw conflict("PROJECT_CODE_EXISTS", "项目编号已使用。");
            }
            db.update("INSERT INTO bid_member(project_id,user_id,role_code,updated_by) VALUES(?,?,'OWNER',?)",
                    id, c.userId(), c.userId());
            return Map.of("projectId", String.valueOf(id), "knowledgeRevision", 0, "lockVersion", 0, "status", "ACTIVE");
        });
    }

    private static final String PROJECT = """
            SELECT CAST(p.id AS CHAR) AS projectId,p.project_code AS projectCode,p.name,p.status,
                   p.knowledge_revision AS knowledgeRevision,p.lock_version AS lockVersion,m.role_code AS myRole,
                   p.archive_reason AS archiveReason,DATE_FORMAT(p.archived_at,'%Y-%m-%dT%H:%i:%s.%fZ') AS archivedAt
            """;
    private static final String MEMBER = """
            FROM bid_project p JOIN bid_member m ON p.id=m.project_id WHERE m.user_id=? AND m.active=1
            """;

    @GetMapping
    public ResponseEntity<?> projects(@RequestParam(required=false) String status,
                                      @RequestParam(defaultValue="") String keyword) {
        return api.read(0, "project:list", c -> {
            if (status != null && !status.matches("ACTIVE|ARCHIVED")) throw invalid("项目状态无效。");
            if (keyword.length() > 160) throw invalid("检索词过长。");
            var page = PageArgs.current();
            String where = MEMBER + " AND (? IS NULL OR p.status=?) AND (LOCATE(?,p.name)>0 OR LOCATE(?,p.project_code)>0)";
            Long count = db.queryForObject("SELECT COUNT(*) " + where, Long.class, c.userId(), status, status, keyword, keyword);
            var rows = db.queryForList(PROJECT + where + " ORDER BY p.updated_at DESC,p.id DESC LIMIT ? OFFSET ?",
                    c.userId(), status, status, keyword, keyword, page.pageSize(), page.offset());
            return page.result(rows, count);
        });
    }

    @GetMapping("/{projectId}")
    public ResponseEntity<?> project(@PathVariable long projectId) {
        return api.read(projectId, "project:query", c ->
                db.queryForMap(PROJECT + MEMBER + " AND p.id=?", c.userId(), projectId));
    }

    @GetMapping("/{projectId}/members")
    public ResponseEntity<?> members(@PathVariable long projectId) {
        return api.read(projectId, "member:list", c -> {
            var page = PageArgs.current();
            var rows = db.queryForList("""
                SELECT CAST(m.user_id AS CHAR) AS userId,u.nick_name AS displayName,m.role_code AS `role`
                FROM bid_member m JOIN sys_user u ON u.user_id=m.user_id
                WHERE m.project_id=? AND m.active=1 ORDER BY m.id LIMIT ? OFFSET ?
                """, projectId, page.pageSize(), page.offset());
            return page.result(rows, db.queryForObject("SELECT COUNT(*) FROM bid_member WHERE project_id=? AND active=1",
                    Long.class, projectId));
        });
    }

    @PutMapping("/{projectId}/members/{userId}")
    public ResponseEntity<?> assign(@PathVariable long projectId, @PathVariable long userId, @Valid @RequestBody Role body) {
        return api.write(projectId, "member:edit", body, 200, c -> change(c, userId, body.role(), body.lockVersion()));
    }

    @PostMapping("/{projectId}/members/{userId}/remove")
    public ResponseEntity<?> remove(@PathVariable long projectId, @PathVariable long userId, @Valid @RequestBody Remove body) {
        return api.write(projectId, "member:edit", body, 200, c -> change(c, userId, null, body.lockVersion()));
    }

    private Object change(BidContext c, long user, String role, int version) {
        checkLock(c.lockVersion(), version);
        long project = c.projectId();
        if (role == null) {
            if (db.update("""
                UPDATE bid_member SET active=0,lock_version=lock_version+1,updated_by=?,updated_at=UTC_TIMESTAMP(3)
                WHERE project_id=? AND user_id=? AND active=1
                """, c.userId(), project, user) != 1) throw missing();
        } else {
            if (db.queryForObject("SELECT COUNT(*) FROM sys_user WHERE user_id=? AND status='0' AND del_flag='0'",
                    Integer.class, user) == 0) throw missing();
            db.update("""
                INSERT INTO bid_member(project_id,user_id,role_code,updated_by) VALUES(?,?,?,?)
                ON DUPLICATE KEY UPDATE active=1,role_code=?,updated_by=?,updated_at=UTC_TIMESTAMP(3),lock_version=lock_version+1
                """, project, user, role, c.userId(), role, c.userId());
        }
        if (db.queryForObject("""
                SELECT COUNT(*) FROM bid_member m JOIN sys_user u ON u.user_id=m.user_id
                WHERE m.project_id=? AND m.active=1 AND m.role_code='OWNER' AND u.status='0' AND u.del_flag='0'
                """, Integer.class, project) == 0) throw conflict("INVALID_STATE", "项目须保留至少一名有效负责人。");
        db.update("UPDATE bid_project SET lock_version=lock_version+1,updated_at=UTC_TIMESTAMP(3),updated_by=? WHERE id=?",
                c.userId(), project);
        return Map.of("userId", String.valueOf(user), "active", role != null, "lockVersion", version + 1);
    }

    @PostMapping("/{projectId}/archive")
    public ResponseEntity<?> archive(@PathVariable long projectId, @Valid @RequestBody Archive body) {
        return api.write(projectId, "project:archive", body, 200, c -> {
            checkLock(c.lockVersion(), body.lockVersion());
            var blockers = db.queryForMap("""
                SELECT (SELECT COUNT(*) FROM bid_task WHERE project_id=? AND status IN ('QUEUED','RUNNING')) AS tasks,
                       (SELECT COUNT(*) FROM bid_gap WHERE project_id=? AND status IN ('OPEN','SUBMITTED')) AS gaps,
                       (SELECT COUNT(*) FROM bid_review WHERE project_id=? AND status='IN_REVIEW') AS reviews
                """, projectId, projectId, projectId);
            if (blockers.values().stream().anyMatch(value -> ((Number) value).longValue() > 0))
                throw new BidException(409, "PROJECT_BUSY", "仍有任务、补证或审查待处理。", Map.of("blockers", blockers));
            db.update("""
                UPDATE bid_project SET status='ARCHIVED',archived_at=UTC_TIMESTAMP(3),archive_reason=?,
                    lock_version=lock_version+1,updated_by=?,updated_at=UTC_TIMESTAMP(3) WHERE id=?
                """, body.reason(), c.userId(), projectId);
            return Map.of("projectId", String.valueOf(projectId), "status", "ARCHIVED", "lockVersion", c.lockVersion() + 1);
        });
    }
}
