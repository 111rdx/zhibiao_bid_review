package com.ruoyi.bid.document;

import com.ruoyi.bid.core.BidException;
import java.text.Normalizer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import static com.ruoyi.bid.core.BidSupport.*;

/** 离线兜底。先按项目清单和产品限定语料，再统计词频，避免其他项目影响排序。 */
@Service
class EvidenceSearch {
    private static final int CANDIDATE_LIMIT = 5000;
    private static final Pattern WORD = Pattern.compile("\\p{IsHan}+|[\\p{L}&&[^\\p{IsHan}]]+|\\d+(?:\\.\\d+)?%?");
    private final JdbcTemplate db;
    private final VectorRecall vectors;

    EvidenceSearch(JdbcTemplate db, VectorRecall vectors) {
        this.db = db;
        this.vectors = vectors;
    }

    record Candidate(String chunkId, String versionId, String documentId, String title, String body,
                     Integer page, String sectionPath, int charStart, int charEnd, Instant validUntil) {
        void ensureValid(Instant now) {
            if (validUntil != null && !validUntil.isAfter(now)) {
                throw new BidException(422, "EVIDENCE_EXPIRED", "检索期间证明材料已过期，请重新检索。");
            }
        }
    }
    record Hit(Candidate candidate, double score, List<String> channels) {
        Hit(Candidate candidate, double score) { this(candidate, score, List.of("BM25_LOCAL")); }
    }
    private record Terms(Candidate source, int length, Map<String, Integer> counts) {}

    List<Candidate> candidates(long project, DocumentController.Search input) {
        String query = input.query() == null ? "" : input.query().strip();
        int k = input.topK() == null ? 10 : input.topK();
        if (query.isBlank() || query.length() > 200 || k < 1 || k > 50
                || input.productCode() == null || input.productCode().isBlank() || input.productCode().length() > 64
                || input.productVersion() == null || input.productVersion().isBlank() || input.productVersion().length() > 64) {
            throw invalid("请提供查询词、产品编号和版本，topK 应介于 1 至 50。");
        }
        List<Candidate> corpus = new ArrayList<>();
        Instant now = Instant.now();
        db.query("""
                SELECT c.id,c.version_id,d.id,d.title,c.body,c.page_no,c.section_path,c.char_start,c.char_end,
                       c.chunk_hash,v.metadata
                FROM bid_revision_item i
                JOIN bid_document d ON d.project_id=i.project_id AND d.id=i.document_id AND d.current_version_id=i.version_id
                JOIN bid_document_version v ON v.project_id=i.project_id AND v.id=i.version_id
                JOIN bid_chunk c ON c.project_id=i.project_id AND c.version_id=i.version_id
                WHERE i.project_id=? AND i.knowledge_revision=? AND d.kind='EVIDENCE' AND v.status='PUBLISHED'
                AND v.metadata->>'$.productCode'=? AND v.metadata->>'$.productVersion'=?
                ORDER BY c.id LIMIT ?
                """, rs -> {
            if (rs.getRow() > CANDIDATE_LIMIT) throw new BidException(503, "SERVICE_UNAVAILABLE",
                    "产品材料超过本地排序上限，请缩小资料范围或启用外部检索。");
            var meta = map(rs.getString(11));
            if (!applicable(meta, input.productCode(), input.productVersion(), now)) return;
            String body = rs.getString(5);
            if (!hash(body).equals(rs.getString(10))) throw conflict("INVALID_STATE", "证据片段校验不通过。");
            corpus.add(new Candidate(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                    body, rs.getObject(6, Integer.class), rs.getString(7), rs.getInt(8), rs.getInt(9),
                    meta.containsKey("validUntil") ? Instant.parse((String) meta.get("validUntil")) : null));
        }, project, input.knowledgeRevision(), input.productCode(), input.productVersion(), CANDIDATE_LIMIT + 1);

        return corpus;
    }

    VectorRecall.Ranking query(long project, DocumentController.Search input, List<Candidate> corpus,
                               Runnable recheckAccess) {
        String query = input.query().strip();
        int k = input.topK() == null ? 10 : input.topK();
        var lexical = rank(corpus, query, Math.max(k, VectorRecall.WINDOW));
        // 大语料分词期间可能发生撤权或重新发布，外发前再取一次当前权限。
        if (vectors.enabled() && !corpus.isEmpty()) recheckAccess.run();
        return vectors.combine(project, input.knowledgeRevision(), query, k, corpus, lexical);
    }

    Object response(DocumentController.Search input, VectorRecall.Ranking ranking) {
        var rows = new ArrayList<Map<String, Object>>();
        Instant now = Instant.now();
        for (var hit : ranking.hits()) {
            var c = hit.candidate();
            c.ensureValid(now);
            var row = new LinkedHashMap<String, Object>();
            row.put("rank", rows.size() + 1);
            row.put("chunkId", c.chunkId());
            row.put("documentId", c.documentId());
            row.put("versionId", c.versionId());
            row.put("title", c.title());
            row.put("body", c.body());
            row.put("page", c.page());
            row.put("sectionPath", c.sectionPath());
            row.put("charStart", c.charStart());
            row.put("charEnd", c.charEnd());
            row.put("score", hit.score());
            row.put("channels", hit.channels());
            rows.add(row);
        }
        return Map.of("rows", rows, "knowledgeRevision", input.knowledgeRevision(),
                "ranking", ranking.method(), "vectorScope", ranking.scope(),
                "degraded", !ranking.reason().isEmpty(), "degradationReason", ranking.reason());
    }

    static boolean applicable(Map<String, Object> meta, String product, String version, Instant now) {
        if (!product.equals(meta.get("productCode")) || !version.equals(meta.get("productVersion"))) return false;
        String validUntil = (String) meta.get("validUntil");
        return validUntil == null || Instant.parse(validUntil).isAfter(now);
    }

    static List<Hit> rank(List<Candidate> corpus, String query, int k) {
        Set<String> wanted = new HashSet<>(tokens(query));
        if (wanted.isEmpty()) throw invalid("请提供可检索的关键词。");
        Map<String, Integer> frequencies = new HashMap<>();
        List<Terms> matches = new ArrayList<>();
        long totalLength = 0;
        for (var item : corpus) {
            var words = tokens(item.title() + " " + item.body());
            totalLength += words.size();
            Map<String, Integer> counts = new HashMap<>();
            for (String word : words) if (wanted.contains(word)) counts.merge(word, 1, Integer::sum);
            if (counts.isEmpty()) continue;
            counts.keySet().forEach(term -> frequencies.merge(term, 1, Integer::sum));
            matches.add(new Terms(item, words.size(), counts));
        }
        if (matches.isEmpty()) return List.of();
        double average = (double) totalLength / corpus.size();
        String phrase = normalize(query);
        List<Hit> hits = new ArrayList<>();
        for (var item : matches) {
            double lengthFactor = 1.2 * (0.25 + 0.75 * item.length() / average);
            double score = 0;
            for (var term : item.counts().entrySet()) {
                int df = frequencies.get(term.getKey());
                double idf = Math.log1p((corpus.size() - df + 0.5) / (df + 0.5));
                score += idf * term.getValue() * 2.2 / (term.getValue() + lengthFactor);
            }
            double coverage = (double) item.counts().size() / wanted.size();
            if (normalize(item.source().title()).contains(phrase)) score += 1;
            if (normalize(item.source().body()).contains(phrase)) score += 2;
            hits.add(new Hit(item.source(), score * (0.5 + 0.5 * coverage)));
        }
        return hits.stream().sorted(Comparator.comparingDouble(Hit::score).reversed()
                .thenComparingLong(hit -> Long.parseLong(hit.candidate().chunkId()))).limit(k).toList();
    }

    private static String normalize(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    private static List<String> tokens(String value) {
        List<String> result = new ArrayList<>();
        Matcher matcher = WORD.matcher(normalize(value));
        while (matcher.find()) {
            String word = matcher.group();
            if (Character.UnicodeScript.of(word.codePointAt(0)) == Character.UnicodeScript.HAN) {
                int[] points = word.codePoints().toArray();
                for (int i = 0; i < points.length; i++) {
                    result.add(new String(points, i, 1));
                    if (i > 0) result.add(new String(points, i - 1, 2));
                }
            } else {
                result.add(word);
            }
        }
        return result;
    }
}
