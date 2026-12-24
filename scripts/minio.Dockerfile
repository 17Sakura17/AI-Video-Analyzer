# syntax=docker/dockerfile:1
# Build with an empty context. Keep these inputs in sync with windows-minio.ps1.
FROM golang:1.24-alpine@sha256:8bee1901f1e530bfb4a7850aa7a479d17ae3a18beb6e09064ed54cfd245b7191 AS builder
WORKDIR /src
ADD --checksum=sha256:c9598dcce3440977e79f787f2ba0e7e4d92c8d556bd51e7cef3785bafd6635f3 https://codeload.github.com/minio/minio/tar.gz/refs/tags/RELEASE.2025-09-07T16-13-09Z /tmp/minio.tar.gz
ENV CGO_ENABLED=0 GOMAXPROCS=3 GOMEMLIMIT=1800MiB
RUN tar -xzf /tmp/minio.tar.gz --strip-components=1 \
    && mkdir -p /out \
    && pkg=github.com/minio/minio/cmd \
    && go build -mod=readonly -trimpath -p 3 \
       -ldflags "-s -w -X $pkg.Version=2025-09-07T16:13:09Z -X $pkg.CopyrightYear=2025 -X $pkg.ReleaseTag=RELEASE.2025-09-07T16-13-09Z -X $pkg.CommitID=07c3a429bfed433e49018cb0f78a52145d4bedeb -X $pkg.ShortCommitID=07c3a429bfed" \
       -o /out/minio .

FROM scratch
COPY --from=builder /out/minio /usr/bin/minio
COPY --from=builder /etc/ssl/certs/ca-certificates.crt /etc/ssl/certs/ca-certificates.crt
COPY --from=builder /src/LICENSE /LICENSE
ENV HOME=/tmp
ENTRYPOINT ["/usr/bin/minio"]
