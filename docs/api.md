# lmg-mem API 参考

> 状态：现行 | 适用版本：0.9.103 | 最后核对：2026-12-28 | 覆盖：全部 24 个端点（含 /scheds、/sched-runs、/scheds/runtime、/flows/runtime、/verbatim/*、/lifecycle/closeout-events/*）

本文是 lmg-mem HTTP API 的完整参考；端点、参数与响应形状以代码对账——端点清单（24 个，与控制器一一对应）。最小使用示例见下文「快速上手」，设计意图（API 为什么这样切分）见 [design.md](design.md)。

## 总览

| 组 | 方法 | 路径 | 用途 |
|---|---|---|---|
| 记忆·写入 | POST | `/memories/doc-save` | 写事实（kind=is 钉死） |
| 记忆·写入 | POST | `/memories/skill-save` | 写技能体（defn / funcall / flow） |
| 记忆·点取 | GET | `/memories/get` | 唯一取回端点（**推荐入口**），三轴正交（定位 × kind 校验 × facet 取面）：facet 缺省按实际 kind 自动路由（is→doc 面 / defn·funcall·flow→value），facet=body 与缺省同义、facet=doc 纯读；kind=校验器（不符 404 + miss 审计） |
| 记忆·变更 | POST | `/memories/destroy` | 销毁（软删 + 依赖反查 + 治理钩子） |
| 检索 | GET | `/memories/search` | 混合检索（带 query；域附带 = 读时现拼） |
| 检索 | GET | `/memories/load-context` | 沿链载入（无 query，双区：资源面〔=「近期活跃」区〕+ 恒注入区） |
| 检索 | GET | `/memories/domains` | 沿链全部现有域名（评估提示词消费面：晋升命名对齐全集） |
| 原文·写入 | POST | `/verbatim/bulk` | 原文层批量追加（零 LLM 直存；seq 服务端续接，向量异步） |
| 原文·检索 | GET | `/verbatim/search` | 原文检索（读窗 = 服务端配置；scope 参数供 bench 显式选面） |
| 原文·时间序 | GET | `/verbatim/recent` | 读窗内最新 N 行升序拉取（会话回放序，注入面直用） |
| context 树 | POST | `/contexts` | 建环境帧（幂等） |
| 生命周期 | POST | `/lifecycle/promotion-scan` | session 层晋升候选扫描 |
| 生命周期 | POST | `/lifecycle/promote` | 晋升（克隆上行） |
| 生命周期 | POST | `/lifecycle/session-evaluated` | session 收尾评估打标 |
| 生命周期 | GET | `/lifecycle/unevaluated-sessions` | 未评估 session 清单（崩溃接力） |
| 定时任务 | GET | `/scheds` | 任务清单（`meta.schedule` 的 active 条目；status / name / type / context_id 过滤 + 分页） |
| 定时任务 | GET | `/sched-runs` | 执行历史分页（task 必填；started_at DESC） |
| 定时任务 | POST | `/sched-runs` | 写执行历史（宿主执行收尾；落行 + 滚动清理） |
| 定时任务 | POST | `/scheds/runtime` | 调度核运行时补丁（version CAS：next_fire / status 迁移 / 租约 / 计数 / events） |
| 流程资产 | POST | `/flows/runtime` | flow 运行结果回报（success / fallback → success_streak / fallback_count；candidate 连续成功 3 次升 stable） |
| 收尾事件队列 | POST | `/lifecycle/closeout-events` | 收尾事件入队（退出侧一发即走；同会话在飞去重，`event_id` 即回执） |
| 收尾事件队列 | GET | `/lifecycle/closeout-events/next` | 领走一条（FIFO + 租约；队空 204；可选分片——同 project 恒同片） |
| 收尾事件队列 | POST | `/lifecycle/closeout-events/{id}/done` | 落定（done / failed 终态；仅 claimed 态可落定） |
| 收尾事件队列 | GET | `/lifecycle/closeout-events/last-result` | 回放取走（take 语义一次一回放；done / failed 同取） |

另有运维端点 `GET /actuator/health`：UP 判定含数据库连通；outbox 积压（条目面 `pending` / `dead` 与原文层 `verbatim_pending` / `verbatim_dead` 计数）与 embedding 装配态（provider 与探活结果）经 details 暴露——outbox 组件恒 UP（积压是观测面非故障；死信是终态——条目面经同名 upsert 重新排队或 service 面重排、原文层经 service 面重排，均无 HTTP 端点）。

## 核心概念

**kind——记忆的四种形态**

- `is`：陈述性事实，内容就是 doc 本身，无 value。
- `defn`：技能体，value 是代码文本（语言无关，服务端只存取不校验，结构约束由写入方自负）。
- `funcall`：调用封装，value 同上；语义上是执行方「按名取代码体」的分发对象。
- `flow`：流程资产，value 是参数化后的流程 DSL 原文；由 flowcall 按名取全文执行（不进技能分发面）。

**原文层（verbatim，与上表条目类两类两物）**：对话原文直存行，独立表 `memories_verbatim`——user 轮原话与 assistant 轮 text 块正文按行落库，工具组走 meta 挂靠（零截断）。零 LLM（写入即落库，无蒸馏）；重时间不重相关（seq 时间序读面、TTL 自管），不进 activation 生命周期（无强化 / 衰减 / 晋升）。**读窗单源在服务端配置**（不走晋升）：写侧恒 session 层；读请求不传 scope（产品客户端的常态）按 `lmg.mem.verbatim.scope`（缺省 `auto`——session 锚 → 挂靠 project 子树，跨会话可见）裁决；显式 `scope` 参数留给 bench 选面，`lmg.mem.verbatim.scope-lock=true` 可整参关掉（传了也不起作用）——与条目面「沿链向上闭包」是两个方向。写口见 [`/verbatim/bulk`](#原文层verbatim)。

**context 树（环境帧）**：结构性单根 `/root`（迁移种子，layer=root）；layer 白名单缺省 `root / project / session`（可配）。子帧持 `parent_id` 成链。**作用域 = 沿链向上的闭包**：检索、载入、按名取回都从当前帧看到全部祖先帧的记忆，看不到兄弟分支。链上同名多条时**就近遮蔽**（离起点近者优先）。

**生命周期（activation）**：每条记忆有活跃度 `activation`（缺省 0.6）。search / get 的 body 面（非 is 自动路由与 facet=body）命中即强化 +δ（封顶 1.0）；后台 job 定期按层衰减；低于阈值的被 GC；defn / funcall 连续失败达阈值标 `deprecated`（读侧降权）。session 层高活跃记忆可晋升（克隆）到上层。

**条目状态**：`status` ∈ `active` / `destroyed`（销毁即软删 tombstone，见 destroy）；`archived` 是 schema 预留值，现无写入方。`deprecated` 不是状态——它是独立的 meta 标记（连败阈值 / 显式过时置位），作用于 active 行的读侧降权。

**鉴权**：缺省关（零配置直连）。设 `LMG_MEM_TOKEN` 后，除 `/actuator/health` 外一切端点须带 `Authorization: Bearer <同值>`，缺失 / 不符 401；未设时完全忽略 Authorization 头。

**错误协议**：统一错误体 `{error, dependents?}`（`dependents` 仅 destroy 被依赖阻塞时出现）——

| 状态码 | 语义 |
|---|---|
| 400 | 参数校验失败 |
| 401 | Bearer 缺失 / 不符（仅启用 token 时） |
| 403 | 访问策略拒绝写（销毁时命中行所在的 context 不可写）/ 治理策略拒绝 / root 层守卫（by-name destroy 名字活在 /root 活行时，root 全局层仅 admin 面可销毁）；REVIEW 裁决 = 动作挂起、入人工审核队列 |
| 404 | 不存在（或已销毁） |
| 409 | 冲突：版本乐观锁不符 / destroy 被依赖阻塞 / context 异形重建 |
| 429 | 频控超限（get 的 body 面） |

未知 `context_id` 一律 400（作**作用域 / 定位参数**：search、load-context、写入口、lifecycle 端点）。意外错误同样回统一 `{error}` 体（500；message 为异常摘要，堆栈只进服务日志）。

**审计**：`write / verbatim-write / search / load_context / destroy / promote / function_fetch` 全量留痕，成功与拒绝都记；检索事件只记范围（context_id）与数量（hits），不记 query 原文。审计行在业务事务之外即时提交——拒绝路径的留痕不随业务回滚被吞。审计行落 `audit_log` 表，当前无 HTTP 查询口——查审计直连数据库。

**中文与编码**：响应 Content-Type 恒带 `charset=UTF-8`。带中文的**写请求**体也须 UTF-8——PowerShell 5.1 的 `Invoke-RestMethod` 不显式给 `-ContentType "application/json; charset=utf-8"` 时按 ISO-8859-1 编码 body，汉字写入即坏且服务端无法修复。

## 快速上手

最小闭环（curl；示例内容用 ASCII 以便直接粘贴——含中文的请求体须 UTF-8、查询参数与 name 须 URL encode，见上「中文与编码」）：

```bash
# 1) 建环境帧（幂等：同形重复 POST 返回既有节点 200）
curl -s -X POST localhost:8080/contexts -H "Content-Type: application/json" \
  -d '{"context_id":"/proj/demo","parent_id":"/root","layer":"project","label":"demo"}'

# 2) 写一条事实（kind=is）
curl -s -X POST localhost:8080/memories/doc-save -H "Content-Type: application/json" \
  -d '{"context_id":"/proj/demo","doc":"deploy port is 8080"}'
#    → {"mem_id":"…","meta":{"version":1}}

# 3) 检索（作用域起点 = 帧 id；命中即强化；doc 超长会被截断，全文走 get）
curl -s "localhost:8080/memories/search?q=port&context_id=/proj/demo"
#    → {"results":[{ …mem_id / kind / doc / meta / evidence / matched… }],
#        "degraded":[],"domains":[]}

# 4) 统一取回（全文不截断；defn / funcall 会连 value 一并返回）
curl -s "localhost:8080/memories/get?mem_id=<第 2 步返回的 mem_id>"
```

## 记忆条目（/memories）

### 写入

三个写入端点共用一套 **upsert 语义**：

- 匿名（无 `name`）总是插入新行；有 `name` 时按 `(context_id, name)` 定位未销毁的同名行做更新。
- 乐观锁可选：`meta.version` 显式传且与当前值不符 → 409（当前值在错误 message 里：`version conflict: send meta.version=3 to update this memory`）；不传 = last-write-wins 直接覆盖（简单写入方零预检零重试）。
- 保留语义「**缺省即不动，显式提交才覆盖**」：请求不带 `value` / `doc` = 保留旧值；`meta` 是合并（旧 meta 打底、本次提交的 key 覆盖），未提交的 `links` / `keywords` / `trust` 等不会被无心抹掉。代价：meta key 只能覆盖值、无法显式删除。
- 服务端管理面 meta 键（`version` / `failed_count` / `deprecated` / `last_decay_ms` / `activation` / `promoted_from`）客户端透传一律剥离（透传即告警日志）。例外是 `approved`——**激活度的唯一合法提交口**：提交 `meta.approved=true`（布尔）→ 服务端置 activation 高起步 1.0 并落 `approved` 键（晋升 scan 的门槛豁免读它），重复提交幂等。
- 写主表与 outbox 索引事件同事务；向量异步生成（覆盖写会重新排队）。
- `value` 语言无关：服务端只存取不校验。新建 `defn` 必须带 value。

#### POST /memories/doc-save

写事实，`kind=is` 钉死在端点——请求面没有 kind / value 字段，技能体不可能经此口进入事实 doc。

请求：

| 字段 | 必填 | 说明 |
|---|---|---|
| `context_id` | ✓ | 目标环境帧（未知 400） |
| `doc` | ✓ | 事实内容 |
| `name` | | 缺省匿名插入 |
| `meta` | | 元数据（`meta.version` 兼作乐观锁） |

响应：`{ "mem_id": "...", "meta": { "version": 1 } }`

#### POST /memories/skill-save

写技能体。

请求：

| 字段 | 必填 | 说明 |
|---|---|---|
| `context_id` | ✓ | 目标环境帧（未知 400） |
| `value` | 新建 defn/flow 必填 | 技能体或流程 DSL 原文（语言无关）。funcall 新建可不带（占位待补——get body 面取到空串）；upsert 不带 = 保留旧 body |
| `name` | ✓ | 技能名（upsert 键） |
| `doc` | | 一句话描述（检索面） |
| `kind` | | `defn`（缺省）/ `funcall` / `flow` |
| `meta` | | 元数据 |

响应：`{ "mem_id": "...", "meta": { "version": 1 } }`

### 点取：get（唯一取回端点）

按 `mem_id` 或 `context_id + name` 取条目，三轴正交：**定位**（二选一）× **校验**（`kind`）× **取面**（`facet`）——三参互不越权。`facet` 缺省按实际 kind 自动路由（无需预知 kind）：

| facet | 出口面 | 计费 / 审计 |
|---|---|---|
| 缺省（auto，推荐）/ `body`（同义显式拼写） | is → doc 面；defn / funcall / flow → value 原文 | is 纯读；body 面命中强化 + 频控 + 按事件审计（defn·funcall → `function_fetch`；flow → `flow_full_injected`） |
| `doc` | doc 全文（响应无 `value` 键），任意 kind | 纯读：不强化、不审计、不限流 |

- `kind` 是校验轴（typed 探测）：与实际 kind 不符按未找到处理（404，message 带实际 kind 自明修法），404 前落 `function_fetch` miss 审计——「每次解析含 miss」的留痕契约；kind 在场的探测未找到同样留痕，kind 缺席的裸读未找到不审计（纯读口径）。
- 内核派发面用 typed 面：`facet=body&kind=defn`（funcall 执行链——funcall-kind 行是任务体 / 调用封装，value 非 `(defn ...)` 形态，错 kind 404 比送内核解析报错干净）；`facet=body&kind=flow`（flowcall 派发口）。
- 旧 `facet=defn` / `facet=flow` 派发闸已删（未知 facet 400，硬切无别名）——派发严格性归 `kind` 参数，取面只剩 doc / body。
- 定位单次：item 定位后 body 面按已定位行取 value，不沿链重走。
- `funcall` 无 value 返回空串（不猜语义）；不存在 / 已销毁 → 404。
- doc 永不截断（全文取回口——截断只在 search 命中行与 load-context 资源面行）。
- **频控**（防刷语义：本服务无调用方身份）：JVM 固定窗口全局计数，`rate-limit` 次 / `rate-window-ms`（0=关），超限 429。只计命中取值——校验 miss / 行消失的廉价拒绝不耗额度（探查性 miss 不吃光窗口），但 miss 照常审计。
- **审计**：body 面每次解析（含 miss / 拒绝）落一行 `function_fetch`（flow 取值为 `flow_full_injected`）；被限流调用不入表（应用日志 WARN 留痕）。

#### GET /memories/get

| 参数 | 必填 | 说明 |
|---|---|---|
| `mem_id` | 二选一 | 直取 |
| `context_id` + `name` | 二选一 | 按名取：沿链闭包就近遮蔽——doc 面（is 路由与 facet=doc）与 body 面（非 is 自动路由、facet=body 派发）一致，与 search / load-context / funcall 分发同作用域；仅命中 active 行（同名墓碑〔晋升退役 / 销毁残留〕跳过、继续沿链上溯，不遮蔽深层活行；`mem_id` 直取可定位 tombstone，管理面口径）；跨层按名取是常态（session 读 project / root 层条目）。`mem_id` 直取不走链（中文 name 须 URL encode） |
| `kind` | | 校验器：与实际 kind 不符按未找到处理（404，message 带实际 kind；404 前落 miss 审计） |
| `facet` | | 出口面 `doc` / `body`；缺省 = 按实际 kind 自动路由（`body` 与缺省同义）；未知值 400（旧 defn / flow 已删） |

响应：`{ "mem_id", "context_id", "kind", "name", "doc", "value"?, "status", "meta" }`（`value` 仅 body 面出现；meta 含 version 与行属层 `layer`——读面注入，与 search / load-context 命中同口径，客户端据此标 root 行只读；行脱离 context 树缺省不带）

### 销毁

#### POST /memories/destroy

```json
{ "mem_id": "..." }
```

`mem_id` 或 `context_id + name` 二选一定位；`mode` 缺省 `warn`，`force` 强制。

- **软销毁**：`status='destroyed'` + 删向量行 + outbox delete 事件，同事务；主数据保留可审计。
- **依赖反查**：仍有 active 记忆的 `meta.links` 引用本 id → 409 + `dependents` 列表；`mode: "force"` 越过（依赖方不动）。
- **治理钩子** `decideForget`：DENY → 403；REVIEW → 403 + 入人工审核队列（`force` 只越依赖反查、不越治理，审批也不被 force 放大）。
- **幂等**：重复销毁已销毁对象直接回成功。
- **按名路由**：沿祖先链（管理上限 project 层）上溯，仅 active 行停步命中——浅层墓碑（晋升退役的源行等）越过继续上溯，防「停在墓碑幂等假成功、链上活行够不着」；全链无活行但见过墓碑 → 幂等成功（回报最浅一条）。**root 守卫**：链上无活行时查 `/root` 同名行——活行 → 403（明确失败而非 404「未找到」，root 全局层只经 admin 面〔destroyApproved / by-id〕销毁，agent 链够不着）；root 只剩墓碑 → 幂等 destroyed（同链上墓碑口径）。
- **写权裁决**（访问策略扩展点 `AccessPolicy.checkWrite`，定位之后、治理钩子之前）：打在**命中行所在的 context** 上。按 id 定位的请求不一定带 `context_id`，按名定位的行可能在祖先层——拿请求里的 `context_id` 当裁决对象，会让「带一个自己可写的 context_id + 别处的 mem_id」或「从会话上溯到 project 层的同名行」越过授权。拒绝 → 403，行不动。单机版的缺省策略全放行（root 行按 id 仍可销毁，按名的 root 守卫照旧）；托管形态按 key 的 grant 裁决。
- **同名重建**：destroyed 是终态 tombstone——行保留供审计、永不复活、名字立即让出：同名 upsert = 新建新 mem_id；按名 destroy 取活跃行。
- **域清单清账**（同事务联动，存量面）：销毁带名字的行时，扫同 context 的域清单条目（is + `meta.cognitive=domain-summary`——域清单写形已退役，此联动只服务存量清单行的清账），剥除其中「- 名：一句话」行（全角冒号定界、名精确边界）；剥后头行计数重算 + outbox index 刷新；成员剥空 → 清单条目一并销毁（同三步软销毁）。无名行、清单条目自身（不自剥）、他层清单不触发。清账动作事务外补审计（`domain-scrub` 事件，hits=剥后剩余行数）。

响应：`{ "mem_id", "status", "dependents", "domain_scrubs" }`（`domain_scrubs` 元素 `{list_mem_id, list_name, action: line-removed|list-destroyed, remaining}`，无清单动作为空数组）

## 检索与载入

### GET /memories/search

| 参数 | 必填 | 缺省 | 说明 |
|---|---|---|---|
| `q` | ✓ | | 可重复 `?q=a&q=b`（多组同义 query，各自召回后按 mem 取最高分去重；单值含逗号按逗号拆分） |
| `context_id` | ✓ | | 作用域起点（沿链向上闭包；未知 400） |
| `kind` | | | 过滤（is / defn / funcall / flow） |
| `topk` | | 8 | 1~32 |
| `reinforce` | | true | false = 跳过命中强化——不改库状态的读（评测 / 诊断多轮对照不互相污染排序） |
| `min_score` | | 服务配置 | [0,1] 请求级覆盖准入门槛（评测 / 诊断；传 0 = 归因探针拿门槛前候选）。只动门槛：召回路 / 排序 / 强化不受影响 |
| `domains` | | 3 | 同源附带配额（0=关，见下） |

响应：

```json
{ "results": [ { "mem_id", "name", "kind", "doc", "meta", "evidence", "matched", "sig" } ],
  "degraded": [], "domains": [ { "domain", "items" } ] }
```

- `results` 白名单硬保证只有上述字段（meta 含注入的 version 与行属层 `layer`——客户端据此标 root 行只读；写入方自维护的其他自定义字段随 meta 透出）；value / 物理时间戳不出现。
- `sig`：defn 命中的调用签名串（「名(形参1, 形参2)」/ 无参裸名），服务端从 value 派生（不出 value 本身）——调用方注入面据此免取码就能看到 funcall 形参；非 defn / 派生不出省略（NON_NULL）。
- `evidence`（证据分）/ `matched`（词项命中数）：随命中常态外带的准入面读数——强弱命中可辨，调用方亦可本地复算门槛。
- `degraded`：本次降级了的向量路标记（`vector-embed` = 查询向量化失败 / `vector-sql` = 向量 SQL 失败）。降级不失败（向量路记 0 分不排除、全文 / name 路照常召回），但调用方能据此知道「这次没走全三路」——静默 0 分会伪装成「确实没有相关记忆」。空数组 = 三路齐走。
- `domains`：**同源附带块（读时现拼）**——命中条目 `meta.domain` 指向的域，沿链按域名**全等直查成员行**，读时拼出域全景：每行 = 「名：doc 首句截断」，成员序 `mem_id`。聚合无独立清单条目（域清单写形已退役；存量 `cognitive=domain-summary` 行不进任何召回路、预注入与附带成员面，GC 豁免保档）。纯呈现层：不参与准入、不触发强化、命中序去重（同域多命中一块）、已在命中列表的成员不重附（按 `mem_id`）、`superseded_by` 非空的替代旧值行不当成员、配额截断、无成员静默跳过。search 恒带该字段（`[]` = 无可附或 `domains=0`；`null` = 未附带，仅 `domains=0` 时——load-context 已无此字段）。
- 条目面 `clusters` 同团附带参数已退役（engram 原文直存的读面收敛到原文层 `/verbatim/search` 的 `clusters`，条目面不再承载）。

行为口径（检索旋钮全部可经 env 配置，见 README 配置表）：

- **三路召回**：向量（查询向量化 + halfvec 距离）/ 全文（pg_trgm 相似度与词项包含率取大；中文词面靠包含率——trgm 对 CJK 不生效）/ name 精确（`q == name` 区分大小写，**越过 min_score 直取前排**）。
- **融合**：`finalScore = 0.60×vectorSim + 0.15×fullText + 0.15×importance + 0.10×freshness`；importance = activation（生命周期维护），freshness 按层指数衰减（session 3 天 / project 30 / root 365）。
- **准入双条件**（满足其一）：证据分（vector+fulltext 加权）≥ `min_score`，或全文路词项命中数 ≥ 2（`min-matched-terms`）。importance / freshness 先验只排序不抬门槛。topk 截断。
- **多 query**：变体召回分按 `variant-factor`（0.9）折算，原问句 `q[0]` 保权——只动排序不动准入。
- **降权**：deprecated 记忆 finalScore × 0.5 + doc 尾缀「（可能失效）」；`meta.superseded_by` 非空 × 0.5（该键由调用方在泛化替代发生时写入——服务端只读不写）。
- **flow 资产收录**：flow 进三路召回（`kind` 过滤含 flow）——检索面即目录卡片面：meta 透传 `slots` / `skills` / `probe_first` / `flow_status` / `signature_hash` 等（渲染归调用方，DSL 全文只经 /get 的 flow 分支取）。运营下架（`meta.flow_status=deprecated`）全召回路退场（含 name 精确路）——下架即全读面退场，不占 top-N 席位。
- **doc 截断**：超长头尾截断——缺省 512 字符 = 首 382 + 省略号「……」（2 字符）+ 尾 128（尾长随 `doc-max-chars` 钳 max/4；护栏常写在 doc 尾部，故保尾）。按字符计（非字节）。打分 / 准入都在全文上进行；全文取回走 get（永不截断）。
- 向量路失败时 EmbeddingClient 先做 ≤ retries 次立即重试（仅瞬时类错），耗尽才整路降级；向量 SQL 走独立内层事务，失败不毒化全文 / name 路。

### GET /memories/domains

沿链全部现有域名的字典序清单——评估提示词的消费面（晋升定名时对齐全集，避免伞名与漂移命名）。

| 参数 | 必填 | 缺省 | 说明 |
|---|---|---|---|
| `context_id` | ✓ | | 作用域起点（沿链向上闭包；未知 400） |

响应：

```json
{ "domains": [ "远洋水文", "环礁勘察" ] }
```

- 域名来源：`meta.domain` 非空的 active 行；`superseded_by` 非空与域清单遗留行（`cognitive=domain-summary`）不贡献域名。
- 只读不强化；审计记 `domains`（成功 = 非空清单）。

### GET /memories/load-context

无 query——会话恢复 / 调 LLM 前「可用资源」预注入。响应**双区**（不相交按构造，无去重开销）：

```json
{ "results": [ ... ], "ambient": [ ... ] }
```

| 参数 | 必填 | 缺省 | 说明 |
|---|---|---|---|
| `context_id` | ✓ | | 沿链向上闭包 |
| `topk` | | 8 | 1~32，只截 `results` |
| `ambient_topk` | | 10 | 0~32，截 `ambient`（0 = 区关）；缺省走服务端配置 `ambient-topk`，请求可覆盖 |

- **`results` 资源面（注入面的「近期活跃」区）**：链上 defn / funcall 技能 + is@session 会话工作记忆，`topk` 截断。
- **`ambient` 恒注入区**：链上 is@**非 session** 层（project / root / 自定义稳定层）——「当前项目稳定约定与背景」；服务端 `ambient-topk`（缺省 10、**0 = 关**，env `LMG_MEM_SEARCH_AMBIENT_TOPK`，不得超过 `topk-max`）截断，请求 `ambient_topk` 可覆盖，溢出行不预注入、search 仍可达；deprecated / superseded 行**整区排除**（失效约定不注入，非降权）。
- **`ambient` 行 `doc` 给全文**：不做 search 那套头尾截断，也不加尾注。这一区放的是条款、规则、操作步骤，截掉中段剩下的往往没法用；要控制注入量就调区宽或精简条目内容（条数上限仍在）。
- **`ambient` 顺序不按热度**：所在层离根近的在前（root 最先），层内按创建先后，再按 `mem_id`。注入内容逐请求拼在提示词开头，顺序稳定才谈得上命中前缀缓存，已注入的条目也不会因为别的条目变热而换位或掉出去。代价：区满之后新建的条目排在最后、不被注入，要它生效得调大区宽或清理旧条目；root 层条目达到区宽时 project 层一条也不注入——往 root 存稳定约定多的部署，区宽要按 root 条目数留出余量。
- `results` 评分 = `(activation ?? 0.6) × freshness`（**乘法**——与 search 的加权融合是两个场景两套公式：有 query 的相关性排序 vs 无 query 的高活跃载入；两信号同 τ：持续在用的行 freshness≈1 即纯热度，久未触碰双重折损）。`ambient` 不评分。
- 链上**全部** active 行参与排序（无候选机制——预注入要的正是「都有哪些」）；`results` 的 tie-break 沿 search 元信息序，doc 截断同 search（`ambient` 行不截，见上）。
- **flow 整类排除**（与定时任务同谓词位）：资产不是事实——预注入是「可用资源」列举；flow 的召回入口在 search（目录卡片），消费在编排层注入面。
- 行形状同 search 白名单（`mem_id` / `name` / `kind` / `doc` / `meta` / `sig`），`evidence` / `matched` 恒缺省；旧响应的 `degraded` / `domains` 字段已删（search 独有面）。
- **强化分面**：`ambient` 入选行走注入档（+0.002、冷却 24h 幂等、**不前移 `updated_at`**）；`results` 行不强化（被动供给非使用信号）；审计记 `load_context`（数量 = 两区注入总量）。

## 原文层（/verbatim）

#### POST /verbatim/bulk

批量追加原文行（**零 LLM 直存**：写入即落库，无蒸馏 / 无评估）。全批一个事务——校验不过或并发撞 seq 唯一索引即整批拒绝（无部分成功），原文追加幂等重发即可。

```json
{
  "context_id": "/proj/demo/s1",
  "rows": [
    { "turn_role": "user",      "text": "帮我把周报的排版口径统一一下" },
    { "turn_role": "assistant", "text": "好的，先统一字号与列宽口径", "meta": { "engram": "g1" } },
    { "turn_role": "user",      "text": "回放补写行", "ts": 1234567890 }
  ]
}
```

| 字段 | 必填 | 缺省 | 说明 |
|---|---|---|---|
| `context_id` | ✓ | | 目标环境帧（未知 → 400；写侧常规为 session 层，跨会话读由 scope 选择承担） |
| `rows[].turn_role` | ✓ | | `user` / `assistant`（引擎式定义域：user 原话＋assistant text 块正文；工具组不占行） |
| `rows[].text` | ✓ | | 原文正文（空白拒；≤ 64000 字符） |
| `rows[].ts` | | 服务端时钟 | 行时刻（回放 / 补写对齐原会话时刻用） |
| `rows[].meta` | | `{}` | 原样存取——工具组挂靠、聚团团号（`engram`）等 |

- 每批 ≤ 500 行；`seq` 服务端在事务内以 max+1 续接（context 维持严格单调，请求面无 seq 字段）。
- 写主表与向量化事件（`verbatim_outbox`）同事务；向量异步生成（同条目面 outbox 纪律，独立队列）。
- 词面列（`search_terms` / `search_head`）由库端触发器维护，口径同条目面。
- 响应：`{ "written": 3, "vb_ids": ["…", "…", "…"] }`（行序 = 请求序）；审计记 `verbatim-write`（hits = 行数）。
- 原文死信重排无 HTTP 面（同条目面口径——管理操作不进公开 API）：原文行只增不改、无同名 upsert 恢复口，重排经 service 面（health 的 `verbatim_dead` > 0 即需介入）。

#### GET /verbatim/search

原文检索（单 query、scope 自选）。召回三路镜像条目面（向量 halfvec 表达式距离 / 词面 GIN contains / ASCII 补 trgm KNN），但**评分只认证据**：`score` 融合两路证据——缺省 weighted 加权和 `0.60×向量相似度 + 0.15×词面包含率`（词面是包含率信号、长行系统性偏高，按权重封顶、两路证据都进排序；形态与权重可配，`max` = 两路取优旧形态回拨位，见配置表 `LMG_MEM_VERBATIM_FUSION` 等）——无 activation / freshness 先验（原文无生命周期机器可查）；准入单条件 `score ≥ min_score`；并列时新行优先（ts 倒序）。

| 参数 | 必填 | 缺省 | 说明 |
|---|---|---|---|
| `q` | ✓ | | 查询文本（CJK 自动展开 bigram，同条目面口径） |
| `context_id` | ✓ | | 作用域起点（未知 → 400） |
| `scope` | | 配置值（缺省 `auto`） | 读窗：不传 → 服务端配置 `lmg.mem.verbatim.scope`（缺省 `auto`——锚是 session 层 → 挂靠 project 子树跨会话，锚的 layer/parent 是服务端自身数据；其余层 → 自身子树）；显式传 `self`（本会话）/ `descendants`（起点含全部子树）供 bench 选面；`lmg.mem.verbatim.scope-lock=true` 时参数整面失效（传了也不起作用、不校验）。产品注入面**从不传**——读窗单源在服务端，未来多租户细化改配置实现、客户端不动 |
| `topk` | | 8 | 1~32 |
| `min_score` | | 0.05 | 0~1（诊断 / 评测例外，同条目面语义） |
| `clusters` | | 0 | 同团附带配额，0~8；**缺省 0=关**（消费方显式开启） |

- **读不加热**：无命中强化（原文无 usage-driven 机器）——条目面 search 的 reinforce 在此不存在。
- **融合形态与 score 量程**：weighted（缺省）无满分形态——词面满分行 ≈ `fulltextWeight`（0.15），公式上限 = 两权重之和；`max` 形态词面满分行恒 1.0。拿 `score` 做绝对阈值筛选的调用方跨形态时须校准阈值。
- 命中行字段：`vb_id` / `context_id` / `seq` / `ts` / `turn_role` / `text` / `meta` / `score` / `matched`——**原文全文不截断**（注入预算归客户端管）。
- `degraded` 同条目面口径（`vector-embed` / `vector-sql`；降级不失败，词面路即时可见）。
- `clusters`：同团附带块——命中行 `meta.engram` 团号的同团原文行（纯直查零检索，纪律同条目面：命中序去重、已在命中列表的成员不重附、配额截断、成员序 = (context_id, seq)）；查无 `engram` 的库传配额也只得空块。
- 审计记 `verbatim-search`（hits = 命中数）。

#### GET /verbatim/recent

时间序读面：scope 内**最新 N 行、升序**返回（旧→新 = 会话回放序，注入面直用不再倒腾）。无 query 语义——不检索、不降级、无附带。

| 参数 | 必填 | 缺省 | 说明 |
|---|---|---|---|
| `context_id` | ✓ | | 作用域起点（未知 → 400） |
| `scope` | | 配置值（缺省 `auto`） | 同 search（不传 = 服务端配置窗，产品注入面用这个；审计锚 = 调用方报的锚） |
| `limit` | | 32 | 1~200（截最新 N，仍升序返回） |

- 命中行字段同 search，但 `score` / `matched` 恒缺省（NON_NULL 省略）、`degraded` 恒空数组、`clusters` 恒空表。
- 审计记 `verbatim-read`（hits = 返回行数）。

## context 树（/contexts）

#### POST /contexts

```json
{ "context_id": "/proj/demo", "parent_id": "/root", "layer": "project", "label": "演示项目" }
```

`context_id` / `parent_id` / `layer` 必填，`label` 可选。

- **幂等**：判等 = `parent_id + layer`——同形重建返回既有节点（200，不更新）；异形（同 id 不同 parent / layer）409。`label` 不判等（差异静默返回既有值），且建后**无更新口**——写错只能直连库改。
- **结构性单根**：`layer=root` 拒建（根是迁移种子，parent NULL 专属）；`parent_id` 必填且必须存在——API 造不出第二棵树；无重挂接口故环不可能。
- `layer` 白名单可配（缺省 `root,project,session`，开放枚举——新 layer 的门槛是配套生命周期策略）。
- `context_id` 无格式约束：任意非空字符串即节点 id（表主键、全局唯一）；`/proj/demo` 式分层路径是**惯例**不是校验。

响应：新建 201 / 幂等 200，`{ "context_id", "parent_id", "layer", "label", "created_at" }`（created_at 为 epoch 毫秒）。

## 生命周期与治理

记忆不写死——用进废退由后台 job + 治理钩子驱动（全部可在配置层关停）：

- **强化（分档，封顶 1.0）**：查询档 search 命中 +0.05（`updated_at` 前移）；取用档 get body 面 +0.10（`updated_at` 前移）；注入档 load-context 恒注入区成员 +0.002（冷却 24h、**不前移 `updated_at`**——被注入非被使用）；load-context 非恒注入区行与 get 的 doc 面不强化。
- **衰减**：定时 job（缺省每小时）逐 (layer,kind) 格 `activation × exp(-Δt/decayDays)`，增量衰减（强化前移基准、不重复复合）；范围按生效参数（层缺省 + kinds 覆盖格），exempt 格不衰减——缺省 root 整层 exempt、project（τ=180d）/ session（τ=3d）全类型参与；**flow 不衰减**（资产生命周期走自有键组，activation 是展示位）。
- **阈值 GC**：active 且 activation < `gc-threshold`（缺省 0.01）→ 依赖反查（有 active 依赖跳过）→ 策略裁决 → 销毁；**flow 不走此管线**。
- **flow candidate TTL GC**：flow 资产自动销毁的唯一通道——`flow_status=candidate` 且 `last_verified_at` 超过 `flow-candidate-ttl-ms`（缺省暂定 30 天）→ 同款销毁流程（依赖反查 + 策略裁决 + 三步销毁）；`stable` / `deprecated` 永不自动销毁（root 层另由缺省整层 exempt 不自动 GC）。
- **治理钩子 `LifecyclePolicy`**：三个裁决点（`decidePromotion` / `decideExpunge` / `decideForget`）。注册一个 Spring bean 即整体顶替缺省策略（无需改核心代码）——约束场景可禁止自动 GC 或遗忘；REVIEW 裁决 = 挂起入人工审核队列（批复经 service 面，无 HTTP 端点；队列与去重语义不变）。
- **Outbox 异步索引**：写路径主表落库即返回，向量化异步消费；失败指数退避（5/10/20/40/80s 封顶），连续失败达 `max-retries`（缺省 5）置死信终态（health 的 `dead` 计数即告警面；恢复口 = 同名 upsert 重新排队或 service 面重排，无 HTTP 端点）。
- **原文层 TTL（独立机器，不进上面的 activation 管线）**：`created_at` 距今超过 `lmg.mem.verbatim.ttl-ms`（缺省 30 天）即硬删（outbox 先清、行后删、向量级联）——独立调度（`lmg.mem.verbatim.gc-enabled` / `gc-interval-ms`，与条目面 sweep 互不绑）。锚 `created_at`（服务端写入口径）而非 `ts`：`ts` 客户端可带原会话时刻（回放 / 补写），锚它会让补写语料写入即过期。
- **分层参数不走 env**：各层 `decay-days` / `gc-threshold` / `max-failed-count` / `promotion-threshold` / `exempt`（及 `kinds` 按 kind 覆盖格）配在 `application.yml`（`lmg.mem.lifecycle.layers.*`），调整即改配置重启（顶层 job 开关、强化分档步长与注入档冷却仍是 env，见 README 配置表）。注入档另有冻结护栏：平衡值 δ×τ÷冷却 ≥ 0.6 启动即拒。

### /lifecycle 端点

#### POST /lifecycle/promotion-scan

session 层晋升候选扫描（会话收尾流第一步；未知 / 非 session 层 400）。

请求：`{ "context_id": "..." }`

响应：`{ "context_id", "layer", "threshold", "candidates": [ { "mem_id", "name", "kind", "doc", "activation", "meta" } ] }`

- 候选 = activation **严格大于**该层 `promotion-threshold`（session 层 0.7）的 active 行；`meta.approved=true`（布尔）豁免门槛（批准语义是人工已认可——衰减只影响排序，不把预批准条目无声挡在晋升通道外）。
- doc 全文不截断（供收尾批量评估）；评估性读取不强化（被列举非被使用）。

#### POST /lifecycle/promote

逐条**克隆**晋升（评估通过的子集批量提交）。

请求：`{ "mem_ids": [...], "target": "..."? }`（mem_ids 缺失 400、批内去重；`target` 未知 400——缺省 `/root/main` **不是迁移种子**（V1 只建 `/root`），全新库首次晋升前须先 POST /contexts 建好该帧，否则缺省调用即 400）

- 克隆语义：新 mem_id 新行（version=1）、activation 重置 0.6、剥生命周期字段与 `approved`（免评估使命在克隆落位时兑现，不放大成跨层永久豁免）、`meta.promoted_from` 记溯源、value 与自定义 meta 原样、outbox index 同事务；**晋升即逻辑销毁源行**（与克隆同事务：status 翻 destroyed + `meta.promoted_to` 墓碑溯源〔与新行 promoted_from 成环〕，并按 destroy 同口径删向量 / outbox delete；读面统一 active 过滤，源行销毁即全读面退场——同名活行+源行双显与双 forget 根治；克隆撞名回滚时源行不伤）。
- 幂等：源行已随晋升退役，再 promote 按 not active 跳过；目标层同名（未销毁行占名）跳过并在结果回报；无名 `is` 行无键可撞（无名源行同样退役）。
- 治理钩子 `decidePromotion`：DENY 跳过回报；REVIEW 入人工审核队列（未批准 = 不动作）。

响应：`{ "target", "results": [ { "mem_id", "name", "kind", "status", "new_mem_id"?, "reason"?, "review_id"? } ] }`（status：`promoted` / `skipped` / `review`；逐条审计 `promote`）

#### POST /lifecycle/session-evaluated

收尾「已评估」打标（崩溃接力判重）。请求：`{ "context_id": "..." }`（未知 400）。

幂等——重复打标不报错、时间不变；**0 候选的 session 也打**（评估完成 ≠ 必有晋升）。响应：`{ "context_id", "evaluated_at" }`（epoch 毫秒）。

#### GET /lifecycle/unevaluated-sessions?limit=20

遗留未评估 session：layer=session、有 active 记忆、未打标；`created_at` 升序（接力按时间先后），limit 1~100（缺省 20，越界 400）。行：`{ "context_id", "label", "created_at", "memories" }`

#### 收尾事件队列（/lifecycle/closeout-events）

会话收尾的**异步面**，与上面四个同步口互补：退出侧（exo 会话进程）**入队**一发即走，常驻 worker（daemon）**领走 → 消费 → 落定**，下会话启动时**回放取走**上次的收尾结果。事件挂在一个 session 层 context 上；`project_id` 由服务端派生（链上最近的 project 祖先，直挂 `/root` 的会话为 `null`），客户端不传。状态机 `pending → claimed → done | failed`，落 `closeout_event` 表；四口只记服务日志，不落审计。时间戳均为 epoch 毫秒。

##### POST /lifecycle/closeout-events

入队（退出侧收尾回调调用）。

```json
{ "context_id": "/proj/demo/s1", "payload": { "injected": [], "sessionWrites": null, "skillUse": null } }
```

| 字段 | 必填 | 说明 |
|---|---|---|
| `context_id` | ✓ | 须存在且为 session 层（与 promotion-scan 同口径——事件就是会话收尾）；缺失 / 未知 / 非 session 层均 400 |
| `payload` | | 客户端态快照，对服务端**不透明**（JSON 对象，存 JSONB——键序不保证；缺省 `{}`） |

响应（200）：`{ "event_id", "context_id", "project_id", "created_at" }`——`event_id` 即回执。

- 访问裁决按该 context 的写权限（与 session-evaluated 同口径）；下面三口不带 context 维度，不另设 scope 裁决。
- **在飞去重**：同一 context 已有 `pending` / `claimed` 事件时幂等命中——返回既有行的 `event_id` 与 `created_at`、不新建行（退出侧重入队、消费端重启重扫都不积压重复事件）；该事件落定后，同一会话的下一次收尾才新建。
- `payload` 的键是入队方与消费方之间的约定，服务端不校验：现行入队方（exo）带 `injected`（本会话注入过的条目回执）/ `sessionWrites`（会话内写入）/ `skillUse`（技能复用计数）三项，供 worker 还原入队时点的评估输入。

##### GET /lifecycle/closeout-events/next

领走一条可消费事件（worker 轮询口）。

| 参数 | 必填 | 缺省 | 说明 |
|---|---|---|---|
| `lease_ms` | | 600000 | 租约时长，1 ~ 3600000（1 毫秒 ~ 1 小时）；评估链是真 LLM 分钟级，故缺省 10 分钟 |
| `claimer` | | | 消费者标识（多实例排查面，原样落 `claimed_by`） |
| `shard_index` + `shard_count` | | 不传 = 全局 FIFO | 分片消费，两参须同传：只领片号等于 `shard_index` 的行（片数 1 ~ 1024，片号 `[0, shard_count)`） |

响应（200）：

```json
{ "event_id", "context_id", "project_id", "payload", "attempts", "claimed_at", "created_at" }
```

- **队空 204**：既无 `pending`、也无租约过期的 `claimed`。
- **FIFO + 租约**：按 `event_id`（入队序）领最早一条并置 `claimed`，租约内其他消费者领不到它；租约过期（`claimed_at` 早于「现在 − lease_ms」）的行回收重投——同一 `event_id` 再次可领，`attempts` 累加（首次为 1）。
- **多实例安全**：`FOR UPDATE SKIP LOCKED`，并发轮询不会双领同一条。
- **分片**：片号归属 = 服务端对 `project_id` 取哈希（`project_id` 为 `null` 的行按空串计），故**同一 project 恒落同一片**——N 个 worker 各领一片并行消费时同 project 的事件天然串行（收尾评估按 project 对齐域名，跨片并发会各起新名）；`shard_count=1&shard_index=0` 与不传等价。
- 租约越界、片数 / 片号越界、分片两参只传其一 → 400。

##### POST /lifecycle/closeout-events/{id}/done

落定（worker 消费完成后调用）。`{id}` = `event_id`，须为正整数（否则 400）。请求体可省：

```json
{ "failed": true, "result": { "error": "llm unavailable" } }
```

| 字段 | 必填 | 说明 |
|---|---|---|
| `failed` | | 仅布尔 `true` 生效 → 终态 `failed`（消费端异常）；缺省 / 其他值 → `done` |
| `result` | | 消费结果（JSON 对象，存 JSONB——键序不保证；缺省 `{}`），回放面取走 |

响应：200，无响应体。

- **仅 `claimed` 态可落定**，状态不符 400：对 `pending` 事件落定 = 未消费先结（消费端缺陷），对已落定事件重复落定 = 双消费信号——两种都该响、不吞。
- 落定即终态并记 `consumed_at`；终态事件等回放取走（见下）。
- `result` 的键是消费方与回放方的约定：现行 worker 成功落各处置计数（`promoted` / `reviewed` / `skipped` / `rejected` / `gated` / `domains`），失败落 `{ "error": "…" }`。重试不在此口表达——未达重试上限的失败不落定，等租约过期重投（`attempts` 累加）。
- **双状态对账**：事件落定只记录消费结果；「会话已评估」的真相仍是 session-evaluated 打标（worker 跑完晋升流后打），两者各记各的。

##### GET /lifecycle/closeout-events/last-result

回放取走（下会话启动时调用）。**take 语义**：返回未回放的终态事件，同时把它们标为已回放——每个事件只回放一次。

| 参数 | 必填 | 说明 |
|---|---|---|
| `project` | | 只取该 project 的事件；缺省 / 空白 = 不过滤（admin 面 / 单 project 部署） |

响应（200）：数组，按 `consumed_at` 升序（同毫秒按 `event_id`）——回放按完成先后播报；无可回放事件为 `[]`。

```json
[ { "event_id", "context_id", "project_id", "status", "result", "consumed_at", "created_at" } ]
```

- 取 `done` / `failed` 两种终态，**失败也取**（`status=failed` 的行 `result` 携错误摘要——如实播报）；`pending` / `claimed` 不取。
- `project_id` 为 `null` 的事件（直挂 `/root` 的会话）只在不过滤时取得到。

### service 面兜底口（无 HTTP 端点）

随 0.9.83 废弃端点移除，以下操作退出 HTTP 面，service 层保留为兜底口（部署形态 / 运维侧消费，不在本 API 参考的契约内）：REVIEW 挂起行的批复（approve / reject——队列与去重语义不变）、索引死信重排（条目面 / 原文层）、显式过时（deprecated 标记）、技能失败上报、按上下文浏览（list）与依赖边查询（links）、批量写（batch）。













