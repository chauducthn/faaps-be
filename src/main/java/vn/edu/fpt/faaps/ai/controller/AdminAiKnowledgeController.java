package vn.edu.fpt.faaps.ai.controller;

import jakarta.validation.Valid;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import vn.edu.fpt.faaps.ai.dto.AdminAiConfigDtos.ApiResponse;
import vn.edu.fpt.faaps.ai.dto.AiKnowledgeDtos.BatchSaveOfficialFactsDto;
import vn.edu.fpt.faaps.ai.dto.AiKnowledgeDtos.ExtractedFactsPreviewDto;
import vn.edu.fpt.faaps.ai.dto.AiKnowledgeDtos.KnowledgeCandidateDto;
import vn.edu.fpt.faaps.ai.dto.AiKnowledgeDtos.OfficialFactDto;
import vn.edu.fpt.faaps.ai.dto.AiKnowledgeDtos.ReviewCandidateDto;
import vn.edu.fpt.faaps.ai.dto.AiKnowledgeDtos.SaveOfficialFactDto;
import vn.edu.fpt.faaps.ai.service.AiKnowledgeDocumentExtractor;
import vn.edu.fpt.faaps.ai.service.AiKnowledgeStore;
import vn.edu.fpt.faaps.auth.model.AuthSession;

/** Admin: the official facts the AI advisor may quote, and the review queue of what students shared. */
@RestController
@RequestMapping({"/api/admin/ai-knowledge", "/admin/ai-knowledge"})
public class AdminAiKnowledgeController {

    private final AiKnowledgeStore store;
    private final AiKnowledgeDocumentExtractor extractor;

    public AdminAiKnowledgeController(AiKnowledgeStore store) {
        this(store, null);
    }

    @Autowired
    public AdminAiKnowledgeController(AiKnowledgeStore store, AiKnowledgeDocumentExtractor extractor) {
        this.store = store;
        this.extractor = extractor;
    }

    @GetMapping("/facts")
    public ApiResponse<List<OfficialFactDto>> facts() {
        return ApiResponse.success(store.listFacts());
    }

    @PostMapping("/facts")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<OfficialFactDto> create(@Valid @RequestBody SaveOfficialFactDto dto,
            @AuthenticationPrincipal AuthSession actor) {
        return ApiResponse.success(store.saveFact(null, dto, actor == null ? null : actor.id()));
    }

    @PutMapping("/facts/{id}")
    public ApiResponse<OfficialFactDto> update(@PathVariable String id, @Valid @RequestBody SaveOfficialFactDto dto,
            @AuthenticationPrincipal AuthSession actor) {
        return ApiResponse.success(store.saveFact(id, dto, actor == null ? null : actor.id()));
    }

    @DeleteMapping("/facts/{id}")
    public ResponseEntity<Void> delete(@PathVariable String id) {
        store.deleteFact(id);
        return ResponseEntity.ok().build();
    }

    @GetMapping("/candidates")
    public ApiResponse<List<KnowledgeCandidateDto>> candidates(@RequestParam(required = false) String status) {
        return ApiResponse.success(store.listCandidates(status));
    }

    /** APPROVE turns the claim into an official fact (optionally reworded); REJECT closes it. */
    @PostMapping("/candidates/{id}/review")
    public ApiResponse<OfficialFactDto> review(@PathVariable String id, @Valid @RequestBody ReviewCandidateDto dto,
            @AuthenticationPrincipal AuthSession actor) {
        return ApiResponse.success(store.reviewCandidate(id, dto, actor == null ? null : actor.id()));
    }

    /** Extracts candidate official facts from an uploaded PDF/image announcement for admin preview before saving. */
    @PostMapping(value = "/extract", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<ExtractedFactsPreviewDto> extract(
            @RequestPart("file") MultipartFile file,
            @RequestParam(required = false) String sourceUrl,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate effectiveFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate validUntil,
            @RequestParam(required = false) String defaultCategory) {
        if (extractor == null) {
            throw new IllegalStateException("Document fact extractor is not available.");
        }
        return ApiResponse.success(extractor.extract(file, sourceUrl, effectiveFrom, validUntil, defaultCategory));
    }

    /** Saves a batch of admin-reviewed official facts atomically. */
    @PostMapping("/facts/batch")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<List<OfficialFactDto>> createBatch(@Valid @RequestBody BatchSaveOfficialFactsDto dto,
            @AuthenticationPrincipal AuthSession actor) {
        return ApiResponse.success(store.saveFactsBatch(dto.facts(), actor == null ? null : actor.id()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException ex) {
        return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> serviceError(IllegalStateException ex) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("message", ex.getMessage()));
    }
}
