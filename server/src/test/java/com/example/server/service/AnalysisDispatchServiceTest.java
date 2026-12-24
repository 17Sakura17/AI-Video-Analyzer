package com.example.server.service;

import com.example.server.dto.*;
import com.example.server.entity.MediaFile;
import com.example.server.utils.AnalysisTaskKeys;
import com.example.server.source.ApprovedSources;
import com.example.server.task.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AnalysisDispatchServiceTest {
    @Test void signedInputSeparatesDifferentOwnersGoalsSnapshotsAndBoundMedia() {
        var media = mock(MediaService.class);
        var approved = mock(ApprovedSources.class);
        var dispatch = new AnalysisDispatchService(new TaskStore(null,new ObjectMapper()), null,null, media, approved, null, new AnalysisVersions("ctx", "v2", "test"));
        when(media.requireOwnedMedia(anyLong(),anyLong())).thenAnswer(i -> {
            MediaFile file = new MediaFile();
            file.setId(i.getArgument(0));
            file.setContentHash("a".repeat(32));
            file.setStatus("COMPLETED");
            return file;
        });
        when(approved.version(anyLong(),any())).thenReturn("");
        String key = dispatch.key(1, request(7,"goal"));
        assertEquals(key,dispatch.key(1,request(7," goal ")));
        assertNotEquals(key,dispatch.key(1,request(8,"goal")));
        assertNotEquals(key,dispatch.key(2,request(7,"goal")));
        assertNotEquals(key,dispatch.key(1,request(7,"second")));
        when(approved.version(anyLong(),any())).thenReturn("7:YOUTUBE:abc:1:COMMENT");
        assertNotEquals(key,dispatch.key(1,request(7,"goal")));
    }

    @Test void newSubmissionsSkipOldAnswersButHistoricalReadsStillCheckCurrentAuthorization() {
        var store = new TaskStore(null, new ObjectMapper());
        var media = mock(MediaService.class);
        var file = new MediaFile();
        file.setId(7L);
        file.setStatus("COMPLETED");
        file.setContentHash("a".repeat(32));
        when(media.requireOwnedMedia(7L,1L)).thenReturn(file);
        var approved = mock(ApprovedSources.class);
        when(approved.version(eq(7L), any())).thenReturn("");
        var dispatch = new AnalysisDispatchService(store, null,null,media,approved,null,new AnalysisVersions("ctx","idx","old"));
        var request = request(7,"goal");
        String oldKey = AnalysisTaskKeys.goalDigest(store.encode(List.of("old",1L,7L,file.getContentHash(),"","goal","")));
        assertNotEquals(oldKey, dispatch.key(1L, request));
        var old = new VideoTask("history",oldKey,VideoTask.Kind.ANALYSIS,1L,store.encode(request),
                TaskEvent.of(TaskStatus.completed("saved"),TaskStage.COMPLETED),"saved",1,1);
        assertEquals(request,dispatch.validate(old));
        assertThrows(TaskRunner.Rejected.class, () -> dispatch.validate(store.create(VideoTask.Kind.ANALYSIS,1L,oldKey,request)));
        when(approved.version(eq(7L), any())).thenReturn("changed");
        assertThrows(TaskRunner.Rejected.class, () -> dispatch.validate(old));
    }

    private AnalysisDispatchService.Request request(long id, String goal) {
        return new AnalysisDispatchService.Request(null,new VideoLibraryService.Question(List.of(id), goal),null);
    }
}
