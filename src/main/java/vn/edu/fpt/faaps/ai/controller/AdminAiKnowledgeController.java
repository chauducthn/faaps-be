package vn.edu.fpt.faaps.ai.controller;

import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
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
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.fpt.faaps.ai.dto.AdminAiConfigDtos.ApiResponse;
import vn.edu.fpt.faaps.ai.dto.AiKnowledgeDtos.KnowledgeCandidateDto;
import vn.edu.fpt.faaps.ai.dto.AiKnowledgeDtos.OfficialFactDto;
import vn.edu.fpt.faaps.ai.dto.AiKnowledgeDtos.ReviewCandidateDto;
import vn.edu.fpt.faaps.ai.dto.AiKnowledgeDtos.SaveOfficialFactDto;
import vn.edu.fpt.faaps.ai.service.AiKnowledgeStore;
import vn.edu.fpt.faaps.auth.model.AuthSession;

/** Admin: the official facts the AI advisor may quote, and the review queue of what students shared. */
@RestController
@RequestMapping({"/api/admin/ai-knowledge", "/admin/ai-knowledge"})
public class AdminAiKnowledgeController {

    private final AiKnowledgeStore store;

    public AdminAiKnowledgeController(AiKnowledgeStore store) {
        this.store = store;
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

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException ex) {
        return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
    }
}
