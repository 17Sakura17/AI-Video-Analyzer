package com.example.server.service;

import com.example.server.dto.*;
import com.example.server.dto.VideoContext.VideoSegment;
import com.example.server.source.ApprovedSources.Snapshot;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.utils.EmbeddingUtils;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.Test;

import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Read only: no model clients, chunk builds, writes to the sealed bundle or calls to stores. */
class ArchivedWindowRankingTest {
    final Path results = Path.of("../evaluation/results");
    final ObjectMapper json = new ObjectMapper();
    final Map<String,List<List<Double>>> vectors = new HashMap<>();
    final Map<String,List<String>> original = new HashMap<>();

    @Test void compareCachedC2WithTwoLevelOrdering() throws Exception {
        for (String line : Files.readAllLines(results.resolve("calls.jsonl"))) {
            var call = json.readTree(line);
            if (!call.path("event").asText().equals("end") || !call.path("kind").asText().equals("embedding")) continue;
            var task = vectors.computeIfAbsent(call.get("task").asText(), k -> new ArrayList<>());
            Path file = results.resolve("cache/"+call.get("id").asText()+".json.gz");
            try (var input = new GZIPInputStream(Files.newInputStream(file))) {
                var batch = new TreeMap<Integer,List<Double>>();
                for (var item : json.readTree(input).get("data"))
                    batch.put(item.get("index").asInt(),json.convertValue(item.get("embedding"),new TypeReference<>() {}));
                task.addAll(batch.values());
            }
        }
        for (String phase : List.of("tune","test")) {
            for (var trial : json.readValue(results.resolve(phase+".json").toFile(), PhaseSixTest.Trial[].class))
                if (trial.group().equals("C2")) original.put(trial.id(),trial.order());
        }
        var data = json.readTree(results.resolve("../dataset.json").toFile());
        for (int first : List.of(1,3)) {
            double[] before = new double[6], after = new double[6];
            for (int id=first;id<=first+1;id++) compare(id,data,before,after);
            System.out.printf(Locale.ROOT,"Two-level retrieval %s n=20 C2=%s replay=%s%n",
                    first==1?"dev":"test",averages(before),averages(after));
        }
    }

    void compare(int id, JsonNode data, double[] before, double[] after) throws Exception {
        Map<String,SourceEvidence> items = json.readValue(results.resolve("sources-"+id+".json").toFile(),
                new TypeReference<>() {});
        Map<SourceEvidence,String> keys = new HashMap<>();
        items.forEach((k,v)->keys.put(v,k));
        var meta = new ArrayList<SourceEvidence>();
        meta.add(items.get("D"));
        for (int i=1;items.containsKey("C"+i);i++) meta.add(items.get("C"+i));
        var snapshot = new Snapshot("fixture:DESCRIPTION,fixture:COMMENT",meta);
        var store = mock(QdrantVectorStore.class);
        when(store.enabled()).thenReturn(true);
        when(store.sourceScores(anyLong(),anyString(),anyList())).thenAnswer(inv -> {
            Map<String,Double> scores = new HashMap<>();
            for (int i=0;i<meta.size();i++) scores.put(meta.get(i).evidenceId(),
                    PhaseSixTest.cos(inv.getArgument(2),vectors.get("metadata-"+id).get(i)));
            return scores;
        });
        String task = "index-"+id+"-SEMANTIC";
        var index = json.readTree(results.resolve(task+".json").toFile());
        var segments = new ArrayList<VideoSegment>();
        var vectorRows = vectors.get(task);
        for (int i=0;items.containsKey("A"+i);i++) {
            var a = items.get("A"+i);
            var s = new VideoSegment(a.startMs(),a.endMs(),a.content(),List.of(items.get("O"+i).content()),List.of());
            segments.add(s);
        }
        // The first two videos reused the exact final fixed chunk, including its stored vector.
        var chunkVectors = new ArrayList<>(vectorRows.subList(segments.size(),vectorRows.size()));
        if (id<=2) chunkVectors.add(vectors.get("index-"+id+"-FIXED").getLast());
        var chunks = new ArrayList<VideoChunk>();
        int from=0;
        for (var row : index.get("chunks")) {
            int n=chunks.size();
            int end=index.at("/report/endsMs/"+n).asInt()/60000;
            chunks.add(new VideoChunk(from*60000L,end*60000L,row.get("summary").asText(),
                    json.convertValue(row.get("keywords"),new TypeReference<>(){}),
                    segments.subList(from,end),chunkVectors.get(n)));
            from=end;
        }
        var embeddings=mock(EmbeddingUtils.class);
        var llm=mock(DeepSeekUtils.class);
        var trace=mock(AgentTelemetry.class);
        var current=new VideoEvidenceRetrievalService(llm,embeddings,store,trace);
        for (var q : data) {
            if (q.get("video").asInt()!=id) continue;
            String name=q.get("id").asText(), text=q.get("text").asText();
            var queryVector=vectors.get(id<=2?"dev-queries":"test-queries").get(Integer.parseInt(name.substring(1))-1);
            when(embeddings.embed(text)).thenReturn(queryVector);
            var query=current.sharedQuery(text,List.of());
            var plan=SourcePlan.fallback(text);
            List<String> gold=json.convertValue(q.get("gold"),new TypeReference<>(){});
            var order=current.ranked((long)id,query,chunks,plan,snapshot).stream()
                    .limit(5).map(hit->Objects.requireNonNull(keys.get(hit.item()))).toList();
            assertEquals(original.get(name),order,name);
            score(before,original.get(name),gold);
            score(after,order,gold);
            verify(embeddings).embed(text);
        }
        verifyNoMoreInteractions(embeddings);
        verifyNoInteractions(llm);
    }

    void score(double[] sums,List<String> order,List<String> gold) {
        for (int k : List.of(3,5)) {
            var top=order.subList(0,Math.min(k,order.size()));
            int offset=k==3?0:3;
            var hits=top.stream().filter(gold::contains).toList();
            sums[offset]+=(double)hits.size()/gold.size();
            if (!hits.isEmpty()) {
                sums[offset+1]+=1.0/(top.indexOf(hits.getFirst())+1);
                sums[offset+2]++;
            }
        }
    }

    String averages(double[] sums) {
        return Arrays.toString(Arrays.stream(sums).map(x->x/20).toArray());
    }
}
