package com.example.server.service;

import com.example.server.utils.AnalysisTaskKeys;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Fingerprint only inputs that affect reusable artifacts. Credentials never enter these keys. */
@Component
public record AnalysisVersions(String context, String index, String previousTask) {
    // 只更新路由与最终答案的版本，旧版的转写和分块仍可复用。
    public String task() { return "answer-v2:" + previousTask; }

    @Autowired
    public AnalysisVersions(ChunkSettings settings, @Value("${ai.asr.model}") String speech,
                            @Value("${ai.embedding.model}") String embedding, @Value("${ai.deepseek.model}") String model) {
        this(digest("context-v2", speech), digest("chunks-v3", settings, embedding, model).substring(0, 16),
                digest(AnalysisTaskKeys.VERSION, speech, settings, embedding, model));
    }

    private static String digest(Object... parts) {
        return AnalysisTaskKeys.goalDigest(java.util.Arrays.toString(parts));
    }
}
