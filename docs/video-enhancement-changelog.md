# 2026-12-14 第一阶段修改记录

> 文中项目名、文件路径、镜像和测试资源名已按 AI-Video-Analyzer 统一更新。历史验证数据沿用原记录。复用旧环境时，请先核对本机实际名称和备份，尤其是隔离测试库的地址。

本目录原先没有 .git，无法比较上游或断言已有本地修改的作者。Codex 附带 Git 2.56.0.windows.4，无需安装。未配置全局身份，提交使用本地占位身份。源码修改前核对 .recovery/pre-youtube-20261214/manifest.csv 所列 183 个文件，均与快照匹配。完善 .gitignore 后创建 main 基线 438c8e8，共 184 个文件。此前没有业务代码改动。后续仅在 feature/video-enhancement 上工作，未连接远程仓库。环境为 Windows、JDK 21.0.13、Maven 3.9.12、Node 22.24.0。

## 变更清单

以下 Java 路径相对 server/src/main/java/com/example/server。

|区域|新增|修改|
|---|---|---|
|服务端|controller/OnlineSourceController.java，source/YouTubeLink.java、YouTubeClient.java、OnlineSourceService.java、OnlineSourceStore.java|config/ThreadPoolConfig.java、dto/MediaSummary.java、entity/MediaFile.java、service/MediaIngestService.java、service/MediaService.java|
|配置和数据库|server/src/main/resources/db/migration/V4__online_video_sources.sql|.env.example、server/src/main/resources/application.properties|
|客户端|client/src/OnlineSource.vue|client/src/App.vue、extension/sidepanel.js、extension/tests/sidepanel.test.js|
|后端测试|server/src/test/java/com/example/server/source 下的 YouTubeClientTest.java、OnlineSourceServiceTest.java、OnlineSourceStoreTest.java|无|
|文档|docs/video-enhancement-plan.md、docs/video-enhancement-architecture.md、docs/video-enhancement-changelog.md|无|

## 备份和回退

- 在任何 V4 迁移前，使用 mysqldump 单独导出 media_db，文件为 backups/media_db-pre-v4-20261214-120048.sql，192467 字节。检查建表语句、导出完成标志及 SHA-256，未进行整库恢复演练。
- SHA-256 为 7F9AB7A96A4C4D59661ADFADC5D5F4E6EA3BD5B334CDCA59DB0096FBA600F7AB。该文件含私有数据，禁止提交或分享。测试后复核原库仍为 V3，media_files 10 行，users 8 行。新库 ai_video_analyzer_v4_test_1214 为 V4。测试保留了测试库、测试对象、缓存和 Qdrant 测试集合，未删除原有数据或卷。
- 当前原库未迁移。如需回到基线，先保存工作区改动，切换 main 并重新构建后端、前端及扩展。不能直接复用 target 中的 V4 JAR。对已迁移的库应先新做备份，在隔离环境评估旧代码与 REFERENCE 行、Flyway 版本的兼容性。优先让兼容 V4 的版本停止新导入、保留清理作业。若需回到 V3，将备份恢复到另一个空库，核对并迁移备份之后的新增业务数据，再切换连接。不要将转储直接导回现库，不删除卷。

## 实际验证

- server 下通过本机缓存的 Maven 执行离线 package。第一次全量测试因编译期间修改源码、复用旧类出现 1 项错误，已检查字节码。最终使用明确的 sourcePlatform 字段，重新编译后 43 项通过，0 失败，0 跳过。包含 7 项 YouTube 客户端和链接测试、5 项服务与导入测试及 1 项事务回滚的 MySQL 测试。未配置 SOURCE_TEST_DB_URL 时最后一项默认跳过。复测需单独提供匹配 jdbc:mysql://localhost:3307/ai_video_analyzer_v4_test_数字?参数 的 V4 测试库、DB_USERNAME 与 DB_PASSWORD。
- 客户端在 client 下运行 npm.cmd test，25 项通过，npm.cmd run build 成功。根目录 node --test extension/tests/*.test.js，54 项通过。未进行真实浏览器交互验收。
- 本机临时驱动 .recovery/phase-check.mjs 复用 scripts/windows-offline-check.mjs、scripts/windows-smoke.mjs 和已有 solar.mp4 测试视频，显式替换数据库连接、Redis 库和 Qdrant 集合，清空 YouTube 密钥。最终 JAR 在 19090 验证登记、列表、NO_KEY、越权 403、未登录 401、分页参数 400、播放与分析拦截 400、未配置刷新 503。原脚本默认读取 .env 的数据库，不能直接用它假定测试库隔离。
- 普通上传、三分片进度查询、重复合并回执、播放逐字节比对、转写、RocketMQ、SSE、FFmpeg、OCR、Agent 与 Qdrant 检索通过。最终收到 CRITIC_PASSED 和 COMPLETED，返回 1 条 0 ms 的 ASR+OCR 命中，测试集合 1 个点。ASR、Embedding、LLM 使用固定 HTTP 响应，仅验证流程。没有关闭 Critic 或调整其预算与超时。
- YouTube 使用回环 HTTP 模拟服务测试，覆盖分页令牌、去重、上限、评论关闭、配额、异常响应与无密钥。真实 YouTube、真实模型质量和获批下载未验证。仅实现第一阶段。

## 2026-12-14 第一阶段 YouTube Data API v3 真实联调

- 继续使用原 YouTubeClient、来源服务、online_video_sources 和 online_video_comments。无表结构或业务接口变更。复用独立 V4 测试库 ai_video_analyzer_v4_test_1214，本次未迁移原库。下载开关保持关闭。
- 真实样本为 [Rick Astley 的公开 MV](https://www.youtube.com/watch?v=dQw4w9WgXcQ)，发布时间 2009-10-25 06:57:33 UTC。videos.list 返回标题、简介、频道与发布时间，MySQL 的 CHAR_LENGTH 统计简介为 2375 个字符。
- 初次采集在第 4 条评论因正文为空中断，仅保留 3 条。修复空正文处理，增加单页大小与独立 HTTP 代理配置。测试进程单页上限 60，实际 commentThreads.list 四页分别收到 60、46、8、1 条，跳过空正文 6、8、1、0 条，共 100 条有效顶层评论。未观察到同一轮上游重复 ID。
- scripts/youtube-live-check.mjs --refresh 首次采集和刷新均为 100 个唯一 ID，交集为 100。网页独立账号再次导入，两个条目各有 100 行，均有正文、点赞数及发布时间，两条目的 ID 集合相同。独立测试库事务内尝试重复插入，复合主键拒绝写入，MySQL 返回 1062，复查仍为 100 行。
- OnlineSource.vue 增加长简介折叠、页码与范围。实机浏览器验证简介展开和收起、第 1–10 条与第 11–20 条无重叠，返回首页内容一致。脚本遍历本地接口 10 页并验证 offset=100 为空。
- 本轮后端 Maven 离线打包通过 36 项回归测试，排除使用模拟 HTTP 的 YouTubeClientTest。前端 25 项和扩展 54 项通过，前端构建成功。另测普通上传、三分片续传与幂等合并、MinIO 回放逐字节匹配、FFmpeg 音频下载。未进行 YouTube 音视频下载、付费模型调用或完整分析流程复测。

## 2026-12-14 第二阶段 · 多源融合和来源感知检索

以 1b81b15 为起点。复用已有单链接导入、V4 资料和评论表、五分钟视频 Chunk、混合检索、Agent、限流和异步链路。实现说明、公式、配置、回退及测试条件见 [第二阶段架构与使用](video-enhancement-rag.md)。

### 已验证

- 后端 JDK 21、Maven 3.9.12 离线 package，52 项通过，失败、错误、跳过均为 0。测试包含来源路由、单源投影、评论与视频配额、错引和伪时间、拒绝将评论按事实引用、Critic 重试、失效快照和同文件跨媒体复用限制。测试中模型给出的通过意见会被不合法引用推翻。
- MySQL 使用独立库 ai_video_analyzer_v4_test_1214，集成测试事务回滚。SourceIndexTest 用自编标题、简介、100 条自编评论及一段含 ASR/OCR 的样本，使用模拟向量和真实 Qdrant。实际查到 100 个评论点，联合检索返回 7 条（ASR、OCR、标题、简介各 1 条，评论 3 条）。再次检索没有重复嵌入正文。测试授权范围、不同媒体过滤、撤权、刷新后新授权、过期和按媒体清理。刷新监听器和定时清理在测试内直接调用，没有等待实际调度周期。
- 前端 26 项测试和生产构建通过。扩展 54 项通过。
- 临时回环端到端驱动基于 scripts/windows-offline-check.mjs 和 scripts/windows-smoke.mjs，使用 19092、独立 V4 库、Redis 11、测试 MQ 主题和 ai_video_analyzer_rag_offline_check 集合。使用 solar.mp4 样本，三分片进度、重复合并回执、MinIO 逐字节回放、转写、FFmpeg、OCR、RocketMQ、SSE 通过。先验证纯视频返回 ASR、OCR 两条，未插入在线资料时评论查询为空。再向该测试媒体写入一套 LOCAL 自编资料，五类来源联合返回 5 条，其中 3 条无视频时间。检查 Planner 保存五类来源及结果三种归属。两次分析均收到 CRITIC_PASSED 和 COMPLETED，集合有 4 点（视频块 1、在线 3）。ASR、Embedding 和 LLM 均由回环 HTTP 固定或按请求构造响应。
- 保留测试账号、测试数据与测试集合。临时测试后端退出，原 19090 测试预览已恢复，健康检查 UP。未迁移原业务库。

### 未验证与限制

未将真实 YouTube API 资料用于向量化或模型分析，未测试真实获批下载，未调用收费模型。未验证真实模型的引用准确率、语义质量、对抗提示注入鲁棒性、长文本和高并发性能、多实例故障恢复及浏览器操作。索引清理采用版本过滤与异步补偿，不保证跨库同步提交。管理员需独立管理授权、历史分析产物与备份留存。未开始第三阶段。

## 2026-12-14 第二阶段补充 · 评论自动向量化与真实多源验证

在 Codex 的 NASA 真实验收基础上（NASA 视频 ASR/OCR、Embedding、Qdrant、LLM 已联调；NASA 原片与 YouTube 条目已通过服务端映射关联），本轮补齐评论等在线证据的通用自动索引链路。

- 新增部署级 `RAG_APPROVED_SOURCES`（默认空）。它按来源类型对所有平台授权，仍要求资料状态 OK 且快照在 24 小时内；逐快照与 YouTube 范围授权原有的 COMPLETED 限制保持不变。该配置只记录部署方已确认的数据使用许可，不是前端授权。
- `SourceEvidence` 与 `VideoEvidenceHit` 增加 platform、platformVideoId；Qdrant source payload 同步保存平台、平台视频 ID、来源 ID 和发布时间。评论仍以每条一个独立证据/向量点表示。
- 新增 `SourceIndexService`。采集/刷新事务提交后自动对已授权在线来源分批 Embedding（每批至多 16 条，每条前 2000 个 Java 字符）；每 60 秒的补偿作业修复遗漏、迟到写入和授权变更。索引前通过 Qdrant scroll 读取现有证据 ID，只嵌入缺失项，不重复写入已有正文。刷新、删除和过期继续由既有 sweep 与 deleteMedia 清理旧 grant 点。
- 真实环境验证：mediaId 33 的 33 条真实 YouTube 评论在开启部署级 COMMENT 授权后自动生成 33 个 COMMENT 向量点；评论独立检索返回 8 条；四源检索返回 DESCRIPTION 1、COMMENT 3、ASR 2（该 NASA 视频上下文 OCR 文本为空，OCR 为 0）。Agent 以 ASR+DESCRIPTION+COMMENT 完成分析，Critic 通过，最终结论包含【观众观点】的真实评论引用。
- 新导入验证：新测试账号导入同一 NASA YouTube 视频（mediaId 36，REFERENCE），33 条真实评论自动生成 33 个 COMMENT 向量点，无需手动脚本；调用刷新后旧 grant 点数变为 0，新 grant 自动重建 33 点。
- 测试：新增 `SourceIndexServiceTest`（3 项）与 `SourceIndexTest` 部署级授权用例。`SourceIndexServiceTest`、`SourceAwareAgentTest`、`SourceIndexTest`、`OnlineSourceStoreTest` 相关用例通过（合计 15 项）。真实多源验收使用评论原句，未使用虚构评论。
- 限制：该 NASA 视频的 OCR 文本在既有清理后为空，因此本次真实联合分析选择 ASR、简介、评论三类；OCR 仍由 SourcePlan 按问题动态选择，若快照有识别文本会按原混合评分进入召回。测试数据保留在独立库 ai_video_analyzer_v4_test_1214 与 Qdrant 集合 ai_video_analyzer_nasa_11937。

## 2026-12-14 第二阶段 · 纳米技术视频四源验收与来源级降级

- 根据已有的 `.recovery/nanotech-final-*`、`.recovery/soft-degrade-*` 本机记录，纳米技术视频（mediaId 44）的两次分析均召回并引用 ASR、OCR、作者简介及观众评论。前一次经过两轮 Critic，后一次一轮通过并输出“数据来源说明”。两次结构检查和 Critic 均通过，时间覆盖率、证据支持率和结论证据支持率均为 1。指标只反映这两个样本的引用校验，OCR 仍有噪声。
- 该视频此前使用单独取得的原片和关联流程。上述结果验证了四源分析，不能用作单链接自动下载验收。
- dea5bf1 增加 SourceResolution 和 SourceSupport，按请求来源的授权、正文及可用文本决定实际来源。Planner 不为不可用来源安排任务，Executor 保留来源归属，Critic 不强制覆盖每种来源。重试耗尽可带警告发布有证据支持的部分结论，无有效证据则停止。降级结果按授权版本控制复用。详见 [Agent 与生命周期](video-enhancement-rag.md#agent-与生命周期)。

## 2026-12-14 第二阶段收尾 · YouTube 原片自动接入与并行采集

### 已实现

- 历史后端日志在 HTTP 403 前提示未找到受支持的 JavaScript 运行时。原 Java 命令未启用 Node.js。本机为 yt-dlp 2026.12.06、Node.js 22.24.0、FFmpeg/FFprobe 9.1。YtDlpUtils 仅为 YouTube 显式传入 `--js-runtimes node` 或 `node:<路径>`，支持 YTDLP_NODE_PATH，统一该分支的日志编码为 UTF-8。原有格式选择、FFmpeg 参数、公网地址检查、下载总开关及范围授权保留。
- POST /media/upload-url 首次获准导入时先登记统一 mediaId。资料走现有 sourceExecutor，下载在请求线程中执行。下载成功后写入 MinIO 并升级同一条目，下载失败可保留资料并重提链接。GET /media/source 的 downloadStatus 与 status、commentStatus 分别反映原片、资料及评论状态。网页显示原片进度和重试提示。保留已有原片映射、非 YouTube 链接和本地上传路径。

### 本轮已通过

- Maven 离线定向打包成功。OnlineSourceServiceTest 10 项、YouTubeScopeTest 3 项、YtDlpUtilsTest 2 项，共 15 项通过，0 失败、0 错误、0 跳过。使用模拟依赖和线程同步验证首次导入并行、同一 ID 关联、采集失败保留原片、模拟 403 保留资料、重试及幂等复用。参数测试覆盖 Node.js 路径、其他平台参数和回环地址拒绝。前端生产构建成功。
- 恢复本地隔离预览，沿用 ai_video_analyzer_v4_test_1214、Redis 8、ai_video_analyzer_nasa_11937 及既有测试消息主题。前端 5175 返回 HTTP 200，后端 19095 和前端代理健康检查均返回 UP。未迁移原业务库，未调整模型、OCR、混合评分或 Agent 代码。

### 尚未验收

**真实 YouTube 单链接自动下载尚未验收。** 未确认本次具备平台下载和处理许可，保留 YOUTUBE_DOWNLOAD_APPROVED=false。未验证真实 HTTP 403 是否消除，未从新链接贯通原片下载、MinIO、资料采集、索引和 Agent。本轮未执行额外本地样片端到端测试，也未以手动上传、映射或改库替代验收。

## 2026-12-15 第三阶段 · 视频知识库、跨视频检索和观点对比

基于 `04639d8`，原计划第 4 阶段随本阶段交付。[架构和配置](video-library.md)与[问题、回答全文、降级说明及证据原文](video-library-results.md)已归档。

### 实现和部署

- 知识库和成员按所有者隔离，建库、删库、添加和移除视频不改变已有媒体。网页可选 1～3 个成员提交问题，通过 SSE 查看进度，展开引用核对原文和时间。旧单视频入口保留。
- 复用已授权的上下文、索引、来源降级和原混合得分。普通问答按分数合并去重。对比先规划至多 5 个维度，最多并发处理 3 个视频，每视频一次提取至多 5 条观点。全局融合和 Critic 复核共享预算。失败重提可复用已完成的计划和 Map。
- 迁移前已备份隔离库。仅在 ai_video_analyzer_v4_test_1214 应用 V5。保留已有授权配置，未启用 YouTube 跨视频资料处理或下载。最终后端 19095 与代理健康检查均为 UP，前端 5175 返回 HTTP 200。

### 验收记录

- 后端 24 项定向测试通过，含 LibraryAnalysisTest 9 项、SourceAwareAgentTest 12 项、TaskEventServiceTest 2 项、AgentExecutionBudgetTest 1 项。后端打包和前端生产构建成功。
- 自制 3 个有中文语音的图书馆提案，另加无声空白片作负例。通过正常上传和分析接口解析，三个提案各有一个 Qdrant 视频块。库内可同时加入 4 个视频，提交 4 个或重复 ID 返回 400，库外视频返回 403。相同问题并发提交复用同一任务。第二个用户无法查看或更改他人的库、任务和 SSE。移除视频、删除临时库后媒体仍在。
- 普通问答选 45、46 和空白片 48，约 16.56 秒。两次新块摘要和一次回答，共 3 次 LLM 调用。缺少简介、评论及空白片有效内容时给出说明，返回 632 字符及 4 条 ASR、2 条 OCR 引用。
- 整体对比选 45、46、47，约 31.53 秒。一次新块摘要、一次 Planner、三次 Map、一次融合、一次 Critic，共 7 次调用。日志确认两个 Map 重叠，第三个在新块准备后执行。返回 5 个维度、6 条 ASR 引用。浏览器确认第 4 项不可勾选，引用展开可见媒体归属、证据 ID 和 01:00 回看入口。
- 原单视频流程对视频 45 的提问经原队列完成，约 5 秒，首轮校验通过。离席超过 20 分钟释放座位的回答与 ASR 一致。

### 验收边界

整体对比输出 2011 字符，超过软目标。模型错误地将第三个视频的预约时长概括为三方都有座位释放规则，Critic 漏判。后续收紧按维度篇幅提示和共同规则校验。专项追问首次因异议结构解析失败，调整解析后复用计划和三份 Map，恢复时只执行了两轮融合及复核，仍未通过，未发布专项答案。两次执行分别消耗 6 次和 4 次 LLM 调用。最终补充的按段保留机制通过定向测试，未再进行付费推理。尚不能确认新提示可稳定控制长度和消除误判。未开展联网事实核查、自适应分块或完整评测。

## 第四阶段 · 联网事实核查 · 2026-12-15

基线 `1c4b633`，见[接口、开关、预算及真实验收步骤](video-fact-check.md)。

- 单视频和知识库通过原 SSE 完成事件及已有结果触发独立核查，已完成的回答可直接追加核查。追问按需附加尾注。前端默认关闭，明确的核查意图可触发。保留原 Agent、Stuff、Map-Reduce、模型和评分逻辑。
- 最新默认值为核心事实 1 条、每条 1 组关键词、Search 最多 1 次、Top-5、Fetch 最多 1 次。未取得证据直接说明。控制台和配置模板均不含真实搜索 Key。
- 迁移前保存隔离库备份 `backups/v5-pre-checks.sql`，SHA-256 为 `1CAD79BD892CE9205F37E54139DC1325E5EBD598359D645661B1E952386D7C17`。只在 `ai_video_analyzer_v4_test_1214` 应用 V6。保留原业务库、已有媒体和向量。恢复容器后部署新 JAR，前端 5175 返回 HTTP 200，后端 19095 及代理健康检查均为 UP。
- 前一轮 27 项既有后端定向测试通过。调整预算后只运行 FactCheckerTest 的 7 项测试，使用本地 HTTP 模拟 Search/Fetch，模拟 LLM 和 Redis 操作，覆盖额外事实与关键词截断、五条候选中优选权威结果、按需抓取、空结果不重试、伪造引用、缓存、并发上限、429、超时和预算降级。前端前一轮 13 项通过，续开发定向验证 3 项，含新增的已完成回答追加与替换旧尾注。Maven 打包和 Vite 生产构建通过。
- 本机缺 Key 验证复用了第三阶段真实单视频、Stuff 和 Map-Reduce 结果，三类原回答均保持一致，尾注可重读。新预算部署后再次核对单视频无 Key 降级和旧知识库任务可读性。尚未连接真实 DeepSeek Search/Fetch，也未实际验证 Flash 对真实搜索证据的判断质量或账单。未开始自适应分块与完整评测。

## 2026-12-15 最终收尾 · 运行配置与 B站多源 Agent 验收

- 预览启动脚本 `scripts/windows-fact-preview.ps1` 不再覆盖 YouTube 下载和 YouTube 跨来源授权开关，改为统一读取根目录 `.env`。最终本机 `.env` 开启 YouTube 下载、B站导入/评论/处理/跨视频知识库使用，关闭 YouTube 跨视频知识库使用，并显式设置 `YOUTUBE_HTTP_PROXY`。保留 B站 100 条上限、最大分页、超时、去重和部分成功机制；未修改前端、表结构、Embedding、Qdrant 结构、RAG 评分、Chunk 策略或 Agent 核心逻辑。
- 复用隔离库媒体 62（BV1CVCyzWEW5，原片 `COMPLETED`，简介 98 字，访客评论 3 条）完成 MySQL → Embedding → Qdrant → 多源检索 → 知识库 Agent 回答。Qdrant 预览集合中该媒体有 TITLE、DESCRIPTION、COMMENT 共 5 个来源点；证据检索返回 1 条简介和 3 条评论；知识库 Agent 使用 STUFF 策略，1 次 LLM 调用、保留 2700 tokens，回答引用 V1E1–V1E4（1 条简介、3 条评论）。未进行 ASR/OCR、未重新下载视频、未重新执行完整评测。
- 为复用 B站在线资料且避免单视频入口强制的 ASR/OCR，本次使用现有知识库多源 Agent 路径；该路径通过既有 `LIBRARY_BILIBILI_CROSS_SOURCES` 开关访问 B站资料。未修改 Agent 核心逻辑。测试期间未清库、未重建索引；保留的测试数据包括媒体 59–62、知识库 5（用户 25，成员媒体 62）及该次任务结果。来源快照和知识库任务按现有 24 小时 TTL 清理，媒体与知识库成员保留。

## 2026-12-15 Agent 提示词优化 · 核心观点归纳与简洁性

- 仅调整 `DeepSeekUtils` 的 Planner、Executor、Critic 提示词及模式附加段落说明；未修改 Planner-Executor-Critic 架构、RAG、检索评分、数据库、向量索引、Chunk 策略、前端或模型配置。
- 默认指导：普通问题归纳 3～5 条核心观点、优先保留 3～8 条关键证据、核心结论与建议合计约 300～600 字；合并语义相近的观点和证据；同一条 conclusion 可由多条同 claim 的 evidence 支持；核心结论聚焦观点、态度、判断和广告宣称，事件只作必要背景；固定来源前缀后用（原文陈述）（广告内容）（推断）（画面显示）区分性质；suggestions 保留 0～3 条；用户明确要求详细分析或模式附加段落时允许扩展。
- Critic 在原有证据、来源、覆盖和结构检查上增加相关性、简洁性、重复和数量检查，并将反馈限制为最重要的 1～3 项；`unsupportedClaims` 仅用于整条结论无有效证据或与证据矛盾，证据绑定不完整时通过 feedback 要求补充、拆分或重绑，避免误删有证据支持的核心观点。
- 验证复用 mediaId 63（B站 BV1UeUNzNExg）已有的 VideoContext、ASR/OCR、chunks 和窗口向量，未重新下载视频、未重新执行 ASR/OCR、未重建索引。同一问题“这个视频有什么观点”的前后对比：优化前 18 条结论、18 条证据、核心文字 914 字、结构化 Markdown 1881 字符、Critic 4 项异议；最终优化后 4 条结论、7 条证据、核心文字 279 字、结构化 Markdown 921 字符、Critic 仍提示 3 项（少量细节未绑定证据、个别结论偏叙事、OCR 证据未保留）。关键观点（网吧通宵与消费、鱼油广告、保安/打工设想等）保留；最终结果仍带警告发布，证据绑定与叙事化问题仍需后续提升模型输出稳定性。
- 定向测试 12 个测试类共 63 项通过，2 项按条件跳过（MySQL 集成）；`SourceAwareAgentTest` 新增“同一合并结论绑定多条证据”回归用例。最终同题运行 7 次模型调用（26,299 输入 tokens、4,539 输出 tokens），未触发 ASR/OCR；多轮提示词迭代产生的额外调用见交付报告。项目 LLM 单价配置为 0、未配置 Embedding 单价，无法精确折算金额；本轮未调用联网核查或完整评测。
