package com.meew.service.verbatim;

import com.meew.config.VerbatimProperties;
import com.meew.repository.VerbatimRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

/**
 * 原文层语义聚团维护：按会话 context 整体重算块图划分，把团号重盖进行 meta.engram
 * （内部维护写口，无对外 API 面）。触发 = 后台 sweep 周期扫脏会话（向量化排空后
 * 秒-分钟级滞后，检索主路不等它——附带面对无团号行静默跳过）。
 *
 * <p>整会话重算而非增量：团划分是全图性质（新行可改早行团号——single-linkage 桥接
 * / 剪枝重排），局部增量无定义；重算幂等 = 目标态与现状 diff 才 UPDATE，二跑零写。
 * 团号 {@code <contextId>#e<ordinal>}（团序按首块时间）——contextId 前缀保证
 * scope 唯一：同团附带按 engram 字符串跨 context 匹配，裸序号会跨会话撞号错附。
 *
 * <p>每 context 一个事务（重算读 + diff 写原子）；单会话失败只记日志不拖垮批次
 * （无重试记账——下轮 sweep 依脏判据自然重扫，与 GC 同款纪律）。算法与数值口径
 * 见 {@link VerbatimBlockGraph}；参数进 lmg.mem.verbatim.cluster.*（缺省 = 上游
 * 原参 = parity 基线）。
 */
@Service
public class VerbatimClusterService {

    private static final Logger log = LoggerFactory.getLogger(VerbatimClusterService.class);

    private final VerbatimRepository verbatims;
    private final VerbatimProperties cfg;
    private final TransactionTemplate tx;

    public VerbatimClusterService(VerbatimRepository verbatims, VerbatimProperties cfg, TransactionTemplate tx) {
        this.verbatims = verbatims;
        this.cfg = cfg;
        this.tx = tx;
    }

    /** 一轮 sweep：扫脏会话逐个重算，返回成功重算的会话数。 */
    public int sweep(int limit) {
        List<String> dirty = verbatims.clusteringDirtyContexts(limit);
        int done = 0;
        for (String contextId : dirty) {
            try {
                reclusterContext(contextId);
                done++;
            } catch (RuntimeException e) {
                log.warn("verbatim recluster context {} failed, will retry next sweep: {}",
                        contextId, e.getMessage());
            }
        }
        return done;
    }

    /**
     * 整会话重算 + 团号重盖（事务内）。返回实际写入行数（diff-only——目标态与
     * 现状一致时 0，幂等重算的可观测判据）。参与建边 = 有已存向量且文本非空的行
     * （charLens = text.length()，与上游块长度口径同源）；无向量行不参与、
     * 目标团号为空——已有陈旧团号则清除（防错附）。
     */
    public int reclusterContext(String contextId) {
        int[] writes = new int[1];
        tx.executeWithoutResult(s -> {
            List<VerbatimRepository.ClusteringRow> rows = verbatims.contextRowsForClustering(contextId);
            int n = rows.size();
            double[][] emb = new double[n][];
            int[] charLens = new int[n];
            for (int x = 0; x < n; x++) {
                VerbatimRepository.ClusteringRow r = rows.get(x);
                emb[x] = r.emb();
                charLens[x] = r.text() == null ? 0 : r.text().length();
            }
            VerbatimProperties.Cluster c = cfg.cluster();
            VerbatimBlockGraph.Result res = VerbatimBlockGraph.cluster(
                    emb, charLens, new VerbatimBlockGraph.Params(c.k(), c.maxSize(), c.lookback(), c.minChars()));
            // diff-only 重盖：目标态与现状一致零写（幂等重算）
            int updated = 0;
            for (int x = 0; x < n; x++) {
                VerbatimRepository.ClusteringRow r = rows.get(x);
                if (r.emb() == null || r.emb().length == 0) {
                    if (r.engram() != null) {
                        updated += verbatims.clearEngram(r.vbId());
                    }
                    continue;
                }
                String target = contextId + "#e" + res.labels()[x];
                if (!target.equals(r.engram())) {
                    updated += verbatims.setEngram(r.vbId(), target);
                }
            }
            writes[0] = updated;
            if (updated > 0) {
                log.info("verbatim recluster context {}: {} rows, {} clusters, {} engram writes",
                        contextId, n, res.clusterCount(), updated);
            }
        });
        return writes[0];
    }
}
