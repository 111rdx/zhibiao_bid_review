package com.ruoyi.bid.document;

import com.ruoyi.bid.core.BidException;
import com.ruoyi.bid.core.BidFiles;
import com.ruoyi.bid.core.BidJob;
import com.ruoyi.bid.core.BidTask;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import static com.ruoyi.bid.core.BidSupport.*;

@Component
class IngestJob implements BidJob {
    private final JdbcTemplate db;
    private final BidFiles files;

    IngestJob(JdbcTemplate db, BidFiles files) {
        this.db = db;
        this.files = files;
    }

    @Override public String kind() { return "INGEST"; }

    private long versionId(BidTask task) {
        return Long.parseLong(task.input().get("versionId").toString());
    }

    @Override
    public Object prepare(BidTask task) {
        var versions = db.queryForList("""
                SELECT object_key,content_hash,metadata FROM bid_document_version
                WHERE project_id=? AND id=? AND status='PROCESSING'
                """, task.context().projectId(), versionId(task));
        if (versions.isEmpty()) throw conflict("INVALID_STATE", "版本已不在处理中。");
        var version = versions.get(0);
        byte[] source = files.get((String) version.get("object_key"));
        if (!hash(source).equals(version.get("content_hash"))) {
            throw new BidException(422, "HASH_MISMATCH", "原件摘要不符，请重新上传。");
        }
        var metadata = map(version.get("metadata").toString());
        return DocumentParser.parse((String) metadata.get("format"), source);
    }

    /** 仅在执行器已验证租约和项目权限后进入，过期执行者不能写出规范文本。 */
    @Override
    public Map<String, ?> complete(BidTask task, Object prepared) {
        var parsed = (DocumentParser.Parsed) prepared;
        long project = task.context().projectId(), version = versionId(task);
        byte[] text = parsed.text().getBytes(StandardCharsets.UTF_8);
        int updated = db.update("""
                UPDATE bid_document_version SET status='READY', text_key=?, text_hash=?, parser_version=?,
                lock_version=lock_version+1,updated_by=?,updated_at=UTC_TIMESTAMP(3)
                WHERE project_id=? AND id=? AND status='PROCESSING'
                """, files.put(text), hash(text), DocumentParser.VERSION, task.context().userId(), project, version);
        if (updated != 1) throw conflict("INVALID_STATE", "版本已终止。");
        int[] seq = {0};
        db.batchUpdate("""
                INSERT INTO bid_chunk(project_id,version_id,seq_no,section_path,page_no,locator,
                                      char_start,char_end,body,chunk_hash) VALUES(?,?,?,?,?,?,?,?,?,?)
                """, parsed.chunks(), 256, (ps, c) -> {
            ps.setLong(1, project);
            ps.setLong(2, version);
            ps.setInt(3, ++seq[0]);
            ps.setString(4, c.section());
            ps.setObject(5, c.page());
            ps.setString(6, json(c.locator()));
            ps.setInt(7, c.start());
            ps.setInt(8, c.end());
            ps.setString(9, c.body());
            ps.setString(10, c.digest());
        });
        return Map.of("versionId", Long.toString(version), "chunkCount", parsed.chunks().size());
    }
}
