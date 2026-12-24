package com.ruoyi.bid.review;

import com.ruoyi.bid.core.BidApi;
import com.ruoyi.bid.core.BidTasks;
import com.ruoyi.bid.core.PageArgs;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

import static com.ruoyi.bid.core.BidSupport.invalid;

@RestController
@RequestMapping("/bid/v1/projects/{projectId}/reviews")
public class ReviewController {
    private final BidApi api;
    private final BidTasks tasks;
    private final ReviewJob job;
    private final ReviewQueries queries;

    public ReviewController(BidApi api, BidTasks tasks, ReviewJob job, ReviewQueries queries) {
        this.api = api;
        this.tasks = tasks;
        this.job = job;
        this.queries = queries;
    }

    public record StartReview(Integer knowledgeRevision, String productCode, String productVersion) {}

    @PostMapping
    public ResponseEntity<?> start(@PathVariable long projectId, @RequestBody StartReview body) {
        return api.write(projectId, "review:add", body, 202, ctx -> {
            if (body.knowledgeRevision() == null || body.knowledgeRevision() < 0) throw invalid("请指定知识版本");
            ctx.checkRevision(body.knowledgeRevision());
            long id = tasks.enqueue(ctx, job.kind(), Map.of("productCode", product(body.productCode()),
                    "productVersion", product(body.productVersion()), "versionIds", job.manifest(ctx)));
            return Map.of("taskId", String.valueOf(id), "status", "QUEUED");
        });
    }

    @GetMapping
    public ResponseEntity<?> list(@PathVariable long projectId, @RequestParam(required = false) String status,
                                  @RequestParam(required = false) Integer knowledgeRevision) {
        return api.read(projectId, "review:list",
                ctx -> queries.list(projectId, status, knowledgeRevision, PageArgs.current()));
    }

    @GetMapping("/{reviewId}")
    public ResponseEntity<?> detail(@PathVariable long projectId, @PathVariable long reviewId) {
        return api.read(projectId, "review:query", ctx -> queries.detail(projectId, reviewId));
    }

    @GetMapping("/{reviewId}/clauses")
    public ResponseEntity<?> clauses(@PathVariable long projectId, @PathVariable long reviewId,
                                     @RequestParam(required = false) String clauseNo,
                                     @RequestParam(required = false) String verdict) {
        return api.read(projectId, "review:query",
                ctx -> queries.page(projectId, reviewId, clauseNo, verdict, PageArgs.current()));
    }

    private static String product(String value) {
        if (value == null || value.isBlank() || value.length() > 64 || value.chars().anyMatch(Character::isISOControl)) {
            throw invalid("产品编码和版本应为 1 至 64 个可打印字符");
        }
        return value.strip();
    }
}
