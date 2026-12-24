package com.example.server.service;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.example.server.dto.*;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.utils.DeepSeekUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiServicePersistenceTest {
    @Test
    void restrictedFollowUpUsesTheSameSourcesForToolAndAgentWithoutPriorFacts() {
        var checkpoints = mock(AgentCheckpointService.class);
        var search = mock(LongVideoContextService.class);
        var loop = mock(AgentLoopService.class);
        var redis = mock(StringRedisTemplate.class);
        var lists = mock(org.springframework.data.redis.core.ListOperations.class);
        when(redis.opsForList()).thenReturn(lists);
        var llm = mock(DeepSeekUtils.class);
        var service = new AiService(null, null, search, loop, checkpoints, mock(AgentTelemetry.class),
                null, null, null, redis, llm, new ObjectMapper(), new AnalysisVersions("ctx", "v2", "test"));
        when(checkpoints.loadContext(7L)).thenReturn(new VideoContext("source", "", List.of()));
        when(loop.executeWithinBudget(any())).thenAnswer(call -> call.<Supplier<?>>getArgument(0).get());
        when(llm.chatWithTools(anyString(), anyString(), anyString(), anyList(), any(), anyInt()))
                .thenAnswer(call -> call.<Function<String, String>>getArgument(4).apply("{\"query\":\"评论和字幕\"}"));
        var result = new AnalysisResult("回答", List.of("结论"), List.of(), List.of(), List.of());
        when(loop.run(eq(7L), any(), any())).thenReturn(new AgentState("goal", null, result, null, 1));

        service.followUpState(7L, "原目标中含有不应再使用的观众观点", "只依据语音回答", AnalysisScope.HISTORY);

        var speech = Set.of(SourceType.ASR);
        verify(search).searchEvidence(eq(7L), any(), argThat(plan -> plan.sources().equals(speech)));
        verify(loop).run(eq(7L), argThat(ctx -> !ctx.userGoal().contains("原目标")
                && ctx.userGoal().endsWith("只依据语音回答")), argThat(scope -> scope.route().sources().equals(speech)));
        verify(checkpoints, never()).loadResult(anyLong(), anyString(), any());
        verify(lists, never()).range(anyString(), anyLong(), anyLong());
    }

    @Test
    void onlyTimedSearchRequiresVideoContext() {
        var checkpoints = mock(AgentCheckpointService.class);
        var search = mock(LongVideoContextService.class);
        var service = new AiService(null, null, search, null, checkpoints, mock(AgentTelemetry.class),
                null, null, null, null, null, new ObjectMapper(), new AnalysisVersions("ctx", "v2", "test"));
        var comments = SourcePlan.fallback("观众评价");
        service.searchEvidence(7L, "观众评价", comments);
        verifyNoInteractions(checkpoints);
        verify(search).searchEvidence(eq(7L), argThat(ctx -> ctx.segments().isEmpty()
                && ctx.userGoal().equals("观众评价")), eq(comments));
        String goal = "对比视频内容和评论";
        assertThrows(VideoContextNotReadyException.class,
                () -> service.searchEvidence(7L, goal, SourcePlan.fallback(goal)));
        verifyNoMoreInteractions(search);
    }

    @Test
    void replayingOwnResultPreservesTheOriginalEvidenceFrameReferences() {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        MediaFile media = new MediaFile(); media.setId(7L); media.setFilePath("source");
        when(mapper.selectById(7L)).thenReturn(media);
        AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
        VideoContext context = new VideoContext("source", "", List.of(
                new VideoContext.VideoSegment(0, 1000, "transcript", List.of(), List.of("frames/original.jpg"))));
        when(checkpoints.loadContext(7L)).thenReturn(context);
        AiService service = new AiService(mapper, mock(VideoContextService.class),
                mock(LongVideoContextService.class), mock(AgentLoopService.class), checkpoints, mock(AgentTelemetry.class),
                mock(MediaService.class), mock(TaskEventService.class), mock(RedissonClient.class),
                mock(StringRedisTemplate.class), mock(DeepSeekUtils.class), new ObjectMapper(), new AnalysisVersions("ctx", "v2", "test"));
        AgentState result = new AgentState("goal", null,
                new AnalysisResult("summary", List.of("done"), List.of(), List.of(), List.of()), null, 1);

        assertTrue(service.reuseResult(7L, 7L, result, AnalysisScope.HISTORY));
        verify(checkpoints, never()).saveContext(anyLong(), any(VideoContext.class));
        assertFalse(service.reuseResult(7L, 8L, result, AnalysisScope.HISTORY));
        when(checkpoints.loadContext(8L)).thenReturn(context);
        media.setUserId(3L);
        media.setStatus("COMPLETED");
        media.setContentHash("a".repeat(32));
        MediaFile other = new MediaFile();
        other.setUserId(4L);
        other.setStatus("COMPLETED");
        other.setContentHash(media.getContentHash());
        when(mapper.selectById(8L)).thenReturn(other);
        assertFalse(service.reuseResult(7L, 8L, result, AnalysisScope.HISTORY));
        other.setUserId(3L);
        AgentState online = new AgentState("视频和评论的区别", new AgentState.AgentPlan(
                "比较", List.of("对比"), List.of(SourceType.COMMENT), "8:LOCAL:mine:1:COMMENT"), result.result(), null, 1);
        assertFalse(service.reuseResult(7L, 8L, online, AnalysisScope.HISTORY));
        assertTrue(service.reuseResult(7L, 8L, result, AnalysisScope.HISTORY));
        verify(checkpoints).saveContext(eq(7L), argThat(reused ->
                reused.segments().getFirst().evidenceFrames().equals(List.of("source#timestampMs=0"))));
    }

    @Test
    void savesSummarySeparatelyAndOnlyFillsMissingTranscript() {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
        AgentLoopService loop = mock(AgentLoopService.class);
        MediaFile oldSnapshot = new MediaFile();
        oldSnapshot.setId(7L);
        oldSnapshot.setUserId(3L);
        oldSnapshot.setFilePath("source");
        var media = mock(MediaService.class);
        when(media.requireOwnedMedia(7L,3L)).thenReturn(oldSnapshot);
        var locks = mock(RedissonClient.class);
        var lock = mock(org.redisson.api.RLock.class);
        when(locks.getLock(anyString())).thenReturn(lock);
        try { when(lock.tryLock(anyLong(), any())).thenReturn(true); }
        catch (InterruptedException e) { throw new AssertionError(e); }
        oldSnapshot.setFilename("original.mp4");
        oldSnapshot.setTranscriptText("stale transcript");
        when(mapper.selectById(7L)).thenReturn(oldSnapshot);
        VideoContext context = new VideoContext("source", "goal", List.of(
                new VideoContext.VideoSegment(0, 1000, "context transcript", List.of("text"), List.of())));
        when(checkpoints.loadContext(7L)).thenReturn(context);
        AgentState result = new AgentState("goal", null,
                new AnalysisResult("summary", List.of("done"), List.of(), List.of(), List.of()), null, 1);
        when(loop.run(eq(7L), any(VideoContext.class), any())).thenReturn(result);
        AiService service = new AiService(mapper, mock(VideoContextService.class),
                mock(LongVideoContextService.class), loop, checkpoints, mock(AgentTelemetry.class),
                media, mock(TaskEventService.class), locks,
                mock(StringRedisTemplate.class), mock(DeepSeekUtils.class), new ObjectMapper(), new AnalysisVersions("ctx", "v2", "test"));

        service.asyncAnalyze(7L, "goal", AnalysisScope.HISTORY);

        ArgumentCaptor<MediaFile> summary = ArgumentCaptor.forClass(MediaFile.class);
        verify(mapper).updateById(summary.capture());
        assertEquals(result.result().toMarkdown(), summary.getValue().getAiSummary());
        assertNull(summary.getValue().getTranscriptText());
        assertNull(summary.getValue().getFilename());
        ArgumentCaptor<MediaFile> transcript = ArgumentCaptor.forClass(MediaFile.class);
        ArgumentCaptor<Wrapper<MediaFile>> condition = ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper).update(transcript.capture(), condition.capture());
        assertTrue(transcript.getValue().getTranscriptText().contains("context transcript"));
        assertTrue(condition.getValue().getSqlSegment().contains("transcript_text IS NULL"));
        assertTrue(condition.getValue().getSqlSegment().contains("id ="));
    }
}
