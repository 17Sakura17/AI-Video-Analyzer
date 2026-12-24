# 本地运行与升级

[返回项目首页](../README.md) · [Windows 启动与停止](windows-local.md)

只看交互示例时，按首页的前端步骤运行即可。使用真实账号、上传或跨视频任务时，下面的命令均从仓库根目录开始，在 Bash 终端中执行。运行前请确认视频处理授权与外部模型调用费用。

**已有部署升级前请先备份。** 保留本机 `.env` 和已有数据目录。使用原来的数据库账号、对象存储凭据和 Compose 项目名（`COMPOSE_PROJECT_NAME`），以便定位原有数据卷。先结束旧任务，排空旧版消息队列。核对[迁移与回退说明](refactor-report-2026-12-19.md#升级与回退)和[V9 升级记录](AI-Video-Analyzer-Phase3-说明.md#使用和升级)，再更新前后端。新版本使用新的浏览器草稿键和 Redis 事件频道，旧草稿不会自动迁移。数据库和文件不会因本次更名被主动重命名。

Windows 本地脚本使用 `Start-AI-Video-Analyzer.cmd` 和 `Stop-AI-Video-Analyzer.cmd`。使用前先按[本机部署说明](windows-local.md)核对环境和端口。已有工具目录可以通过系统环境变量 `AI_VIDEO_ANALYZER_TOOLS` 指定，已有 MinIO 镜像可以通过 `.env` 中的 `AI_VIDEO_ANALYZER_MINIO_IMAGE` 指定。

**在线导入升级**　后端启动时通过 Flyway 应用 V10。先停止旧版消费者，所有实例使用相同的下载配置。前端与扩展需能处理异步导入回执。七个环境变量、默认值及验证步骤见[下载治理说明](download-governance.md)。

### 环境要求

| 组件 | 要求 | 说明 |
| :--- | :--- | :--- |
| JDK | 21 | 后端运行环境 |
| Node.js | 22 | Vue 与 Vite 构建环境 |
| Docker | Compose v2 | 启动 MySQL、Redis、MinIO、Qdrant 与 RocketMQ |
| FFmpeg | 可在终端调用 | 音频切分与关键帧抽取 |
| Tesseract | 安装 `chi_sim` 与 `eng` | 中英文关键帧 OCR |
| yt-dlp | 可选 | 仅解析在线视频链接时需要 |

先确认以下命令在当前终端可用。

```bash
java -version
node --version
docker compose version
ffmpeg -version
tesseract --version
```

### 1. 准备配置

```bash
cp -n .env.example .env
```

已有配置时请跳过复制命令。编辑 `.env`，至少替换数据库、Redis、MinIO、Qdrant 的示例密码并设置 `SILICONFLOW_API_KEY`。全新数据库中 `DB_USERNAME` 与 `MYSQL_APP_USER` 应保持一致。`MYSQL_ROOT_PASSWORD` 仅供数据库初始化使用。密钥只保存在本地 `.env`，不要提交到仓库。

默认 LLM 为 `deepseek-ai/DeepSeek-V3.2`。请按账号可用的模型设置转写、推理和向量化配置。`LLM_TIMEOUT_SECONDS` 默认是 `300`，用于避免长视频证据分析在模型响应尚未返回时过早超时。模型或超时配置变更后需要重启后端。

### 2. 启动中间件

项目附带的 Windows Compose 覆盖配置默认使用本地 MinIO 镜像。首次部署前请按[本机部署说明](windows-local.md)准备相应镜像，或在 `.env` 中将 `AI_VIDEO_ANALYZER_MINIO_IMAGE` 设为本机已有的兼容镜像标签。

```bash
./scripts/dev-up.sh
```

脚本会检查本机命令与版本、校验 Compose 配置，并等待 MySQL、Redis、MinIO、Qdrant 和 RocketMQ 启动。中间件与后端默认只监听 `127.0.0.1`，不会直接暴露到局域网。远程部署时再显式修改 `SERVER_ADDRESS` 并配置反向代理。

### 3. 启动后端

```bash
set -a
source .env
set +a

cd server
./mvnw spring-boot:run
```

后端默认地址为 `http://localhost:9090`，启动时会初始化项目所需数据表。可在另一终端检查健康状态。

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

浏览器访问 `http://localhost:5173`。开发环境默认通过 Vite 代理访问后端。后端地址不同时修改 `VITE_DEV_PROXY_TARGET`，前后端分开部署时再设置 `VITE_API_BASE_URL`。

用 [单片示例](http://localhost:5173/?demo) 或 [双片对比](http://localhost:5173/?demo=compare) 可查看两段内置 MP4、示例讲稿、预设报告和演示评论。真实分析请退出示例后登录，上传本地视频或导入有权处理的在线内容。

### 常见问题

| 现象 | 处理方式 |
| :--- | :--- |
| 后端无法连接 MySQL 或 Redis | 运行 `docker compose --env-file .env ps`，确认服务健康且 `.env` 密码一致 |
| 页面提示无法连接后端 | 先访问 `/health`。再检查 `VITE_DEV_PROXY_TARGET` 或 `VITE_API_BASE_URL` |
| 视频解析提示命令不存在 | 确认 `ffmpeg`、`tesseract` 可在终端执行，必要时配置 `FFMPEG_DIR`、`OCR_COMMAND` |
| AI 接口返回 401 或模型不可用 | 检查 `SILICONFLOW_API_KEY` 与模型名称，修改后重启后端 |
| Maven 提示 `maven-default-http-blocker` | 在 `server` 目录执行 `./mvnw -s .mvn/central-settings.xml spring-boot:run`，临时绕过失效的用户级镜像 |

停止本地中间件：

```bash
docker compose --env-file .env down
```

该命令不会删除 `mysql/data`、`redis/data`、`minio/data`、`qdrant/data` 或 RocketMQ 命名卷。需要完全重置时请先备份，再使用 `docker compose --env-file .env down --volumes` 并手动清理这些数据目录。
