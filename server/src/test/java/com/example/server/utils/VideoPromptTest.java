package com.example.server.utils;

import com.example.server.dto.VideoContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class VideoPromptTest {
    @Test
    void textPromptsKeepEvidenceButStorageAndPlaybackKeepUrls() throws Exception {
        var shared = new ObjectMapper();
        var prompt = DeepSeekUtils.promptMapper(shared);
        var segment = new VideoContext.VideoSegment(310000, 320000, "语音", List.of("字幕"), List.of("frame-url"));
        var context = new VideoContext("video-url", "目标", List.of(segment));
        var tree = prompt.readTree(prompt.writeValueAsString(context));
        assertFalse(tree.has("source"));
        assertEquals("目标", tree.get("userGoal").asText());
        var data = tree.at("/segments/0");
        assertFalse(data.has("evidenceFrames"));
        assertEquals(310000, data.get("startMs").asLong());
        assertEquals(320000, data.get("endMs").asLong());
        assertEquals("语音", data.get("transcript").asText());
        assertEquals("字幕", data.at("/ocrTexts/0").asText());
        assertEquals(tree.get("segments"), prompt.readTree(prompt.writeValueAsString(context.segments())));
        assertEquals(context, shared.readValue(shared.writeValueAsString(context), VideoContext.class));
    }
}
