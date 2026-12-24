# 历史实验与设计记录

[项目首页](../../README.md) · [当前架构](../architecture.md) · [当前部署](../local-setup.md) · [100 题检索评测](../../evaluation/rag100/README.md)

按问题查找实验依据。历史材料保留原测试条件、反例和失败记录，其中端口、开关和 Git 标识只对应当时环境。首次部署请使用上方的当前指南。

| 主题 | 记录 |
| --- | --- |
| 上传回执和下载配额 | [V9 回执恢复](upload-receipts-v9.md) · [V10 下载治理与联调](../download-governance.md) |
| 消息重投与子任务复用 | [统一分析流程、故障注入和回退](../refactor-report-2026-12-19.md) |
| 单视频与跨视频取证 | [多源 RAG](video-enhancement-rag.md) · [知识库设计](video-library.md) · [多视频结果与漏判示例](video-library-results.md) |
| 检索评测 | [语义分块实验](video-semantic-chunks.md) · [40 题报告](../../evaluation/report.md) · [历史重排对照](video-phase6-final.md) |
| 平台与外部资料 | [YouTube 早期设计](video-enhancement-architecture.md) · [B 站导入](bilibili-ingestion.md) · [联网核查](video-fact-check.md) |
| 开发记录 | [早期计划](video-enhancement-plan.md) · [多源联调](video-enhancement-changelog.md) · [Windows 样片测试](windows-validation.md) |
| 早期版本回归 | [9 月 29 日](review-2026-09-29.md) · [9 月 30 日](review-2026-09-30.md) |

## 历史架构图

下图对应 2026 年 12 月 13 日的开发环境，早于导入队列和 V10 下载治理。新流程请看[当前架构](../architecture.md)。

[PNG](../images/AI-Video-Analyzer-architecture.png) · [SVG](../images/AI-Video-Analyzer-architecture.svg) · [可编辑文件](../images/AI-Video-Analyzer-architecture.drawio)
