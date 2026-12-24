package com.ruoyi.bid.approval;

import static com.ruoyi.bid.approval.ApprovalGuard.*;
import static com.ruoyi.bid.core.BidSupport.hash;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ruoyi.bid.core.BidException;
import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Map;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

class ApprovalGuardTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void sourceRangeUsesUtf16AndCannotEscapeChunkOrSplitSurrogate() {
        String text = "甲🔎响应时间820ms";
        String quote = "响应时间820ms";
        assertTrue(matches(text, 3, text.length(), 3, text.length(), hash(quote)));
        assertFalse(matches(text, 4, text.length(), 3, text.length(), hash(quote)));
        assertFalse(matches(text, 0, text.length(), 1, 2, hash(text.substring(1,2))));
        assertFalse(matches(text, 0, text.length(), 2, 3, hash(text.substring(2,3))));
        assertFalse(matches(text, 0, text.length(), 3, text.length(), hash("响应时间800ms")));
    }

    @Test
    void historicalAuthorsAndSubmitterCannotApproveAfterRoleChange() {
        Snapshot snapshot = new Snapshot(12, 1, 101, Map.of("authorIds", List.of("3","24","77")), "ignored");
        for (long user : new long[]{3,24,77,101}) {
            var rejected = assertThrows(BidException.class, () -> snapshot.independent(user));
            assertEquals("SELF_APPROVAL", rejected.code());
        }
        assertDoesNotThrow(() -> snapshot.independent(88));
    }

    @Test
    void snapshotHashSurvivesMysqlKeyReorderingButNotTextChanges() {
        var before = Map.<String,Object>of("clauses",List.of(Map.of("verdict","MET","id","12")), "projectId","1");
        var reordered = com.ruoyi.bid.core.BidSupport.map("""
                {"projectId":"1", "clauses":[{"id":"12","verdict":"MET"}]}
                """);
        assertEquals(hash(canonical(before)), hash(canonical(reordered)));
        reordered.put("clauses", List.of(Map.of("verdict","NOT_MET","id","12")));
        assertNotEquals(hash(canonical(before)), hash(canonical(reordered)));
    }

    @Test
    void staleOrReturnedReviewCannotProduceExportAndMustMatchCurrentSnapshot() {
        for (String status : List.of("STALE", "RETURNED", "IN_REVIEW", "APPROVED")) {
            var r = new Review(1,2,3,4,"X1","3.2","3",status, 55L,1);
            assertThrows(BidException.class, () -> r.match("APPROVED",54));
            if (status.equals("APPROVED")) assertDoesNotThrow(() -> r.match("APPROVED",55));
            else assertThrows(BidException.class, () -> r.match("APPROVED",55));
        }
    }

    @Test
    void cannotWriteVerdictThroughEditEvenIfUnknownFieldsAreIgnored() {
        json.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        assertThrows(Exception.class, () -> json.readValue("""
                {"responseText":"答复","lockVersion":2,"citationIds":[],"verdict":"MET"}
                """, ApprovalController.EditClause.class));
        assertDoesNotThrow(() -> json.readValue("""
                {"responseText":"答复","lockVersion":2,"citationIds":["9"]}
                """, ApprovalController.EditClause.class));
    }

    @Test
    void exportedWorkbookContainsDeviationUnmodifiedAndNoExecutableFormula() throws Exception {
        var snapshot = json.readTree("""
                {"projectId":"8","clauses":[{"clauseNo":"T-3.2","verdict":"NOT_MET","mandatory":false,
                  "sourceText":"响应时间 < 1s","responseText":"=1+1","deviationNote":"上界相等，存在偏差",
                  "citations":[{"page":4,"citationId":"10","quote":"响应时间1000ms","selected":true}]}]}
                """);
        byte[] bytes = ResponseWorkbook.generate(snapshot, "1002","14","time","9","now");
        try (var book = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            var response = book.getSheet("技术响应表").getRow(1);
            assertEquals(CellType.STRING, response.getCell(4).getCellType());
            assertEquals("=1+1", response.getCell(4).getStringCellValue());
            assertEquals("上界相等，存在偏差", book.getSheet("偏差明细").getRow(1).getCell(2).getStringCellValue());
            assertEquals("4", book.getSheet("引用依据").getRow(1).getCell(4).getStringCellValue());
        }
    }
}
