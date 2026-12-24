package com.example.server.service;

import com.example.server.dto.SourceEvidence;
import com.example.server.service.LibraryReasoning.*;
import com.example.server.service.PhaseSixTest.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

class EvalAnswers {
    final PhaseSixTest run;
    EvalAnswers(PhaseSixTest run) { this.run=run; }

    record Grade(List<Integer> scores, String reason, List<Object> covered, Integer attributed,
                 Integer claims, Boolean common, Boolean conflict) {}
    record Output(Answer answer, String error, int calls, long responseMs, List<Long> mapMs,
                  long parallelMs, List<Point> extracted) {}

    void answer(Question q, Media media, String group, List<VideoEvidenceRetrievalService.Ranked> hits,
                long rankNanos) throws Exception {
        String name=q.id()+"-"+group;
        var evidence=new ArrayList<Evidence>();
        for(var hit:hits.stream().limit(5).toList())
            evidence.add(new Evidence("V1E"+(evidence.size()+1),"视频1",media.title(),hit.item(),hit.score()));
        run.mark(name);
        var b=run.budget();
        long start=System.nanoTime()-rankNanos;
        Answer answer=null;
        String error="";
        try {
            answer=run.reasoning.answer(q.text(),new Plan(List.of()),List.of(),evidence,List.of(),b,s->{},()->{});
        } catch(IllegalStateException ex) { error=ex.getMessage(); }
        var result=new Output(answer,error,b.calls(),elapsed(start),List.of(),0,List.of());
        run.save(name,result);
        judge(name,q.text(),q.answer(),q.gold().stream().map(media.items()::get).toList(),result,false);
    }

    void judge(String name,String question,Object gold,List<SourceEvidence> sources,Output output,boolean multi)
            throws Exception {
        if(output.answer()==null) return;
        run.mark(name+"-judge");
        var answer=output.answer();
        var citations=answer.evidence().stream().map(e->Map.of("ref",e.ref(),"video",e.video(),"original",e.original())).toList();
        String input=run.json.writeValueAsString(Map.of("question",question,"reference",gold,
                "goldEvidence",sources,"sections",answer.sections(),"citations",citations));
        String extra=multi?"""
                reference 依次为视频1、2、3核心要点和共同、冲突标准。mediaId 45、46、47分别对应视频1、2、3。
                covered 逐视频判断核心要点是否完整覆盖且归属正确，返回三个0或1。
                claims 为回答中明确归属视频的原子主张数，attributed 为其中被对应视频证据支持的数量。
                common 和 conflict 分别表示是否正确识别标准中的共同判断和冲突判断，缺失或编造均为false。
                """:"单视频时额外字段 covered=[]，claims=0，attributed=0，common=false，conflict=false。";
        var grade=run.llm.libraryChat("EVAL_JUDGE","""
                Critic：独立评估回答，依据人工标准答案、原始证据和每段实际引用，不因长短偏好某回答。
                对照问题逐项审查必要条件、数值和主体。四个整数依次为准确性、相关性、完整性、证据忠实度。
                5完全满足，4轻微瑕疵，3部分正确或缺重要信息，2重大错误，1完全错误或未作答。
                拒答即使忠实也不能视为准确完整。关键结论未被其引用支持时忠实度至多3。理由必须给出具体证据和缺漏。
                %s
                仅输出 JSON {"scores":[1,1,1,1],"reason":"依据","covered":[],"claims":0,"attributed":0,"common":false,"conflict":false}
                VideoContext：%s
                """.formatted(extra,input),850,run.budget(),Grade.class);
        assertEquals(4,grade.scores.size());
        assertTrue(grade.scores.stream().allMatch(i->i>=1&&i<=5));
        if(multi) {
            assertEquals(3,grade.covered.size());
            assertTrue(grade.covered.stream().allMatch(i->Integer.valueOf(0).equals(i)||Integer.valueOf(1).equals(i)));
            assertTrue(grade.attributed>=0&&grade.attributed<=grade.claims);
        }
        run.save(name+"-judge",grade);
    }

    long elapsed(long start) { return (System.nanoTime()-start)/1000000; }
    void compare(boolean serial) throws Exception {
        var sources=List.of(run.json.readValue(run.dir.resolve("library.json").toFile(),SourceEvidence[].class));
        var all=new ArrayList<List<Evidence>>();
        for(int i=0;i<3;i++) {
            List<Evidence> video=new ArrayList<>();
            for(var s:sources) if(s.mediaId()==45+i)
                video.add(new Evidence("V"+(i+1)+"E"+(video.size()+1),"视频"+(i+1),"",s,1));
            assertEquals(2,video.size());
            all.add(video);
        }
        for(var row:run.rows("comparison")) for(boolean map:List.of(false,true)) {
            if(serial&&!map) continue;
            String name=row[0]+(map?"-map":"-stuff"), q=row[1];
            run.mark(name);
            long start=System.nanoTime();
            var b=run.budget();
            var timings=new ArrayList<Long>();
            var points=new ArrayList<Point>();
            var evidence=new ArrayList<Evidence>();
            long parallel=0;
            Answer answer=null;
            String error="";
            try {
                var plan=map?run.reasoning.plan(q,b):new Plan(List.of());
                if(serial) {
                    run.mark(row[0]+"-serial");
                    long serialStart=System.nanoTime();
                    for(var video:all) {
                        long t=System.nanoTime();
                        points.addAll(run.reasoning.extract(q,plan,video,b));
                        timings.add(elapsed(t));
                    }
                    run.save(row[0]+"-serial",Map.of("ms",elapsed(serialStart),"times",timings,"points",points));
                    continue;
                }
                if(map) {
                    run.mark(name+"-extract");
                    long mapsStart=System.nanoTime();
                    record Part(List<Point> points,long ms){}
                    try(var pool=Executors.newFixedThreadPool(3)){
                        var work=all.stream().map(video->pool.submit(()->{
                            long t=System.nanoTime();
                            return new Part(run.reasoning.extract(q,plan,video,b),elapsed(t));
                        })).toList();
                        for(var task:work) {
                            var p=task.get();
                            points.addAll(p.points);
                            timings.add(p.ms);
                        }
                    }
                    parallel=elapsed(mapsStart);
                    run.mark(name+"-reduce");
                }
                for(var video:all) for(var e:video)
                    if(!map||points.stream().anyMatch(p->p.ref().equals(e.ref()))) evidence.add(e);
                if(evidence.isEmpty()) throw new IllegalStateException("无有效观点");
                answer=run.reasoning.answer(q,plan,points,evidence,List.of(),b,s->{},()->{});
            } catch(IllegalStateException | ExecutionException ex) { error=ex.getMessage(); }
            var result=new Output(answer,error,b.calls(),elapsed(start),timings,parallel,points);
            run.save(name,result);
            judge(name,q,Arrays.asList(row).subList(2,7),sources,result,true);
        }
    }
}
