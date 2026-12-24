package com.ruoyi.bid.document;

import com.ruoyi.bid.core.BidException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipInputStream;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

import static com.ruoyi.bid.core.BidSupport.hash;

/** 固定规范化规则，页、段、表格行之间插入一个 LF。区间均相对完整规范文本。 */
final class DocumentParser {
    static final String VERSION = "bid-structured-v1";
    private static final int MAX_CHARS = 3_000_000;
    private static final int MAX_CHUNKS = 20_000;
    private static final int CHUNK_SIZE = 1600;
    private static final String WORD = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private static final String STRICT_WORD = "http://purl.oclc.org/ooxml/wordprocessingml/main";

    record Chunk(Integer page, String section, Map<String, Integer> locator, int start, int end,
                 String body, String digest) {}
    record Parsed(String text, List<Chunk> chunks) {}

    private final StringBuilder text = new StringBuilder();
    private final List<Chunk> chunks = new ArrayList<>();

    static Parsed parse(String format, byte[] bytes) {
        DocumentParser parser = new DocumentParser();
        try {
            switch (format) {
                case "PDF" -> parser.pdf(bytes);
                case "DOCX" -> parser.word(documentXml(bytes));
                default -> throw unreadable();
            }
        } catch (BidException e) {
            throw e;
        } catch (IOException | XMLStreamException | RuntimeException e) {
            throw unreadable();
        }
        if (parser.chunks.isEmpty()) {
            throw new BidException(422, "NO_EXTRACTABLE_TEXT", "材料无可提取正文，请上传有文本层的 PDF 或 DOCX。");
        }
        return new Parsed(parser.text.toString(), List.copyOf(parser.chunks));
    }

    private static BidException unreadable() {
        return new BidException(422, "UNREADABLE_DOCUMENT", "文档结构无效、已加密或不支持，请核对后重新上传。");
    }

    private static void limit(boolean exceeded) {
        if (exceeded) {
            throw new BidException(422, "DOCUMENT_LIMIT", "文档页数、解压体积或正文超过解析上限，请拆分材料。");
        }
    }

    private void append(String body, Integer page, String section, Map<String, Integer> locator) {
        if (body.isBlank()) return;
        if (!text.isEmpty()) text.append('\n');
        limit(text.length() + body.length() > MAX_CHARS);
        int base = text.length();
        text.append(body);
        for (int i = 0; i < body.length();) {
            limit(chunks.size() >= MAX_CHUNKS);
            int end = Math.min(i + CHUNK_SIZE, body.length());
            if (end < body.length() && Character.isHighSurrogate(body.charAt(end - 1))) end--;
            String part = body.substring(i, end);
            chunks.add(new Chunk(page, section, locator, base + i, base + end, part, hash(part)));
            i = end;
        }
    }

    private void pdf(byte[] bytes) throws IOException {
        var cache = MemoryUsageSetting.setupMainMemoryOnly(48L * 1024 * 1024).streamCache;
        try (PDDocument doc = Loader.loadPDF(bytes, "", null, null, cache)) {
            if (doc.isEncrypted() || !doc.getCurrentAccessPermission().canExtractContent()) throw unreadable();
            limit(doc.getNumberOfPages() > 1000);
            StringWriter pageBuffer = new StringWriter();
            PDFTextStripper stripper = new PDFTextStripper() {
                private int glyphs;
                private int unicodeLength;
                @Override
                protected void processTextPosition(TextPosition position) {
                    String unicode = position.getUnicode();
                    unicodeLength += unicode == null ? 0 : unicode.length();
                    limit(++glyphs > 100_000 || unicodeLength > MAX_CHARS);
                    super.processTextPosition(position);
                }
                @Override
                protected void endPage(PDPage page) throws IOException {
                    super.endPage(page);
                    int number = getCurrentPageNo();
                    int lineNo = 0;
                    for (String line : pageBuffer.toString().split("\\R")) {
                        append(line.strip(), number, "第 " + number + " 页", Map.of("line", ++lineNo));
                    }
                    pageBuffer.getBuffer().setLength(0);
                    glyphs = 0;
                }
            };
            stripper.setSortByPosition(true);
            stripper.setLineSeparator("\n");
            stripper.writeText(doc, pageBuffer);
        }
    }

    // 仅保留主文档与类型声明，不按归档路径落盘，按实际读取量限制展开体积。
    private static byte[] documentXml(byte[] bytes) throws IOException {
        Set<String> names = new HashSet<>();
        ByteArrayOutputStream main = new ByteArrayOutputStream();
        ByteArrayOutputStream types = new ByteArrayOutputStream();
        int expanded = 0;
        byte[] buffer = new byte[8192];
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                String name = entry.getName();
                if (!names.add(name) || name.endsWith("vbaProject.bin")) throw unreadable();
                limit(names.size() > 1024);
                for (int n; (n = zip.read(buffer)) != -1;) {
                    expanded += n;
                    limit(expanded > 40 * 1024 * 1024);
                    if ("word/document.xml".equals(name)) main.write(buffer, 0, n);
                    if ("[Content_Types].xml".equals(name)) types.write(buffer, 0, n);
                    limit(main.size() > 16 * 1024 * 1024 || types.size() > 512 * 1024);
                }
            }
        }
        if (main.size() == 0 || !types.toString(StandardCharsets.UTF_8)
                .contains("application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml")) {
            throw unreadable();
        }
        return main.toByteArray();
    }

    private void word(byte[] xml) throws XMLStreamException {
        XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        XMLStreamReader reader = factory.createXMLStreamReader(new ByteArrayInputStream(xml));
        try {
            readWord(reader);
        } finally {
            reader.close();
        }
    }

    // 表格行作为完整证据保留，单元格以制表符分隔，段落、表、行、列从 1 起算。
    private void readWord(XMLStreamReader reader) throws XMLStreamException {
        StringBuilder block = new StringBuilder();
        int depth = 0, paragraph = 0, table = 0, row = 0, columns = 0;
        boolean inTable = false, inText = false, heading = false;
        String section = null;
        while (reader.hasNext()) {
            int event = reader.next();
            if (event == XMLStreamConstants.DTD || event == XMLStreamConstants.ENTITY_REFERENCE) throw unreadable();
            if (event == XMLStreamConstants.CHARACTERS && inText) {
                block.append(reader.getText());
                limit(block.length() > MAX_CHARS);
            }
            if (event != XMLStreamConstants.START_ELEMENT && event != XMLStreamConstants.END_ELEMENT) continue;
            boolean start = event == XMLStreamConstants.START_ELEMENT;
            depth += start ? 1 : -1;
            limit(depth > 128);
            String name = reader.getLocalName();
            String ns = reader.getNamespaceURI();
            boolean word = WORD.equals(ns) || STRICT_WORD.equals(ns);
            if (start && depth == 1 && (!word || !"document".equals(name))) throw unreadable();
            if (!word) continue;
            if (start) {
                switch (name) {
                    case "tbl" -> {
                        if (inTable) throw unreadable();
                        inTable = true;
                        table++;
                        row = 0;
                    }
                    case "tr" -> { row++; columns = 0; block.setLength(0); }
                    case "tc" -> { if (++columns > 1) block.append('\t'); }
                    case "p" -> {
                        paragraph++;
                        heading = false;
                        if (!inTable) block.setLength(0);
                        else if (!block.isEmpty() && block.charAt(block.length() - 1) != '\t') block.append(' ');
                    }
                    case "pStyle" -> {
                        String style = reader.getAttributeValue(ns, "val");
                        heading = style != null && style.matches("(?i)(heading|标题)\\s*\\d+");
                    }
                    case "t" -> inText = true;
                    case "tab" -> block.append(inTable ? ' ' : '\t');
                    case "br", "cr" -> block.append(' ');
                    case "altChunk", "del", "ins", "moveFrom", "moveTo", "vanish", "webHidden" -> throw unreadable();
                }
            } else {
                switch (name) {
                    case "t" -> inText = false;
                    case "p" -> {
                        if (!inTable) {
                            String body = block.toString().strip();
                            if (heading && !body.isEmpty() && body.length() <= 512) section = body;
                            append(body, null, section, Map.of("paragraph", paragraph));
                        }
                    }
                    case "tr" -> append(block.toString(), null, section,
                            Map.of("table", table, "row", row, "columns", columns));
                    case "tbl" -> inTable = false;
                }
            }
        }
    }
}
