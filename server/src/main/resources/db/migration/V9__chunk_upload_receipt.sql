-- 仅分片合并填写 upload_id，历史记录及其他上传方式仍可保留多个 NULL。
ALTER TABLE media_files
    ADD COLUMN upload_id CHAR(36) NULL,
    ADD UNIQUE KEY uk_media_user_upload (user_id, upload_id);
