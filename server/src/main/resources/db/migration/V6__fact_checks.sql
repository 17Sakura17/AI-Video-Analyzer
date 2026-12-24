CREATE TABLE fact_checks (
    task_digest CHAR(64) PRIMARY KEY,
    user_id BIGINT NOT NULL,
    library_id BIGINT NULL,
    media_1 BIGINT NOT NULL,
    media_2 BIGINT NULL,
    media_3 BIGINT NULL,
    checked_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    report JSON NOT NULL,
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE,
    FOREIGN KEY (library_id) REFERENCES video_libraries(id) ON DELETE CASCADE,
    FOREIGN KEY (media_1) REFERENCES media_files(id) ON DELETE CASCADE,
    FOREIGN KEY (media_2) REFERENCES media_files(id) ON DELETE CASCADE,
    FOREIGN KEY (media_3) REFERENCES media_files(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
