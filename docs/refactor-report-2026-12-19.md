# AI-Video-Analyzer 架构重构与验证报告

> 文中项目名、文件路径、镜像和测试资源名已按 AI-Video-Analyzer 统一更新。历史验证数据沿用原记录。复用旧环境时，请先核对本机实际名称和备份，尤其是隔离测试库的地址。

2026-12-19 · Windows 本地开发与隔离测试 · 对照任务书第 0.3、11 节

## 版本和保护范围

- 开始时位于 `feature/video-enhancement`，HEAD 为 `d56872a0b58ee7d633037f271e3db895f77e9846`。已用 `git status --short --branch`、`git rev-parse`、`git diff d56872a` 核对，基线与起点相同，工作区无待保留的未提交改动。
- 从该提交创建 `codex/unified-video-architecture`。保留原分支。所有操作在本机完成，未推送或发布。只编辑配置示例和应用默认值，未改用户的 `.env`、API Key、下载许可、跨视频授权或现有数据。V1～V6 保持原样。
- 测试采用独立 Compose 项目 `ai-video-analyzer-refactor-it-8670`、回环端口、临时账号和合成视频。应用以白名单环境变量启动，模型请求发往本机测试服务，YouTube Key 为空，下载许可关。业务库、对象存储、业务向量集合、缓存及其消息队列均未用于联调。
- 本次完成源码、构建、隔离库迁移、接口联调和故障注入。尚未将新版部署到用户的日常环境。

## 模块验收

以下源码路径以 `server/src/main/java/com/example/server/` 为起点。每一项的验证范围见下方分组，外部模型与平台的真实行为不能从本地替身推断。

| 任务书模块 | 基线差异与本次结果 | 关键实现 | 证据 |
|---|---|---|---|
| 1 路由 | 已实现。客户端与扩展移除固定模板及独立的预路由请求。一次模型调用给出策略和候选来源，Java 检查类型、数量和授权。保留明确指定的来源，缺失项说明原因。超时、非法结构、策略与数量不符时降级 | `service/StrategyRouter`、`SourcePlan`、`dto/RouteDecision`、`service/AnalysisWorker` | 路由替身测试、单视频及知识库真实接口请求、未经授权评论的部分结果 |
| 2 上下文 | 已实现。按所需来源启动 ASR、OCR。仅使用获准在线资料时可跳过原片解析。原片按分钟对齐，跨媒体复用前检查用户、MD5、可用状态、路径及版本。补充模态失败时保留已有可用证据 | `service/AiService`、`VideoContextService`、`AnalysisVersions`、`mapper/MediaFileMapper` | 同内容同账号、不同账号、不同目标以及合成片 OCR 联调 |
| 3 检索 | 已实现。默认 SEMANTIC，保留规划窗口、语义边界和 Chunk/Segment 两级排序，删除 WindowReranker 与配置。语义规划异常退回固定切分，Qdrant 出错使用本地余弦，Embedding 不可用保留词项排序 | `service/LongVideoContextService`、`VideoChunkingService`、`VideoEvidenceRetrievalService`、`QdrantVectorStore` | 13 分钟合成片、真实向量点补建、缓存排序对照与故障替身 |
| 4 调度 | 已实现。分析与导入两个主主题，单视频与知识库共用分析消费者。数据库先受理，确认发送后更新补投时间。SSE 与状态接口共用同一业务任务 ID | `task/TaskQueue`、`TaskStore`、`TaskRunner`、`consumer/VideoAnalysisConsumer`、`VideoImportConsumer` | RocketMQ 实际收发及重投、断线回查和投递异常模拟 |
| 5 锁和任务身份 | 已实现。分析互斥仅有 taskKey 锁、原片 MD5 内容锁。SETNX 先于配额和投递，数据库唯一键兜底。上传合并、导入和独立事实核查仍有各自的互斥范围 | `service/AnalysisDispatchService`、`VideoLibraryService`、`task/TaskQueue`、`utils/AnalysisTaskKeys` | 六路重复提交、顺序及角色变化、跨账号访问、移除和重新添加库成员 |
| 5 三级恢复 | 已实现。视频级保存上下文、分块、摘要、窗口向量及索引版本。分析级保存路由、计划、草稿、评审及结果。多视频按视频保存 Map，校验维度、索引、可用来源和快照。关键阶段落 MySQL，提交后再填充 Redis | `service/AgentCheckpointService`、`AgentLoopService`、`LibraryAnalysisService`、`LibraryReasoning`、`task/TaskStages` | C 首次失败后 A/B 不重做，冷缓存回读、事务回滚、缺失索引修复 |
| 6 媒体 | 已实现指定接入路径。保留本地 5 MiB 分片、并发 3、断点续传、同步合并及重复合并回执。YouTube 独立受理，获准的原片与资料并行，等待本次所需结果。仅资料不得当作可播放原片 | `controller/MediaController`、`service/VideoImportDispatchService`、`MediaIngestService`、`source/OnlineSourceService`、`OnlineSourceStore`、`utils/YtDlpUtils` | 实际分片、重复 URL、无密钥引用登记、明确原片拒绝。平台下载与 API 并行通过替身验证 |
| 7 稳定性 | 已实现。Redis Lua 原子检查并扣减用户和全局分析额度。采集按平台与用户独立计量，单视频刷新间隔独立生效。消费重试不再扣提交额度。保留有界执行器、供应商分层重试和预算 | `task/RequestQuota`、`resources/quota.lua`、`service/AgentExecutionBudget`、`LibraryBudget` | Redis 实例并发请求、独立桶、刷新栅栏、投递故障与重试耗尽 |

### 三条执行路径

- **Stuff** 合并本次可用证据，生成一次回答。单视频用 Java 核对原文、来源、时间戳和结论，知识库校验引用编号与归属。无独立模型 Critic。路由、摘要、检索意图等可能另有调用。
- **PEC** 先检索再制定计划，Executor 生成完整草稿，Critic 按实际草稿检查。遗漏目标可调整计划，缺证按反馈和时间戳定向补取后重写。草稿中断时从评审继续。最终评审状态在 Java 去除无依据结论之后持久化，避免恢复时直接发布未过滤内容。
- **Map-Reduce** 先确定所有视频共用的维度，再并行逐视频检索和提取。聚合时保留各视频原始证据，Reduce 生成对照段落，Critic 复核。优先保留已通过的段落，只修订争议段落并复查全文。证据不足时保留符合条件的部分并给出原因，无证据时失败。
- 查询改写继续单独处理。路由时还没有比较维度，拆开后可以把统一维度加入检索语句，多视频共享查询向量。模型给出的来源只用于提出证据需求，读取和发给模型的范围仍由服务器逐视频决定。

## 服务契约与兼容

| 操作 | 当前契约 |
|---|---|
| YouTube 导入 | `POST /media/upload-url` 表单传 `url`，可选 `importType=AVAILABLE/REFERENCE/ORIGINAL`。默认按服务端授权和已有原片决定。返回 `importTaskId` 或已有效的 `mediaId`、`media`。其他受支持站点保留原接入路径 |
| 导入进度 | `GET /media/imports/{id}` 和 `GET /media/imports/{id}/events`。完成后单独提交分析。REFERENCE 只表示来源记录，未配置 API 时没有真实标题或评论 |
| 单视频 | `POST /analysis/ai?id=…&goal=…`。新任务返回 202 和 `taskId`，复用已有终态可返回 200。状态和订阅使用 `GET /analysis/analysis-status`、`GET /analysis/analysis-events`，同传 `id`、`goal`、`taskId` |
| 知识库 | `POST /media/libraries/{library}/jobs` 传 `mediaIds`、`question` 和可选的 `ordered`。返回对象的 `id` 即任务 ID。通过 `/jobs/{id}` 和 `/jobs/{id}/events` 查询或订阅 |
| 终态 | 排队 QUEUED、执行 PROCESSING，阶段单独记录。COMPLETED、PARTIAL、FAILED 为终态。重连与仅有进度的终态事件均可按 ID 回查。状态及订阅不占用模型额度 |
| 历史兼容 | 省略单视频任务 ID 时按媒体和目标读取最新任务，无新任务时读取原默认检查点。`GET /analysis/history?id=…&goal=…` 只读旧版四种命名空间，仍核验所有权和快照。原知识库 64 位链接在原 Redis 记录未过期且成员和授权一致时可查。没有把已过期缓存重造为结果。历史失败台账保留，旧格式失败记录需从原视频重新提交 |

Vue 入口为 `client/src/App.vue`、`VideoLibrary.vue`、`useAnalysisWorkspace.js`、`taskEvents.js` 和 `importTask.js`。扩展入口为 `extension/sidepanel.html`、`sidepanel.js` 及 `lib/sseParser.js`。扩展先导入，再由用户明确点击提交分析。工作台可在媒体就绪后打开编辑区，不会因此自动扣分析额度。

## 任务身份、恢复和边界

1. **身份与权限**。taskId 是单次受理的 UUID。taskKey 是包含业务输入、用户、版本及授权的 SHA-256 摘要。单视频保留媒体 ID 以绑定引用。无序知识库先去重、排序内容指纹，再纳入用户、库、媒体、成员关系、平台身份、可用状态及资料版本。参考记录使用平台和平台视频 ID。指定主次、比较角色或 `ordered=true` 时顺序参与身份。目标去掉首尾空白，保留正文差异。原片相同但引用对象不同可共享有效内容，结果分别生成。
2. **先受理再投递**。检查可复用任务，SETNX 预留 30 秒，再检查配额并插入任务。SQL 的可空唯一 `live_key` 限制相同有效任务。插入后将活动标记延至 6 小时，消费者执行时续期。MQ 只传 ID 和键。成功和部分结果保留可复用身份，失败释放身份。Lua 比对 ID 后才删活动标记，防止迟到的旧消息误删新任务。
3. **投递与超时**。直接复用任务行的 `next_send` 表示待投递，避免另建消息表。默认每 15 秒扫描最多 32 项，用条件更新认领。发送未确认在 30 秒后具备补投资格，已确认或已开始执行而无终态的任务 2 小时后可补投。RocketMQ 正常消费失败按自身策略重投，先到的有效执行推进数据库尝试次数。持锁后再次检查终态及结果有效性。终态、尝试号与条件写入阻止迟到结果覆盖。Redis 完成标记保存 7 天，回放仍需检查 SQL 与有效媒体。
4. **并发和异常**。分析消费 4 线程、90 分钟消费超时，含首次最多 3 次。导入消费 2 线程、45 分钟，含首次最多 2 次。下载工具自身总超时 30 分钟。导入采用用户、平台、视频互斥，不同导入范围独立去重。临时错误保留活动标记，永久拒绝或耗尽写失败并终结。下载失败也等待本轮采集结束，清理本轮临时文件、日志和进程。分析失败另写失败表及失败主题。补投与消费者均可能收到重复消息，外部模型请求仍可能重复。
5. **内容锁与三级恢复**。同一 MD5 在内容锁内检查上下文、摘要、向量和索引。不同用户不复用对方的解析结果。缺失向量点使用持久化向量补建。推理与逐视频检索在内容锁外。分析级和 Map 级阶段按有效输入建键，复用前复查成员与授权。Map 子任务并行执行，离开本轮前等待已提交分支结束。新任务配置摘要包括 ASR、Embedding、LLM 模型和分块设置，未包含凭证。
6. **预算**。令牌桶以 Redis 时间为准，分析默认每用户 5 次/分钟、全局 30 次/分钟，平台采集每平台每用户 10 次/分钟，同一平台视频刷新至少间隔 30 秒。同一已受理导入的采集失败可凭任务 ID 重试，手动刷新仍受限制。普通 LLM 和 ASR 保留有限重试。Agent 默认 2 轮、120 秒、估计 50000 Token，知识库默认 12 次模型调用、24000 字符上下文及 4000 字符证据配置。费用上限默认 0，未启用硬金额限制。

## 分阶段开发和复核

| 阶段 | 实际结果和修复 |
|---|---|
| 基线 | 后端发现 121 项，114 通过、7 条件跳过。Vue 29 通过，扩展 54 通过。沙箱下 Mockito 首次自附加阻塞，改为显式加载本地 Byte Buddy agent 后完成 |
| 任务和调度 | 引入持久任务、阶段存储、原子配额、状态回查和消费保护。阶段定向 43 项通过。复核重复投递、重试分支和终态通知失败 |
| 路由、上下文和检索 | 定向 52 项通过。统一先检索再规划，去掉模式参数和附加窗口重排。复核补证、受限来源、同内容复制与缺失向量修复 |
| 异步导入及两端接入 | 阶段打包 123 项中 116 通过、7 条件跳过。修复重试受刷新栅栏拦截、旧链接识别、进度事件缺结果时回查、资料与原片状态混淆等问题 |
| 最终检查 | 修正终态评审在证据过滤前落盘的风险，加入尝试号约束阶段写入，避免通知失败阻断失败台账。修改启动脚本创建两个主主题和失败主题。发现增量构建残留旧类，将编译输出备份后从空目录重新构建并检查 JAR |

### 真实运行的部分

- 运行环境为 Windows、OpenJDK 21.0.13.1、Node.js 22.24.0。实际执行 Maven 测试及打包、Vue 测试与生产构建、扩展 Node 测试、两份 Compose 配置校验、PowerShell 解析、Git Bash 语法检查、Node 脚本检查及 Git 差异检查。
- 最终全量编译覆盖 117 个主源码和 38 个测试源码。常规后端 125 项中 118 通过、0 失败、0 错误、7 条件跳过。Vue 31/31，Vite 构建成功。扩展 54/54。扩展的 Chrome 与 DOM 使用测试替身。
- 隔离的 MySQL 8、Redis 7.4、MinIO、Qdrant 和 RocketMQ 5.3.4 运行于独立 Compose 项目。Flyway 在空测试库应用 V1～V7，又在已有测试数据上追加 V8。查询 `flyway_schema_history`，八项均为成功。未对真实库试迁移。
- 定向集成测试 11/11，包括常规套件条件跳过的 5 项资料存储与向量测试，以及单独的 6 项 TaskInfrastructureIT。真实验证了 SQL 条件终态、过期尝试不能覆盖、回滚不写热缓存、移除 A/B 测试热缓存后从 MySQL 恢复、30 个并发请求同用户只受理 5 次、采集与分析互不挤占、不同导入尝试的刷新栅栏、无序与角色顺序、成员关系及授权变化。部分故障和锁对象由替身触发。
- 最终可执行包为 `server/target/AI-Video-Analyzer.jar`。检查 `jar tf` 确认包含新消费者、路由器、TaskRunner、V7、V8、quota.lua，不含旧模式、旧消息类和 WindowReranker。本地构建 SHA-256 为 `C0F881CE07C3B00FD21A9AE163651F454163C38C4EA319964E9861EDBF805169`，重打包时间变化会改变文件校验值。

### 端到端联调与模拟边界

`scripts/integration.mjs` 启动实际 Spring Boot 可执行包，以真实 HTTP、鉴权、数据库、消息、对象存储、索引和 SSE 跑通以下场景。FFmpeg 和 Tesseract 实际执行。ASR、Embedding 和 LLM 统一走本机 HTTP 替身。不会产生真实供应商调用。

| 验收场景 | 观察结果 |
|---|---|
| 本地上传 | 合成 3 个带音轨的短片，分两片上传。第一片后查询得 `[0]`，续传后重复合并得到相同媒体 ID |
| 并发和串行去重 | 同一请求 6 路并发返回同一任务。Stuff 路由一次、回答一次、模型 Critic 零次。终态重新订阅 SSE 得到完成状态。其他用户读取被拒绝 |
| 补建和复用 | 合成画面上的 SOLAR POWER 经 Tesseract 实际识别并进入模型输入。只删除本次随机测试集合中的一个向量点，确认缺失后改目标走 PEC。该点以相同 ID 恢复，ASR 计数仍为 1，Planner 和 Critic 各 1 次 |
| 对比和故障注入 | 反向提交无序三视频复用同一任务。第三个 Map 首次收到无效 JSON，真实 RocketMQ 重投后成功。A、B、C 调用次数为 1、1、2，Reduce 1 次。SQL 中任务执行 2 次，持久化 3 份 Map、1 份计划、1 份草稿和 1 份评审。核对原始引用所属媒体，另一账号和移除成员后读取均被拒绝 |
| 缺口与隔离 | 无评论处理授权时仍可依据 ASR 回答，返回 PARTIAL 并注明 COMMENT 不可用。相同文件另存为本人的另一媒体时复用转写，但生成新回答。另一账号上传相同文件后重新解析 |
| 导入 | 5 个同链接请求复用同一在途导入或有效媒体。未配置平台 Key 时得到 REFERENCE。仅资料提交单视频分析被拒绝，明确要求原片且未授权得到 FAILED。其他账号无法查询导入回执 |
| 模拟异常 | 模型路由超时及非法返回、Qdrant 和 Embedding 调用失败、下载与平台 API 并行、平台错误、丢失发送确认、重试耗尽及迟到消息等通过替身或故障注入验证。真实数据库与 Redis 参与投递补偿及清理测试 |

没有把模拟回答当作语义准确性或性能依据。联调中故意触发的第三个 Map 异常会在日志中留下首次消费失败记录。Windows FFmpeg 有 Fontconfig 配置警告，测试断言已核验画面文字实际进入分析输入。

### 分块和历史实验

- 单独运行条件测试 `ChunkComparisonTest`，1/1 通过。合成 780 秒视频，使用真实 FFmpeg、ffprobe、分块实现和本机模型替身。固定及语义策略都得到 3 块、3 个向量，边界为 300、600、780 秒。语义再次规划复用 13 个窗口，无新增窗口向量请求。这组数据只能验证执行、覆盖和缓存。
- 常规套件的最后一项条件测试 `PhaseSixTest` 使用仓库封存的请求缓存。将当前源码和评测材料复制到 `server/target/isolated-replay` 后执行完整离线回放。在 158 次缓存命中后，M1-map 的比较规划请求未命中，完整回放失败。原始评测材料未改写，保留严格匹配和断言。
- 分别运行当前版本的 baseline、tune、test、agent、fact，均通过，缓存命中依次为 30、30、28、68、6。compare 和 serial 依赖旧版比较提示词，不能据此确认新版复现了封存的对比效果。
- 核查 `git diff 8837e68 d56872a -- server/src/main/java/com/example/server/service/LibraryReasoning.java`，确认进入本次任务前，比较 Planner、Map 和 Critic 的提示已经改过。另用 `git archive` 导出 `8837e68` 源码和评测材料，在该副本运行原始完整回放，通过并命中 206 次缓存。此结果仅用于定位历史兼容差异。新版比较行为由现有引用校验和受控回复的三视频端到端测试覆盖。
- 本地复核记录位于被 Git 忽略的 `server/target/`，包括 `clean-classes.log`、`finalIT.log`、`integration.log`、`chunkIT.log`、`replay.log`、`replay-*.log`、`original-replay.log`、`ui.log`、`extension.log` 和 `build.log`。重新构建或清理输出可能覆盖记录。

## 复测方法

下列为本地执行命令的可复用写法。使用 PowerShell，从项目根目录开始。Node 依赖、本地 Maven 缓存、Docker 镜像、FFmpeg、ffprobe、Tesseract 的英文及简体中文数据均已具备。首次安装依赖的环境可以先在 client 执行 `npm.cmd ci`，Maven 缓存不全时去掉离线参数 `-o`。为防止残留旧类，首次升级请在新的构建工作区打包，或先备份原构建输出，再清理编译目录。

```powershell
git status --short --branch
git rev-parse --short HEAD
git diff --check d56872a
docker compose --env-file .env.example config --quiet
docker compose --env-file .env.example -f scripts/compose.integration.yml config --quiet
Push-Location server
$agent = (Get-ChildItem "$HOME/.m2/repository/net/bytebuddy/byte-buddy-agent/*/byte-buddy-agent-*.jar" |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1).FullName
.\mvnw.cmd -o "-DargLine=-javaagent:$agent" package
jar tf target/AI-Video-Analyzer.jar
Pop-Location
Push-Location client
npm.cmd test
npm.cmd run build
Pop-Location
Push-Location extension
node --test
Pop-Location
```

隔离联调请在独立的临时 PowerShell 会话中执行，避免让测试环境变量进入日常启动进程。Compose 只将服务绑定到回环端口。确认 23306、26379、26333、29000、29876、20909、20911、29090 和 29091 未被其他应用占用。本机已有同版本的 MinIO 镜像，实际通过 `IT_MINIO_IMAGE` 指向本地标签 `ai-video-analyzer-local/minio:RELEASE.2025-09-07T16-13-09Z`。其他主机可使用文件内默认镜像。

```powershell
$compose = @('compose','--env-file','.env.example','-p','ai-video-analyzer-refactor-it-8670','-f','scripts/compose.integration.yml')
docker @compose up -d
docker @compose ps
# 等待 MySQL、Redis、Broker 等就绪。下列变量只用于隔离容器。
$env:SOURCE_TEST_DB_URL='jdbc:mysql://127.0.0.1:23306/ai_video_analyzer_it?useSSL=false&allowPublicKeyRetrieval=true'
$env:DB_USERNAME='test'
$env:DB_PASSWORD='test-only'
$env:AI_VIDEO_ANALYZER_ISOLATED_IT='true'
$env:PHASE7_TEST_PASSWORD='test-only'
$env:SOURCE_QDRANT_TEST='true'
Push-Location server
$agent = (Get-ChildItem "$HOME/.m2/repository/net/bytebuddy/byte-buddy-agent/*/byte-buddy-agent-*.jar" |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1).FullName
# 首次运行由 TaskInfrastructureIT 先建测试表，之后可合并为一次运行
.\mvnw.cmd -o "-DargLine=-javaagent:$agent" "-Dtest=TaskInfrastructureIT" test
.\mvnw.cmd -o "-DargLine=-javaagent:$agent" "-Dtest=TaskInfrastructureIT,OnlineSourceStoreTest,SourceIndexTest,BilibiliPersistenceTest" test
Pop-Location
node scripts/integration.mjs --chunks
node scripts/integration.mjs
# 只清理本次独立项目，先确认项目名和文件参数
docker @compose down --volumes
```

封存实验在副本中从对应项目根目录执行 `node evaluation/run.mjs replay`，独立阶段用 `node evaluation/run.mjs baseline` 等替换末尾参数。未传 `--live`。脚本启动本机回环网关，Maven 使用离线缓存。历史对照副本由下列命令生成，须使用全新目录。

```powershell
git archive --format=zip --output=server/target/original-8837e68.zip 8837e68 -- server/src server/.mvn server/mvnw.cmd server/pom.xml evaluation
Expand-Archive -LiteralPath server/target/original-8837e68.zip -DestinationPath server/target/original-8837e68
```

## 升级与回退

1. **切换前**。记录现有版本、配置、Flyway 历史和各主题积压。停止旧入口受理，等待旧分析队列、知识库线程任务、导入及重试工作结束。旧消息与新版 UUID 信封不兼容，切勿混跑两种消费者。无法排空时先隔离新旧主题和消费组，保留旧消费者处理原积压。
2. **备份**。以一致时间点备份原数据库、对象存储、向量集合、Redis 持久化文件和部署配置，验证备份可恢复。先在副本演练，原环境不执行本报告的测试脚本。使用原有授权范围，勿复制示例配置覆盖生产配置。
3. **迁移**。部署新的 JAR，Spring Boot 启动时由 Flyway 应用 `V7__durable_video_tasks.sql` 和 `V8__import_attempt_and_failure_identity.sql`。V7 新增 `video_tasks` 和 `video_task_stages`，九张原业务表变为十一张。V8 为 `online_video_sources`、`failed_analysis_tasks` 分别追加可空的 `import_task_id`、`video_task_id`。核对迁移历史、索引、旧结果可读性和可能的 DDL 等待。
4. **部署检查**。参考 `.env.example` 中的主题、组、`AGENT_ROUTE_TIMEOUT_MS` 和 `TASK_RESEND_MS`。启动脚本已显式准备 `video-import-topic`、`video-analysis-topic` 和 `video-analysis-dead-topic`。确认 Broker 路由、Redis 脚本执行权限、数据库连接池和健康检查。部署同版前端和扩展，先用授权短片检验上传、单问、对比、导入拒绝、断线回查，再放开流量。
5. **回退**。暂停受理，等待或隔离新版消息，导出切换后新增任务、业务数据和对象差异。优先在副本验证旧应用能使用已扩展表结构及原 Flyway 校验配置，验证通过后切回旧 JAR、客户端、扩展及其主题。若旧 Flyway 或数据格式不兼容，在独立恢复环境使用升级前备份，核对和补齐升级窗口增量后切换。保留新版库及对象供追查和对账。不要删除历史迁移记录、直接删表、清库或清空共享缓存。

## 未验证项与剩余风险

- 未使用真实外部 ASR、Embedding、LLM、联网搜索、YouTube API 或已授权的下载链路，未调整授权。未验证真实供应商限额、费用、评论分页的新鲜度、下载授权成功后的整条外网路径或真实模型效果。浏览器端执行了自动化逻辑测试和构建，未在真实 Chrome 中手工点击扩展。
- 未在业务数据副本上演练大表迁移和回切，也未做生产级高并发压测、多实例断电、Redis 集群切换、2 小时自然超时或持续数十分钟的真实下载。现有脚本使用单机 Redis。多键 Lua 迁移到 Redis Cluster 时需先设计同槽键并验证。
- 配额和 SQL 插入分属不同系统，预留后发生数据库故障可能损失一次令牌。发送确认丢失可能重投，供应商请求在故障窗口内可能重复计费。模型超时取消为尽力而为。消费者与重投分层计预算，未增加跨次累计账单封顶。
- SQL 任务行是终态依据。失败台账及失败主题是后续动作，故障时可能需要按失败行对账。投递扫描持续重试，Broker 长期不可用时需监控 `next_send` 和积压。阶段记录与历史结果需要按部署方的数据保留策略制定归档方案。只读访问会复查权限，既有业务历史没有在本次改动中批量删除。
- 原始窗口排序实验已经封存，旧提示词无法验证新版生成质量。合成片、接口替身和缓存回放不能证明语义分块优于固定分块，也不能证明实际吞吐、精度或成本改善。
