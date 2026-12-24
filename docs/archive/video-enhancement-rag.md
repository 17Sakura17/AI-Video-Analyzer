# 第二阶段 · 单视频多源证据与来源感知 RAG

> 历史记录。文中的接口、配置、提交号和测试环境对应当时版本。现行说明见[系统架构](../architecture.md)和[本地部署](../local-setup.md)。

第五阶段已更新[视频块的切分和索引版本](video-semantic-chunks.md)。下文的五分钟块及无版本点描述历史基线。新建视频索引默认使用自适应切分，视频查询增加版本过滤，来源授权、在线点及混合评分不变。

第二阶段从 feature/video-enhancement 的 1b81b15 开始，沿用 V4 表。本文涵盖 c5160d4 的自动索引、dea5bf1 的来源级降级及后续原片接入修复。实测结果见 [修改记录](video-enhancement-changelog.md)。

第三阶段通过 [视频知识库](video-library.md) 复用本文的上下文、分块、授权快照、检索评分及配额。知识库另有 V5 迁移、跨视频授权限制与任务缓存。以下内容仍描述单视频行为。

## 数据路径和授权

- POST /media/upload-url 按登录用户和区分大小写的 YouTube 视频 ID 加分布式锁。长短链接共享同一个键。已有关联时优先返回 COMPLETED，历史同类重复记录取最新一条，不合并或删除旧数据。有效快照复用，缺失或过期时按原限流规则重新采集。
- 首次导入先提交 REFERENCE 和来源关联，再向 sourceExecutor 提交标题、简介、顶层评论采集。获准时，请求线程同时通过 yt-dlp 获取原片，计算 MD5、上传 MinIO，按用户、mediaId、平台视频 ID 和 REFERENCE 状态校验并原地升级为 COMPLETED。接口等待原片分支返回，不等待采集结束。正常路径无需手动下载、上传或配置原片映射。
- GET /media/source?id=… 分别返回 downloadStatus、status（资料）和 commentStatus。原片已就绪以数据库 COMPLETED 为准。其余状态由 Redis 临时记录 DOWNLOADING（35 分钟）或 FAILED（24 小时），无记录或 Redis 读取失败时显示 REFERENCE。临时状态不授予播放或分析权限。
- 下载或上传失败时保留已登记的 REFERENCE 和资料任务，重新提交同一链接可重试。原片入库时若条目已删除或发生竞争，清理本次上传的对象并报错。采集失败不撤销原片。若最初登记事务失败，获准的下载仍可单独保存，随后尝试补登记，补登记失败时仅有视频。资料区的“重新采集”只刷新资料。
- 如果不能从 YouTube 下载，但已有经确认可处理的同一视频，可在服务端设置可选的 `YOUTUBE_ORIGINAL_MEDIA`。格式为 `用户ID:YouTube视频ID:该用户原片mediaId`，多组用逗号分隔，重启生效。仅在来源对应关系已经核实后配置。不会通过标题、文件名或相同内容哈希推断评论归属，也不会自动寻找第三方下载地址。
- 命中原片映射时优先复用同一用户的已完成原片，MinIO 服务端复制为独立对象，保留原片哈希供已有 ASR/OCR 缓存复用。原片的资料和分析结果不变。YouTube 条目保留独立 mediaId、平台资料和评论，原有 REFERENCE 原地升级。删除任一条目不会删除另一条目的对象。该映射不授予任何模型处理权限，也不覆盖已完成的关联。
- 采集是异步的。COMMENT 需要当前快照实际有评论。快照提交后，事件监听器会对已授权的在线来源自动执行 Embedding 并按每批 16 条写入 Qdrant；每 60 秒的补偿作业补建遗漏、迟到和授权变更后的向量，查询路径仍保留缺失项补建作为补充。评论单独检索只选 COMMENT，联合分析请明确提及视频内容、简介和评论。资料刚入库时不会自动启动 Agent。
- 分析和检索先走 requireOwnedMedia，拒绝非所有者及 REFERENCE。涉及 ASR、OCR 的证据检索和追问仍需视频上下文就绪，保留 AI 配额。内容哈希可复用不含在线数据的 ASR/OCR 上下文。相同文件的不同 mediaId 无法互用带在线来源的分析结果。检索和授权均按媒体条目隔离。
- 只有管理员确认某个快照的某类资料可用于向量化、模型分析及相应结果存储后，才可配置服务端 RAG_APPROVED_SNAPSHOTS。默认空。每项格式为 `mediaId:platform:platform_video_id:fetched_at_ms:TYPE`，多项用逗号分隔。只接受 TITLE、DESCRIPTION、COMMENT。下载批准、密钥、前端勾选均不产生授权。不要把第一阶段采集的真实平台资料直接填入此配置。
- 如果实际的数据使用许可覆盖某一类资料的持续采集与处理，而不是单个快照，可以配置部署级 RAG_APPROVED_SOURCES（逗号分隔的 TITLE、DESCRIPTION、COMMENT 子集，默认空）。它对所有平台生效，仍要求资料状态 OK 且快照在 24 小时内，并且与逐快照授权相互独立。此项只记录部署方已经确认的许可，不改变平台政策，也不提供用户自助授权；个人、非商用或不公开部署同样应先确认适用条款。
- 例子仅描述自编测试数据的授权格式，`7:LOCAL:mine:1234567890000:DESCRIPTION,7:LOCAL:mine:1234567890000:COMMENT`。此例时间已过期，不能直接用于检索。LOCAL 仅是测试库中的自编样本标识。未新增平台适配器，未提供用户自助授权。变更需重启，所有共享集合的实例应使用同一数据库和同一授权配置。
- ApprovedSources.version 要求资料 OK 且 fetched_at_ms 距今小于 24 小时。逐快照和范围授权还要求条目为 COMPLETED。部署级 RAG_APPROVED_SOURCES 允许在 REFERENCE 上为已授权资料建立索引。若资料先完成而授权要求原片就绪，原片入库后可由定时补偿或按需检索补建。评论按整个快照授权。未授权来源不读取正文，独立检索返回空，联合分析跳过该来源。

### 原片运行环境

服务端通过 YTDLP_PATH 指定 yt-dlp，通过 FFMPEG_DIR 指向含 ffmpeg 和 ffprobe 的目录。YouTube 下载显式传入 `--js-runtimes node`。确保后端 PATH 可找到 Node.js 22+，或设置 `YTDLP_NODE_PATH` 为可执行文件完整路径，后端会将 `node:<路径>` 作为单个参数传入。配置变更后重启后端即可。详见 [yt-dlp EJS 说明](https://github.com/yt-dlp/yt-dlp/wiki/EJS)。YOUTUBE_HTTP_PROXY 同时用于 Data API 与 yt-dlp 下载子进程。

下载默认关闭。取得相应许可并按下节配置后，登录用户在网页提交单视频链接即可调用原接口。2026-12-15 用公开 NASA 视频完成单链路真实验证：显式传入 YOUTUBE_HTTP_PROXY 后 yt-dlp 下载成功，原片写入 MinIO 并原地升级为 COMPLETED；平台仍可能拒绝请求。

### YouTube 单链接预授权

原有 RAG_APPROVED_SNAPSHOTS 适用于单个已采集快照。如果实际授权明确允许指定视频在一段时间内采集并处理新快照，可以在服务端设置 YOUTUBE_APPROVED_SCOPES，重启后生效。默认留空，不新增权限。每项格式为 `内部用户ID:YouTube视频ID:起始Unix毫秒:截止Unix毫秒:操作`，多项用逗号分隔。操作可以是 DOWNLOAD、TITLE、DESCRIPTION、COMMENT，以 + 连接已获准的子集。不要在前端设置这些值。

- DOWNLOAD 只限定下载范围。原 YOUTUBE_DOWNLOAD_APPROVED 也必须开启，且需要事先取得实际批准。配置非空时，未匹配用户、视频或时间的下载请求只生成 REFERENCE。未配置此项时仍沿用原全局下载开关。
- 每个在线类型仅授权同一用户、同一视频在有效期内获取的快照，起始含、截止不含。原条目必须为 COMPLETED，资料为 OK，24 小时限制继续生效。按实际 mediaId 和 fetched_at_ms 形成原有索引过滤值。旧的精确快照授权独立有效，撤销时需检查两处。处理期限、第三方服务和数据清除责任须与实际批准一致。下载授权不等于在线资料的分析授权。
- 此配置只记录已获得的许可，不会向 YouTube 申请审批。上线前确认 [开发者政策 III.E、III.L](https://developers.google.com/youtube/terms/developer-policies)、[衍生指标附加条款](https://developers.google.com/youtube/terms/derived-metrics-policy)及具体批准文件。不能将评论情感分析条款直接扩展为对外部模型、向量存储、下载和音视频处理的无限制许可。
- 混合检索实际返回的命中按来源在 agent-trace 的 values 中记录 retrievalScore.类型.序号 和 retrievalQuota.类型，重复检索同名项会覆盖。纯视频短片直送上下文时没有混合得分。

## 证据和向量

SourceEvidence 包含 evidenceId、mediaId、sourceType、sourceId、content、startMs、endMs、publishedAtMs、platform 和 platformVideoId。视频定位时间与发布时间分开；平台视频 ID 与评论 ID 分别保留，评论不依赖具体平台实现。

|来源|组织方式|来源标识和时间|向量粒度|
|---|---|---|---|
|ASR|按原先语音起点归入 60 秒窗，窗内转写用换行连接|时间范围，保留原片段左闭右开起止毫秒|与 OCR 共用原五分钟视频块|
|OCR|按帧时间归入同一窗口，保留文字列表和原证据帧引用，构造证据时按行连接|时间范围，沿用窗口精度|与 ASR 共用原五分钟视频块|
|TITLE、DESCRIPTION|标题、简介各一条，忽略空正文|平台视频 ID，发布时间单列，起止为空|各一个点|
|COMMENT|每个顶层评论一条，按发布时间倒序、ID 排序，最多 1000 条|区分大小写的评论 ID，发布时间单列，起止为空|每条一个点|

视频证据 ID 由媒体、类型和范围组成。VideoChunkingService 将原始窗口按起点分到固定 300000 ms 区间，空块跳过。嵌入输入是块摘要和关键词。视频点 UUID 按媒体和块范围确定，payload 保留 mediaId、startMs、endMs。原始片段和本地向量由 Checkpoint 管理。纯视频 Agent 仍使用原 segments 契约，短视频可直接进入上下文，长视频选块后按 24000 字符预算选片并按时间排列。独立搜索与多源分析按下文做来源级排序。

在线证据 ID 同时是点 UUID，由媒体、类型、快照授权项、来源标识和全文确定。与视频点共用配置的 Qdrant 集合，Cosine 距离，向量维度须一致。payload 保存 mediaId、kind=source、sourceType、grant、platform、platformVideoId、sourceId 和 publishedAtMs，不写原文或虚构时间。视频查询排除 kind=source 以兼容旧点，在线查询按 mediaId、kind 和精确 grant 过滤。MySQL 决定可见正文，向量只提供分数。

自动索引与按需补建。快照提交后的 SourceIndexService 监听器和每 60 秒的补偿作业，通过 Qdrant scroll 按 mediaId、kind=source、grant 读取已有证据 ID，只对缺失项调用原 /embeddings 接口批量嵌入，每批至多 16 条、每条前 2000 个 Java 字符，按返回 index 对齐并 upsert；已存在的点不会重复嵌入。刷新、删除和过期由 source 清理作业与 deleteMedia 同步删除旧 grant 点。查询路径仍会补建缺失项，作为补充。关键词匹配用全文。Qdrant 不可用时视频可回落本地向量，在线数据可使用已有分数与关键词。未确认线上供应商批量限制。超长简介的后段只有词法匹配，进入 Agent 的文本还会截断。

## 检索、评分与配额

GET /analysis/evidence-search 保留 id、query，增加可选 `sources=ASR,OCR,TITLE,DESCRIPTION,COMMENT`，可取任一非空子集。仅检索在线资料时无需先完成转写，仍检查媒体归属、视频可用状态与资料处理授权。涉及 ASR 或 OCR 的搜索仍需视频上下文。页面勾选限定来源，留空自动选择。响应保留原展示字段，增加 evidenceId、mediaId、sourceId、publishedAtMs。ASR 和 OCR 分条返回，仅有播放时间的结果可跳转。

SourcePlan.forGoal 是 Planner 与搜索共用的规则。默认 ASR 和 OCR，语音、画面、标题、简介和观众问题可单独选源。“视频观点与观众反馈的区别”选择 ASR、OCR、COMMENT。评论优先要求出现观众意图且没有比较或视频内容意图。追问取最后的当前问题。生成新标题、简介等创作措辞有单独判断。规则无法覆盖所有否定、歧义及多语种表达。检索规划模型仍生成 semanticQuery、keywords 和 visualKeywords，失败用原问题和分词回退。

记 S 为语义余弦，K(x) 和 V(x) 分别为普通词与视觉词对文本 x 的命中比例。词和文本转小写、去空白，按去重后的非空词计算包含率，空词表为零。Qdrant 视频通道请求前 6 个分数，其他块用本地余弦。对包含所需通道的非空块评分，保留前 3 块。

|候选|公式|
|---|---|
|双视频通道块 C|0.60 S + 0.25 K(摘要、关键词、转写) + 0.15 V(OCR)|
|只选 ASR 的视频块 C|0.40 S + 0.60 K(转写)|
|只选 OCR 的视频块 C|0.40 S + 0.60 max(K(OCR), V(OCR))|
|窗口 P|0.55 C + 0.25 A + 0.20 O|
|ASR 证据|0.70 P + 0.30 K(窗口转写)|
|OCR 证据|0.95 × (0.70 P + 0.30 max(K(窗口文字), O))|
|标题、简介|0.85 × (0.60 S + 0.40 K(全文))|
|评论|w × (0.60 S + 0.40 K(全文))，观众优先 w=1.15，其他 w=0.80|

A 为窗口转写的普通词命中比例，O 为窗口 OCR 的视觉词命中比例。仅 OCR 通道时 O 取视觉、普通词命中比例的较大值。未选通道的 A 或 O 置零。视频 S 仍来自共享摘要，独立检索限制候选、词法评分和返回内容。窗口同分时较早者先。所有命中按加权分稳定降序合并，再逐项检查来源上限，无二次大模型重排。

- 单源最多 8 条。联合召回最多 8 条，标题、简介各预留 1 条，评论通常 3 条，观众优先 4 条。剩余槽位给视频，只选一种视频通道时全给该通道，两个都选时平分，奇数额外一条给 ASR。空位不跨来源补齐。
- 默认视频搜索为 ASR 4、OCR 4。视频与评论比较为 3、2、3。五类显式联合为 ASR 2、OCR 1、标题 1、简介 1、评论 3。评论数量增大不会改变配额。没有最低相似度阈值，候选不足时可能召回弱相关证据。

## Agent 与生命周期

1. SourceResolution 区分请求来源、可用来源和不可用原因，保留授权快照版本。SourceSupport 要求至少两个字母或数字，且占非空白字符的一半以上。缺授权、过期、空正文或缺少可用 ASR/OCR 时跳过对应来源。所有请求来源均不可用时终止。只请求评论时不会用视频猜测评论。
2. Planner、Executor、Critic 仅针对可用来源工作。在线证据按条截断，评论最多 1000 字符，其他最多 3000。多源结论区分【视频原文】【作者陈述】【观众观点】。不强制引用全部来源，缺少不可用来源不会单独触发重规划。程序复核引用 ID、来源、时间、原文及结论绑定，模型核查语义和归属。重试耗尽仍未通过时保留警告，剔除不受支持或被 Critic 否定的结论及无效引用。仍有有效结论和对应证据且满足结构要求时可发布部分结果，否则失败。sourceNotes 在 Markdown 末尾说明实际使用、未请求、不可用及未采用的来源。普通问题默认归纳 3～5 条核心观点、优先保留 3～8 条关键证据、核心结论与建议合计约 300～600 字；语义相近的观点和证据合并，同一条 conclusion 可由多条同 claim 的 evidence 支持；核心结论聚焦观点、态度和广告宣称，事件只作背景；固定来源前缀后用（原文陈述）（广告内容）（推断）（画面显示）等二级标签区分性质。这些数量与篇幅是默认指导，用户明确要求详细分析或模式附加段落时允许扩展。
3. 计划、草稿、结果按媒体、目标及模式保存 Checkpoint。联合请求降级为纯视频时，空快照可在授权版本仍为空时复用。版本变化后旧结果失效。在线产物不写通用 ai_summary。历史 Checkpoint 和备份需独立管理。时间覆盖率只对有时间的引用计算，全部无时间时返回 0。
4. 刷新在原 MySQL 事务内清空旧字段和评论，提交后清理旧授权点。新快照按当前有效的来源授权自动索引。删除媒体依靠外键级联及原 deleteMedia 清理该媒体所有点。过期即时拒读，原定时任务清资料。另有每 60 秒固定延迟的作业按有效授权集合删除失效 source 点，重试失败清理并覆盖迟到写入。MySQL 与 Qdrant 是最终一致，跨库没有分布式事务。单条评论的独立编辑/删除没有应用接口，直接修改数据库而不更新快照版本不在该机制覆盖范围。
5. 回退时先撤销在线授权，保持 Qdrant 可用并让清理任务执行，确认 source 点已清理。保留 V4 资料清理与权限控制。若回退到旧程序，需隔离新格式的 Agent 检查点、缓存和历史结果，并重新打包。多实例共享集合须同步配置，避免各实例互相清理。

## 测试入口

在 server 目录运行 `mvnw.cmd -o package`（需已有依赖）。MySQL 事务测试要求 SOURCE_TEST_DB_URL 指向独立的 `jdbc:mysql://localhost:3307/ai_video_analyzer_v4_test_数字?参数`，另需 DB_USERNAME、DB_PASSWORD。再设置 SOURCE_QDRANT_TEST=true 和对应 QDRANT_API_KEY 可运行真实 Qdrant 集成测试，固定回环地址 6333，随机 phase2_test_ 集合，清点后保留空集合。未提供这些条件时相应测试跳过。前端在 client 执行 `npm.cmd test` 和 `npm.cmd run build`，扩展在根目录执行 `node --test extension/tests/*.test.js`。不要直接将默认环境的冒烟脚本当作独立测试库运行。
