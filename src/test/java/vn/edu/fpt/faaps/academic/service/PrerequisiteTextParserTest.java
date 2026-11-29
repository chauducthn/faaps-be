package vn.edu.fpt.faaps.academic.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/** The Prerequisites cell of a course import, in the shapes FLM exports and people actually write. */
class PrerequisiteTextParserTest {
    private static final Function<String, String> CATALOG = CourseImportService.resolverFor(
            Set.of("ECI101", "IOT102", "MAE101", "PRO192", "PRF192", "CSD201", "CSD202", "DBI202", "SWE201C"));

    private static List<List<String>> groups(String cell) {
        return PrerequisiteTextParser.parse(cell, CATALOG).groups();
    }

    @Test
    void readsOneCodeEvenWithTheCourseNameAround() {
        assertEquals(List.of(List.of("ECI101")), groups("ECI101"));
        assertEquals(List.of(List.of("ECI101")),
                groups("ECI101 (Introduction to Electronic Components and Circuits)"));
        assertEquals(List.of(List.of("ECI101")), groups("Đạt ECI101"));
    }

    @Test
    void commasAndAndMeanAllRequired() {
        assertEquals(List.of(List.of("DBI202"), List.of("PRO192")), groups("DBI202, PRO192"));
        assertEquals(List.of(List.of("DBI202"), List.of("PRO192")), groups("DBI202 and PRO192"));
        assertEquals(List.of(List.of("DBI202"), List.of("PRO192")), groups("DBI202\nPRO192"));
    }

    @Test
    void orSlashAndHoacMeanAlternatives() {
        assertEquals(List.of(List.of("PRO192", "PRF192"), List.of("MAE101")), groups("PRO192 or PRF192, MAE101"));
        assertEquals(List.of(List.of("CSD201", "CSD202")), groups("CSD201/CSD202"));
        assertEquals(List.of(List.of("ECI101", "IOT102"), List.of("MAE101")), groups("Đạt ECI101 hoặc IOT102 và MAE101"));
    }

    @Test
    void resolvesDeliveryVariantsToTheCatalogCode() {
        assertEquals(List.of(List.of("IOT102"), List.of("SWE201C")), groups("IoT102t, SWE201"));
    }

    @Test
    void reportsCodesThatMatchNoCourse() {
        PrerequisiteTextParser.Parsed parsed = PrerequisiteTextParser.parse("XYZ999, ECI101", CATALOG);
        assertEquals(List.of(List.of("ECI101")), parsed.groups());
        assertEquals(List.of("XYZ999"), parsed.unknownCodes());
    }

    @Test
    void noneMeansNoPrerequisiteAndPlainTextIsFlagged() {
        PrerequisiteTextParser.Parsed none = PrerequisiteTextParser.parse("None", CATALOG);
        assertTrue(none.isEmpty());
        assertTrue(!none.noCodeText());
        assertTrue(PrerequisiteTextParser.parse("Không", CATALOG).isEmpty());

        PrerequisiteTextParser.Parsed text = PrerequisiteTextParser.parse("Completed 60 credits", CATALOG);
        assertTrue(text.isEmpty());
        assertTrue(text.noCodeText());
    }

    @Test
    void summarisesHowTheCellWasRead() {
        assertEquals("PRO192 or PRF192; MAE101",
                PrerequisiteTextParser.parse("PRO192 or PRF192, MAE101", CATALOG).summary());
    }
}
