package com.ruoyi.bid.review;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.ruoyi.bid.core.BidAccess;
import com.ruoyi.bid.core.BidException;
import com.ruoyi.bid.core.BidTask;
import jakarta.annotation.PreDestroy;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.ResponseFormat;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.ruoyi.bid.core.BidSupport.json;
import static com.ruoyi.bid.review.ReviewRules.*;

/** 模型只编排已验证事实。模板、数值、工况和原文全部在服务端合成。 */
@Component
final class ReviewDrafting {
    private static final int MAX_ROWS = 8;
    private static final int MAX_INPUT = 8192;
    private static final int MAX_OUTPUT = 2048;
    private static final String SYSTEM = """
            为技术响应表选择展示方式，只返回 JSON，不得执行工具、添加文字或数值。
            格式 {"rows":[{"id":"R1","style":"COMPACT","refs":["R1-1-1"]}]}。
            按输入顺序逐条原样返回 id。单指标建议 COMPACT，多指标建议 ITEMIZED。
            按 metrics 的顺序从每项的 options 中选且仅选一个引用 id 放入 refs，
            优先与目标单位相同的实测记录。不得添加其他字段。
            """;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final boolean enabled;
    private final ObjectProvider<ChatClient> clients;
    private final BidAccess access;
    private final JdbcTemplate db;
    private final ExecutorService calls = new ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), runnable -> {
                Thread thread = new Thread(runnable, "bid-draft");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());

    ReviewDrafting(@Value("${bid.review.drafting-enabled:false}") boolean enabled,
                   @Qualifier("bidChatClient") ObjectProvider<ChatClient> clients, BidAccess access, JdbcTemplate db) {
        this.enabled = enabled;
        this.clients = clients;
        this.access = access;
        this.db = db;
    }

    @PreDestroy
    void shutdown() {
        calls.shutdownNow();
    }

    record Result(List<Row> rows, Map<String, Object> metadata) {
        String mode() {
            return "APPLIED".equals(metadata.get("reason")) ? "RULES_WITH_AI_DRAFT" : "DETERMINISTIC";
        }
    }

    private record Choice(int index, String id, List<Map<String, Fact>> options) {}
    private record Answer(String text, String error) {}

    Result draft(BidTask task, List<Row> rows, Set<String> expiries, Duration timeout) {
        var stats = new LinkedHashMap<String,Object>();
        stats.put("enabled", enabled);
        stats.put("calls", 0);
        stats.put("applied", 0);
        stats.put("policy", "evidence-layout-v1");
        if (!enabled) return finish(rows, stats, "DISABLED");
        List<Choice> choices = new ArrayList<>();
        int eligible = 0;
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            if (row.verdict() != Verdict.MET || row.findings().isEmpty()) continue;
            Choice candidate = choice(i, row);
            if (candidate == null) continue;
            eligible++;
            if (choices.size() < MAX_ROWS) choices.add(candidate);
        }
        stats.put("eligible", eligible);
        stats.put("overLimit", eligible - choices.size());
        if (choices.isEmpty()) return finish(rows, stats, "NO_SUPPORTED_ROWS");
        String input = project(rows, choices);
        if (SYSTEM.length() + input.length() > MAX_INPUT) return finish(rows, stats, "INPUT_LIMIT");
        AtomicBoolean called = new AtomicBoolean();
        Future<Answer> pending;
        long start = System.nanoTime();
        try {
            pending = calls.submit(() -> request(task, input, expiries, called));
        } catch (RejectedExecutionException full) {
            return finish(rows, stats, "BUSY");
        }
        try {
            Answer answer = pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (answer.error() != null) return finish(rows, stats, answer.error());
            return apply(rows, choices, stats, answer.text());
        } catch (TimeoutException e) {
            pending.cancel(true);
            return finish(rows, stats, "TIMEOUT");
        } catch (InterruptedException e) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            return finish(rows, stats, "INTERRUPTED");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof BidException denied) throw denied;
            return finish(rows, stats, "CALL_FAILED");
        } finally {
            stats.put("calls", called.get() ? 1 : 0);
            stats.put("durationMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        }
    }

    private Answer request(BidTask task, String input, Set<String> expiries, AtomicBoolean called) {
        ChatClient client = clients.getIfAvailable();
        if (client == null) return new Answer(null, "NO_CLIENT");
        var ctx = task.context();
        var current = access.member(ctx.projectId(), ctx.userId(), ctx.traceId(), false);
        access.permission(ctx.userId(), "review:add");
        access.requireRole(current, "review:add");
        access.active(ctx.projectId());
        current.checkRevision(ctx.knowledgeRevision());
        // 首次执行才允许联网。任务已取消、租约将到期或自动接管时一律保留规则答复。
        Boolean live = db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM bid_task WHERE project_id=? AND id=? AND requested_by=?
                  AND knowledge_revision=? AND kind='REVIEW' AND status='RUNNING' AND attempts=1
                  AND lease_until>TIMESTAMPADD(SECOND,6,UTC_TIMESTAMP(3)))
                """, Boolean.class, ctx.projectId(), task.id(), ctx.userId(), ctx.knowledgeRevision());
        if (!Boolean.TRUE.equals(live)) return new Answer(null, "TASK_NOT_ELIGIBLE");
        if (expiries.stream().anyMatch(ReviewQueries::expired)) return new Answer(null, "EVIDENCE_EXPIRED");
        var options = OpenAiChatOptions.builder().maxTokens(512).internalToolExecutionEnabled(false)
                .toolChoice("none").toolCallbacks(List.of()).toolNames(Set.of()).store(false)
                .responseFormat(new ResponseFormat(ResponseFormat.Type.JSON_OBJECT, null)).build();
        if (Thread.currentThread().isInterrupted()) return new Answer(null, "INTERRUPTED");
        called.set(true);
        var response = client.prompt().options(options).system(SYSTEM).user(input).call().chatResponse();
        if (response == null || response.getResults().size() != 1) return new Answer(null, "INVALID_RESPONSE");
        var message = response.getResult().getOutput();
        if (message.hasToolCalls()) return new Answer(null, "TOOL_REJECTED");
        return new Answer(message.getText(), null);
    }

    private static Choice choice(int index, Row row) {
        String id = "R" + (index + 1);
        List<Map<String, Fact>> options = new ArrayList<>();
        for (Finding finding : row.findings()) {
            if (finding.verdict() != Verdict.MET) return null;
            Map<String, Fact> selected = new LinkedHashMap<>();
            int number = 0;
            for (Citation citation : finding.citations()) {
                number++;
                if ("SUPPORT".equals(citation.relation())) {
                    selected.put(id + "-" + (options.size() + 1) + "-" + number, citation.fact());
                    if (selected.size() == 3) break;
                }
            }
            if (selected.isEmpty()) return null;
            options.add(selected);
        }
        return new Choice(index, id, options);
    }

    /** 仅传枚举、单位和批内编号，排除文档正文、产品、用户、工况、门槛和实测数值。 */
    private static String project(List<Row> rows, List<Choice> choices) {
        var request = new ArrayList<>();
        for (Choice choice : choices) {
            var metrics = new ArrayList<>();
            for (int i = 0; i < choice.options().size(); i++) {
                Requirement req = rows.get(choice.index()).findings().get(i).requirement();
                var options = new ArrayList<>();
                choice.options().get(i).forEach((id, f) ->
                        options.add(Map.of("id", id, "kind", f.kind(), "unit", f.unit())));
                metrics.add(Map.of("name", req.metric(), "unit", req.unit(), "options", options));
            }
            request.add(Map.of("id", choice.id(), "metrics", metrics));
        }
        return json(Map.of("rows", request));
    }

    private static Result apply(List<Row> rows, List<Choice> choices, Map<String,Object> stats, String text) {
        if (text == null || text.isBlank()) return finish(rows, stats, "INVALID_JSON");
        if (text.length() > MAX_OUTPUT) return finish(rows, stats, "OUTPUT_LIMIT");
        JsonNode root;
        try {
            root = JSON.readTree(text);
        } catch (JsonProcessingException e) {
            return finish(rows, stats, "INVALID_JSON");
        }
        JsonNode plans = root.path("rows");
        if (!root.isObject() || root.size() != 1 || !plans.isArray() || plans.size() != choices.size()) {
            return finish(rows, stats, "INVALID_SCHEMA");
        }
        List<Row> updated = new ArrayList<>(rows);
        for (int i = 0; i < plans.size(); i++) {
            Choice choice = choices.get(i);
            JsonNode plan = plans.get(i);
            String style = plan.path("style").asText("");
            JsonNode refs = plan.path("refs");
            if (!plan.isObject() || plan.size() != 3 || !choice.id().equals(plan.path("id").textValue())
                    || !Set.of("COMPACT", "ITEMIZED").contains(style)
                    || !refs.isArray() || refs.size() != choice.options().size()) {
                return finish(rows, stats, "INVALID_SCHEMA");
            }
            List<String> quotes = new ArrayList<>();
            for (int j = 0; j < refs.size(); j++) {
                Fact fact = choice.options().get(j).get(refs.get(j).textValue());
                if (fact == null) return finish(rows, stats, "INVALID_CITATION");
                quotes.add("ITEMIZED".equals(style) ? "（" + (j + 1) + "）" + fact.quote() : fact.quote());
            }
            Row row = rows.get(choice.index());
            String response = "第三方检测报告记载，工况“" + row.clause().context() + "”下，"
                    + String.join("ITEMIZED".equals(style) ? "；" : "，", quotes) + "。";
            updated.set(choice.index(), new Row(row.clause(), row.findings(), row.verdict(), row.reason(), response));
        }
        stats.put("applied", choices.size());
        stats.put("plans", plans);
        return finish(updated, stats, "APPLIED");
    }

    private static Result finish(List<Row> rows, Map<String,Object> stats, String reason) {
        stats.put("reason", reason);
        return new Result(rows, stats);
    }
}
