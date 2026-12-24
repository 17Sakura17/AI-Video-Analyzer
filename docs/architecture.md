# AI-Video-Analyzer 系统架构

## 当前在线导入链路

所有联网原片下载共用导入主题。本地分片上传沿用原链路。后端先按用户和视频查找可复用结果，确实需要下载时，才在数据库事务中检查用户和全局积压、当日用量与提交令牌。Consumer 取得视频锁和用户下载名额后，才启动原片下载。等待名额的消息交给定时补投，不占用消费线程或业务重试次数。

- [下载限流与资源治理](download-governance.md)包括完整流程图、V10 迁移、Redis 键、字节统计、失败恢复与隔离测试。
- [2026-12-19 重构报告](refactor-report-2026-12-19.md)记录其余模块的执行路径、状态契约和升级步骤。

## 历史架构图

> 以下保留旧版设计、图示或实验记录。在线下载以本页上方的现行说明为准。

以下图示对应 2026-12-13 的 Windows 11 本地配置。编号 01 到 07 表示一次新分析的主要步骤。命中已有结果时可直接返回，命中中间断点时只恢复剩余步骤。

[高清 PNG](images/AI-Video-Analyzer-architecture.png) · [矢量 SVG](images/AI-Video-Analyzer-architecture.svg) · [可编辑 draw.io 文件](images/AI-Video-Analyzer-architecture.drawio)

![AI-Video-Analyzer 从视频导入、任务调度到多模态解析、RAG、Agent 校验和 SSE 回传的架构总图](images/AI-Video-Analyzer-architecture.png)

## 进程与数据流

工作台通过 Vite 代理访问后端，可选 Chrome 扩展直接访问 9090。API、消息消费者、转写线程池与 Agent 在同一个 Spring Boot 进程中运行。下图按部署位置展示连接关系，端口采用主机映射值。

```mermaid
flowchart TB
  subgraph win["Windows 11 主机"]
    web["Vue 3 工作台 · 5173"]
    ext["Chrome 侧边栏（可选）"]
    subgraph jvm["Spring Boot · Java 21 · 9090"]
      api["REST 接口与鉴权"]
      ingest["上传、在线导入与播放"]
      dispatch["分析调度"]
      worker["VideoAnalysisConsumer"]
      ctx["VideoContext 构建"]
      rag["分块与证据检索"]
      agent["Planner → Executor → Critic"]
      ck["AgentCheckpointService"]
      stream["TaskEventService"]
      tx["独立转写与音频导出"]
    end
    tools["本地工具 · yt-dlp / FFmpeg / Tesseract"]
  end
  subgraph docker["Docker Desktop"]
    mq["RocketMQ · NameServer 与 Broker"]
    db[("MySQL · 3307")]
    cache[("Redis · 6379")]
    obj[("MinIO · 9000")]
    vec[("Qdrant · 6333")]
  end
  subgraph cloud["硅基流动 HTTPS API"]
    asr["SenseVoiceSmall"]
    emb["BAAI/bge-m3"]
    llm["DeepSeek-V4.1-Flash"]
  end
  web -->|Vite 代理| api
  ext -->|直连| api
  api --> ingest
  api --> dispatch
  api --> tx
  api -->|搜索证据| rag
  ingest -->|链接下载| tools
  ingest -->|分片与视频| obj
  ingest -->|媒体记录| db
  obj -.->|预签名播放| web
  dispatch -->|去重与限流| cache
  dispatch --> mq --> worker
  worker -->|检查断点| ck
  worker -->|需要解析| ctx
  ctx --> tools
  ctx --> asr
  ctx -->|存储证据帧| obj
  tx --> tools
  tx -->|语音转写| asr
  ctx -->|长视频| rag
  ctx -->|短视频原片段| agent
  rag -->|摘要与检索规划| llm
  rag --> emb
  rag <-->|索引与召回| vec
  rag -->|带时间戳的原始片段| agent
  agent -.->|按反馈补证| rag
  agent --> llm
  agent --> ck
  ck <-->|持久化| db
  ck <-->|读写缓存| cache
  worker -->|任务状态| stream
  agent -->|阶段事件| stream
  tx -->|转写事件| stream
  stream <-->|发布与订阅| cache
  stream -.->|SSE| web
  stream -.->|SSE| ext
```

## 从图定位源码

| 模块 | 行为与入口 |
| --- | --- |
| 客户端 | [Web 工作台](../client/src/useAnalysisWorkspace.js) 管理分析、回看和追问。[扩展侧边栏](../extension/sidepanel.js) 支持提交视频页链接与接收进度。 |
| 媒体接入 | [分片上传](../server/src/main/java/com/example/server/service/ChunkUploadService.java) 在 Redis 记录进度，将分片存入 MinIO。[导入服务](../server/src/main/java/com/example/server/service/MediaIngestService.java) 处理整传和在线链接。 |
| 队列与恢复 | [分析调度](../server/src/main/java/com/example/server/service/AnalysisDispatchService.java) 投递新任务。[消费者](../server/src/main/java/com/example/server/consumer/VideoAnalysisConsumer.java) 处理幂等、重试和终止状态。[断点仓库](../server/src/main/java/com/example/server/repository/AgentCheckpointRepository.java) 先查 Redis，必要时回读 MySQL。 |
| 视频解析 | [VideoContextService](../server/src/main/java/com/example/server/service/VideoContextService.java) 并行处理语音和画面，保留时间戳。媒体级断点可复用上下文和分块，计划、草稿和结果按目标及模式区分。 |
| 检索 | [长视频上下文](../server/src/main/java/com/example/server/service/LongVideoContextService.java) 根据时长选择路径。[证据检索](../server/src/main/java/com/example/server/service/VideoEvidenceRetrievalService.java) 先按块排序，再对原片段重排。图中 60%、25%、15% 是块级权重。 |
| Agent | [分析循环](../server/src/main/java/com/example/server/service/AgentLoopService.java) 接受检索结果并根据 Critic 反馈修订。当前 120 秒总预算包含检索与分析，排除之前的多模态解析。[模型客户端](../server/src/main/java/com/example/server/utils/DeepSeekUtils.java) 只向文本模型发送必要证据。 |
| 事件与管理 | [任务事件](../server/src/main/java/com/example/server/service/TaskEventService.java) 通过 Redis Pub/Sub 分发并以 SSE 推送。[管理接口](../server/src/main/java/com/example/server/controller/AdminController.java) 支持查看和重放已登记的失败任务。 |

部署配置见 [Compose](../docker-compose.yml)、[本机覆盖配置](../docker-compose.override.yml)、[后端配置](../server/src/main/resources/application.properties) 和 [Windows 启停说明](windows-local.md)。
