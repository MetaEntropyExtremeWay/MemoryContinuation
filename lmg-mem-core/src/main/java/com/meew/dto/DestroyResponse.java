package com.meew.dto;

import java.util.List;

/** POST /memories/destroy 响应：{mem_id, status, dependents, domain_scrubs}。
 *  domain_scrubs：forget 联动的域清单清账（剥行 / 空清单销毁），无清单动作为空数组。 */
public record DestroyResponse(String mem_id, String status, List<String> dependents,
                              List<DomainScrubResponse> domain_scrubs) {
}
