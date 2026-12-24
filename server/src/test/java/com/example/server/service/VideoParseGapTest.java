package com.example.server.service;

import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoContext.ParseGap;
import com.example.server.dto.VideoContext.VideoSegment;
import com.example.server.utils.AliyunAsrUtils;
import com.example.server.utils.OcrUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static com.example.server.dto.SourceType.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class VideoParseGapTest {
    private final AgentTelemetry telemetry = mock(AgentTelemetry.class);

    @Test void speechFailureHasAnIntervalButSilenceDoesNot() {
        var asr = mock(AliyunAsrUtils.class);
        when(asr.audioToText(anyString())).thenReturn("有效语音").thenThrow(new IllegalStateException()).thenReturn(" ");
        var gaps = new ArrayList<ParseGap>();
        var parsed = new SegmentedTranscriptionService(asr, telemetry).transcribeFiles(
                List.of(Path.of("one"), Path.of("two"), Path.of("three")), "trace", gaps);
        assertEquals(1, parsed.size());
        assertEquals(List.of(new ParseGap(ASR, 60_000, 120_000)), gaps);
    }

    @Test void blankFrameIsValidButRecognitionFailureHasATimestamp() {
        var ocr = mock(OcrUtils.class);
        when(ocr.recognize(any())).thenReturn("").thenThrow(new IllegalStateException());
        var parser = new VideoContextService(null, ocr, null, null, null, telemetry);
        var gaps = new ArrayList<ParseGap>();
        assertEquals("", parser.recognizeText(Path.of("blank"), 0, "trace", gaps));
        assertNull(parser.recognizeText(Path.of("failed"), 35_000, "trace", gaps));
        assertEquals(List.of(new ParseGap(OCR, 35_000, 35_000)), gaps);
    }

    @Test void gapsSurviveSupplementAndSerializationAndOnlyRequestedSourcesAreShown() throws Exception {
        var previous = new VideoContext("file", "", List.of(new VideoSegment(0, 60_000, "语音", null, null)),
                List.of(), "", List.of(new ParseGap(ASR, 60_000, 120_000)));
        var added = new VideoContext("file", "", List.of(new VideoSegment(0, 60_000, "", List.of("画面"), null)),
                List.of(), "", List.of(new ParseGap(OCR, 35_000, 35_000)));
        var combined = AiService.combine(previous, added);
        var json = new ObjectMapper();
        var reloaded = json.readValue(json.writeValueAsBytes(combined), VideoContext.class).withGoal("换个问题");
        assertEquals(2, reloaded.gaps().size());
        assertTrue(reloaded.warnings(Set.of(ASR)).getFirst().contains("01:00–02:00"));
        assertTrue(reloaded.warnings(Set.of(OCR)).getFirst().contains("00:35"));
        assertTrue(reloaded.warnings(Set.of(COMMENT)).isEmpty());
        assertTrue(json.readValue("{\"source\":\"legacy\"}", VideoContext.class).gaps().isEmpty());
    }
}
