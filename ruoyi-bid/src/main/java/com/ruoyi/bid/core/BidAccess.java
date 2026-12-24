package com.ruoyi.bid.core;

import com.ruoyi.common.utils.SecurityUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import static com.ruoyi.bid.core.BidSupport.*;

@Component
public class BidAccess {
    private final JdbcTemplate db;

    public BidAccess(JdbcTemplate db) { this.db = db; }

    /** HTTP、长连接与后台任务均检查若依当前的账号、角色及菜单授权。 */
    public void permission(long userId, String permission) {
        Boolean allowed = db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM sys_user u WHERE user_id=? AND status='0' AND del_flag='0'
                   AND (? OR EXISTS(SELECT 1 FROM sys_user_role ur
                     JOIN sys_role r ON r.role_id=ur.role_id AND r.status='0' AND r.del_flag='0' AND r.role_id<>1
                     JOIN sys_role_menu rm ON rm.role_id=r.role_id
                     JOIN sys_menu m ON m.menu_id=rm.menu_id AND m.status='0'
                     WHERE ur.user_id=u.user_id AND FIND_IN_SET(?,m.perms)>0)))
                """, Boolean.class, userId, SecurityUtils.isAdmin(userId), "bid:" + permission);
        if (!Boolean.TRUE.equals(allowed)) throw forbidden();
    }

    public BidContext member(long projectId, long userId, String trace, boolean lock) {
        if (projectId <= 0) throw missing();
        if (lock) {
            // 与后台任务统一锁序，避免不同负责人互相调整成员时先锁各自的成员行。
            var existing = db.queryForList("SELECT id FROM bid_project WHERE id=? FOR UPDATE", Long.class, projectId);
            if (existing.isEmpty()) throw missing();
        }
        var rows = db.query("""
                SELECT p.knowledge_revision,p.lock_version,m.role_code
                FROM bid_project p JOIN bid_member m ON p.id=m.project_id
                WHERE p.id=? AND m.user_id=? AND m.active=1
                """, (rs, n) -> new BidContext(projectId, userId,
                rs.getString(3), rs.getInt(1), rs.getInt(2), trace), projectId, userId);
        if (rows.isEmpty()) throw missing();
        return rows.get(0);
    }

    public void requireRole(BidContext ctx, String action) {
        boolean allowed = switch (action) {
            case "member:edit", "project:archive" -> ctx.role().equals("OWNER");
            case "review:approve" -> ctx.role().equals("REVIEWER");
            default -> ctx.role().equals("OWNER") || ctx.role().equals("EDITOR");
        };
        if (!allowed) throw forbidden();
    }

    public void active(long projectId) {
        if (!"ACTIVE".equals(db.queryForObject("SELECT status FROM bid_project WHERE id=?", String.class, projectId)))
            throw conflict("INVALID_STATE", "项目已归档，仅允许查看历史记录。");
    }

    static BidException forbidden() { return new BidException(403, "FORBIDDEN", "当前账号没有执行此操作的权限。"); }
}
