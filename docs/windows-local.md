# AI-Video-Analyzer 本机部署记录

> 文中项目名、文件路径、镜像和测试资源名已按 AI-Video-Analyzer 统一更新。历史验证数据沿用原记录。复用旧环境时，请先核对本机实际名称和备份，尤其是隔离测试库的地址。

第五阶段沿用第四阶段隔离预览和端口。请先在 server 目录执行 `mvnw.cmd -o package`，再从根目录运行下方预览脚本。切分参数、重建及回退见[第五阶段技术说明](video-semantic-chunks.md)。

> 第四阶段使用[隔离预览](video-fact-check.md)，前端端口 5175，后端端口 19095。更新搜索 Key 后从项目根目录运行 `powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\windows-fact-preview.ps1`。下文的 5173 和 9090 属于原环境，启动原环境可能对原库应用新迁移。

## 本地启动

升级旧部署前先按[重构报告](refactor-report-2026-12-19.md)排空旧消息、备份持久化数据并确认两条队列。下文保留了历史验收结果。

最终交付继续使用隔离预览：前端 5175，后端 19095，MySQL `ai_video_analyzer_v4_test_1214`，Redis 库 8，Qdrant 集合 `ai_video_analyzer_nasa_11937`。**不要使用根目录 `Start-AI-Video-Analyzer.cmd` 或 `windows-local.ps1 start` 启动最终版本**：它们指向原 5173/9090 环境和 `media_db`，可能对原库应用迁移。

重启电脑后，在项目根目录执行：

1. 打开 Docker Desktop，等待 Engine running。
2. 执行 `docker compose start`，保留现有容器和数据卷；若容器尚未创建，改用 `docker compose up -d --wait`。
3. 执行 `powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\windows-fact-preview.ps1`。
4. 打开 http://127.0.0.1:5175/，并确认下面两个健康检查均返回 UP：

```powershell
Invoke-RestMethod http://127.0.0.1:19095/health
Invoke-RestMethod http://127.0.0.1:5175/health
```

预览脚本从根目录 `.env` 读取授权开关，不再覆盖。当前最终配置为 `YOUTUBE_DOWNLOAD_APPROVED=true`、`BILIBILI_INGEST_APPROVED=true`、`BILIBILI_COMMENTS_APPROVED=true`、`BILIBILI_PROCESSING_APPROVED=true`、`LIBRARY_BILIBILI_CROSS_SOURCES=true`、`LIBRARY_YOUTUBE_CROSS_SOURCES=false`、`RAG_APPROVED_SOURCES=TITLE,DESCRIPTION,COMMENT`。B站访客评论仍只返回 3 条，保留 100 条上限、分页、超时、去重和部分成功状态。只更新 JAR 时，先在 `server` 目录执行 `mvnw.cmd -o package`，再重新运行预览脚本。环境变量只在 `.env` 中维护，不要把密钥写入脚本或文档。

2026-12-12，Windows 11 家庭中文版 x64，内存 16 GB。项目根目录为 `E:\aivideo\AI-Video-Analyzer`。以下命令在该目录的 PowerShell 中执行。

## 每天怎么用

> 以下“每天怎么用”和 5173/9090 命令保留原环境记录；最终版本请使用上面的 5175 预览启动步骤。

1. 打开 Docker Desktop，等到左下角显示 **Engine running**。双击项目根目录的 `Start-AI-Video-Analyzer.cmd`，等浏览器打开 [视频工作台](http://127.0.0.1:5173/)。若已在运行，直接访问工作台即可。带 `?demo` 的地址只有演示数据。
2. 点「登录 / 注册」→「去注册」，创建自己的账号并登录。测试账号的密码随机生成，验证结束后已退出。请固定使用同一个网址和浏览器，以便保留登录和续传记录。
3. 点击或拖入本地视频，支持 MP4、MOV、MKV、AVI、WEBM 和 M4V，前端上限为 410 × 5 MiB。中断时保留原文件，点「继续上传」并选择同一文件。视频卡片可用后再发起任务。
4. 只需要文字时，点「提取文字」。需要分析时，点「Video Agent」输入目标。YouTube 导入完成后单独提交分析。
5. 输入具体目标，例如「用一句话概括能源转换过程。只引用对应的语音原句，标明起始时间，不推测片段结束时间。」点「开始分析」或按 Ctrl + Enter。等进度结束，打开「分析详情」，点击时间戳核对画面。点「定位证据」搜索具体词语，或在「追问」里继续提问。
6. 等上传、转写和分析结束，再双击根目录 `Stop-AI-Video-Analyzer.cmd`，按 Y 确认。脚本会停止项目进程和容器，保留数据库、视频、向量和命名卷。关浏览器不会停止服务。需要释放更多内存时，等项目停止后再退出 Docker Desktop。

**费用和隐私**　音频片段会发送给硅基流动转写，包含转写和 OCR 结果的文本会用于模型分析和向量化。仅处理你获准上传到模型服务的内容。定位证据、追问、重新分析都可能增加费用。16 GB 内存下建议逐个处理视频。不要在任务进行中停止 Docker、重启后端或让电脑休眠。

### 从 WEB LINK 导入

登录后在工作台的 **WEB LINK** 输入框粘贴完整公开视频网址，按回车或点右侧箭头。等待「链接资源已入库」，中途不要重复提交。系统会打开 Video Agent 面板。可先播放、用「下载音频」检查音轨，再决定是否点击「开始分析」。导入与音频导出均不调用模型。请只处理你有权下载和分析的内容。

实测 [B 站 BV1S8ycz2Eq2](https://www.bilibili.com/video/BV1S8ycz2Eq2/) 可直接导入，未配置浏览器 Cookie。测试记录保存在独立测试账号下，个人账号需要自行导入一次。其他视频可能有登录、权限或区域限制。若失败，先在工具目录的 api.log 查看对应时间的错误；不要把含临时签名、Cookie 或密钥的日志发给他人。

## 当前配置

前端、后端和全部六个容器已运行，访问 [视频工作台](http://127.0.0.1:5173/) 可注册、登录、上传和回放。开发服务只监听本机。重启电脑后需要重新启动项目。

Windows 重启后，虚拟机平台和 WSL 的 InstallState 均为 1，Docker Linux 引擎 29.10.1 已正常响应。Flyway 三次迁移均成功，media_db 已到 V3。MinIO 的 media 桶已创建。两个 RocketMQ 主题已创建并注册。配置沿用根目录 `.env`，其中中间件凭据分别随机生成。不要发送密钥、整份配置或含凭据的日志。

## 模型和密钥

已加载本地密钥并完成真实模型验证。当前账号的语音转写列表中没有原模板的 TeleAI/TeleSpeechASR。本机只改了 `.env` 的 `ASR_MODEL`，改用 `FunAudioLLM/SenseVoiceSmall`。分析仍用 `deepseek-ai/DeepSeek-V3.2`，向量仍用 `BAAI/bge-m3`。未改模板或业务代码。

更新密钥或模型后，保存根目录 `.env`，等正在运行的任务结束，再从项目根目录执行下列命令。密钥为空时启动脚本只提供本地上传和回放等功能。请勿覆盖已初始化的数据库和中间件密码。

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\windows-local.ps1 restart-api
```

## PowerShell 启动、检查与停止

启动 Docker Desktop，等到 Linux 引擎就绪。以下命令复用已有镜像、依赖和 JAR。执行策略参数仅影响当前 PowerShell 子进程。

```powershell
Set-Location -LiteralPath 'E:\aivideo\AI-Video-Analyzer'
docker desktop status
docker info --format '{{.ServerVersion}}'
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\windows-local.ps1 start
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\windows-local.ps1 status
Invoke-RestMethod http://127.0.0.1:9090/health
Invoke-RestMethod http://127.0.0.1:5173/health
```

预期两次健康检查均返回 code 为 0、data 为 UP。前端入口为 [视频工作台](http://127.0.0.1:5173/)，后端入口为 [健康检查](http://127.0.0.1:9090/health)。MinIO 控制台为 [本地控制台](http://127.0.0.1:9001/)。

脚本的 `web`、`infra`、`api` 参数可分步启动。完整启动先确保 Vite 在运行，再按 scripts/dev-up.sh 处理 RocketMQ 命名卷属主、启动 Compose、检查 Qdrant、MinIO 与 Broker 注册，创建 video-analysis-topic 和 video-analysis-dead-topic。后端使用已打包的 JAR，最大 Java 堆为 1024 MB。新 MySQL 数据目录由镜像创建 media_db，Spring Boot 启动后由 Flyway 执行 V1 至 V3。未改动业务代码或全局 WSL 内存限制。

如需停止，先等待上传和分析任务结束。下列命令会结束脚本管理的前后端进程并执行 Compose stop，保留容器和数据。修改密钥后需要重启后端。

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\windows-local.ps1 stop
```

排障时先看 `status`。浏览器打不开就检查 5173，前端能打开但无法登录就比较两个健康检查结果。仅 9090 失败时检查后端日志和容器。如果 9090 正常、5173 的健康检查失败，检查 Vite 的代理配置。模型报 401 时核对密钥并重启后端，429 时先等待并查看平台额度，避免连续重试。日志在下方工具目录，分享前先移除凭据、签名链接和私人内容。

## 实装位置

工具目录为 `E:\aivideo\AI-Video-Analyzer-tools`。已将 JDK、Node、FFmpeg、Tesseract 的可执行目录追加到当前用户 PATH，并配置用户 JAVA_HOME。旧终端可能需要重新打开。

| 组件 | 版本及位置 |
| --- | --- |
| Temurin JDK | 21.0.13.1+2，工具目录下 jdk-21.0.13.1+2 |
| Node.js 和 npm | 22.24.0 和 10.9.9，工具目录下 node-v22.24.0-win-x64 |
| Maven Wrapper | Maven 3.9.12，用户目录 .m2\wrapper\dists，依赖缓存 .m2\repository |
| FFmpeg 和 FFprobe | 9.1，工具目录下 ffmpeg-9.1-essentials_build\bin |
| yt-dlp | 2026.12.06，工具目录下 yt-dlp\yt-dlp.exe，已加入当前用户 PATH |
| Tesseract | 5.5.3.20260724，工具目录下 tesseract，tessdata 内有 chi_sim、eng |
| WSL | 3.0.5.0，默认版本 2，Linux 内核 6.18.58.1-1 |
| Docker Desktop | 4.102.0.247973，C:\Program Files\Docker\Docker，随附 Compose v5.8.1 |
| 构建产物 | client\node_modules、client\dist、server\target\AI-Video-Analyzer.jar |
| 下载与日志 | 工具目录下 downloads、package.log、package.err.log、web.log、web.err.log。API 启动后写入 api.log、api.err.log |

WEB LINK 使用根目录 `.env` 中的 `YTDLP_PATH=E:/aivideo/AI-Video-Analyzer-tools/yt-dlp/yt-dlp.exe` 和 `FFMPEG_DIR=E:/aivideo/AI-Video-Analyzer-tools/ffmpeg-9.1-essentials_build/bin`。已核对官方发布文件的 SHA-256。当前使用 Windows 现有代理配置，未更改代理，未启用 Cookie。若移动工具目录，更新这两个路径和用户 PATH，然后执行上面的 restart-api。

项目原始 Compose 保持不变，Docker Compose 自动合并根目录 `docker-compose.override.yml`。Quay 返回 401，MinIO 旧下载地址返回 410，故使用 [MinIO 官方源代码](https://github.com/minio/minio/tree/RELEASE.2025-09-07T16-13-09Z) 构建了同版本本机镜像 `ai-video-analyzer-local/minio:RELEASE.2025-09-07T16-13-09Z`，提交 07c3a429bfed433e49018cb0f78a52145d4bedeb。Go 1.24.13 只在构建容器内运行，源码、产物位于工具目录 minio-build，缓存位于 ai-video-analyzer-go-cache 卷。仅在本机镜像丢失时运行 `powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\windows-minio.ps1`。

Qdrant 曾对 Windows 挂载目录发出文件系统警告。确认没有任何集合后改用 Docker 命名卷，原始 qdrant/data 目录保留。不要移除覆盖配置或清理命名卷。

## 数据与验证

### WEB LINK 故障与修复验证

后端两次记录 `Cannot run program "yt-dlp": CreateProcess error=2`，Windows 找不到下载程序。YtDlpUtils 调用外部进程失败后，ApiExceptionHandler 对外统一返回 HTTP 500 和「服务暂时不可用」。已安装缺少的下载器并重启后端，前端和业务代码没有改动。

经前端代理向 `/media/upload-url` 提交 B 站链接，返回 HTTP 200，测试媒体 ID 7 状态为 COMPLETED。MinIO 回放取得 133,813,683 字节，完整文件 MD5 与数据库一致。FFprobe 检出 382.08 秒的 1920×1080 H.264 视频和 AAC 音轨，FFmpeg 抽帧成功，后端 `/analysis/download` 成功导出 5,631,989 字节的 MP3。此次未对该视频执行收费转写或 Agent 推理。另用旧合成样片复验了本地单文件上传、分片合并、回放和两条 SSE 初始订阅。

| 服务 | 本机端口 | Compose 数据位置 |
| --- | --- | --- |
| MySQL 8.0 | 3307 | mysql/data |
| Redis 7.4 | 6379 | redis/data |
| MinIO | 9000、9001 | minio/data |
| Qdrant 1.18.2 | 6333 | ai-video-analyzer_qdrant-windows 命名卷 |
| RocketMQ 5.3.4 | 9876、10909、10911 | rocketmq-store、rocketmq-logs 命名卷 |

前端 npm ci、25 项测试和构建通过。后端 Maven 离线复验打包成功，29 项测试通过，无跳过。通过 FFmpeg 实测 12 秒 H.264/AAC 视频的 MP3 切片与关键帧抽取，Tesseract 识别出“太阳能测试 SOLAR ENERGY 2026”。测试文件位于工具目录 media-check\solar.mp4，共 13,230,246 字节。

后端和 Vite 代理 /health 均返回 UP。单文件上传通过，三片上传、状态查询、重复提交合并请求和逐字节回放比对均通过。两个 SSE 订阅都收到初始状态。以下测试每次会创建独立测试账号并保留样例上传记录。第二条需事先启用真实模型，可能产生费用。

```powershell
node .\scripts\windows-smoke.mjs
node .\scripts\windows-smoke.mjs --models
```

离线验证脚本 `scripts/windows-offline-check.mjs` 使用临时 19090 后端、独立 RocketMQ 测试主题 ai-video-analyzer-offline-check 和 ai-video-analyzer-offline-dead、Redis 库 14 和 Qdrant 集合 ai_video_analyzer_offline_check，复用 MySQL 与 MinIO 并保留测试记录。外部语音识别、向量及聊天接口均使用本机固定响应，未验证真实模型效果。主后端不会使用这些固定响应。

离线复验已通过，日志在工具目录的 offline-final.log 和 offline-api.log。样片 ID 5 在一轮内依次收到 PLAN_COMPLETED、EXECUTOR_COMPLETED、CRITIC_PASSED 和 COMPLETED，转写也收到完成事件。实际抽帧后识别到了画面文字，Qdrant 的向量写入及查询均返回 HTTP 200，证据搜索命中一条。重复样片和相同目标另一次触发了 COMPLETED_REUSED。临时后端和本地测试接口已退出。

### 真实模型复验结果

2026-12-12，主后端通过 Vite 代理完成一次真实分析和一次证据搜索，测试视频 ID 为 6。使用原 12 秒合成样片，仅在内存中为上传副本增加 MP4 空闲块，避免命中离线测试的内容缓存。原文件、音轨、画面和时间戳未变。手动上传最初的离线样片有可能复用旧结果。

| 检查 | 实测结果 |
| --- | --- |
| 上传和转写 | 三片合并与逐字节回放通过。Agent 内调用 ASR 1 次，收到 37 字转写，包含太阳能电池板、阳光转化为电能和编号 2026。OCR 1 次。 |
| Agent 和 SSE | 收到消费、解析、规划、执行、校验、补充证据、重新规划及最终完成事件。两轮后保留 ANALYSIS_COMPLETED_WITH_WARNINGS。 |
| 时间戳证据 | Critic 要求把每条结论绑定到更精确的原文。起点 00:00 可核对。项目按 60 秒切片，报告里的 0 到 60000 毫秒指切片范围，样片实际只有 12 秒。 |
| Embedding 和 RAG | 短视频走直接分析路径。另用「太阳能」调用证据搜索，正式集合 video_chunks 为 green，写入 1 条 1024 维向量，写入和查询均返回 HTTP 200，命中 00:00 的 ASR+OCR 证据。未验证长视频跨片段排序。 |
| 费用范围 | 应用记录分析阶段 6 次、证据搜索阶段 2 次语言模型调用。未单独再做转写。估算 token 不是平台账单，实际扣费以硅基流动控制台为准。 |

工具目录中的 `real-check.log` 保存本次测试摘要。上面的 `--models` 命令每次会重新发起真实请求，日常启动无需运行。

如需重新构建，可在停止项目后运行以下命令。

```powershell
Push-Location client
npm.cmd ci
npm.cmd test
npm.cmd run build
Pop-Location
Push-Location server
.\mvnw.cmd -s .mvn/central-settings.xml package
Pop-Location
```
