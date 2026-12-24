package com.example.server.service;

import com.example.server.dto.*;
import com.example.server.source.ApprovedSources.Snapshot;
import com.example.server.utils.*;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.nio.file.*;
import java.util.*;
import java.util.stream.*;

import static com.example.server.service.ChunkSettings.Strategy.*;
import static com.example.server.service.VideoEvidenceRetrievalService.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Test-only adapter. Real chunk planner, summarizer, library query and ranking. No Spring or stores. */
@EnabledIfEnvironmentVariable(named="EVAL_PHASE", matches=".+")
class PhaseSixTest {
    final Path dir = Path.of("../evaluation");
    final Path out = dir.resolve("results");
    final ObjectMapper json = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    final AgentTelemetry trace = mock(AgentTelemetry.class);
    final Map<String, List<Double>> vectors = new LinkedHashMap<>();
    DeepSeekUtils llm;
    EmbeddingUtils embedding;
    LibraryReasoning reasoning;
    String model = "BAAI/bge-m3";

    record Question(String id, long video, String text, String answer, List<String> gold, boolean agent) {}
    record Trial(String id, String group, List<String> order, List<Double> scores, long nanos) {}
    record Media(long id, String title, Map<String,SourceEvidence> items, List<VideoChunk> fixed,
                 List<VideoChunk> semantic, Snapshot sources) {}

    void mark(String name) throws Exception { Files.writeString(out.resolve(".task.tmp"), name); }
    void save(String name, Object value) throws Exception {
        Path file = out.resolve(name+".json");
        if (Files.exists(file)) {
            // Compare deterministic output without overwriting live latencies, timestamps and UUIDs.
            JsonNode recorded=json.readTree(file.toFile());
            JsonNode replay=json.readTree(json.writeValueAsBytes(value));
            if(name.startsWith("index-")) {
                assertEquals(recorded.get("chunks"),replay.get("chunks"));
                assertEquals(recorded.at("/report/endsMs"),replay.at("/report/endsMs"));
            } else if(name.startsWith("F")) {
                assertEquals(recorded.at("/report/findings"),replay.at("/report/findings"));
                for(String field:List.of("calls","search","fetch","citation","correct"))
                    assertEquals(recorded.get(field),replay.get(field));
            } else if(name.endsWith("-serial")) {
                assertEquals(recorded.get("points"),replay.get("points"));
            } else if(name.equals("duplicates")) {
                assertEquals(recorded.get("enqueued"),replay.get("enqueued"));
            } else {
                if(replay.has("answer")) {
                    for(String field:List.of("parallelMs","mapMs","responseMs")) {
                        ((com.fasterxml.jackson.databind.node.ObjectNode) recorded).remove(field);
                        ((com.fasterxml.jackson.databind.node.ObjectNode) replay).remove(field);
                    }
                }
                assertEquals(recorded,replay,name);
            }
            return;
        }
        Path tmp = out.resolve(name+".tmp");
        json.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(),value);
        Files.move(tmp,file);
    }
    LibraryBudget budget() { return new LibraryBudget(12,50000,0,24000); }

    @Test void evaluate() throws Exception {
        String phase = System.getenv("EVAL_PHASE");
        String url = "http://127.0.0.1:"+Integer.parseInt(System.getenv("EVAL_PORT"));
        String key = System.getenv("EVAL_TOKEN");
        var pool = new ThreadPoolTaskExecutor();
        pool.setCorePoolSize(3);
        pool.initialize();
        try {
            llm = new DeepSeekUtils(key,url,"deepseek-ai/DeepSeek-V4.1-Flash",false,120,0,0,0,trace,json,pool);
            embedding = new EmbeddingUtils(key,url,model);
            reasoning = new LibraryReasoning(llm,json);
            reasoning.dimensions=5;
            reasoning.points=5;
            reasoning.stuffLength="300～800";
            reasoning.compareLength="800～1500";
            reasoning.stuffTokens=1800;
            reasoning.reduceTokens=3200;
            reasoning.mapTokens=950;
            reasoning.planTokens=320;
            reasoning.criticTokens=480;
            reasoning.maxRounds=2;
            reasoning.evidenceChars=4000;
            var phases=phase.equals("replay")?List.of("baseline","tune","test","agent","compare","fact","serial"):List.of(phase);
            for(String step:phases) {
                vectors.clear();
                execute(step);
            }
        } finally { pool.shutdown(); }
    }

    void execute(String phase) throws Exception {
        switch (phase) {
            case "baseline","tune","test","agent" -> retrieve(phase);
            case "compare","serial" -> new EvalAnswers(this).compare(phase.equals("serial"));
            case "fact" -> {
                var checks=new EvalChecks(this);
                checks.duplicates();
                checks.facts();
            }
            default -> throw new IllegalStateException(phase);
        }
    }

    List<String[]> rows(String file) throws Exception {
        return Files.readAllLines(dir.resolve(file+".txt")).stream().filter(l->!l.isBlank()&&!l.startsWith("#"))
                .map(l->l.split("\\|",-1)).toList();
    }

    void fill(List<String> texts) {
        var missing = texts.stream().distinct().filter(t->!vectors.containsKey(t)).toList();
        for(int i=0;i<missing.size();i+=16) {
            var batch = missing.subList(i,Math.min(i+16,missing.size()));
            var values = embedding.embedBatch(batch);
            for(int j=0;j<batch.size();j++) {
                assertEquals(1024,values.get(j).size());
                vectors.put(batch.get(j),values.get(j));
            }
        }
    }

    Media build(long id, List<String[]> lines) throws Exception {
        var items = new LinkedHashMap<String,SourceEvidence>();
        var segments = new ArrayList<VideoContext.VideoSegment>();
        var online = new ArrayList<SourceEvidence>();
        int comments=0;
        for(var row:lines.subList(1,lines.size())) {
            if(row[0].equals("D")||row[0].equals("C")) {
                String key=row[0].equals("D")?"D":"C"+(++comments);
                var type=key.equals("D")?SourceType.DESCRIPTION:SourceType.COMMENT;
                var item=SourceEvidence.online(id,type,"fixture",key,row[1],null);
                online.add(item);
                items.put(key,item);
            } else {
                int m=segments.size();
                var segment=new VideoContext.VideoSegment(m*60000L,(m+1)*60000L,row[0],List.of(row[1]),List.of());
                segments.add(segment);
                items.put("A"+m,SourceEvidence.video(id,SourceType.ASR,segment));
                items.put("O"+m,SourceEvidence.video(id,SourceType.OCR,segment));
            }
        }
        save("sources-"+id,items);
        var ctx=new VideoContext("fixture-"+id,"",segments);
        var probe=mock(VideoDurationProbe.class);
        when(probe.durationMs(anyString(),anyLong())).thenReturn(segments.size()*60000L);
        var cfg=new ChunkSettings(SEMANTIC,60000,180000,300000,480000,300000,.6,1.5,3600000,10000,16,1024);
        var planner=new SemanticChunkPlanner(cfg,embedding,probe,model);
        var service=new VideoChunkingService(llm,embedding,trace,planner, new AnalysisVersions("ctx", "v2", "test"));
        var builds=new ArrayList<List<VideoChunk>>();
        for(var strategy:List.of(FIXED,SEMANTIC)) {
            String name="index-"+id+"-"+strategy;
            mark(name);
            var b=budget();
            long start=System.nanoTime();
            var result=service.build(id,ctx,b,strategy,Map::of);
            long ms=(System.nanoTime()-start)/1000000;
            assertEquals(strategy,result.report().strategy(),result.report().reason());
            verify(trace,never()).incrementCurrent(eq("summaryFallbacks"),anyLong());
            assertTrue(result.chunks().stream().allMatch(c->c.embedding().size()==1024));
            builds.add(result.chunks());
            byte[] bytes=json.writeValueAsBytes(result.chunks());
            if("replay".equals(System.getenv("EVAL_PHASE")) && !Files.exists(out.resolve("reuse-"+id+"-"+strategy+".json"))) {
                var cache=mock(AgentCheckpointService.class);
                when(cache.loadChunks(id)).thenAnswer(i->List.of(json.readValue(bytes,VideoChunk[].class)));
                var contexts=new LongVideoContextService(trace,cache,service,null,null,null,null);
                var warm=budget();
                long t=System.nanoTime();
                var loaded=contexts.resolveChunks(id,ctx,warm);
                long ns=System.nanoTime()-t;
                assertEquals(result.chunks(),loaded);
                assertEquals(0,warm.calls());
                save("reuse-"+id+"-"+strategy,Map.of("ns",ns,"calls",warm.calls(),"chunks",loaded.size()));
            }
            long readStart=System.nanoTime();
            assertEquals(result.chunks().size(),json.readValue(bytes,VideoChunk[].class).length);
            long readNs=System.nanoTime()-readStart;
            var summary=result.chunks().stream().map(c->Map.of("summary",c.segmentSummary(),"keywords",c.keywords())).toList();
            save(name,Map.of("report",result.report(),"buildMs",ms,"summaryRequests",b.calls(),
                    "deserializeNs",readNs,"chunks",summary));
        }
        mark("metadata-"+id);
        fill(online.stream().map(SourceEvidence::content).toList());
        return new Media(id,lines.getFirst()[1],items,builds.getFirst(),builds.getLast(),
                new Snapshot("fixture:DESCRIPTION,fixture:COMMENT",online));
    }

    static double cos(List<Double> x,List<Double> y) {
        double dot=0,a=0,b=0;
        for(int i=0;i<x.size();i++) {
            dot+=x.get(i)*y.get(i);
            a+=x.get(i)*x.get(i);
            b+=y.get(i)*y.get(i);
        }
        return dot/Math.sqrt(a*b);
    }

    VideoEvidenceRetrievalService service(Media media) {
        var store=mock(QdrantVectorStore.class);
        when(store.enabled()).thenReturn(true);
        when(store.sourceScores(anyLong(),anyString(),anyList())).thenAnswer(call->{
            List<Double> q=call.getArgument(2);
            return media.sources.items().stream().collect(Collectors.toMap(SourceEvidence::evidenceId,
                    e->cos(q,vectors.get(e.content()))));
        });
        var local=mock(EmbeddingUtils.class);
        when(local.embed(anyString())).thenAnswer(i->vectors.get((String)i.getArgument(0)));
        return new VideoEvidenceRetrievalService(llm,local,store,trace);
    }

    // No keyword, metadata prior, source quota or intent filter. A timed item inherits its parent cosine.
    List<Ranked> pure(Media media,Query query) {
        var list=new ArrayList<Ranked>();
        media.fixed.stream().sorted(Comparator.comparingDouble((VideoChunk c)->cos(query.embedding(),c.embedding()))
                .reversed()).limit(3).forEach(c->{
            double score=cos(query.embedding(),c.embedding());
            for(var s:c.rawSegments()) for(var type:List.of(SourceType.ASR,SourceType.OCR))
                list.add(new Ranked(SourceEvidence.video(media.id,type,s),score));
        });
        for(var item:media.sources.items()) list.add(new Ranked(item,cos(query.embedding(),vectors.get(item.content()))));
        list.sort(Comparator.comparingDouble(Ranked::score).reversed());
        return list;
    }

    void retrieve(String phase) throws Exception {
        boolean dev=phase.equals("baseline")||phase.equals("tune");
        var questions=rows("questions").stream().filter(r->r[0].startsWith(dev?"D":"T"))
                .map(r->new Question(r[0],Long.parseLong(r[1]),r[2],r[3],List.of(r[4].split(" ")),r.length==6)).toList();
        assertEquals(20,questions.size());
        var video=new LinkedHashMap<Long,List<String[]>>();
        List<String[]> current=null;
        for(var row:rows("videos")) {
            if(row[0].startsWith("@")) {
                current=new ArrayList<>();
                video.put(Long.parseLong(row[0].substring(1)),current);
            }
            current.add(row);
        }
        mark(dev?"dev-queries":"test-queries");
        fill(questions.stream().map(Question::text).toList());
        List<Trial> results=new ArrayList<>();
        for(long id:questions.stream().map(Question::video).distinct().toList()) {
            var media=build(id,video.get(id));
            var retrieval=service(media);
            var keys=new HashMap<SourceEvidence,String>();
            media.items.forEach((k,v)->keys.put(v,k));
            for(var q:questions) {
                if(q.video!=id) continue;
                if(phase.equals("agent")&&!q.agent) continue;
                assertTrue(media.items.keySet().containsAll(q.gold));
                var plan=SourcePlan.fallback(q.text);
                var query=retrieval.sharedQuery(q.text,List.of());
                assertEquals(1024,query.embedding().size());
                var groups=switch(phase) {
                    case "tune" -> List.of("B2","C2");
                    case "test" -> List.of("A","B","C","B2","C2");
                    case "agent" -> List.of("C","C2");
                    default -> List.of("A","B","C");
                };
                for(String group:groups) {
                    retrieval.libraryQueryBigrams=group.endsWith("2");
                    var input=retrieval.sharedQuery(q.text,List.of());
                    retrieval.libraryQueryBigrams=false;
                    long start=System.nanoTime();
                    var hits=group.equals("A")?pure(media,query):retrieval.ranked(id,input,
                            group.startsWith("B")?media.fixed:media.semantic,plan,media.sources);
                    long nanos=System.nanoTime()-start;
                    var order=hits.stream().limit(5).map(h->Objects.requireNonNull(keys.get(h.item()))).toList();
                    if(phase.equals("agent")) new EvalAnswers(this).answer(q,media,group,hits,nanos);
                    results.add(new Trial(q.id,group,order,hits.stream().limit(5).map(Ranked::score).toList(),nanos));
                }
            }
        }
        Path previous=out.resolve(phase+".json");
        if(Files.exists(previous)) {
            var recorded=json.readValue(previous.toFile(),Trial[].class);
            assertEquals(results.size(),recorded.length);
            for(int i=0;i<recorded.length;i++) {
                var trial=results.get(i);
                assertEquals(recorded[i],new Trial(trial.id,trial.group,trial.order,trial.scores,recorded[i].nanos));
            }
        } else save(phase,results);
    }
}
