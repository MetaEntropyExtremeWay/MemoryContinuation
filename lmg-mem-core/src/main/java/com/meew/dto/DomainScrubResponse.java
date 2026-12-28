package com.meew.dto;

/** destroy 响应 domain_scrubs 元素：forget 联动的域清单清账结果。
 *  action：line-removed（清单里剥了该成员行）/ list-destroyed（成员剥空，清单条目一并销毁）。 */
public record DomainScrubResponse(String list_mem_id, String list_name, String action, int remaining) {
}
