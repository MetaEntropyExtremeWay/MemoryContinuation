# 记忆体服务设计

## 1. 概述

记忆体是独立部署的**记忆服务**：为自编程执行型 agent 提供外挂记忆——陈述性事实（`is`）、程序性技能（`defn`）、调用封装（`funcall`）与流程资产（`flow`）皆存于内；带环境帧作用域、activation 生命周期、依赖管理与治理。本仓库是其开源形态：自托管、单用户直连、无权限层。

与"通用记忆服务"的本质差异：**记忆不只是检索后注入上下文的内容，更是可直接执行的能力**——`defn` 的 value 是可执行 S-expr body，agent 侧经 `(funcall 'name args)` 复用，本服务提供 body 取回端点。检索层返回 `doc`（自然语言描述）、硬保证不泄 `value`（可执行 body 仅经技能取回端点暴露）。

```mermaid
graph LR
  subgraph AgentSide["agent 侧（编排层 + 内核）"]
    EX["编排层<br/>预注入 / 检索工具 / 固化评估"]
    K["内核（Racket eval）<br/>funcall 取 body 执行"]
  end
  subgraph SVC["记忆体服务（Java + PostgreSQL）"]
    API["Memory API<br/>读写检 / 治理"]
    CORE["生命周期 / 作用域过滤<br/>融合排序 / 依赖图"]
    PG[("PostgreSQL 主数据<br/>memories + contexts + outbox")]
    VEC[("pgvector 向量索引<br/>派生可重建")]
    WORKER["异步索引 Worker<br/>消费 Outbox / 重试"]
    EMB["EmbeddingClient<br/>Qwen3-Embedding 自部署"]
  end
  EX -- "HTTP JSON" --> API
  K -- "本地路由（EDN，编排层转发）" --> EX
  API --> CORE
  CORE --> PG
  WORKER --> EMB
  WORKER --> VEC
  PG -. "Outbox 事件" .-> WORKER
```

## 2. 设计原则

1. **主数据权威、向量派生可重建**——memories 主表是唯一权威源；embedding 与向量索引是派生数据，支持失败重试、全量重建、模型更换。向量库永不作为唯一数据源。
2. **写路径与向量化异步解耦**——主数据入库即返回成功；向量化经 Outbox 异步执行，embedding 服务故障不阻塞 agent 主流程，恢复后补偿。
3. **作用域强隔离**——任何检索强制限定在 context 链内，接口层不提供"全库搜"；本服务单用户直连，无权限层。
4. **服务端无脑可靠**——LLM 智能判定（固化评估、复用决策、泛化合并、冲突裁定）全部留在 agent 侧；服务端只执行机械规则（衰减公式、融合排序、级联删除）。服务端不调 LLM，行为确定、可测试、可审计。
5. **记忆可治理**——生命周期状态机、访问衰减、遗忘权（销毁级联）、晋升审核、审计日志。
6. **接口先行、实现可换**——VectorStore / EmbeddingClient 走 SPI 抽象；PostgreSQL + pgvector 起步，规模化时向 Qdrant / Milvus 迁移只换实现不换模型与 API。

## 3. 记忆模型

### 3.1 Mem 单元

```sql
CREATE TABLE memories (
  mem_id      TEXT PRIMARY KEY NOT NULL,   -- 记忆唯一 id（uuid）
  context_id  TEXT NOT NULL,               -- 所属环境帧节点（见 §4）
  kind        TEXT NOT NULL,               -- 'is' / 'defn' / 'funcall' / 'flow'（高频过滤列）
  name        TEXT,                        -- 命名实体键（技能名；upsert 依据）
  doc         TEXT NOT NULL DEFAULT '',    -- 自然语言描述：唯一检索源文本，给 LLM
  value       TEXT NOT NULL DEFAULT '',    -- 核心负载（S-expr body）：执行用，不暴露给 LLM
  meta        JSONB NOT NULL DEFAULT '{}', -- 元数据（见 §3.4；version 由物理列管理、接口经 meta 进出）
  version     INTEGER NOT NULL DEFAULT 1,  -- 乐观锁（物理列；接口层经 meta 进出，见 §3.4）
  status      TEXT NOT NULL DEFAULT 'active',  -- active / archived / destroyed
  emb_status  TEXT NOT NULL DEFAULT 'pending', -- pending / success / failed（派生索引状态机）
  emb_model   TEXT,                        -- 生成当前向量的模型名（换模型可对账重建）
  created_at  BIGINT NOT NULL,             -- epoch 毫秒（超 int4 上限，须 BIGINT）
  updated_at  BIGINT NOT NULL
);
CREATE INDEX idx_mem_scope ON memories (context_id, kind, status);
CREATE UNIQUE INDEX idx_mem_name ON memories (context_id, name) WHERE name IS NOT NULL;
```

| 字段 | 含义 |
|---|---|
| `mem_id` | 全局唯一 id，uuid |
| `context_id` | 环境帧节点（Root / Project / Session 实例），作用域与查链依据 |
| `kind` | 四类主轴（见 §3.3），决定处理语义（执行 / 陈述 / 编排资产） |
| `name` | 技能 / 命名实体键；同 context 内唯一，写入按 name **upsert**（防重复沉淀同名技能） |
| `doc` / `value` | 见 §3.2 |
| `meta` | 见 §3.4 |
| `version` | 乐观锁（可选）：显式携带读到的 version 不匹配则拒绝；缺省不传 = 直接覆盖（last-write-wins） |
| `status` | active 在用 / archived 归档（不再参与检索）/ destroyed 已销毁（遗忘权落点，保留审计痕迹后物理清除） |

**记忆不与账户绑定**：本表不带租户 / 用户 / agent 字段，作用域完全由 context 链表达——同一 context 下的记忆可被多个 agent 共享使用。

### 3.2 doc / value 分离

- `doc`：检索与展示给 LLM 的**唯一**文本——事实给陈述、技能给"技能名 + 签名 + 一句话用途"。
- `value`：核心负载——服务端对 value **语言无关**（只存取不校验，代码结构约束由写入方自负）：`defn` 存可执行技能体（如 racket `(define (name args...) body)`，外部宿主可存任意语言代码）；`funcall` 存调用封装；`is` 可为空（纯文字事实）或存结构化数据。

**硬保证在接口层**：除统一取回口（§5 `/memories/get`）的 body 面（defn·funcall / flow 自动路由与 facet=defn / flow——funcall、flowcall 执行链落点）外，一切检索响应**只含 doc、不含 value**——不靠提示词约束，靠服务端序列化白名单。

### 3.3 kind 主轴：is / defn / funcall / flow

| kind | 语义 | 处理 | 示例 |
|---|---|---|---|
| `is` | 陈述性：事实 / 数据 / 状态 | 不执行，检索返回 doc | 用户偏好中文回复；订单号 |
| `defn` | 程序性：技能（可执行 body） | funcall 执行：取 value → eval | `(define (get-weather city) ...)` |
| `funcall` | 调用封装：对外部能力的注册 | 执行 native 调用 / 链到 defn | 封装某 REST API 的调用入口 |
| `flow` | 编排资产：多步任务的固化本体（DSL） | flowcall 派发（/get flow 面，门宽仅 flow）；检索面出目录卡片（meta 透传槽位 / 状态 / 签名），DSL 全文只在取回口 | `(task "t" (code input.root))` 等任务编排 DSL |

认知维度是 **`is` 的细分维度而非独立类型**——事件性 / 语义性 / 摘要统一由 agent 侧 LLM 归纳为 is 事实存入，细分以可选标签 `meta.cognitive` 标注；缺省按环境层推断（Session 层 is ≈ 工作记忆、事件性；Root/Project 层 is ≈ 长期语义）。收尾域清单的 `"domain-summary"` 写形已退役（聚合改读时现拼，见 §3.4），存量行不再新增、读面按排除面处理。

**条目形态谱系**（跨会话综合题的供给面）：细粒度三 kind（is / defn / funcall；flow 是编排资产轴，不参与 is 侧聚合谱系）之上一类聚合形态——**域聚合**（读时现拼）：条目 `meta.domain` 是唯一锚点，检索命中同域条目时服务端按域名全等直查成员行现拼域全景（无派生清单条目、无收尾整合调用——旧「域清单」写形已退役，存量 `cognitive="domain-summary"` 行读面作排除面）；域名由晋升评估顺手定（同主题一字不差复用既有名——读面全等聚合，换写法即裂域）、晋升前回填源条目、promote 克隆继承。**预批准**是写入侧形态而非条目类型：`meta.approved` 显式提交 = 用户承诺（点名固化 / 手输 / 偏好确认），服务端消费规则见 §3.4。**域索引条目**（技能名清单的独立派生索引）刻意不实现：域聚合已覆盖技能条目（同域 defn 行随全景附带），独立索引的触发判据是**注入面指标**——defn 注入 token 占比持续超阈 / 每轮 defn 命中条数挤占事实条目（存量条数不触发：分布均匀 ≠ 贵）；重评时机 = defn 相关痛点出现，不设机械触发器。

生命周期豁免两条：**GC 豁免（存量清单行保档）**——衰减 sweep 的物理销毁候选跳过存量 `domain-summary` 行，只衰减不销毁（写形已退役不再新增；读面三路召回与预注入同谓词排除——呈现归现拼全景，存量行保档只为审计回溯）；**scan 豁免**——晋升候选门槛（activation > promotion-threshold）对 `meta.approved` 条目旁路：用户承诺与衰减无关，防接力补评隔多日时预批准条目衰减掉线、免评估特权无声失效。

### 3.4 meta 元数据（键面契约）

meta 是 JSONB 自由对象，键面分四层、各键谁写谁读如下（`^` = 同上层）。**写入剥离**：调用方提交时 `version` / `failed_count` / `deprecated` / `last_decay_ms` / `activation` / `promoted_from` 六键（服务端管理键 MANAGED_META_KEYS）被剥——version 进物理列走乐观锁，生命周期字段由 /failure 与衰减 job 独占维护，activation 由强化 / 衰减 / approved 规则独占维护，promoted_from 由晋升克隆独占写，调用方透传均不生效（剥离处落可观测告警日志）；flow 资产键组（`slots` / `signature_hash` / `flow_status` / `success_streak` / `fallback_count` / `mis_hit_count` / `last_verified_at`）另走静默剥离——服务端从 value 派生（槽位提取 + 签名），无对应提交面。**upsert 合并语义**：旧 meta（剥管理键）打底、本次提交覆盖、未提交键保留——调用方无法显式删除单个键（防意外丢失优先：不带 `links` 不会把依赖图抹掉）；带 value 的修正 upsert 显式写回 `failed_count=0` / `deprecated=false`（修正重置，重述 / 修正天然复活被退役条目）。

| 层 | 键（类型 / 缺省） | 谁写 | 谁读 · 语义 |
|---|---|---|---|
| 服务端生命周期 | `activation`（number / 0.6） | 强化·衰减 job（先衰后加）；晋升克隆重置 0.6；approved 显式提交起步 1.0（随后进正常衰减 / 强化，批准影响晋升通道非长期排序） | 检索先验分（importance 权重）、晋升门槛（approved 旁路）、排序 tie。**剥离键**：透传不生效，高起步唯一入口是 approved |
| ^ | `failed_count`（int / 0） | /failure 递增 | 连败达阈值标 deprecated（剥离键） |
| ^ | `deprecated`（boolean / false） | 失败计数阈值、显式过时（均 service 面，HTTP 端点 0.9.83 退役）；带 value upsert 重置 | 检索降权 ×0.5（只动名次不动准入门槛）；doc 呈现层尾缀「（可能失效）」（不落库）（剥离键） |
| ^ | `last_decay_ms`（epoch ms） | 衰减 job | 先衰后加的时间账本（剥离键） |
| ^ | `promoted_from`（源条目 mem_id） | /lifecycle/promote 克隆时写 | 晋升溯源（人读；连续晋升指向直接源）。**剥离键**：透传不生效（克隆独占写） |
| ^ | `version`（int） | 物理列，接口经 meta 进出 | 请求携带 = 乐观锁（缺省 last-write-wins、不符 409）；item / search / load-context / function 响应注入当前值（剥离键） |
| 服务端资产（flow kind） | `slots`（[string]）/ `signature_hash`（hex16） | 写面从 value 派生：`input.名` 槽位去重保序、签名 f(name, slots, doc)（漂移检测基线单源在条目） | search 命中 meta 透传（目录卡片渲染归调用方）；upsert 覆盖重算。剥离键（静默） |
| ^ | `flow_status`（candidate / stable / deprecated）/ `last_verified_at`（epoch ms）/ `success_streak` / `fallback_count` / `mis_hit_count` | 写面初始化（candidate + 当前时间 + 计数归零） | `flow_status=deprecated` 全召回路退场（§6.1）；candidate 超 TTL 自动销毁（§7）；stable / deprecated 永不自动销毁。剥离键（静默） |
| 管线（收尾评估流） | `cognitive`（存量值 `"domain-summary"`） | 存量域清单条目打标（写形已退役，不再新增） | 读面排除面 + GC 豁免识别 |
| ^ | `sources`（[源条目名]） | 存量域清单写入（管线已下线） | 存量审计回溯 |
| ^ | `domain`（域名） | 晋升评估顺手定名 → 源条目回填（exo 收尾回填段；promote 克隆继承） | 同源附带读：search 响应 domains 块——服务端按 meta.domain 全等直查同域成员读时现拼（排除 superseded_by 与存量清单行；命中序按域去重 + 配额截断 + 全景行；已在命中列表的成员不重附；不强化） |
| ^ | `supersedes`（[旧名]） | 新值写入（值对账成链） | 溯源用，服务端不消费 |
| ^ | `superseded_by`（新名） | 旧值回填 | **服务端检索读**：非空降权 ×0.5 不滤除（信息富旧值仍可入榜）；客户端命中行注记「（已被 ×× 更新）」 |
| 调用方自填 · 服务端消费 | `trust`（number / 0.0） | 调用方 | 排序 tie-break（冲突消解、load-context 排序）；不进准入门槛 |
| ^ | `approved`（truthy） | 调用方（**显式提交面**：recording 带 true 才触发；存量保留；晋升克隆剥除——免评估使命在落位时兑现，不放大成跨层永久豁免） | 服务端两处消费：activation 起步 1.0（§3.3）、晋升 scan 门槛旁路；agent 侧：收尾晋升免 LLM 评估 |
| ^ | `reviewed`（truthy） | 调用方 | tie-break 最高优先（reviewed > trust > 新近 > 活跃） |
| ^ | `keywords`（[string]） | 调用方 | 触发器摊平进 search_terms——写它即改变词面检索面 |
| ^ | `links`（[mem_id]） | 调用方 | destroy 依赖反查拦截（读出经 service 面，HTTP 端点 0.9.83 退役） |
| 用户自由键 | 任意（含 `sig`，已退役为普通字段） | 调用方 | 原样透传、upsert 保留；服务端无语义 |

**响应时注入（非持久）**：`meta.version`（上表）；检索命中行顶级字段另带 `evidence`（证据分）/ `matched`（词项命中数）——准入面读数，load-context 无 query 语义恒 null；`sig`——defn 的调用签名串，服务端从 value 派生（value 本身不出白名单；与 meta 里用户自由键 `sig` 同名不同位：顶级是派生只读，meta 的是写入方自维护自由键）；deprecated 尾缀拼在 doc 呈现层。agent 客户端侧的 `_score`（本地克隆注入、回写剥离）不进服务端。

**稳定性承诺**：上表键的语义与读写边界是可依赖契约，托管服务端 / 集成方可在此上建模；键名重整时旧键只退役不删义（先例：sig）。原「activation / promoted_from 不在剥离集」松动点已收口（透传改不生效，预批准高起步走 approved 规则）；历史设计稿中的 `calls` / `wins` 与 cognitive 的 episodic / semantic / summary 枚举现无读写方，不属契约面。

## 4. 作用域模型：环境帧链

### 4.1 环境帧（contexts）

```sql
CREATE TABLE contexts (
  context_id  TEXT PRIMARY KEY NOT NULL,  -- 节点 id；根约定 '/root'
  parent_id   TEXT,                        -- 父节点；根为 NULL（树不限深度）
  layer       TEXT NOT NULL,               -- 生命周期策略标签：root / project / session（开放枚举）
  label       TEXT NOT NULL DEFAULT '',    -- 人类可读名（如项目名）
  created_at  BIGINT NOT NULL              -- epoch 毫秒（超 int4 上限，须 BIGINT）
);
```

```mermaid
graph TD
  RT["/root · 全局：核心工具 + 通用技能 · 永存"]
  PA["Project-A · 项目知识 / 技能 · 项目存续期"]
  PB["Project-B"]
  S1["Session-1 · 当前会话事实 / 状态 · 可销毁"]
  S2["Session-2"]
  S3["Sub-Session · 短生命（预留）"]
  RT --> PA
  RT --> PB
  PA --> S1
  PA --> S2
  S1 --> S3
```

**查链（向上递归、近的优先）**：检索沿 Session → Project → Root 逐层向上；**不跨兄弟分支**（Session-1 不可见 Session-2）。作用域规则与词法作用域同构（同 Scheme 的 env 设计）：上层对下层可见，反向不可见。

**树结构、不限深度；layer 是生命周期策略标签**：

- contexts 是任意深度的父指针树；常规使用**三层**（root / project / session），结构上允许更深。
- `layer` 不表达固定层级，表达**该层记忆的生命周期策略**——每层的固化、遗忘、晋升规则各不相同，这是三层需要分别处理的原因；新增层的门槛是带来**新的生命周期形态**（须一并定义其固化 / 遗忘 / 晋升规则），否则只是挂了个名字。组织性结构（部门等）不构成新 layer——那是权限层面的概念，与记忆生命周期无关。
- session 之下可挂短生命周期的子 context（如子 agent 的临时会话），常规场景用不到，结构上预留；子 agent 若要沿用宿主会话的记忆，常规做法是在同层新建 session（copy 语义），而非挂在宿主 session 之下污染其查链——固化归档时统一归入主 session。
- 生命周期参数（晋升阈值、衰减速率、GC 阈值）**按 layer 可配置**（外挂调节，见 §7.1）——调整策略不动核心代码。

### 4.2 权限模型

本服务为自托管单用户形态：不建授权表、不做鉴权，作用域隔离完全由 context 链承担（§4.1）。若要暴露给不可信网络，请在服务前自行加反向代理鉴权。

## 5. API

端点行为契约的唯一参考是 [api.md](api.md)（24 端点逐一对代码对账维护）；本节只记 API 形状的设计决策：

- **写入按 kind 分口**：doc-save（is 钉死在端点，请求面无 kind / value 字段）/ skill-save（defn · funcall · flow）/ batch（批量面，显式带 kind）。分口防的是「不知道自己在写什么」——REST 请求面上技能体不可能进入事实 doc；batch 是显式声明的合并面，与分口不矛盾。
- **取回单口、facet 钉面**：`get` 是唯一取回端点。facet 缺省按实际 kind 自动路由（is→doc 面、defn·funcall·flow→value 面，调用方无需预知）；`facet=doc` 钉 doc 面纯读（任意 kind，不强化不审计不限流——运行态探针 / 下钻）；`facet=defn` 是 funcall 执行链的派发闸（仅 defn——funcall-kind 行是任务体/调用封装，闸上拒）、`facet=flow` 是 flowcall 派发闸（仅 flow）。取 body 即使用：body 面命中强化 + 频控 + 审计（可执行代码的取用是「使用」信号）。
- **鉴权姿态**：缺省关（自托管单用户零配置直连，本机显式信任边界）；`LMG_MEM_TOKEN` 一开则除 health 探活外全端点 Bearer。
- **幂等语义**：upsert 缺省 last-write-wins（简单写入方零预检零重试），`meta.version` 显式传才做乐观锁（409）；保留语义「缺省即不动，显式提交才覆盖」——防意外丢失优先，代价是 meta key 只能覆盖值、无法显式删。
- **错误协议**：统一错误体 `{error, dependents?}`，状态码语义全局统一（400 校验 / 401 鉴权 / 403 治理 / 404 不存在 / 409 冲突 / 429 频控）。
- **审计面**：全量留痕（成功与拒绝都记；检索只记范围与数量不记原文），审计行在业务事务外即时提交——拒绝路径的留痕不随回滚被吞。

## 6. 检索设计

### 6.1 三路召回与融合

```mermaid
graph LR
  Q["query"] --> V["向量路<br/>语义相似"]
  Q --> F["全文路<br/>keywords / doc 关键词"]
  Q --> N["name 精确路<br/>技能名强信号"]
  V --> RRF["融合排序 + 作用域过滤<br/>+ 冲突消解 + token 预算"]
  F --> RRF
  N --> RRF
  RRF --> TOP["Top-K 只含 doc"]
```

- **name 精确命中直取前排**（技能名是强信号，相似度公式压不住精确匹配）。
- 其余按加权融合，缺省权重（可配）：

```
finalScore = 0.60 × vectorSim + 0.15 × fullText + 0.15 × importance + 0.10 × freshness
importance = meta.activation（命中强化的活跃度）
freshness  = exp(-daysSinceLastHit / decayDays)   # 按 layer 分层：session 层快衰、root 层慢衰
```

- **准入门槛只看证据（双条件满足其一）**：`证据分（0.60×vectorSim + 0.15×fullText）≥ min_score`，或**全文路词项命中数 ≥ min_matched_terms（缺省 2）**；importance/freshness 属先验，只参与排序不抬门槛——新鲜行先验底分 ≈0.19，门槛若卡全分则词面无关行全员入围且被「命中即强化」误加 δ；反过来只卡证据分又会切掉真部分交叠（词面路证据封顶 0.15，向量缺位时 min_score 等价于 fsim 下限 1/3，冷启动改写复述召回断档）。词项命中数走 strpos 子串实测，填充三元组伪交叠计 0、单 bigram 噪声计 1，均不过线。

- **全文路实现基线（实测定型）**：pg_trgm 对 CJK 完全盲（`show_trgm('查询天气') = {}`，三元组只认字母数字）；得分取 `GREATEST(trgm 相似度, 词项包含率)`——中文短词靠包含路（query 拆词 strpos 判含）、英文错拼靠 trgm 模糊。真中文分词（zhparser）引入后可平替，接口与融合公式不变。

- **缺路降级（联调实测定型）**：三路各自独立、**缺路记 0 分不排除**——新写入短暂不可向量检索属预期；**查询向量化本身失败（embedding 端点超时等）与向量存储 SQL 失败同口径**：向量路整路记 0 + WARN / ERROR，检索不 500、不重试（超时叠延迟；写路径失败仍由 worker 退避重试兜底）。**降级必须可见（后补定型）**：响应带 `degraded` 标记集（`vector-embed` / `vector-sql`，空集 = 三路齐走；该字段 search 专属，load-context 响应无此字段）——静默 0 分会伪装成「确实没有相关记忆」，是另一种错答面。向量 SQL 走独立内层事务（REQUIRES_NEW）：其失败不毒化外层只读事务（PG 单条语句失败即弃整个事务），全文 / name 路照常出结果。

- **作用域过滤强制**：SQL 与向量检索均先按 context 链 / status=active 过滤，后算分。
- **flow 资产收录与下架退场**：flow 进三路召回（kind 过滤四值）——检索面即目录卡片面（meta 透传槽位 / 状态 / 签名，DSL 全文只经 /get 取）；运营下架（`meta.flow_status=deprecated`）全召回路退场（含 name 精确路）——下架即全读面退场，不占 top-N 席位。load-context 整类排除 flow——预注入是「可用资源」列举，资产的召回入口在 search、消费在编排层注入面。
- **load-context 双区响应（恒注入区）**：`{results, ambient}` 不相交按构造——results 资源面（defn/funcall 全层 + is@session，客户端 topk）即注入面的「近期活跃」区（activation × freshness：持续在用的行 freshness≈1 即纯热度；两信号同 τ，久未触碰双重折损）+ ambient 恒注入区（is@非 session 层：project/root/自定义稳定层——「当前项目稳定约定与背景」每轮在场，不靠检索命中碰运气）。区宽两层：`ambient-topk`（缺省 10、0 = 关、上限 `topk-max`）服务端缺省、请求可选覆盖（`ambient_topk`——「mem 缺省、客户端可设」）；缺省取 10 是因为恒注入区同时承载 root 层的稳定约定与 project 层的条目，root 层排在前——区宽太小，root 存几条之后 project 层就一条不进；deprecated/superseded 的稳定约定整区排除（失效即不注入，非降权）。溢出行不预注入、search 仍可达；ambient 入选行走注入档弱强化（见 §7 强化分档）。
  - **ambient 顺序不按热度**：所在层离根近的在前（root 最先）、层内按创建先后、再按 mem_id。恒注入内容逐请求拼在提示词开头，开头逐字节相同才命中供应商的前缀缓存——按热度排会让顺序隔几次会话就变一次，缓存全丢，已注入的条目还会被后来变热的挤出去。代价是区满后新建的条目排在最后不被注入（调大区宽或清理旧条目）。
  - **ambient 行 doc 全文**：不做资源面那套头尾截断。恒注入区承载的是条款、规则、操作步骤，截掉中段剩下的往往没法用；注入量靠区宽（条数）和用户自己精简内容控制，单条长度不设服务端上限。
- **冲突消解（机械规则，裁定留 agent）**：同一事实多条竞争版本时排序优先级 `reviewed 人工审核 > trust 高置信 > 新近 > 高活跃`；响应携带版本信息供 agent 决定追问或覆写。
- **Token 预算**：topk 上限 + 单条 doc 截断 + 准入门槛（见上，双条件），防 prompt 膨胀。恒注入区是例外：行不截断，预算落在区宽（条数）上。

### 6.2 学新前二次确认

agent 侧判断"没有某技能"时，须换 query 再查一轮（服务端无感，靠 agent 侧流程保证）——避免检索不准误判缺技能、重复学。`/search` 支持 `q` 传多组同义 query 就是为这一步服务。

## 7. 生命周期与治理

```mermaid
stateDiagram-v2
  [*] --> active: recording
  active --> active: 命中检索 → activation+
  active --> active: 长期不用 → activation 衰减 exp(-dt)
  active --> deprecated: defn 连续失败 N 次
  deprecated --> active: 修正（重置失败计数）
  active --> archived: 会话结束未晋升 / 人工归档
  archived --> destroyed: 遗忘权 / 物理清除
  active --> destroyed: 遗忘权请求
```

- **陈述性（is）**：activation 驱动——命中 +δ、不用 `exp(-Δt/τ)` 衰减，衰减与 GC 都按 (layer,kind) 生效参数（activation 是排序信号，衰减只为降权，不为删除）；exempt 格不衰减不自动 GC（缺省 root 整层 exempt——管理员治理面，**永存 = 永不物理删除**；遗忘权与人工归档/淘汰仍有效）；过时事实的淘汰靠新事实替代与人工清理，不靠静默衰减删除。
- **程序性（defn）**：与 is 同一套 (layer,kind) 生命周期参数（无 kind 特权；缺省 project/session 全类型参与用进废退，结构性永存需求走 kinds 覆盖格 exempt）。连续失败 N 次 → `meta.failed_count` 累加 + meta 标记 deprecated → 检索靠后、doc 标注"可能失效"；修正后重置。
- **晋升**：会话结束扫描 Session 层，activation 严格大于 `promotion-threshold` 的候选**由 agent 侧评估提交**，克隆上行（缺省目标 `/root/main`；activation 重置 0.6）；未晋升随 Session 归档。
- **生命周期规则可配置**：晋升阈值、衰减速率、GC 阈值、失败计数上限、豁免位按 layer 配置（层缺省）+ (layer,kind) 覆盖格（外挂调节）——调整策略不动核心代码，新 layer 即新一份策略配置；决策钩子与插件接口见 §7.1。
- **泛化**：同类技能合并（多版本 → 抽象版本）由 agent 侧 LLM 执行；服务端以依赖边查询（links）+ 批量写（batch，upsert 段原子 / destroy 逐条）支撑重定向搬迁，不留悬空引用。
- **遗忘权（destroy）**：主数据置 destroyed → 级联删向量 → 查依赖图，被依赖时返回警告清单（删 / 保留 / 强删按参数）→ 全程审计。
- **审计**：写入、检索（记录范围与数量，不记原文）、销毁、函数 body 取回、晋升全量留痕（调用方、范围、结果数、时间）。

已落地：

- **强化（分档，按信号强度；+δ 封顶 1.0）**：查询档 `reinforce-delta` 0.05（search 命中）/ 取用档 `body-reinforce-delta` 0.10（/memories/get body 面取 value 即执行，信号强于查询命中）/ 注入档 `inject-reinforce-delta` 0.002（load-context 恒注入区成员限定，冷却 `ambient-reinforce-cooldown-ms` 缺省 24h、下限 1h——**不 bump updated_at**：被注入非被使用，updated_at 保持「最后真实使用」语义）；**load-context 非恒注入区行与 get 的 doc 面不强化**——预注入是被动供给而非使用信号，会话恢复不应反向保鲜全部记忆。查询 / 取用档强化同时前移 `updated_at`（freshness 即「最后触碰」）。
- **衰减 job**（`lmg.mem.lifecycle.enabled` 缺省开——配置即断路器；逐 (layer,kind) 格增量 UPDATE）：`activation ← COALESCE(activation, 0.6) × exp(-Δt / decayDays)`，Δt 自 `GREATEST(last_decay_ms, updated_at)` 起算——强化前移基准，不重复复合衰减；范围按 (layer,kind) 生效参数（层缺省 + kinds 覆盖合并），exempt 格跳过（缺省 root 整层 exempt、project/session 全类型参与；τ 语义：不用 τ 天剩 37%，GC horizon ≈ 4.09×τ——project 180d 约 2 年、session 3d 约 12 天）；flow 不衰减（资产生命周期走自有键组 flow_status / last_verified_at，activation 是展示位）。
- **阈值 GC**：active 且 activation < `gc-threshold`（缺省 0.01）→ 依赖反查（有 active 依赖跳过）→ `decideExpunge` 裁决 → ALLOW 才销毁（status=destroyed + 删向量 + outbox delete 事件，单事件事务）；**exempt 格 DENY**（`decideExpunge` 读生效参数 exempt 位裁决——缺省 root 整层 exempt 永不物理删除；结构性永存由 yml kinds 覆盖格表达，显式死亡通道〔遗忘权 destroy / flow candidate TTL / 任务 deadline〕不受限）；flow 不走此管线。
- **flow candidate TTL GC**：flow 资产自动销毁的唯一通道——`flow_status=candidate` 且 `last_verified_at` 超过 `flow-candidate-ttl-ms`（缺省暂定 30 天）→ 复用同款销毁流程（依赖反查 + `decideExpunge` 裁决 + 三步销毁）；stable / deprecated 永不自动销毁。
- **deprecated 读侧**：finalScore 与 load-context results 区评分 × `deprecated-factor`（缺省 0.5；name 精确仍越过 min_score）、doc 尾缀标注 `deprecated-suffix`（缺省「（可能失效）」，仅呈现不落库）；load-context ambient 区整区排除（失效稳定约定不注入）。
- **遗忘权治理**：destroy 定位到行之后先过访问策略的写权裁决（`AccessPolicy.checkWrite`，裁决对象是**命中行所在的 context** 而不是请求里的 `context_id`——按 id 的请求可以不带 context、按名的行可能在祖先层，看请求 context_id 会让这两种形状越权；单机版缺省策略全放行），再过 `decideForget`——DENY → **403** outright；REVIEW → **403** + 入人工审核队列（治理拒绝，区别于 409 状态冲突）；`mode=force` 只越依赖反查、不越治理钩子。

已落地：

- **Outbox 指数退避 + 死信**：消费失败 `next_retry_at = now + base << (retries-1)`（`backoff-base-ms` 缺省 5s），到期前不重取；连续失败达 `max-retries`（缺省 5）置 `dead` 终态 + ERROR 日志——同一记忆后续 upsert 会重新入队新事件，不永久卡死；`/actuator/health` 暴露 outbox 组件（恒 UP，details 带 pending / dead 积压计数）。
- **审计全量**：write / search / load_context / destroy / function_fetch / promote 六事件统一经 `AuditService` 留痕，挂载在 api 组合层、即时提交（业务事务之外——拒绝路径不被回滚吞，对齐 §7 审计定义「检索记范围与数量、不记原文」：search / load_context 记 context_id + hits）。
- **REVIEW 人工审核队列**：`review_queue` 表（同 mem+reason 的 pending 行去重）+ 列队与批复编排（service 面，`/reviews` HTTP 端点 0.9.83 退役）；approve = 人工批准即治理结果（跳过 decideForget）但依赖反查仍生效（409 行留 pending，`mode=force` 重批）；已决策行不重批（409），新销毁尝试重新入队。审批执行在 api 组合层编排（MemoryService 门面 → MemoryWriteService.destroyApproved），lifecycle 队列服务不依赖 write 域（不成环）。
- **同名重建定案（让名重建）**：destroyed 是**终态 tombstone**——行保留供审计、永不复活、名字立即让出：同名 lookup / 唯一索引只看未销毁行（`(context_id, name) WHERE status <> 'destroyed'` 部分唯一索引），对 tombstone 同名写入 = 新建新 mem_id；按名 item / destroy / 失败上报取活跃行。

**晋升流程**：

- **四端点（/lifecycle）**：`promotion-scan`（session 层候选：activation 严格大于该层 promotion-threshold 的 active 行，评估性读取不强化）→ agent 侧批量评估（编排层已接入：收尾钩子 + 崩溃接力——预批准条目跳 LLM 直晋、其余 top-K 一次批量评估、拒绝留痕、失败不打标留待接力）→ `promote`（逐条克隆上行，target 缺省 `/root/main`）→ `session-evaluated`（「已评估」打标，`session_eval` 表幂等；**0 候选也打**——评估完成 ≠ 必有晋升）；`unevaluated-sessions` 列遗留未评估 session（layer=session、有 active 记忆、未打标，created_at 升序）供**崩溃接力**（下次启动先评估再进主对话）。
- **session 层晋升阈值 0.7**（原 0.8，按命中分布校准下调）：证据分门槛收紧后无关命中不再计强化，0.8 需 5 次真命中、个人量级几乎达不到；agent 侧批量 LLM 评估才是质量闸，预滤放宽安全（预批准条目走 approved 旁路不依赖 activation 过线——早期靠起步 1.0 恒过线，衰减后不再成立，故门槛豁免改读 approved）。
- **克隆语义**：新 mem_id 新行（version=1）、activation 重置 0.6、剥生命周期字段（failed_count / deprecated / last_decay_ms）与 approved（免评估使命在克隆落位时兑现，不放大成跨层永久豁免）、`meta.promoted_from` 记溯源、value 与自定义 meta 原样、outbox `index` 同事务；**晋升即逻辑销毁源行**（与克隆同事务：status 翻 destroyed + meta.promoted_to 墓碑溯源〔与新行 promoted_from 成环〕，并按 destroy 同口径删向量 / outbox delete / 任务依赖边摘除；读面已统一 active 过滤，源行销毁即全读面退场——同名活行+源行双显与双 forget 根治；克隆撞名回滚时源行不伤）。幂等：源行已随晋升退役，再 promote 按 not active 跳过；目标层同名（未销毁行占名）跳过并在结果回报（并发竞态由唯一索引兜住）；无名 `is` 行无键可撞（无名源行同样退役）。
- **治理接线**：`decidePromotion` DENY → 跳过回报；REVIEW → 入人工审核队列（reason=`promotion`，与 forget 共表共批复端点）；批复 approve 经 `promoteApproved` 跳钩子执行（人工批准即治理结果，destroyApproved 同例——审批不得 self-veto）。
- **审计**：event=`promote` 逐条留痕（promoted 记 hit=true、skipped / review 记 hit=false，对齐销毁拒绝路径口径）。

### 7.1 规则外挂：治理插件与决策钩子

生命周期规则不硬编码在核心流程里，而是经**决策钩子 + 策略实现**外挂：核心域只在固定点位调用钩子，缺省实现为上文内置策略，插件可整体替换。动机：**存在不能随便晋升和遗忘的场景**——金融风控规则、工控行业 rule 等约束场景，记忆的晋升 / 遗忘须由客户自行收紧（禁止自动 GC、晋升须加签审核等），不能跟随缺省的用进废退逻辑。

**决策钩子**（点位固定、实现可换；已落地，Java `com.meew.lifecycle.LifecyclePolicy`）：

```java
interface LifecyclePolicy {
  Decision decidePromotion(MemView mem, String fromLayer, String toLayer); // ALLOW / DENY / REVIEW
  Decision decideExpunge(MemView mem, String layer);                       // GC 物理删除前
  Decision decideForget(MemView mem);                                      // 遗忘权销毁前
  PolicyParams params(String layer); // promotionThreshold / decayDays / gcThreshold / maxFailedCount / exempt / kinds（(layer,kind) 覆盖格；合并单源 PolicyParams.forKind）
}
```

- **机械不智能**：插件是确定性规则代码 / 配置（阈值、白名单、层级约束），不是 LLM 判定——不违背 §2.4「服务端无脑可靠」；返回 `REVIEW` 时进入人工审核队列（已落地：`review_queue` + service 面批复编排——`/reviews` HTTP 端点 0.9.83 退役；未批准 = 不动作，403 回馈）。晋升审核共用同一队列（reason=`promotion`，已落地）。
- **粒度**：策略可按 layer、也可按 context 子树生效（如把某风控 context 子树整体设为「禁止自动遗忘」）——同文件系统按目录各设代际保留数的做法：清理策略是挂在对象上的可配项，不是全局常量。
- **形态**（定型）：进程内插件 = Spring bean——应用上下文里注册 `LifecyclePolicy` bean 即顶替缺省（`@ConditionalOnMissingBean`，零配置走缺省）。运行面 `/memories/*` 接口不变。
- **缺省即上文**：未安装插件时执行 §7 缺省策略（activation 用进废退——project/session 全类型参与、root 整层 exempt 等），零配置可用。
- 核心域只依赖钩子接口，治理插件挂在核心流程的固定点位、不侵入域逻辑。

## 8. 依赖管理

- **引用 by name + 查链**：`links`（meta 正向边）；被依赖的须在依赖方同层或上层，销毁时经 `meta.links` 反查活跃依赖（destroy 返回 `dependents` 清单）。
- **循环检测归执行侧**：agent 内核执行时维护调用栈，命中已入栈符号即报错（服务端不执行代码，无从检测运行期环）。
- **失效 / 缺失**：调用时目标不在或 deprecated → 明确报错（"X 失效 / 缺失"），不静默失败。
- **GC 级联**：删 X 前查反向依赖；有依赖 → 警告 / 拒绝 / 级联（按请求参数），防悬空。

## 9. 存储与异步架构

### 9.1 PostgreSQL 基线

| 表 | 角色 |
|---|---|
| `memories` | 主数据（权威源，§3.1） |
| `contexts` | 环境帧节点（§4.1） |
| `memories_vec` | pgvector 向量表（`mem_id` + `embedding VECTOR(2560)`，HNSW 索引）——**派生可重建**。实施注记：pgvector 直接 HNSW 上限 2000 维，2560 维须用 **halfvec 表达式索引**（`USING hnsw ((embedding::halfvec(2560)) halfvec_cosine_ops)`，半精度、上限 4000 维；列仍存全精度，检索 SQL 用同表达式算距离） |
| `outbox_event` | 同事务写入的向量化事件：pending → processed，带 retry_count |
| `audit_log` | 审计（§7） |
| `review_queue` | 人工审核队列（REVIEW 裁决挂起：forget / promotion，§7） |
| `session_eval` | 会话「已评估」打标（晋升收尾 / 崩溃接力判重） |

```mermaid
sequenceDiagram
  participant AG as agent（编排层 / 内核）
  participant API as Memory API
  participant DB as PostgreSQL 主数据
  participant OB as Outbox
  participant WK as 索引 Worker
  participant EM as Embedding 服务
  AG->>API: POST /memories/doc-save
  API->>DB: 写 memories（同事务）
  API->>OB: 写 outbox_event（同事务）
  API-->>AG: 返回 mem_id（不等待向量化）
  WK->>OB: 消费事件
  WK->>EM: embed(doc)
  WK->>DB: 写 memories_vec + emb_status=success
  Note over WK: 失败：指数退避重试→ 死信告警，emb_status=failed
```

- **embedding**：Qwen3-Embedding-4B（2560 维）自部署起步，经 HTTP OpenAI 兼容接口调用；emb_status 状态机（pending / success / failed）+ emb_model 记录，换模型可对账全量重建。
- **一致性口径**：新写入短暂不可向量检索（毫秒~秒级）属预期；name 精确路与全文路即时可见，技能复用不受影响。

### 9.2 SPI 抽象（换实现不换模型）

```ts
interface VectorStore   { upsert(id, vec); batchUpsert(items); delete(id); search(vec, filter, topk); rebuild(); }
interface EmbeddingClient { embed(text): number[]; embedBatch(texts): number[][]; }
```

迁移路线：PostgreSQL + pgvector 起步 → Qdrant / Milvus（千万级向量、独立扩缩容）。业务层只依赖上述接口与 `/memories` API，迁移零改动。

> **落地现状**：EmbeddingClient 已按此抽象落地（云 / 自部署可配）；装配带**严格模式**（`lmg.mem.embed.required`，缺省关）——开启时 stub 拒启、openai 启动探活失败拒启（评测 / 生产 ingest 前置：hash 向量无语义召回，宁可起不来），探活结果与 provider 经 health 端点 `embed` 组件可见。VectorStore 尚未抽接口——当前 pgvector SQL 直写在检索域（含 halfvec 表达式索引同表达式算距离），本节 VectorStore 接口描述为目标态（抽接口须有第二实现来验证形状，留待向量库迁移时一并做）。

## 10. 与 agent 侧的职责边界与对接

### 10.1 职责边界（智能在 agent、机械在服务端）

| 能力 | 归属 | 说明 |
|---|---|---|
| 固化评估（本轮值不值得记） | agent 侧 | 助理 LLM 评估（闲聊不固化、一次性问答不固化） |
| 复用决策（funcall 还是新写） | agent 侧 | 主 LLM 自决策 |
| 泛化合并（多版本 → 抽象版） | agent 侧 | LLM 合并；服务端只提供逐条写与依赖反查 |
| 冲突裁定（哪条事实是对的） | agent 侧 | 服务端检索层只按机械优先级排序并携带版本信息 |
| 衰减 / GC / 级联 / 审计 | 服务端 | 规则执行，确定可测 |
| 存储 / 检索 / 作用域 / 生命周期 | 服务端 | 无 LLM、无脑可靠 |

### 10.2 对接路径（agent 侧三条 + 执行链）

| 路径 | 主体 | 服务端点 |
|---|---|---|
| 调 LLM 前召回拼进 user 消息 | 编排层 | `/search` + `/load-context` |
| 信息收集阶段查记忆 | 助理 LLM 工具 | `/search` |
| 输出后归纳固化 | 助理 LLM | `/doc-save`（upsert by name） |
| funcall 取 body | 内核 → 编排层转发 | `/get?facet=defn`（内核经编排层本地路由拿 EDN） |
| flowcall 取 flow 全文 | 编排/执行层 | `/get?facet=flow`（返回 value + `meta.signature_hash`） |

（曾列「运行时写（内核代码里 http-post）」路径——exo 侧裸 http 挂载已移除，随其退役（零使用、绕熔断伪造面）；`/doc-save` / `/skill-save` 仍服务固化路径。）

agent 侧记忆后端抽象为接口（add / search / skill_get / destroy / clear，可选 doc_get / load_context——方法名与端点同词同序、蛇形），远端实现映射到本服务 API；`local` 本地后端（EDN 持久化）作离线兜底，无网降级，恢复后不自动双向同步（以服务端为权威，local 期间新增记忆按 upsert 重放）。

## 11. 定时任务（sched）

- **任务 = 记忆条目 + 键组**：`kind=funcall` + `meta.schedule`（type=cron/at/every；status=armed/fired/running/done/failed/suspended；next_fire / deadline / budget / events）。
- **写面**：任务定义走既有 `skill-save`（`ScheduleService` 门面 → `ScheduleDefinitionPolicy` 校验 kind、挂靠层 root/project、任务体三态、引用技能存在、schedule 结构、budget/deadline）；删除走 `destroy`（执行历史随删）。运行时键由调度核独占，外部提交被剥离。
- **读面与薄端点**：`GET /scheds`（清单，status/name/type/context_id 过滤 + 分页）、`GET /sched-runs?task=`（历史分页）、`POST /sched-runs`（宿主写 run 行 + 滚动保留）、`POST /scheds/runtime`（调度核 version CAS 补丁：next_fire / status 迁移 / 租约 / 计数 / events）、`POST /flows/runtime`（flow 运行结果 success/fallback → success_streak / fallback_count）。
- **隔离**：带 `meta.schedule` 的条目不进 search / load-context 自动注入面；调度核在宿主，本服务只做存储、校验与薄端点。
- **审计与清理**：run 写入、runtime 补丁各记审计行；任务销毁先清 `sched_run`。
