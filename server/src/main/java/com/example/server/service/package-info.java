/**
 * 业务核心层:视频分析的编排、处理、检索与状态管理。
 *
 * <p>按职责可分为四组:
 * <ul>
 *   <li><b>编排</b> —— {@code AiService}(应用入口)、{@code AgentLoopService}
 *       (Planner→Executor→Critic 受控循环)、{@code AnalysisDispatchService}
 *       (提交 / 限流 / 幂等)、{@code AnalysisStatusService}(状态聚合)。</li>
 *   <li><b>视频处理</b> —— {@code VideoContextService}、{@code SegmentedTranscriptionService}、
 *       {@code VideoChunkingService}、{@code AudioExportService}。</li>
 *   <li><b>检索与长文</b> —— {@code LongVideoContextService}、{@code VideoEvidenceRetrievalService}、
 *       {@code QdrantVectorStore}、{@code EvidenceVerificationService}。</li>
 *   <li><b>状态与配套</b> —— {@code AgentCheckpointService}(MySQL 为真源、Redis 为热缓存)、
 *       {@code AgentTelemetry}、{@code TaskEventService}、{@code FailedAnalysisTaskService} 等。</li>
 * </ul>
 *
 * <p>StrategyRouter 选择策略和候选来源，AnalysisWorker 与 LibraryAnalysisService 在已授权范围内执行。
 */
package com.example.server.service;
