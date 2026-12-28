package com.meew.dto;

import java.util.List;

/**
 * GET /memories/domains 响应：沿链全部现有域名（active、未替代、不含域清单遗留行），
 * 字典序。消费面 = 晋升评估提示词的「现有域名清单」——同主题沿用既有名（聚合锚点
 * 全等语义下的命名收敛）。直查零检索、不触发命中强化。
 */
public record DomainNamesResponse(List<String> domains) {}
