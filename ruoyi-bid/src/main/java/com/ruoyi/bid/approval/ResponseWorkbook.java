package com.ruoyi.bid.approval;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

/** 只接受已批准的冻结内容，单元格一律按字符串写入，保留原始精度及偏差。 */
final class ResponseWorkbook {
    private ResponseWorkbook() {}

    static byte[] generate(JsonNode snapshot, String snapshotId, String reviewer, String approvedAt,
                           String requester, String generatedAt) throws IOException {
        try (Workbook book = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            CellStyle title = book.createCellStyle();
            title.setFillForegroundColor(IndexedColors.DARK_TEAL.getIndex());
            title.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            Font bold = book.createFont();
            bold.setBold(true);
            bold.setColor(IndexedColors.WHITE.getIndex());
            title.setFont(bold);
            CellStyle body = book.createCellStyle();
            body.setWrapText(true);
            body.setVerticalAlignment(VerticalAlignment.CENTER);

            Sheet responses = sheet(book, "技术响应表", title, "条款编号", "原始要求", "强制", "结论", "技术应答", "偏差说明");
            Sheet deviations = sheet(book, "偏差明细", title, "条款编号", "判定", "偏差说明", "技术应答");
            Sheet refs = sheet(book, "引用依据", title, "条款编号", "引用 ID", "版本 ID", "片段 ID", "页码",
                    "起始偏移", "终止偏移", "关系", "实测值", "单位", "选用", "原文摘录");
            Sheet log = sheet(book, "审批信息", title, "字段", "值");
            row(log, body, "项目 ID", value(snapshot, "projectId"));
            row(log, body, "知识版本", value(snapshot, "knowledgeRevision"));
            row(log, body, "产品编号", value(snapshot, "productCode"));
            row(log, body, "产品版本", value(snapshot, "productVersion"));
            row(log, body, "审查单 ID", value(snapshot, "reviewId"));
            row(log, body, "批准快照 ID", snapshotId);
            row(log, body, "提交人 ID", value(snapshot, "submittedBy"));
            row(log, body, "复核人 ID", reviewer);
            row(log, body, "批准时间（UTC）", approvedAt);
            row(log, body, "申请人 ID", requester);
            row(log, body, "生成时间（UTC）", generatedAt);
            for (JsonNode clause : snapshot.path("clauses")) {
                String no = value(clause, "clauseNo");
                String response = value(clause, "responseText");
                String note = value(clause, "deviationNote");
                String verdict = switch (value(clause, "verdict")) {
                    case "MET" -> "满足";
                    case "NOT_MET" -> "不满足";
                    default -> throw new IllegalStateException("审查单含未解决条款");
                };
                row(responses, body, no, value(clause, "sourceText"), clause.path("mandatory").asBoolean() ? "是" : "否",
                        verdict, response, note);
                if (!note.isBlank() || "不满足".equals(verdict)) row(deviations, body, no, verdict, note, response);
                for (JsonNode ref : clause.path("citations")) {
                    row(refs, body, no, value(ref, "citationId"), value(ref, "versionId"), value(ref, "chunkId"),
                            value(ref, "page"), value(ref, "charStart"), value(ref, "charEnd"), value(ref, "relation"),
                            value(ref, "observedValue"), value(ref, "observedUnit"), ref.path("selected").asBoolean() ? "是" : "否",
                            value(ref, "quote"));
                }
            }
            book.write(out);
            return out.toByteArray();
        }
    }

    private static String value(JsonNode node, String field) {
        return node.path(field).asText("");
    }

    private static Sheet sheet(Workbook book, String name, CellStyle header, String... columns) {
        Sheet sheet = book.createSheet(name);
        sheet.createFreezePane(1, 1);
        for (int i = 0; i < columns.length; i++) {
            int width = switch (columns[i]) {
                case "原始要求", "偏差说明", "技术应答", "原文摘录", "值" -> 52;
                default -> 22;
            };
            sheet.setColumnWidth(i, width * 256);
        }
        row(sheet, header, columns);
        return sheet;
    }

    private static void row(Sheet sheet, CellStyle style, String... values) {
        Row row = sheet.createRow(sheet.getPhysicalNumberOfRows());
        for (int i = 0; i < values.length; i++) {
            Cell cell = row.createCell(i, CellType.STRING);
            cell.setCellStyle(style);
            cell.setCellValue(values[i]);
        }
    }
}
