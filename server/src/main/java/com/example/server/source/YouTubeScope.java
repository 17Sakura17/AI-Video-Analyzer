package com.example.server.source;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Server-side record of prior approvals, scoped to one owner, video and time window.
 * The download master switch remains mandatory. New snapshots require an explicit scope. */
@Component
public final class YouTubeScope {
    private record Grant(long owner, String video, long from, long until, Set<String> actions) {}
    private final List<Grant> grants = new ArrayList<>();

    public YouTubeScope(@Value("${youtube.approved-scopes:}") String input) {
        if (input.isBlank()) return;
        for (String row : input.split(",", -1)) {
            String[] fields = row.trim().split(":", -1);
            if (fields.length != 5 || !fields[1].matches("[a-zA-Z0-9_-]{11}"))
                throw new IllegalArgumentException("无效的 YouTube 授权范围");
            Grant grant = new Grant(Long.parseLong(fields[0]), fields[1], Long.parseLong(fields[2]),
                    Long.parseLong(fields[3]), Set.of(fields[4].split("[+]", -1)));
            if (grant.owner <= 0 || grant.from <= 0 || grant.until <= grant.from
                    || !Set.of("DOWNLOAD", "TITLE", "DESCRIPTION", "COMMENT").containsAll(grant.actions))
                throw new IllegalArgumentException("无效的 YouTube 授权时间或操作");
            grants.add(grant);
        }
    }

    public boolean configured() { return !grants.isEmpty(); }

    public boolean allows(long owner, String video, String action, long snapshot, long now) {
        return grants.stream().anyMatch(g -> g.owner == owner && g.video.equals(video)
                && g.actions.contains(action) && g.from <= snapshot && snapshot <= now && now < g.until);
    }

    public boolean mayDownload(boolean approved, long owner, String video, long now) {
        return approved && (!configured() || allows(owner, video, "DOWNLOAD", now, now));
    }
}
