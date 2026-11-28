-- AI advisor knowledge and actions. The backend also creates these tables when missing
-- (AiKnowledgeStore, AiAdvisorTools).

-- Facts staff verified (tuition, deadlines, rules, approved course tips): the only source the AI quotes figures from.
CREATE TABLE IF NOT EXISTS ai_official_facts (
    id CHAR(36) PRIMARY KEY,
    category VARCHAR(30) NOT NULL,
    title VARCHAR(200) NOT NULL,
    content TEXT NOT NULL,
    course_code VARCHAR(20) NULL,
    source_url VARCHAR(1000) NULL,
    effective_from DATE NULL,
    valid_until DATE NULL,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    updated_by_user_id CHAR(36) NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- Tips and claims students shared in chat; never shown to others until staff approve them.
CREATE TABLE IF NOT EXISTS ai_knowledge_candidates (
    id CHAR(36) PRIMARY KEY,
    student_id CHAR(36) NOT NULL,
    kind VARCHAR(20) NOT NULL,
    course_code VARCHAR(20) NULL,
    claim VARCHAR(1000) NOT NULL,
    conversation_id CHAR(36) NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    fact_id CHAR(36) NULL,
    reviewed_by_user_id CHAR(36) NULL,
    reviewed_at TIMESTAMP NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- What a student told the advisor about themselves, used only in their own chats.
CREATE TABLE IF NOT EXISTS ai_student_memories (
    id CHAR(36) PRIMARY KEY,
    student_id CHAR(36) NOT NULL,
    fact VARCHAR(500) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- Roadmap changes the advisor proposed; applied only when the student presses Apply.
CREATE TABLE IF NOT EXISTS ai_plan_proposals (
    id CHAR(36) PRIMARY KEY,
    student_id CHAR(36) NOT NULL,
    message_id CHAR(36) NOT NULL,
    request_json LONGTEXT NOT NULL,
    view_json LONGTEXT NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    decided_at TIMESTAMP NULL
);
