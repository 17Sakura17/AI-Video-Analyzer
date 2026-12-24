param([ValidateSet('start','infra','web','api','restart-api','status','stop')][string]$Action='status')
$ErrorActionPreference='Stop'
$root=Split-Path $PSScriptRoot
Set-Location $root
$tools = if ($env:AI_VIDEO_ANALYZER_TOOLS) { $env:AI_VIDEO_ANALYZER_TOOLS } else { [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..\AI-Video-Analyzer-tools')) }
$env:JAVA_HOME="$tools\jdk-21.0.13.1+2"
$node="$tools\node-v22.24.0-win-x64"
$env:Path="$env:JAVA_HOME\bin;$node;$tools\ffmpeg-9.1-essentials_build\bin;$tools\tesseract;$env:ProgramFiles\Docker\Docker\resources\bin;$env:Path"
function Invoke-LocalCompose {
    & docker.exe compose --env-file .env @args
    if($LASTEXITCODE){throw "Compose failed ($LASTEXITCODE)"}
}
function Test-LocalEngine {
    $state=docker.exe desktop status --format json
    if($LASTEXITCODE){return $false}
    return (($state | ConvertFrom-Json).Status -eq 'running')
}
function Get-LocalProcess($name) {
    if(!(Test-Path "$tools\$name.pid")){return}
    $idText=(Get-Content "$tools\$name.pid" -First 1)
    if($idText -notmatch '^\d+$'){return}
    $proc=Get-CimInstance Win32_Process -Filter "ProcessId=$idText"
    if(($name -eq 'web' -and $proc.ExecutablePath -eq "$node\node.exe" -and $proc.CommandLine -like '*node_modules/vite/bin/vite.js*') -or
       ($name -eq 'api' -and $proc.ExecutablePath -eq "$env:JAVA_HOME\bin\java.exe" -and $proc.CommandLine -like '*AI-Video-Analyzer.jar*')){return $proc}
}
function Start-LocalService($name,$exe,$params,$dir,$port) {
    if(Get-LocalProcess $name){Write-Host "$name already running";return}
    if(Get-NetTCPConnection -State Listen -LocalPort $port -ErrorAction SilentlyContinue){throw "Port $port busy"}
    $proc=Start-Process -FilePath $exe -WorkingDirectory "$root\$dir" -ArgumentList $params -WindowStyle Hidden -PassThru -RedirectStandardOutput "$tools\$name.log" -RedirectStandardError "$tools\$name.err.log"
    $proc.Id | Set-Content "$tools\$name.pid"
}
function Wait-LocalHttp($url,$headers=@{}) {
    for($i=0;$i -lt 60;$i++){
        try { $result=Invoke-WebRequest -Uri $url -UseBasicParsing -Headers $headers -TimeoutSec 3
              if($result.StatusCode -eq 200){Write-Host "OK $url";return} } catch {}
        Start-Sleep -Seconds 2
    }
    throw "Timeout $url. Check logs in $tools"
}
if($Action -eq 'stop'){
    foreach($name in 'web','api'){
        $p=Get-LocalProcess $name
        if($p){Stop-Process -Id $p.ProcessId}
    }
    if(Test-LocalEngine){Invoke-LocalCompose stop}
    else{ Write-Warning 'Docker Desktop is offline. Container state unchanged.' }
    return
}
if($Action -eq 'status'){
    foreach($name in 'web','api'){Get-LocalProcess $name | Select-Object Name,ProcessId}
    if(Test-LocalEngine){Invoke-LocalCompose ps -a}
    else{ Write-Warning 'Docker Desktop is offline.' }
    return
}
if($Action -in 'start','web'){
    Start-LocalService web "$node\node.exe" 'node_modules/vite/bin/vite.js --host 127.0.0.1 --port 5173 --strictPort' client 5173
    Wait-LocalHttp 'http://127.0.0.1:5173/'
    if($Action -eq 'web'){return}
}
$config=@{}
foreach($line in [IO.File]::ReadAllLines("$root\.env")){
    if($line -match '^([A-Z_0-9]+)=(.*)$'){$config[$Matches[1]]=$Matches[2].Trim().Trim([char]39,[char]34)}
}
if($Action -in 'start','infra'){
    if(!(Test-LocalEngine)){throw 'Start Docker Desktop and wait for the Linux engine.'}
    docker.exe info --format '{{.ServerVersion}}'
    if($LASTEXITCODE){throw 'Start Docker Desktop and wait for the Linux engine.'}
    Invoke-LocalCompose config --quiet
    Invoke-LocalCompose run --rm --no-deps --user root --entrypoint sh rmqbroker -c 'mkdir -p /home/rocketmq/store /home/rocketmq/logs && chown -R 3000:3000 /home/rocketmq/store /home/rocketmq/logs'
    Invoke-LocalCompose up -d --wait --wait-timeout 180
    Wait-LocalHttp 'http://127.0.0.1:6333/healthz' @{'api-key'=$config.QDRANT_API_KEY}
    Wait-LocalHttp 'http://127.0.0.1:9000/minio/health/live'
    for($i=0;$i -lt 30;$i++){
        $brokers=Invoke-LocalCompose exec -T rmqbroker sh -c '$ROCKETMQ_HOME/bin/mqadmin clusterList -n rmqnamesrv:9876'
        if($brokers -match 'broker-a'){break}
        Start-Sleep -Seconds 2
    }
    if($i -eq 30){throw 'RocketMQ broker registration timeout'}
    $topics = @{ROCKETMQ_IMPORT_TOPIC='video-import-topic'; ROCKETMQ_ANALYSIS_TOPIC='video-analysis-topic'; ROCKETMQ_ANALYSIS_DEAD_TOPIC='video-analysis-dead-topic'}
    foreach($name in $topics.Keys){
        $topic = $config[$name]
        if(!$topic){$topic=[Environment]::GetEnvironmentVariable($name)}
        if(!$topic){$topic=$topics[$name]}
        if($topic -notmatch '^[A-Za-z0-9_%-]{1,127}$'){throw "Invalid topic name in $name"}
        Invoke-LocalCompose exec -T rmqbroker sh -c ('$ROCKETMQ_HOME/bin/mqadmin updateTopic -n rmqnamesrv:9876 -c DefaultCluster -t '+$topic)
    }
    Invoke-LocalCompose ps
}
if($Action -in 'start','api','restart-api'){
    # Follow an existing Windows loopback HTTP proxy only for YouTube, without changing other clients.
    if($config.YOUTUBE_API_KEY -and !$config.YOUTUBE_HTTP_PROXY -and !$env:YOUTUBE_HTTP_PROXY){
        $proxy=[System.Net.WebRequest]::GetSystemWebProxy().GetProxy([uri]'https://youtube.googleapis.com')
        if($proxy -and $proxy.IsLoopback -and $proxy.Scheme -eq 'http' -and !$proxy.UserInfo){
            $config.YOUTUBE_HTTP_PROXY=$proxy.GetLeftPart([System.UriPartial]::Authority)
        }
    }
    if(!$config.SILICONFLOW_API_KEY){
        Write-Warning 'No SILICONFLOW_API_KEY. Starting local storage and upload features only. Restart after setting .env.'
        # The model client requires a nonempty value. Keep both model endpoints
        # on an unused loopback port. Never persist this process-only setting.
        $config.SILICONFLOW_API_KEY='models-disabled'
        $config.SILICONFLOW_BASE_URL='http://127.0.0.1:1/v1'
        $config.ASR_URL='http://127.0.0.1:1/v1/audio/transcriptions'
    }
    foreach($key in $config.Keys){
        if($key -notin 'MYSQL_ROOT_PASSWORD','MYSQL_APP_USER' -and $config[$key]){[Environment]::SetEnvironmentVariable($key,$config[$key],'Process')}
    }
    if(!(Test-Path server\target\AI-Video-Analyzer.jar)){throw 'Build the server with mvnw.cmd package first.'}
    if($Action -eq 'restart-api'){
        $p=Get-LocalProcess api
        if($p){
            Stop-Process -Id $p.ProcessId
            Wait-Process -Id $p.ProcessId -Timeout 15 -ErrorAction SilentlyContinue
        }
    }
    Start-LocalService api "$env:JAVA_HOME\bin\java.exe" '-Xms128m -Xmx1024m -Dfile.encoding=UTF-8 -jar target/AI-Video-Analyzer.jar' server 9090
    Wait-LocalHttp 'http://127.0.0.1:9090/health'
    if($Action -eq 'start'){Wait-LocalHttp 'http://127.0.0.1:5173/health'}
}
