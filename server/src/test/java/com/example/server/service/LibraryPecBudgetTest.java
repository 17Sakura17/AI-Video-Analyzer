package com.example.server.service;

import com.example.server.dto.*;
import com.example.server.entity.MediaFile;
import com.example.server.service.VideoLibraryService.*;
import com.example.server.task.*;
import com.example.server.utils.DeepSeekUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.exception.RetriableException;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LibraryPecBudgetTest {
    private final ThreadPoolTaskExecutor pool = new ThreadPoolTaskExecutor();
    private final ChatModel provider = mock(ChatModel.class);
    private final AgentTelemetry telemetry = mock(AgentTelemetry.class);
    private final AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
    private final TaskStages stages = mock(TaskStages.class);
    private final ObjectMapper json = new ObjectMapper();
    private final RouteDecision pec = new RouteDecision(RouteDecision.Strategy.PEC, Set.of(SourceType.ASR));
    private final Question question = new Question(List.of(7L), "只看语音分析安排");
    private final VideoContext video = new VideoContext("local", question.question(), List.of(
            new VideoContext.VideoSegment(0, 1000, "分时开放", List.of(), List.of())));
    private final AgentState.AgentPlan plan = new AgentState.AgentPlan(question.question(), List.of("提取安排"));
    private final AnalysisResult draft = new AnalysisResult("安排", List.of("分时开放"),
            List.of(new AnalysisResult.Evidence(0L, "ASR", "分时开放", "分时开放")), List.of(), List.of());
    private final AgentState.CriticResult pass = new AgentState.CriticResult(true, null, null, null, null);
    private LibraryAnalysisService service;
    private AgentLoopService loop;
    private DeepSeekUtils llm;

    @BeforeEach void setUp() {
        pool.initialize();
        llm = new DeepSeekUtils("test", "http://localhost", "test", false, 10, 0, 0, 0, telemetry, json, pool);
        ReflectionTestUtils.setField(llm, "chatModel", provider);
        when(telemetry.currentUsage()).thenReturn(new AgentTelemetry.BudgetUsage(0, 0));
        var contexts = mock(LongVideoContextService.class);
        when(contexts.resolve(eq(7L), any(), any()))
                .thenReturn(new SourceResolution(pec.plan(), pec.sources(), Map.of(), null));
        when(contexts.selectRelevant(eq(7L), any(), any())).thenReturn(video);
        var events = mock(TaskEventService.class);
        loop = new AgentLoopService(llm, contexts, checkpoints, telemetry, new EvidenceVerificationService(),
                events, 1, 20000, 50000, 0);
        var file = new MediaFile();
        file.setId(7L);
        file.setFilename("demo.mp4");
        file.setStatus("COMPLETED");
        var libraries = mock(VideoLibraryService.class);
        when(libraries.select(1L, 2L, question)).thenReturn(new Selection(1L, 2L, question,
                List.of(new Member(3L, file, "", false, "v1")), "key"));
        var ai = mock(AiService.class);
        when(ai.resolveContext(eq(file), any(), any(), any(), any())).thenReturn(video);
        when(stages.resume(eq("key"), anyString(), eq(RouteDecision.class), any()))
                .thenAnswer(invocation -> invocation.<Supplier<RouteDecision>>getArgument(3).get());
        service = new LibraryAnalysisService(libraries, null, events, null, mock(TaskQueue.class), stages,
                new StrategyRouter(llm, json, 10000), loop, Runnable::run, ai, contexts, null, null, telemetry, null);
        service.duration = 20000;
        service.tokens = 50000;
        service.maxChars = 24000;
        service.calls = 4;
    }

    @AfterEach void tearDown() {
        pool.shutdown();
        assertNull(AgentExecutionBudget.library());
    }

    private ChatResponse reply(Object value) throws Exception {
        return ChatResponse.builder().aiMessage(AiMessage.from(json.writeValueAsString(value))).build();
    }

    private LibraryReasoning.Answer runLibrary() {
        var task = new VideoTask("task", "key", VideoTask.Kind.ANALYSIS, 1L, "", null, null, 1, 1);
        var request = new AnalysisDispatchService.Request(2L, question, null);
        return (LibraryReasoning.Answer) service.run(task, request).value();
    }

    @Test void routeAndPecReserveEachRequestExactlyOnce() throws Exception {
        when(provider.chat(any(ChatRequest.class))).thenReturn(reply(pec), reply(plan), reply(draft), reply(pass));
        var answer = runLibrary();
        assertEquals(4, answer.calls());
        assertTrue(answer.reservedTokens() > 150 + 320 + 3200 + 480);
        var requests = ArgumentCaptor.forClass(ChatRequest.class);
        verify(provider, times(4)).chat(requests.capture());
        assertEquals(List.of(150, 320, 3200, 480), requests.getAllValues().stream()
                .map(request -> request.parameters().maxOutputTokens()).toList());
    }

    @Test void routeCanExhaustBudgetBeforePlanner() throws Exception {
        service.calls = 1;
        when(provider.chat(any(ChatRequest.class))).thenReturn(reply(pec));
        var error = assertThrows(IllegalStateException.class, this::runLibrary);
        assertInstanceOf(LibraryBudget.Exhausted.class, error.getCause());
        assertTrue(TaskRunner.permanent(error));
        verify(provider).chat(any(ChatRequest.class));
    }

    @Test void cachedRouteAndTerminalCheckpointSpendNothing() {
        doReturn(pec).when(stages).resume(eq("key"), anyString(), eq(RouteDecision.class), any());
        when(checkpoints.loadCriticState(eq(7L), anyString(), any()))
                .thenReturn(new AgentState(question.question(), plan, draft, pass, 1));
        var answer = runLibrary();
        assertEquals(0, answer.calls());
        assertEquals(0, answer.reservedTokens());
        verifyNoInteractions(provider);
    }

    @Test void transportRetryReservesAgainAndStandaloneCallsKeepTheirPolicy() throws Exception {
        when(provider.chat(any(ChatRequest.class))).thenThrow(new RetriableException("busy")).thenReturn(reply(plan));
        var budget = new LibraryBudget(2, 50000, 0, 24000);
        try (var ignored = AgentExecutionBudget.open(10000, budget)) {
            assertEquals(plan, llm.plan(video));
            assertEquals(2, budget.calls());
            assertThrows(IllegalStateException.class, () -> llm.plan(video));
        }
        assertEquals(plan, llm.plan(video));
        var requests = ArgumentCaptor.forClass(ChatRequest.class);
        verify(provider, times(3)).chat(requests.capture());
        assertNull(requests.getValue().parameters().maxOutputTokens());
    }

    @Test void stuffDoesNotSaveAnOverBudgetDraft() throws Exception {
        when(provider.chat(any(ChatRequest.class))).thenReturn(reply(draft));
        when(telemetry.currentUsage()).thenReturn(new AgentTelemetry.BudgetUsage(50001, 0));
        var scope = new AnalysisScope("key", "task", new RouteDecision(RouteDecision.Strategy.STUFF, pec.sources()));
        var error = assertThrows(AgentLoopService.BudgetExceededException.class, () -> loop.run(7L, video, scope));
        assertTrue(error.getMessage().contains("Stuff"));
        verify(checkpoints, never()).saveResult(any(), any(), any());
    }

    @Test void finalCriticCannotPublishAfterCrossingTheBudget() throws Exception {
        when(provider.chat(any(ChatRequest.class))).thenReturn(reply(plan), reply(draft), reply(pass));
        var ok = new AgentTelemetry.BudgetUsage(100, 0);
        when(telemetry.currentUsage()).thenReturn(ok, ok, ok, new AgentTelemetry.BudgetUsage(50001, 0));
        var scope = new AnalysisScope("key", "task", pec);
        var error = assertThrows(AgentLoopService.BudgetExceededException.class, () -> loop.run(7L, video, scope));
        assertTrue(error.getMessage().contains("Critic"));
        verify(checkpoints, never()).saveResult(any(), any(), any());
    }
}
