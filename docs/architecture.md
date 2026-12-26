# 从视频接入到证据回看

[首页](../README.md) · [源码与测试](development.md) · [在线资料权限](online-sources.md) · [下载限流与恢复](download-governance.md)

Web 工作台和 Chrome 扩展共用 Spring Boot API。控制器受理请求，消费者在后台执行。用户可以先把视频加入资料库，再对同一份视频提出不同问题。

## 视频如何入库

```mermaid
flowchart TD
    A["本地文件"] --> B["分片写入 MinIO，Redis 记录进度"]
    B --> C["按上传 ID 合并，保存媒体和回执"]
    D["在线链接"] --> E{"已有媒体满足本次请求？"}
    E -->|是| F["复用媒体记录"]
    E -->|否| G["保存导入任务，投递至导入主题"]
    G --> H["消费者复查原片、配额和采集权限"]
    H --> I{"需要联网获取原片？"}
    I -->|否| O["复用原片或只登记资料"]
    I -->|是| P["锁定任务目录，校验来源和本地状态"]
    P -->|可续传| Q["yt-dlp 续传字节或分片"]
    P -->|无有效进度| R["从头下载"]
    Q --> S["校验文件并结算本次流量"]
    R --> S
    H --> J["按平台获取可用资料"]
    S --> K["持久化媒体和导入回执"]
    O --> K
    J --> K
    C --> L["个人资料库"]
    F --> L
    K --> L
```

- **本地文件**　服务端先写入分片再记录状态。合并受 Redisson 锁保护。合并成功但响应丢失时，按用户和上传 ID 查回已有记录并恢复回执。[合并服务](../server/src/main/java/com/example/server/service/ChunkUploadService.java) · [V9 唯一约束](../server/src/main/resources/db/migration/V9__chunk_upload_receipt.sql)
- **YouTube**　可将已有原片与链接关联。需要新原片且具备权限时，下载与资料采集可并行。只登记资料的记录保留 `REFERENCE` 状态，无法提供原片语音或画面证据。
- **B 站与其他链接**　共用导入队列。B 站普通投稿通过独立开关控制接入，取得元数据后再按配置采集评论。[导入调度](../server/src/main/java/com/example/server/service/VideoImportDispatchService.java) · [媒体入库](../server/src/main/java/com/example/server/service/MediaIngestService.java)

### 在线下载中断时

RocketMQ 重投沿用原任务 ID。消费者先获取视频锁、用户并发名额及本机目录锁，确认上一下载进程已退出，补记上一次尚未入账的媒体字节，然后才递增尝试次数。先复查已入库原片与导入回执，再检查上次已下载、尚未保存的完整文件。需要联网时，yt-dlp 重新解析原始链接，校验选中的媒体版本和临时文件摘要，通过原生续传机制继续下载。不同机器各用本地磁盘，无法共享断点。

可重试错误保留任务目录。保存成功、取消或最终失败后触发清理。定时扫描会跳过活跃任务和等待重试的任务。MySQL 保存任务状态和流量，磁盘保存断点，Redis 继续负责准入与互斥。[续传条件、计费边界和复现方式](download-governance.md#同机断点续传)

## 问题如何变成可核对的引用

以「讲者承诺了 15 万元收益吗？观众如何理解？」为例。讲者的话、画面上的演算和评论中的追问需要分开引用。

1. **决定策略与来源。** [StrategyRouter](../server/src/main/java/com/example/server/service/StrategyRouter.java) 联合选择分析策略和所需来源。[SourcePlan](../server/src/main/java/com/example/server/service/SourcePlan.java) 合并用户的明确限制。路由超时或策略与视频数量不符时使用规则回退。服务器按视频核对归属与资料快照。
2. **补齐片内证据。** 需要原片时，优先复用可用的上下文和索引。[VideoContextService](../server/src/main/java/com/example/server/service/VideoContextService.java) 用独立线程池处理语音与关键帧，按时间合并转写和 OCR。系统记录识别失败的时段或帧时间，供最终报告说明。
3. **先定位内容块，再选原句。** [语义分块器](../server/src/main/java/com/example/server/service/SemanticChunkPlanner.java) 默认比较相邻 60 秒窗口，目标块长 5 分钟。规划超时退回固定分块。语音和画面同时启用时，[检索服务](../server/src/main/java/com/example/server/service/VideoEvidenceRetrievalService.java) 按语义 60%、文本 25%、画面 15% 计算块分。展开前 3 个块后再为片段排序。在线资料按来源权重和配额参与筛选。
4. **核对结论。** 讲者的原话可以定位到视频时间戳，评论保留平台出处。如果评论不可用，报告说明缺少观众证据。评论中的疑问本身无法证明讲者承诺过收益。

| 策略 | 检索与生成的顺序 | 核对方式 |
| --- | --- | --- |
| Stuff | 检索证据，生成一次回答 | Java 校验引用。路由和检索规划可能另有模型调用。 |
| [Planner–Executor–Critic](../server/src/main/java/com/example/server/service/AgentLoopService.java) | 初检、规划、执行、评审 | 按缺口调整计划、补查证据或重写草稿。 |
| [Map–Reduce](../server/src/main/java/com/example/server/service/LibraryAnalysisService.java) | 先确定共同比较维度，再逐片检索、并行提取、汇总 | [LibraryReasoning](../server/src/main/java/com/example/server/service/LibraryReasoning.java) 核对视频归属和引用，按需修订争议段落。 |

## 分钟向量如何参与片段评分

所有需要两级检索的场景都由[视频检索服务](../server/src/main/java/com/example/server/service/VideoEvidenceRetrievalService.java)的 `rank()` 统一选择内容块、计算片段分。**默认开启分钟向量复用**，只影响入选块内的片段排序。第一层召回、在线资料评分和来源授权保持不变。

| 使用场景 | 查询与检索入口 | 如何使用结果 |
| --- | --- | --- |
| 知识库 Stuff 和 Map–Reduce | `sharedQuery()` 生成问题向量，`ranked()` 逐片取证 | 多片共用问题向量，按来源权重和配额选择证据。 |
| 单视频搜索、追问工具、包含在线资料的 PEC | `search()` 根据改写后的查询构建向量，再调用 `ranked()` | 返回带时间戳的原文和获准使用的在线资料，保留各自出处。 |
| 仅使用视频内容的长视频分析，包括 PEC 初检和补证 | `retrieve()` 使用本轮改写后的查询向量 | 按相关性挑选片段，在 24,000 字符预算内保留证据，最后按时间顺序交给模型。 |

仅使用片内证据组装上下文时，如果最后一个片段的结束时间不晚于视频第 5 分钟，[上下文服务](../server/src/main/java/com/example/server/service/LongVideoContextService.java)直接选用原片段。只查询平台资料时同样跳过视频两级检索。Critic 请求补证时，系统结合原问题和反馈重新检索，优先保留指定时间戳附近的证据。

1. **保存窗口向量。** 分块器按片段起始时间归窗，默认每窗 60 秒。同一窗口可以包含多条片段。窗口优先拼接口播，没有有效口播才使用 OCR。语义分块成功时，[检查点服务](../server/src/main/java/com/example/server/service/AgentCheckpointService.java)将窗口向量保存在 MySQL 的 `media:windows:v1` 检查点。
2. **按原时间轴查找。** 选出最多 3 个块后，[窗口评分器](../server/src/main/java/com/example/server/service/SegmentWindowScoring.java)从完整时间轴恢复窗口，复用分块器的文本拼接、2,000 个 Unicode 码点截断和模型加文本的缓存键。对每部视频，每次检索最多读取一次窗口检查点。一个窗口的余弦相似度只算一次，供窗内有有效口播的候选片段共用。
3. **计算片段分。** 当来源允许 ASR、片段有有效口播、索引版本和向量都有效时，使用下表中的 W30 权重。窗口相似度直接参与第二层计算，无需另建片段索引或再次请求向量模型。

| 评分条件 | 所属块得分 | 问题与窗口的余弦相似度 | ASR 词项匹配 | OCR 词项匹配 |
| --- | ---: | ---: | ---: | ---: |
| W30 命中语音窗口 | 30% | 30% | 25% | 15% |
| C2 关闭或回退 | 55% | 0% | 25% | 20% |

仅查画面时不会读取语音窗口。固定分块、缓存缺失或读取失败、模型或维度不匹配、问题向量无效时，沿用 C2，不现场补算。有效的零相似度仍参与 W30。沿用原有配置名 `LIBRARY_WINDOW_SCORING`，设为 `false` 并重启后端后，所有两级检索入口一起回到 C2。

`ranked()` 将片段分与来源自身的词项得分按 7∶3 合并，再应用来源权重和配额。`retrieve()` 直接返回按片段分排序的候选片段。因此，两条路径可以共用片段评分，也可以根据各自的预算和配额保留不同证据。语音与画面同时入选时，两者共享片段分，可能抬高同一时段的无关画面。[百题对照与退步案例](../evaluation/rag100-w30/README.md)

## 如何从中断处继续

[任务队列](../server/src/main/java/com/example/server/task/TaskQueue.java)先落库再发送消息。默认通过 `video-import-topic` 调度导入，单片与多片分析共用 `video-analysis-topic`。前端通过 SSE 接收进度，断开后可以按任务 ID 查询。

| 异常 | 恢复机制 |
| --- | --- |
| 同一请求并发提交 | Redis 短时占位，配合数据库唯一键和状态复查，尽量复用同一个任务 ID。 |
| 投递未收到确认 | 后台扫描待发送记录，沿用任务 ID 补投。消费端加锁并复查状态，处理重复投递。 |
| 在线下载中断 | 按任务 ID 找回同机的 `.part` 和 `.ytdl`。资源变化、校验失败或源站拒绝 Range 时走完整下载。 |
| 同一原片换问题 | 校验内容指纹与索引版本，复用有效的视频上下文和分块。缺失的向量点可按原 ID 补建。 |
| 分析在评审前中断 | [阶段存储](../server/src/main/java/com/example/server/task/TaskStages.java)与 [Agent 检查点](../server/src/main/java/com/example/server/service/AgentCheckpointService.java)按任务保存有效产物，恢复时核对输入和版本。 |
| 只有第三部视频的 Map 失败 | 逐片验证已保存结果，前两部输入未变且结果有效时，只补做第三部，随后汇总。[故障注入记录](refactor-report-2026-12-19.md#端到端联调与模拟边界) |
| Qdrant 或查询向量不可用 | 可用已有向量在本地计算相似度。查询向量缺失时保留关键词与画面匹配。 |

## 资源与数据边界

[令牌桶](../server/src/main/resources/quota.lua)分别控制新下载、平台采集和分析提交。采集按用户和平台计量，一次任务可能发出多次分页请求。下载另有积压名额与每日字节账本。知识库任务内的并行调用通过 [LibraryBudget](../server/src/main/java/com/example/server/service/LibraryBudget.java) 预占同一次执行的请求次数、Token 和估算费用。

MySQL 保存任务、资料快照与阶段结果。Redis 承担缓存、锁、限流和进度分发。MinIO 保存原片与媒体文件，Qdrant 提供向量检索。原片可复用时，用户归属、成员关系和平台资料授权仍需逐项核验。
