package com.meew.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * search 响应：白名单硬保证——只有 doc / name / kind / mem_id / meta
 * （meta 含注入的 version）；value / emb_status / emb_model /
 * 物理时间戳等内部列不出现。
 *
 * evidence / matched：准入面读数（证据分 / 词项命中数），随命中常态外带
 * （检索结果强弱信号呈现，弱命中可辨），调用方亦可本地复算门槛；
 * load-context 无 query 语义恒 null（NON_NULL 序列化省略）。
 *
 * sig：defn 的调用签名串（「名(形参1, 形参2)」/ 无参裸名），服务端从 value 派生
 * （SearchService.deriveSig，与本文件无关的纯静态）。value 本身不出白名单——
 * 调用方注入面据此免 (skill-code 取码) 就能看到 funcall 形参；非 defn / 派生
 * 不出恒 null（NON_NULL 省略）。
 *
 * degraded：本次检索降级了的路径（vector-embed = 查询向量化失败 /
 * vector-sql = 向量路 SQL 失败），空集 = 三路齐走；降级不失败（0 分不排除），
 * 但调用方须能看到「这次没走全三路」。load-context 恒空集。
 *
 * domains：同源附带块（search 独有；load-context 无 query 语义恒缺省）——命中
 * 条目 meta.domain 的域全景行，服务端沿链按 domain 全等直查成员行**读时现拼**
 * （域清单写形已退役；排除已替代行与域清单遗留行），纯呈现层（不参与准入、
 * 不触发命中强化）。请求级 domains 参数控制配额（缺省 3、0=关）；null = 未附带
 * （load-context / domains=0），空表 = 查了无可附。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SearchResponse(List<SearchHitResponse> results, Set<String> degraded,
                             List<DomainAttachResponse> domains) {

    /** 两参兼容构造（无附带——load-context 等非 query 读路径）。 */
    public SearchResponse(List<SearchHitResponse> results, Set<String> degraded) {
        this(results, degraded, null);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SearchHitResponse(String mem_id, String name, String kind, String doc,
                                    Map<String, Object> meta, Double evidence, Integer matched,
                                    String sig) {
        public SearchHitResponse(String mem_id, String name, String kind, String doc,
                                 Map<String, Object> meta) {
            this(mem_id, name, kind, doc, meta, null, null, null);
        }
    }

    /** 域全景行：domain = 域名，items = 成员行（「条目名：doc 首句截断」整行，
     *  读时按 meta.domain 现拼，呈现拼接归调用方）。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DomainAttachResponse(String domain, List<String> items) {}
}
