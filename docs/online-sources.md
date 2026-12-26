# 在线原片和平台资料

[项目首页](../README.md) · [部署与配置](local-setup.md) · [下载队列](download-governance.md)

以「把讲者的说法和评论区的反应放在一起看」为例。播放视频需要原片，引用评论还需要取得评论、核验可用范围和采集时间。即使已有原片，评论也可能缺失。

## 接入方式

| 入口 | 原片 | 标题、简介与评论 |
| --- | --- | --- |
| 本地上传 | 上传到 MinIO | 本地文件没有对应平台评论。 |
| YouTube | 可通过 `YOUTUBE_ORIGINAL_MEDIA` 关联同一用户已有原片，或在获准后用 yt-dlp 下载。仅登记链接和资料时返回 `REFERENCE`。 | 配置 `YOUTUBE_API_KEY` 后按需调用 Data API，默认最多保留 100 条有效顶层评论。原片获取与资料采集可并行。 |
| B 站普通投稿 | 默认关闭。具备权限后由服务端通过 `BILIBILI_INGEST_APPROVED` 控制导入。 | 从导入结果提取元数据，评论采集另受 `BILIBILI_COMMENTS_APPROVED` 控制。平台未提供评论时不推断观众态度。 |
| 其他支持的链接 | 进入导入队列，由 yt-dlp 处理获准的原片。 | 不保证具备平台资料。 |

可用配置项见根目录的 [.env.example](../.env.example)。实际凭据仅在本机 `.env` 或受控环境变量中配置。变更后重启相关实例，并保持各实例配置一致。

## 导入与状态查询

向 `POST /media/upload-url` 提交 `url`。YouTube 可选 `importType`，默认 `AVAILABLE` 根据原片可用性选择。`REFERENCE` 请求仅登记链接与资料，`ORIGINAL` 请求原片。已有可用结果时可以直接返回 `mediaId`，后台导入使用 `importTaskId`。

- `GET /media/imports/{id}/events` 订阅导入进度。连接中断后，使用 `GET /media/imports/{id}` 回查任务。
- 回执中 `cancellable` 为真时，可用 `DELETE /media/imports/{id}` 取消。进入保存阶段后不能取消。
- 需要远程下载时，服务端通过 yt-dlp 配置网络超时、普通重试及 HLS/DASH 分片重试。同一任务在相同持久目录重试时，支持[按字节或已完成分片继续下载](download-governance.md#同机断点续传)。复用有效原片、仅采集资料或消息重投时不扣新的下载令牌。

[接口定义](../server/src/main/java/com/example/server/controller/MediaController.java) · [导入策略](../server/src/main/java/com/example/server/service/VideoImportDispatchService.java) · [下载参数](../server/src/main/java/com/example/server/utils/YtDlpUtils.java)

## 什么资料可以交给模型

配置项用于记录已经获得的权限。导入、采集、向量化及跨视频分析有各自的检查。默认关闭的能力应在确认适用范围后按需开启。

| 检查 | 服务端行为 |
| --- | --- |
| YouTube 原片 | `YOUTUBE_DOWNLOAD_APPROVED` 默认关闭。若配置了 `YOUTUBE_APPROVED_SCOPES`，还会按所属用户、平台视频 ID、有效期及 `DOWNLOAD` 动作校验。 |
| 快照与来源 | [ApprovedSources](../server/src/main/java/com/example/server/source/ApprovedSources.java) 要求资料状态为 `OK`、快照在 24 小时内，并按来源检查处理范围。空评论不会产生证据。 |
| 模型处理 | `RAG_APPROVED_SNAPSHOTS` 限定具体快照。`RAG_APPROVED_SOURCES` 是部署级设置，对所有平台生效。YouTube 也支持按动作和期限授权。B 站还要求原片就绪及 `BILIBILI_PROCESSING_APPROVED`。 |
| 知识库资料 | 平台资料另受 `LIBRARY_YOUTUBE_CROSS_SOURCES` 与 `LIBRARY_BILIBILI_CROSS_SOURCES` 限制，默认均关闭。即使开启，前面的授权检查仍然生效。 |

当检索不到评论时，先看资料采集状态、评论数量和快照时间，再看模型处理范围及知识库开关。若用户只要求语音，来源路由也会排除评论。资料的发布时间不能用作视频内的跳转时间。

[YouTube 范围校验](../server/src/main/java/com/example/server/source/YouTubeScope.java) · [资料采集](../server/src/main/java/com/example/server/source/OnlineSourceService.java) · [知识库权限](../server/src/main/java/com/example/server/service/VideoLibraryService.java)
