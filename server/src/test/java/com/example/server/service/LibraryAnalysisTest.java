package com.example.server.service;

import com.example.server.dto.SourceEvidence;
import com.example.server.dto.SourceType;
import com.example.server.service.LibraryAnalysisService.Part;
import com.example.server.service.LibraryReasoning.*;
import com.example.server.service.VideoLibraryService.Question;
import com.example.server.utils.DeepSeekUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class LibraryAnalysisTest {
    private Evidence row(int number, double score) {
        return new Evidence("V" + number + "E1", "视频" + number, "clip.mp4",
                new SourceEvidence("clip-" + number, (long) number, SourceType.ASR, "0-60000",
                        "分时开放", 0L, 60000L, null), score);
    }

    @Test
    void selectOneToThreeUniqueIdsAndPreserveOrder() {
        assertThrows(IllegalArgumentException.class, () -> new Question(List.of(), "问题"));
        assertThrows(IllegalArgumentException.class, () -> new Question(List.of(1L, 1L), "问题"));
        assertThrows(IllegalArgumentException.class, () -> new Question(List.of(1L, 2L, 3L, 4L), "问题"));
        assertThrows(IllegalArgumentException.class, () -> new Question(List.of(1L), "  "));
        assertEquals(List.of(3L, 1L), new Question(List.of(3L, 1L), "问题").mediaIds());
    }

    @Test
    void routesAndDistributesSoftTarget() {
        assertTrue(LibraryReasoning.compare("三个视频的方案有什么不同？"));
        assertTrue(LibraryReasoning.compare("共同点和冲突是什么"));
        assertFalse(LibraryReasoning.compare("无需对比，归纳试行期限"));
        assertFalse(LibraryReasoning.compare("有哪些座位安排"));
        assertTrue(LibraryReasoning.paragraphTarget("800～1500", 5).contains("230"));
    }

    @Test
    void stuffKeepsHighestScoringDuplicateButComparisonRetainsIndependentAttribution() {
        var a = new Part(List.of(row(1, .2)), List.of(), List.of());
        var b = new Part(List.of(row(2, .8)), List.of(), List.of());
        assertEquals(List.of(row(2,.8)), LibraryAnalysisService.merge(List.of(a,b), false));
        assertEquals(List.of(row(2,.8), row(1,.2)), LibraryAnalysisService.merge(List.of(a,b), true));
    }

    @Test
    void rejectForeignMapRefsInventedDimensionsAndExcessPoints() {
        var points = new java.util.ArrayList<Point>();
        points.add(new Point("时间", "视频二的观点", "V2E1"));
        points.add(new Point("不存在", "错误维度", "V1E1"));
        for (int i = 0; i < 9; i++) points.add(new Point("时间", "观点" + i, "V1E1"));
        var result = LibraryReasoning.validPoints(new Extraction(points), new Plan(List.of("时间")),
                List.of(row(1,.8)), 10);
        assertEquals(5, result.size());
        assertEquals("观点0", result.getFirst().view());
    }

    @Test
    void citationMustExistAndMatchVideoLabel() {
        var evidence = List.of(row(1,.8), row(2,.1));
        assertFalse(LibraryReasoning.validDraft(new Draft(List.of(
                new Section("规则","视频2建议分时",List.of("V1E1")))), evidence));
        assertFalse(LibraryReasoning.validDraft(new Draft(List.of(
                new Section("规则","视频1建议分时",List.of("V1E9")))), evidence));
        assertTrue(LibraryReasoning.validDraft(new Draft(List.of(
                new Section("规则","视频1和视频2都建议分时",List.of("V1E1","V2E1")))), evidence));
    }

    @Test
    void parallelReservationsNeverOverspend() throws Exception {
        var budget = new LibraryBudget(3, 2000, 0, 500);
        var accepted = new AtomicInteger();
        try (var pool = Executors.newFixedThreadPool(3)) {
            for (int i = 0; i < 30; i++) pool.submit(() -> {
                try {
                    budget.reserve("观点", 300, 0, 0);
                    accepted.incrementAndGet();
                } catch (LibraryBudget.Exhausted expected) { }
            });
        }
        assertEquals(3, accepted.get());
        assertEquals(3, budget.calls());
        assertThrows(LibraryBudget.Exhausted.class, () -> new LibraryBudget(3,100,0,500).reserve("x",100,0,0));
        assertThrows(LibraryBudget.Exhausted.class, () -> new LibraryBudget(3,500,.01,500).reserve("x",100,1,1000));
        assertThrows(LibraryBudget.Exhausted.class, () -> new LibraryBudget(3,500,0,3).reserve("abcd",10,0,0));
    }

    @Test
    void criticAcceptsOnlyAnExplicitEmptyObjectionList() throws Exception {
        var mapper = new ObjectMapper();
        assertTrue(mapper.readValue("{\"passed\":true,\"unsupported\":[]}", Review.class).accepted());
        assertFalse(mapper.readValue("{\"passed\":true}", Review.class).accepted());
        assertFalse(mapper.readValue("""
                {"passed":true,"unsupported":[{"video":3,"problem":"没有说明释放规则"}],"feedback":["修订"]}
                """, Review.class).accepted());
    }

    @Test
    void criticRetriesOnlyFusionAndNeverPublishesRejectedDraft() {
        var llm = mock(DeepSeekUtils.class);
        var service = new LibraryReasoning(llm, new ObjectMapper());
        service.maxRounds = 2;
        service.compareLength = "800～1500";
        service.evidenceChars = 4000;
        var evidence = List.of(row(1,.7));
        var plan = new Plan(List.of("规则"));
        var budget = new LibraryBudget(10,50000,0,24000);
        when(llm.libraryChat(eq("LIBRARY_REDUCE"),anyString(),anyInt(),same(budget),eq(Draft.class)))
                .thenReturn(new Draft(List.of(new Section("规则","视频1建议分时",List.of("V1E1")))));
        when(llm.libraryChat(eq("LIBRARY_CRITIC"),anyString(),anyInt(),same(budget),eq(Review.class)))
                .thenReturn(new Review(false, null, null, null),
                        new Review(true, null, new ObjectMapper().createArrayNode().add("缺少第二个视频的依据"), null));
        assertThrows(IllegalStateException.class, () -> service.answer("对比",plan,List.of(),evidence,List.of(),
                budget, message -> {}, () -> {}));
        verify(llm,times(2)).libraryChat(eq("LIBRARY_REDUCE"),anyString(),anyInt(),same(budget),eq(Draft.class));
        verify(llm,times(2)).libraryChat(eq("LIBRARY_CRITIC"),anyString(),anyInt(),same(budget),eq(Review.class));
        verifyNoMoreInteractions(llm);
    }

    @Test
    void lastRoundPublishesOnlyExplicitlyVerifiedSectionsAndTheirEvidence() throws Exception {
        var mapper = new ObjectMapper();
        var llm = mock(DeepSeekUtils.class);
        var service = new LibraryReasoning(llm, mapper);
        service.maxRounds = 1;
        service.compareLength = "800～1500";
        service.evidenceChars = 4000;
        var draft = new Draft(List.of(new Section("时间", "视频1建议分时", List.of("V1E1")),
                new Section("条件", "视频2保证全员有座", List.of("V2E1"))));
        var review = mapper.readValue("""
                {"passed":false,"unsupported":["第二段无依据"],"verifiedSections":[1]}
                """, Review.class);
        for (String invalid : List.of("[]","[0]","[1,2]","[3]","[1, \"2\"]")) {
            assertTrue(new Review(false, null, review.unsupported(), mapper.readTree(invalid)).verified(draft).isEmpty());
        }
        when(llm.libraryChat(eq("LIBRARY_REDUCE"),anyString(),anyInt(),any(),eq(Draft.class))).thenReturn(draft);
        when(llm.libraryChat(eq("LIBRARY_CRITIC"),anyString(),anyInt(),any(),eq(Review.class))).thenReturn(review);
        var result = service.answer("比较", new Plan(List.of("时间","条件")), List.of(), List.of(row(1,.8),row(2,.1)),
                List.of(), new LibraryBudget(10,50000,0,24000), ignored -> {}, () -> {});
        assertEquals(List.of(draft.sections().getFirst()), result.sections());
        assertEquals(List.of(row(1,.8)), result.evidence());
        assertTrue(result.notes().getFirst().contains("仅展示"));
    }
}
