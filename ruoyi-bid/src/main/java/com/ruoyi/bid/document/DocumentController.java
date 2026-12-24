package com.ruoyi.bid.document;

import com.ruoyi.bid.core.BidApi;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import static com.ruoyi.bid.core.BidSupport.invalid;

@RestController
@RequestMapping("/bid/v1/projects/{projectId}")
public class DocumentController {
    private final BidApi api;
    private final DocumentService documents;
    private final DocumentQueries queries;
    private final EvidenceSearch search;

    DocumentController(BidApi api, DocumentService documents, DocumentQueries queries, EvidenceSearch search) {
        this.api = api;
        this.documents = documents;
        this.queries = queries;
        this.search = search;
    }

    @PostMapping(value = "/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> upload(@PathVariable long projectId, @RequestParam MultiValueMap<String, String> fields,
                                    @RequestParam MultiValueMap<String, MultipartFile> files) {
        var input = MaterialUpload.read(fields, files);
        return api.write(projectId, "document:add", input.request(), 202,
                ctx -> documents.upload(ctx, null, input));
    }

    @PostMapping(value = "/documents/{documentId}/versions", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> revise(@PathVariable long projectId, @PathVariable long documentId,
                                    @RequestParam MultiValueMap<String, String> fields,
                                    @RequestParam MultiValueMap<String, MultipartFile> files) {
        var input = MaterialUpload.read(fields, files);
        return api.write(projectId, "document:add", input.request(), 202,
                ctx -> documents.upload(ctx, documentId, input));
    }

    @GetMapping("/documents")
    public ResponseEntity<?> documents(@PathVariable long projectId, @RequestParam(required = false) String kind,
                                       @RequestParam(required = false) String keyword) {
        return api.read(projectId, "document:list", ctx -> queries.documents(projectId, kind, keyword));
    }

    @GetMapping("/documents/{documentId}/versions")
    public ResponseEntity<?> versions(@PathVariable long projectId, @PathVariable long documentId) {
        return api.read(projectId, "document:query", ctx -> queries.versions(projectId, documentId));
    }

    public record Publish(Integer knowledgeRevision, Integer lockVersion) {}

    @PostMapping("/versions/{versionId}/publish")
    public ResponseEntity<?> publish(@PathVariable long projectId, @PathVariable long versionId,
                                     @RequestBody Publish input) {
        return api.write(projectId, "document:publish", input, 200,
                ctx -> documents.publish(ctx, versionId, input.knowledgeRevision(), input.lockVersion()));
    }

    @GetMapping("/versions/{versionId}/chunks")
    public ResponseEntity<?> chunks(@PathVariable long projectId, @PathVariable long versionId) {
        return api.read(projectId, "evidence:query", ctx -> queries.chunks(projectId, versionId));
    }

    @GetMapping("/versions/{versionId}/chunks/{chunkId}")
    public ResponseEntity<?> chunk(@PathVariable long projectId, @PathVariable long versionId,
                                   @PathVariable long chunkId) {
        return api.read(projectId, "evidence:query", ctx -> queries.chunk(projectId, versionId, chunkId));
    }

    public record Search(String query, Integer knowledgeRevision, String productCode, String productVersion,
                         Integer topK) {}

    @PostMapping("/search")
    public ResponseEntity<?> search(@PathVariable long projectId, @RequestBody Search input) {
        var corpus = api.prepareRead(projectId, "evidence:query", ctx -> {
            if (input.knowledgeRevision() == null) throw invalid("请指定知识版本。");
            ctx.checkRevision(input.knowledgeRevision());
            return search.candidates(projectId, input);
        });
        // 本地分词、模型调用均在事务外完成，返回前重验成员、清单与时效。
        var ranking = search.query(projectId, input, corpus, () ->
                api.prepareRead(projectId, "evidence:query", ctx -> {
                    ctx.checkRevision(input.knowledgeRevision());
                    return null;
                }));
        return api.read(projectId, "evidence:query", ctx -> {
            ctx.checkRevision(input.knowledgeRevision());
            return search.response(input, ranking);
        });
    }
}
