-- Adds optional student comment/notes to study_plans for advisor review context.
SET @col_exists := (
  SELECT COUNT(*)
  FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME = 'study_plans'
    AND COLUMN_NAME = 'student_notes'
);
SET @sql := IF(
  @col_exists = 0,
  'ALTER TABLE study_plans ADD COLUMN student_notes TEXT NULL AFTER review_notes',
  'SELECT 1'
);
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
