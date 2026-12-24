package com.example.server.service;

import com.example.server.entity.MediaFile;
import com.example.server.source.ApprovedSources;
import com.example.server.utils.AnalysisTaskKeys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Statement;
import java.util.List;
import java.util.NoSuchElementException;

@Service
public class VideoLibraryService {
    public record Library(long id, String name, List<Long> mediaIds) {}
    public record Question(List<Long> mediaIds, String question, boolean ordered) {
        public Question(List<Long> mediaIds, String question) { this(mediaIds, question, false); }
        public Question {
            if (mediaIds == null || mediaIds.isEmpty() || mediaIds.size() > 3
                    || mediaIds.stream().anyMatch(id -> id == null || id < 1)
                    || mediaIds.stream().distinct().count() != mediaIds.size())
                throw new IllegalArgumentException("请选择 1 至 3 个不同的视频");
            mediaIds = List.copyOf(mediaIds);
            question = question == null ? "" : question.strip();
            if (question.isBlank() || question.length() > 1000)
                throw new IllegalArgumentException("问题长度应为 1 至 1000 字符");
        }
    }
    public record Member(long membership, MediaFile file, String version, boolean allowOnline, String identity) {}
    public record Selection(long user, long library, Question request, List<Member> members, String key) {}

    private final AnalysisVersions versions;
    private final JdbcTemplate db;
    private final MediaService media;
    private final ApprovedSources approved;
    private final boolean youtubeCross;
    @Value("${library.bilibili-cross-sources:false}")
    private boolean bilibiliCross;

    public VideoLibraryService(JdbcTemplate db, MediaService media, ApprovedSources approved,
                               @Value("${library.youtube-cross-sources:false}") boolean youtubeCross, AnalysisVersions versions) {
        this.versions = versions;
        this.db = db;
        this.media = media;
        this.approved = approved;
        this.youtubeCross = youtubeCross;
    }

    public List<Library> list(long user) {
        var result = new java.util.LinkedHashMap<Long, Library>();
        db.query("""
                SELECT l.id,l.name,m.id AS video FROM video_libraries l
                LEFT JOIN video_library_members b ON b.library_id=l.id
                LEFT JOIN media_files m ON m.id=b.media_id AND m.user_id=l.user_id
                WHERE l.user_id=? ORDER BY l.id DESC,b.id
                """, rs -> {
            long id = rs.getLong("id");
            if (!result.containsKey(id)) result.put(id, new Library(id, rs.getString("name"), new java.util.ArrayList<>()));
            Long video = rs.getObject("video", Long.class);
            if (video != null) result.get(id).mediaIds().add(video);
        }, user);
        return List.copyOf(result.values());
    }

    public Library create(long user, String name) {
        if (name == null || name.isBlank() || name.strip().length() > 80)
            throw new IllegalArgumentException("知识库名称应为 1 至 80 字符");
        var key = new GeneratedKeyHolder();
        db.update(connection -> {
            var statement = connection.prepareStatement("INSERT INTO video_libraries(user_id,name) VALUES (?,?)",
                    Statement.RETURN_GENERATED_KEYS);
            statement.setLong(1, user);
            statement.setString(2, name.strip());
            return statement;
        }, key);
        return new Library(key.getKey().longValue(), name.strip(), List.of());
    }

    public void delete(long user, long id) {
        if (db.update("DELETE FROM video_libraries WHERE id=? AND user_id=?", id, user) != 1)
            throw new NoSuchElementException("知识库不存在");
    }

    private void requireOwner(long user, long id) {
        if (db.queryForList("SELECT id FROM video_libraries WHERE id=? AND user_id=?", Long.class, id, user).isEmpty())
            throw new NoSuchElementException("知识库不存在");
    }

    @Transactional
    public void change(long user, long id, long video, boolean add) {
        requireOwner(user, id);
        media.requireOwnedEntry(video, user);
        if (add) {
            db.update("""
                    INSERT INTO video_library_members(library_id,media_id) VALUES (?,?)
                    ON DUPLICATE KEY UPDATE media_id=media_id
                    """, id, video);
        } else {
            db.update("DELETE FROM video_library_members WHERE library_id=? AND media_id=?", id, video);
        }
    }

    @Transactional(readOnly = true)
    public Selection select(long user, long library, Question request) {
        return select(user, library, request, versions.task());
    }

    @Transactional(readOnly = true)
    Selection select(long user, long library, Question request, String taskVersion) {
        requireOwner(user, library);
        var plan = SourcePlan.allOnline();
        var members = request.mediaIds().stream().map(id -> {
            var file = media.requireOwnedEntry(id, user);
            return db.query("""
                    SELECT b.id,s.platform,s.platform_video_id FROM video_library_members b
                    LEFT JOIN online_video_sources s ON s.media_id=b.media_id
                    WHERE b.library_id=? AND b.media_id=?
                    """, rs -> {
                if (!rs.next()) throw new SecurityException("视频不属于当前知识库");
                String platform = rs.getString("platform");
                boolean allow = "BILIBILI".equals(platform) ? bilibiliCross : youtubeCross || !"YOUTUBE".equals(platform);
                String version = allow
                        ? approved.version(id, plan) : "";
                String identity = AnalysisTaskKeys.normalizeContentHash(id, file.getContentHash());
                if (platform != null) {
                    String source = platform + ":" + rs.getString("platform_video_id");
                    identity = "REFERENCE".equals(file.getStatus()) ? source : identity + "@" + source;
                }
                return new Member(rs.getLong("id"), file, version, allow, identity);
            }, library, id);
        }).toList();
        boolean ordered = request.ordered() || request.question().matches(
                "(?is).*(主视频|主讲|基准|为主|第[一二三123]|视频[一二三123ABC]|先后|顺序|依次|前者|后者|分别按|first|second|third|primary|in order|baseline).*");
        if (!ordered) members = members.stream().sorted(java.util.Comparator.comparing(m -> m.file().getId())).toList();
        var fingerprints = members.stream().map(Member::identity);
        if (!ordered) fingerprints = fingerprints.distinct().sorted();
        StringBuilder signature = new StringBuilder(taskVersion).append(":library:").append(ordered)
                .append(':').append(user).append(':').append(library).append(':').append(fingerprints.toList());
        // Keep the citation targets and their grants separate even when two media share a file.
        for (var m : members) signature.append('|').append(m.membership()).append(':').append(m.file().getId())
                .append(':').append(m.identity()).append(':').append(m.file().getStatus())
                .append(':').append(m.allowOnline()).append(':').append(m.version());
        String key = AnalysisTaskKeys.goalDigest(signature + "|" + request.question());
        return new Selection(user, library, new Question(members.stream().map(m -> m.file().getId()).toList(), request.question(), request.ordered()), members, key);
    }

    /** Reproduce the old Redis key only when opening an existing library link. */
    @Transactional(readOnly = true)
    public String legacyKey(long user, long library, Question question) {
        var selected = select(user, library, new Question(question.mediaIds(), question.question(), true));
        var plan = SourcePlan.legacy(question.question());
        var signature = new StringBuilder("library-v1:").append(user).append(':').append(library);
        for (var member : selected.members()) {
            var file = member.file();
            var version = member.allowOnline() && plan.online() && "COMPLETED".equals(file.getStatus())
                    ? approved.version(file.getId(), plan) : "";
            signature.append('|').append(member.membership()).append(':').append(file.getId())
                    .append(':').append(file.getContentHash()).append(':').append(file.getStatus())
                    .append(':').append(member.allowOnline()).append(':').append(version);
        }
        return AnalysisTaskKeys.goalDigest(signature + "|" + question.question());
    }

    void validate(Selection selection) {
        if (!select(selection.user(), selection.library(), selection.request()).key().equals(selection.key()))
            throw new SecurityException("知识库或资料授权已变更，请重新提问");
    }
}
