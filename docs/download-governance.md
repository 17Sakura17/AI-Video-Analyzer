# 在线视频下载限流与资源治理

[项目首页](../README.md) · [部署步骤](local-setup.md) · [架构说明](architecture.md)

一条链接可能只需查资料，也可能需要复制用户已上传的原片。只有需要从外部获取原片的新任务，才占用下载令牌和积压名额。每次实际传输产生的媒体字节按用户和北京时间计量。用户主动取消后，已传输字节保留，未用的流量预留和排队名额释放。

## 部署与配置

先备份 MySQL，暂停旧版生产者和消费者。启动新版后端时 Flyway 自动运行 [V10 迁移](../server/src/main/resources/db/migration/V10__online_download_governance.sql)。它新增准入锁行、每日账本和任务字段，为仍在进行的旧版 ORIGINAL 任务标记待处理，不追扣历史令牌或流量。旧任务首次恢复时重新核验原片。所有实例应使用相同参数和同步的时钟。旧消费者无法识别新阶段和普通链接回执，升级及回退时避免混跑。

在 [.env.example](../.env.example) 或进程环境中配置目录和正整数参数，重启后生效。直接启动 JVM 时应加载环境变量，也可覆盖 [Spring 属性](../server/src/main/resources/application.properties)。5 GB 按十进制计算。

| Spring 属性 | 环境变量 | 默认值 | 含义 |
| --- | --- | ---: | --- |
| `downloads.directory` | `DOWNLOAD_DIR` | `${user.home}/.ai-video-analyzer/downloads` | 独占的本机持久目录，容器中挂载本地卷 |
| `downloads.retention-hours` | `DOWNLOAD_RETENTION_HOURS` | 24 | 对终态残留及无任务记录的目录做过期回收 |
| `downloads.cleanup-ms` | `DOWNLOAD_CLEANUP_MS` | 3600000 | 扫描间隔，单位毫秒 |
| `downloads.capacity` | `DOWNLOAD_CAPACITY` | 3 | 满桶时允许一次突发 3 个请求 |
| `downloads.refill-per-minute` | `DOWNLOAD_REFILL_PER_MINUTE` | 3 | 连续补充，平均每 20 秒恢复一个 |
| `downloads.user-concurrency` | `DOWNLOAD_USER_CONCURRENCY` | 1 | 同一个用户跨实例可用的下载执行名额 |
| `downloads.user-pending` | `DOWNLOAD_USER_PENDING` | 3 | 单用户排队、执行、等待重试的原片任务合计 |
| `downloads.global-pending` | `DOWNLOAD_GLOBAL_PENDING` | 30 | 全系统未完成原片任务合计 |
| `downloads.daily-bytes` | `DOWNLOAD_DAILY_BYTES` | 5000000000 | 每用户每天计量的媒体字节 |
| `downloads.defer-seconds` | `DOWNLOAD_DEFER_SECONDS` | 5 | 并发名额不足时，最早再次投递的等待秒数 |

等待任务由既有补偿扫描器重新投递。默认扫描间隔 `TASK_RESEND_MS=15000`，5 秒是最早可投递时间，实际启动还受扫描周期、队列和锁竞争影响。调高用户并发不会自动增加消费线程，当前每个导入消费者实例有两个线程。

## 执行流程

### 受理与投递

```mermaid
flowchart TD
    A["提交链接，检查权限"] --> B{"已有可用任务或媒体？"}
    B -->|有| C["返回任务 ID 或媒体"]
    B -->|无| D{"需要联网下载原片？"}
    D -->|需要| E["检查积压和日用量"]
    D -->|无需| F["按需登记资料或复制原片"]
    E -->|超限| G["返回拒绝原因"]
    E -->|通过| H["创建唯一任务，原子检查所需令牌"]
    F --> H
    H -->|失败| I["回滚任务，按回执退还额度"]
    H -->|提交成功| J["投递导入 Topic"]
    J -->|未确认| K["沿用任务 ID 补投"]
    K --> J
```

### 原片获取与恢复

```mermaid
flowchart TD
    A["导入消费者复查任务"] --> B{"原片或保存回执可用？"}
    B -->|是| C["复用已有媒体"]
    B -->|否| D{"本地成品校验通过？"}
    D -->|是| E["重新保存，不再下载"]
    D -->|否| F{"本地断点与本轮源版本一致？"}
    F -->|是| G["请求续传"]
    F -->|否| H["完整下载"]
    G -->|拒绝 Range| H
    G -->|传输| I["按本次新增媒体字节结算"]
    H --> I
    I -->|成功| E
    E -->|保存成功| J["清理任务目录"]
    I -->|取消或最终失败| J
    I -->|可重试| K["保留断点，释放预留和锁"]
    K -->|重投| A
```

视频锁、用户执行名额和本机目录锁共同限制并发。重复投递不启动第二个写入者，等待名额不增加业务尝试次数。重投不再进入提交准入。仅采集资料、复用已有原片时均可跳过外部下载，已开始过下载的任务不退回令牌。任务进入终态后清理残留并通过 SSE 推送状态。

## 下载准入改造回顾

| 维度 | 最初实现 | 引入统一下载准入后 |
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

- [下载器](../server/src/main/java/com/example/server/utils/YtDlpUtils.java)将单文件上限设为 2 GiB 和「本次可用流量加已有媒体字节」的较小值。这样，剩余额度足够传输最后 20% 时，原文件总长不会提前触发拒绝。另有成品大小检查。多轨、未知大小、重试和服务器拒绝 Range 仍依赖执行中的额度检查。
- 默认关闭系统插件目录，只从后端资源加载[随包钩子](../server/src/main/resources/ava_resume.py)。在 yt-dlp 选定格式后，钩子在该 CLI 实例内统计原生 HTTP 下载器分块读取的媒体正文，包括实际重读的字节。每次尝试单独原子更新 `bytes-<attempt>`。计量文件不含 URL、响应头、令牌或 Cookie。不累计旧文件长度、合并写盘和重复进度通知。
- [进度读取](../server/src/main/java/com/example/server/utils/DownloadProgress.java)约每 250 毫秒采样，退出时结算。原生计数不可用时才根据进度和文件增长估算。重启后在重置尝试之前补记「上一尝试已记录的媒体字节减去其已入账字节」的正差，重复对账不增加用量。超额会终止进程，实际消耗仍入账。
- **计量边界**　这是媒体正文用量。HTTP 头、TLS、平台解析、清单和系统缓冲区不计入。外部下载器、断电时尚未写入磁盘的最后一次读取，以及采样跨越午夜时的计费日期都有误差可能。旧尝试未结算的尾差计入恢复当天。高速传输在两次采样之间可能超限。请勿用作网络出口的精确账单。

**中断与恢复**　[TaskStore](../server/src/main/java/com/example/server/task/TaskStore.java) 持久化任务、执行次数、已观察字节、账单日期、预留量和下次补投时间。故障重启后从数据库恢复积压。进程在下载中退出时，最后已提交的用量保留，先从本机计量文件核对未上报的尾部。下一次执行清理旧预留，以尝试编号拒绝旧执行者回写。普通链接在媒体表复用唯一的 `url-` 加去除连字符的任务 ID 作为保存回执，分片上传继续使用 UUID。若保存已成功而任务尚未完成，下次尝试先找回媒体。

- 发送前认领 30 秒的补投窗口，发送确认后沿用原有 2 小时兜底时间。下载尝试开始和计量心跳把下次补投更新为约 2 分钟后。活跃消费者仍持锁时，重复消息不启动第二次下载。队列调度、扫描周期和锁到期时间都会影响实际恢复用时。
- 进程正常退出或抛错会释放持有的锁。异常宕机依靠 Redisson 看门狗停止续期。Redis 数据丢失会重置短时令牌和锁，网络分区或长时间停顿也可能造成短暂重叠，不能保证外部下载严格只发生一次。

## 同机断点续传

**以前**　每次执行使用随机文件名，下载失败会删除同前缀文件。重新投递可以找回任务和已经保存的媒体，通常找不到未完成的下载。

**现在**　普通链接、B 站与获准下载的 YouTube 原片使用相同续传规则。普通 MP4 和 HLS 直链缺少编码信息时，允许选择编码未知的 MP4 作为最后候选。YouTube 和 B 站沿用原来的格式优先级。重投先复查已入库原片（普通链接按用户和导入回执查找，YouTube 按媒体关联查找）。如果仅 MinIO 上传或媒体记录保存失败，且本机成品与完成标记的 SHA-256 一致，则直接重试保存。没有完整成品时，每次使用原始页面链接重新提取下载地址并重新选取格式。签名直链本身过期且无法重新解析时仍会失败。

| 上次留下的状态 | 本次如何处理 |
| --- | --- |
| HTTP(S) 有可校验的 `.part` | 用 yt-dlp 的网络配置请求 HEAD。格式、长度、强 ETag 或 Last-Modified 及本地摘要一致时，设置 If-Range，由 yt-dlp 按字节续传。源站忽略 Range 就从头读取。 |
| 原生 HLS 点播 | 相同静态播放列表、有效 `.part` 与 `.ytdl` 配对时跳过已提交分片。直播、加密、字节区间和含初始化映射的 HLS 不跨次拼接。 |
| 原生 DASH 点播 | 所选格式、分片列表、基础地址和本地摘要一致时使用原生分片进度。对动态生成且无法核对的分片列表执行新下载。 |
| 损坏、未确认或版本不匹配 | 清除不可信的轨道和游标，重新下载。中断时尚未提交的 `.part-Frag*` 由 yt-dlp 重新请求。完整轨道单独校验。 |
| 另一台机器、临时卷丢失、换了任务 ID | 仍可复查持久化媒体，无本机断点可用时重新下载。 |

[下载参数](../server/src/main/java/com/example/server/utils/YtDlpUtils.java)显式设置 `--continue --part`，保留原有 30 秒网络超时、30 分钟执行时限、普通与分片重试，并在分片不可用时停止，避免跳过缺片后交付。HTTP Range、容器合并、分片索引的读写都由 yt-dlp 执行。应用没有自行维护分片序号。对版本标识失实、保持地址和清单不变却替换分片内容的上游，无法保证检测所有变化。对没有可靠校验信息的资源优先重新下载。

[任务目录](../server/src/main/java/com/example/server/task/DownloadWorkspace.java)按 `DOWNLOAD_DIR/<taskId>/` 隔离。`resume.json` 只保存来源及本地文件的校验信息，`.ready` 保存已下载成品的校验值，`bytes-N` 记录第 N 次执行的已读媒体字节。只有 B 站任务还会暂存平台元数据。请使用服务专属本地持久目录，限制访问并配置磁盘告警。

- **并发与恢复**　Redisson 导入锁与用户槽位之外，本机文件锁覆盖新尝试、下载和保存。若旧 JVM 退出后下载器尚在写入，依据 PID 与启动时间推迟接管。锁或名额暂不可用不会消耗新尝试。与其他导入相同，默认最多两次业务尝试。
- **清理**　消费中可恢复错误保留进度。成功、取消和最终失败触发清理，正在执行时等持锁者退出再清理。扫描器仅处理本服务标记、超过保留时间的 UUID 目录，持锁后复查数据库。排队、执行、等待重试、旧进程仍在写入或数据库异常都保留。任务记录已删除的过期孤儿目录可以回收。保留时间不替代任务超时。
- **运行条件**　验证版本为 [yt-dlp 2026.12.12](https://github.com/yt-dlp/yt-dlp/tree/2026.12.12)。[随包插件](../server/src/main/java/com/example/server/utils/DownloadHook.java)通过 `before_dl` 生效，使用 yt-dlp 自带的 Python 环境。升级下载器时应复跑下方测试，特别检查原生网络接口、进度事件和分片行为。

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

### 跨进程续传

[重启探针](../scripts/resume-integration.py)使用回环 HTTP 服务和仓库自带的样片。直链样片补齐至 1,638,400 字节，在第 5 个 256 KiB 块写入后强制结束进程。测试按实际请求断言 Range 和分片文件名，对照完整下载的每个字节。分片由 FFmpeg 生成，分片大小会随版本变化。此处为 Linux、JDK 21、yt-dlp 2026.12.12 的一轮结果。

| 场景 | 观测 | 验证边界 |
| --- | --- | --- |
| 终止下载进程 | 首次 1,310,720 字节，重试 327,680 字节，Range 起点正确 | 真实 Java 调用和 yt-dlp，额度接口用替身。另一次在成品未入库时重试，未发起网络请求。 |
| 终止探针 JVM | 旧子进程存活时第二个 JVM 未获目录锁。旧子进程退出后，原任务只传剩余 20% | 两个真实 JVM，任务存储与额度接口使用替身。 |
| 拒绝 Range、同长文件替换、破坏本地前缀 | 三项分别完整重传 1,638,400 字节，每次结果与当时的源一致 | 资源替换时 ETag 同时变化。 |
| HLS、DASH 点播 | 两项恢复后各只请求末两个媒体分片。已传与补传合计等于完整下载量 | 使用正常格式筛选，分别与同源完整下载的文件逐字节比较。 |
| 重启打包后的 Spring Boot | 80% 时强制结束后端和下载器。重启后重复提交返回相同任务 ID，本轮用时 121.3 秒，第二次只传 327,680 字节。MySQL 累计 1,638,400 字节，MinIO 成品逐字节相同，目录已清理。 | 真实 Broker、Redis、MySQL、MinIO 和 yt-dlp。测试程序将专用测试链接映射到回环服务，日额度恰好等于文件大小。未模拟主机掉电。 |
| 消息、额度和竞争 | 13 项集成测试通过。模拟旧尝试只入账 70 字节，持久计数为 80，第二次传输 20，合计入账 100。重复投递不产生并行写入。 | MySQL、Redis、Redisson 与 Broker 真实运行，业务下载用替身，分别覆盖断点补账、重投和并发。 |

本轮结果见 [GitHub Actions 运行记录](https://github.com/17Sakura17/AI-Video-Analyzer/actions/runs/51899367511)，测试流程见[独立下载检查](../.github/workflows/download-resume.yml)。在 POSIX 环境下安装 yt-dlp、FFmpeg、JDK 21 和 Python 3，从仓库根目录执行。仅运行下面的探针无需启动中间件。

```bash
export IT_YTDLP="$(command -v yt-dlp)"
(cd server && ./mvnw -B -ntp -Dtest=DownloadProgressTest,DownloadWorkspaceTest test dependency:build-classpath -Dmdep.outputFile=target/test-classpath.txt)
python3 scripts/resume-integration.py
```

完整后端重启测试会创建用户、强制结束测试进程并读取账本。仅在独立的临时测试环境中运行。先[构建固定版本的 MinIO 镜像](local-setup.md#3-准备-minio-镜像)，将 `IT_YTDLP` 设为真实下载器的绝对路径。使用空的测试数据库，等容器就绪后再启动脚本。

```bash
export COMPOSE_PROJECT_NAME=ava-resume-it
export IT_MINIO_IMAGE=ai-video-analyzer-local/minio:RELEASE.2025-09-07T16-13-09Z
docker compose -f scripts/compose.integration.yml up -d mysql redis namesrv broker objects
(cd server && ./mvnw -B -ntp -DskipTests package dependency:build-classpath -Dmdep.outputFile=target/test-classpath.txt)
python3 scripts/resume-integration.py --backend
docker compose -f scripts/compose.integration.yml down
```

### 既有下载治理实验

以下为引入同机断点前的测试记录，用于说明准入和账本的原始验证范围。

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
