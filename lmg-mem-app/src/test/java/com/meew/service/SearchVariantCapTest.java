package com.meew.service;

import com.meew.config.SearchProperties;
import com.meew.repository.ContextRepository;
import com.meew.repository.SearchRepository;
import com.meew.repository.SearchRepository.Candidate;
import com.meew.repository.SearchRepository.FtHit;
import com.meew.service.embed.EmbeddingClient;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.meew.repository.MemoryRepository;

/**
 * 多 query 融合「原问句保权」（variantFactor）单元测试——mock 三路召回、精确控分
 * （不走共享 PG，控分才能做出「变体分反超原问句分」的可复现挤位场景；向量路经
 * embedBatch 抛异常关闭，证据只来自词面路 fsim）。三个行为锚点：
 * 原问句命中不被变体挤位 / 变体独有命中仍可进榜 / 单 query 行为零变化。
 *
 * 控分口径（缺省权重 0.60/0.15/0.15/0.10，候选同 activation=0.6、updatedAt=now
 * → 先验同为 0.19，排序只看证据）：evidence = 0.15×fsim，total = evidence+0.19，
 * 变体侧再乘 variantFactor。
 */
class SearchVariantCapTest {

    /** 全部候选同先验（activation 0.6、updatedAt = now → freshness ≈ 1）：排序差异只来自证据分。 */
    private static Candidate cand(String memId) {
        return new Candidate(memId, memId, "is", "doc of " + memId, null, Map.of(), 1,
                System.currentTimeMillis(), "session", 0.6, 0.5, false, false, false,
                "/chain", System.currentTimeMillis());
    }

    private List<SearchService.Hit> search(double variantFactor, List<String> queries,
                                           List<Map<String, FtHit>> ftByQuery,
                                           List<Candidate> candidates, int topk) {
        SearchRepository repo = mock(SearchRepository.class);
        AtomicInteger call = new AtomicInteger();
        when(repo.fulltextScores(anyString(), anyString(), anyBoolean(), any(), any(), anyInt()))
                .thenAnswer(inv -> ftByQuery.get(call.getAndIncrement()));
        when(repo.nameMatches(any(), any(), any())).thenReturn(List.of());
        when(repo.candidatesByIds(any())).thenReturn(candidates);
        ContextRepository contexts = mock(ContextRepository.class);
        when(contexts.chainIds(any())).thenReturn(List.of("/chain"));
        EmbeddingClient embeddings = mock(EmbeddingClient.class);
        when(embeddings.embedBatch(any()))
                .thenThrow(new IllegalStateException("向量路关：本测试证据只走词面路"));
        SearchProperties props = new SearchProperties(null, 0, 0, 0, 0, 0.05, 2, 0, variantFactor,
                null, null, null, null);
        SearchService svc = new SearchService(repo, contexts, embeddings, props,
                mock(MemoryRepository.class), mock(PlatformTransactionManager.class));
        return svc.search(queries, "/chain", null, topk, null, 0).hits();
    }

    @Test
    void originalQueryHitNotDisplacedByVariant() {
        Candidate gold = cand("gold-a");   // 原问句召回：fsim 0.90 → total 0.325
        Candidate decoy = cand("decoy-b"); // 变体召回：fsim 0.95 → total 0.3325（更高）
        List<String> qs = List.of("原问句查询", "变体改写查询");
        List<Map<String, FtHit>> ft = List.of(
                Map.of("gold-a", new FtHit(0.90, 2)),
                Map.of("decoy-b", new FtHit(0.95, 2)));

        // 保权开（缺省 0.9）：变体高分折算 0.3325×0.9 = 0.299 < 0.325 → 原问句召回的行保住前排
        assertThat(search(0.9, qs, ft, List.of(gold, decoy), 1))
                .extracting(SearchService.Hit::memId).containsExactly("gold-a");
        // 反证（1 = 关保权，旧行为）：变体高分顶位——挤位真实存在，非虚设场景
        assertThat(search(1.0, qs, ft, List.of(gold, decoy), 1))
                .extracting(SearchService.Hit::memId).containsExactly("decoy-b");
    }

    @Test
    void variantOnlyHitStillAdmitted() { // 封顶是折算不是排除：变体独有命中（救援面）仍进榜
        Candidate gold = cand("gold-a");
        Candidate rescued = cand("only-c"); // 仅变体召回：fsim 0.80 → (0.12+0.19)×0.9 = 0.279
        List<String> qs = List.of("原问句查询", "变体改写查询");
        List<Map<String, FtHit>> ft = List.of(
                Map.of("gold-a", new FtHit(0.90, 2)),
                Map.of("only-c", new FtHit(0.80, 3)));

        List<String> ids = search(0.9, qs, ft, List.of(gold, rescued), 8).stream()
                .map(SearchService.Hit::memId).toList();
        assertThat(ids).contains("gold-a", "only-c");
        assertThat(ids.indexOf("gold-a")).isLessThan(ids.indexOf("only-c")); // 原问句命中仍在前
    }

    @Test
    void singleQueryBehaviorUnchanged() { // 单 query：循环只走 q[0]，系数不参与——极端值也不改输出
        Candidate a = cand("s-a"), b = cand("s-b"), c = cand("s-c");
        List<Map<String, FtHit>> ft = List.of(Map.of(
                "s-a", new FtHit(0.90, 2),
                "s-b", new FtHit(0.50, 2),
                "s-c", new FtHit(0.30, 2))); // 证据 0.045 < min_score 0.05，靠 matched=2 准入（双条件口径不变）
        List<String> expect = List.of("s-a", "s-b", "s-c");

        assertThat(search(0.9, List.of("单查询"), ft, List.of(a, b, c), 8).stream()
                .map(SearchService.Hit::memId).toList()).isEqualTo(expect);
        assertThat(search(0.5, List.of("单查询"), ft, List.of(a, b, c), 8).stream()
                .map(SearchService.Hit::memId).toList()).isEqualTo(expect);
    }
}
