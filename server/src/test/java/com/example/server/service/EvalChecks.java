package com.example.server.service;

import com.example.server.service.VideoLibraryService.*;
import com.example.server.task.*;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import com.sun.net.httpserver.HttpServer;
import org.redisson.api.*;
import org.springframework.data.redis.core.*;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class EvalChecks {
    final PhaseSixTest run;
    EvalChecks(PhaseSixTest run) { this.run=run; }

    @SuppressWarnings("unchecked")
    void duplicates() throws Exception {
        var redis=mock(StringRedisTemplate.class);
        ValueOperations<String,String> ops=mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.setIfAbsent(anyString(),anyString(),any(Duration.class))).thenReturn(true);
        var store=mock(TaskStore.class);
        var mq=mock(RocketMQTemplate.class);
        var quota=mock(RequestQuota.class);
        var task = new TaskStore(null,run.json).create(VideoTask.Kind.ANALYSIS,1,"same","test");
        when(store.live("same")).thenReturn(null,null,task);
        when(store.claimSend(anyString())).thenReturn(true);
        var svc=new TaskQueue(store,redis,mq,mock(TaskEventService.class),"analysis","imports");
        var times=new ArrayList<Long>();
        for(int n=0;n<11;n++) {
            long start=System.nanoTime();
            assertEquals(task.id(),svc.submit(task,null,"test",() -> quota.analysis(1)).id());
            times.add(System.nanoTime()-start);
        }
        verify(quota,times(1)).analysis(1L);
        verify(mq,times(1)).syncSend("analysis",task.envelope());
        run.save("duplicates",Map.of("submitNs",times,"enqueued",1,"quota",1,"mockStores",true));
    }

    void facts() throws Exception {
        for(var row:run.rows("facts")) {
            String name=row[0], claim=row[1], page="https://archive.example/"+name;
            var searches=new AtomicInteger();
            var fetches=new AtomicInteger();
            var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            server.createContext("/",exchange->{
                try(exchange) {
                    var request=run.json.readTree(exchange.getRequestBody());
                    Object data;
                    if(exchange.getRequestURI().getPath().equals("/search")) {
                        searches.incrementAndGet();
                        data=Map.of("results",List.of(Map.of("title","市立声音档案馆公告","url",page,
                                "summary",row[2],"authority",4,"rerank_score",2.7)));
                    } else {
                        fetches.incrementAndGet();
                        assertEquals(page,request.path("url").asText());
                        data=Map.of("content",row[3]);
                    }
                    byte[] bytes=run.json.writeValueAsBytes(data);
                    exchange.sendResponseHeaders(200,bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            server.start();
            var cfg=new FactCheckSettings();
            cfg.cacheSeconds=0;
            cfg.key="fixture";
            cfg.searchUrl="http://127.0.0.1:"+server.getAddress().getPort()+"/search";
            cfg.fetchUrl=cfg.searchUrl.replace("/search","/fetch");
            try(var scope=AgentExecutionBudget.open(30000)) {
                var search=new DeepSeekSearch(cfg,null,run.json);
                try {
                    run.mark(name);
                    var checker=new FactChecker(run.llm,cfg,search,run.json);
                    var budget=run.budget();
                    long t=System.nanoTime();
                    var report=checker.check(1,"这条统计是否准确？",claim,
                            List.of(new FactChecker.Video("E1","本视频",1,0L,claim)),budget);
                    var data=new LinkedHashMap<String,Object>();
                    data.put("ms",(System.nanoTime()-t)/1000000);
                    data.put("report",report);
                    data.put("calls",budget.calls());
                    data.put("search",searches.get());
                    data.put("fetch",fetches.get());
                    data.put("expected",row[4]);
                    data.put("correct",report.findings().size()==1&&report.findings().getFirst().status().equals(row[4]));
                    data.put("citation",report.findings().size()==1&&report.findings().stream().allMatch(f->
                            f.url().equals(page)&&!f.quote().isBlank()&&(row[2]+"\n"+row[3]).contains(f.quote())));
                    run.save(name,data);
                    assertTrue(searches.get()<=1&&fetches.get()<=1);
                } finally { search.close(); }
            } finally { server.stop(0); }
        }
    }
}
