package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisScope;
import com.example.server.dto.TaskStage;
import com.example.server.dto.VideoChunk;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.repository.AgentCheckpointRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentCheckpointServiceTest {

    @Test
    void publishedIndexSupersedesLegacyRedisEvenAtIdenticalBoundaries() {
        var mapper = mock(AgentCheckpointMapper.class);
        var redis = mock(StringRedisTemplate.class);
        var json = new ObjectMapper();
        var repository = new AgentCheckpointRepository(redis, json, mapper);
        var service = new AgentCheckpointService(redis, json, repository, null);
        org.springframework.data.redis.core.HashOperations<String, Object, Object> hashes =
                mock(org.springframework.data.redis.core.HashOperations.class);
        when(redis.opsForHash()).thenReturn(hashes);
        when(hashes.get("agent:checkpoint:7", "chunks")).thenReturn(
                """
                [{"startTime":0,"endTime":300000,"segmentSummary":"old","embedding":[0.0,1.0]}]
                """);
        var rows = new java.util.HashMap<String, String>();
        when(mapper.findPayload(eq(7L), anyString())).thenAnswer(call -> rows.get(call.getArgument(1)));
        org.mockito.Mockito.doAnswer(call -> {
            rows.put(call.getArgument(1), call.getArgument(3));
            return null;
        }).when(mapper).upsert(eq(7L), anyString(), anyString(), any());
        org.junit.jupiter.api.Assertions.assertNull(service.loadChunks(7L).getFirst().indexVersion());
        var windows = Map.of("key", List.of(1.0, 0.0));
        for (var strategy : ChunkSettings.Strategy.values()) {
            var version = "v2-" + strategy;
            var report = new VideoChunkingService.Report(version, strategy, "", List.of(300000L), 1, 0, 0);
            var chunks = List.of(new VideoChunk(0, 300000, "new", List.of(), List.of(), List.of(1.0, 0.0), version));
            service.publishChunks(7L, new VideoChunkingService.Build(report, chunks, windows));
            org.junit.jupiter.api.Assertions.assertEquals(chunks, service.loadChunks(7L));
            org.junit.jupiter.api.Assertions.assertEquals(windows, service.loadWindowVectors(7L));
        }
        verify(hashes).get("agent:checkpoint:7", "chunks");
    }

    @Test
    void persistsRevisionBeforeReplacingGoalCheckpoints() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        AgentCheckpointRepository repository = mock(AgentCheckpointRepository.class);
        AgentCheckpointService service =
                new AgentCheckpointService(redis, new ObjectMapper(), repository, mock(com.example.server.source.ApprovedSources.class));
        AgentState.AgentPlan plan = new AgentState.AgentPlan("重新审查", List.of("核验第一条结论"));

        service.stageRevision(7L, "审查视频", new AnalysisScope("revision","attempt",null), plan);

        ArgumentCaptor<Object> revision = ArgumentCaptor.forClass(Object.class);
        verify(repository).writeStandalone(
                eq(7L), anyString(), anyString(), eq("revision"),
                eq(TaskStage.REVISION_PENDING), revision.capture());
        when(repository.read(
                anyLong(), anyString(), anyString(), eq("revision"), any(Class.class)))
                .thenReturn(revision.getValue());

        assertTrue(service.beginStagedRevision(7L, "审查视频", new AnalysisScope("revision","attempt",null)));
        verify(repository).deleteByPrefix(eq(7L), anyString());
        verify(repository).write(
                eq(7L), anyString(), anyString(), anyString(), eq("plan"),
                eq(TaskStage.PLAN_COMPLETED), eq(plan));
        verify(repository).writeStandalone(
                eq(7L), anyString(), anyString(), eq("revision"),
                eq(TaskStage.REVISION_APPLIED), any());
    }
}
