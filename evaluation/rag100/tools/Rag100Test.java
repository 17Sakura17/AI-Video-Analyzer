package com.example.server.service;

import com.example.server.dto.*;
import com.example.server.dto.VideoContext.VideoSegment;
import com.example.server.source.ApprovedSources.Snapshot;
import com.example.server.utils.*;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.stream.*;
import static com.example.server.service.ChunkSettings.Strategy.*;
import static com.example.server.service.VideoEvidenceRetrievalService.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Read-only benchmark adapter for the project test classpath. No remote calls. */
@EnabledIfEnvironmentVariable(named="RAG100_ROOT",matches=".+")
class Rag100Test {
    final Path root=Path.of(System.getenv("RAG100_ROOT"));
    final Path data=root.resolve("data");
    final String step=System.getenv().getOrDefault("RAG100_PHASE","score");
    final ObjectMapper j=new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    final PhaseSixTest old=new PhaseSixTest();
    final Map<String,List<Double>> vectors=old.vectors;
    final Set<String> chunkInputs=new LinkedHashSet<>();
    final Map<String,List<Integer>> cuts=new TreeMap<>();
    final List<Map<String,Object>> trials=new ArrayList<>();
    final List<Map<String,Object>> builds=new ArrayList<>();
    final boolean planning=step.equals("plan"), indexing=step.equals("index");
    final JsonNode summaries=read("summaries");
    final JsonNode questions=read("questions");
    JsonNode read(String file) {
        try {
            Path p=data.resolve(file+".json");
            if (Files.notExists(p) && (planning || indexing)) return j.createObjectNode();
            return j.readTree(p.toFile());
        } catch(Exception e) { throw new IllegalStateException(e); }
    }
    void save(String name,Object obj)throws Exception{
        var file=root.resolve(name+".json").toFile();
        if(file.exists()&&!name.startsWith("results/"))assertEquals(j.readTree(file),j.readTree(j.writeValueAsBytes(obj)));
        else j.writerWithDefaultPrettyPrinter().writeValue(file,obj);
    }
    List<Double> vector(String text) {
        return vectors.computeIfAbsent(text,x->{
            try{
                String id=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(x.getBytes(StandardCharsets.UTF_8)));
                var bb=ByteBuffer.wrap(Files.readAllBytes(data.resolve("vectors/"+id+".bin"))).order(ByteOrder.LITTLE_ENDIAN);
                assertEquals(4096,bb.remaining());
                var v=new ArrayList<Double>(1024);
                double ss=0;
                while(bb.hasRemaining()){double a=bb.getFloat();ss+=a*a;v.add(a);}
                assertEquals(1.,ss,1e-5);
                return v;
            }catch(Exception e){throw new IllegalArgumentException("missing embedding: "+x,e);}
        });
    }
    private void media(JsonNode v)throws Exception {
        long id=v.path("id").asLong();
        var segs=new ArrayList<VideoSegment>();
        var items=new LinkedHashMap<String,SourceEvidence>();
        for(JsonNode s:v.path("segments")) {
            int m=s.path("minute").asInt();assertEquals(segs.size(),m);
            var seg=new VideoSegment(m*60000L,(m+1)*60000L,s.path("asr").asText(),List.of(s.path("ocr").asText()),List.of());
            segs.add(seg);
            items.put("A"+m,SourceEvidence.video(id,SourceType.ASR,seg));
            items.put("O"+m,SourceEvidence.video(id,SourceType.OCR,seg));
        }
        assertEquals(30,segs.size());
        items.put("T",SourceEvidence.online(id,SourceType.TITLE,"fixture","T",v.path("title").asText(),null));
        items.put("D",SourceEvidence.online(id,SourceType.DESCRIPTION,"fixture","D",v.path("description").asText(),null));
        int count=0;
        for(var line:v.path("comments")){
            String k="C"+(++count);
            items.put(k,SourceEvidence.online(id,SourceType.COMMENT,"fixture",k,line.asText(),null));
        }
        assertEquals(70,items.size());
        var online=items.values().stream().filter(e->!e.sourceType().timed()).toList();
        var ctx=new VideoContext("test-"+id,"",segs);
        var cfg=new ChunkSettings(SEMANTIC,60000,180000,300000,480000,300000,.6,1.5,3600000,10000,16,1024);
        var probe=mock(VideoDurationProbe.class);
        when(probe.durationMs(anyString(),anyLong())).thenReturn(1800000L);
        var emb=mock(EmbeddingUtils.class);
        when(emb.embedBatch(anyList(),any())).thenAnswer(a->a.<List<String>>getArgument(0).stream().map(this::vector).toList());
        when(emb.embed(anyString())).thenAnswer(a->{
            String txt=a.getArgument(0);
            chunkInputs.add(txt);
            return indexing ? List.of() : vector(txt);
        });
        var planner=new SemanticChunkPlanner(cfg,emb,probe,"BAAI/bge-m3");
        var llm=mock(DeepSeekUtils.class);
        when(llm.summarizeChunk(anyList(),any(LibraryBudget.class))).thenAnswer(a->{
            List<VideoSegment> ss=a.getArgument(0);
            String k=id+"-"+ss.getFirst().startMs()/60000+"-"+ss.getLast().endMs()/60000;
            assertTrue(summaries.has(k),k);
            return j.treeToValue(summaries.get(k),VideoChunk.ChunkSummary.class);
        });
        var service=new VideoChunkingService(llm,emb,old.trace,planner,new AnalysisVersions("ctx","v2","bench"));
        var built=new ArrayList<List<VideoChunk>>();
        for(var strat:List.of(FIXED,SEMANTIC)){
            String key=id+"-"+strat;
            var plan=planner.plan(ctx,strat,Map::of);
            assertEquals(strat,plan.strategy(),plan.reason());
            assertTrue(plan.ends().size()>3);
            cuts.put(key,plan.ends().stream().map(t->(int)(t/60000)).toList());
            if(planning) continue;
            var b=service.build(id,ctx,old.budget(),strat,Map::of);
            assertEquals(plan.ends(),b.report().endsMs());
            assertEquals(strat,b.report().strategy());
            built.add(b.chunks());
            int i=0;
            for(VideoChunk c:b.chunks()){
                if(!indexing) assertEquals(1024,c.embedding().size());
                var row=new LinkedHashMap<String,Object>();
                row.put("video",id);row.put("strategy",strat.name());row.put("start",c.startMs()/60000);
                row.put("end",c.endMs()/60000);row.put("type",i++<3?"prepared":"extractive");
                row.put("summary",c.segmentSummary());row.put("keywords",c.keywords());builds.add(row);
            }
        }
        if(planning)return;
        verify(llm,times(6)).summarizeChunk(anyList(),any(LibraryBudget.class));
        verify(old.trace,never()).incrementCurrent(eq("summaryFallbacks"),anyLong());
        verify(old.trace,never()).incrementCurrent(eq("embeddingFallbacks"),anyLong());
        if(indexing)return;
        items.values().forEach(e->vector(e.content()));
        var media=new PhaseSixTest.Media(id,v.path("title").asText(),items,built.get(0),built.get(1),
                new Snapshot("fixture:TITLE,fixture:DESCRIPTION,fixture:COMMENT",online));
        evaluate(media);
    }
    @Test void run()throws Exception{
        assertTrue(Set.of("plan","index","score").contains(step));
        var all=read("videos");assertEquals(20,all.size());
        for(JsonNode v:all) media(v);
        save("data/boundaries",cuts);
        if(planning)return;
        save("data/chunks",builds);
        save("data/chunk_inputs",new ArrayList<>(chunkInputs));
        if(indexing)return;
        assertEquals(100,questions.size());assertEquals(600,trials.size());
        save("results/run",trials);
    }
// For diagnostics only. Use the project's private scorer with the same empty
    // remote-score map as its in-memory path. Never feed these ranks to ranked().
    List<String> topChunks(List<VideoChunk> chunks, VideoEvidenceRetrievalService r, Query q,
                           SourcePlan plan,boolean pure) throws Exception {
        if(!pure&&!plan.video()) return List.of();
        var score=VideoEvidenceRetrievalService.class.getDeclaredMethod("score",
                VideoRetrievalIntent.class,List.class,Map.class,VideoChunk.class,SourcePlan.class);
        score.setAccessible(true);
        var scores=new LinkedHashMap<VideoChunk,Double>();
        for(var c:chunks) {
            double value=pure?PhaseSixTest.cos(q.embedding(),c.embedding()):
                   (Double)score.invoke(r,q.intent(),q.embedding(),Map.of(),c,plan);
            scores.put(c,value);
        }
        return scores.entrySet().stream().sorted(Map.Entry.<VideoChunk,Double>comparingByValue().reversed())
            .limit(3).map(e->e.getKey().startMs()/60000+"-"+e.getKey().endMs()/60000).toList();
    }
    List<Ranked> evidenceBaseline(PhaseSixTest.Media media, Query q, SourcePlan plan) {
        // Exact dense retrieval of the individual evidence texts, no source weights or quotas.
        return media.items().values().stream().filter(x->plan.sources().contains(x.sourceType()))
                .map(x->new Ranked(x,cosine(q.embedding(),vector(x.content()))))
                .sorted(Comparator.comparingDouble(Ranked::score).reversed()).limit(5).toList();
    }
    void evaluate(PhaseSixTest.Media m) throws Exception {
        var r=old.service(m);
        var keys=new HashMap<SourceEvidence,String>();
        m.items().forEach((k,v)->keys.put(v,k));
        long count=0;
        for(var question:questions){
            if(question.get("video").asLong()!=m.id()) continue;
            ++count;
            String text=question.get("text").asText();
            vector(text);
            SourcePlan plan=SourcePlan.fallback(text);
            for(String group:List.of("A","B","C","B2","C2","V")){
                boolean pure=group.equals("A"), evidence=group.equals("V");
                r.libraryQueryBigrams=group.endsWith("2");
                Query input=r.sharedQuery(text,List.of());
                assertEquals(vector(text),input.embedding());
                r.libraryQueryBigrams=false;
                List<VideoChunk> chunks=group.startsWith("C")?m.semantic():m.fixed();
                List<Ranked> hits;
                if(pure) hits=old.pure(m,input);
                else if(evidence) hits=evidenceBaseline(m,input,plan);
                else hits=r.ranked(m.id(),input,chunks,plan,m.sources());
                var order=hits.stream().limit(5).map(h->Objects.requireNonNull(keys.get(h.item()))).toList();
                assertEquals(order.size(),new HashSet<>(order).size());
                assertFalse(order.isEmpty());
                var ranges=evidence?List.<String>of():topChunks(chunks,r,input,plan,pure);
                for(String key:order) if(!evidence && m.items().get(key).sourceType().timed()){
                    int t=Integer.parseInt(key.substring(1));
                    assertTrue(ranges.stream().anyMatch(s->{
                        String[] ab=s.split("-");
                        return Integer.parseInt(ab[0])<=t && t<Integer.parseInt(ab[1]);
                    }));
                }
                var out=new LinkedHashMap<String,Object>();
                out.put("id",question.path("id").asText());out.put("video",m.id());out.put("group",group);
                out.put("sources",pure?EnumSet.allOf(SourceType.class):plan.sources());
                out.put("chunks",ranges);out.put("order",order);
                out.put("scores",hits.stream().limit(5).map(Ranked::score).toList());
                trials.add(out);
            }
        }
        assertEquals(5,count);
    }
}
