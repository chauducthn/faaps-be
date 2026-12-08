package vn.edu.fpt.faaps.ai.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.LocalDate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import vn.edu.fpt.faaps.ai.dto.AiKnowledgeDtos.ExtractedFactsPreviewDto;

class AiKnowledgeDocumentExtractorTest {

    private GeminiVisionClient vision;
    private AiKnowledgeDocumentExtractor extractor;

    @BeforeEach
    void setUp() {
        vision = mock(GeminiVisionClient.class);
        when(vision.isConfigured()).thenReturn(true);
        extractor = new AiKnowledgeDocumentExtractor(vision, null, null);
    }

    @Test
    void extractsFactsFromMarkdownFencedJsonWithDefaultsAndNormalization() {
        String aiJson = """
                ```json
                [
                  {
                    "category": "regulation",
                    "courseCode": "mma301",
                    "title": "MMA301 PE Exam Platform",
                    "content": "MMA301 Practical Exam uses PEA / Lab submission; no AI tools allowed.",
                    "effectiveFrom": "2026-09-01",
                    "validUntil": null
                  },
                  {
                    "category": "UNKNOWN_CAT",
                    "courseCode": "GENERAL",
                    "title": "EOS Exam Scope",
                    "content": "EOS Client is used only for multiple-choice FE exams.",
                    "effectiveFrom": null,
                    "validUntil": "2026-12-31"
                  },
                  {
                    "category": "REGULATION",
                    "courseCode": "MMA301",
                    "title": "MMA301 PE Exam Platform",
                    "content": "Duplicate row should be skipped."
                  }
                ]
                ```
                """;
        when(vision.extractText(any(), any(), anyString(), any(), eq("application/pdf"))).thenReturn(aiJson);

        MockMultipartFile pdf = new MockMultipartFile(
                "file", "pe_schedule_FA2026.pdf", "application/pdf", "%PDF-1.4 sample".getBytes());

        ExtractedFactsPreviewDto result = extractor.extract(
                pdf, "https://fap.fpt.edu.vn/notice/123",
                LocalDate.of(2026, 9, 1), LocalDate.of(2026, 12, 31), "REGULATION");

        assertEquals("pe_schedule_FA2026.pdf", result.fileName());
        assertEquals(2, result.facts().size());
        assertTrue(result.warnings().isEmpty());

        var f1 = result.facts().get(0);
        assertEquals("REGULATION", f1.category());
        assertEquals("MMA301", f1.courseCode());
        assertEquals("https://fap.fpt.edu.vn/notice/123", f1.sourceUrl());
        assertEquals(LocalDate.of(2026, 9, 1), f1.effectiveFrom());
        assertEquals(LocalDate.of(2026, 12, 31), f1.validUntil());

        var f2 = result.facts().get(1);
        assertEquals("REGULATION", f2.category());
        assertNull(f2.courseCode());
        assertEquals(LocalDate.of(2026, 9, 1), f2.effectiveFrom());
        assertEquals(LocalDate.of(2026, 12, 31), f2.validUntil());
    }

    @Test
    void rejectsUnsupportedFileTypesAndInvalidSourceUrls() {
        MockMultipartFile txt = new MockMultipartFile("file", "notes.txt", "text/plain", "hello".getBytes());
        assertThrows(IllegalArgumentException.class,
                () -> extractor.extract(txt, null, null, null, null));

        MockMultipartFile png = new MockMultipartFile("file", "notice.png", "image/png", new byte[] {1, 2, 3});
        assertThrows(IllegalArgumentException.class,
                () -> extractor.extract(png, "ftp://invalid.local/doc", null, null, null));
    }

    @Test
    void handlesEmptyArrayWithWarning() {
        when(vision.extractText(any(), any(), anyString(), any(), eq("image/png"))).thenReturn("[]");
        MockMultipartFile png = new MockMultipartFile("file", "blank.png", "image/png", new byte[] {1, 2, 3});

        ExtractedFactsPreviewDto result = extractor.extract(png, null, null, null, "SCHEDULE");
        assertTrue(result.facts().isEmpty());
        assertFalse(result.warnings().isEmpty());
    }
}
