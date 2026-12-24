package com.example.server.service;

import com.example.server.dto.*;
import com.example.server.utils.DeepSeekUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.*;
import static com.example.server.dto.RouteDecision.Strategy.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class StrategyRouterTest {
    final DeepSeekUtils llm = mock(DeepSeekUtils.class);
    final StrategyRouter router = new StrategyRouter(llm, new ObjectMapper(), 500);
    final StrategyRouter.Input original = StrategyRouter.Input.of(1, "", true);
    final StrategyRouter.Input ref = StrategyRouter.Input.of(2, "2:YOUTUBE:id:1:TITLE", false);
    final LibraryBudget budget = new LibraryBudget(12,50000,0,24000);

    @Test void routeIsSingleCallAndPermissionsRemainPerVideo() {
        var decision = new RouteDecision(MAP_REDUCE, Set.of(SourceType.ASR, SourceType.COMMENT));
        when(llm.libraryChat(eq("ROUTE"), anyString(), anyInt(), same(budget), eq(RouteDecision.class))).thenReturn(decision);
        assertEquals(decision, router.route("比较观点和观众评论",List.of(original, ref),budget));
        assertEquals(Set.of(SourceType.TITLE), ref.available());
        verify(llm).libraryChat(eq("ROUTE"), contains("TITLE"),anyInt(),same(budget),eq(RouteDecision.class));
        verifyNoMoreInteractions(llm);
    }

    @Test void explicitTimedRequestsSurviveAnIncompleteModelChoice() {
        when(llm.libraryChat(anyString(),anyString(),anyInt(),any(),eq(RouteDecision.class)))
                .thenReturn(new RouteDecision(STUFF, Set.of(SourceType.TITLE)));
        var result = router.route("结合语音和字幕分析标题", List.of(original), budget);
        assertEquals(Set.of(SourceType.TITLE, SourceType.OCR, SourceType.ASR), result.sources());
        assertEquals(Set.of(SourceType.ASR, SourceType.OCR), original.available());
    }

    @Test void explicitLimitsApplyToModelAndFallbackWithoutAddingAnotherRouteCall() {
        assertEquals(Set.of(SourceType.ASR), SourcePlan.request("只听语音，不参考评论").merge(EnumSet.allOf(SourceType.class)));
        String question = "只根据视频语音生成标题，不要参考评论或简介";
        when(llm.libraryChat(anyString(),anyString(),anyInt(),any(),eq(RouteDecision.class)))
                .thenReturn(new RouteDecision(STUFF, EnumSet.allOf(SourceType.class)))
                .thenThrow(new IllegalStateException("timeout"));
        for (int i = 0; i < 2; i++)
            assertEquals(Set.of(SourceType.ASR), router.route(question, List.of(original), budget).sources());
        verify(llm, times(2)).libraryChat(eq("ROUTE"), anyString(), anyInt(), same(budget), eq(RouteDecision.class));
    }

    @Test void exclusionsWinAndNeverAuthorizeAnUnrequestedAlternative() {
        when(llm.libraryChat(anyString(),anyString(),anyInt(),any(),eq(RouteDecision.class)))
                .thenReturn(new RouteDecision(STUFF, Set.of(SourceType.COMMENT)));
        String question = "根据语音总结，不参考评论";
        assertEquals(Set.of(SourceType.ASR), router.route(question, List.of(original), budget).sources());
        assertEquals(Set.of(SourceType.ASR), SourcePlan.fallback(question).sources());
        assertTrue(SourcePlan.legacy(question).online());
        assertEquals(Set.of(SourceType.ASR, SourceType.OCR), SourcePlan.fallback("不要看评论").sources());
        assertEquals(Set.of(SourceType.COMMENT, SourceType.TITLE),
                router.route("仅限标题和评论", List.of(original), budget).sources());
        assertThrows(IllegalArgumentException.class, () -> router.route("只用字幕，排除字幕", List.of(original), budget));
    }

    @Test void fallbackRespectsAnExplicitRequestNotToCompare() {
        assertEquals(STUFF, router.route("不要对比，分别列出标题", List.of(original, ref), budget).strategy());
    }

    @Test void timeoutMalformedOrIncompatibleRouteFallsBackByCardinalityAndGoal() {
        when(llm.libraryChat(anyString(),anyString(),anyInt(),any(),eq(RouteDecision.class)))
                .thenThrow(new IllegalStateException("timeout"))
                .thenThrow(new DeepSeekUtils.InvalidLibraryReply(new Exception()))
                .thenReturn(new RouteDecision(MAP_REDUCE, Set.of(SourceType.ASR)));
        assertEquals(STUFF,router.route("几点开始",List.of(original),budget).strategy());
        assertEquals(MAP_REDUCE,router.route("对比",List.of(original,ref),budget).strategy());
        assertEquals(PEC,router.route("深度总结",List.of(original),budget).strategy());
        assertThrows(IllegalArgumentException.class, () -> new RouteDecision(PEC, Set.of()));
    }
}
