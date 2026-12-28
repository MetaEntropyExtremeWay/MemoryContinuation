# lmg-mem 配置总参考

全部配置环境变量的总参考。常用场景（指向已有数据库、接入真模型 embedding、开启鉴权、运行测试）的速配见 [README](../README.md)「常用配置」。

**加载口径**：`application.yml` 中以 `${VAR:缺省}` 占位——env 未设即走缺省，全部可缺省运行。`scripts\env.ps1` 会自动加载仓库根 `.env`（回显只打名字不打印值）；**不经该脚本直跑 `java -jar` 时 `.env` 不会被读**，变量须自设进 shell 环境（或由交付形态的拉起方注入）。

## 数据库与服务

| 变量 | 缺省 | 说明 |
|---|---|---|
| `LMG_MEM_DB_URL` | `jdbc:postgresql://127.0.0.1:5433/lmg_mem` | JDBC 数据源整串；指向已有 PG 见 README「常用配置 · 指向已有数据库」三前提 |
| `LMG_MEM_DB_USER` / `LMG_MEM_DB_PASSWORD` | `lmg` / `lmg` | 应用账号；须为目标库 owner（PG 15+ public schema 收紧） |
| `LMG_MEM_PORT` | `8080` | HTTP 端口 |
| `SERVER_ADDRESS` | 未设 = `0.0.0.0` | HTTP 绑定地址（Spring Boot 标准变量，非本服务自定义）。缺省监听所有网卡——自托管单用户形态；仅本机访问可设 `127.0.0.1`，配合 `LMG_MEM_TOKEN` 收紧暴露面 |
| `LMG_MEM_TOKEN` | 空（关） | Bearer 鉴权共享密钥；设后除 `/actuator/health` 外全端点生效，401 拒缺失 / 不符 |
| `LMG_MEM_LOG_FILE` | `logs/lmg-mem.log` | 文件日志路径（相对 CWD），单一真实来源；单文件 10MB、保留 7 个、总量上限 70MB |

## 向量化（embedding）

| 变量 | 缺省 | 说明 |
|---|---|---|
| `LMG_MEM_EMBED_PROVIDER` | `stub` | `stub` = 确定性哈希向量（离线可用，无语义召回）；`openai` = OpenAI 兼容 `/embeddings` 真实现 |
| `LMG_MEM_EMBED_BASE_URL` / `_API_KEY` / `_MODEL` | 空 | openai 模式三件套；任一缺失时启动即回落 stub（见 `REQUIRED`） |
| `LMG_MEM_EMBED_RETRIES` | `1` | 客户端快速重试（首次之外的额外次数，0 = 关）：仅瞬时类错（连接 / 读超时、5xx、429）立即重试，4xx / 形状错照抛 |
| `LMG_MEM_EMBED_TIMEOUT_MS` | `5000` | 单次 HTTP 超时（连接 / 读同值） |
| `LMG_MEM_EMBED_REQUIRED` | `false` | 语义盲防线：`true` 时 stub 拒启、openai 启动探活失败拒启。评测 / 生产 ingest 前置 |

真模型接入步骤与 SiliconFlow 示例见 README「常用配置 · 接入真模型 embedding」；探活结果与当前 provider 见 `/actuator/health` 的 `embed` 组件。维度由表锁 2560（换维度 = schema 变更，当前未提供）。

**超时链排序**：`TIMEOUT_MS × (1 + RETRIES)` 须小于调用方客户端的 HTTP 超时——慢端点下调用方拿到的是降级结果（向量路 0 分、检索降级可见）而不是客户端先断报「服务不可达」。云端点间歇抖动（超时 / 5xx）不升格 outbox 退避周期：该条记忆跳过向量索引（检索降级为纯词面），不重试堆积。

## 异步索引 worker

| 变量 | 缺省 | 说明 |
|---|---|---|
| `LMG_MEM_WORKER_ENABLED` | `true` | 消费 outbox pending 事件的异步索引；关 = 写路径立即可用但向量路空 |
| `LMG_MEM_WORKER_INTERVAL_MS` | `1000` | 扫描间隔 |
| `LMG_MEM_WORKER_BATCH` | `32` | 单批事件数 |
| `LMG_MEM_WORKER_CONCURRENCY` | `1` | 批内并行度（embed 为 IO 密集，串行约 ~3 ops/s 是灌库瓶颈）；事件事务内含 embed 调用即占连接，**须 < 数据源连接池上限**（Hikari 缺省 10） |
| `LMG_MEM_WORKER_BACKOFF_BASE_MS` | `5000` | 失败退避基数，左移已试次数 - 1（5s / 10s / 20s / …） |
| `LMG_MEM_WORKER_MAX_RETRIES` | `5` | 达上限置 dead（终态）+ ERROR 告警；service 面人工重排（无 HTTP 端点） |

## 检索调参（search）

| 变量 | 缺省 | 说明 |
|---|---|---|
| `LMG_MEM_SEARCH_WEIGHT_VECTOR` / `_FULLTEXT` / `_IMPORTANCE` / `_FRESHNESS` | `0.60` / `0.15` / `0.15` / `0.10` | 融合权重 vector / fulltext / importance / freshness（finalScore = Σ w×信号），变量与缺省值按序对应 |
| `LMG_MEM_SEARCH_TOPK_DEFAULT` / `_MAX` | `8` / `32` | 默认与最大返回条数（load-context 时只截 results 区） |
| `LMG_MEM_SEARCH_AMBIENT_TOPK` | `10` | load-context 恒注入区预算（is@非 session 层）——服务端缺省，请求 `ambient_topk` 可覆盖（0 = 区关；负值回落缺省；不得超过 `TOPK_MAX`，超过启动即拒）；按层序（root 在前）、层内创建先后取前 N 条，不按热度；root 层条目达到区宽时 project 层一条不注入，往 root 存稳定约定多的部署按 root 条目数留余量；溢出行不预注入、search 仍可达 |
| `LMG_MEM_SEARCH_CANDIDATE_MULTIPLIER` | `4` | 每路候选数 = topk × 此倍数（三路各自 SQL top-N 后 Java 融合） |
| `LMG_MEM_SEARCH_MIN_SCORE` | `0.05` | 非 name 精确项的最低证据分（vector+fulltext 加权）；importance / freshness 先验只排序不抬门槛 |
| `LMG_MEM_SEARCH_MIN_MATCHED_TERMS` | `2` | 准入第二条件（与 MIN_SCORE 满足其一即入围）：全文路词项命中数 ≥ 此值；冷启动部分交叠不断档 |
| `LMG_MEM_SEARCH_DOC_MAX_CHARS` | `512` | 响应 doc 截断长度（Token 预算），作用于 search 命中行与 load-context 资源面行；load-context 恒注入区行不截（全文进注入，量靠 `AMBIENT_TOPK` 控制）；截断只在呈现层、打分在全文，全文走 `get` |
| `LMG_MEM_SEARCH_VARIANT_FACTOR` | `0.9` | search 可带多 query 变体（端点细节见 api.md）：变体召回 total 按此折算后与 q[0]（原问句）取最大，保原问句权重；只动排序不动准入；1 = 关 |
| `LMG_MEM_SEARCH_DEPRECATED_FACTOR` / `_SUPERSEDED_FACTOR` | `0.5` / `0.5` | deprecated（失败计数终态）与 superseded（旧值已被替代）降权系数，finalScore 与 load-context 评分同乘；1 = 不降权 |
| `LMG_MEM_SEARCH_DEPRECATED_SUFFIX` | `（可能失效）` | deprecated 记忆 doc 尾缀标注（仅呈现层） |
| `LMG_MEM_SEARCH_DECAY_SESSION` / `_PROJECT` / `_ROOT` / `_DEFAULT` | `3` / `180` / `365` / `30` | freshness 衰减天数，按记忆直属 context 的 layer；default 兜底未知 layer。project 180 与 lifecycle 层参数同口径 |

## 频控与 context

| 变量 | 缺省 | 说明 |
|---|---|---|
| `LMG_MEM_FUNCTION_RATE_LIMIT` | `600` | `get` body 面（defn/funcall 路由与 facet=defn/flow）频控（全局固定窗口，只计命中解析——miss / 非 kind 廉价拒绝不耗额度）；0 = 关 |
| `LMG_MEM_FUNCTION_RATE_WINDOW_MS` | `60000` | 频控窗口长度（可配短至亚秒，纯为测试翻滚验证） |
| `LMG_MEM_CONTEXTS_LAYERS` | `root,project,session` | 可建 layer 白名单（开放枚举：新 layer 须配套生命周期策略，先经配置准入；root 在白名单内但创建侧拒建——根是种子节点） |

## 生命周期（lifecycle）

| 变量 | 缺省 | 说明 |
|---|---|---|
| `LMG_MEM_LIFECYCLE_ENABLED` | `true` | activation 衰减 + 阈值 GC 调度开关；关 = 配置即断路器（强化 / 失败上报不受影响，仅 sweep 调度停） |
| `LMG_MEM_LIFECYCLE_INTERVAL_MS` | `3600000` | sweep 间隔 |
| `LMG_MEM_LIFECYCLE_INITIAL_DELAY_MS` | `60000` | 首次 sweep 延迟 |
| `LMG_MEM_LIFECYCLE_REINFORCE_DELTA` | `0.05` | 查询档强化步长（search 命中 +δ 封顶 1.0；load-context 预注入与 get 的 doc 面不强化） |
| `LMG_MEM_LIFECYCLE_BODY_REINFORCE_DELTA` | `0.10` | 取用档强化步长（/memories/get body 面取 value 即执行——信号强于查询命中） |
| `LMG_MEM_LIFECYCLE_INJECT_REINFORCE_DELTA` | `0.002` | 注入档强化步长（load-context 恒注入区成员限定；被注入非被使用，弱档且不 bump updated_at）。平衡值 δ×τ÷冷却 必须 < 0.6（晋升重置值，超过则恒注入区冻结无换血），违反启动即拒 |
| `LMG_MEM_LIFECYCLE_AMBIENT_REINFORCE_COOLDOWN_MS` | `86400000` | 注入档冷却：同一行两次注入强化最小间隔（缺省 24h、下限 1h 拒启——多个消费口的注入频率不可绕开护栏分母） |
| `LMG_MEM_LIFECYCLE_FLOW_CANDIDATE_TTL_MS` | `2592000000` | flow candidate 自动销毁 TTL（`last_verified_at` 超过即入 GC 候选；stable / deprecated 不自动销毁）。暂定 30 天，正式定值随运营步呈报 |

按层参数（`lmg.mem.lifecycle.layers.*`：decay-days / gc-threshold / max-failed-count / promotion-threshold / exempt，另有 `kinds` 按 kind 覆盖格——覆盖格 null 字段沿用层缺省）是 application.yml 里的字面量 map、无 env 占位——调整直接编辑 `lmg-mem-app/src/main/resources/application.yml`（或以 Spring 标准覆盖面注入同路径属性）。exempt = 该格不衰减不自动 GC（遗忘权 destroy / 人工清理 / flow candidate TTL / 任务 deadline 等显式死亡通道不受限）。缺省值：

| layer | decay-days | gc-threshold | max-failed | exempt | promotion-threshold |
|---|---|---|---|---|---|
| session | 3 | 0.01 | 3 | — | 0.7 |
| project | 180 | 0.01 | 5 | — | 0.8 |
| root | 365 | 0.01 | 5 | true | — |
| default | 30 | 0.01 | 3 | — | 0.8 |

τ 语义：不用 τ 天剩 37%；GC horizon ≈ 4.09×τ（project 180d → 约 2 年、session 3d → 约 12 天）。project 180d 与 search freshness `DECAY_PROJECT` 同口径。恢复某格结构性永存走 kinds 覆盖（如 `project.kinds.defn.exempt: true`）。

search 侧的 `DECAY_*`（freshness 排序用）与本节 decay-days（activation 衰减用）同口径、分开配置。

## 定时任务（sched）

| 变量 | 缺省 | 说明 |
|---|---|---|
| `LMG_MEM_SCHEDULE_RUNS_RETENTION` | `200` | 每任务执行历史滚动保留条数（run 行写入时顺带清理超额旧行） |
| `LMG_MEM_SCHEDULE_EVENTS_RETENTION` | `50` | 任务 `meta.events` 滚动事件保留条数（配置键 `lmg.mem.schedule.events-retention`；调度核运行时补丁追加时截尾） |

## 原文层（verbatim）

| 变量 | 缺省 | 说明 |
|---|---|---|
| `LMG_MEM_VERBATIM_SCOPE` | `auto` | 读窗单源：读请求不传 `scope` 参数（产品客户端的常态）与参数被锁时的生效窗。`self` 本会话 / `descendants` 子树 / `auto` 按锚层定（session 锚 → 挂靠 project 子树跨会话，其余层 → 自身子树）。非法值启动即拒 |
| `LMG_MEM_VERBATIM_SCOPE_LOCK` | `false` | 关掉请求级 `scope` 参数：`true` 后谁传什么值都不起作用（不生效、不校验），一律按 `SCOPE` 配置走——服务端对读窗的唯一裁决权，针对 bench 等显式选面调用方 |
| `LMG_MEM_VERBATIM_GC_ENABLED` | `true` | TTL 清扫调度开关（关 = 配置即断路器；写入 / 检索不受影响） |
| `LMG_MEM_VERBATIM_GC_INTERVAL_MS` | `3600000` | 清扫轮询间隔 |
| `LMG_MEM_VERBATIM_GC_INITIAL_DELAY_MS` | `60000` | 首轮清扫延迟（避开启动高峰） |
| `LMG_MEM_VERBATIM_TTL_MS` | `2592000000` | 过期阈值：`created_at` 距今超过即硬删（30 天）。锚 `created_at`（服务端写入口径）而非 `ts`——`ts` 可带原会话时刻（回放 / 补写） |
| `LMG_MEM_VERBATIM_FUSION` | `weighted` | 检索评分融合形态：`weighted`（缺省）= `VECTOR_WEIGHT`×向量相似度 + `FULLTEXT_WEIGHT`×词面包含率——词面是包含率信号、长行对常见词项系统性高命中，两路取优会被单一强路独占排序；`max` = 两路取优（旧形态回拨位，单一强路即成立）。非法值启动即拒 |
| `LMG_MEM_VERBATIM_VECTOR_WEIGHT` | `0.60` | weighted 形态向量路权重（缺省同条目面起步值）；max 形态不消费，域 [0,1] 照校验 |
| `LMG_MEM_VERBATIM_FULLTEXT_WEIGHT` | `0.15` | weighted 形态词面路权重——词面按权重封顶、两路证据都进排序；max 形态不消费 |

## 便携 PG 首启引导（交付形态）

随包分发的便携 PG 引导（交付包运行时用；克隆源码跑 `java -jar` 不需要）：

| 变量 | 缺省 | 说明 |
|---|---|---|
| `LMG_MEM_PG_DIR` | 空（整体跳过） | 便携 PG 根（含 `bin/`）；设置后启动期自动 initdb / 起库 / 建库 |
| `LMG_MEM_PG_DATA` | `<pgDir>/../data` | 数据目录；不存在即视为首次启动 |
| `LMG_MEM_PG_PORT` | `5433` | 引导起的 PG 端口 |
| `LMG_MEM_DB_NAME` | `lmg_mem` | 引导建的库名 |

构建交付包（jpackage app-image + 便携 PG）的入口与前提见 README「打包与交付」。

## 测试专用

| 变量 | 缺省 | 说明 |
|---|---|---|
| `LMG_MEM_TEST_PG_BIN` | `dev\pg\pgsql\bin`（路径 B 布局） | `mvn test` 自建私有实例所用的 PG 二进制目录（服务端须含 pgvector）；设为任一含 pgvector 的 PG 安装 `bin/` 即可解锁 Docker / 自装布局。详见 README「常用配置 · 运行测试」 |
