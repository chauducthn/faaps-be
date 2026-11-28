package vn.edu.fpt.faaps.ai.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import vn.edu.fpt.faaps.ai.dto.AiKnowledgeDtos.ReviewCandidateDto;
import vn.edu.fpt.faaps.ai.dto.AiKnowledgeDtos.SaveOfficialFactDto;

class AiKnowledgeStoreTest {

    private final JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:h2:mem:ai-knowledge-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
    private final AiKnowledgeStore store = new AiKnowledgeStore(jdbc);

    @Test
    void onlyCurrentOfficialFactsAreQuotableAndExpiredOnesAreFlagged() {
        LocalDate today = LocalDate.now(AiStudentJourneyContext.CAMPUS_ZONE);
        store.saveFact(null, new SaveOfficialFactDto("TUITION", "Tuition SP2027", "28,300,000 VND per term",
                null, "https://fpt.edu.vn/fees", null, today.plusMonths(3), true), null);
        store.saveFact(null, new SaveOfficialFactDto("TUITION", "Tuition FA2025", "27,300,000 VND", null, null, null,
                today.minusDays(1), true), null);
        store.saveFact(null, new SaveOfficialFactDto("COURSE_TIP", "JPD123 tip", "Practise kanji daily", "jpd123",
                null, null, null, true), null);

        StringBuilder sb = new StringBuilder();
        store.appendContext(sb, UUID.randomUUID(), Set.of());
        String context = sb.toString();

        assertTrue(context.contains("[TUITION] Tuition SP2027: 28,300,000 VND per term (source https://fpt.edu.vn/fees"),
                context);
        assertTrue(context.contains("OUTDATED FACTS (expired, never quote their figures): Tuition FA2025"), context);
        assertFalse(context.contains("27,300,000"), context);
        assertFalse(context.contains("kanji"), "Course tips only appear for the courses in question");

        sb.setLength(0);
        store.appendContext(sb, UUID.randomUUID(), Set.of("JPD123"));
        assertTrue(sb.toString().contains("[COURSE_TIP JPD123] JPD123 tip: Practise kanji daily"), sb.toString());
    }

    @Test
    void studentClaimsWaitForReviewAndCountDistinctStudents() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        store.addCandidate(a, "FACT_CLAIM", null, "Tuition is 28.3 million per term now", null);
        store.addCandidate(a, "FACT_CLAIM", null, "Tuition is 28.3 million per term now", null);
        store.addCandidate(b, "FACT_CLAIM", null, "Tuition went up to 28.3 million", null);

        var pending = store.listCandidates("PENDING");
        assertEquals(2, pending.size(), "The same student repeating a claim counts once");
        assertEquals(2, pending.get(0).studentCount());

        StringBuilder sb = new StringBuilder();
        store.appendContext(sb, a, Set.of());
        assertFalse(sb.toString().contains("28.3"), "Unreviewed claims never reach the model");

        var fact = store.reviewCandidate(pending.get(0).id(), new ReviewCandidateDto("APPROVE", "TUITION",
                "Tuition 2027", "28,300,000 VND per term", null, null), null);
        assertEquals("TUITION", fact.category());
        assertEquals(1, store.listCandidates("PENDING").size());
        assertEquals(List.of(fact.id()), store.listFacts().stream().map(f -> f.id()).toList());
    }

    @Test
    void memoriesBelongToOneStudent() {
        UUID a = UUID.randomUUID();
        store.remember(a, "Finished an internship at AWS in 2026");
        StringBuilder mine = new StringBuilder();
        store.appendContext(mine, a, Set.of());
        StringBuilder other = new StringBuilder();
        store.appendContext(other, UUID.randomUUID(), Set.of());
        assertTrue(mine.toString().contains("internship at AWS"));
        assertFalse(other.toString().contains("AWS"));
    }
}
