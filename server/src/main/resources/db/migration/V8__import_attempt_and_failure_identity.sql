-- Distinguish a consumer retry from a new manual refresh. Existing rows stay unowned.
ALTER TABLE online_video_sources ADD COLUMN import_task_id CHAR(36) NULL;
ALTER TABLE failed_analysis_tasks ADD COLUMN video_task_id CHAR(36) NULL;
