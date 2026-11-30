package vn.edu.fpt.faaps.academic.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import vn.edu.fpt.faaps.academic.dto.TranscriptDtos.ImportRow;
import vn.edu.fpt.faaps.academic.service.StudentFlmPreferencesService.ComboOption;
import vn.edu.fpt.faaps.academic.service.StudentFlmPreferencesService.NamedOption;
import vn.edu.fpt.faaps.academic.service.StudentFlmPreferencesService.SlotCourse;

class StudentTranscriptPreferencesTest {
    private JdbcTemplate jdbc;
    private StudentFlmPreferencesService preferences;
    private FlmSubjectGroupService groups;
    private final UUID student = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:transcript-prefs-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE majors(id VARCHAR(36), code VARCHAR(20))");
        jdbc.execute("CREATE TABLE students(user_id VARCHAR(36), major_id VARCHAR(36))");
        jdbc.execute("CREATE TABLE courses(id VARCHAR(36), code VARCHAR(50))");
        jdbc.execute("CREATE TABLE student_course_records(student_id VARCHAR(36), course_id VARCHAR(36), semester_id VARCHAR(36), attempt_number INT, status VARCHAR(20))");
        jdbc.update("INSERT INTO majors VALUES ('major', 'SE')");
        jdbc.update("INSERT INTO students VALUES (?, 'major')", student.toString());
        groups = mock(FlmSubjectGroupService.class);
        when(groups.findCombosFor("SE", null)).thenReturn(List.of(group("IC", "IC101"), group("DOTNET", "NET101")));
        when(groups.findPhysicalEdCombos()).thenReturn(List.of(group("PHE_VOV", "VOV101"), group("PHE_OTHER", "PE101")));
        when(groups.findInstruments()).thenReturn(List.of(new NamedOption("TMI101", "A"), new NamedOption("TMI201", "B")));
        preferences = new StudentFlmPreferencesService(jdbc, groups);
    }

    @Test
    void transcriptOverridesConflictingChoicesAndLaterStaleSaves() {
        preferences.save(student, "SE", "IC", "EXEMPT", "OTHER", "PHE_OTHER");
        addRecord("NET101", "PASSED");
        addRecord("VOV101", "EXEMPTED");
        addRecord("TMI101", "IN_PROGRESS");
        preferences.synchronizeAcademicInfo(student, "SE");
        var result = preferences.get(student, "SE");
        assertEquals("DOTNET", result.comboCode());
        assertEquals("PHE_VOV", result.physicalEducation());
        // Two catalog versions of the same instrument family are ambiguous; do not guess.
        assertEquals("OTHER", result.musicalInstrument());
        var saved = preferences.save(student, "SE", "IC", "EXEMPT", null, "PHE_OTHER");
        assertEquals("DOTNET", saved.comboCode());
        assertEquals("PHE_VOV", saved.physicalEducation());
        assertEquals("EXEMPT", saved.englishPrep());
    }

    @Test
    void transcriptFirstDetectsOnlyUnambiguousOptions() {
        when(groups.findInstruments()).thenReturn(List.of(new NamedOption("TMI101", "A"), new NamedOption("TMJ101", "B")));
        addRecord("NET101", "PASSED");
        addRecord("VOV101", "PASSED");
        addRecord("TMJ101", "PASSED");
        var result = preferences.save(student, "SE", null, null, null, null);
        assertEquals("DOTNET", result.comboCode());
        assertEquals("PHE_VOV", result.physicalEducation());
        assertEquals("TMJ101", result.musicalInstrument());
    }

    @Test
    void sharedOrContradictoryComboEvidenceDoesNotGuess() {
        when(groups.findCombosFor("SE", null)).thenReturn(List.of(group("IC", "SHARED"), group("DOTNET", "SHARED")));
        addRecord("SHARED", "PASSED");
        assertNull(preferences.save(student, "SE", null, null, null, null).comboCode());
        when(groups.findCombosFor("SE", null)).thenReturn(List.of(group("IC", "IC101"), group("DOTNET", "NET101")));
        addRecord("IC101", "PASSED");
        addRecord("NET101", "PASSED");
        assertEquals("MANUAL", preferences.save(student, "SE", "MANUAL", null, null, null).comboCode());
    }

    @Test
    void withdrawnCoursesAreNotEvidenceAndNoMajorDefersComboDetection() {
        addRecord("IC101", "WITHDRAWN");
        assertNull(preferences.save(student, "SE", null, null, null, null).comboCode());
        addRecord("NET101", "PASSED");
        assertNull(preferences.save(student, null, null, null, null, null).comboCode());
        preferences.synchronizeAcademicInfo(student, "SE");
        assertEquals("DOTNET", preferences.get(student, "SE").comboCode());
    }

    @Test
    void instrumentFallbackPreservesEvidenceAndActivationReplacesIt() {
        when(groups.findInstruments()).thenReturn(List.of(new NamedOption("TMI101", "A"), new NamedOption("TMJ101", "B")));
        addRecord("TMI_ELE", "PASSED");
        var rows = List.of(new ImportRow(2, "TMI101", "FA2026", null, "PASSED", 1, "TMI_ELE", "semester", null));
        preferences.synchronizeTranscript(student, rows, false);
        assertEquals("TMI101", preferences.get(student, "SE").musicalInstrument());
        preferences.synchronizeTranscript(student, List.of(), true);
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM student_transcript_choice_evidence", Integer.class));
    }

    @Test
    void parserKeepsConcreteInstrumentWhenCatalogUsesPlaceholder() {
        jdbc.execute("CREATE TABLE semesters(id VARCHAR(36), code VARCHAR(20))");
        jdbc.update("INSERT INTO courses VALUES ('instrument', 'TMI_ELE')");
        jdbc.update("INSERT INTO semesters VALUES ('semester', 'FA2026')");
        var row = new TranscriptWorkbookParser(jdbc).validateRow(2, "TMI101", "FA2026", "", "PASSED", "1", new HashSet<>());
        assertNull(row.error());
        assertEquals("instrument", row.courseId());
        assertEquals("TMI101", row.courseCode());
    }

    private void addRecord(String code, String status) {
        jdbc.update("INSERT INTO courses VALUES (?, ?)", code, code);
        jdbc.update("INSERT INTO student_course_records VALUES (?, ?, 'semester', 1, ?)", student.toString(), code, status);
    }

    private static ComboOption group(String code, String course) {
        return new ComboOption(code, code, List.of(new SlotCourse(course, course, 3)));
    }
}
