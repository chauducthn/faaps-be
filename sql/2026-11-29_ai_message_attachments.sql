-- Links the AI advisor attaches to an answer (course syllabus, learning-plan resource, document, FAAPS page).
-- The backend also creates this table on startup when it is missing (AiCourseResources).
CREATE TABLE IF NOT EXISTS ai_message_attachments (
    id CHAR(36) PRIMARY KEY,
    message_id CHAR(36) NOT NULL,
    kind VARCHAR(30) NOT NULL,
    title VARCHAR(255) NOT NULL,
    url VARCHAR(1000) NOT NULL,
    description VARCHAR(500) NULL,
    course_code VARCHAR(20) NULL,
    sort_order INT NOT NULL DEFAULT 0,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_ai_message_attachments_message (message_id)
);
