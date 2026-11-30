-- Advising appointments v2. Safe to re-run on MySQL 8.4.
USE faaps;

DROP PROCEDURE IF EXISTS add_appointment_column_if_missing;
DELIMITER $$
CREATE PROCEDURE add_appointment_column_if_missing(IN col_name VARCHAR(64), IN col_sql TEXT)
BEGIN
  IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
      AND TABLE_NAME='advising_sessions' AND COLUMN_NAME=col_name) THEN
    SET @ddl = col_sql;
    PREPARE stmt FROM @ddl;
    EXECUTE stmt;
    DEALLOCATE PREPARE stmt;
  END IF;
END$$
DELIMITER ;

CALL add_appointment_column_if_missing('consultation_mode', 'ALTER TABLE advising_sessions ADD COLUMN consultation_mode VARCHAR(10) NULL COMMENT ''CHAT, MEET, OFFLINE''');
CALL add_appointment_column_if_missing('preferred_location', 'ALTER TABLE advising_sessions ADD COLUMN preferred_location VARCHAR(255) NULL');
CALL add_appointment_column_if_missing('confirmed_at', 'ALTER TABLE advising_sessions ADD COLUMN confirmed_at TIMESTAMP NULL');
CALL add_appointment_column_if_missing('reminder_sent_at', 'ALTER TABLE advising_sessions ADD COLUMN reminder_sent_at TIMESTAMP NULL');
CALL add_appointment_column_if_missing('report_submitted_at', 'ALTER TABLE advising_sessions ADD COLUMN report_submitted_at TIMESTAMP NULL');
CALL add_appointment_column_if_missing('google_event_id', 'ALTER TABLE advising_sessions ADD COLUMN google_event_id VARCHAR(255) NULL');
CALL add_appointment_column_if_missing('meeting_link_source', 'ALTER TABLE advising_sessions ADD COLUMN meeting_link_source VARCHAR(10) NULL');
DROP PROCEDURE add_appointment_column_if_missing;

SET @has_idx := (SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
  AND TABLE_NAME='advising_sessions' AND INDEX_NAME='idx_sessions_status_sched');
SET @idx_sql := IF(@has_idx=0,
  'CREATE INDEX idx_sessions_status_sched ON advising_sessions(status, scheduled_at)', 'SELECT 1');
PREPARE stmt FROM @idx_sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS appointment_messages (
  id CHAR(36) PRIMARY KEY, session_id CHAR(36) NOT NULL, sender_user_id CHAR(36) NULL,
  sender_role VARCHAR(10) NOT NULL, invoked_by_user_id CHAR(36) NULL, content TEXT NOT NULL,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, INDEX idx_appointment_messages_session(session_id, created_at),
  FOREIGN KEY (session_id) REFERENCES advising_sessions(id) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS appointment_reports (
  id CHAR(36) PRIMARY KEY, session_id CHAR(36) NOT NULL UNIQUE, summary TEXT NOT NULL,
  outcome TEXT NULL, internal_note TEXT NULL, created_by CHAR(36) NOT NULL,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (session_id) REFERENCES advising_sessions(id) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS appointment_report_revisions (
  id CHAR(36) PRIMARY KEY, report_id CHAR(36) NOT NULL, summary TEXT, outcome TEXT,
  internal_note TEXT, action_items_json JSON, edited_by CHAR(36) NOT NULL,
  edited_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (report_id) REFERENCES appointment_reports(id) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS appointment_ratings (
  id CHAR(36) PRIMARY KEY, session_id CHAR(36) NOT NULL, rater_user_id CHAR(36) NOT NULL,
  rater_role VARCHAR(10) NOT NULL, ratee_user_id CHAR(36) NOT NULL, overall TINYINT NOT NULL,
  criterion_1 TINYINT NOT NULL, criterion_2 TINYINT NOT NULL, criterion_3 TINYINT NOT NULL,
  comment TEXT NULL, created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY uq_appointment_rating(session_id, rater_role),
  FOREIGN KEY (session_id) REFERENCES advising_sessions(id) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS google_calendar_credentials (
  advisor_id CHAR(36) PRIMARY KEY, google_email VARCHAR(255) NOT NULL, refresh_token_enc TEXT NOT NULL,
  scope VARCHAR(500), connected_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (advisor_id) REFERENCES advisors(user_id) ON DELETE CASCADE
);

UPDATE advising_sessions SET consultation_mode = CASE session_type
  WHEN 'VIRTUAL' THEN 'MEET' WHEN 'EMAIL' THEN NULL ELSE 'OFFLINE' END
WHERE consultation_mode IS NULL;

SELECT 'Appointment v2 migration applied' AS result;
