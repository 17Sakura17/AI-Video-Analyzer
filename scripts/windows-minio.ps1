# Rebuild only if the local image has been removed.
$ErrorActionPreference='Stop'
$tag='RELEASE.2025-09-07T16-13-09Z'
$tools = if ($env:AI_VIDEO_ANALYZER_TOOLS) { $env:AI_VIDEO_ANALYZER_TOOLS } else { [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..\AI-Video-Analyzer-tools')) }
$src = Join-Path $tools 'minio-build'
$image="ai-video-analyzer-local/minio:$tag"
if(docker.exe image ls -q $image){Write-Host "$image already built";return}
New-Item -ItemType Directory -Force "$src\image" | Out-Null
Set-Location $src
if(!(Test-Path minio.tar.gz)){
    curl.exe -fsSL --retry 2 "https://codeload.github.com/minio/minio/tar.gz/refs/tags/$tag" -o minio.tar.gz
}
if((Get-FileHash minio.tar.gz).Hash -ne 'C9598DCCE3440977E79F787F2BA0E7E4D92C8D556BD51E7CEF3785BAFD6635F3'){throw 'Unexpected source archive'}
$cmd=@'
set -eu
cd /go
test -d minio-RELEASE.2025-09-07T16-13-09Z || tar xzf /input/minio.tar.gz
cd minio-RELEASE.2025-09-07T16-13-09Z
pkg=github.com/minio/minio/cmd
go build -mod=readonly -trimpath -p 3 -ldflags "-s -w -X $pkg.Version=2025-09-07T16:13:09Z -X $pkg.CopyrightYear=2025 -X $pkg.ReleaseTag=RELEASE.2025-09-07T16-13-09Z -X $pkg.CommitID=07c3a429bfed433e49018cb0f78a52145d4bedeb -X $pkg.ShortCommitID=07c3a429bfed" -o /out/minio .
cp /etc/ssl/certs/ca-certificates.crt /out/
cp LICENSE /out/
'@
[IO.File]::WriteAllText("$src\link.sh",$cmd.Replace("`r",""))
docker.exe run --rm --memory=2800m --cpus=3 -v ai-video-analyzer-go-cache:/go -v "${src}:/input:ro" -v "${src}\image:/out" -e GOMAXPROCS=3 -e GOMEMLIMIT=1800MiB -e CGO_ENABLED=0 -e GOCACHE=/go/build-cache golang:1.24-alpine@sha256:8bee1901f1e530bfb4a7850aa7a479d17ae3a18beb6e09064ed54cfd245b7191 sh /input/link.sh
if($LASTEXITCODE){throw 'MinIO build failed'}
@'
FROM scratch
COPY --chmod=0755 minio /usr/bin/minio
COPY ca-certificates.crt /etc/ssl/certs/ca-certificates.crt
COPY LICENSE /LICENSE
ENV HOME=/tmp
ENTRYPOINT ["/usr/bin/minio"]
'@ | Set-Content -Encoding ascii image\Dockerfile
docker.exe build -t $image image
if($LASTEXITCODE){throw 'Image build failed'}
docker.exe run --rm $image --version
if($LASTEXITCODE){throw 'MinIO version check failed'}
