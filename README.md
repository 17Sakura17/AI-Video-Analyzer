<div align="center">
  <img src="client/public/mark.svg" width="56" alt="">
  <h1>AI-Video-Analyzer</h1>
  <strong>多源视频理解与跨视频问答</strong>
  <p>对照原话、画面与评论，沿着时间戳核对结论。把同一个问题交给多段视频，逐项比较它们的依据。</p>
  <p>
    <a href="#快速体验">快速体验</a> ·
    <a href="#二次开发重点">二次开发重点</a> ·
    <a href="#分析流程">分析流程</a> ·
    <a href="#验证记录">验证记录</a> ·
    <a href="docs/local-setup.md">完整部署</a>
  </p>
</div>

## 同样投入 12 万元，两部视频说的是一回事吗？

一位讲者按月定投，另一位在第一天一次投入。两人报出的累计本金一样，资金进入市场的时间却不同。点击对照表上的 **A · 00:24** 和 **B · 00:12**，就能分别回到两部片子，核对各自的计算条件。

[![两部原创短片并排播放，按投入节奏、累计本金和数字依据逐项对照，每条引用带片号和时间戳](docs/images/cross-video.png)](docs/images/cross-video.png)

## 快速体验

用 Node.js 22 在仓库根目录执行以下命令。首次安装需要下载依赖。演示只需前端，无需账号、模型密钥或数据库。

```bash
cd client
npm ci
npm run dev
```

| 想核对的问题 | 打开本地工作台后可以做什么 |
| --- | --- |
| [本金为什么是 12 万元？](http://localhost:5173/?demo=amount) | 选择画面证据，点 00:24 回看 1,000 元 × 120 个月的算式。 |
| [15 万元是收益承诺吗？](http://localhost:5173/?demo=comments) | 阅读观众提问，再点 00:36，核对讲者为演算设置的假设。 |
| [两种投入方式，哪一种收益更高？](http://localhost:5173/?demo=compare) | 对照两片引用，找出判断收益还缺少哪些价格信息。 |

地址按 Vite 默认端口 5173 编写。如果端口被占用，请使用终端打印的地址并保留查询参数。

**演示范围**　[按月定投 · 60 秒](client/public/lessons/monthly.mp4) 和 [一次投入 · 36 秒](client/public/lessons/once.mp4) 是本项目制作的教学短片，含普通话合成旁白、字幕及动态图表。金额均为假设。播放与跳转使用真实视频，报告、讲稿、评论和耗时使用预设数据。检索在本地按关键词和来源筛选，追问按示例规则匹配。仅看演示无法衡量模型的识别精度或推理质量。

<details>
<summary>查看单片报告、证据检索和交互入口</summary>

[![核对期末市值时，右侧播放器停在第 36 秒所在片段，检索范围限定为画面文字](docs/images/video-agent-demo.png)](docs/images/video-agent-demo.png)

[工作台首页](docs/images/video-library.png) · [三个分析目标模板](docs/images/agent-compose.png) · [完整报告](docs/images/agent-result.png) · [登录窗口](docs/images/login-register.png)

</details>

## 二次开发重点

原有长视频解析能力提供了语音和画面两类线索。本项目在此基础上扩展了**哪些证据可以参与回答、何时需要逐片分析、局部失败后从哪里继续**这三个环节。

| 问题 | 本项目的处理 | 实现入口 |
| --- | --- | --- |
| 在线资料和本地原片有什么区别？ | 本地文件支持分片续传。YouTube 导入单独排队，区分原片与平台资料。缺失的简介或评论不能用文件名、转写来代替。 | [分片上传](server/src/main/java/com/example/server/service/ChunkUploadService.java) · [在线导入](server/src/main/java/com/example/server/service/VideoImportDispatchService.java) |
| 谁说了这句话？ | 区分视频语音、画面文字、作者标题、简介和观众评论。逐片核对可用来源与授权，片外资料保留自身出处。 | [来源选择](server/src/main/java/com/example/server/service/SourcePlan.java) · [证据检索](server/src/main/java/com/example/server/service/VideoEvidenceRetrievalService.java) |
| 每个问题都需要多轮推理吗？ | 根据目标和视频范围选择直接问答、单片深度分析或跨片归纳。程序检查模型路由结果，失败时使用规则回退。 | [策略路由](server/src/main/java/com/example/server/service/StrategyRouter.java) |
| 不同视频如何公平对照？ | 先确定共同维度，再逐片提取观点。汇总时保留视频编号、原文和引用，对没有依据的结论给出缺口说明。 | [知识库任务](server/src/main/java/com/example/server/service/LibraryAnalysisService.java) · [观点提取与复核](server/src/main/java/com/example/server/service/LibraryReasoning.java) |
| 第三个视频失败，前两个要重算吗？ | 保存各片已完成的阶段结果。重投时核对输入并复用有效结果，补做失败部分。 | [阶段记录](server/src/main/java/com/example/server/task/TaskStages.java) · [恢复测试](server/src/test/java/com/example/server/service/LibraryRepairTest.java) |

## 分析流程

“标题与内容核对”“观众观点分析”“数据与论据分析”只负责填入可编辑的问题。提交后，后端依据问题和可用证据决定执行路径。真实任务在工作台中发起，知识库一次可选 1–3 部视频。

```mermaid
flowchart TD
    A[本地分片上传] --> C[视频资料库]
    B[YouTube 异步导入] --> C
    C --> D[选择视频并提出问题]
    D --> E[任务去重与异步调度]
    E --> F[选择策略并逐片检查来源]
    F --> G{需要片内证据吗}
    G -->|需要| H[复用或构建语音与画面索引]
    G -->|仅使用片外资料| I[按授权范围检索]
    H --> I
    I --> J[Stuff 直接问答]
    I --> K[PEC 单片深度分析]
    I --> L[Map-Reduce 跨片比较]
    J --> M[引用校验与结果保存]
    K --> M
    L --> M
    M --> N[展示出处、时间点与证据缺口]
```

- **Stuff** 适合查找具体信息。检索后生成一次回答，由程序核对引用。
- **PEC** 适合需要多步分析的单片问题。Planner 制定计划，Executor 组织答案，Critic 核验结论，缺证时按反馈补充检索。
- **Map-Reduce** 适合跨片比较。先对齐比较维度，逐片提取各自的观点和证据，再合并与复核。

语音与画面按时间对齐，长视频优先按语义分块。检索先定位相关块，再回到原始片段。标题、简介和评论受资料可用性与授权约束。部分证据不足时，界面会展示可支持的内容和限制。

## 验证记录

以下结果来自仓库中已有的隔离环境联调记录。消息重投使用真实 RocketMQ，ASR、Embedding 和大模型使用本地模拟接口。

| 故障或输入 | 实际观察 |
| --- | --- |
| 6 路并发提交同一目标 | 返回同一个任务 ID。 |
| 第三部视频首次 Map 失败 | 三部视频的 Map 分别执行 1、1、2 次，Reduce 只执行 1 次。 |
| 切换目标且缺少一个向量点 | 原转写得到复用，向量按原 ID 补建。 |
| 无评论处理授权 | 只使用可用证据，返回部分完成并说明评论缺失。 |

[隔离测试记录与限制](docs/refactor-report-2026-12-19.md#端到端联调与模拟边界) · [回归脚本](scripts/integration.mjs) · [持续集成](https://github.com/17Sakura17/AI-Video-Analyzer/actions/workflows/ci.yml)

## 运行真实任务

- 前端使用 Vue 3 与 Vite。进入 [工作台](http://localhost:5173/) 后登录，可上传视频、提取文字或发起分析。
- 后端使用 Java 21、Spring Boot、MyBatis-Plus 和 LangChain4j。FFmpeg 与 Tesseract 负责媒体处理和画面文字提取。
- RocketMQ 分开处理导入与分析任务。MySQL 持久化任务和阶段结果，Redis 协调锁与配额，MinIO 存储视频，Qdrant 提供向量检索。前端通过 SSE 接收进度，连接中断时按任务 ID 回查。

[环境配置与升级](docs/local-setup.md) · [Windows 启动说明](docs/windows-local.md) · [配置模板](.env.example)

## 来源与许可

本项目基于 [Xiaoc7r/DOVideo-AI](https://github.com/Xiaoc7r/DOVideo-AI) 二次开发，保留原作者 Majst 的版权声明及 [MIT 许可](LICENSE)。短片由本项目编写脚本并绘制，中文旁白使用 [MeloTTS](https://github.com/myshell-ai/MeloTTS) 在本地合成。
