package com.example.server.source;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class YouTubeScopeTest {
    private final String video = "Abcd0123_-Z";
    private final YouTubeScope scope = new YouTubeScope("18:" + video + ":100:200:DOWNLOAD+DESCRIPTION");

    @Test
    void narrowsDownloadAndNeverReplacesApproval() {
        assertFalse(scope.mayDownload(false, 18, video, 110));
        assertTrue(scope.mayDownload(true, 18, video, 110));
        assertFalse(scope.mayDownload(true, 19, video, 110));
        assertFalse(scope.mayDownload(true, 18, "abcd0123_-Z", 110));
        assertFalse(scope.mayDownload(true, 18, video, 200));
    }

    @Test
    void authorizesOnlyExplicitSourceDuringWindow() {
        assertTrue(scope.allows(18, video, "DESCRIPTION", 100, 199));
        assertFalse(scope.allows(18, video, "COMMENT", 100, 199));
        assertFalse(scope.allows(18, video, "DESCRIPTION", 99, 199));
        assertFalse(scope.allows(18, video, "DESCRIPTION", 103, 200));
        assertFalse(scope.allows(18, video, "DESCRIPTION", 122, 121));
        assertFalse(scope.allows(19, video, "DESCRIPTION", 102, 110));
        assertFalse(new YouTubeScope("").allows(18, video, "COMMENT", 100, 101));
    }

    @Test
    void rejectsMisconfiguration() {
        assertThrows(IllegalArgumentException.class, () -> new YouTubeScope("18:*:100:200:COMMENT"));
        assertThrows(IllegalArgumentException.class, () -> new YouTubeScope("18:" + video + ":100:100:COMMENT"));
        assertThrows(IllegalArgumentException.class, () -> new YouTubeScope("18:" + video + ":100:200:ALL"));
    }
}
