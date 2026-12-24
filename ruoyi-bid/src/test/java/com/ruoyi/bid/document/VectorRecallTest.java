package com.ruoyi.bid.document;

import com.ruoyi.bid.core.BidException;
import com.ruoyi.bid.core.BidWorker;
import com.ruoyi.bid.document.EvidenceSearch.Candidate;
import com.ruoyi.bid.document.EvidenceSearch.Hit;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class VectorRecallTest {
    @SuppressWarnings("unchecked")
    private final ObjectProvider<EmbeddingModel> models = mock(ObjectProvider.class);
    private final EmbeddingModel model = mock(EmbeddingModel.class);
    private final VectorRecall vectors = new VectorRecall(models, true, 1800);
    private final Candidate first = candidate(1, "响应耗时");
    private final Candidate second = candidate(2, "交互等待");
    private final List<Hit> lexical = List.of(new Hit(first, 9.0));

    private static Candidate candidate(int id, String body) {
        return new Candidate("" + id, "10", "20", "内部材料", body, 1, null, 0, body.length(), null);
    }

    private VectorRecall.Ranking run() {
        return vectors.combine(10, 4, "响应耗时", 5, List.of(first), lexical);
    }

    @AfterEach
    void shutdown() {
        vectors.close();
    }

    @Test
    void explicitOptInAndAvailableModelAreRequired() {
        var disabled = new VectorRecall(models, false, 1800);
        try {
            var result = disabled.combine(10, 4, "响应耗时", 5, List.of(first), lexical);
            assertEquals(lexical, result.hits());
            verifyNoInteractions(models, model);
        } finally {
            disabled.close();
        }
        assertEquals("BM25_LOCAL", run().method());
        verifyNoInteractions(model);
    }

    @Test
    void fullCorpusRecallsSemanticOnlyHitsAndDeduplicatesByChunkId() {
        when(models.getIfUnique()).thenReturn(model);
        when(model.embed(List.of("耗时", first.body(), second.body()))).thenReturn(
                List.of(new float[]{1, 0}, new float[]{0.5f, 0.5f}, new float[]{4, 0}));
        var result = vectors.combine(10, 4, "耗时", 5, List.of(first, second), lexical);
        assertEquals("RRF", result.method());
        assertEquals("FULL", result.scope());
        assertEquals("", result.reason());
        assertEquals(2, result.hits().size());
        var combined = result.hits().get(0);
        assertEquals(first, combined.candidate());
        assertEquals(List.of("BM25_LOCAL", "VECTOR"), combined.channels());
        assertEquals(1.0 / 61 + 1.0 / 62, combined.score(), 1e-10);
        assertEquals(List.of("VECTOR"), result.hits().get(1).channels());
        when(model.embed(List.of("用时"))).thenReturn(List.of(new float[]{1, 0}));
        var semanticOnly = vectors.combine(10, 4, "用时", 1, List.of(first, second), List.of());
        assertEquals(second, semanticOnly.hits().get(0).candidate());
    }

    @Test
    void largeCorpusOnlySendsTopEightAndReturnsLimitedScope() {
        when(models.getIfUnique()).thenReturn(model);
        var corpus = IntStream.rangeClosed(1, 12).mapToObj(i -> candidate(i, "片段" + i)).toList();
        var ranked = corpus.stream().map(c -> new Hit(c, 1)).toList();
        var expected = new ArrayList<>(List.of("指标"));
        corpus.stream().limit(8).map(Candidate::body).forEach(expected::add);
        when(model.embed(expected)).thenReturn(expected.stream().map(s -> new float[]{1}).toList());
        var result = vectors.combine(10, 4, "指标", 10, corpus, ranked);
        verify(model).embed(expected);
        assertEquals(10, result.hits().size());
        assertEquals("BM25_TOP_8", result.scope());
        assertFalse(result.reason().isBlank());
        assertEquals(List.of("BM25_LOCAL"), result.hits().get(9).channels());
    }

    @Test
    void invalidBatchesAndExceptionsNeverReplaceTheLexicalResult() {
        when(models.getIfUnique()).thenReturn(model);
        when(model.embed(anyList())).thenThrow(new IllegalStateException("private-provider-details"))
                .thenReturn(List.of())
                .thenReturn(List.of(new float[]{1}, new float[]{1, 2}))
                .thenReturn(List.of(new float[]{1}, new float[]{Float.NaN}))
                .thenReturn(List.of(new float[]{1}, new float[]{0}));
        for (int i = 0; i < 5; i++) {
            var result = run();
            assertEquals("BM25_LOCAL", result.method());
            assertEquals(lexical, result.hits());
            assertFalse(result.reason().contains("private-provider-details"));
        }
        assertEquals(0, cacheSize());
    }

    @Test
    void timedOutBatchDoesNotWriteToCache() {
        when(models.getIfUnique()).thenReturn(model);
        var gate = new CountDownLatch(1);
        when(model.embed(anyList())).thenAnswer(invocation -> {
            gate.await(3, TimeUnit.SECONDS);
            return List.of(new float[]{1}, new float[]{1});
        });
        var fast = new VectorRecall(models, true, 100);
        try {
            var result = fast.combine(10, 4, "耗时", 2, List.of(first), lexical);
            assertTrue(result.reason().contains("超时"));
            assertEquals(lexical, result.hits());
            assertTrue(((Map<?, ?>) ReflectionTestUtils.getField(fast, "cache")).isEmpty());
        } finally {
            gate.countDown();
            fast.close();
        }
    }

    @Test
    void cacheRespectsContentDigestProjectAndRevisionAndEvictsPublishedProjectOnly() {
        when(models.getIfUnique()).thenReturn(model);
        when(model.embed(anyList())).thenAnswer(invocation -> invocation.<List<String>>getArgument(0)
                .stream().map(t -> new float[]{1}).toList());
        run();
        run();
        verify(model).embed(List.of("响应耗时"));
        var changed = candidate(1, "修订内容");
        vectors.combine(10, 4, "耗时", 1, List.of(changed), List.of());
        vectors.combine(20, 4, "耗时", 1, List.of(first), List.of());
        vectors.combine(10, 5, "耗时", 1, List.of(first), List.of());
        assertEquals(4, cacheSize());
        vectors.invalidate(new BidWorker.Published(10, 5));
        assertEquals(2, cacheSize());
        vectors.invalidate(new BidWorker.Published(10, 3));
        assertEquals("NONE", run().scope());
        vectors.combine(10, 5, "新版", 1, List.of(first), List.of());
        vectors.combine(20, 4, "他项", 1, List.of(first), List.of());
        verify(model).embed(List.of("新版"));
        verify(model).embed(List.of("他项"));
    }

    @Test
    void publicationDuringModelCallPreventsLateCacheFill() {
        when(models.getIfUnique()).thenReturn(model);
        when(model.embed(anyList())).thenAnswer(invocation -> {
            vectors.invalidate(new BidWorker.Published(10, 5));
            return List.of(new float[]{1}, new float[]{1});
        });
        run();
        assertEquals(0, cacheSize());
    }

    @Test
    void expiredEvidenceIsNotSentToModel() {
        var expired = new Candidate("1", "10", "20", "材料", "测试", 1, null, 0, 2, Instant.EPOCH);
        var error = assertThrows(BidException.class, () ->
                vectors.combine(10, 4, "指标", 1, List.of(expired), List.of()));
        assertEquals("EVIDENCE_EXPIRED", error.code());
        verifyNoInteractions(models, model);
    }

    @Test
    void revokedAccessAfterLocalRankingStopsRemoteDispatch() {
        var search = new EvidenceSearch(mock(org.springframework.jdbc.core.JdbcTemplate.class), vectors);
        var input = new DocumentController.Search("响应耗时", 4, "X1", "3.2", 3);
        var problem = assertThrows(BidException.class, () -> search.query(10, input, List.of(first), () -> {
            throw new BidException(404, "RESOURCE_NOT_FOUND", "访问已撤销。");
        }));
        assertEquals(404, problem.status());
        verifyNoInteractions(models, model);
    }

    private int cacheSize() {
        return ((Map<?, ?>) ReflectionTestUtils.getField(vectors, "cache")).size();
    }
}
