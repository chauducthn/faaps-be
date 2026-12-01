-- Advisor soft-hide column for bulk deleting completed/rejected appointments. Safe to re-run on MySQL 8.4.
USE faaps;

SET @has_col := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'advising_sessions' AND COLUMN_NAME = 'advisor_hidden_at');
SET @col_sql := IF(@has_col = 0,
  'ALTER TABLE advising_sessions ADD COLUMN advisor_hidden_at TIMESTAMP NULL',
  'SELECT 1');
PREPARE stmt FROM @col_sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SELECT 'Advisor hidden appointments column ensured' AS result;
