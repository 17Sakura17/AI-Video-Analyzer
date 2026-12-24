# 视频知识库与多视频分析

> 历史记录。文中的接口、配置、提交号和测试环境对应当时版本。现行说明见[系统架构](../architecture.md)和[本地部署](../local-setup.md)。

选择同一知识库的 1～3 个视频提问。默认按无序集处理，按媒体 ID 确定引用序号。勾选「按勾选顺序分析」或问题指定主视频、顺序或角色时，保留勾选顺序。选择会影响任务复用。点击段落后的引用查看原始证据，ASR 和 OCR 可按时间回看。结果链接只对仍有权限的所有者有效。

默认使用[语义切分](video-semantic-chunks.md)，保留语义规划窗口和两级检索。历史检索实验见[封存报告](../../evaluation/report.md)。可单独执行[事实核查](video-fact-check.md)。

## 数据与权限

- Flyway V5 新建 `video_libraries` 和 `video_library_members`。用户可以有多个库，同一视频可以属于多个库。库内数量不受三条分析上限限制。唯一键防止重复加入。删除库或移除成员不会删除媒体、视频的原有检查点或向量。删除媒体由外键清理成员关系。
- 接口均在原鉴权拦截器的 `/media/**` 范围内。用户 ID 来自会话。服务端核对库所有者、每条视频的所有者和库成员关系。越权或选择库外媒体时拒绝整个请求。仅对当前用户有权操作的成员实施内容降级。
- 逐视频搜索使用原集合中的 mediaId 过滤，在线向量另按授权快照过滤。模型只收到证据编号、视频序号、来源类型和有限正文。最终结果中的文件名、原文、ID、平台信息和时间由服务端回填。发布时间与视频内时间分离。
- 继承 ApprovedSources 和快照有效期。默认 `LIBRARY_YOUTUBE_CROSS_SOURCES=false`，跨视频任务排除 YouTube API 标题、简介和评论。若未来具有单独核实的跨视频处理许可，该开关只解除额外限制，仍须通过原授权。此轮未启用，也未调整下载权限。REFERENCE 不可作为可播放视频参与分析。

## 业务接口

|方法与路径|输入及结果|
|---|---|
|GET /media/libraries|当前用户的库及 mediaIds|
|POST /media/libraries?name=…|名称去除首尾空白后为 1～80 字符，返回新库|
|DELETE /media/libraries/{library}|删除本人知识库|
|POST 或 DELETE /media/libraries/{library}/members/{media}|添加或移除本人视频|
|POST /media/libraries/{library}/jobs|JSON 字段 mediaIds、question 和可选布尔值 ordered。视频 ID 不得重复，问题为 1～1000 字符。返回排队中或已复用的任务|
|GET /media/libraries/{library}/jobs/{id}|查询任务、问题、状态和结果|
|GET /media/libraries/{library}/jobs/{id}/events|带登录令牌订阅 SSE 的 task-status 事件。终态后重新读取结果|

## 执行与恢复

1. 服务端逐视频检查归属、库成员关系、平台身份和授权版本。任务键包含目标、归一化输入、权限、模型及索引配置。移除后重新加入会改变成员关系 ID。
2. 提交时查重，以 Redis 预留新任务，检查分析配额后保存到 MySQL，投递至 video-analysis-topic。状态、进度和结果由同一任务 ID 定位。SSE 消息用于提示，结果由状态接口核权后返回。
3. 需要原片时，在内容锁内检查语音、画面和索引。只补缺失部分。锁释放后各任务按自己的目标检索、推理。
4. 同一问题共享一次查询 Embedding。检索意图由问题中的词项和对比维度构造，省去逐视频调用检索规划模型。每个视频独立使用 SourceResolution、[原混合评分和来源配额](video-enhancement-rag.md#检索评分与配额)，保留每条得分和证据 ID。模型无法通过检索回答查询范围之外的其他媒体。
5. 来源不可用时逐视频记录缺口。可重试的 Map 错误触发重投，已验证的 Map 由 MySQL 恢复，Redis 在事务提交后缓存。计划、索引、可用来源或授权版本变化会阻止误用。无有效证据时失败。成员或授权发生变化时旧答案不可再读。
6. 结果按段落返回 sections 和 refs，evidence 保留实际引用的 SourceEvidence，notes 列出缺失或降级原因。按时间回看使用原有受保护的 playback 接口。引用可定位到转写或识别窗口，不能精确到单词。

## 三种策略

**复杂单视频（PEC）** 先检索，再拆解目标、生成草稿和评审。按反馈补证或调整计划。与知识库其他策略共用任务状态和访问控制。

**普通问答（Stuff）**　默认策略。合并各视频命中，按原混合分降序排列。来源类型及归一化正文相同的候选保留最高分一条。将证据直接交给原模型生成一次结构化回答，程序校验编号与显式视频标签。无全局 Planner、逐视频 Map 或独立模型 Critic。

**观点对比（Map-Reduce）**　问题出现对比、异同、共同点、冲突、分歧等意图时启用。Planner 根据问题给出至多 5 个共享维度。各 Map 并行检索，单次结构化提取至多 5 条观点。只接受属于本视频且维度有效的引用。相同文本在不同视频出现时保留各方归属。Executor 读取观点及所引原文，按维度横向融合。程序核对引用集合，Critic 复核语义、数字、条件和归属，尤其检查全称判断。失败可仅重做融合与校验，不重跑 Map。无法通过时不发布未经核验的对比。

完整发布要求 Critic 明确通过且异议列表为空。中间轮若有明确通过的独立段落，服务端保留原文和引用，只请求修订剩余段号。合并后重新验证整篇的引用、归属和一致性。最后一轮若仍有异议，只展示最新一次完整复核明确认可的独立段落及其引用，并标记部分通过。未给出确认段落、编号非法或整体拒绝却同时认可全部段落时，不发布未通过的结果。局部修复只做了离线测试。

模型路由和降级规则都可能误判复杂否定和隐含比较。普通问答的程序校验不能证明自然语言推断正确。Critic 同样存在漏判，见[验收原文及核对说明](video-library-results.md)。

## 成本与参数

|配置|默认值|用途|
|---|---|---|
|LIBRARY_QUERY_BIGRAMS|true|普通中文问答使用最多 16 个不同的连续双字词项，关闭后沿用原分词|
|LIBRARY_DIMENSIONS / LIBRARY_POINTS|5 / 5|统一维度和单视频观点数量，范围限制为 1～5|
|LIBRARY_STUFF_LENGTH / LIBRARY_COMPARE_LENGTH|300～800 / 800～1500|中文正文软目标，引用另计。对比按维度分配目标字数，不截断返回的 JSON|
|LIBRARY_STUFF_TOKENS / LIBRARY_REDUCE_TOKENS|1800 / 3200|普通问答和融合的每次最大输出 token|
|LIBRARY_PLAN_TOKENS / LIBRARY_MAP_TOKENS / LIBRARY_CRITIC_TOKENS|320 / 950 / 480|各阶段请求的最大输出 token|
|LIBRARY_EVIDENCE_CHARS / LIBRARY_CONTEXT_CHARS|4000 / 24000|单视频送入模型的证据正文字符预算，以及每次请求包含系统提示的字符上限|
|LIBRARY_MAX_CALLS|12|每次执行共享的 LLM 调用上限，含分块摘要、失败请求及重试|
|AGENT_MAX_ROUNDS / AGENT_MAX_DURATION_MS|2 / 120000|融合与 Critic 总轮数及上下文准备后的分析时长预算，模型等待继承剩余时长|
|AGENT_MAX_ESTIMATED_TOKENS / AGENT_MAX_ESTIMATED_COST|50000 / 0|复用令牌估算和可选单价预算。费用上限为 0 时不启用金额拦截|

LibraryBudget 同步预留请求估算输入和最坏情况下的输出额度，超出调用数、上下文、估算 token 或已启用的费用上限时拒绝发起调用。调用次数为硬限制，估算量不等同于厂商账单。ASR 和 Embedding 沿用原处理链和缓存，单独于 LLM 调用数。各阶段 LLM 调用不自动重试不完整 JSON。单视频 Agent、模型、OCR 与混合评分保持原有实现。

## 部署与维护

迁移、回退、可复现的隔离测试以及外部服务限制见[重构报告](../refactor-report-2026-12-19.md)。
