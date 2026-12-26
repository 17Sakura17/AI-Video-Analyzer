# 开发与验证

[项目首页](../README.md) · [架构](architecture.md) · [部署](local-setup.md) · [GitHub Actions 工作流](../.github/workflows/ci.yml)

## 按模块定位源码

| 序号 | 模块 | 关键实现 |
| --- | --- | --- |
| 1 | 策略路由 | [StrategyRouter](../server/src/main/java/com/example/server/service/StrategyRouter.java)、[SourcePlan](../server/src/main/java/com/example/server/service/SourcePlan.java)、[RouteDecision](../server/src/main/java/com/example/server/dto/RouteDecision.java)、[AnalysisWorker](../server/src/main/java/com/example/server/service/AnalysisWorker.java)、[AgentLoopService](../server/src/main/java/com/example/server/service/AgentLoopService.java)、[LibraryReasoning](../server/src/main/java/com/example/server/service/LibraryReasoning.java) |
| 2 | 上下文与复用 | [AiService](../server/src/main/java/com/example/server/service/AiService.java)、[VideoContextService](../server/src/main/java/com/example/server/service/VideoContextService.java)、[AnalysisVersions](../server/src/main/java/com/example/server/service/AnalysisVersions.java)、[MediaFileMapper](../server/src/main/java/com/example/server/mapper/MediaFileMapper.java) |
| 3 | 长视频分块与检索 | [SemanticChunkPlanner](../server/src/main/java/com/example/server/service/SemanticChunkPlanner.java)、[VideoChunkingService](../server/src/main/java/com/example/server/service/VideoChunkingService.java)、[LongVideoContextService](../server/src/main/java/com/example/server/service/LongVideoContextService.java)、[VideoEvidenceRetrievalService](../server/src/main/java/com/example/server/service/VideoEvidenceRetrievalService.java)、[SegmentWindowScoring](../server/src/main/java/com/example/server/service/SegmentWindowScoring.java)、[QdrantVectorStore](../server/src/main/java/com/example/server/service/QdrantVectorStore.java) |
| 4 | 队列调度与事件 | [VideoAnalysisConsumer](../server/src/main/java/com/example/server/consumer/VideoAnalysisConsumer.java)、[VideoImportConsumer](../server/src/main/java/com/example/server/consumer/VideoImportConsumer.java)、[TaskStore](../server/src/main/java/com/example/server/task/TaskStore.java)、[TaskQueue](../server/src/main/java/com/example/server/task/TaskQueue.java)、[TaskRunner](../server/src/main/java/com/example/server/task/TaskRunner.java)、[TaskEventService](../server/src/main/java/com/example/server/service/TaskEventService.java) |
| 5 | 任务身份、互斥与分级恢复 | [AnalysisTaskKeys](../server/src/main/java/com/example/server/utils/AnalysisTaskKeys.java)、[AnalysisDispatchService](../server/src/main/java/com/example/server/service/AnalysisDispatchService.java)、[VideoLibraryService](../server/src/main/java/com/example/server/service/VideoLibraryService.java)、[TaskStages](../server/src/main/java/com/example/server/task/TaskStages.java)、[LibraryAnalysisService](../server/src/main/java/com/example/server/service/LibraryAnalysisService.java)、[AgentCheckpointService](../server/src/main/java/com/example/server/service/AgentCheckpointService.java) |
| 6 | 媒体上传与在线导入 | [MediaController](../server/src/main/java/com/example/server/controller/MediaController.java)、[ChunkUploadService](../server/src/main/java/com/example/server/service/ChunkUploadService.java)、[MediaIngestService](../server/src/main/java/com/example/server/service/MediaIngestService.java)、[VideoImportDispatchService](../server/src/main/java/com/example/server/service/VideoImportDispatchService.java)、[OnlineSourceService](../server/src/main/java/com/example/server/source/OnlineSourceService.java)、[OnlineSourceStore](../server/src/main/java/com/example/server/source/OnlineSourceStore.java)、[YouTubeClient](../server/src/main/java/com/example/server/source/YouTubeClient.java)、[YtDlpUtils](../server/src/main/java/com/example/server/utils/YtDlpUtils.java) |
| 7 | 配额、预算与并发控制 | [RequestQuota](../server/src/main/java/com/example/server/task/RequestQuota.java)、[ThreadPoolConfig](../server/src/main/java/com/example/server/config/ThreadPoolConfig.java)、[AgentExecutionBudget](../server/src/main/java/com/example/server/service/AgentExecutionBudget.java)、[LibraryBudget](../server/src/main/java/com/example/server/service/LibraryBudget.java) |

前端可从 [App.vue](../client/src/App.vue)、[分析工作区](../client/src/useAnalysisWorkspace.js) 和 [任务事件](../client/src/taskEvents.js) 开始。Chrome 扩展见 [manifest](../extension/manifest.json)、[后台脚本](../extension/background.js) 和 [侧边栏](../extension/sidepanel.js)。另见 [配额脚本](../server/src/main/resources/quota.lua)、[Flyway 迁移](../server/src/main/resources/db/migration)、[中间件配置](../docker-compose.yml) 与 [Broker 配置](../rocketmq/broker.conf)。

## 常规回归

从仓库根目录执行。使用 JDK 21 和 Node.js 22。首次运行需要获取 Maven 与 npm 依赖。测试保留仓库的相对目录结构，部分 Java 测试会读取相邻的 `evaluation` 目录。

```bash
bash -n scripts/dev-up.sh
docker compose --env-file .env.example config --quiet
(cd server && ./mvnw test)
(cd client && npm ci && npm test && npm run build)
(cd extension && node --test)
```

这些步骤与 [CI](../.github/workflows/ci.yml) 的三项任务对应。Compose 只验证配置，未启动容器。常规 Maven 测试不包含 `*IT`，按环境变量启用的测试在条件不满足时跳过。

## 按场景验证

| 目标 | 入口与验证范围 |
| --- | --- |
| 核对分钟向量评分 | 在 server 目录运行 `./mvnw -Dtest=SegmentWindowScoringTest,Rag100WindowScoringTest,RetrievalRecoveryTest test`，验证三个入口的默认行为与关闭开关、PEC 补证、异常回退及百题排序一致性。[复现说明](../evaluation/rag100-w30/README.md#复核) |
| 复算原六组指标 | `python3 evaluation/rag100/tools/metrics.py` 使用保存的排名，核对协议和标注后重算六组指标。[逐题结果](../evaluation/rag100/results/questions.csv) |
| 回放原六组检索 | [历史 Java 回放](../evaluation/rag100/README.md#2-用随附向量重跑-java-检索)会核验源码指纹。按说明传入原版本的仓库路径，保留原始对照结果。 |
| 核对旧版问答和并发实验 | `node evaluation/report.mjs` 从封存结果重建 40 题实验报告。[数据、缓存与兼容性](../evaluation/README.md) |
| 验证原片续传 | [跨进程探针](download-governance.md#跨进程续传)使用本机 HTTP 服务、真实 yt-dlp 和分片请求记录，验证重启、降级和成品一致性。 |
| 验证下载限额和中断恢复 | [隔离测试](download-governance.md#如何复现)涵盖并发准入、取消、消息重投和下载流量结算，使用独立测试库。 |
| 验证跨视频局部恢复 | [复测步骤](refactor-report-2026-12-19.md#复测方法)与[故障注入脚本](../scripts/integration.mjs)演示单片重试和结果复用。测试模型返回受控响应。 |

## 修改和复测建议

- 涉及任务状态时，同步检查 Web 与扩展的终态处理、断线回查和取消行为。
- 涉及在线来源时，同时覆盖资料缺失、权限变化和快照过期。检查引用中是否仍有未授权来源。
- 调整检索后，保留原始题目、来源、标注和基线。在独立副本记录新排名，避免覆盖已有实验。
- 隔离测试使用[独立 Compose 配置](../scripts/compose.integration.yml)，勿复用日常数据库或数据卷。使用本机 MinIO 镜像时以 `IT_MINIO_IMAGE` 指定测试镜像标签。
