package com.meew.service.search;

import com.meew.exception.BadRequestException;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 检索查询文本的纯函数面：query 列表校验、kind 校验、CJK bigram / 拉丁切段展开、
 * trgm 源字符判定。
 *
 * 不触碰召回、融合、排序与准入；SearchService 只做编排。
 */
public final class SearchQueryNormalizer {

    private static final Set<String> KINDS = Set.of("is", "defn", "funcall", "flow");
    private static final int MAX_QUERIES = 8;

    private SearchQueryNormalizer() {
    }

    public static List<String> normalizeQueries(List<String> queries) {
        if (queries == null || queries.isEmpty()) {
            throw new BadRequestException("q is required");
        }
        if (queries.size() > MAX_QUERIES) {
            throw new BadRequestException("at most " + MAX_QUERIES + " queries");
        }
        List<String> qs = new ArrayList<>();
        for (String q : queries) {
            if (q == null || q.isBlank()) {
                throw new BadRequestException("q must not contain blank queries");
            }
            qs.add(q.trim());
        }
        return qs;
    }

    public static String normalizeKind(String kind) {
        if (kind == null || kind.isBlank()) {
            return null;
        }
        if (!KINDS.contains(kind)) {
            throw new BadRequestException("kind must be one of is/defn/funcall/flow");
        }
        return kind;
    }

    /**
     * 全文路词项展开：含 CJK（汉字）的词展开为字符 bigram，非 CJK 段再按非字母数字
     * 切成 token（与库端 search_terms 数组的切法同口径，整词等值交叠预滤才对得上）。
     */
    public static String expandQueryTerms(String q) {
        StringBuilder out = new StringBuilder();
        for (String term : (q == null ? "" : q).trim().split("\\s+")) {
            if (term.isEmpty()) {
                continue;
            }
            for (String run : splitRuns(term)) {
                if (isCjk(run)) {
                    if (run.length() == 1) {
                        out.append(' ').append(run);
                    } else {
                        for (int i = 0; i + 1 < run.length(); i++) {
                            out.append(' ').append(run, i, i + 2);
                        }
                    }
                } else {
                    for (String tok : run.split("[^a-zA-Z0-9]+")) {
                        if (!tok.isEmpty()) {
                            out.append(' ').append(tok);
                        }
                    }
                }
            }
        }
        return out.length() > 0 ? out.substring(1) : "";
    }

    /** 按汉字 / 非汉字把词拆成连续段（「摄氏celsius」→ [摄氏, celsius]）。 */
    private static List<String> splitRuns(String term) {
        List<String> runs = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        Boolean curCjk = null;
        int i = 0;
        while (i < term.length()) {
            int cp = term.codePointAt(i);
            boolean cjk = Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN;
            if (curCjk == null || curCjk == cjk) {
                cur.appendCodePoint(cp);
            } else {
                runs.add(cur.toString());
                cur = new StringBuilder().appendCodePoint(cp);
            }
            curCjk = cjk;
            i += Character.charCount(cp);
        }
        if (!cur.isEmpty()) {
            runs.add(cur.toString());
        }
        return runs;
    }

    private static boolean isCjk(String s) {
        return s.codePoints().anyMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN);
    }

    /** query 是否含 pg_trgm 能产生三元组的字符（ASCII 字母数字）。 */
    public static boolean hasTrgmSource(String q) {
        return q != null && q.chars().anyMatch(c -> (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9'));
    }
}
