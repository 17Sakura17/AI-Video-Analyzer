package com.example.server.source;

import com.example.server.source.YouTubeClient.Comment;
import com.example.server.source.YouTubeClient.Comments;
import com.example.server.source.YouTubeClient.Video;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.List;
import java.util.NoSuchElementException;

@Repository
public class OnlineSourceStore {
    static final long TTL = Duration.ofDays(1).toMillis();
    private static final long STALE = Duration.ofMinutes(5).toMillis();
    private static final String CLEAR_DATA = """
            title=NULL, description=NULL, author=NULL, published_at_ms=NULL, fetched_at_ms=NULL,
            comment_status='SKIPPED'
            """;
    private final JdbcTemplate db;

    private final org.springframework.context.ApplicationEventPublisher events;

    public OnlineSourceStore(JdbcTemplate db, org.springframework.context.ApplicationEventPublisher events) {
        this.db = db;
        this.events = events;
    }

    public record Detail(long mediaId, String platform, String platformVideoId, String originalUrl,
                         String status, String commentStatus, Long fetchedAtMs, Video video,
                         List<Comment> comments, boolean hasMore, String downloadStatus) {
        Detail withDownloadStatus(String state) {
            return new Detail(mediaId, platform, platformVideoId, originalUrl, status, commentStatus,
                    fetchedAtMs, video, comments, hasMore, state);
        }
    }

    public void register(long id, YouTubeLink link) {
        register(id, "YOUTUBE", link.videoId(), link.originalUrl());
    }

    void register(long id, String platform, String videoId, String url) {
        db.update("""
                INSERT INTO online_video_sources
                (media_id,platform,platform_video_id,original_url,status,comment_status,attempted_at_ms)
                VALUES (?,?,?,?,'NEW','SKIPPED',0)
                """, id, platform, videoId, url);
    }

    public record Existing(long id, String status, Long fetchedAtMs, long attemptedAtMs) {
        boolean needsRefresh(long now) {
            return (fetchedAtMs == null || fetchedAtMs <= now - TTL)
                    && now - attemptedAtMs > ("PENDING".equals(status) ? STALE : 30000);
        }
    }

    public Existing findYouTube(long userId, String videoId) {
        // Legacy duplicates remain intact. Prefer a playable entry, then the newest.
        return db.query("""
                SELECT m.id,s.status,s.fetched_at_ms,s.attempted_at_ms
                FROM media_files m JOIN online_video_sources s ON m.id=s.media_id
                WHERE m.user_id=? AND s.platform='YOUTUBE' AND s.platform_video_id=?
                AND m.status IN ('REFERENCE','COMPLETED')
                ORDER BY (m.status='COMPLETED') DESC,m.id DESC LIMIT 1
                """, rs -> rs.next() ? new Existing(rs.getLong(1), rs.getString(2),
                rs.getObject(3, Long.class), rs.getLong(4)) : null, userId, videoId);
    }

    public boolean completeReference(long id, long owner, String videoId, String name, String path, String hash) {
        return db.update("""
                UPDATE media_files m JOIN online_video_sources s ON m.id=s.media_id
                SET m.filename=?,m.file_path=?,m.content_hash=?,m.status='COMPLETED'
                WHERE m.id=? AND m.user_id=? AND m.status='REFERENCE'
                AND s.platform='YOUTUBE' AND s.platform_video_id=?
                """, name, path, hash, id, owner, videoId) == 1;
    }

    @Transactional(readOnly = true)
    public Detail read(long id, int offset, int limit) {
        long cutoff = System.currentTimeMillis() - TTL;
        return db.query("""
                SELECT * FROM online_video_sources WHERE media_id=?
                """, rs -> {
            if (!rs.next()) throw new NoSuchElementException("该视频没有在线来源资料");
            Long fetched = rs.getObject("fetched_at_ms", Long.class);
            boolean expired = fetched != null && fetched <= cutoff;
            boolean visible = fetched != null && !expired;
            Video video = visible ? new Video(rs.getString("title"), rs.getString("description"),
                    rs.getString("author"), rs.getLong("published_at_ms")) : null;
            List<Comment> rows = visible ? db.query("""
                    SELECT * FROM online_video_comments WHERE media_id=?
                    ORDER BY published_at_ms DESC,comment_id LIMIT ? OFFSET ?
                    """, (row, n) -> new Comment(row.getString("comment_id"), row.getString("content"),
                    row.getLong("like_count"), row.getLong("published_at_ms")), id, limit + 1, offset) : List.of();
            return new Detail(id, rs.getString("platform"), rs.getString("platform_video_id"),
                    rs.getString("original_url"), expired ? "EXPIRED" : rs.getString("status"),
                    expired ? "SKIPPED" : rs.getString("comment_status"), visible ? fetched : null, video,
                    rows.subList(0, Math.min(rows.size(), limit)), rows.size() > limit, null);
        }, id);
    }

    // Reserve one attempt across instances. Clear the old snapshot before fetching a replacement.
    @Transactional
    public boolean begin(long id, long attempt, boolean configured) {
        return beginImport(id, attempt, configured, null);
    }

    @Transactional
    public boolean beginImport(long id, long attempt, boolean configured, String taskId) {
        int changed = db.update("UPDATE online_video_sources SET " + CLEAR_DATA + """
                , status=?, attempted_at_ms=?, import_task_id=? WHERE media_id=? AND (
                    (attempted_at_ms < ? AND (status <> 'PENDING' OR attempted_at_ms < ?))
                    OR (import_task_id=? AND attempted_at_ms < ? AND status IN ('FAILED','QUOTA'))
                )
                """, configured ? "PENDING" : "NO_KEY", attempt, taskId, id, attempt - 30000,
                attempt - STALE, taskId, attempt);
        if (changed == 1) {
            db.update("DELETE FROM online_video_comments WHERE media_id=?", id);
            events.publishEvent(new ApprovedSources.Changed(id));
        }
        return changed == 1;
    }

    public boolean saveVideo(long id, long attempt, Video video) {
        return db.update("""
                UPDATE online_video_sources SET title=?,description=?,author=?,published_at_ms=NULLIF(?,0),
                fetched_at_ms=?,comment_status='PENDING' WHERE media_id=? AND attempted_at_ms=? AND status='PENDING'
                """, video.title(), video.description(), video.author(), video.publishedAtMs(),
                System.currentTimeMillis(), id, attempt) == 1;
    }

    @Transactional
    public void finish(long id, long attempt, String status, Comments comments) {
        int updated = db.update("""
                UPDATE online_video_sources SET status=?,comment_status=?
                WHERE media_id=? AND attempted_at_ms=? AND status='PENDING'
                """, status, comments.status(), id, attempt);
        if (updated == 0) return;
        if (!comments.items().isEmpty()) {
            db.batchUpdate("""
                    INSERT INTO online_video_comments (media_id,comment_id,content,like_count,published_at_ms)
                    VALUES (?,?,?,?,?)
                    """, comments.items(), 50, (ps, item) -> {
                ps.setLong(1, id);
                ps.setString(2, item.commentId());
                ps.setString(3, item.content());
                ps.setLong(4, item.likeCount());
                ps.setLong(5, item.publishedAtMs());
            });
        }
        // After-commit listeners sweep the previous snapshot and index this new one.
        events.publishEvent(new ApprovedSources.Changed(id));
    }

    // Runs even with no key. The remaining ID and URL originate from the user, not the API.
    @Scheduled(fixedDelay = 60000)
    @Transactional
    public void cleanup() {
        long now = System.currentTimeMillis();
        db.update("""
                UPDATE online_video_sources SET status=IF(fetched_at_ms IS NULL,'FAILED','OK'),
                comment_status='FAILED' WHERE status='PENDING' AND attempted_at_ms < ?
                """, now - STALE);
        db.update("UPDATE online_video_sources SET " + CLEAR_DATA +
                ", status='EXPIRED' WHERE fetched_at_ms <= ?", now - TTL);
        db.update("""
                DELETE c FROM online_video_comments c JOIN online_video_sources s ON c.media_id=s.media_id
                WHERE s.status='EXPIRED'
                """);
    }
}
