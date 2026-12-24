CREATE TABLE video_libraries (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    name VARCHAR(80) NOT NULL,
    created_at TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_library_owner (user_id, id),
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE video_library_members (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    library_id BIGINT NOT NULL,
    media_id BIGINT NOT NULL,
    UNIQUE KEY uk_library_media (library_id, media_id),
    FOREIGN KEY (library_id) REFERENCES video_libraries(id) ON DELETE CASCADE,
    FOREIGN KEY (media_id) REFERENCES media_files(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
