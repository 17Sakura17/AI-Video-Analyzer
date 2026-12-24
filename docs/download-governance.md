# 在线视频下载限流与资源治理

[项目首页](../README.md) · [部署步骤](local-setup.md) · [架构说明](architecture.md)

一条链接可能只需查资料，也可能需要复制用户已上传的原片。只有需要从外部获取原片的新任务，才占用下载令牌和积压名额。每次实际传输产生的媒体字节按用户和北京时间计量。用户主动取消后，已传输字节保留，未用的流量预留和排队名额释放。

## 部署与配置

先备份 MySQL，暂停旧版生产者和消费者。启动新版后端时 Flyway 自动运行 [V10 迁移](../server/src/main/resources/db/migration/V10__online_download_governance.sql)。它新增准入锁行、每日账本和任务字段，为仍在进行的旧版 ORIGINAL 任务标记待处理，不追扣历史令牌或流量。旧任务首次恢复时重新核验原片。所有实例应使用相同参数和同步的时钟。旧消费者无法识别新阶段和普通链接回执，升级及回退时避免混跑。

在 [.env.example](../.env.example) 或进程环境中配置正整数，重启后生效。直接启动 JVM 时应加载环境变量，也可覆盖 [Spring 属性](../server/src/main/resources/application.properties)。5 GB 按十进制计算。

| Spring 属性 | 环境变量 | 默认值 | 含义 |
| --- | --- | ---: | --- |
| `downloads.capacity` | `DOWNLOAD_CAPACITY` | 3 | 满桶时允许一次突发 3 个请求 |
| `downloads.refill-per-minute` | `DOWNLOAD_REFILL_PER_MINUTE` | 3 | 连续补充，平均每 20 秒恢复一个 |
| `downloads.user-concurrency` | `DOWNLOAD_USER_CONCURRENCY` | 1 | 同一个用户跨实例可用的下载执行名额 |
| `downloads.user-pending` | `DOWNLOAD_USER_PENDING` | 3 | 单用户排队、执行、等待重试的原片任务合计 |
| `downloads.global-pending` | `DOWNLOAD_GLOBAL_PENDING` | 30 | 全系统未完成原片任务合计 |
| `downloads.daily-bytes` | `DOWNLOAD_DAILY_BYTES` | 5000000000 | 每用户每天计量的媒体字节 |
| `downloads.defer-seconds` | `DOWNLOAD_DEFER_SECONDS` | 5 | 并发名额不足时，最早再次投递的等待秒数 |

等待任务由既有补偿扫描器重新投递。默认扫描间隔 `TASK_RESEND_MS=15000`，5 秒是最早可投递时间，实际启动还受扫描周期、队列和锁竞争影响。调高用户并发不会自动增加消费线程，当前每个导入消费者实例有两个线程。

## 执行流程

```mermaid
flowchart TD
    A["提交链接，校验用户和来源"] --> B{"存在活跃任务或可直接复用的原片？"}
    B -->|是| C["返回已有任务或媒体"]
    B -->|否| D{"需要联网下载原片？"}
    D -->|否| E["仅采集资料或复制已映射原片"]
    D -->|是| F["MySQL 锁定准入行，检查两级积压和日用量"]
    F -->|超限| G["拒绝请求，返回具体原因"]
    F -->|通过| H["插入唯一任务，Lua 一次检查所需令牌"]
    E --> H
    H -->|拒绝或创建失败| I["回滚任务，按回执退还已扣额度"]
    H -->|提交成功| J["发送到导入 Topic"]
    J -->|未确认| K["按原任务 ID 定时补投"]
    K --> J
    J --> L{"视频锁和所需用户名额可用？"}
    L -->|否，任务在等待| M["写入等待时间并确认消息，不增加尝试次数"]
    M --> K
    L -->|是| N["复查状态和原片，开始一次业务尝试"]
    N -->|终态或重复消息| O["返回或复用已有结果"]
    N -->|已有原片或只采集| P["复用或整理资料，未开始过下载则退回预扣下载令牌"]
    N -->|仍需下载| Q["锁定用户当日账本，预留流量"]
    Q -->|无可用流量| X["明确失败原因，停止并结算"]
    Q -->|可下载| R["运行 yt-dlp，按进度和临时文件增量结算"]
    R -->|超额或取消| X
    R -->|可重试错误| S["结算本次字节，释放锁和预留，保留积压名额"]
    S -->|仍有机会| J
    S -->|耗尽| X
    R -->|成功| T["最后核对用量，保存原片和回执"]
    T --> U["完成或部分完成"]
    P --> U
    U --> V["释放积压名额和锁，更新状态并推送 SSE"]
    X --> V
```

图中省略了活跃消息的重复投递。已有消费者持有同一视频锁并在运行时，重复消息直接确认，不把正在下载的任务退回队列。任何可取消的等待阶段也可由任务所有者主动结束。

## 修改前后

| 维度 | 之前 | 本次 |
| --- | --- | --- |
| 入口 | YouTube 异步，其他链接在请求中直接调用下载器 | 所有联网原片进入原导入 Topic，分析 Topic 保持独立 |
| 频率 | 平台采集和分析各有限流 | 新增用户下载令牌桶，需要同时采集时一次检查两桶 |
| 并发 | 视频锁防止同一视频重复执行 | 另加用户级 Redisson 锁，同一用户的不同视频也受限 |
| 积压 | 去重后仍可持续提交不同链接 | 由 MySQL 的持久化状态限制用户和全局积压 |
| 流量 | yt-dlp 单文件大小限制 | 保留单文件限制，新增每日账本、预留、超额中止和尝试级结算 |
| 恢复 | 唯一任务、发送确认、补投与消费重试 | 沿用原任务 ID，增加等待阶段、尝试隔离和保存回执 |

本地分片上传、分析工作流、跨视频检索及模型预算沿用原逻辑。普通链接通过同一用户下去掉片段标识后的规范 URL 去重，仍保留查询参数。不同签名链接可能对应同一文件，提交时无法可靠识别。请求 JSON 可能包含短期签名参数，应限制任务表访问并避免将带密钥的链接作为导入来源。

## 并发、结算与异常处理

**准入**　[VideoImportDispatchService](../server/src/main/java/com/example/server/service/VideoImportDispatchService.java)先匹配任务和媒体，再由 [TaskQueue](../server/src/main/java/com/example/server/task/TaskQueue.java)通过 SETNX 短时占位。数据库的唯一 `live_key` 在缓存丢失时仍然生效。新下载在 [DownloadAdmission](../server/src/main/java/com/example/server/task/DownloadAdmission.java) 的 READ COMMITTED 事务内锁定 `download_admission.id=1`。所有实例串行检查积压、当日已用量并插入任务，锁内不执行下载或 MQ 发送。纯资料和已映射原片跳过积压锁。

- 计数只包含 `download_pending=1` 且状态为 `QUEUED` 或 `PROCESSING` 的任务。等待重试是 `PROCESSING / RETRYING`，等待并发名额是 `QUEUED / WAITING_DOWNLOAD`。任务结束或取消在一次 SQL 更新中清除待处理标志和预留量。创建失败直接回滚，无需手动递减计数器。
- 插入成功后，[Redis Lua](../server/src/main/resources/quota.lua)先检查所有相关桶和同视频刷新间隔，全部通过后才一起扣减。数据库确认回滚时按任务回执[幂等退款](../server/src/main/resources/refund-import.lua)。应用在扣减与 SQL 提交之间被强制终止或退款时 Redis 不可用，短时令牌可能无法退回，将按时间自然恢复。MySQL 和 Redis 没有分布式事务。
- 提交令牌度量一次已受理的请求。消费时发现原片已经可复用且从未开始下载，会退还下载令牌。用户主动取消、已传输后失败或后续耗尽当日流量，不返还已受理的提交次数，避免通过取消反复占用队列。每次重投和消费重试都复用原任务，不重新执行准入。
- [TaskRunner](../server/src/main/java/com/example/server/task/TaskRunner.java)在视频锁内复查终态，再对远程任务非阻塞尝试获取一个用户槽位。未取得时写入最早重投时间并确认消息。成功后才递增业务尝试次数，锁作用域包含该次导入的保存与收尾。导入仍最多执行两次。不同用户可以并行，不保证严格的排队顺序。

**流量**　[DownloadTraffic](../server/src/main/java/com/example/server/task/DownloadTraffic.java) 以 `Asia/Shanghai` 和用户 ID 定位 `download_daily` 行，事务内先锁定当日账本，再锁定本次任务。扣除已用量和其他任务预留，按剩余额度滚动预留，每次最多 4 MiB，且受每日额度与并发数的比值限制。默认单用户并发为 1。调高后，多个任务不会重复预留同一份余额，其他任务的预留可能导致当前下载暂时没有可用额度。

- [YtDlpUtils](../server/src/main/java/com/example/server/utils/YtDlpUtils.java)把原有 2 GiB 单文件限制和启动时的可用流量取较小值传给 `--max-filesize`。未知大小、分离音视频和分段下载还需要运行时检查。文件过大、取消或日流量不足时停止下载，异常路径结束子进程并清理本任务的临时文件。
- [DownloadProgress](../server/src/main/java/com/example/server/utils/DownloadProgress.java)按格式和输出名累计 yt-dlp 的媒体字节进度，重复通知不重复计数。计数回退按重新传输处理。临时文件按轨道记录大小，合并输出不与输入相加。进度缺失时利用文件大小高水位估算。
- 大约每 250 毫秒检查一次，并在成功、退出及失败时结算。增量为本次观察总量减去同一尝试已记总量，计入采样时对应的自然日。跨零点的一次采样可能有少量跨日偏差。超出时先记实测量再终止，未使用的预留释放，重试重新计本次实际传输量。
- **计量边界**　这是一种媒体字节估算。HTTP/TLS 开销、未上报的内部重试或丢弃分片可能漏计。合并、转码和文件切换可能令估计有偏差。高速传输在两次采样之间可能超出上限，数据库延迟会扩大误差。超过限额的文件不能作为成功结果交付。对网络出口有硬性带宽要求时，需要在网络层另行计量。

**中断与恢复**　[TaskStore](../server/src/main/java/com/example/server/task/TaskStore.java) 持久化任务、执行次数、已观察字节、账单日期、预留量和下次补投时间。故障重启后从数据库恢复积压。进程在下载中退出时，最后已提交的用量保留，未上报的尾部可能丢失。下一次执行清理旧预留，以尝试编号拒绝旧执行者回写。普通链接在媒体表复用唯一的 `url-` 加去除连字符的任务 ID 作为保存回执，分片上传继续使用 UUID。若保存已成功而任务尚未完成，下次尝试先找回媒体。

- 发送前认领 30 秒的补投窗口，发送确认后沿用原有 2 小时兜底时间。下载尝试开始和计量心跳把下次补投更新为约 2 分钟后。活跃消费者仍持锁时，重复消息不启动第二次下载。队列调度、扫描周期和锁到期时间都会影响实际恢复用时。
- 进程正常退出或抛错会释放持有的锁。异常宕机依靠 Redisson 看门狗停止续期。Redis 数据丢失会重置短时令牌和锁，网络分区或长时间停顿也可能造成短暂重叠，不能保证外部下载严格只发生一次。
- 恢复以任务为单位。下载器重启可能重传媒体，强制结束 JVM 也可能绕过子进程与临时文件清理。生产环境建议为进程组配置退出清理，为任务临时目录配置磁盘配额和过期清理。

## Redis 键

| 键 | 类型及使用方 | 过期或释放 |
| --- | --- | --- |
| `quota:download:<user>` | Hash，下载桶，字段 `balance`、`time` | 默认 120 秒，低补充速率时自动延长 |
| `quota:collect:<platform>:<user>` | Hash，原平台资料桶，10 次/分钟 | 120 秒 |
| `quota:collect:<platform>:<user>:refresh:<video>` | String，同一视频的刷新保护，导入时写入任务 ID | 30 秒，回滚仅删除本次持有的键 |
| `quota:analysis:<user>`、`quota:analysis:global` | Hash，原分析桶，5 次和 30 次/分钟 | 120 秒 |
| `quota:import:receipt:<taskId>` | String，本次扣减回执，值为任务 ID | 使用所涉桶的最长 TTL，退款时删除 |
| `video:active:<taskKey>` | String，SETNX 提交占位，值为任务 ID | 30 秒，入库与开始执行后续至 6 小时，结束时按值释放 |
| `video:completed:<taskKey>` | String，已完成结果的任务 ID | 7 天，复用前仍需复核原片 |
| `media:ingest:youtube:<user>:<video>`、`media:ingest:url:<taskKey>` | Redisson RLock，视频互斥 | 当前持有者释放，看门狗续期 |
| `lock:download:<user>:<slot>` | Redisson RLock，用户执行名额，从 0 编号 | 当前持有者释放，看门狗续期 |

一个令牌用 60,000 个整数单位表示。时间取 Redis 服务器毫秒值，桶的 TTL 为 120 秒和“空桶补满所需秒数向上取整再加 1 秒”的较大者。多键脚本延续当前单实例 Redis 部署，跨槽 Redis Cluster 需要另行设计。持久化日账本按日期分行，无 Redis TTL，保留周期由运维根据审计要求管理。

## 接口和前端

- `POST /media/upload-url` 在普通链接和 YouTube 链接上统一返回导入回执。旧客户端若直接读取普通链接返回的媒体对象，需要改为读取 `media` 或按 `importTaskId` 跟进。Web 工作台和扩展都能处理该回执。
- `GET /media/imports/{id}/events` 推送 SSE，`GET /media/imports/{id}` 回查状态、可取消标记与媒体。Web 工作台支持 `DELETE /media/imports/{id}`，仅限任务所有者。取消后沿用 `FAILED` 终态和「下载已取消」提示。进入 `DOWNLOAD_SAVING` 后关闭取消入口，迟到的取消请求返回冲突。
- 提交时用户超频、个人积压和当日可用量不足返回 HTTP 429，全局积压返回 503。已受理后发现超限，以任务终态和 SSE 提示「今日下载流量额度不足」。服务端仍会独立检查平台授权，不因打开下载功能而新增来源权限。

## 隔离验证

使用 JDK 21、MySQL 8.0、Redis 7.4、Redisson 3.52、RocketMQ 5.3.4 和 yt-dlp 2026.12.12。中间件运行在本机隔离端口。没有访问真实视频平台或付费模型。结果来自一次隔离环境验证，不代表生产吞吐或网络层限速精度。

| 场景 | 实际观测 | 真实部分与模拟边界 |
| --- | --- | --- |
| 高频提交 | 释放积压后第 4 次仍被限流，补充一个令牌后可再次提交 | 真实 Redis Lua，将桶内时间回拨 20 秒加速测试 |
| 多实例准入 | 单用户 12 次竞争受理 3 次。额外 37 个不同用户受理 27 个，全局为 30。取消 1 个后可再接纳 1 个 | 两个 Redisson 客户端和独立事务，同一个 JVM，最多 12 个提交线程 |
| 同用户并发 | 峰值 1，等待任务尝试次数为 0，另一用户可同时完成 | 真实分布式锁，受控下载替身 |
| 重复链接与复用 | 8 次重复提交生成 1 个任务。消费前原片已可用，退回 1 个下载令牌。映射原片、仅采集资料均不扣下载额度 | 真实 Redis 和 MySQL，模拟平台与原片可用性 |
| 事务失败与确认丢失 | 回滚后下载桶和采集桶分别恢复至 3 和 10。丢失确认后补投相同任务，失败两次共计 34 字节、1 个令牌 | 手动回滚事务、模拟 MQ 回执和两次 17 字节的下载 |
| 真实消息重投 | Broker 的重消费次数依次为 0、1。两次传输合计 7 + 11 = 18 字节，扣 1 个令牌，最终积压和预留均为 0 | 真实 Producer、Broker 和 Consumer，模拟第一次传输中断 |
| 已知大小 | 本机 HTTP 视频 1,496,599 字节，实际下载并结算同值。上限改到 1,024 字节后拒绝 | 真实 yt-dlp 与仓库样片，测试命令采用本地直连格式 |
| 未知大小 | 100 字节额度下，101 字节临时文件触发中止并删除，保留其他任务文件。另一次账本测试在 104 字节处超额，记录 104 字节 | 受控子进程和独立账本测试，展示采样超量 |
| 跨日和双槽 | 午夜前后分别记账 30 和 60 字节。双槽共享 100 字节余额，结束时预留为 0 | 可控时钟和真实 MySQL 事务 |
| 接口与进度 | 排队、取消、复用、429 和跨用户 404 均通过，SSE 收到「下载已取消」 | 启动实际 Spring Boot JAR，真实 HTTP、SSE、MySQL、Redis、RocketMQ，下载器和 S3 对象服务为本地替身 |
| 中断恢复 | 一次强制终止 JVM 后，原 ID 在 120.9 秒后完成。先计 20 字节，恢复后 50 字节，再传 40 字节时触发 100 字节日限额 | 测试脚本使用 500 毫秒补投扫描。模拟下载进程只写临时文件。没有模拟断网分区、Redis 主从切换或存储故障 |

**构建与回归**　Maven clean package 成功，176 项中通过 172 项、失败 0 项、跳过 4 项。新增的下载治理集成测试 12 项、下载进度与子进程测试 4 项全部通过。未运行项目中依赖独立 B 站库、Qdrant、分块样本和阶段评测环境的 4 项条件测试。Web 42 项和扩展 54 项全部通过，前端生产构建成功。此次未执行全套跨视频 AI 端到端评测。

## 如何复现

使用独立的 Linux 测试环境和空的临时数据卷，避免与已有任务共用数据库。以下命令从项目根目录运行，需安装 JDK 21、Node.js 22、Python 3、yt-dlp、FFmpeg 和 Docker Compose。等待服务就绪后执行测试。此处给出仓库中对应的 Compose 启动方式，本次验证使用相同的回环端口直接启动中间件，对象服务使用本地替身。

若使用[本地构建的 MinIO 镜像](local-setup.md#3-准备-minio-镜像)，先在本次测试终端执行 `export IT_MINIO_IMAGE=ai-video-analyzer-local/minio:RELEASE.2025-09-07T16-13-09Z`。隔离 Compose 单独读取 `IT_MINIO_IMAGE`。

```bash
docker compose -p ava-download-it -f scripts/compose.integration.yml up -d mysql redis namesrv broker objects
export IT_ROCKETMQ=true IT_YTDLP="$(command -v yt-dlp)"
export SOURCE_TEST_DB_URL='jdbc:mysql://127.0.0.1:23306/ai_video_analyzer_it?useSSL=false&allowPublicKeyRetrieval=true'
export DB_USERNAME=test DB_PASSWORD=test-only
(cd server && ./mvnw -Dtest=TaskInfrastructureIT test)
(cd server && ./mvnw -Dtest='*Test,*IT' clean package)
(cd client && npm ci && npm test && npm run build)
(cd extension && node --test)
python3 scripts/download-integration.py --restart
docker compose -p ava-download-it -f scripts/compose.integration.yml down
```

[接口测试脚本](../scripts/download-integration.py)启动自己的 JVM 并使用本机下载器替身。加上 `--restart` 才会强制终止该测试 JVM 并等待自动恢复。普通 `./mvnw test` 不含 `*IT` 集成测试。若只需验证下载模块，指定 `-Dtest=DownloadGovernanceIT,DownloadProgressTest`，保留上面的中间件与环境变量。
