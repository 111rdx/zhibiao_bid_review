package com.ruoyi.bid.review;

import com.ruoyi.bid.core.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.ruoyi.bid.core.BidSupport.*;
import static com.ruoyi.bid.review.ReviewRules.*;

@Component
public class ReviewJob implements BidJob {
    private final JdbcTemplate db;
    private final ReviewDrafting drafting;
    private static final int MAX_CHUNKS = 5000;
    private static final int MAX_ROWS = 500;
    private static final int MAX_CITATIONS = 4000;

    public ReviewJob(JdbcTemplate db, ReviewDrafting drafting) {
        this.db = db;
        this.drafting = drafting;
    }

    @Override
    public String kind() {
        return "REVIEW";
    }

    private record Version(String id, String kind) {}
    private record Key(long version, String clauseNo) {}
    private record Amendment(Key target, long chunk) {}
    private record Draft(ReviewDrafting.Result result, Set<String> expiries) {}

    /** 与任务受理在同一项目锁内冻结版本，包含未命中本次产品筛选的材料，以便完整回放。 */
    List<String> manifest(BidContext ctx) {
        List<Version> versions = db.query("""
                SELECT i.version_id,d.kind FROM bid_revision_item i
                JOIN bid_document d ON d.project_id=i.project_id AND d.id=i.document_id
                WHERE i.project_id=? AND i.knowledge_revision=? ORDER BY i.document_id
                """, (rs, i) -> new Version(rs.getString(1), rs.getString(2)), ctx.projectId(), ctx.knowledgeRevision());
        if (versions.stream().noneMatch(v -> "TENDER".equals(v.kind()))) {
            throw conflict("INVALID_STATE", "请先发布招标文件");
        }
        return versions.stream().map(Version::id).toList();
    }

    @Override
    public Object prepare(BidTask task) {
        BidContext ctx = task.context();
        if (!manifest(ctx).equals(task.input().get("versionIds"))) {
            throw conflict("KNOWLEDGE_CHANGED", "审查清单与受理时不一致");
        }
        List<Fact> facts = new ArrayList<>();
        Set<String> expiries = new HashSet<>();
        List<Clause> originals = new ArrayList<>();
        Map<Long, Clause> amendments = new LinkedHashMap<>();
        db.query("""
                SELECT c.version_id,c.id,c.char_start,c.body,c.chunk_hash,d.kind,v.metadata
                FROM bid_revision_item i
                JOIN bid_document d ON d.project_id=i.project_id AND d.id=i.document_id
                JOIN bid_document_version v ON v.project_id=i.project_id AND v.id=i.version_id
                JOIN bid_chunk c ON c.project_id=i.project_id AND c.version_id=i.version_id
                WHERE i.project_id=? AND i.knowledge_revision=?
                  AND (d.kind<>'EVIDENCE' OR
                    (v.metadata->>'$.productCode'=? AND v.metadata->>'$.productVersion'=? AND v.metadata->>'$.evidenceType'=?))
                ORDER BY i.document_id,c.seq_no LIMIT ?
                """, (rs, i) -> {
            if (i == MAX_CHUNKS) throw invalid("本次审查片段数超过 " + MAX_CHUNKS + "，请拆分资料");
            Source source = new Source(rs.getLong(1), rs.getLong(2), rs.getInt(3), rs.getString(4));
            if (!hash(source.text()).equals(rs.getString(5))) throw invalid("片段校验失败，请重新发布材料");
            switch (rs.getString(6)) {
                case "TENDER" -> originals.add(parse(source));
                case "AMENDMENT" -> amendments.put(source.chunk(), parse(source));
                case "EVIDENCE" -> {
                    Map<String, Object> meta = map(rs.getString(7));
                    String validUntil = (String) meta.get("validUntil");
                    if (task.input().get("productCode").equals(meta.get("productCode"))
                            && task.input().get("productVersion").equals(meta.get("productVersion"))
                            && REPORT.equals(meta.get("evidenceType")) && !ReviewQueries.expired(validUntil)) {
                        List<Fact> parsed = evidence(source, (String) meta.get("testContext"));
                        if (!parsed.isEmpty() && validUntil != null) expiries.add(validUntil);
                        facts.addAll(parsed);
                    }
                }
                default -> throw invalid("未知材料类别");
            }
            return null;
        }, ctx.projectId(), ctx.knowledgeRevision(), task.input().get("productCode"),
                task.input().get("productVersion"), REPORT, MAX_CHUNKS + 1);

        if (originals.isEmpty() || originals.size() + amendments.size() > MAX_ROWS) {
            throw invalid("要求及更正片段合计须在 1 至 " + MAX_ROWS + " 之间，请检查招标资料");
        }
        Map<Key, Clause> clauses = effective(ctx, originals, amendments);
        var rows = new ArrayList<Row>();
        int count = 0;
        for (Clause clause : clauses.values()) {
            Row row = assess(clause, facts);
            count += row.findings().stream().mapToInt(f -> f.citations().size()).sum();
            if (count > MAX_CITATIONS) throw invalid("候选依据过多，请细分工况后重新审查");
            rows.add(row);
        }
        return new Draft(drafting.draft(task, rows, expiries, Duration.ofSeconds(5)), expiries);
    }

    private Map<Key,Clause> effective(BidContext ctx, List<Clause> originals, Map<Long,Clause> amendments) {
        Map<Key, Clause> entries = new LinkedHashMap<>();
        for (Clause clause : originals) {
            Key key = new Key(clause.source().version(), clause.no());
            if (entries.put(key, clause) != null) throw invalid("招标条款编号重复，请按章节限定编号");
        }
        List<Amendment> links = db.query("""
                SELECT a.target_version_id,a.clause_no,a.source_chunk_id FROM bid_amendment a
                JOIN bid_revision_item i ON i.project_id=a.project_id AND i.version_id=a.amendment_version_id
                WHERE i.project_id=? AND i.knowledge_revision=? ORDER BY a.id
                """, (rs,i) -> new Amendment(new Key(rs.getLong(1), rs.getString(2)), rs.getLong(3)),
                ctx.projectId(), ctx.knowledgeRevision());
        Set<Key> replaced = new HashSet<>();
        for (Amendment link : links) {
            Clause correction = amendments.remove(link.chunk());
            if (correction == null || !correction.no().equals(link.target().clauseNo())
                    || !entries.containsKey(link.target()) || !replaced.add(link.target())) {
                throw invalid("更正对象不唯一或无法定位，请核对更正范围");
            }
            entries.put(link.target(), correction);
        }
        for (Clause extra : amendments.values()) {
            Clause pending = unknown(extra.source(), "待核对-" + extra.source().chunk());
            entries.put(new Key(extra.source().version(), pending.no()), pending);
        }
        return entries;
    }

    @Override
    public Map<String, ?> complete(BidTask task, Object prepared) {
        Draft draft = (Draft) prepared;
        BidContext ctx = task.context();
        if (draft.expiries().stream().anyMatch(ReviewQueries::expired)) {
            throw conflict("EVIDENCE_EXPIRED", "执行期间证据已过期，请重新审查");
        }
        Map<String, Object> config = Map.of("versionIds", task.input().get("versionIds"),
                "ruleVersion", VERSION, "clauseCount", draft.result().rows().size(), "mode", draft.result().mode(),
                "drafting", draft.result().metadata());
        long review = insert(db, """
                INSERT INTO bid_review(project_id,task_id,knowledge_revision,product_code,product_version,status,
                  created_by,updated_by,run_config) VALUES (?,?,?,?,?,'DRAFT',?,?,?)
                """, ctx.projectId(), task.id(), ctx.knowledgeRevision(), task.input().get("productCode"),
                task.input().get("productVersion"), ctx.userId(), ctx.userId(), json(config));
        for (Row row : draft.result().rows()) save(ctx, review, row);
        return Map.of("reviewId", String.valueOf(review));
    }

    private void save(BidContext ctx, long review, Row row) {
        Clause c = row.clause();
        long pid = ctx.projectId();
        long clauseId = insert(db, """
                INSERT INTO bid_clause(project_id,review_id,source_version_id,source_chunk_id,clause_no,
                    mandatory,rule_tree,verdict,response_text,reason,updated_by) VALUES(?,?,?,?,?,?,'{}',?,?,?,?)
                """, pid, review, c.source().version(), c.source().chunk(), c.no(), c.mandatory(),
                row.verdict().name(), row.response(), row.reason(), ctx.userId());
        var children = new ArrayList<String>();
        String constraints = json(Map.of("testContext", c.context(), "evidenceType", REPORT));
        for (Finding finding : row.findings()) {
            Requirement r = finding.requirement();
            long reqId = insert(db, """
                    INSERT INTO bid_requirement(project_id,clause_id,seq_no,metric,comparison_op,threshold,unit,
                       expected_text,constraints_json,verdict,reason) VALUES(?,?,?,?,?,?,?,?,?,?,?)
                    """, pid, clauseId, children.size() + 1, r.metric(), r.operator(), r.threshold(), r.unit(),
                    r.text(), constraints, finding.verdict().name(), finding.reason());
            children.add(String.valueOf(reqId));
            for (Citation citation : finding.citations()) {
                Fact f = citation.fact();
                db.update("""
                        INSERT INTO bid_citation(project_id,requirement_id,version_id,chunk_id,char_start,char_end,
                          quote_hash,fact_kind,observed_value,observed_unit,test_context,relation,selected)
                        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,1)
                        """, pid, reqId, f.source().version(), f.source().chunk(), f.start(), f.end(),
                        hash(f.quote()), f.kind(), f.value(), f.unit(), constraints, citation.relation());
            }
        }
        db.update("UPDATE bid_clause SET rule_tree=? WHERE project_id=? AND id=?",
                json(Map.of("op", "AND", "children", children)), pid, clauseId);
    }
}
