-- The single row serializes short admission transactions, never media I/O.
CREATE TABLE download_admission (
    id TINYINT PRIMARY KEY
) ENGINE=InnoDB;
INSERT INTO download_admission(id) VALUES (1);

CREATE TABLE download_daily (
    user_id BIGINT NOT NULL,
    billing_day DATE NOT NULL,
    used_bytes BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY(user_id,billing_day)
) ENGINE=InnoDB;

ALTER TABLE video_tasks
    ADD COLUMN download_pending BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN download_started BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN download_day DATE NULL,
    ADD COLUMN download_reserved BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN download_observed BIGINT NOT NULL DEFAULT 0,
    ADD KEY idx_download_pending(download_pending,state,user_id);

-- Existing V9 tasks keep their submission identity and are not charged retroactively.
UPDATE video_tasks SET download_pending=TRUE
 WHERE kind='IMPORT' AND state IN ('QUEUED','PROCESSING')
 AND CASE WHEN JSON_VALID(request_json) THEN JSON_UNQUOTE(JSON_EXTRACT(request_json,'$.type'))='ORIGINAL' ELSE FALSE END;
