package com.ruoyi.bid.document;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ruoyi.bid.core.BidException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.util.MultiValueMap;
import org.springframework.web.multipart.MultipartFile;

import static com.ruoyi.bid.core.BidSupport.*;

/** 表单白名单和文件签名在受理前检查，文档内容由异步任务解析。 */
record MaterialUpload(Map<String, String> fields, String format, byte[] bytes, String digest) {
    private static final Set<String> ALLOWED = Set.of("kind", "title", "lockVersion", "productCode",
            "productVersion", "evidenceType", "validUntil", "testContext", "effectiveAt",
            "targetVersionId", "affectedClauseNos");

    static MaterialUpload read(MultiValueMap<String, String> form, MultiValueMap<String, MultipartFile> files) {
        if (files.size() != 1 || !files.containsKey("file") || files.get("file").size() != 1) {
            throw invalid("每次仅允许上传一份 file。");
        }
        var fields = new LinkedHashMap<String, String>();
        form.forEach((name, values) -> {
            if (!ALLOWED.contains(name) || values.size() != 1) throw invalid("表单包含未知或重复字段。");
            fields.put(name, values.get(0).strip());
        });
        MultipartFile file = files.getFirst("file");
        if (file == null || file.isEmpty()) throw invalid("材料不能为空。");
        if (file.getSize() > 10 * 1024 * 1024) throw new BidException(413, "FILE_TOO_LARGE", "文件不能超过 10 MB。");
        String name = String.valueOf(file.getOriginalFilename()).toLowerCase(Locale.ROOT);
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new BidException(503, "SERVICE_UNAVAILABLE", "暂时无法读取上传内容，请重试。");
        }
        String format;
        if (name.endsWith(".pdf") && Arrays.equals(Arrays.copyOf(bytes, 5), "%PDF-".getBytes(StandardCharsets.US_ASCII))) {
            format = "PDF";
        } else if (name.endsWith(".docx") && Arrays.equals(Arrays.copyOf(bytes, 4), new byte[]{80, 75, 3, 4})) {
            format = "DOCX";
        } else {
            throw new BidException(415, "UNSUPPORTED_FILE", "仅支持文件头与扩展名相符的 PDF 或 DOCX。");
        }
        return new MaterialUpload(fields, format, bytes, hash(bytes));
    }

    Map<String, ?> request() {
        return Map.of("fields", fields, "format", format, "contentHash", digest);
    }

    String required(String key, int maxLength) {
        String value = fields.get(key);
        if (value == null || value.isBlank() || value.length() > maxLength) throw invalid("请核对字段 " + key + "。");
        return value;
    }

    Integer documentLock() {
        try {
            return Integer.valueOf(required("lockVersion", 10));
        } catch (NumberFormatException e) {
            throw invalid("lockVersion 必须为整数。");
        }
    }

    Map<String, Object> metadata(String kind) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("format", format);
        switch (kind) {
            case "TENDER" -> { }
            case "EVIDENCE" -> {
                result.put("productCode", required("productCode", 64));
                result.put("productVersion", required("productVersion", 64));
                result.put("evidenceType", required("evidenceType", 64));
                if (fields.containsKey("testContext")) result.put("testContext", required("testContext", 64));
                if (fields.containsKey("validUntil")) result.put("validUntil", timestamp("validUntil"));
            }
            case "AMENDMENT" -> {
                try {
                    long target = Long.parseLong(required("targetVersionId", 19));
                    if (target <= 0) throw invalid("targetVersionId 必须为正整数。");
                    result.put("targetVersionId", Long.toString(target));
                } catch (NumberFormatException e) {
                    throw invalid("targetVersionId 必须为正整数。");
                }
                result.put("effectiveAt", timestamp("effectiveAt"));
                result.put("affectedClauseNos", clauseNumbers());
            }
            default -> throw invalid("文档类型不正确。");
        }
        for (String key : fields.keySet()) {
            if (!result.containsKey(key) && !Set.of("kind", "title", "lockVersion").contains(key)) {
                throw invalid("字段 " + key + " 不属于此类材料。");
            }
        }
        return result;
    }

    private String timestamp(String key) {
        String input = required(key, 48);
        try {
            Instant value = input.length() == 10
                    ? LocalDate.parse(input).plusDays("validUntil".equals(key) ? 1 : 0).atStartOfDay().toInstant(ZoneOffset.UTC)
                    : OffsetDateTime.parse(input).toInstant();
            int year = value.atOffset(ZoneOffset.UTC).getYear();
            if (year < 1000 || year > 9999) throw invalid("日期超出范围。");
            return value.toString();
        } catch (DateTimeException e) {
            throw invalid("请提供 ISO 日期或带时区的时间。");
        }
    }

    private List<String> clauseNumbers() {
        String raw = required("affectedClauseNos", 12_000);
        try {
            var nodes = new ObjectMapper().enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(raw);
            if (!nodes.isArray() || nodes.isEmpty() || nodes.size() > 100) throw invalid("请提供 1–100 个条款编号。");
            Set<String> numbers = new LinkedHashSet<>();
            for (var node : nodes) {
                if (!node.isTextual() || !node.asText().matches("[A-Za-z0-9][A-Za-z0-9.\\-]{0,94}")
                        || !numbers.add(node.asText())) throw invalid("请核对更正条款编号并去重。");
            }
            return List.copyOf(numbers);
        } catch (IOException e) {
            throw invalid("affectedClauseNos 必须为 JSON 数组。");
        }
    }
}
