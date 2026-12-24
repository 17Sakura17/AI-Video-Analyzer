# 第七阶段 · B 站普通投稿接入

> 历史记录。文中的接口、配置、提交号和测试环境对应当时版本。现行说明见[系统架构](../architecture.md)和[本地部署](../local-setup.md)。

基线 `8dfe8ff`。本阶段只做了离线验证。公开链接、可播放状态、历史下载记录和服务端配置均不能证明已有采集及后续数据处理权限。

## 方案和边界

| 路径 | 优点 | 限制 |
| --- | --- | --- |
| yt-dlp 评论插件 | 可复用已有提取器的分页迭代，离线原型已验证限量停止 | 需要拦截内部方法才能区分业务失败与空页，还要管理插件分发、子进程及异常退出后的部分结果 |
| Java 评论客户端（采用） | 与 YouTube 共用 OkHttp、Jackson、后台线程和保存协议。逐页检查 HTTP、业务码、剩余时间和有效条数 | 依赖获准使用的接口及有效稿件编号。接口变动需要重新核对字段和权限 |

视频和元数据继续使用 [yt-dlp 2026.12.06 的 BiliBiliIE](https://github.com/yt-dlp/yt-dlp/blob/2026.12.06/yt_dlp/extractor/bilibili.py)。[Nemo2011 项目](https://github.com/Nemo2011/bilibili-api) 已公告停止维护，未引入其 SDK。分页字段参考[社区评论接口说明](https://github.com/pskdje/bilibili-API-collect/blob/main/docs/comment/list.md)。社区资料不能代替平台许可或可用性保证。请先核实[平台使用协议](https://game.bilibili.com/licence/h5/)、[开放平台协议](https://open.bilibili.com/agreement/developer-service)和实际授权范围。

## 配置

全部权限开关默认关闭，配置作用于整个部署。若权限仅覆盖特定账号或稿件，应先限制部署的使用范围，不要直接全局启用。

| 环境变量 | 默认值 | 用途 |
| --- | --- | --- |
| BILIBILI_INGEST_APPROVED | false | 允许导入 B 站视频、保存元数据及刷新。关闭时拒绝已识别的 B 站链接 |
| BILIBILI_COMMENTS_APPROVED | false | 另行允许读取和保存顶层评论，须同时允许导入 |
| BILIBILI_PROCESSING_APPROVED | false | 允许已完成视频的在线资料参与向量化和分析。仍需现有 RAG_APPROVED_SOURCES 或 RAG_APPROVED_SNAPSHOTS 授权 |
| LIBRARY_BILIBILI_CROSS_SOURCES | false | 跨视频知识库使用在线资料的额外条件 |
| BILIBILI_MAX_COMMENTS | 100 | 0 禁用，最大 100 条有效顶层评论 |
| BILIBILI_MAX_PAGES | 10 | 1 至 20 页 |
| BILIBILI_TIMEOUT_MS | 30000 | 一次评论任务共用的请求时间预算，100 至 120000 毫秒 |

采集开关控制新请求。关闭采集不会立即清除存量快照或撤销模型处理授权。停止模型处理时需同时关闭处理授权。原片的 ASR、OCR 和用户主动发起的视频分析仍适用原业务规则。

## 导入与状态

1. 复用链接上传入口。普通 BV、av 视频及 b23.tv 短链通过单视频识别，保留分 P 标识。下载时关闭 yt-dlp 评论采集，仅输出指定元数据。刷新根据已存 BV 和分 P 生成规范地址，再核对提取结果。元数据解析失败时保留已下载视频。
2. 从 yt-dlp 的 `_old_archive_ids` 读取 `bilibili <aid>_part<N>`，检查分 P。此字段是内部兼容信息，升级 yt-dlp 时应复测。缺失或无法确认时不猜测 aid，不请求评论。不同分 P 可能共享同一稿件评论区。
3. `sourceExecutor` 执行评论请求。Java 对固定域名的 `/x/v2/reply` 使用稿件 aid 和页码，按热度读取（sort=2），每页最多请求 20 项。保持页大小固定，避免偏移变化。达到目标立即返回，不发下一次请求。末页可能附带额外记录。只映射顶层 ID、非空正文和发布时间，按字符串 ID 去重，秒转毫秒。忽略附带的嵌套回复、用户信息及点赞字段，不请求弹幕或回复详情。
4. Java 不读取浏览器 Cookie，不继承 yt-dlp 的会话，不重试或跟随重定向。若实际需要登录，应停止并核实授权的认证方式。视频下载仍使用已有 yt-dlp 配置。
5. `online_video_sources` 和 `online_video_comments` 沿用原表及 24 小时清理策略。`like_count` 使用非空占位 0，B 站界面隐藏。刷新沿用原有 begin 逻辑，替换旧快照。评论失败时保留本次已保存的视频、简介和有效评论。
6. `finish` 事务提交后发送到现有索引监听器。仅在开启向量库且快照获准时增量写入，保留定时补偿。启用授权后即使没有发起问答也可能产生模型费用。

2026-12-15 未登录实测：`sort=0` 返回空 page/replies，`sort=2` 只返回 3 条顶层评论且后续页为空。客户端因此按热度读取并把结果记为 PARTIAL；不读取浏览器 Cookie，也不绕过登录限制。获取更多评论需要另行核实并配置获授权的认证方式。

| 评论状态 | 含义 |
| --- | --- |
| OK | 达到目标或到达已知末页，有有效评论 |
| EMPTY | 首页成功、根评论计数为零且列表为空 |
| UNKNOWN | 缺少可靠的稿件编号、响应不明确或没有可用正文 |
| PARTIAL | 已有有效评论，后续失败、超时、分页异常或触及页数限制 |
| DISABLED / DENIED / RATE_LIMITED | 评论区关闭、拒绝访问或请求受限 |
| TIMEOUT / FAILED / PAGE_LIMIT | 无有效评论且发生超时、错误或达到页数上限 |
| SKIPPED | 未获准采集评论或数量设为零 |

## 离线回归

- 服务端从 server 目录执行 `mvnw.cmd -o "-Dtest=BilibiliClientTest,BilibiliMetadataTest,BilibiliPersistenceTest,OnlineSourceServiceTest,YouTubeClientTest,YouTubeScopeTest,YtDlpUtilsTest,SourceIndexServiceTest,SourceAwareAgentTest,LibraryAnalysisTest" package`。本地 HTTP 模拟 120 条时只请求 5 页，另覆盖重复 ID、空文本、未知响应、权限拒绝、超时和部分成功。
- MySQL 集成用例仅在设置 PHASE7_TEST_PASSWORD 时启用，固定使用 127.0.0.1 的 13377 端口、phase7 用户及 ai_video_analyzer_phase7 专用空测试库。测试会运行现有 Flyway 迁移及过期清理，禁止连接业务数据。使用真实 Spring 事务和 Mock Embedding、Mock Qdrant，检查未授权、回滚、成功提交及过期。
- 客户端从 client 目录执行 `npm test` 和 `npm run build`。来源面板复用原有分页、刷新和轮询。
- 完整 100 条评论的真实验收仍待获得登录授权；当前未登录访客只能取得 3 条。后续先在隔离环境关闭模型及向量服务，用指定稿件核对元数据、稿件绑定、登录要求、正常空页、错误码、请求数和分页终止。未验证前不承诺更多评论可用性。

## 2026-12-15 最终收尾验收

操作者已确认最终授权范围：导入、评论、处理和跨视频知识库使用开关均开启；`LIBRARY_YOUTUBE_CROSS_SOURCES` 保持关闭。复用隔离库媒体 62（BV1CVCyzWEW5，完整视频已入库，简介 98 字，访客评论 3 条）完成 MySQL → Embedding → Qdrant → 多源检索 → 知识库 Agent 回答。证据检索返回 1 条 DESCRIPTION 和 3 条 COMMENT；Agent 回答引用 V1E1–V1E4，未进行 ASR/OCR、未重新下载视频、未修改 Agent、RAG 评分或 Chunk 策略。未登录评论仍只有 3 条，代码保留 100 条上限、最大页数、超时、去重和 PARTIAL 状态。
