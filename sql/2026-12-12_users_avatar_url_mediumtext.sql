-- users.avatar_url holds a base64 data URL (up to about 6.7 MB), so it must be MEDIUMTEXT.
-- Safe to run more than once. Restart the backend afterwards: it only looks for the column at startup.
SET @avatar_type := (
  SELECT data_type FROM information_schema.columns
  WHERE table_schema = DATABASE() AND table_name = 'users' AND column_name = 'avatar_url'
);

SET @fix_avatar_sql := CASE
  WHEN @avatar_type IS NULL THEN 'ALTER TABLE users ADD COLUMN avatar_url MEDIUMTEXT NULL AFTER phone'
  WHEN @avatar_type IN ('mediumtext', 'longtext') THEN 'SELECT ''users.avatar_url is already large enough'' AS info'
  ELSE 'ALTER TABLE users MODIFY COLUMN avatar_url MEDIUMTEXT NULL'
END;

PREPARE fix_avatar_statement FROM @fix_avatar_sql;
EXECUTE fix_avatar_statement;
DEALLOCATE PREPARE fix_avatar_statement;
