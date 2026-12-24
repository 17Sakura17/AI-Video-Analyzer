# Restart the existing phase 3-6 isolated preview only. Run after current jobs finish.
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot
Set-Location -LiteralPath $root
$tools = if ($env:AI_VIDEO_ANALYZER_TOOLS) { $env:AI_VIDEO_ANALYZER_TOOLS } else { [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..\AI-Video-Analyzer-tools')) }
$java = "$tools\jdk-21.0.13.1+2\bin\java.exe"
$node = "$tools\node-v22.24.0-win-x64\node.exe"
$env:Path = "$tools\ffmpeg-9.1-essentials_build\bin;$tools\tesseract;$env:Path"
$jar = 'server\target\AI-Video-Analyzer.jar'
$dir = Join-Path $root '.recovery\phase4'
if (!(Test-Path -LiteralPath $jar) -or !(Test-Path -LiteralPath $java)) { throw 'Build the backend JAR first.' }
New-Item -ItemType Directory -Path $dir -Force | Out-Null
$config = @{}
foreach ($line in [IO.File]::ReadAllLines("$root\.env")) {
    if ($line -match '^([A-Z_0-9]+)=(.*)$') { $config[$Matches[1]] = $Matches[2].Trim().Trim([char]39,[char]34) }
}
if (!$config.DB_URL.Contains('/media_db?')) { throw 'Expected local media_db as base configuration' }
$config.DB_URL = $config.DB_URL.Replace('/media_db?', '/ai_video_analyzer_v4_test_1214?')
$config.SERVER_PORT = '19095'
$config.SERVER_ADDRESS = '127.0.0.1'
$config.REDIS_DATABASE = '8'
$config.QDRANT_COLLECTION = 'ai_video_analyzer_nasa_11937'
$config.ROCKETMQ_IMPORT_TOPIC = 'ai-video-analyzer-nasa-import'
$config.ROCKETMQ_IMPORT_GROUP = 'ai-video-analyzer-nasa-import-consumer'
$config.ROCKETMQ_ANALYSIS_TOPIC = 'ai-video-analyzer-nasa-final'
$config.ROCKETMQ_ANALYSIS_DEAD_TOPIC = 'ai-video-analyzer-nasa-final-dead'
$config.ROCKETMQ_ANALYSIS_GROUP = 'ai-video-analyzer-nasa-final-consumer'
$config.ROCKETMQ_PRODUCER_GROUP = 'ai-video-analyzer-nasa-final-producer'
$config.CORS_ALLOWED_ORIGINS = 'http://127.0.0.1:5175,http://localhost:5175'
# 授权与功能开关统一从 .env 读取，预览脚本不覆盖。
if (!$config.YOUTUBE_HTTP_PROXY) { $config.YOUTUBE_HTTP_PROXY = 'http://127.0.0.1:7890' }

$old = Get-NetTCPConnection -State Listen -LocalPort 19095 -ErrorAction SilentlyContinue
if ($old) {
    $proc = Get-CimInstance Win32_Process -Filter "ProcessId=$($old.OwningProcess)"
    if ($proc.ExecutablePath -ne $java -or $proc.CommandLine -notmatch '-jar \.recovery[\\/](phase3[\\/]final|phase4[\\/]preview)\.jar\s*$') {
        throw 'Port 19095 belongs to another service'
    }
    Stop-Process -Id $proc.ProcessId
    Wait-Process -Id $proc.ProcessId -Timeout 15 -ErrorAction SilentlyContinue
}
Copy-Item -LiteralPath $jar -Destination "$dir\preview.jar" -Force
if (!(Get-NetTCPConnection -State Listen -LocalPort 5175 -ErrorAction SilentlyContinue)) {
    $env:VITE_DEV_PROXY_TARGET = 'http://127.0.0.1:19095'
    Start-Process -WindowStyle Hidden -FilePath $node -WorkingDirectory "$root\client" -ArgumentList 'node_modules/vite/bin/vite.js --host 127.0.0.1 --port 5175 --strictPort' -RedirectStandardOutput "$dir\web.log" -RedirectStandardError "$dir\web.err.log"
}
foreach ($key in $config.Keys) {
    if ($key -notin 'MYSQL_ROOT_PASSWORD','MYSQL_APP_USER') {
        [Environment]::SetEnvironmentVariable($key,$config[$key],'Process')
    }
}
$api = Start-Process -WindowStyle Hidden -PassThru -FilePath $java -WorkingDirectory $root -ArgumentList '-Xms128m -Xmx1024m -Dfile.encoding=UTF-8 -jar .recovery/phase4/preview.jar' -RedirectStandardOutput "$dir\api.log" -RedirectStandardError "$dir\api.err.log"
for ($n=0; $n -lt 45; $n++) {
    Start-Sleep -Seconds 2
    if ($api.HasExited) { break }
    try {
        if ((Invoke-RestMethod 'http://127.0.0.1:19095/health' -TimeoutSec 3).data -eq 'UP' -and
            (Invoke-RestMethod 'http://127.0.0.1:5175/health' -TimeoutSec 3).data -eq 'UP') {
            Write-Host 'Preview ready at http://127.0.0.1:5175/'
            return
        }
    } catch {}
}
throw 'Check .recovery/phase4/api.log and api.err.log'
