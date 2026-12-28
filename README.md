# lmg-mem — LMG 记忆体服务

> 本服务独立自足：唯一外部依赖是 PostgreSQL，不依赖其他组件即可运行。克隆源码的运行口径是 `java -jar`（见「快速开始」）；`lmg-mem.exe`（jpackage 打的自包含应用镜像）是打包产物（见「打包与交付」）。

为自编程型 agent（LLM 自生成代码、执行、结果即答案）提供外挂记忆的独立服务，管理四类记忆——陈述 `is` / 技能 `defn` / 调用封装 `funcall` / 流程资产 `flow`。本仓库是记忆体服务的**开源版**：自托管、单用户直连、鉴权缺省关（可选开 Bearer token）。

完整 API 参考见 [docs/api.md](docs/api.md)（24 端点，逐端点参数与响应形状）；架构设计见 [docs/design.md](docs/design.md)；全部配置变量见 [docs/config.md](docs/config.md)。

## 功能总览

- **四类记忆**：事实（is）、技能体（defn / funcall，value 语言无关）与流程资产（flow）分口写入；统一取回口 `get` 按 kind 自动路由，调用方无需预知类型。
- **混合检索 search**：向量 + 全文 + name 精确三路召回加权融合，证据分 / 词项命中两条件取其一的准入；中文词面靠词项命中计数（trgm 三元组只认拉丁字符、对 CJK 盲）；向量路故障**降级可见**不 500。
- **环境帧作用域**：结构性单根 context 树（root / project / session 分层），检索与载入沿链向上闭包，链上同名就近遮蔽。
- **生命周期**：命中强化、定时增量衰减、阈值 GC、失败计数 deprecated、session → 上层晋升（克隆 + 溯源 + 会话收尾流）。
- **治理**：`LifecyclePolicy` 钩子注册 Spring bean 即整体顶替缺省策略（约束场景可禁自动 GC / 遗忘）；REVIEW 裁决入人工审核队列（批复经 service 面）。
- **可靠性**：outbox 异步索引（指数退避 + 死信终态 + 重排口）；审计全量（成功与拒绝都留痕，检索只记范围与数量不记原文）。

## 快速开始

三条路径任选其一，完成后得到行为一致的环境（HTTP 8080、表结构首启自动建、embedding 缺省 stub；PG 端口路径 A/B 为 5433、路径 C 为 5432）：

- **路径 A（Docker）**：最快，一条命令起库，Win / mac / Linux 通用；
- **路径 B（Windows）**：本机自建 PG（免安装器、免管理员权限），配齐测试与启停脚本；
- **路径 C（Linux / macOS）**：用发行版 PG，无需 Docker。

背景一词：**pgvector** 是 PostgreSQL 的向量检索扩展，本服务检索的向量路依赖它——路径 A 的 Docker 镜像自带，路径 B/C 需要你把它装进 PG。

公共依赖：JDK 21+ 与 Maven 3.6+（在 `PATH` 或 `JAVA_HOME` 中即可）。Windows 从零安装：

```powershell
winget install EclipseAdoptium.Temurin.21.JDK
winget install Apache.Maven      # portable 包，装完重开终端使 PATH 生效；或从 maven.apache.org 手动解压
```

非 Windows 从 [Adoptium](https://adoptium.net) / [maven.apache.org](https://maven.apache.org/download.cgi) 安装，或用发行版包管理器。

### 路径 A：Docker

```powershell
winget install Docker.DockerDesktop    # 已有 Docker 跳过；macOS：brew install --cask docker
git clone <本仓库地址> && cd lmg-mem
docker compose up -d                   # pgvector 官方镜像：127.0.0.1:5433，库 lmg_mem / 账号 lmg·lmg
                                       # 与应用缺省一致，零 env 配置
mvn package -DskipTests                # Docker 起库跑不了测试，原因与解锁方式见「常用配置 · 运行测试」
java -jar lmg-mem-app/target/lmg-mem-<版本>.jar    # <版本> 见 pom.xml 或 ls lmg-mem-app/target；首启 Flyway 自动建表
```

注意：`scripts\services.ps1 app start` 的预检只认仓库内便携 PG 形态（`dev\pgdata`，路径 B），Docker 起库的环境直接用上面的 `java -jar`。

### 路径 B：手动部署（Windows）

本机自建 PG：下载约 320MB 的二进制 zip + 编译一次 pgvector（Windows 没有官方 pgvector 安装包，须 MSVC 自编译，一次性动作），配齐后测试与启停脚本全部可用。

1. **PG 17 二进制**：从 [EnterpriseDB 的 PostgreSQL binaries 页](https://www.enterprisedb.com/download-postgresql-binaries) 下载 17.x **Windows x64 binaries zip**（页面上无须运行安装器的那一栏；免安装器、免管理员权限），解压到 `dev\pg\` —— zip 根目录就是 `pgsql`，解压后即 `dev\pg\pgsql\`。
2. **编译 pgvector 进上述 PG**：
   - 装 VS Build Tools（含 C++ 工作负载）：
     `winget install --id Microsoft.VisualStudio.2022.BuildTools -e --override "--wait --passive --add Microsoft.VisualStudio.Workload.VCTools --includeRecommended"`
   - 取源码并编译安装（产物：`vector.dll` → `pgsql\lib`，control + sql → `pgsql\share\extension`）。**在仓库根目录执行**；`vcvars64.bat` 是把 MSVC 编译环境灌进当前 cmd 的脚本，winget 缺省装在 `C:\Program Files\Microsoft Visual Studio\2022\BuildTools\VC\Auxiliary\Build\`（装到其他盘的按实际路径）；仓库路径含空格时须自行给 PGROOT 加引号，建议路径不含空格：
     ```powershell
     git clone https://github.com/pgvector/pgvector.git dev\pgvector
     # 典型示例（按实际路径替换两处占位）：
     cmd /S /c "`"C:\Program Files\Microsoft Visual Studio\2022\BuildTools\VC\Auxiliary\Build\vcvars64.bat`" && cd /d D:\path\to\lmg-mem\dev\pgvector && nmake /f Makefile.win PGROOT=D:\path\to\lmg-mem\dev\pg\pgsql install"
     ```
3. **起库、构建、运行**：
   ```powershell
   . .\scripts\env.ps1               # 每个新终端先跑一次：定位 JDK 21+ 与 Maven、加载 .env
                                    # 开头「. 」是 dot-source 操作符、非路径；机器路径特殊时可自建
                                    # scripts\env.local.ps1 覆盖自动定位（该文件不入库）；
                                    # 跳过则依赖 PATH 里已有的 JDK / Maven（须 21+，否则 enforcer 报错）
   .\scripts\services.ps1 db init    # 幂等：initdb + 起库 + 建库（127.0.0.1:5433/lmg_mem，trust 认证）
                                    # db start / stop / status 同入口
   mvn package                       # 构建并跑全量测试（自动拉起 5436 私有实例，见「常用配置 · 运行测试」）
   .\scripts\services.ps1 app start  # 幂等启停：接管 8080 旧实例 + 永远拿 lmg-mem-app/target/ 最新 jar
                                    # （脚本启动时的推断：.env 有 embed 凭据即 openai、无则警告回落
                                    #  stub；-StubEmbed 显式降级；.env 写 PROVIDER 则以其为准。
                                    #  应用本身的缺省是 stub，见 docs/config.md）
                                    # stop / restart / status 同入口
   # http://127.0.0.1:8080/actuator/health
   ```
4. 一键验收：`.\scripts\verify-mem.ps1`（构建【含测试】→ 起服 → health + 库表断言 → 收摊）。

### 路径 C：手动部署（Linux / macOS）

用发行版 PG，无需 Docker。

1. **PG 17 + pgvector**（Debian / Ubuntu 先加 [PGDG 源](https://wiki.postgresql.org/wiki/Apt)）：
   ```bash
   sudo apt install postgresql-17 postgresql-17-pgvector                    # Debian / Ubuntu
   brew install postgresql@17 pgvector && brew services start postgresql@17 # macOS
   ```
2. **建号、设密码、建库**（应用账号建成超级用户是开发机最省事的一档；最小权限口径见「常用配置 · 指向已有数据库」）。JDBC 走 TCP，密码必须设——Linux 发行版缺省 `scram-sha-256` 认证，无密码角色连不上：
   ```bash
   # Linux（超级用户是 postgres 系统账号）：
   sudo -u postgres createuser -s lmg
   sudo -u postgres psql -c "ALTER USER lmg PASSWORD 'lmg';"
   sudo -u postgres createdb -O lmg lmg_mem
   # macOS（Homebrew 的 PG 超级用户就是当前用户，没有 postgres 系统账号；
   #  postgresql@17 是 keg-only，命令在 /opt/homebrew/opt/postgresql@17/bin 下）：
   createuser -s lmg
   psql postgres -c "ALTER USER lmg PASSWORD 'lmg';"
   createdb -O lmg lmg_mem
   ```
3. **指向它并运行**（发行版 PG 缺省端口 5432）：
   ```bash
   export LMG_MEM_DB_URL=jdbc:postgresql://127.0.0.1:5432/lmg_mem
   export LMG_MEM_DB_USER=lmg LMG_MEM_DB_PASSWORD=lmg
   mvn package -DskipTests
   java -jar lmg-mem-app/target/lmg-mem-<版本>.jar
   ```

表结构仍由 Flyway 首启自动建（空库即可，含 `CREATE EXTENSION`）。

### 冒烟验证（任一路径跑通后）

```bash
curl -s http://127.0.0.1:8080/actuator/health     # {"status":"UP",...}
```

然后按 [docs/api.md](docs/api.md)「快速上手」的 4 条 curl 过一遍最小闭环（建帧 → 写入 → 检索 → 取回；PowerShell 下用 `curl.exe`，中文与编码注意见该节）。

## API

共 24 个端点 + 健康检查。完整参考（参数、响应形状、行为要点）见 **[docs/api.md](docs/api.md)**：

- **记忆条目 `/memories`**：写入（`doc-save` / `skill-save`）、点取（`get`——唯一取回端点，facet 钉出口面）、销毁（`destroy`）
- **检索与载入**：`search`（带 query 的三路召回）/ `domains`（沿链全部现有域名）/ `load-context`（无 query 的预注入：近期活跃资源 + 恒注入区〔当前项目稳定约定与背景，按层序与创建先后，全文〕）
- **原文层 `/verbatim`**：`bulk`（零 LLM 直存）/ `search`（scope 自选检索）/ `recent`（时间序拉取）——跨会话可见性走读时 scope 选择，不走晋升
- **context 树 `/contexts`**：建帧（幂等）
- **生命周期与治理**：`/lifecycle`（晋升收尾流，4 个端点）、收尾事件队列 `/lifecycle/closeout-events`（4 个端点）；审核批复与死信重排走 service 面，无 HTTP 端点
- **定时任务与流程资产**：`/scheds`（任务清单）/ `/sched-runs`（执行历史）/ `/scheds/runtime`（调度核运行时补丁）/ `/flows/runtime`（flow 运行结果回报）

取回口 `get` 的 facet 怎么选：

| facet | 出口面 | kind 闸 | 计费 / 审计 |
|---|---|---|---|
| 缺省（auto，推荐） | 按实际 kind 自动路由 | is→doc；defn·funcall·flow→value | body 面强化 + 频控 + 审计 |
| `doc` | doc 全文（无 value 键） | 任意 kind | 纯读：不强化不审计不限流 |
| `defn` | value 原文 | 仅 defn | 强化 + `function_fetch` + 频控 |
| `flow` | value 原文 | 仅 flow | 强化 + `flow_full_injected` + 频控 |

统一错误体 `{error, dependents?}`（400 校验 / 401 鉴权 / 403 治理 / 404 不存在 / 409 冲突 / 429 频控）；kind 四值、context 作用域、生命周期等核心概念见 api.md 开头。

## 常用配置

按场景给常用项；**全部变量（检索调参、Worker、生命周期、便携 PG 引导等）的总参考见 [docs/config.md](docs/config.md)**。

### 指向已有数据库

不想新起 PG、复用现成实例（含 DBA 管理的库）时：**空库即可**，表由 Flyway 首启自动建，但三个前提缺一不可：

1. 服务端装好 `pgvector`（≥ 0.7——用到其 halfvec 半精度向量类型：向量列 2560 维超出 HNSW 索引 2000 维上限，靠 halfvec 表达式索引承载；非 PG 自带）与 `pg_trgm`（随 PG contrib 自带）的二进制（基于 PG 17 验证）；
2. 应用账号（缺省 `lmg`）须为该库 **owner**——PG 15+ 起 public schema 建表权收紧，仅授连接权限不够；
3. 首启迁移会执行 `CREATE EXTENSION vector`，而 pgvector **不是 trusted 扩展**（trusted = PG 标记为普通库主可自建的那类；pg_trgm 是、pgvector 不是），此句仅超级用户可执行——普通 owner 报 `permission denied ... Must be superuser`。二选一：
   - 超级用户预建两扩展（迁移里是 `IF NOT EXISTS`，预建后即跳过）：
     `sudo -u postgres psql -d lmg_mem -c "CREATE EXTENSION vector; CREATE EXTENSION pg_trgm;"`（macOS 无 postgres 系统账号，直接 `psql -d lmg_mem -c ...`）
   - 或把应用账号直接建成超级用户（`createuser -s`，开发机口径）。

满足后设 env 指过去（缺省 `jdbc:postgresql://127.0.0.1:5433/lmg_mem`、`lmg` / `lmg`）：

```bash
export LMG_MEM_DB_URL=jdbc:postgresql://<host>:<port>/<db>
export LMG_MEM_DB_USER=<user> LMG_MEM_DB_PASSWORD=<password>
```

### 接入真模型 embedding

缺省 stub（确定性哈希向量，离线可用，**无语义召回**）。生产 / 评测用任何输出 2560 维的 OpenAI 兼容 `/embeddings` 端点，如 [SiliconFlow](https://cloud.siliconflow.cn) 托管的 `Qwen/Qwen3-Embedding-4B`：

1. 复制 `.env.example` 为仓库根 `.env`，填 `LMG_MEM_EMBED_BASE_URL` / `_API_KEY` / `_MODEL`（`scripts/env.ps1` 自动加载 `.env`、回显只打名字；不经该脚本直跑 `java -jar` 时 `.env` 不会被读，变量须自设进 shell 环境）；
2. `LMG_MEM_EMBED_PROVIDER=openai` 后正常启动，探活一次、成败见 health 端点 `embed` 组件；
3. **评测 / 生产 ingest 前置 `LMG_MEM_EMBED_REQUIRED=true`**（严格模式）：配置回退到 stub 会直接拒启——hash 向量跑出的检索结果是假象。

维度由表锁 2560（换维度 = schema 变更，当前未提供）；超时 / 重试 / 间歇故障的降级与死信口径见 [docs/config.md](docs/config.md)。

### 开启鉴权

缺省关（本机直连零配置，忽略 `Authorization` 头）。设一个变量即全链生效（服务端校验 + 调用方同值携带）：

```bash
export LMG_MEM_TOKEN=<共享密钥>       # 生成姿势见 .env.example
```

设后除 `/actuator/health`（探活免鉴权）外一切端点须带 `Authorization: Bearer <同值>`，缺失 / 不符 401。

### 运行测试

```powershell
mvn test                              # 全部回归：自动拉起专用测试实例（127.0.0.1:5436/lmg_mem_test）
```

`mvn test` **不连任何运行中的库**：测试框架自建私有实例（独立数据目录、端口 5436、库 `lmg_mem_test`，每轮 drop 重建后 Flyway 全量迁移）。它需要的是**本机 PG 二进制**（服务端须含 pgvector）：

- 缺省用路径 B 的 `dev\pg\pgsql\bin`；
- 其他布局（路径 A / C、自装 PG）设 `LMG_MEM_TEST_PG_BIN` 指向其 `bin/`，测试框架自行 initdb / 起库，数据目录与端口不变：
  ```powershell
  $env:LMG_MEM_TEST_PG_BIN = "C:\Program Files\PostgreSQL\17\bin"   # Windows 自装 PG
  ```
  ```bash
  export LMG_MEM_TEST_PG_BIN=/usr/lib/postgresql/17/bin             # Debian / Ubuntu
  ```
- 纯 Docker 起库的环境没有本机二进制：装任意含 pgvector 的 PG 并设上述变量即可解锁，或 `-DskipTests`（应用照常连 Docker 里的库运行）。

## 打包与交付

**本节构建口径为 Windows**（PowerShell 构建脚本 + `lmg-mem.exe` 产物 + MSVC 自编译的 pgvector）；Linux / macOS 部署用「快速开始」路径 C 的 `mvn package` + `java -jar` 即可，无需本节。

构建自包含的交付形态：`build/lmg/lmg-mem/`（自带 JRE 的应用镜像，目标机零安装、无需装 JDK）+ 便携 PG（含自编译 pgvector）+ env 打开 `LMG_MEM_PG_DIR`（首启自动 initdb / 起库 / 建表的引导开关，详见 [docs/config.md](docs/config.md)）。

- **构建前提**：路径 B 备好的 PG 布局（`dev\pg\pgsql` 含 pgvector）——交付包随包携带的便携 PG 取自它；
- **构建入口**：`scripts\build-mem.ps1`（mvn package -DskipTests → jar 入干净输入目录 → jpackage；构建踩坑的要点注释在脚本内）；
- **单件自检**：`scripts\firstboot-mem.ps1`（独立端口 8081/5435 + 全新临时数据目录 → health 断言 → 自动清场）。

构建产物面向两类用法：直接部署运行，或作为后端部件由宿主程序拉起（健康探活优先复用、不重复起进程）。

## 目录

```
lmg-mem/
  pom.xml                       # 聚合父 POM：模块清单 + 统一版本与依赖管理（无自身代码）
  lmg-mem-core/                 # 记忆域库（无启动器，单机 app 与托管服务端 runtime 共用）
    src/main/java/com/meew/     # 分层包（上层目录放抽象、下层放实现）：
                                #   controller/（HTTP 层：memories/contexts/lifecycle 等 + 请求日志
                                #     与全局异常汇总）
                                #   service/（领域服务：记忆 memory/（写/查/flow/meta 策略）/检索 Search + search/（查询归一化）
                                #     调度 schedule/（清单/定义/运行时/依赖边）/载入 LoadContext/上下文 Context/生命周期 Lifecycle/审计 Audit/审批 Review/索引 Indexing）
                                #     embed/ 向量化 SPI（impl/ = openai 直连/重试包装/stub 三实现）
                                #     policy/ 生命周期治理钩子族（impl/ = 默认策略）
                                #   spi/（部署形态扩展点：AccessPolicy 访问裁决——单机缺省全放行，托管装配可整体替换）
                                #   repository/（数据访问 SQL 单层：Context/Memory/Search/Lifecycle/Outbox 五仓，
                                #     融合公式与准入门槛等域逻辑不落这层）
                                #   config/（属性绑定与装配：检索/生命周期/嵌入/上下文 + 健康探针
                                #     + 本地 PG 首启引导 + 启动摘要）
                                #   dto/（API 契约 record）exception/（域内异常）worker/（异步索引 + 衰减两个壳）
    src/main/resources/db/migration/   # Flyway：V1 全量基线（全部表 + 向量/全文索引 + /root 种子）；
                                      #   后续 schema 变更从 V2 起以增量迁移递增
  lmg-mem-app/                  # 单机版启动器：入口 MemApplication + application.yml（token 等缺省配置）
                                #   + 全部集成测试；产物 finalName 固定为 lmg-mem-<版本>.jar
    src/test/java/com/meew/     # 集成测试按层镜像（controller/ service/ repository/）按机制主题拆类
                                #   + service/embed/（纯函数单测）+ support/（TestPg 专用实例拉起）
  scripts/                      # services.ps1（app 应用启停 + db 开发库启停）/ env.ps1（工具链+密钥）
                                #   / verify-mem.ps1（一键验收）/ build-mem.ps1（交付镜像构建）
                                #   / firstboot-mem.ps1（交付首启自检）
  compose.yml                   # 路径 A 的起库文件（pgvector 官方镜像；端口 5433 避开常见 5432）
  dev/                          # 本地运行时（便携 PG、开发/测试实例数据、pgvector 源码）——gitignore
                                #   不入库；重建方式见「快速开始」路径 B
  build/                        # jpackage app-image 产物（lmg-mem.exe + 自带 runtime）
```

## 常见问题

**启动报 `permission denied to create extension "vector"`**
pgvector 不是 trusted 扩展，建扩展须超级用户。三个前提与两种解法见「常用配置 · 指向已有数据库」。

**Docker 起库后 `mvn test` 报 `PostgreSQL binaries not found`**
测试自建私有实例需要本机 PG 二进制，容器给不了。设 `LMG_MEM_TEST_PG_BIN` 指向任一含 pgvector 的 PG 安装 `bin/`，或 `-DskipTests` 只跑应用。见「常用配置 · 运行测试」。

**日志出现 `no embed credentials in .env - embedding falls back to stub`**
离线缺省的正常行为。要真模型按 `.env.example` 配置三件套；评测 / 生产前置 `LMG_MEM_EMBED_REQUIRED=true` 防止静默盲跑。见「常用配置 · 接入真模型 embedding」。

**端口冲突（5432 / 5433 / 8080 / 5436）**
应用端口 `LMG_MEM_PORT` 可换，数据源整串 `LMG_MEM_DB_URL` 可指别处；路径 B 的开发库固定 5433（避让常见 5432），被占时改用 Docker / 自备 PG；5436 是测试专用实例，与运行库互不干扰；8081 / 5435 是交付自检脚本（firstboot）临时占用，跑完即释放。

**health 里 outbox 有 pending / dead 计数**
异步向量化的积压观测面，该组件恒 UP、积压本身不是故障；`dead` 是重试超限的终态，service 面人工重排（无 HTTP 端点）。

**换了 PG 版本，pgvector 要重编译**
`vector.dll` 与 PG 主版本绑定。在 pgvector 源码树（路径 B 克隆的 `dev\pgvector`，丢了重新 clone 一份）执行（产物：`vector.dll` → `pgsql\lib`，control + sql → `pgsql\share\extension`）：

```powershell
cmd /S /c "`"<vcvars64.bat 路径>`" && cd /d dev\pgvector && nmake /f Makefile.win PGROOT=<pgsql 绝对路径> install"
```

**如何升级已部署实例**
拉取新代码重新构建（`mvn package` 或 `scripts\build-mem.ps1`）后重启即可，Flyway 首启自动补增量迁移；跨版本回滚前先确认迁移兼容性（已应用的迁移不可回改）。

## 许可证

Apache License 2.0，见 [LICENSE](LICENSE) 与 [NOTICE](NOTICE)。
