# Windows 本地运行

[演示入口](../README.md#快速体验) · [通用部署](local-setup.md) · [在线资料配置](online-sources.md) · [历史样片测试](archive/windows-validation.md)

## 只看演示

安装 Node.js 22，打开 PowerShell，在仓库根目录执行以下命令。

```powershell
Set-Location client
npm.cmd ci
npm.cmd run dev
```

打开[跨视频演示](http://localhost:5173/?demo=compare)。默认端口被占用时使用终端显示的端口。演示只读内置样例，不需要 Docker 或模型密钥。

## 运行完整服务

**已有部署**　沿用原有工具目录、`.env`、Compose 项目名和数据卷。升级前请阅读[升级说明](local-setup.md#升级已有部署)。以下命令都从仓库根目录执行。

**新机器**　使用 Docker Desktop 的 Linux 容器模式。若 JDK、Node.js、FFmpeg 和 Tesseract 已经在 PATH 中，可在 Git Bash 中直接使用[通用部署步骤](local-setup.md)。下面的 PowerShell 启动器适用于按指定目录放置的工具。

### 准备工具和配置

[启动脚本](../scripts/windows-local.ps1)优先使用 `AI_VIDEO_ANALYZER_TOOLS`。未设置时，脚本会查找与仓库同级的 `AI-Video-Analyzer-tools` 文件夹。以下示例为当前 PowerShell 会话选用用户目录下的独立文件夹。若工具已有安装位置，直接设置成对应目录。打开新终端后需再次设置。

```powershell
$env:AI_VIDEO_ANALYZER_TOOLS = Join-Path $HOME 'AI-Video-Analyzer-tools'
$tools = $env:AI_VIDEO_ANALYZER_TOOLS
$env:JAVA_HOME = Join-Path $tools 'jdk-21.0.13.1+2'
$env:Path = "$env:JAVA_HOME\bin;$tools\node-v22.24.0-win-x64;$tools\ffmpeg-9.1-essentials_build\bin;$tools\tesseract;$env:Path"
docker.exe desktop status
docker.exe info --format '{{.ServerVersion}}'
java.exe -version
node.exe --version
ffmpeg.exe -version
ffprobe.exe -version
tesseract.exe --list-langs
```

| 启动器使用的相对目录 | 工具 |
| --- | --- |
| `jdk-21.0.13.1+2\bin` | JDK 21，包含 `java.exe` 与 `javac.exe` |
| `node-v22.24.0-win-x64` | Node.js 与 `npm.cmd` |
| `ffmpeg-9.1-essentials_build\bin` | FFmpeg 与 ffprobe |
| `tesseract` | Tesseract，需有 `eng` 和 `chi_sim` 语言数据 |

若还没有本地配置，复制模板后按[配置说明](local-setup.md#2-准备本地配置)填写。保留原配置的机器跳过复制。

```powershell
if (-not (Test-Path -LiteralPath .env)) {
    Copy-Item -LiteralPath .env.example -Destination .env
}
```

### 准备对象存储与应用

若本机已有兼容的 MinIO 镜像，请在 `.env` 设置 `AI_VIDEO_ANALYZER_MINIO_IMAGE` 并跳过构建。否则在 Docker Desktop 就绪后执行下方命令。脚本核对源码归档的 SHA-256，再在容器内构建本地镜像。首次执行需要联网。

```powershell
powershell.exe -NoProfile -File .\scripts\windows-minio.ps1
```

安装前端依赖并打包后端。每一步成功后再继续。启动器使用 `server\target\AI-Video-Analyzer.jar`，修改后端后需重新打包。

```powershell
Push-Location client
npm.cmd ci
Pop-Location
Push-Location server
.\mvnw.cmd package
Pop-Location
docker.exe compose --env-file .env config --quiet
```

### 启动、检查与停止

在同一终端执行，确保启动器继承工具目录变量。启动器会启动前端、中间件和后端，并访问健康接口。模型密钥留空时，启动器仅开放本地存储和上传等无需模型的功能。

```powershell
.\Start-AI-Video-Analyzer.cmd
powershell.exe -NoProfile -File .\scripts\windows-local.ps1 status
Invoke-RestMethod http://127.0.0.1:9090/health
```

打开[工作台](http://127.0.0.1:5173/)。启动器固定使用 5173 和 9090，请保持默认端口。若从资源管理器双击启动，需让进程也能读取同一个 `AI_VIDEO_ANALYZER_TOOLS`。启动失败时先核对路径和端口，再查看工具目录下的 `web.err.log` 与 `api.err.log`。

等待任务结束后，运行停止脚本并按提示确认。脚本停止其管理的进程和容器，保留数据库、媒体和向量卷。

```powershell
.\Stop-AI-Video-Analyzer.cmd
```
