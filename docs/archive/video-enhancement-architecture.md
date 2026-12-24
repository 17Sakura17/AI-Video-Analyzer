# 第一阶段架构与使用

> 历史记录。文中的接口、配置、提交号和测试环境对应当时版本。现行说明见[系统架构](../architecture.md)和[本地部署](../local-setup.md)。

后续实现见[第三阶段视频知识库](video-library.md)和[第四阶段联网事实核查](video-fact-check.md)。联网核查直接读取已发布回答及其引用，不参与视频召回、向量化或 Agent 校验。

> 本页记录第一阶段行为。第二阶段沿用这里的链接导入、下载限制和 V4 表。检索、授权、Agent 与索引清理见 [单视频多源证据与来源感知 RAG](video-enhancement-rag.md)。

## 现有链路

- Vue 的 App.vue 和浏览器扩展都调用 POST /media/upload-url。原实现由 MediaIngestService 调用 YtDlpUtils 校验公网地址，yt-dlp 以单视频模式下载临时 MP4，计算 MD5，上传 MinIO，写 media_files，最后清理临时文件。旧 WEB_ 文件名使用随机临时文件名，数据库不保存平台原链接，因此无法可靠补录旧条目。
- 普通上传走 /media/upload。分片通过 init-upload、upload-chunk、upload-status、complete-upload，ChunkUploadService 使用 Redis 记录进度和完成凭据，Redisson 防止重复合并，MinIO 存对象。MediaService 将 MD5 持久化并缓存。相同内容可在下游复用解析，不保证上传时省去重复对象。
- AnalysisController 鉴权后通过 AnalysisDispatchService 做配额、幂等和 RocketMQ 投递。VideoAnalysisConsumer 使用分布式锁，AiService 协调上下文构建、复用与结果保存。VideoContextService 并行处理分段 ASR、FFmpeg 取帧与 OCR，按 60 秒对齐。VideoChunkingService 以 5 分钟为单位做摘要和向量。
- VideoEvidenceRetrievalService 以语义 0.60、关键词 0.25、视觉词 0.15 排序，取前三块再选原始片段。Qdrant 按 mediaId 过滤，故障时有本地向量回退。AgentLoopService 执行 Planner、Executor、Critic、证据与结构约束和预算控制。检查点由 AgentCheckpointService 管理，TaskEventService 负责进度事件。已有 EvidenceVerificationService 处理视频内证据。未发现原有 YouTube Data API、评论表、跨视频知识库或联网事实核查实现。

## 本轮新增路径

1. 登录后在 WEB LINK 输入 YouTube watch、youtu.be、shorts、live 或 embed 单视频 URL。后端解析平台 ID，不访问用户指定的 API 主机。其他平台继续原流程。
2. 默认创建 REFERENCE 条目。media_files 保存内部 id、user_id、用户提供的视频 ID 组成的名称和空 file_path，无视频文件。服务端 requireOwnedMedia 拦截播放、转写、分析等请求。浏览器扩展遇到此状态会提示转到网页。若已获 YouTube 事先书面批准且启用下载，则原下载成功后再附加来源，来源登记故障不会撤销视频。此模式仍依赖实际下载成功。
3. 每个条目间隔至少 30 秒，配置密钥后以 Redisson 限制每用户每分钟 10 次。独立双线程池，等待队列 8。先调用 [videos.list](https://developers.google.com/youtube/v3/docs/videos/list) 并单独保存标题、简介、频道显示名和发布时间。随后调用 [commentThreads.list](https://developers.google.com/youtube/v3/docs/commentThreads/list)，按时间获取顶层 [评论](https://developers.google.com/youtube/v3/docs/comments)，使用 plainText、每页至多 100、nextPageToken、按评论 ID 去重及 20 页保护。单请求总超时 10 秒，不跟随重定向。只向固定 Google 服务发送密钥请求头。
4. 评论失败保留已采集页面，写入失败回滚本批评论，已落库的视频资料仍可见。使用 attempted_at_ms 避免迟到结果覆盖新请求。超过 5 分钟未完成的任务由清理作业标为失败或部分失败，可手动重试。用户刷新会先清空旧快照，重新获取，失败时旧数据不再展示。没有自动重试或自动续抓。重复提交链接与原导入一致，可创建多条媒体。
5. 资料库展开 YouTube 区域，查看原视频、作者、发布时间、简介及评论。每页显示 10 条，Vue 以文本展示，未将评论交给 Markdown 渲染、Agent、Redis 资料列表或 Qdrant。资料时间均为 Unix 毫秒，不表示视频内位置。

## MySQL 与接口

Flyway V4 只新建两张 InnoDB 表。online_video_sources 以 media_id 为主键，外键关联 media_files.id。字段包括 platform、platform_video_id、original_url、title、description、author、published_at_ms、status、comment_status、attempted_at_ms、fetched_at_ms，按采集时间索引。online_video_comments 以 media_id 和区分大小写的 comment_id 为联合主键，另存 content、like_count、published_at_ms，按媒体及发布时间索引。两层外键 ON DELETE CASCADE。所有权取自 media_files.user_id。列表只增加来源标记。没有变更原表结构。

|接口|行为|
|---|---|
|POST /media/upload-url?url=… 和 GET /media/list|沿用 Result 与 MediaSummary，增加可空 sourcePlatform。YouTube 为 YOUTUBE。status 可为 REFERENCE，实际视频仍为 COMPLETED。推荐用表单提交 URL。|
|GET /media/source?id=…&offset=0&limit=20|返回 mediaId、platform、platformVideoId、originalUrl、status、commentStatus、fetchedAtMs、video、comments、hasMore。offset 为 0–1000，limit 为 1–100，禁止缓存。|
|POST /media/source/refresh?id=…|重新采集，返回空成功体，状态从 GET 读取。未配置密钥 503，重复刷新 429。|
|DELETE /media/delete?id=…|原删除接口同时清除本地来源和评论，不改变 YouTube 数据。已下载条目还会执行原媒体删除流程。|

均经 /media/** 拦截器及现有 Bearer 身份验证。读取和刷新需拥有该媒体。未登录 401，非所有者 403，无来源 404。业务状态包括 NEW、NO_KEY、PENDING、OK、EXPIRED、UNAVAILABLE、DENIED、QUOTA、RATE_LIMITED、FAILED，评论还可返回 DISABLED、SKIPPED 或 PAGE_LIMIT。参见 [YouTube 错误定义](https://developers.google.com/youtube/v3/docs/errors)。

## 配置

在 [Google Cloud](https://console.cloud.google.com/apis/library/youtube.googleapis.com) 启用 YouTube Data API v3，创建仅可调用该 API 的服务端密钥，条件允许时限制出口 IP。按 [Google 建议](https://docs.cloud.google.com/docs/authentication/api-keys-best-practices) 保管密钥。仅在本机根目录 .env 填写真实值，或给后端进程注入同名变量，不使用 VITE_ 前缀。示例文件保持空值。

```dotenv
YOUTUBE_API_KEY=
YOUTUBE_MAX_COMMENTS=100
YOUTUBE_PAGE_SIZE=100
YOUTUBE_HTTP_PROXY=
YOUTUBE_DOWNLOAD_APPROVED=false
```

数量限制为每次采集 0–1000，0 仅取视频资料。无密钥也可登记链接，显示 NO_KEY，不自动使用模拟数据。Windows 使用 scripts/windows-local.ps1 读取 .env。修改后重新启动后端，旧的 NO_KEY 条目可手动重新采集。独立启动 Java 时需自行注入环境变量。Start-AI-Video-Analyzer.cmd 使用 server/target 下的 JAR，改源码后需先在 server 下执行 mvnw.cmd package。正常启动会自动迁移配置所指向的库，操作前确认独立备份可用。

### 分页与联网验证

- YOUTUBE_PAGE_SIZE 限制单次 Google 请求的条数，范围 1–100，默认 100。每页最多请求剩余需要的数量。优先读取 textDisplay，空白时尝试 textOriginal。两个字段都为空的记录和重复 ID 不占用有效评论名额。没有下一页、达到数量上限或触发 20 页保护时结束。每页日志只报告页序、请求数、返回数、空正文数、重复数和累计有效数。
- YOUTUBE_HTTP_PROXY 可填无认证信息的 HTTP 代理地址，用于 YouTube 客户端和 yt-dlp 下载。未指定时，Windows 本地启动脚本会在已配置密钥的情况下尝试复用系统为 youtube.googleapis.com 配置的回环 HTTP 代理。不要把密钥写进代理地址。
- 真实验收前先确认 127.0.0.1:5173 的前端代理连接独立测试后端和测试库。后端配置真实密钥、100 条上限、关闭下载，建议将单页大小设为 60 以验证翻页。在项目根目录运行 `node scripts/youtube-live-check.mjs --refresh`。脚本会在当前后端注册一个随机测试账号、登记公开视频并消耗真实 API 配额，保留测试记录。脚本不会自动切换数据库。
- 脚本验证视频资料、每页 10 条的本地接口、评论字段、ID 唯一性及第 101 条为空。带 --refresh 时等待 31 秒再刷新，报告两个快照中相同 ID 的数量。公开评论会随时间变化，交集可能少于 100。网页可从 WEB LINK 导入相同地址，在资料库展开完整简介并翻页。

## 数据治理

核对日期为 2026-12-14。依据 [YouTube 开发者政策 III.E.1、2、4](https://developers.google.com/youtube/terms/developer-policies)：

- 本轮仅用 API Key 获取公开非授权数据。限量临时保存，最迟 30 个日历日内刷新或删除，并尽量与源端一致。本实现 24 小时后拒绝读取快照，运行时每分钟清除过期字段和评论，启动时也会执行。用户原始链接和从中解析的 ID 随条目保留。源端修改不会实时推送，可手动刷新。
- 提供本地删除入口。用户要求删除时应尽快处理，最迟 7 个日历日内完成。删除本地条目不影响 YouTube。尚未接入 OAuth，如扩展到授权数据需另行实现撤权和删除机制。
- 长期停机、备份、binlog 及副本不会由应用作业清理。上线前应建立独立清理与监测、备份保留和恢复后清理规则，处理第三方删除请求，补齐用户协议、隐私政策、来源标识及相关审查。禁止将本次实现视为已通过平台合规审核。
- 下载和存储 YouTube 音视频需事先取得 YouTube 书面批准。开关仅控制识别到的直链，不能覆盖任意第三方链接重定向。上线仍需出口管控。跨内容所有者聚合和衍生指标有限制，不能默认将这些 API 数据送入后续分析。
