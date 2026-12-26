package com.example.server.utils;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class YtDlpUtilsTest {
    private final String url = "https://www.youtube.com/watch?v=Abcd0123_-Z";

    @Test
    void youtubeEnablesNodeOnPathOrAtExplicitLocation() {
        for (String node : new String[]{"", "C:/Program Files/nodejs/node.exe"}) {
            var tool = new YtDlpUtils("yt-dlp", "tools/bin", "", "", node, "http://127.0.0.1:7890", null);
            var args = tool.downloadCommand(url, Path.of("test.mp4"));
            assertEquals(node.isEmpty() ? "node" : "node:" + node, args.get(args.indexOf("--js-runtimes") + 1));
            assertEquals("tools/bin", args.get(args.indexOf("--ffmpeg-location") + 1));
            assertEquals("http://127.0.0.1:7890", args.get(args.indexOf("--proxy") + 1));
            assertTrue(args.containsAll(java.util.List.of("--no-playlist", "--continue", "--part",
                    "--no-plugin-dirs", "--abort-on-unavailable-fragments", "m3u8,dash:native")));
            assertFalse(args.contains("--force-overwrites"));
            assertEquals(url, args.getLast());
            assertFalse(args.get(args.indexOf("-f") + 1).contains("vcodec^=?avc1"));
        }
    }

    @Test
    void otherPlatformsKeepOriginalArgumentsAndLoopbackIsRejected() {
        var tool = new YtDlpUtils("yt-dlp", "", "cookies.txt", "chrome", "", "http://127.0.0.1:7890", null);
        var args = tool.downloadCommand("https://vimeo.com/123", Path.of("test.mp4"));
        assertTrue(args.get(args.indexOf("-f") + 1).endsWith("/b[vcodec^=?avc1][ext=mp4]"));
        assertFalse(args.contains("--js-runtimes"));
        assertFalse(args.contains("--proxy"));
        assertTrue(args.contains("--cookies"));
        assertFalse(args.contains("--cookies-from-browser"));
        assertThrows(IllegalArgumentException.class, () -> tool.downloadVideo("http://127.0.0.1/test.mp4", null));
    }
}
