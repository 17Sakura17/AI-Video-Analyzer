# 本地部署与升级

[免密钥演示](../README.md#快速体验) · [Windows PowerShell](windows-local.md) · [在线资料权限](online-sources.md) · [回归测试](development.md)

这里使用 Bash，在仓库根目录启动完整服务。仅体验界面、时间戳跳转和跨视频演示时，安装 Node.js 22 即可。真实分析会把音频、转写或获准使用的证据交给配置的模型服务，可能产生费用。

**已有部署先读[升级说明](#升级已有部署)。** 保留原来的 `.env`、Compose 项目名、数据目录和卷。以下初装步骤不要求删除任何现有数据。

## 1. 检查环境

使用 JDK 21、Node.js 22、Docker Engine 与 Compose v2，并确保 FFmpeg、ffprobe、Tesseract 可从启动后端的终端直接调用。OCR 需安装 `chi_sim` 和 `eng`。下载获准的在线原片时还需要 yt-dlp。

```bash
java -version
javac -version
node --version
docker info --format '{{.ServerVersion}}'
docker compose version
ffmpeg -version
ffprobe -version
tesseract --list-langs
```

## 2. 准备本地配置

```bash
cp -n .env.example .env
```

编辑根目录的 `.env`。启动脚本会在 Bash 中加载它。请只使用自己核对过的配置，值中含特殊字符时使用合适的引号，保留模板中 `DB_URL` 的引号。

| 变量 | 设置方法 |
| --- | --- |
| `DB_PASSWORD`、`MYSQL_ROOT_PASSWORD`、`REDIS_PASSWORD`、`MINIO_SECRET_KEY`、`QDRANT_API_KEY` | 将示例值分别换成本地生成的随机值。初次建库时 `DB_USERNAME` 和 `MYSQL_APP_USER` 保持一致。 |
| `MINIO_ACCESS_KEY` | 与 MinIO 服务使用同一账号。已有存储请沿用原来的有效配置。 |
| `SILICONFLOW_API_KEY` | 启动脚本要求有效配置。确认账号支持 `ASR_MODEL`、`EMBEDDING_MODEL` 与 `LLM_MODEL` 所选模型。 |
| `YTDLP_PATH`、`YTDLP_NODE_PATH`、`FFMPEG_DIR`、`OCR_COMMAND` | 工具不在 PATH 时配置可执行文件或对应目录。仅本地上传无需 yt-dlp。 |

不要提交 `.env` 或含凭据的日志。未获授权的在线资料处理开关保持默认值。

所有两级视频检索默认[复用分钟窗口向量](architecture.md#分钟向量如何参与片段评分)。沿用原配置名 `LIBRARY_WINDOW_SCORING`。若旧版 `.env` 写有 `LIBRARY_WINDOW_SCORING=false`，知识库、单视频搜索、追问和 PEC 都会关闭复用。删除该行或改为 `true`，重启后端即可启用。已有窗口可直接复用，无需重建索引。

### 在线下载的本地目录

下载器需要支持自定义后处理插件，验证版本为 `yt-dlp 2026.12.12`。后端从 JAR 解出仅包含随项目发布的续传钩子的临时插件目录，关闭默认插件搜索。请勿设置 `YTDLP_NO_PLUGINS`。不要求单独部署 Python 服务。

默认使用服务账号主目录下的 `.ai-video-analyzer/downloads`，可用 `DOWNLOAD_DIR` 改为专用的绝对路径。确保同一实例重启后仍能读写该目录。容器部署时应挂载本机持久卷，勿与上传分片、公开静态资源或其他用户账号共享。限制目录访问权限并预留合并音视频所需磁盘空间。默认每小时扫描一次，保留期为 24 小时。[配置和清理范围](download-governance.md#同机断点续传)

## 3. 准备 MinIO 镜像

默认启动会合并 [Compose 基础配置](../docker-compose.yml)与[本地覆盖配置](../docker-compose.override.yml)。后者使用 `pull_policy: never` 和本地镜像，并将 Qdrant 存到命名卷。首次运行请选以下一种方式。

**已有兼容镜像**　用 `docker image ls` 查到本地镜像名和标签，在 `.env` 设置 `AI_VIDEO_ANALYZER_MINIO_IMAGE`。镜像必须已经在当前 Docker 引擎中。使用下方默认标签时可留空。

**没有镜像**　使用 BuildKit 从固定版本的 MinIO 源码构建。首次构建需联网获取 Go 基础镜像、源码和依赖。命令只向构建器提供 [Dockerfile](../scripts/minio.Dockerfile)，无需上传本地配置和业务数据。

```bash
image=ai-video-analyzer-local/minio:RELEASE.2025-09-07T16-13-09Z
docker build -t "$image" - < scripts/minio.Dockerfile
docker run --rm "$image" --version
```

构建文件与 [Windows 构建脚本](../scripts/windows-minio.ps1)使用同一源码版本和归档校验值。若校验失败，请先核对上游版本与下载内容。

## 4. 启动中间件和后端

在第一个终端执行以下命令。先等脚本确认 MySQL、Redis、MinIO、Qdrant 和 RocketMQ 就绪，再启动后端。脚本会初始化 Broker 使用的目录和消息主题。

```bash
docker compose --env-file .env config --quiet
./scripts/dev-up.sh
```

```bash
set -a
source .env
set +a
cd server
./mvnw spring-boot:run
```

后端首次启动通过 Flyway 建表。在第二个终端验证 [健康接口](http://127.0.0.1:9090/health)，返回中的 `data` 应为 `UP`。

```bash
curl --fail http://127.0.0.1:9090/health
```

## 5. 启动前端

在第二个终端从仓库根目录执行。Vite 读取根目录配置，浏览器默认通过开发代理访问后端。

```bash
cd client
npm ci
npm run dev
```

打开[工作台](http://localhost:5173/)，注册并登录。先上传一段获准处理的短片，在提交分析前确认模型与计费设置。导入平台链接前先核对[在线资料的可用范围](online-sources.md)。

## 停止和排查

等待上传与分析任务结束，在两个终端分别按 Ctrl+C。从仓库根目录运行 `docker compose --env-file .env stop`，保留容器和数据。

| 现象 | 优先检查 |
| --- | --- |
| MinIO 镜像不存在 | 核对第 3 步的镜像标签、Docker 上下文及 `.env`。仅通过 `config --quiet` 不能证明镜像存在。 |
| 数据库连接失败 | 运行 `docker compose --env-file .env ps`，检查端口和凭据。已有 MySQL 数据目录不会因修改初始化变量而重置密码。 |
| 找不到后端 | 先检查 `/health`。后端端口变更时同步调整 `VITE_DEV_PROXY_TARGET`，再重启 Vite。 |
| 只能看到示例结果 | 从地址栏移除 `?demo=...`，回到工作台登录。 |
| 转写或模型调用失败 | 核对可用模型、密钥、额度和网络。修改配置后重启后端。避免分享含密钥的日志。 |
| Maven 使用了不可用的镜像 | 在 `server` 目录尝试 `./mvnw -s .mvn/central-settings.xml spring-boot:run`。 |

## 升级已有部署

暂停新提交、排空队列，再停止旧版消费者。备份数据库、配置、媒体和持久化卷，记录原 Compose 项目名。确认恢复方案后，先在隔离副本验证迁移。不要让不同版本的消费者同时处理新格式消息。

- [V7–V8 任务持久化与尝试标识](refactor-report-2026-12-19.md#升级与回退)
- [V9 分片合并回执与唯一约束](archive/upload-receipts-v9.md#v9-数据迁移)
- [V10 下载并发与流量记账](download-governance.md#部署与配置)

更新后端、前端和扩展后，核对迁移记录、旧媒体回放、任务回查和新提交。回退前先保全升级后新增的数据。
