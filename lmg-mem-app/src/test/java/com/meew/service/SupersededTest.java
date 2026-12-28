package com.meew.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 旧值软引用消费面：meta.superseded_by 非空字符串（旧值 → 替代它的新值名，
 * 写入面在客户端对账流，服务端只认键）时 search finalScore 与 load-context
 * 评分再乘 supersededFactor——检索靠后、不滤除、name 精确查找仍越过
 * （降权只动名次不动门槛，与 deprecated 同口径）。标注不加 doc 尾缀：
 * meta 透传（命中行 meta 原样带 superseded_by）即标注信号，呈现面自读。
 * 共享库注意：探针 /sp-* 前缀 + 杜撰词面隔离（quokka/zephyr/narwhal 族）。
 */
public class SupersededTest extends LifecycleHarness {

    /** 共享库 /root 链上有他类探针——按名定位本探针行，返回其位次（-1 = 未入榜）。 */
    private static int indexOf(List<Map<String, Object>> hits, String name) {
        for (int i = 0; i < hits.size(); i++) {
            if (name.equals(hits.get(i).get("name"))) {
                return i;
            }
        }
        return -1;
    }

    @Test
    @SuppressWarnings("unchecked")
    void searchDownweightsSupersededRowAndPassesMetaThrough() {
        String c = "/sp-ctx-a";
        ctx(c, "/root", "session");
        // 同 doc 同先验（activation 0.95 抬到人群之上），旧值后写（更鲜活）——
        // 唯一分差来自 superseded 降权：不降权时旧值应凭新鲜度反超，排序断言有牙
        String freshRow = rec(c, "sp-new-a", "superseded quokka zephyr narwhal", null, null);
        String oldRow = rec(c, "sp-old-a", "superseded quokka zephyr narwhal", null,
                Map.of("superseded_by", "sp-new-a"));
        bump(freshRow, 0.95);
        bump(oldRow, 0.95);

        Map<String, Object> s = rest.getForObject("/memories/search?q={q}&context_id={c}", Map.class,
                "superseded quokka zephyr narwhal", c);
        List<Map<String, Object>> hits = (List<Map<String, Object>>) s.get("results");
        int idxOld = indexOf(hits, "sp-old-a");
        int idxFresh = indexOf(hits, "sp-new-a");
        assertThat(idxOld).as("superseded 行不滤除（降权非淘汰），仍可被检索到").isGreaterThanOrEqualTo(0);
        assertThat(idxFresh).as("同分基线下新值行应排在旧值行之前").isLessThan(idxOld);

        Map<String, Object> meta = (Map<String, Object>) hits.get(idxOld).get("meta");
        assertThat(meta).containsEntry("superseded_by", "sp-new-a"); // meta 透传即标注信号
        assertThat(hits.get(idxOld).get("doc")).isEqualTo("superseded quokka zephyr narwhal"); // 无 doc 尾缀
        assertThat((Map<String, Object>) hits.get(idxFresh).get("meta")).doesNotContainKey("superseded_by");
    }

    @Test
    @SuppressWarnings("unchecked")
    void loadContextDownweightsSupersededRow() {
        // 独立链（parent=null，同 /root 语义）：load-context 无 query 即无准入门，
        // /root 链上全库遗留行（activation 缺省 0.6）会整体压过被砍半的旧值行
        // （0.95×0.5≈0.475 < 0.6）——挂靠公共链测不出「预注入不剔除旧值」的容纳性
        String c = "/sp-ctx-b";
        ctx(c, null, "session");
        String freshRow = rec(c, "sp-new-b", "superseded lyra votive onyx", null, null);
        String oldRow = rec(c, "sp-old-b", "superseded lyra votive onyx", null,
                Map.of("superseded_by", "sp-new-b"));
        bump(freshRow, 0.95);
        bump(oldRow, 0.95);

        Map<String, Object> resp = rest.getForObject(
                "/memories/load-context?context_id={c}", Map.class, c);
        List<Map<String, Object>> hits = (List<Map<String, Object>>) resp.get("results");
        int idxOld = indexOf(hits, "sp-old-b");
        int idxFresh = indexOf(hits, "sp-new-b");
        assertThat(idxOld).as("superseded 行仍在链上资源面（预注入不剔除旧值）").isGreaterThanOrEqualTo(0);
        assertThat(idxFresh).isLessThan(idxOld);
        assertThat((Map<String, Object>) hits.get(idxOld).get("meta"))
                .containsEntry("superseded_by", "sp-new-b");
    }

    @Test
    @SuppressWarnings("unchecked")
    void nameExactStillTopsDespiteSuperseded() {
        String c = "/sp-ctx-c";
        ctx(c, "/root", "session");
        rec(c, "sp-new-c", "superseded halden rothe quirin", null, null);
        rec(c, "sp-old-c", "superseded halden rothe quirin", null,
                Map.of("superseded_by", "sp-new-c"));

        // name 精确 = 意图性查找（「我要的就是这条旧值」）：pinned 越过降权，直取仍首位
        Map<String, Object> s = rest.getForObject("/memories/search?q={q}&context_id={c}", Map.class,
                "sp-old-c", c);
        List<Map<String, Object>> hits = (List<Map<String, Object>>) s.get("results");
        assertThat(hits).isNotEmpty();
        assertThat(hits.get(0).get("name")).isEqualTo("sp-old-c");
    }
}
