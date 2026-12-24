package com.example.server.source;

import com.example.server.dto.SourceEvidence;
import com.example.server.dto.SourceType;
import com.example.server.service.QdrantVectorStore;
import com.example.server.service.SourcePlan;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.*;

/** Server-only grants for both embedding and model analysis. Download approval is independent. */
@Service
public class ApprovedSources {
    private final JdbcTemplate db;
    private final QdrantVectorStore vectors;
    private final YouTubeScope scope;
    private final Set<String> grants = new HashSet<>();
    private final Set<SourceType> globalTypes;
    @Value("${bilibili.processing-approved:false}")
    private boolean bilibiliProcessing;

    @Autowired
    public ApprovedSources(JdbcTemplate db, QdrantVectorStore vectors, YouTubeScope scope,
                           @Value("${rag.approved-snapshots:}") String approved,
                           @Value("${rag.approved-sources:}") String approvedTypes) {
        this.scope = scope;
        this.db = db;
        this.vectors = vectors;
        for (String item : approved.split(",")) {
            if (item.isBlank()) continue;
            if (!item.trim().matches("[0-9]+:[A-Z_]+:[A-Za-z0-9_-]+:[0-9]+:(TITLE|DESCRIPTION|COMMENT)"))
                throw new IllegalArgumentException("无效的来源快照授权配置");
            grants.add(item.trim());
        }
        this.globalTypes = parseGlobalTypes(approvedTypes);
    }

    /** Backward-compatible constructor without the deployment-wide source-type policy. */
    public ApprovedSources(JdbcTemplate db, QdrantVectorStore vectors, YouTubeScope scope, String approved) {
        this(db, vectors, scope, approved, "");
    }

    private static Set<SourceType> parseGlobalTypes(String input) {
        EnumSet<SourceType> types = EnumSet.noneOf(SourceType.class);
        if (input == null) return types;
        for (String raw : input.split(",")) {
            String value = raw.trim();
            if (value.isEmpty()) continue;
            SourceType type;
            try {
                type = SourceType.valueOf(value.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("无效的来源类型授权配置: " + value);
            }
            if (type.timed()) throw new IllegalArgumentException("RAG_APPROVED_SOURCES 仅支持 TITLE、DESCRIPTION、COMMENT");
            types.add(type);
        }
        return types;
    }

    public record Snapshot(String version, List<SourceEvidence> items) {}
    public record Changed(long mediaId) {}

    public String version(Long id, SourcePlan plan) {
        if (id == null || !plan.online() || !hasPotentialGrant(id)) return "";
        long now = System.currentTimeMillis();
        return db.query("""
                SELECT s.platform,s.platform_video_id,s.fetched_at_ms,m.user_id,m.status,
                       EXISTS(SELECT 1 FROM online_video_comments c WHERE c.media_id=s.media_id) AS has_comments
                FROM online_video_sources s
                JOIN media_files m ON s.media_id=m.id
                WHERE s.media_id=? AND s.status='OK' AND s.fetched_at_ms>?
                """, rs -> {
            if (!rs.next()) return "";
            String platform = rs.getString(1);
            String video = rs.getString(2);
            long fetched = rs.getLong(3);
            long owner = rs.getLong(4);
            boolean mediaReady = "COMPLETED".equals(rs.getString(5));
            if ("BILIBILI".equals(platform) && (!bilibiliProcessing || !mediaReady)) return "";
            boolean hasComments = rs.getBoolean("has_comments");
            String key = id + ":" + platform + ":" + video + ":" + fetched + ":";
            return String.join(",", plan.sources().stream().filter(type -> !type.timed())
                    .filter(type -> type != SourceType.COMMENT || hasComments)
                    .filter(type -> globalTypes.contains(type)
                            || (mediaReady && (grants.contains(key + type) || ("YOUTUBE".equals(platform)
                            && scope.allows(owner, video, type.name(), fetched, now)))))
                    .map(type -> key + type).toList());
        }, id, now - OnlineSourceStore.TTL);
    }

    private boolean hasPotentialGrant(long id) {
        return !globalTypes.isEmpty() || scope.configured()
                || grants.stream().anyMatch(g -> g.startsWith(id + ":"));
    }

    @Transactional(readOnly = true)
    public Snapshot read(Long id, SourcePlan plan) {
        String version = version(id, plan);
        if (version.isEmpty()) return new Snapshot("", List.of());
        List<SourceEvidence> items = new ArrayList<>();
        for (String token : version.split(",")) {
            String[] fields = token.split(":");
            SourceType type = SourceType.valueOf(fields[4]);
            String platform = fields[1];
            String video = fields[2];
            if (type == SourceType.COMMENT) {
                db.query("""
                        SELECT comment_id,content,published_at_ms FROM online_video_comments
                        WHERE media_id=? ORDER BY published_at_ms DESC,comment_id LIMIT 1000
                        """, rs -> {
                    items.add(SourceEvidence.online(id, type, token, rs.getString(1), rs.getString(2),
                            rs.getLong(3), platform, video));
                }, id);
            } else {
                String column = type == SourceType.TITLE ? "title" : "description";
                db.query("SELECT " + column + ",published_at_ms FROM online_video_sources WHERE media_id=?",
                        rs -> {
                    String value = rs.getString(1);
                    if (value != null && !value.isBlank())
                        items.add(SourceEvidence.online(id, type, token, video, value,
                                rs.getObject(2, Long.class), platform, video));
                }, id);
            }
        }
        return new Snapshot(version, List.copyOf(items));
    }

    @TransactionalEventListener
    public void refreshed(Changed event) {
        if (hasPotentialGrant(event.mediaId())) sweep();
    }

    // Repairs missed after-commit events, revocations and late writes after a concurrent refresh.
    @Scheduled(fixedDelay = 60000)
    public void sweep() {
        try {
            Set<String> active = new HashSet<>();
            Set<Long> ids = new HashSet<>();
            for (String grant : grants) ids.add(Long.valueOf(grant.substring(0, grant.indexOf(':'))));
            if (scope.configured()) {
                ids.addAll(db.queryForList("""
                        SELECT media_id FROM online_video_sources
                        WHERE platform='YOUTUBE' AND status='OK' AND fetched_at_ms>?
                        """, Long.class, System.currentTimeMillis() - OnlineSourceStore.TTL));
            }
            if (!globalTypes.isEmpty()) {
                ids.addAll(db.queryForList("""
                        SELECT media_id FROM online_video_sources
                        WHERE status='OK' AND fetched_at_ms>?
                        """, Long.class, System.currentTimeMillis() - OnlineSourceStore.TTL));
            }
            SourcePlan plan = new SourcePlan(Set.of(SourceType.TITLE, SourceType.DESCRIPTION, SourceType.COMMENT), false);
            for (Long id : ids) {
                String version = version(id, plan);
                if (!version.isEmpty()) Collections.addAll(active, version.split(","));
            }
            vectors.removeObsoleteSources(active);
        } catch (RuntimeException e) {
            LoggerFactory.getLogger(ApprovedSources.class).warn("source_index_cleanup_deferred", e);
        }
    }
}
