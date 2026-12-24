package com.ruoyi.bid.document;

import com.ruoyi.bid.core.BidException;
import com.ruoyi.bid.core.BidSupport;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.multipart.MultipartFile;

import static org.junit.jupiter.api.Assertions.*;

class DocumentParserTest {
    @Test
    void docxSeparatesRowsAndParagraphsWithoutSplittingSurrogatePairs() throws IOException {
        var bytes = new ByteArrayOutputStream();
        String longText = "测".repeat(1599) + "📕完成";
        try (var doc = new XWPFDocument()) {
            var heading = doc.createParagraph();
            heading.setStyle("Heading1");
            heading.createRun().setText("第一章");
            doc.createParagraph().createRun().setText(longText);
            var row = doc.createTable(1, 2).getRow(0);
            row.getCell(0).setText("响应时间");
            row.getCell(1).setText("820 ms");
            doc.write(bytes);
        }
        var result = DocumentParser.parse("DOCX", bytes.toByteArray());
        assertEquals("第一章\n" + longText + "\n响应时间\t820 ms", result.text());
        var chunks = result.chunks();
        assertEquals(4, chunks.size());
        assertEquals("📕完成", chunks.get(2).body());
        assertEquals("第一章", chunks.get(3).section());
        assertEquals(Map.of("table", 1, "row", 1, "columns", 2), chunks.get(3).locator());
        for (var c : chunks) {
            assertNull(c.page());
            assertEquals(c.body(), result.text().substring(c.start(), c.end()));
            assertEquals(c.digest(), BidSupport.hash(c.body()));
        }
    }

    @Test
    void pdfKeepsPhysicalPagesEvenWhenFirstPageIsEmpty() throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var doc = new PDDocument()) {
            doc.addPage(new PDPage());
            for (String line : List.of("T-3.2", "820 ms")) {
                var page = new PDPage();
                doc.addPage(page);
                try (var content = new PDPageContentStream(doc, page)) {
                    content.beginText();
                    content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    content.newLineAtOffset(70, 650);
                    content.showText(line);
                    content.endText();
                }
            }
            doc.save(bytes);
        }
        var parsed = DocumentParser.parse("PDF", bytes.toByteArray());
        assertEquals("T-3.2\n820 ms", parsed.text());
        assertEquals(2, parsed.chunks().get(0).page());
        assertEquals(3, parsed.chunks().get(1).page());
        assertEquals(6, parsed.chunks().get(1).start());
    }

    @Test
    void rejectsBlankPdfAndDisguisedZip() throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var doc = new PDDocument()) {
            doc.addPage(new PDPage());
            doc.save(bytes);
        }
        assertEquals("NO_EXTRACTABLE_TEXT",
                assertThrows(BidException.class, () -> DocumentParser.parse("PDF", bytes.toByteArray())).code());
        bytes.reset();
        try (var zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("unrelated"));
            zip.write(1);
        }
        assertEquals("UNREADABLE_DOCUMENT",
                assertThrows(BidException.class, () -> DocumentParser.parse("DOCX", bytes.toByteArray())).code());
    }

    @Test
    void rejectsExtraFilesAndMismatchedExtension() {
        var files = new LinkedMultiValueMap<String, MultipartFile>();
        files.add("file", new MockMultipartFile("file", "file.pdf", "application/pdf", new byte[]{80, 75, 3, 4}));
        assertEquals(415, assertThrows(BidException.class,
                () -> MaterialUpload.read(new LinkedMultiValueMap<>(), files)).status());
        files.add("other", new MockMultipartFile("other", new byte[]{1}));
        assertEquals(400, assertThrows(BidException.class,
                () -> MaterialUpload.read(new LinkedMultiValueMap<>(), files)).status());
    }

    @Test
    void normalizesDatesAndChecksVersionAndExpiryBeforeScoring() {
        var meta = new MaterialUpload(Map.of("productCode", "X1", "productVersion", "3.2",
                "evidenceType", "THIRD_PARTY_REPORT", "validUntil", "2026-03-21"),
                "DOCX", new byte[0], "").metadata("EVIDENCE");
        Instant cutoff = Instant.parse("2026-03-22T00:00:00Z");
        assertTrue(EvidenceSearch.applicable(meta, "X1", "3.2", cutoff.minusMillis(1)));
        assertFalse(EvidenceSearch.applicable(meta, "X1", "3.2", cutoff));
        assertFalse(EvidenceSearch.applicable(meta, "X1", "3.1", cutoff.minusMillis(1)));
        assertFalse(EvidenceSearch.applicable(meta, "x1", "3.2", cutoff.minusMillis(1)));
    }

    @Test
    void ranksContiguousPhraseAbovePartialMatchAndUsesStableTieBreaker() {
        var candidates = List.of(candidate("4", "并发用户数 22000 人"), candidate("3", "事务成功率 99.9%"),
                candidate("2", "事务成功率 99.9%"), candidate("1", "事务耗时及成功比率"));
        var result = EvidenceSearch.rank(candidates, "事务成功率", 2);
        assertEquals(List.of("2", "3"), result.stream().map(hit -> hit.candidate().chunkId()).toList());
        assertEquals(List.of(), EvidenceSearch.rank(candidates, "磁盘容量", 10));
    }

    private EvidenceSearch.Candidate candidate(String id, String body) {
        return new EvidenceSearch.Candidate(id, "2", "1", "第三方报告", body, 1, "", 0, body.length(), null);
    }

    @Test
    void rejectsDuplicateAmendmentNumbers() {
        var input = new MaterialUpload(Map.of("targetVersionId", "10", "effectiveAt", "2026-03-21",
                "affectedClauseNos", "[\"T-3.2\", \"T-3.2\"]"), "DOCX", new byte[0], "");
        assertThrows(BidException.class, () -> input.metadata("AMENDMENT"));
    }
}
