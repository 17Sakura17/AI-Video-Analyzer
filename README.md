<div align="center">
  <h1>AI-Video-Analyzer</h1>
  <p>长视频智能分析与跨视频问答平台</p>
  <p>
    <img src="https://img.shields.io/badge/Java-21-E76F00?style=flat-square" alt="Java 21">
    <img src="https://img.shields.io/badge/Spring%20Boot-3.5.9-6DB33F?style=flat-square" alt="Spring Boot 3.5.9">
    <img src="https://img.shields.io/badge/Vue-3-42B883?style=flat-square" alt="Vue 3">
    <img src="https://img.shields.io/badge/MySQL-8-4479A1?style=flat-square" alt="MySQL 8">
    <img src="https://img.shields.io/badge/Redis-7-DC382D?style=flat-square" alt="Redis 7">
    <img src="https://img.shields.io/badge/RocketMQ-5.3.4-D77310?style=flat-square" alt="RocketMQ 5.3.4">
    <img src="https://img.shields.io/badge/LangChain4j-Agent-20232A?style=flat-square" alt="LangChain4j">
    <a href="./LICENSE"><img src="https://img.shields.io/badge/License-MIT-blue?style=flat-square" alt="MIT License"></a>
  </p>
</div>

上传本地视频或导入在线视频，输入要解决的问题。AI-Video-Analyzer 结合语音转写和画面文字分析视频内容，并用时间戳标明依据。有授权的在线资料还可用于对照标题、简介和观众评论。也可以在视频知识库中选择多个视频，比较不同视频的观点。

## 第三阶段学习版

基于 `a1bb9f0`，已增加 V9 数据库迁移。先看[改动、面试讲法与验证范围](docs/AI-Video-Analyzer-Phase3-说明.md)，再按[源码阅读与复测指南](SOURCE-PACKAGE.md)定位具体模块。

## 项目预览

启动前端后打开[演示工作台](http://localhost:5173/?demo)，查看金融科普示例《指数基金定投十年能实现财富自由吗》。示例用一笔假设的定投账目，展示如何从视频中区分累计投入、期末市值和两者的差额。

点击「更换产物」可试用三个快捷模板。**标题与内容核对**关注标题的主张，**观众观点分析**区分讲者和评论者的观点，**数据与论据分析**检查数字的条件和依据。点击模板只会填入可编辑的分析目标，点击「开始分析」才会提交。

![AI-Video-Analyzer 视频工作台](docs/images/video-library.png)

| 输入分析目标 | 查看分析结论与时间戳 |
| --- | --- |
| [![输入目标](docs/images/agent-compose.png)](docs/images/agent-compose.png) | [![分析结果](docs/images/agent-result.png)](docs/images/agent-result.png) |

[登录与注册](docs/images/login-register.png) · [查看分析面板](docs/images/video-agent-demo.png)

升级前请阅读[新版架构与迁移报告](docs/refactor-report-2026-12-19.md)。新旧消息结构不同，需要先排空旧队列。请保留原有环境与授权配置。

## 核心功能

长视频处理天然是**长耗时、高资源消耗、外部调用成本敏感**的场景。AI-Video-Analyzer 的设计都围绕这一背景展开，可以概括为四层能力。

### 🎬 可靠的视频任务链路

> 把大文件上传与耗时的视频解析从请求主链路中剥离，提交即返回，不阻塞、不重复烧钱。

- **分片上传 + 断点续传** — 前端按 5 MB 分片，Redis 记录已完成分片，MinIO 保存合并后的视频，弱网中断后可从断点续传。
- **异步任务** — YouTube 导入和分析分别进两个 RocketMQ 主题。单视频与知识库共用分析主题。MySQL 保存任务和待投递时间，Redis 预留提交，Redisson 按任务和内容分别加锁。
- **配额与重试** — Redis Lua 令牌桶分别计量分析与平台采集。ASR 与普通模型调用仅对可重试错误做有限退避。

### 🧩 时序多模态 VideoContext

> 把语音、画面文字与时间戳融合成一份可检索、可校验的统一上下文。

- **双分支抽取** — FFmpeg 将音频按 60 秒切片，同时通过场景变化检测抽取关键帧，并以 30 秒保底采样避免遗漏静态板书。
- **并行与容错** — ASR 与 OCR 使用独立有界线程池并行执行；相邻画面通过感知哈希去重，单路失败时仍保留另一条有效信息。
- **统一结构** — 语音区间、OCR 文本、关键帧与时间戳被合并为统一的 `VideoSegment`，后续检索与校验不再依赖底层模型格式。

```text
[02:00 - 03:00]
ASR      每月定投 1000 元，连续投十年，一共投入多少钱？
OCR      1000 元 × 120 个月 = 12 万元
Evidence frame_000125.jpg
```

### 🔁 有证据约束的 AgentLoop

系统按问题和证据类型选择处理路径。模型给出一次路由建议，Java 检查策略、来源、当前用户及各视频的授权快照，超时或无效输出按规则降级。

- **Stuff** 合并检索证据，生成一次结构化回答，由 Java 核对引用。
- **PEC** 先检索，再由 Planner 拆解、Executor 写草稿、Critic 检查。缺证时按反馈补充检索，默认最多两轮。
- **Map-Reduce** 先确定统一比较维度，再并行提取各视频观点。融合和复核保留原片、资料、评论各自的出处。

涉及语音与画面时按需解析。标题、简介和评论只在读取、处理和引用许可有效时使用。证据不足会标注缺口。

### 🔍 长视频检索与断点恢复

> 面向数小时长视频的分段检索，以及分阶段可恢复的任务状态机。

- **混合检索** — 默认按语义规划分块，异常回退固定五分钟。先排序块，再选择带时间信息的原始片段。窗口向量仅供分块规划使用。
- **优雅降级** — Qdrant 或 Embedding 服务不可用时，退化到本地关键词与已有向量排序，不阻断主分析链路。
- **断点恢复** — Checkpoint 以 MySQL 为恢复真源、Redis 为热缓存，持久化 `VideoContext`、分块、计划、Critic 状态与最终结果。
- **状态可观测** — 前端通过 SSE 接收任务阶段；失败消息写入独立失败主题与失败任务表，可由管理接口重新投递。

## 系统流程

```mermaid
sequenceDiagram
    autonumber
    actor User as 用户
    participant Web as Vue 工作台
    participant API as Spring Boot API
    participant MQ as RocketMQ
    participant Worker as 分析消费者
    participant Context as VideoContext
    participant Search as Qdrant 检索
    participant Agent as AgentLoop
    participant State as MySQL + Redis

    alt 本地文件
        Web->>API: 分片上传并请求同步合并
        API-->>Web: mediaId
    else YouTube
        Web->>API: 登记链接
        API->>State: 保存导入任务
        API->>MQ: video-import-topic
        API-->>Web: importTaskId 或有效媒体
        Web->>API: 查询导入终态与媒体
    end
    User->>Web: 选择媒体并填写目标
    Web->>API: 单视频或知识库提问
    API->>State: 查重、配额、保存待投递记录
    API->>MQ: video-analysis-topic
    API-->>Web: 任务 ID
    MQ->>Worker: 按任务 ID 和任务键执行
    Worker->>State: 锁内核验结果和阶段记录
    Worker->>Agent: 路由并逐视频检查来源
    opt 需要视频内部证据
        Worker->>Context: MD5 锁内补齐上下文与索引
    end
    Worker->>Search: 授权范围内检索
    Search-->>Agent: 相关原始证据
    Agent->>State: 保存策略对应的阶段和结果
    Worker-->>Web: SSE 进度与终态
    Web->>API: 使用任务 ID 查询结果
    Web-->>User: 展示结论、证据与后续追问
```

## 技术栈

| 层次 | 技术 | 用途 |
| :--- | :--- | :--- |
| Web | Vue 3、Vite、SSE、Marked | 上传、Agent 工作台、实时进度与安全 Markdown 展示 |
| API | Java 21、Spring Boot 3.5.9、Undertow、MyBatis-Plus | 鉴权、媒体管理、任务编排与 REST API |
| 异步与缓存 | RocketMQ 5.3.4、Redis 7.4、Redisson | 异步削峰、状态缓存、限流、锁与消费幂等 |
| 数据与存储 | MySQL 8、MinIO、Qdrant | 业务数据、视频对象、Checkpoint 与向量检索 |
| 视频与 AI | FFmpeg、Tesseract、LangChain4j、DeepSeek、TeleSpeechASR、BGE-M3 | 音视频处理、多模态解析、Agent 推理与 Embedding |
| 部署 | Docker Compose | 本地中间件编排 |

## 本地运行

下载源码包 `AI-Video-Analyzer.zip` 后，在解压得到的 `AI-Video-Analyzer` 目录中执行命令。源码包包含前后端、浏览器扩展和部署脚本。运行 `./mvnw package` 后，后端构建产物为 `server/target/AI-Video-Analyzer.jar`。

**已有部署升级前请先备份。** 保留本机 `.env` 和已有数据目录。使用原来的数据库账号、对象存储凭据和 Compose 项目名（`COMPOSE_PROJECT_NAME`），以便定位原有数据卷。先结束旧任务，再一并更新前后端。新版本使用新的浏览器草稿键和 Redis 事件频道，旧草稿不会自动迁移。数据库和文件不会因本次更名被主动重命名。

Windows 本地脚本使用 `Start-AI-Video-Analyzer.cmd` 和 `Stop-AI-Video-Analyzer.cmd`。使用前先按[本机部署说明](docs/windows-local.md)核对环境和端口。已有工具目录可以通过系统环境变量 `AI_VIDEO_ANALYZER_TOOLS` 指定，已有 MinIO 镜像可以通过 `.env` 中的 `AI_VIDEO_ANALYZER_MINIO_IMAGE` 指定。

### 环境要求

| 组件 | 要求 | 说明 |
| :--- | :--- | :--- |
| JDK | 21 | 后端运行环境 |
| Node.js | 22 | Vue 与 Vite 构建环境 |
| Docker | Compose v2 | 启动 MySQL、Redis、MinIO、Qdrant 与 RocketMQ |
| FFmpeg | 可在终端调用 | 音频切分与关键帧抽取 |
| Tesseract | 安装 `chi_sim` 与 `eng` | 中英文关键帧 OCR |
| yt-dlp | 可选 | 仅解析在线视频链接时需要 |

建议先确认命令均可用：

```bash
java -version
node --version
docker compose version
ffmpeg -version
tesseract --version
```

### 1. 准备配置

```bash
cp .env.example .env
```

编辑 `.env`，至少替换数据库、Redis、MinIO、Qdrant 的示例密码并设置 `SILICONFLOW_API_KEY`。全新数据库中 `DB_USERNAME` 与 `MYSQL_APP_USER` 应保持一致；`MYSQL_ROOT_PASSWORD` 仅供数据库初始化使用。密钥只保存在本地 `.env`，不要提交到仓库。

默认 LLM 为 `deepseek-ai/DeepSeek-V3.2`。历史示例模型 `deepseek-ai/DeepSeek-R1-Distill-Qwen-32B` 已被硅基流动禁用，会返回 `Model disabled`。`LLM_TIMEOUT_SECONDS` 默认是 `300`，用于避免长视频证据分析在模型响应尚未返回时过早超时；模型或超时配置变更后需要重启后端。

### 2. 启动中间件

项目附带的 Windows Compose 覆盖配置默认使用本地 MinIO 镜像。首次部署前请按[本机部署说明](docs/windows-local.md)准备相应镜像，或在 `.env` 中将 `AI_VIDEO_ANALYZER_MINIO_IMAGE` 设为本机已有的兼容镜像标签。

```bash
./scripts/dev-up.sh
```

脚本会检查本机命令与版本、校验 Compose 配置，并等待 MySQL、Redis、MinIO、Qdrant 和 RocketMQ 启动。中间件与后端默认只监听 `127.0.0.1`，不会直接暴露到局域网；远程部署时再显式修改 `SERVER_ADDRESS` 并配置反向代理。

### 3. 启动后端

```bash
set -a
source .env
set +a

cd server
./mvnw spring-boot:run
```

后端默认地址为 `http://localhost:9090`，启动时会初始化项目所需数据表。另开终端确认服务可用：

```bash
curl http://localhost:9090/health
```

成功时返回 `{"code":0,"message":"success","data":"UP"}`。

### 4. 启动前端

```bash
set -a
source .env
set +a

cd client
npm ci
npm run dev
```

浏览器访问 `http://localhost:5173`。开发环境默认通过 Vite 代理访问后端；后端地址不同时修改 `VITE_DEV_PROXY_TARGET`，前后端分开部署时再设置 `VITE_API_BASE_URL`。

只查看前端 Agent 工作台时，可以打开 `http://localhost:5173/?demo`。演示模式使用固定的模拟转写、评论、分析结果和追问回复，不加载原片或调用后端。真实分析需在正常模式下上传或导入视频，使用实际可用且已授权的证据。

### 常见问题

| 现象 | 处理方式 |
| :--- | :--- |
| 后端无法连接 MySQL 或 Redis | 运行 `docker compose --env-file .env ps`，确认服务健康且 `.env` 密码一致 |
| 页面提示无法连接后端 | 先访问 `/health`；再检查 `VITE_DEV_PROXY_TARGET` 或 `VITE_API_BASE_URL` |
| 视频解析提示命令不存在 | 确认 `ffmpeg`、`tesseract` 可在终端执行，必要时配置 `FFMPEG_DIR`、`OCR_COMMAND` |
| AI 接口返回 401 或模型不可用 | 检查 `SILICONFLOW_API_KEY` 与模型名称，修改后重启后端 |
| Maven 提示 `maven-default-http-blocker` | 在 `server` 目录执行 `./mvnw -s .mvn/central-settings.xml spring-boot:run`，临时绕过失效的用户级镜像 |

停止本地中间件：

```bash
docker compose --env-file .env down
```

该命令不会删除 `mysql/data`、`redis/data`、`minio/data`、`qdrant/data` 或 RocketMQ 命名卷。需要完全重置时请先备份，再使用 `docker compose --env-file .env down --volumes` 并手动清理这些数据目录。

## 目录结构

```text
AI-Video-Analyzer
├── client/              # Vue 3 工作台
├── server/              # Spring Boot API 与 Video Agent
├── extension/           # Chrome 侧边栏扩展
├── docs/                # 架构、部署和验证说明
├── evaluation/          # 评测样本和离线结果
├── scripts/             # 启动和复测脚本
├── rocketmq/            # Broker 配置
├── docker-compose.yml   # 中间件编排
└── .env.example         # 本地配置模板
```

## 来源与许可

AI-Video-Analyzer 基于 [Xiaoc7r](https://github.com/Xiaoc7r) 的开源视频分析项目二次开发。保留原作者 Majst 的版权声明，许可条款见 [MIT License](LICENSE)。
