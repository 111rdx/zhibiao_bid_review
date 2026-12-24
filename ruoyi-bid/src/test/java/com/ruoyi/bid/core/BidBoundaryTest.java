package com.ruoyi.bid.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BidBoundaryTest {
    @TempDir Path temp;

    @Test
    void privateObjectsCannotOverlapPublicUploadRoot() {
        var uploads = temp.resolve("uploads");
        assertThrows(IllegalStateException.class, () -> new BidFiles(uploads.resolve("docs").toString(), uploads.toString()));
        assertThrows(IllegalStateException.class, () -> new BidFiles(temp.toString(), uploads.toString()));
    }

    @Test
    void rollbackRemovesOnlyCandidateFile() throws Exception {
        var folder = temp.resolve("private");
        var store = new BidFiles(folder.toString(), temp.resolve("uploads").toString());
        String original = store.put(new byte[]{1, 2});
        TransactionSynchronizationManager.initSynchronization();
        try {
            String key = store.put(new byte[]{3});
            assertTrue(Files.exists(folder.resolve(key)));
            TransactionSynchronizationManager.getSynchronizations().forEach(
                    callback -> callback.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
            assertFalse(Files.exists(folder.resolve(key)));
            assertArrayEquals(new byte[]{1, 2}, store.get(original));
            assertThrows(BidException.class, () -> store.get("../" + original));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void ownerIsNotAutomaticallyAReviewerAndReviewersCannotExport() {
        var access = new BidAccess(mock(JdbcTemplate.class));
        for (String role : List.of("OWNER", "EDITOR", "REVIEWER", "VIEWER")) {
            var c = new BidContext(1, 1, role, 3, 0, "test");
            boolean reviewer = "REVIEWER".equals(role);
            boolean editor = "OWNER".equals(role) || "EDITOR".equals(role);
            if (!reviewer) assertThrows(BidException.class, () -> access.requireRole(c, "review:approve"));
            else assertDoesNotThrow(() -> access.requireRole(c, "review:approve"));
            if (editor) assertDoesNotThrow(() -> access.requireRole(c, "export:download"));
            else assertThrows(BidException.class, () -> access.requireRole(c, "export:download"));
            if (!role.equals("OWNER")) assertThrows(BidException.class, () -> access.requireRole(c, "member:edit"));
        }
    }

    @Test
    void failedConditionalCommitDoesNotProduceProgressOrAudit() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        BidAudit audit = mock(BidAudit.class);
        var tasks = new BidTasks(db, audit, mock(BidAccess.class), List.of());
        var row = new BidTasks.Row(1, 2, 3, "REVIEW", "RUNNING", "VERIFY", 10, 4, 1, 2, Map.of(),
                "trace", null, null, "expired");
        // 条件更新影响 0 行，调用事务必须回滚，不能追加任务完成事件。
        var problem = assertThrows(BidException.class, () ->
                tasks.finish(row, "SUCCEEDED", Map.of("reviewId","101"), null, row.actor()));
        assertEquals("INVALID_STATE", problem.code());
        verifyNoInteractions(audit);
        verify(db, only()).update(contains("lease_until>UTC_TIMESTAMP"), any(Object[].class));
    }

    @Test
    void taskViewNeverLeaksInputOrLeases() {
        var task = new BidTasks.Row(1, 2, 3, "INGEST", "RUNNING", "PARSE", 10, 1, 1, null,
                Map.of("private", "原始文件"), "trace", null, null, "private-token");
        var data = BidSupport.json(task.view());
        assertFalse(data.contains("原始文件"));
        assertFalse(data.contains("private-token"));
        assertEquals("2", task.view().get("taskId"));
    }

    @Test
    void rejectsStaleRevisionsAndUnsafePagination() {
        var c = new BidContext(1, 1, "EDITOR", 9, 4, "test");
        assertEquals("KNOWLEDGE_CHANGED", assertThrows(BidException.class, () -> c.checkRevision(8)).code());
        assertEquals("VERSION_CONFLICT", assertThrows(BidException.class, () -> BidSupport.checkLock(4, 3)).code());
        assertThrows(BidException.class, () -> new PageArgs(Integer.MAX_VALUE,100));
        assertThrows(BidException.class, () -> new PageArgs(1,101));
        assertEquals(20, new PageArgs(2,20).offset());
    }
}
