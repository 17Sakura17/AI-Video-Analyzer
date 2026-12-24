
-- live_key uniquely owns a logical submission until failure or explicit invalidation.
-- Old attempts keep their own task_id so late messages cannot run a replacement.
CREATE TABLE video_tasks (
    task_id CHAR(36) CHARACTER SET ascii PRIMARY KEY,
    task_key CHAR(64) CHARACTER SET ascii NOT NULL,
    live_key CHAR(64) CHARACTER SET ascii NULL UNIQUE,
    kind VARCHAR(16) NOT NULL,
    user_id BIGINT NOT NULL,
    media_id BIGINT NULL,
    goal_digest CHAR(64) CHARACTER SET ascii NULL,
    request_json LONGTEXT NOT NULL,
    state VARCHAR(20) NOT NULL,
    stage VARCHAR(48) NOT NULL,
    message VARCHAR(500) NOT NULL,
    result_json LONGTEXT NULL,
    attempts INT NOT NULL DEFAULT 0,
    send_count INT NOT NULL DEFAULT 0,
    next_send TIMESTAMP(3) NULL,
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    KEY idx_delivery(next_send),
    KEY idx_history(user_id,media_id,goal_digest,created_at),
    KEY idx_task_attempts(task_key,created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE video_task_stages (
    task_key CHAR(64) CHARACTER SET ascii NOT NULL,
    checkpoint_key VARCHAR(140) CHARACTER SET ascii NOT NULL,
    payload LONGTEXT NOT NULL,
    updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY(task_key,checkpoint_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
