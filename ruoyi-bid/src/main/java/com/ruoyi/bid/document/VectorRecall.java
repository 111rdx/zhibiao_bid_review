package com.ruoyi.bid.document;

import com.ruoyi.bid.core.BidWorker;
import com.ruoyi.bid.document.EvidenceSearch.Candidate;
import com.ruoyi.bid.document.EvidenceSearch.Hit;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import static com.ruoyi.bid.core.BidSupport.hash;

/** 小语料做独立向量召回，大语料只增强关键词前列。只接收当前用户已获授权的有效语料。 */
@Service
class VectorRecall {
    static final int WINDOW = 8;
    private static final int MAX_DIMENSIONS = 4096;
    private static final int RRF_K = 60;
    private final ObjectProvider<EmbeddingModel> models;
    private final boolean enabled;
    private final long timeoutMillis;
    // 不排队，已超时但底层驱动尚未退出的请求仍计入并发上限。
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> {
                Thread thread = new Thread(task, "bid-vector-recall");
                thread.setDaemon(true);
                return thread;
            });

    record Ranking(List<Hit> hits, String method, String scope, String reason) {}
    private record Key(long project, int revision, String chunkId, String digest) {}
    private record Similarity(Candidate candidate, double cosine) {}

    /** 同一模型 Bean 生命周期内使用。仅缓存已核验的单位向量，不保留查询词及正文。 */
    private static final class Lru<K, V> extends LinkedHashMap<K, V> {
        Lru() { super(32, 0.75f, true); }
        @Override protected boolean removeEldestEntry(Map.Entry<K, V> eldest) { return size() > 1024; }
    }

    private final Map<Key, float[]> cache = new Lru<>();
    private final Map<Long, Integer> publishedRevisions = new Lru<>();

    VectorRecall(ObjectProvider<EmbeddingModel> models,
                 @Value("${bid.search.vector-enabled:false}") boolean enabled,
                 @Value("${bid.search.vector-timeout-ms:1800}") long timeoutMillis) {
        this.models = models;
        this.enabled = enabled;
        this.timeoutMillis = Math.max(100, Math.min(5000, timeoutMillis));
    }

    boolean enabled() { return enabled; }

    @PreDestroy
    void close() {
        executor.shutdownNow();
    }

    @EventListener
    synchronized void invalidate(BidWorker.Published event) {
        int revision = publishedRevisions.merge(event.projectId(), event.revision(), Math::max);
        cache.keySet().removeIf(key -> key.project() == event.projectId() && key.revision() < revision);
    }

    // 远程工作不持锁。回填时再次检查发布代次，防止较慢的旧请求把已删除的向量写回来。
    private synchronized void save(long project, int revision, Map<Key, float[]> additions) {
        if (revision >= publishedRevisions.getOrDefault(project, 0)) cache.putAll(additions);
    }

    Ranking combine(long project, int revision, String query, int k, List<Candidate> corpus, List<Hit> lexical) {
        if (!enabled) return fallback(lexical, k, "尚未启用向量检索。");
        boolean full = corpus.size() <= WINDOW;
        var window = full ? corpus : lexical.stream().limit(WINDOW).map(Hit::candidate).toList();
        if (window.isEmpty()) return fallback(lexical, k, "无可用于向量召回的候选片段。");
        List<String> texts = new ArrayList<>();
        texts.add(query);
        Map<Key, Candidate> candidates = new LinkedHashMap<>();
        Map<Key, float[]> vectors = new HashMap<>();
        Instant now = Instant.now();
        for (Candidate c : window) {
            c.ensureValid(now);
            candidates.putIfAbsent(new Key(project, revision, c.chunkId(), hash(c.body())), c);
        }
        synchronized (this) {
            if (revision < publishedRevisions.getOrDefault(project, 0)) {
                return fallback(lexical, k, "项目知识版本已变更。");
            }
            candidates.forEach((key, candidate) -> {
                var value = cache.get(key);
                if (value == null) texts.add(candidate.body());
                else vectors.put(key, value);
            });
        }

        Future<List<float[]>> batch;
        try {
            // 一个批次只有查询词和未命中缓存的正文。项目、用户与原件地址不发送给模型。
            batch = executor.submit(() -> {
                var model = models.getIfUnique();
                return model == null ? null : model.embed(List.copyOf(texts));
            });
        } catch (RejectedExecutionException e) {
            return fallback(lexical, k, "向量服务繁忙。");
        }

        try {
            List<float[]> output = batch.get(timeoutMillis, TimeUnit.MILLISECONDS);
            if (output == null || output.size() != texts.size()) return fallback(lexical, k, "向量模型不可用或返回数量错误。");
            float[] target = unit(output.get(0));
            int next = 1;
            var additions = new HashMap<Key, float[]>();
            List<Similarity> semantic = new ArrayList<>();
            for (var entry : candidates.entrySet()) {
                var value = vectors.get(entry.getKey());
                if (value == null) {
                    value = unit(output.get(next++));
                    additions.put(entry.getKey(), value);
                }
                if (target.length != value.length) {
                    synchronized (this) { cache.keySet().removeAll(candidates.keySet()); }
                    return fallback(lexical, k, "向量维度不一致。");
                }
                double dot = 0;
                for (int j = 0; j < target.length; j++) dot += (double) target[j] * value[j];
                if (dot > 0) semantic.add(new Similarity(entry.getValue(), dot));
            }
            save(project, revision, additions);
            if (semantic.isEmpty()) return fallback(lexical, k, "向量检索无正相似度候选。");
            semantic.sort(Comparator.comparingDouble(Similarity::cosine).reversed()
                    .thenComparingLong(s -> Long.parseLong(s.candidate().chunkId())));
            List<Hit> hits = fuse(lexical, semantic, k);
            return new Ranking(hits, "RRF", full ? "FULL" : "BM25_TOP_8",
                    full ? "" : "适用语料超过 8 条，仅对 BM25 前 8 条候选进行向量增强。");
        } catch (TimeoutException e) {
            batch.cancel(true);
            return fallback(lexical, k, "向量服务超时。");
        } catch (InterruptedException e) {
            batch.cancel(true);
            Thread.currentThread().interrupt();
            return fallback(lexical, k, "向量请求中断。");
        } catch (ExecutionException | RuntimeException e) {
            return fallback(lexical, k, "向量服务异常或返回的向量无效。");
        }
    }

    private static float[] unit(float[] raw) {
        if (raw == null || raw.length == 0 || raw.length > MAX_DIMENSIONS) throw new IllegalArgumentException();
        double squared = 0;
        for (float v : raw) squared += (double) v * v;
        if (!Double.isFinite(squared) || squared == 0) throw new IllegalArgumentException();
        double norm = Math.sqrt(squared);
        float[] scaled = new float[raw.length];
        for (int i = 0; i < raw.length; i++) scaled[i] = (float) (raw[i] / norm);
        return scaled;
    }

    private static Ranking fallback(List<Hit> lexical, int k, String reason) {
        return new Ranking(lexical.stream().limit(k).toList(), "BM25_LOCAL", "NONE", reason + "已回退至本地 BM25。");
    }

    /** 各通道独立排位，按 chunkId 去重。两路分值尺度不同，不直接相加。 */
    private static List<Hit> fuse(List<Hit> lexical, List<Similarity> semantic, int k) {
        Map<String, Hit> combined = new LinkedHashMap<>();
        for (int i = 0; i < lexical.size(); i++) {
            var c = lexical.get(i).candidate();
            combined.putIfAbsent(c.chunkId(), new Hit(c, 1.0 / (RRF_K + i + 1)));
        }
        for (int i = 0; i < semantic.size(); i++) {
            var c = semantic.get(i).candidate();
            double weight = 1.0 / (RRF_K + i + 1);
            var prior = combined.get(c.chunkId());
            if (prior == null) combined.put(c.chunkId(), new Hit(c, weight, List.of("VECTOR")));
            else if (!prior.channels().contains("VECTOR")) {
                combined.put(c.chunkId(), new Hit(c, prior.score() + weight, List.of("BM25_LOCAL", "VECTOR")));
            }
        }
        return combined.values().stream().sorted(Comparator.comparingDouble(Hit::score).reversed()
                .thenComparingLong(h -> Long.parseLong(h.candidate().chunkId()))).limit(k).toList();
    }
}
