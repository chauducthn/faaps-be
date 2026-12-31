package vn.edu.fpt.faaps.ai.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonCreator;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import java.util.Map;

public class StudentAiDtos {

    public record AiConversationDto(
            String id,
            String userId,
            String title,
            String status,
            int messageCount,
            String lastMessageAt,
            String createdAt
    ) {}

    public record CreateAiConversationDto(
            String title
    ) {}

    public record AiChatSourceDto(
            String chunkId,
            String documentTitle,
            String sectionTitle,
            String quotedText,
            Double relevanceScore,
            Integer rankPosition
    ) {}

    public record AiChatMessageDto(
            String id,
            String conversationId,
            String sender,
            String content,
            String questionCategory,
            boolean isUnsupported,
            boolean isFallback,
            Double confidenceScore,
            String aiConfigurationId,
            List<AiChatSourceDto> sources,
            Boolean wasHelpful,
            String feedback,
            String createdAt,
            List<AiChatAttachmentDto> attachments,
            /** A roadmap change the advisor proposed in this answer; applied only when the student confirms. */
            AiPlanProposalDto proposal
    ) {
        public AiChatMessageDto(String id, String conversationId, String sender, String content,
                String questionCategory, boolean isUnsupported, boolean isFallback, Double confidenceScore,
                String aiConfigurationId, List<AiChatSourceDto> sources, Boolean wasHelpful, String feedback,
                String createdAt, List<AiChatAttachmentDto> attachments) {
            this(id, conversationId, sender, content, questionCategory, isUnsupported, isFallback, confidenceScore,
                    aiConfigurationId, sources, wasHelpful, feedback, createdAt, attachments, null);
        }

        public AiChatMessageDto(String id, String conversationId, String sender, String content,
                String questionCategory, boolean isUnsupported, boolean isFallback, Double confidenceScore,
                String aiConfigurationId, List<AiChatSourceDto> sources, Boolean wasHelpful, String feedback,
                String createdAt) {
            this(id, conversationId, sender, content, questionCategory, isUnsupported, isFallback, confidenceScore,
                    aiConfigurationId, sources, wasHelpful, feedback, createdAt, List.of(), null);
        }
    }

    /**
     * A change the AI advisor prepared: PENDING until the student applies or dismisses it. {@code kind} says what
     * it changes: ROADMAP (the roadmap they follow), DRAFT (the Draft term in Curriculum Courses), GRADES (their
     * marks for a course) or TASKS (tasks and goals of a course's learning plan); older proposals have no kind and
     * are roadmap changes.
     */
    public record AiPlanProposalDto(
            String id,
            String status,
            String summary,
            List<String> changes,
            List<String> warnings,
            List<AiProposalTermDto> terms,
            String projectedGraduationTerm,
            String kind
    ) {
        public AiPlanProposalDto(String id, String status, String summary, List<String> changes,
                List<String> warnings, List<AiProposalTermDto> terms, String projectedGraduationTerm) {
            this(id, status, summary, changes, warnings, terms, projectedGraduationTerm, "ROADMAP");
        }

        public AiPlanProposalDto withStatus(String next) {
            return new AiPlanProposalDto(id, next, summary, changes, warnings, terms, projectedGraduationTerm,
                    kind == null ? "ROADMAP" : kind);
        }
    }

    public record AiProposalTermDto(String semesterCode, int totalCredits, List<String> courses) {}

    /**
     * A link the advisor attaches to an answer: a course syllabus, a resource from the student's learning plan,
     * a document, or a FAAPS page. Only real links from the database or the app, never URLs the model wrote.
     */
    public record AiChatAttachmentDto(
            String kind,
            String title,
            String url,
            String description,
            String courseCode
    ) {}

    public record SendAiMessageDto(
            @NotBlank String content,
            /** The FAAPS page the student is on while chatting, e.g. "Study Journey (/student/study-journey)". */
            @jakarta.validation.constraints.Size(max = 200) String currentPage
    ) {
        public SendAiMessageDto(String content) {
            this(content, null);
        }
    }

    public record SendAiMessageResultDto(
            AiChatMessageDto userMessage,
            AiChatMessageDto assistantMessage
    ) {}

    public record AiMessageFeedbackDto(
            boolean wasHelpful,
            String feedback
    ) {}

    public record GenerateRoadmapDto(
            String goal,
            @JsonAlias("maxCredits") Integer maxCreditsPerSemester,
            String expectedGraduationSemesterId,
            String orientation,
            Double targetGpa
    ) {
        public GenerateRoadmapDto(String goal, Integer maxCreditsPerSemester) {
            this(goal, maxCreditsPerSemester, null, null, null);
        }
    }

    public record RoadmapCourseDto(
            String courseId,
            String courseCode,
            String courseName,
            int credits,
            String categoryName,
            boolean isMandatory,
            String priority,
            String status,
            String reason,
            List<String> prerequisites,
            /** True when the student failed this course before and has to retake it. */
            boolean retake,
            /** How to study this course, picked from its kind (coding, maths, language, OJT, capstone...). */
            String studyTip,
            /** Score to aim for (10-point scale) so the target GPA is reached; null when it cannot be computed. */
            Double targetScore,
            /** The student's usual score in courses of this kind, from the transcript. */
            Double expectedScore,
            /** A detailed study guide for this course written by the AI planner (AI version only); may be null. */
            StudyGuideDto guide
    ) {
        public RoadmapCourseDto(String courseId, String courseCode, String courseName, int credits,
                String categoryName, boolean isMandatory, String priority, String status, String reason,
                List<String> prerequisites, boolean retake, String studyTip, Double targetScore, Double expectedScore) {
            this(courseId, courseCode, courseName, credits, categoryName, isMandatory, priority, status, reason,
                    prerequisites, retake, studyTip, targetScore, expectedScore, null);
        }

        public RoadmapCourseDto(String courseId, String courseCode, String courseName, int credits,
                String categoryName, boolean isMandatory, String priority, String status, String reason,
                List<String> prerequisites) {
            this(courseId, courseCode, courseName, credits, categoryName, isMandatory, priority, status, reason,
                    prerequisites, false, null, null, null);
        }

        public RoadmapCourseDto(String courseId, String courseCode, String courseName, int credits,
                String categoryName, boolean isMandatory, String priority, String status, String reason,
                List<String> prerequisites, boolean retake, String studyTip) {
            this(courseId, courseCode, courseName, credits, categoryName, isMandatory, priority, status, reason,
                    prerequisites, retake, studyTip, null, null);
        }

        public RoadmapCourseDto withScores(Double target, Double expected) {
            return new RoadmapCourseDto(courseId, courseCode, courseName, credits, categoryName, isMandatory,
                    priority, status, reason, prerequisites, retake, studyTip, target, expected, guide);
        }

        public RoadmapCourseDto withGuide(StudyGuideDto next) {
            return new RoadmapCourseDto(courseId, courseCode, courseName, credits, categoryName, isMandatory,
                    priority, status, reason, prerequisites, retake, studyTip, targetScore, expectedScore, next);
        }
    }

    /**
     * How to study one course, written by the AI planner for this student: the approach, what to master, how to
     * reach the target score across the course's grade columns, the weekly time it needs and where to learn from.
     */
    public record StudyGuideDto(
            String approach,
            List<String> focus,
            String scorePlan,
            Integer weeklyHours,
            List<StudyResourceDto> resources
    ) {}

    /** A reference for a course: a book, a course, a site or a tool, with what to use it for. */
    public record StudyResourceDto(String title, String kind, String note) {}

    public record RoadmapSemesterDto(
            int semesterNumber,
            String semesterCode,
            String title,
            int totalCredits,
            String status,
            List<RoadmapCourseDto> courses,
            String note,
            /** The study method suggested for this term as a whole. */
            String studyMethod,
            /** Credit-weighted average of the course targets of this term. */
            Double targetGpa,
            /** Cumulative GPA after this term if every target is met. */
            Double projectedCumulativeGpa,
            /** Curriculum semester(s) the courses belong to: "Sem 7", "Sem 7–8", "Prep". */
            String semesterLabel
    ) {
        public RoadmapSemesterDto(int semesterNumber, String semesterCode, String title, int totalCredits,
                String status, List<RoadmapCourseDto> courses, String note) {
            this(semesterNumber, semesterCode, title, totalCredits, status, courses, note, null, null, null, null);
        }

        public RoadmapSemesterDto(int semesterNumber, String semesterCode, String title, int totalCredits,
                String status, List<RoadmapCourseDto> courses, String note, String studyMethod) {
            this(semesterNumber, semesterCode, title, totalCredits, status, courses, note, studyMethod, null, null,
                    null);
        }
    }

    /** A course already in the transcript (passed, failed or being studied). */
    public record JourneyCourseDto(
            String courseCode,
            String courseName,
            int credits,
            Double score,
            /** PASSED, FAILED, EXEMPTED or IN_PROGRESS. */
            String status,
            /** For a course in progress: the score to aim for. */
            Double targetScore,
            /** For a course in progress: the student's usual score in this kind of course. */
            Double expectedScore,
            String studyTip,
            /** For a finished course: how it went and what to do about it (retake, improve, build on it). */
            String review,
            /** STRONG, GOOD, OK, IMPROVE, RETAKE or EXEMPT; null for a course in progress. */
            String reviewTone
    ) {
        public JourneyCourseDto(String courseCode, String courseName, int credits, Double score, String status,
                Double targetScore, Double expectedScore, String studyTip) {
            this(courseCode, courseName, credits, score, status, targetScore, expectedScore, studyTip, null, null);
        }
    }

    /** A term from the transcript: completed, or the one the student is in now. */
    public record JourneyTermDto(
            String semesterCode,
            String title,
            /** COMPLETED or IN_PROGRESS. */
            String status,
            int credits,
            /** GPA of the graded courses of this term (null while it is in progress). */
            Double termGpa,
            /** Cumulative GPA after this term (projected for the term in progress). */
            Double cumulativeGpa,
            List<JourneyCourseDto> courses,
            /** Curriculum semester(s) the courses belong to: "Sem 5", "Sem 7–8", "Prep". */
            String semesterLabel
    ) {}

    /** How the plan compares with the goals the student set in Study Journey. */
    public record RoadmapGoalCheckDto(
            /** First term the plan schedules, e.g. SP2027. */
            String startTerm,
            /** The graduation term the student is aiming for, null when none was set. */
            String targetGraduationTerm,
            /** The term the last planned course falls in. */
            String projectedGraduationTerm,
            /** True when the projected term is not later than the target term. */
            Boolean onTrack,
            int remainingCredits,
            int recommendedCreditsPerTerm,
            Double currentGpa,
            Double targetGpa,
            /** Average score needed on the remaining credits to reach the target GPA; null without a target. */
            Double requiredAverageScore,
            int retakeCount
    ) {}

    public record StudyRoadmapDto(
            String id,
            String studentId,
            String title,
            String summary,
            String generatedAt,
            String modelName,
            Double confidenceScore,
            int totalSemesters,
            int totalCredits,
            List<RoadmapSemesterDto> semesters,
            RoadmapGoalCheckDto goalCheck,
            /** Things the student should know: deadline risk, unreachable GPA, courses still in progress... */
            List<String> warnings,
            /** General study methods for this student, from their orientation, target GPA and history. */
            List<String> studyMethods,
            /** Terms already in the transcript, oldest first. */
            List<JourneyTermDto> completedTerms,
            /** The term the student is studying now, with targets for its courses; null when none. */
            JourneyTermDto currentTerm
    ) {
        public StudyRoadmapDto(String id, String studentId, String title, String summary, String generatedAt,
                String modelName, Double confidenceScore, int totalSemesters, int totalCredits,
                List<RoadmapSemesterDto> semesters) {
            this(id, studentId, title, summary, generatedAt, modelName, confidenceScore, totalSemesters,
                    totalCredits, semesters, null, List.of(), List.of(), List.of(), null);
        }

        public StudyRoadmapDto(String id, String studentId, String title, String summary, String generatedAt,
                String modelName, Double confidenceScore, int totalSemesters, int totalCredits,
                List<RoadmapSemesterDto> semesters, RoadmapGoalCheckDto goalCheck, List<String> warnings,
                List<String> studyMethods) {
            this(id, studentId, title, summary, generatedAt, modelName, confidenceScore, totalSemesters,
                    totalCredits, semesters, goalCheck, warnings, studyMethods, List.of(), null);
        }
    }

    /**
     * Which graduation terms a student can really reach, from the same planner that builds the roadmap, so the goal
     * form never offers a term the plan cannot meet.
     */
    public record GraduationOutlookDto(
            /** The first term the student can still register. */
            String startTerm,
            /** The shortest valid plan at the credit limit; null when no course is left. */
            String earliestTerm,
            /** The shortest valid plan at a comfortable load. */
            String recommendedTerm,
            int remainingCredits,
            int maxCreditsPerTerm
    ) {}

    /**
     * The roadmap versions of a student: the system plan, the AI refinement of it and the student's own edit.
     * {@code activeKind} is the version the student chose to follow (SYSTEM, AI or CUSTOM).
     */
    public record RoadmapVersionsDto(
            String activeKind,
            StudyRoadmapDto system,
            StudyRoadmapDto ai,
            StudyRoadmapDto custom,
            /** The version the custom plan was edited from (SYSTEM or AI). */
            String customBasedOn
    ) {}

    /** One term of a custom plan: which courses the student puts in it. */
    public record CustomRoadmapTermDto(String semesterCode, List<String> courseIds) {}

    /** The student's own arrangement, started from the SYSTEM or the AI version. */
    public record SaveCustomRoadmapDto(
            String basedOn,
            List<CustomRoadmapTermDto> terms,
            Double targetGpa,
            Map<String, Double> courseTargetScores) {
        @JsonCreator
        public SaveCustomRoadmapDto {}

        public SaveCustomRoadmapDto(String basedOn, List<CustomRoadmapTermDto> terms) {
            this(basedOn, terms, null, null);
        }

        public SaveCustomRoadmapDto(String basedOn, List<CustomRoadmapTermDto> terms, Double targetGpa) {
            this(basedOn, terms, targetGpa, null);
        }
    }

    public record SelectRoadmapVersionDto(String kind) {}
}
