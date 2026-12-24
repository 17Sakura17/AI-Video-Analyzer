package com.example.server.service;

import com.example.server.dto.SourceEvidence;
import com.example.server.dto.SourceType;
import com.example.server.service.LibraryReasoning.*;
import com.example.server.task.TaskRunner;
import com.example.server.task.TaskStages;
import com.example.server.task.TaskStore;
import com.example.server.task.VideoTask;
import com.example.server.utils.DeepSeekUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LibraryRepairTest {
    final ObjectMapper json = new ObjectMapper();
    final DeepSeekUtils model = mock(DeepSeekUtils.class);
    final LibraryReasoning service = new LibraryReasoning(model, json);
    final LibraryBudget budget = new LibraryBudget(12, 50000, 0, 24000);
    final Plan plan = new Plan(List.of("用途", "安排", "条件"));
    final List<Evidence> sources = List.of(
            new Evidence("V1E1","视频1","", SourceEvidence.online(1,SourceType.DESCRIPTION,"a","1","仅限预约",null),1),
            new Evidence("V2E1","视频2","", SourceEvidence.online(2,SourceType.DESCRIPTION,
                    "b","2","先到先得",null),1));
    final Draft initial = new Draft(List.of(
            new Section("用途","视频1无需预约", List.of("V1E1")),
            new Section("安排","视频2先到先得", List.of("V2E1")),
            new Section("条件","视频1随时可进", List.of("V1E1"))));
    final Revision first = new Revision(1,"用途","视频1仅限预约", List.of("V1E1"));
    final Revision third = new Revision(3,"条件","视频1要预约", List.of("V1E1"));

    LibraryRepairTest() {
        service.maxRounds = 2;
        service.compareLength = "800～1500";
        service.evidenceChars = 4000;
    }

    Review reject(int... approved) {
        var indexes = json.createArrayNode();
        for (int n : approved) indexes.add(n);
        return new Review(false,null,json.createArrayNode().add("有事实错误"),indexes);
    }

    void script(Patch patch, Review second) {
        when(model.libraryChat(eq("LIBRARY_REDUCE"),anyString(),anyInt(),same(budget),eq(Draft.class))).thenReturn(initial);
        when(model.libraryChat(eq("LIBRARY_REDUCE"),anyString(),anyInt(),same(budget),eq(Patch.class))).thenReturn(patch);
        when(model.libraryChat(eq("LIBRARY_CRITIC"),anyString(),anyInt(),same(budget),eq(Review.class)))
                .thenReturn(reject(2),second);
    }

    Answer compare() {
        return service.answer("比较",plan,List.of(),sources,List.of(),budget,s->{},()->{});
    }

    @Test void replacesOnlyTargetsInOriginalOrderAndRechecksWholeDraft() {
        script(new Patch(List.of(third,first)),new Review(true,null,json.createArrayNode(),null));
        Answer result = compare();
        assertSame(initial.sections().get(1), result.sections().get(1));
        assertEquals(List.of(first.text(),"视频2先到先得",third.text()),result.sections().stream().map(Section::text).toList());
        var prompt = ArgumentCaptor.forClass(String.class);
        verify(model).libraryChat(eq("LIBRARY_REDUCE"),anyString(),anyInt(),same(budget),eq(Draft.class));
        verify(model).libraryChat(eq("LIBRARY_REDUCE"),prompt.capture(),anyInt(),same(budget),eq(Patch.class));
        assertTrue(prompt.getValue().contains("\"targets\":[1,3]"));
        verify(model,times(2)).libraryChat(eq("LIBRARY_CRITIC"),prompt.capture(),anyInt(),same(budget),eq(Review.class));
        for (var section : result.sections()) assertTrue(prompt.getValue().contains(section.text()));
        assertFalse(prompt.getValue().contains("无需预约"));
        verifyNoMoreInteractions(model);
    }

    @Test void cannotOverwriteVerifiedSectionOrSmuggleInvalidRefs() {
        for (var edits : List.of(List.of(first),List.of(first, first),List.of(first, third, third),
                List.of(first, new Revision(2,"覆盖","视频1",List.of("V1E1"))),
                List.of(first, new Revision(3,"条件","视频2",List.of("V1E1"))),
                List.of(first, new Revision(3,"视频2","条件",List.of("V1E1"))),
                List.of(first, new Revision(3,"条件","视频1",List.of("V1E3"))))) {
            reset(model);
            script(new Patch(edits),new Review(true,null,json.createArrayNode(),null));
            var result = compare();
            assertEquals(List.of(initial.sections().get(1)), result.sections());
            assertEquals(List.of(sources.get(1)),result.evidence());
            assertFalse(result.notes().isEmpty());
            verify(model).libraryChat(eq("LIBRARY_CRITIC"),anyString(),anyInt(),any(),eq(Review.class));
        }
    }

    @Test void unusableRepairKeepsOnlyVerifiedOriginalButBudgetFailurePropagates() {
        script(null,reject(2));
        when(model.libraryChat(eq("LIBRARY_REDUCE"),anyString(),anyInt(),same(budget),eq(Patch.class)))
                .thenThrow(new DeepSeekUtils.InvalidLibraryReply(new IllegalArgumentException()))
                .thenThrow(new LibraryBudget.Exhausted());
        assertEquals(List.of(initial.sections().get(1)),compare().sections());
        assertThrows(LibraryBudget.Exhausted.class,this::compare);
    }

    @Test void finalReviewCanWithdrawEarlierApprovalOnContradiction() {
        script(new Patch(List.of(first,third)),reject());
        assertThrows(TaskRunner.Rejected.class, this::compare);
        reset(model);
        script(new Patch(List.of(first,third)),reject(1));
        assertEquals(List.of(first.text()),compare().sections().stream().map(Section::text).toList());
        assertTrue(reject(2,2).verified(initial).isEmpty());
    }

    @Test void redeliveryResumesValidStagesButNewSubmissionCanRegenerateRejectedAnswer() {
        service.maxRounds = 1;
        var store = new TaskStore(null, json);
        var task = store.create(VideoTask.Kind.ANALYSIS, 1, "same", "fixture");
        var fresh = store.create(VideoTask.Kind.ANALYSIS, 1, "same", "fixture");
        var stages = mock(TaskStages.class);
        var cache = new HashMap<String, Object>();
        when(stages.resume(eq("same"), anyString(), any(), any(), any())).thenAnswer(call -> {
            String key = call.getArgument(1);
            if (cache.containsKey(key)) return cache.get(key);
            Object value = call.<Supplier<?>>getArgument(3).get();
            if (call.<Predicate<Object>>getArgument(4).test(value)) cache.put(key, value);
            return value;
        });
        when(model.libraryChat(eq("LIBRARY_REDUCE"),anyString(),anyInt(),same(budget),eq(Draft.class))).thenReturn(initial);
        when(model.libraryChat(eq("LIBRARY_CRITIC"),anyString(),anyInt(),same(budget),eq(Review.class)))
                .thenReturn(new Review(null,null,reject().unsupported(),json.createArrayNode()),
                        reject(), new Review(true,null,json.createArrayNode(),null));
        java.util.function.Function<VideoTask, Answer> answer = run ->
                service.answer("比较",plan,List.of(),sources,List.of(),budget,s->{},()->{},stages,run);
        assertThrows(IllegalStateException.class, () -> answer.apply(task)); // missing passed
        assertThrows(TaskRunner.Rejected.class, () -> answer.apply(task));
        assertThrows(TaskRunner.Rejected.class, () -> answer.apply(task)); // same MQ delivery
        assertEquals(initial.sections(), answer.apply(fresh).sections());
        verify(model,times(2)).libraryChat(eq("LIBRARY_REDUCE"),anyString(),anyInt(),same(budget),eq(Draft.class));
        verify(model,times(3)).libraryChat(eq("LIBRARY_CRITIC"),anyString(),anyInt(),same(budget),eq(Review.class));
    }

    @Test void missingInformationIsNotACitablePoint() {
        var valid = new Point("安排","先到先得","V2E1");
        var extraction = new Extraction(List.of(new Point("条件","未提及",""),
                new Point("条件","未提及","V2E1"),valid));
        assertEquals(List.of(valid),LibraryReasoning.validPoints(extraction,plan,sources,1));
    }

    // Real archived first draft and first critique. The patch and final decision below are test doubles.
    @Test void archiveM1PreservesFirstFourSectionsEvenWhenRepairFails() throws Exception {
        var root = Path.of("../evaluation");
        List<String> outputs = new ArrayList<>();
        for (String line : Files.readAllLines(root.resolve("results/calls.jsonl"))) {
            JsonNode call = json.readTree(line);
            if (!"M1-map-reduce".equals(call.path("task").asText()) || !"end".equals(call.path("event").asText())) continue;
            try (var input = new GZIPInputStream(Files.newInputStream(root.resolve("results/cache/"+call.get("id").asText()+".json.gz")))) {
                outputs.add(json.readTree(input).at("/choices/0/message/content").asText());
            }
        }
        Draft draft = json.readValue(outputs.getFirst(),Draft.class);
        Review review = json.readValue(outputs.get(1),Review.class);
        assertEquals(List.of(1,2,3,4),review.verifiedIndexes(draft));
        var evidence = new ArrayList<Evidence>();
        for (var source : json.readValue(root.resolve("library.json").toFile(),SourceEvidence[].class)) {
            long v = source.mediaId()-44;
            evidence.add(new Evidence("V"+v+"E"+(source.startMs()/60000+1),"视频"+v,"",source,1));
        }
        when(model.libraryChat(eq("LIBRARY_REDUCE"),anyString(),anyInt(),any(),eq(Draft.class))).thenReturn(draft);
        when(model.libraryChat(eq("LIBRARY_CRITIC"),anyString(),anyInt(),any(),eq(Review.class))).thenReturn(review);
        when(model.libraryChat(eq("LIBRARY_REDUCE"),contains("\"targets\":[5]"),anyInt(),any(),eq(Patch.class)))
                .thenReturn(new Patch(List.of(new Revision(5,"待核","视频1建议试行",List.of("V1E2")))));
        var result = service.answer("比较",new Plan(draft.sections().stream().map(Section::heading).toList()),
                List.of(),evidence,List.of(),budget,s->{},()->{});
        verify(model,times(2)).libraryChat(eq("LIBRARY_CRITIC"),anyString(),anyInt(),any(),eq(Review.class));
        assertEquals(draft.sections().subList(0,4),result.sections());
    }
}
