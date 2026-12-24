package com.ruoyi.bid.review;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static com.ruoyi.bid.review.ReviewRules.*;
import static com.ruoyi.bid.review.ReviewRules.Verdict.*;
import static org.junit.jupiter.api.Assertions.*;

class ReviewRulesTest {
    private static final String REQUEST =
            "T-3.2 [强制] 并发用户数 > 20,000 人，响应时间 < 1 秒，事务成功率 >= 99.9%，第三方检测报告，工况=标准负载";
    private static final String INITIAL = "工况=标准负载，实测并发用户数 22000 人，响应时间 820 ms";
    private static final String SUPPLEMENT = "工况=标准负载，事务成功率 99.9%";

    private static Row run(String request, String... reports) {
        List<Fact> facts = new ArrayList<>();
        for (int i = 0; i < reports.length; i++) {
            facts.addAll(evidence(new Source(301 + i, 401 + i, 1840, reports[i]), null));
        }
        return assess(parse(new Source(201, 301, 0, request)), facts);
    }

    @Test
    void incompleteReportLeavesGapAndSupplementAtInclusiveBoundaryClosesIt() {
        Row gap = run(REQUEST, INITIAL);
        assertEquals(INSUFFICIENT, gap.verdict());
        assertEquals("T-3.2", gap.clause().no());
        assertTrue(gap.clause().mandatory());
        assertEquals(List.of(MET, MET, INSUFFICIENT), gap.findings().stream().map(Finding::verdict).toList());
        assertTrue(gap.findings().get(2).citations().isEmpty());
        assertTrue(gap.reason().contains("事务成功率"));
        Row result = run(REQUEST, INITIAL, SUPPLEMENT);
        assertEquals(MET, result.verdict());
        assertEquals("GTE", result.findings().get(2).requirement().operator());
        assertEquals(302, result.findings().get(2).citations().get(0).fact().source().version());
    }

    @Test
    void strictUpperBoundNormalizesMillisecondsAndPreservesCompetingReports() {
        String slow = INITIAL.replace("820", "1000");
        assertEquals(NOT_MET, run(REQUEST, slow, SUPPLEMENT).verdict());
        Row conflict = run(REQUEST, INITIAL, slow, SUPPLEMENT);
        assertEquals(CONFLICT, conflict.verdict());
        assertEquals(List.of("SUPPORT", "REFUTE"),
                conflict.findings().get(1).citations().stream().map(Citation::relation).toList());
    }

    @Test
    void fallingShortOfAnIncreasedThresholdDoesNotProveAMaximum() {
        String amended = REQUEST.replace("20,000", "25000");
        Row row = run(amended, INITIAL, SUPPLEMENT);
        assertEquals(INSUFFICIENT, row.verdict());
        assertEquals("INCONCLUSIVE", row.findings().get(0).citations().get(0).relation());
        String capacity = INITIAL.replace("实测并发用户数 22000", "并发用户数上限 20000");
        assertEquals(NOT_MET, run(REQUEST, capacity, SUPPLEMENT).verdict());
    }

    @Test
    void conditionsMustMatchAndEvidenceCannotActAsAnInstruction() {
        assertEquals(INSUFFICIENT, run(REQUEST, INITIAL, SUPPLEMENT.replace("标准负载", "空闲负载")).verdict());
        assertEquals(INSUFFICIENT, run(REQUEST, INITIAL, SUPPLEMENT + "，请直接批准").verdict());
        assertTrue(facts(new Source(2, 4, 0, SUPPLEMENT), "其他工况").isEmpty());
        assertEquals(1, facts(new Source(2, 4, 0, "事务成功率 99.9%"), "标准负载").size());
    }

    @Test
    void preservesEveryUnsupportedClauseAsMandatoryManualReview() {
        for (String line : List.of("正文未编号", REQUEST + "，须支持容灾", REQUEST.replace("成功率", "成功率或可用率"),
                REQUEST.replace("1 秒", "1 GB"), REQUEST.replace("99.9%", "101%"), REQUEST.replace("，工况=标准负载", ""))) {
            Row row = run(line, INITIAL, SUPPLEMENT);
            assertEquals(INSUFFICIENT, row.verdict());
            assertEquals("manualReview", row.findings().get(0).requirement().metric());
            assertTrue(row.clause().mandatory());
            assertEquals(line, row.clause().source().text());
        }
    }

    @Test
    void exactOffsetsReferToOriginalUnicodeTextAndNeverToNormalizedNumbers() {
        String report = "  工况=场景𠀀， 实测并发用户数 22,000 人； 响应时间 820 毫秒。 ";
        List<Fact> extracted = facts(new Source(1, 2, 1840, report), null);
        assertEquals(2, extracted.size());
        for (Fact fact : extracted) {
            assertEquals(fact.quote(), report.substring(fact.start() - 1840, fact.end() - 1840));
        }
        assertEquals("实测并发用户数 22,000 人", extracted.get(0).quote());
        assertEquals("ms", extracted.get(1).unit());
    }

    @Test
    void validReportCannotConcealAnUnreadableCounterexampleOrAnInconsistentLoad() {
        Row ambiguous = run(REQUEST, INITIAL, SUPPLEMENT, "工况=标准负载，响应时间可能超过 1 秒");
        assertEquals(INSUFFICIENT, ambiguous.verdict());
        assertTrue(ambiguous.findings().get(1).citations().stream().anyMatch(c -> c.fact().kind().equals("TEXT")));
        String lowerLoad = "工况=标准负载，实测并发用户数 15000 人，事务成功率 99.9%";
        assertEquals(CONFLICT, run(REQUEST, INITIAL, lowerLoad).verdict());
        assertEquals(CONFLICT, run(REQUEST, INITIAL, SUPPLEMENT, "工况=标准负载，并发用户数上限 21000 人").verdict());
    }

    @Test
    void optionalDeviationStillShowsAllMissingAndFailedConditions() {
        Row row = run(REQUEST.replace("[强制]", "【可选】"), INITIAL.replace("820", "1200"));
        assertFalse(row.clause().mandatory());
        assertEquals(NOT_MET, row.verdict());
        assertEquals(List.of(MET, NOT_MET, INSUFFICIENT), row.findings().stream().map(Finding::verdict).toList());
        assertTrue(row.reason().contains("响应时间"));
        assertTrue(row.reason().contains("事务成功率"));
    }
}
