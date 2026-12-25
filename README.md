<div align="center">
  <img src="client/public/mark.svg" width="56" alt="">
  <h1>AI-Video-Analyzer</h1>
  <strong>长视频问答与跨视频观点对比</strong>
  <p>从讲者原话、画面文字、标题、简介和观众评论中找证据，沿引用回看原片。</p>
  <p>
    <a href="#快速体验">免密钥演示</a> ·
    <a href="docs/local-setup.md">完整部署</a> ·
    <a href="docs/architecture.md">系统架构</a> ·
    <a href="docs/development.md">源码与测试</a> ·
    <a href="#测试与验证">评测结果</a>
  </p>
</div>

## 项目预览

**两部视频都说投入了 12 万元，能直接比较收益吗？**

在[跨视频演示](#快速体验)中，点击 A 片的 **00:24**，画面给出「每月 1,000 元 × 120 期」。再点 B 片的 **00:12**，可以看到 12 万元在第一天就已全部投入。两种方式投入的总额相同，投入时间不同。要比较收益，还缺少各次买入价和期末价格。

[![跨视频报告并排列出两种投入方式，点击证据时间戳可以分别回看两部短片](docs/images/cross-video.png)](docs/images/cross-video.png)

<details>
<summary>查看单片分析、证据检索和工作台截图</summary>

[![定位到第 36 秒，核对 15 万元是演算假设还是实际结果](docs/images/video-agent-demo.png)](docs/images/video-agent-demo.png)

[工作台首页](docs/images/video-library.png) · [三个提问模板](docs/images/agent-compose.png) · [完整报告](docs/images/agent-result.png) · [登录窗口](docs/images/login-register.png)

</details>

## 快速体验

安装 Node.js 22，在仓库根目录运行以下命令。首次安装需要联网。前端演示无需账号、数据库或模型密钥。

```bash
cd client
npm ci
npm run dev
```

启动后打开以下任一入口。若端口被占用，使用终端显示的地址并保留 `?demo=...` 参数。

| 入口 | 可以核对什么 |
| --- | --- |
| [单片问答](http://localhost:5173/?demo=amount) | 筛选画面文字，点击 00:24 查看本金计算过程。 |
| [观众评论](http://localhost:5173/?demo=comments) | 对照评论和 00:36 的讲解，判断「15 万元」是收益承诺还是演算假设。 |
| [跨视频对比](http://localhost:5173/?demo=compare) | 分别回看 A、B 两部短片，比较投入时间和依据。 |

演示播放[按月定投](client/public/lessons/monthly.mp4)和[一次投入](client/public/lessons/once.mp4)两部本地短片。报告、转写、评论和耗时均为预设数据，检索及追问在浏览器内按规则匹配。

**分析自己的视频**　按[本地部署指南](docs/local-setup.md)或 [Windows 指南](docs/windows-local.md)启动后端，退出演示并登录。也可以通过 [Chrome 扩展](extension/README.md)提交在线视频链接。

## 核心功能

| 环节 | 实现与使用效果 |
| --- | --- |
| 本地上传与在线导入 | 本地文件按 5 MiB 分片，断线后仅补传缺失部分。YouTube 支持复用已关联原片、获准下载或仅登记资料。B 站普通投稿需单独启用。[接入与权限](docs/online-sources.md) |
| 多源证据 | ASR 转写和关键帧 OCR 按时间轴对齐。标题、简介与评论单独保留出处，避免将观众提问归给讲者。 |
| 长视频检索 | 按话题切分视频，先召回相关内容块，再结合分钟窗口的语义、口播词项和画面文字定位原句。可按问题限定证据来源。 |
| 问答与观点对比 | 每次从知识库选择 1–3 部视频。按统一维度逐片取证并归纳共识、分歧和缺失信息，引用保留视频归属。 |
| 后台执行与恢复 | 导入与分析分别投递到独立的 RocketMQ 主题。任务落库后发送，未确认时按原 ID 补投。SSE 断开后可回查状态，重投时复用有效阶段结果。 |
| 并发与用量控制 | 下载、平台采集、分析分别限流。原片下载另设并发、积压和每日流量上限，多视频分析共用单次执行预算。[下载治理](docs/download-governance.md) |

平台资料的采集、模型处理与跨视频使用分别校验。原片下载和跨视频平台资料默认受限，未授权或缺失的来源不会作为证据。

## Agent 分析流程

用户直接提问，也可从「标题与内容核对」「观众观点分析」「数据与论据分析」三个模板开始。[路由器](server/src/main/java/com/example/server/service/StrategyRouter.java)在一次模型请求中选择策略与所需来源，服务端再逐片核对归属、权限和资料有效期。

| 示例问题 | 策略 | 执行方式 |
| --- | --- | --- |
| 本金是多少？ | Stuff | 检索后直接回答，程序核对证据引用。 |
| 讲者是否承诺十年后拿到 15 万元？ | Planner–Executor–Critic | 先检索，再规划和生成。复核结论时若发现缺口，定向补查原话和评论。 |
| 两部视频对收益的说法是否一致？ | Map–Reduce | 确定比较维度，逐片并行取证，汇总后复核观点归属与矛盾。 |

### 长视频如何定位原句

用户问「受访者不想公开哪项住址细节」，口播里说的是「隐去自家门牌」。即使没有命中关键词，系统也能利用这段口播与问题的语义相似度找到原句。

1. **召回内容块。** 分块时比较相邻 60 秒窗口的语义变化，目标块长为 5 分钟。检索时结合向量、关键词和画面文字，每部视频最多选出 3 个相关块。
2. **定位原始片段。** 所有两级视频检索默认复用分块时保存的分钟向量。系统计算当前问题与候选片段所在窗口的语义相似度，直接计入片段得分，无需逐片段调用 Embedding 或新建索引。

单视频证据搜索、追问检索、Stuff 问答、PEC 初检与定向补证、Map–Reduce 逐片取证共用这套评分规则。仅查画面、缺少有效口播或窗口向量不可用时，沿用原评分。只查标题、简介或评论时跳过视频分块检索。

设置 `LIBRARY_WINDOW_SCORING=false` 并重启后端可为所有入口关闭分钟向量复用。[各入口的证据选择与回退条件](docs/architecture.md#分钟向量如何参与片段评分)

[系统架构与恢复流程](docs/architecture.md) · [源码入口及测试命令](docs/development.md) · [历史实验记录](docs/archive/README.md)

## 技术栈

| 模块 | 组件 |
| --- | --- |
| 后端与任务 | Java 21、Spring Boot、MyBatis-Plus、RocketMQ、Redis、Redisson、SSE |
| 数据存储 | MySQL 保存任务与阶段结果，MinIO 存储媒体，Qdrant 存储向量索引 |
| 解析与分析 | yt-dlp、FFmpeg、Tesseract OCR、ASR、LangChain4j、Embedding 与大语言模型 |
| 客户端 | Vue 3、Vite、Chrome 扩展 |

## 测试与验证

### 多源 RAG 离线评测

在同一批 **20 份合成视频文本、100 道单视频证据检索题** 上，对照原有六组方案与当前默认配置。各组复用预先生成的 BGE-M3 向量，按题统计前五条结果。下表衡量知识库的证据检索效果，未运行真实视频转写、在线路由或最终回答生成。

| 检索配置 | Recall@5 | MRR@5 | 找齐全部证据 |
| --- | ---: | ---: | ---: |
| 固定五分钟分块，按块摘要向量排序 | 46.0% | 28.50% | 41 / 100 |
| 固定分块与混合检索，关闭中文 Bigram | 77.5% | 43.15% | 72 / 100 |
| 自适应分块与混合检索，关闭中文 Bigram | 63.5% | 44.80% | 60 / 100 |
| 固定分块、混合检索与中文 Bigram | 87.0% | 78.60% | 85 / 100 |
| 原配置 C2 · 自适应分块、混合检索与中文 Bigram | 85.5% | 77.60% | 84 / 100 |
| **默认配置 W30 · 在 C2 的片段评分中复用分钟向量** | **90.5%** | **82.40%** | **89 / 100** |
| 逐条原文向量检索与来源筛选 | 93.5% | 81.33% | 91 / 100 |

相比 C2，分钟向量复用让 Recall@5 提高 **5.0 个百分点**，MRR@5 提高 **4.8 个百分点**。20 道语义改写题的 Recall@5 从 60% 升至 80%。七组中，逐条原文向量检索的 Recall@5 最高，W30 的 MRR@5 最高。

**验证范围**　普通搜索与知识库检索在相同查询向量和词项下逐题对照。PEC 另测上下文筛选和指定时间戳补证。真实查询改写、PEC 最终回答质量及真实视频时延仍待独立评测。

**已知限制**　T067 中，关于照片年份的口播挤掉了正确的「半边徽章」证据。语音与画面一起检索时，同片段的无关画面也可能随口播提分。

[分钟向量对照与复现](evaluation/rag100-w30/README.md) · [W30 逐题排名](evaluation/rag100-w30/rankings.json) · [100 道题与标准证据](evaluation/rag100/data/questions.json)

[原六组结果与复现](evaluation/rag100/README.md) · [原六组逐题对照](evaluation/rag100/results/questions.csv) · [原六组交互报告（下载后打开）](evaluation/rag100/AI-Video-Analyzer-RAG100.html)

### 后端可靠性验证

| 场景 | 隔离测试观测 |
| --- | --- |
| 下载准入 | 两个 Redisson 客户端在同一 JVM 内竞争，同一用户 12 次提交受理 3 次。随后 37 个不同用户提交，合计受理 30 个。 |
| 分析去重 | 6 路并发提交同一目标，返回相同的任务 ID。 |
| 跨视频恢复 | 第三部视频第一次返回无效 JSON。重投后三部视频的 Map 执行次数分别为 1、1、2，Reduce 只执行 1 次。 |
| 索引修复 | 删除一个向量点并更换分析目标后，按原 ID 补建向量点，语音转写累计执行 1 次。 |

下载测试按场景使用真实中间件与受控下载器。分析故障测试使用真实 RocketMQ、MySQL、Redis、MinIO、Qdrant、FFmpeg 和 Tesseract，ASR、Embedding 与大模型由本地接口模拟。结果反映这些条件下的恢复行为。

[下载测试与复现](docs/download-governance.md#隔离验证) · [分析故障注入记录](docs/refactor-report-2026-12-19.md#端到端联调与模拟边界) · [CI 配置](.github/workflows/ci.yml)
