# AI-Video-Analyzer 第三阶段源码包阅读与复测指南

本包基于 `a1bb9f0` 的脱敏源码包继续修改。先读[第三阶段说明](docs/AI-Video-Analyzer-Phase3-说明.md)，再沿下表查找七个模块。[上轮报告](docs/refactor-report-2026-12-19.md)记录原版本的结构和复测方法，版本、数据库变更和本轮实测结果请以第三阶段说明为准。

## 七个模块

| 序号 | 模块 | 关键实现 |
| --- | --- | --- |
| 1 | 策略路由 | [StrategyRouter](server/src/main/java/com/example/server/service/StrategyRouter.java)、[SourcePlan](server/src/main/java/com/example/server/service/SourcePlan.java)、[RouteDecision](server/src/main/java/com/example/server/dto/RouteDecision.java)、[AnalysisWorker](server/src/main/java/com/example/server/service/AnalysisWorker.java)、[AgentLoopService](server/src/main/java/com/example/server/service/AgentLoopService.java)、[LibraryReasoning](server/src/main/java/com/example/server/service/LibraryReasoning.java) |
| 2 | 上下文与复用 | [AiService](server/src/main/java/com/example/server/service/AiService.java)、[VideoContextService](server/src/main/java/com/example/server/service/VideoContextService.java)、[AnalysisVersions](server/src/main/java/com/example/server/service/AnalysisVersions.java)、[MediaFileMapper](server/src/main/java/com/example/server/mapper/MediaFileMapper.java) |
| 3 | 长视频分块与检索 | [SemanticChunkPlanner](server/src/main/java/com/example/server/service/SemanticChunkPlanner.java)、[VideoChunkingService](server/src/main/java/com/example/server/service/VideoChunkingService.java)、[LongVideoContextService](server/src/main/java/com/example/server/service/LongVideoContextService.java)、[VideoEvidenceRetrievalService](server/src/main/java/com/example/server/service/VideoEvidenceRetrievalService.java)、[QdrantVectorStore](server/src/main/java/com/example/server/service/QdrantVectorStore.java) |
| 4 | 队列调度与事件 | [VideoAnalysisConsumer](server/src/main/java/com/example/server/consumer/VideoAnalysisConsumer.java)、[VideoImportConsumer](server/src/main/java/com/example/server/consumer/VideoImportConsumer.java)、[TaskStore](server/src/main/java/com/example/server/task/TaskStore.java)、[TaskQueue](server/src/main/java/com/example/server/task/TaskQueue.java)、[TaskRunner](server/src/main/java/com/example/server/task/TaskRunner.java)、[TaskEventService](server/src/main/java/com/example/server/service/TaskEventService.java) |
| 5 | 任务身份、互斥与分级恢复 | [AnalysisTaskKeys](server/src/main/java/com/example/server/utils/AnalysisTaskKeys.java)、[AnalysisDispatchService](server/src/main/java/com/example/server/service/AnalysisDispatchService.java)、[VideoLibraryService](server/src/main/java/com/example/server/service/VideoLibraryService.java)、[TaskStages](server/src/main/java/com/example/server/task/TaskStages.java)、[LibraryAnalysisService](server/src/main/java/com/example/server/service/LibraryAnalysisService.java)、[AgentCheckpointService](server/src/main/java/com/example/server/service/AgentCheckpointService.java) |
| 6 | 媒体上传与在线导入 | [MediaController](server/src/main/java/com/example/server/controller/MediaController.java)、[ChunkUploadService](server/src/main/java/com/example/server/service/ChunkUploadService.java)、[MediaIngestService](server/src/main/java/com/example/server/service/MediaIngestService.java)、[VideoImportDispatchService](server/src/main/java/com/example/server/service/VideoImportDispatchService.java)、[OnlineSourceService](server/src/main/java/com/example/server/source/OnlineSourceService.java)、[OnlineSourceStore](server/src/main/java/com/example/server/source/OnlineSourceStore.java)、[YouTubeClient](server/src/main/java/com/example/server/source/YouTubeClient.java)、[YtDlpUtils](server/src/main/java/com/example/server/utils/YtDlpUtils.java) |
| 7 | 配额、预算与并发控制 | [RequestQuota](server/src/main/java/com/example/server/task/RequestQuota.java)、[ThreadPoolConfig](server/src/main/java/com/example/server/config/ThreadPoolConfig.java)、[AgentExecutionBudget](server/src/main/java/com/example/server/service/AgentExecutionBudget.java)、[LibraryBudget](server/src/main/java/com/example/server/service/LibraryBudget.java) |

前端可从 [App.vue](client/src/App.vue)、[分析工作区](client/src/useAnalysisWorkspace.js) 和 [任务事件](client/src/taskEvents.js) 开始。Chrome 扩展见 [manifest](extension/manifest.json)、[后台脚本](extension/background.js) 和 [侧边栏](extension/sidepanel.js)。另见 [配额脚本](server/src/main/resources/quota.lua)、[Flyway 迁移](server/src/main/resources/db/migration)、[中间件配置](docker-compose.yml) 与 [Broker 配置](rocketmq/broker.conf)。

## 在干净目录运行测试

在 Windows 下建议先解压到较短路径。请准备 JDK 21、Node.js 22.24 或兼容版本、npm 和 PowerShell。首次安装需要访问依赖仓库或具备完整缓存。无需在基础测试中填写真实密钥。以下命令在项目根目录执行，每步成功后继续。

```powershell
Push-Location client
npm.cmd ci
npm.cmd test
npm.cmd run build
Pop-Location
Push-Location extension
node --test
Pop-Location
Push-Location server
.\mvnw.cmd test-compile
$agent = (Get-ChildItem "$HOME/.m2/repository/net/bytebuddy/byte-buddy-agent/*/byte-buddy-agent-*.jar" |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1).FullName
.\mvnw.cmd "-DargLine=-javaagent:$agent" package
Pop-Location
```

使用自定义 Maven 仓库时请相应调整代理文件路径。类 Unix 环境可在 server 下执行 `sh mvnw package`，在 client 下使用 `npm`。部分测试需要单独启用隔离服务。保留解压后的目录结构，后端回归测试会从相邻的 evaluation 目录读取数据。

## 联调与本地启动

- 按[报告的复测方法](docs/refactor-report-2026-12-19.md#复测方法)运行 [隔离 Compose](scripts/compose.integration.yml)、[基础设施测试](server/src/test/java/com/example/server/task/TaskInfrastructureIT.java) 和 [端到端脚本](scripts/integration.mjs)。本轮复测时请在报告第二条包含 `TaskInfrastructureIT` 的测试命令中加入 `MediaServiceTest`，覆盖上传唯一约束。先完成后端打包，并准备 Docker Compose v2、所需镜像、FFmpeg、ffprobe、Tesseract 及 eng、chi_sim 语言包。隔离脚本使用本机测试服务模拟模型接口，只在空闲端口和独立测试库上运行。测试配置中的示例口令仅限隔离环境。
- 日常启动见 [README](README.md) 和 [Windows 指南](docs/windows-local.md)。按实际路径配置工具，按需复制 [.env.example](.env.example) 为本地 .env 并自行设置凭据。真实外部服务需要另行配置授权。包内不提供业务数据库、授权凭据、依赖目录或构建产物。
- 此包无 Git 历史，可跳过报告中的 Git 版本检查。涉及 `8837e68` 的历史对照需要另备 Git 仓库。原版历史全量回放存在已知的 M1-map 缓存差异，详见报告。可用 `node evaluation/report.mjs` 从离线样本重新生成评测报告。完成后端构建后，可在副本中用 `node evaluation/run.mjs baseline` 单独验证基线阶段。

## 快照与脱敏范围

本轮修改后端、前端、扩展、测试和文档，新增 V9 迁移，沿用原包的离线数据。为支持 ArchivedWindowRankingTest 和 LibraryRepairTest，保留 131 份离线样本及其固定读取路径。evaluation/results/calls.jsonl 由样本编号、任务、分类、耗时和用量汇总重建，原始运行日志和调用时间戳已排除。98 份对话样本中的本地生成的响应编号和创建时间已替换为固定占位值。样本文件名是本地内容摘要。原仓库保持不变。
