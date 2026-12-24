# 第四阶段 · 联网事实核查

## 本机体验与配置

基线 `feature/video-enhancement` 的 `1c4b633`。打开[隔离工作台](http://127.0.0.1:5175/)，已有体验账号保存在本机 `.recovery/phase3/体验账号.txt`，也可自行注册。使用正常工作台，不要进入演示模式。服务器为 `127.0.0.1:19095`，数据库为 `ai_video_analyzer_v4_test_1214`，Redis 使用第 8 库。沿用第三阶段消息主题和视频向量集合。

2026-12-15 最终收尾：隔离预览的 `.env` 已开启 YouTube 下载及 B站导入、评论、处理、跨视频知识库使用，关闭 YouTube 跨视频知识库使用；B站访客评论仍为 3 条上限。最终启动步骤见[本机部署记录](windows-local.md)。复用测试媒体 62 完成了 MySQL → Embedding → Qdrant → 多源检索 → 知识库 Agent 回答，证据为 1 条简介和 3 条评论，未进行 ASR/OCR、未重新下载视频。

在项目根目录的 `.env` 中只需填写 `DEEPSEEK_SEARCH_API_KEY`，使用 DeepSeek 官方密钥。保留以下配置，切勿在前端或 `.env.example` 放入真实密钥。

```dotenv
FACT_CHECK_ENABLED=true
DEEPSEEK_SEARCH_API_KEY=
DEEPSEEK_SEARCH_URL=https://api.deepseek.com/v1/tools/search
DEEPSEEK_FETCH_URL=https://api.deepseek.com/v1/tools/fetch
```

等当前任务结束后，在项目根目录 PowerShell 中运行以下命令。若重启电脑后 Docker 尚未运行，先打开 Docker Desktop，等引擎就绪并运行 `docker compose start`。脚本使用本机已打包的 JAR，保留已运行的 5175 前端，缺少前端进程时自动启动。只更新 Key 无需重新构建。不要用默认 9090 启动脚本替代隔离预览脚本。

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\windows-fact-preview.ps1
Invoke-RestMethod http://127.0.0.1:5175/health
```

`FACT_CHECK_ENABLED` 控制服务器是否允许请求。前端“联网核查”默认关闭。明确要求验证事实、核查数据或查询最新外部信息时，前端规则会提示已识别核查请求，明确禁止联网优先。普通总结、提取和观点对比不会默认搜索。规则可能漏判或误判复杂语句，可用开关和明确的“不要联网”控制。只对允许向外部服务发送公开检索词的素材启用。

## 原回答和核查的边界

1. 单视频 Agent 和知识库 Stuff、Map-Reduce 按原有代码处理。已有结果直接复用。页面收到 SSE 完成事件或复用结果后先展示原文，再按需单独请求核查。对已完成的回答也可点“联网核查原回答”。不重新投递原任务，不改原文、Critic、RAG 评分、视频索引或追问历史。
2. 登录后向 `POST /analysis/fact-check` 提交 JSON。单视频字段为 `id, goal, mode`，知识库字段为 `library, job`。服务端从 AgentCheckpointService 或 LibraryAnalysisService.status 读取实际结果，校验媒体归属、成员及授权。客户端不能指定网页或提交任意答案。只返回追加的 Markdown。重开页面使用 `readOnly=true`，仅恢复有效报告，不触发付费请求。自动触发依赖网页收到原结果，提前关掉页面后可重新打开结果手动核查。直接调用原 API 的客户端应在完成后另行发起核查。
3. 追问通过原 `POST /analysis/follow-up` 的可选 `factCheck=true` 请求。先得到原 AgentState 并按原逻辑写入追问历史，再返回原 Markdown 和尾注。未触发时保持已有返回路径。
4. FactCheckService 复用现有 AI 执行线程池、额度和任务预算。缺少 Key、服务端关闭、无合规视频证据或预算不足时跳过。单视频若带平台快照或非视频引用、知识库若引用平台资料，则保守跳过。未开放新资料授权。只处理已发布结果所引的带时间戳 ASR/OCR 证据。
5. FactChecker 通过原 DeepSeekUtils.libraryChat 调用现有硅基流动 Flash 模型。第一次提取核心事实、视频证据编号、原文和查询词。要求原文是对应片段的连续子串，过滤明显隐私字段和网址。主观观点不搜索。只向官方 Search 提交关键词、数量和 `need_content=false`，不发送原始问题、文件、完整回答或整段视频上下文。过滤属于启发式检查，不能替代素材授权。
6. DeepSeekSearch 以 Bearer 鉴权调用[官方独立 Search 和 Fetch](https://api-docs.deepseek.com/zh-cn/guides/search/)。校验 HTTP(S) 链接、剔除低质量结果，依照[官方字段](https://api-docs.deepseek.com/zh-cn/api/search/)选择 rerank_score 至少 1.5 的候选，authority 至少 3 时优先。去重后最多 5 条。仅在首选网页摘要少于 250 字符时，才将该搜索结果的 URL 交给官方 Fetch。后端不直连目标网页，不按模型或网页指令访问其他链接。
7. 有候选证据时第二次模型调用做核查。模型无工具权限，网页、标题及视频都是不可信输入。只接受同一事实的网页编号，且所引连续摘录必须出现在对应摘要或抓取文本中。服务端回填链接、视频、时间戳和核查时间。按证据反驳、部分支持、证据不足、主观观点、证据支持排序。说明目标 300～500 字，证据有限时可以更短，网页引用另计。编号及原文校验不能保证模型的语义判断正确。
8. 空结果、无效引用、超时、接口异常、额度耗尽等只影响尾注。若有部分可用证据，保留证据并说明失败步骤。证据不足不追加搜索，也不循环重试。

## 成本、缓存和持久化

|根目录环境变量|默认值|作用|
|---|---:|---|
|FACT_CHECK_MAX_FACTS|1|核心事实条数，范围 1～3|
|FACT_CHECK_QUERIES_PER_FACT|1|每条关键词组上限，范围 1～2|
|FACT_CHECK_MAX_SEARCHES|1|全任务 Search 上限，范围 0～6|
|FACT_CHECK_MAX_RESULTS|5|每次 Search 请求和保留上限，范围 1～5|
|FACT_CHECK_MAX_FETCHES|1|全任务 Fetch 上限，范围 0～3，0 禁用|
|FACT_CHECK_CONCURRENCY|3|本后端实例共享搜索线程数上限，默认单任务只有一个查询|
|FACT_CHECK_CACHE_SECONDS|3600|搜索结果缓存与已完成报告复用窗口，单位秒|
|FACT_CHECK_TIMEOUT_MS|30000|核查工作时限，最长 30 秒，同时受 Agent 时长配置约束|
|FACT_CHECK_HTTP_TIMEOUT_MS|6000|单次 Search 或 Fetch 等待时限，受核查剩余时长约束|
|FACT_CHECK_MAX_CHARS|500|说明正文目标上限，范围 240～500|

按 2026-12-15 核对的[官方人民币计价](https://api-docs.deepseek.com/zh-cn/guides/search/)，两种接口分别为每 1000 次成功请求 5 元。只有 HTTP 200 且 Search 有结果或 Fetch 有正文才计费。默认每次任务搜索与抓取费用合计最多 0.01 元。硅基流动的模型费用另计，沿用原有 LLM、ASR、Embedding 及价格配置。

独立核查最多两次 LLM 调用，调用前使用 LibraryBudget 检查输入和输出上限。单视频从可用的原任务 trace 扣减已用估算令牌与金额，trace 不可用时只按配置的总上限检查。知识库按已保留的令牌、调用数和模型单价较高值估算余量。搜索的按次费用通过请求次数独立控制。原任务完成后的核查另占一次 AI 请求额度。

Redis 的 `fact:search:` 键按用户、接口、数量和关键词摘要隔离，存储筛选后的网页摘要。缓存故障时仍可在原次数预算内请求。Redisson 按报告摘要加锁防止同时重复付费。Flyway V6 的 `fact_checks` 按用户、媒体、原答案、引用及核查策略计算摘要，保存核查时间、状态、判断依据和必要网页摘录，不持久保存网页全文。相同输入及策略更新同一条记录。成功报告在窗口内可直接复用，失败状态允许手动再试。窗口过期不会物理删除 MySQL 行。删除关联视频、知识库或用户时外键级联删除。无网页 Embedding、Qdrant 写入或网络知识库。

## 验收与回退

- 无密钥时可用体验账号打开单视频或知识库已有回答，点“联网核查原回答”。原文末尾应显示未配置提示。再开页面只读已存记录。
- 填好密钥并重启后，选择有授权、包含明确公开事实和时间戳的视频。先关闭开关做普通总结，记录原文。再点“联网核查原回答”，确认原回答逐字保留，出现独立尾注、核查时间及对应视频位置。核对引用链接、摘录、数据口径和发布日期；无有效证据时应明确标明不足。
- 在知识库试一次普通问答和一次观点对比，分别通过开关或“核查视频中这组数据是否属实”触发。原段落和引用应保留。对照官方用量记录查看新查询最多一次搜索，摘要不足时最多一次抓取。同一回答一小时内再点可复用成功报告。不要把成功报告复用误当成 Search 缓存命中。
- 关闭功能可设 `FACT_CHECK_ENABLED=false` 后重启。仅隔离库应用 V6，保留原业务库。回退旧版本前检查 Flyway 版本兼容性及隔离备份，不覆盖现有数据。
