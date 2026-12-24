<div align="center">
  <img src="client/public/mark.svg" width="56" alt="">
  <h1>AI-Video-Analyzer</h1>
  <strong>多源视频理解与跨视频问答</strong>
  <p>上传本地视频或导入 YouTube 链接，用自然语言提问。对照讲者原话、画面和观众评论，沿着引用回看原片。</p>
  <p>
    <a href="#项目预览">项目预览</a> ·
    <a href="#核心功能">核心功能</a> ·
    <a href="#系统架构">系统架构</a> ·
    <a href="#agent-分析流程">Agent 分析流程</a> ·
    <a href="#技术栈">技术栈</a> ·
    <a href="#测试与验证">测试与验证</a> ·
    <a href="#快速体验">快速体验</a>
  </p>
</div>

## 项目预览

**同样投入 12 万元，哪种方式收益更高？**

在[跨视频演示](#快速体验)里，点击 **A · 00:24**，可以看到每月投入 1,000 元，累计 120 期才达到 12 万元。再点击 **B · 00:12**，另一部视频的图表显示，第一天就已投入全部本金。两种方式投入的总额相同，时间却不同。要比较收益，还缺少各次买入价和期末价格。

[![两部金融科普短片并排播放，对照表按投入节奏、累计本金和数字依据列出各片的时间戳](docs/images/cross-video.png)](docs/images/cross-video.png)

<details>
<summary>查看单片报告、证据检索和工作台截图</summary>

[![筛选画面文字，定位到第 36 秒，核对 15 万元是演算假设还是实际结果](docs/images/video-agent-demo.png)](docs/images/video-agent-demo.png)

[工作台首页](docs/images/video-library.png) · [三个提问模板](docs/images/agent-compose.png) · [完整报告](docs/images/agent-result.png) · [登录窗口](docs/images/login-register.png)

</details>

## 核心功能

演示中，讲者假设十年后的账户市值为 15 万元，一位观众则追问能否保证拿到这笔钱。要判断讲者是否承诺收益，除了定位“15 万元”出现的地方，还要核对**谁说了这句话、原话有什么前提、证据能支持哪些结论**。

### 🎬 多渠道视频接入与异步处理

> 上传中断后只补传缺失的分片。导入和分析在后台运行，前端持续显示任务进度。

- **分片上传与续传** — 浏览器按 5 MiB 分片。后端将分片写入 MinIO，再用 Redis 记录已完成的序号。恢复上传时只补缺失的分片。
- **合并防重** — [合并服务](server/src/main/java/com/example/server/service/ChunkUploadService.java)按上传 ID 加锁。即使合并成功后响应丢失，也能按用户和上传 ID 从数据库找回已有视频。
- **在线异步导入** — [导入任务](server/src/main/java/com/example/server/service/VideoImportDispatchService.java)将原片获取与平台资料采集分开处理。YouTube 未获原片授权时，可仅导入链接和可用的平台资料。普通链接也经导入队列处理，下载排队或传输时可取消。
- **任务进度追踪** — 导入与分析分别使用独立的 RocketMQ 主题。前端通过 SSE 接收进度，连接中断后可按任务 ID 回查状态。

### 🧩 多模态解析与多源信息融合

> 回看原话时定位到视频时间点，查看观众观点时保留评论出处。

- **语音与画面对齐** — FFmpeg 拆分音频并抽取关键帧。语音识别（ASR）与画面文字识别（OCR）按需并行执行，按时间戳合并为 [VideoContext](server/src/main/java/com/example/server/service/VideoContextService.java)。
- **五类证据分开引用** — 语音与画面文字保留时间戳，标题、简介和评论保留平台出处。[YouTube Data API 客户端](server/src/main/java/com/example/server/source/YouTubeClient.java)按页采集评论，过滤空正文与重复记录，默认最多保留 100 条有效顶层评论。
- **按提问限定来源** — 用户明确要求“只听语音，不参考评论”时，[来源选择规则](server/src/main/java/com/example/server/service/SourcePlan.java)会将检索范围限定为语音。即使模型路由超时，这项限制仍然生效。
- **逐片核对权限** — 跨视频任务分别检查每部视频的资料授权。遇到没有评论的本地视频，仍可核对讲者的计算过程，并明确说明缺少判断观众反应的依据。

### 🔍 自适应分块与混合检索

> 先找出长视频中讨论这个问题的段落，再定位能支撑结论的原话和画面。

- **按话题变化切分** — [语义分块](server/src/main/java/com/example/server/service/SemanticChunkPlanner.java)默认以 60 秒为窗口，比较相邻窗口的语义相似度，优先在话题变化处切分，目标块长为 5 分钟。规划超时则回退到固定时长分块。
- **混合召回** — 语音和画面都启用时，[检索服务](server/src/main/java/com/example/server/service/VideoEvidenceRetrievalService.java)按语义相似度 60%、关键词匹配 25%、画面文字匹配 15% 计算内容块得分。
- **原片定位** — 展开得分最高的 3 个内容块，结合转写文本和画面文字对原始片段排序。点击报告中的时间戳即可回看相应片段。
- **检索降级与索引修复** — Qdrant 不可用时，用已有向量在本地计算相似度。查询向量缺失时保留关键词与画面文字匹配。复用已有索引时会检查并补建缺失的向量点。

### 🧠 智能路由与 Agent 推理

> “本金是多少？”和“视频中的数据足以支持标题吗？”需要不同的证据和推理步骤。

- **策略与来源联合路由** — [路由器](server/src/main/java/com/example/server/service/StrategyRouter.java)在一次模型请求中同时选择分析策略和证据来源。程序校验策略是否适用于所选视频数量，超时或返回无效结果时按规则回退。
- **直接问答（Stuff）** — 针对查找数字、定位原话等问题，检索后生成一次回答，由程序核对引用范围，省去额外的模型评审。
- **单片深度分析（PEC）** — [Agent 分析循环](server/src/main/java/com/example/server/service/AgentLoopService.java)先检索相关证据，再由 Planner 拆解目标、Executor 生成草稿、Critic 核对结论与证据。发现证据缺口时按反馈补查，默认最多执行两轮。
- **跨视频分析（Map-Reduce）** — 对需要归纳或比较的多片问题，先确定统一的比较维度，分别提取每部视频的证据，再汇总和复核。

### 📚 跨视频知识库与观点对比

> 把同一个问题交给多部视频，逐项查看它们在哪些地方一致、哪里存在分歧、各自引用了什么。

- **选择比较范围** — 在个人知识库中一次选择 1–3 部视频。比较定投和一次投入时，Planner 先为两部视频确定共同维度，例如投入节奏、累计本金和计算依据。
- **逐片并行取证** — [Map 阶段](server/src/main/java/com/example/server/service/LibraryAnalysisService.java)按共同维度分别检索和提取观点，每条证据都保留视频编号与来源，避免将一部视频的说法归给另一部。
- **汇总与局部修订** — Reduce 汇总各片观点，[Critic](server/src/main/java/com/example/server/service/LibraryReasoning.java)逐段检查引用、观点归属和前后矛盾。能定位争议段落时，只修订这些段落，再复核全文。
- **单片失败单独重试** — 如果第三部视频处理失败，任务重投后会检查前两部的输入和已保存结果。输入未变且结果有效时，只需补做第三部的 Map。见[故障恢复测试](#测试与验证)。

### 🛡️ 任务可靠性与成本控制

> 同一请求重复提交、队列重投或模型调用中断时，尽量复用已经完成的工作。

- **提交去重与消费互斥** — [任务队列](server/src/main/java/com/example/server/task/TaskQueue.java)用 Redis 短时占位和数据库唯一约束处理并发提交，重复请求复用进行中的任务 ID。消费者用 Redisson 分布式锁防止同一任务并发执行。
- **消息补投与阶段恢复** — 先保存任务再发送消息。未收到发送确认时，后台按原任务 ID 补投。[阶段结果](server/src/main/java/com/example/server/task/TaskStages.java)写入 MySQL，Redis 缓存失效后仍能从数据库恢复。
- **独立配额** — [Redis Lua 令牌桶](server/src/main/resources/quota.lua)分别控制原片下载、平台采集和分析。复用视频、只查资料或队列重投时不扣新的下载令牌。
- **[在线视频下载限流与资源治理](docs/download-governance.md)** — 每人默认可突发提交 3 个下载，之后每 20 秒恢复 1 个。每人同时下载 1 个，未完成任务最多 3 个，系统合计最多 30 个。按北京时间自然日计量，每人默认 5 GB。
- **共享模型预算** — 同一次知识库任务执行中，路由、逐片分析和汇总共用[调用预算](server/src/main/java/com/example/server/service/LibraryBudget.java)。每次模型请求前预留调用次数与预计 Token 用量，应用层重试同样计入，命中缓存不扣减。

## 系统架构

本地上传和在线导入都进入视频资料库。分析任务独立排队，按问题选择所需来源，只有需要片内证据时才读取或构建语音与画面索引。

```mermaid
flowchart TD
    UI["Web 工作台与 Chrome 扩展"] --> API["Spring Boot API"]
    API -->|本地上传| U["分片合并"]
    API -->|在线链接| D["检查复用、积压和独立配额"]
    D -->|导入主题| I["按用户限制并发，逐次结算下载流量"]
    API -->|分析主题| A["分析任务"]
    U --> M["视频资料库"]
    I --> M
    A --> R["策略与来源路由"]
    M --> E["多源证据检索"]
    R --> E
    E --> S["直接问答"]
    E --> P["单片深度分析"]
    E --> C["跨视频对比"]
    S --> O["引用校验与结果保存"]
    P --> O
    C --> O
```

## Agent 分析流程

“标题与内容核对”“观众观点分析”“数据与论据分析”是三个可编辑的提问模板。用户可以直接输入自己的问题，后端根据问题和视频范围决定执行路径。

| 示例问题 | 典型执行路径 | 核对重点 |
| --- | --- | --- |
| 每月投 1,000 元，十年一共投多少？ | **Stuff** · 检索 → 生成 → 程序校验 | A 片 00:24 的算式为 1,000 元 × 120 期 = 12 万元。 |
| 对照原话和评论，分析讲者是否保证十年后账户市值达到 15 万元。 | **PEC** · 初检 → 规划 → 执行 → 复核 | A 片 00:36 用 15 万元举例。观众的提问不能作为讲者承诺收益的证据。 |
| 两种投入方式，哪一种收益更高？ | **Map-Reduce** · 统一维度 → 逐片取证 → 汇总 → 复核 | 对照 A 片 00:24 和 B 片 00:12，再看 B 片 00:24 指出的价格信息缺口。 |

## 技术栈

| 模块 | 技术与职责 |
| --- | --- |
| 交互 | Vue 3、Vite、Chrome 扩展，提供上传、提问、进度展示和证据回看 |
| 服务与推理 | Java 21、Spring Boot、MyBatis-Plus、LangChain4j，负责任务调度、数据访问和模型调用 |
| 媒体解析 | FFmpeg、ASR、Tesseract OCR，提取语音、画面文字和时间信息 |
| 存储与检索 | MinIO 保存媒体，MySQL 保存业务数据与阶段结果，Qdrant 存储和检索向量 |
| 异步处理 | RocketMQ 分发导入和分析任务，Redis 协调任务、缓存和配额，SSE 推送进度 |

## 测试与验证

**多源 RAG 离线评测**　用 20 份合成视频文本构建 100 道单视频检索题，覆盖口播、画面文字、标题、简介和评论。六组方案使用相同的问题和标注，按前五条结果中的证据编号计分。评测使用真实 BGE-M3 向量，范围限于证据检索。

| 检索配置 | Recall@5 | MRR@5 | 找齐全部证据 |
| --- | ---: | ---: | ---: |
| 固定五分钟分块，按块摘要向量排序 | 46.0% | 28.50% | 41 / 100 |
| 固定分块与混合检索，关闭中文 Bigram | 77.5% | 43.15% | 72 / 100 |
| 自适应分块与混合检索，关闭中文 Bigram | 63.5% | 44.80% | 60 / 100 |
| 固定分块、混合检索与中文 Bigram | 87.0% | 78.60% | 85 / 100 |
| **当前配置 · 自适应分块、混合检索与中文 Bigram** | **85.5%** | **77.60%** | **84 / 100** |
| 逐条原文向量检索与来源筛选 | 93.5% | 81.33% | 91 / 100 |

在这批短文本上，开启中文 Bigram 后，自适应混合检索的 Recall@5 提高了 22 个百分点。逐条原文向量方案得分最高，真实长视频上的效果和索引成本仍需验证。

[六组结果与复现步骤](evaluation/rag100/README.md) · [100 道题与标准证据](evaluation/rag100/data/questions.json) · [逐题对照表](evaluation/rag100/results/questions.csv) · [交互报告（下载后打开）](evaluation/rag100/AI-Video-Analyzer-RAG100.html)

**下载治理**　两个 Redisson 客户端争用同一组 MySQL 和 Redis。单用户 12 次并发提交受理 3 次，随后 37 个不同用户再提交 37 次，系统共受理 30 个。另用真实 RocketMQ 验证失败重投，用本地短片验证 yt-dlp。见[执行流程、统计口径和复现命令](docs/download-governance.md)。

以下结果来自[隔离环境联调记录](docs/refactor-report-2026-12-19.md#端到端联调与模拟边界)。测试使用真实 RocketMQ、MySQL、Redis、MinIO、Qdrant、FFmpeg 和 Tesseract，ASR、Embedding 与大模型使用本地模拟接口。

**故障注入**　第三部视频首次 Map 返回无效 JSON，RocketMQ 重投后，前两部的结果得到复用，最终只汇总一次。

| A 片 Map | B 片 Map | C 片 Map | Reduce 汇总 |
| :---: | :---: | :---: | :---: |
| 1 次 | 1 次 | 2 次 | 1 次 |

- **并发去重** — 6 路并发提交同一分析目标，返回同一个任务 ID。
- **索引修复** — 删除一个向量点后更换分析目标，系统按原 ID 补建该点，语音转写累计只执行一次。
- **来源权限** — 未授权处理评论时，系统根据可用语音作答，返回部分完成并说明评论缺失。

[局部修订测试](server/src/test/java/com/example/server/service/LibraryRepairTest.java) · [端到端验证脚本](scripts/integration.mjs) · [隔离环境配置](scripts/compose.integration.yml) · [持续集成](https://github.com/17Sakura17/AI-Video-Analyzer/actions/workflows/ci.yml)

## 快速体验

### 前端演示

准备 Node.js 22，在仓库根目录执行以下命令。首次安装需要下载依赖，演示无需账号、模型密钥或数据库。

```bash
cd client
npm ci
npm run dev
```

| 演示入口 | 可以试的操作 |
| --- | --- |
| [核对本金](http://localhost:5173/?demo=amount) | 筛选画面证据，点击 00:24 回看本金计算过程。 |
| [区分讲者与评论](http://localhost:5173/?demo=comments) | 阅读示例评论，再点击 00:36 核对“15 万元”的前提。 |
| [跨视频对比](http://localhost:5173/?demo=compare) | 点击两列中的时间戳，分别回看两部视频的依据。 |

链接使用 Vite 默认端口 5173。如端口被占用，请按终端显示的地址替换端口号，保留完整的查询参数。

**演示范围**　[按月定投 · 60 秒](client/public/lessons/monthly.mp4) 和 [一次投入 · 36 秒](client/public/lessons/once.mp4) 均含普通话合成旁白、字幕和动态图表。视频播放与时间跳转使用真实文件，报告、讲稿、评论和耗时采用预设数据。检索和追问在本地按规则匹配，演示不衡量模型识别或推理精度。

### 完整部署

要分析自己的视频，请按[环境配置与升级指南](docs/local-setup.md)启动中间件、后端和前端。进入[工作台](http://localhost:5173/)登录后，可上传文件或导入获授权的链接。

[Windows 启动说明](docs/windows-local.md) · [环境变量模板](.env.example)

## 许可与致谢

- 开源代码致谢 [Xiaoc7r/DOVideo-AI](https://github.com/Xiaoc7r/DOVideo-AI) · Copyright (c) 2026 Majst · [MIT 许可](LICENSE)
- 两部教学短片的脚本和图表由本项目制作，中文旁白使用 [MeloTTS](https://github.com/myshell-ai/MeloTTS) 在本地合成。
