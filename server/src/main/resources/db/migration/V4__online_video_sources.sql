CREATE TABLE online_video_sources (
    media_id BIGINT NOT NULL PRIMARY KEY,
    platform VARCHAR(32) NOT NULL,
    platform_video_id VARCHAR(128) COLLATE utf8mb4_bin NOT NULL,
    original_url TEXT NOT NULL,
    title TEXT NULL,
    description TEXT NULL,
    author VARCHAR(512) NULL,
    published_at_ms BIGINT NULL,
    status VARCHAR(32) NOT NULL,
    comment_status VARCHAR(32) NOT NULL,
    attempted_at_ms BIGINT NOT NULL,
    fetched_at_ms BIGINT NULL,
    KEY idx_source_expiry (fetched_at_ms),
    CONSTRAINT fk_source_media FOREIGN KEY (media_id) REFERENCES media_files(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE online_video_comments (
    media_id BIGINT NOT NULL,
    comment_id VARCHAR(255) COLLATE utf8mb4_bin NOT NULL,
    content TEXT NOT NULL,
    like_count BIGINT NOT NULL,
    published_at_ms BIGINT NOT NULL,
    PRIMARY KEY (media_id, comment_id),
    KEY idx_comment_time (media_id, published_at_ms),
    CONSTRAINT fk_comment_source FOREIGN KEY (media_id) REFERENCES online_video_sources(media_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
