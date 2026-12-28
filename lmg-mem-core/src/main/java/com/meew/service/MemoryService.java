package com.meew.service;

import com.meew.service.memory.MemoryQueryService;
import com.meew.spi.AccessPolicy;
import com.meew.service.memory.MemoryWriteService;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 记忆 API 门面：保持既有方法签名与 API record，内部委托读写服务。
 *
 * 写实现见 {@link MemoryWriteService}，查询实现见 {@link MemoryQueryService}，
 * meta / flow 规则见 memory 包的策略类。controller 不感知拆分。
 * 例外一处编排：销毁的写权裁决要等写服务定位到行之后才能做（按命中行所在的 context 裁决），
 * 策略实现由本门面递进去。
 */
@Service
public class MemoryService {

    private final MemoryWriteService write;
    private final MemoryQueryService query;
    private final AccessPolicy access;

    public MemoryService(MemoryWriteService write, MemoryQueryService query, AccessPolicy access) {
        this.write = write;
        this.query = query;
        this.access = access;
    }

    public record RecordingResult(String memId, int version) {}

    public RecordingResult recording(String contextId, String kind, String name, String doc,
                                     String value, Map<String, Object> meta) {
        MemoryWriteService.WriteResult r = write.recording(contextId, kind, name, doc, value, meta);
        return new RecordingResult(r.memId(), r.version());
    }

    public record Item(String memId, String contextId, String kind, String name,
                       String doc, String status, Map<String, Object> meta) {}

    public Item item(String memId, String contextId, String name) {
        MemoryQueryService.QueryItem q = query.item(memId, contextId, name);
        return new Item(q.memId(), q.contextId(), q.kind(), q.name(), q.doc(), q.status(), q.meta());
    }

    public record ListResult(long total, List<Item> items) {}

    public ListResult list(String contextId, String kind, String status,
                           boolean includeChain, int limit, int offset) {
        MemoryQueryService.QueryListResult q = query.list(contextId, kind, status, includeChain, limit, offset);
        return new ListResult(q.total(), q.items().stream()
                .map(i -> new Item(i.memId(), i.contextId(), i.kind(), i.name(), i.doc(), i.status(), i.meta()))
                .toList());
    }

    /** 依赖边对端概要（/memories/links 元素）：六字段白名单，较 item 再收窄。 */
    public record LinkItem(String memId, String contextId, String kind, String name,
                           String doc, String status) {}

    public record LinksResult(String memId, String contextId, String kind, String name,
                              List<LinkItem> dependencies, List<LinkItem> dependents) {}

    public LinksResult links(String memId, String contextId, String name) {
        MemoryQueryService.QueryLinksResult q = query.links(memId, contextId, name);
        return new LinksResult(q.memId(), q.contextId(), q.kind(), q.name(),
                q.dependencies().stream()
                        .map(i -> new LinkItem(i.memId(), i.contextId(), i.kind(), i.name(), i.doc(), i.status()))
                        .toList(),
                q.dependents().stream()
                        .map(i -> new LinkItem(i.memId(), i.contextId(), i.kind(), i.name(), i.doc(), i.status()))
                        .toList());
    }

    /** 域清单清账结果（forget 联动，透传写服务 DomainScrub）。 */
    public record DomainScrub(String list_mem_id, String list_name, String action, int remaining) {}

    public record DestroyResult(String memId, String status, List<String> dependents,
                                List<DomainScrub> domain_scrubs) {}

    /** 销毁。写权按命中行所在的 context 裁决（定位之后，见写服务的 destroy）——不看请求里的 context_id。 */
    public DestroyResult destroy(String memId, String contextId, String name, String mode) {
        MemoryWriteService.DestroyResult r = write.destroy(memId, contextId, name, mode, access::checkWrite);
        return toDestroyResult(r);
    }

    public DestroyResult destroyApproved(String memId, String mode) {
        MemoryWriteService.DestroyResult r = write.destroyApproved(memId, mode);
        return toDestroyResult(r);
    }

    private static DestroyResult toDestroyResult(MemoryWriteService.DestroyResult r) {
        return new DestroyResult(r.memId(), r.status(), r.dependents(), r.domain_scrubs().stream()
                .map(s -> new DomainScrub(s.list_mem_id(), s.list_name(), s.action(), s.remaining()))
                .toList());
    }

    public record UpsertOp(String contextId, String kind, String name, String doc,
                           String value, Map<String, Object> meta) {}

    /** 批内 upsert 失败：携带失败 op 下标；门面把实现异常映射回本类型。 */
    public static class UpsertFailedException extends RuntimeException {
        public final int index;

        public UpsertFailedException(int index, RuntimeException cause) {
            super("batch upsert #" + index + " failed: " + cause.getMessage(), cause);
            this.index = index;
        }
    }

    public List<RecordingResult> batchUpserts(List<UpsertOp> ops) {
        List<MemoryWriteService.UpsertOp> mapped = ops.stream()
                .map(o -> new MemoryWriteService.UpsertOp(o.contextId(), o.kind(), o.name(),
                        o.doc(), o.value(), o.meta()))
                .toList();
        try {
            return write.batchUpserts(mapped).stream()
                    .map(r -> new RecordingResult(r.memId(), r.version()))
                    .toList();
        } catch (MemoryWriteService.UpsertFailedException e) {
            RuntimeException cause = e.getCause() instanceof RuntimeException re ? re : e;
            throw new UpsertFailedException(e.index, cause);
        }
    }
}
