package vn.edu.fpt.faaps.ai.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.List;

/** Official facts the AI advisor may quote, and what students taught it that waits for staff review. */
public final class AiKnowledgeDtos {

    private AiKnowledgeDtos() {
    }

    /** A fact staff verified: tuition, a deadline, a rule, a schedule, or an approved course tip. */
    public record OfficialFactDto(
            String id,
            String category,
            String title,
            String content,
            String courseCode,
            String sourceUrl,
            LocalDate effectiveFrom,
            LocalDate validUntil,
            boolean isActive,
            boolean expired,
            String updatedAt
    ) {}

    public record SaveOfficialFactDto(
            @NotBlank @Size(max = 30) String category,
            @NotBlank @Size(max = 200) String title,
            @NotBlank @Size(max = 2000) String content,
            @Size(max = 20) String courseCode,
            @Size(max = 1000) String sourceUrl,
            LocalDate effectiveFrom,
            LocalDate validUntil,
            Boolean isActive
    ) {}

    /**
     * Something a student said that could help others (a course tip) or claims as a fact (a fee, a rule). It never
     * reaches other students until staff approve it. {@code studentCount} counts distinct students who said
     * something on the same topic, so staff see how widely it is shared.
     */
    public record KnowledgeCandidateDto(
            String id,
            String kind,
            String courseCode,
            String claim,
            int studentCount,
            String status,
            String createdAt
    ) {}

    public record ReviewCandidateDto(
            @NotBlank String action,
            @Size(max = 30) String category,
            @Size(max = 200) String title,
            @Size(max = 2000) String content,
            @Size(max = 1000) String sourceUrl,
            LocalDate validUntil
    ) {}

    public record KnowledgeOverviewDto(List<OfficialFactDto> facts, List<KnowledgeCandidateDto> candidates) {}

    public record ExtractedFactsPreviewDto(
            String fileName,
            List<SaveOfficialFactDto> facts,
            List<String> warnings
    ) {}

    public record BatchSaveOfficialFactsDto(
            @NotEmpty @Size(max = 100) List<@Valid SaveOfficialFactDto> facts
    ) {}
}
