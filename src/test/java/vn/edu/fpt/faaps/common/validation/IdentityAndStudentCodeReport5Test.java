package vn.edu.fpt.faaps.common.validation;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Report 5 Unit Tests — Module 1: Identity & Student Code Validation (common/validation).
 * Baseline: faaps-be commit e44cfbf (Very Unlikely to change).
 */
class IdentityAndStudentCodeReport5Test {

    @Test
    @DisplayName("UT-VAL-001 [N]: IdentityInput.studentCode trims and uppercases valid student ID")
    void studentCodeNormalizesValidInput() {
        assertEquals("SE173012", IdentityInput.studentCode("  se173012  "));
    }

    @Test
    @DisplayName("UT-VAL-002 [B]: IdentityInput.studentCode accepts 01/22/99 while StudentCodeValidator restricts cohort to 01-22")
    void studentCodeCohortBoundariesAndValidatorDiscrepancy() {
        assertEquals("SE010000", IdentityInput.studentCode("SE010000"));
        assertEquals("SE229999", IdentityInput.studentCode("SE229999"));
        // White-box boundary finding: IdentityInput accepts any 6 digits, whereas StudentCodeValidator enforces 01-22 + campus/group
        assertEquals("SE990001", IdentityInput.studentCode("SE990001"));

        assertTrue(StudentCodeValidator.isValidFormat("SE010000"));
        assertTrue(StudentCodeValidator.isValidFormat("QE229999"));
        assertFalse(StudentCodeValidator.isValidFormat("SE000001"));
        assertFalse(StudentCodeValidator.isValidFormat("SE230001"));
        assertFalse(StudentCodeValidator.isValidFormat("SE990001"));
        assertFalse(StudentCodeValidator.isValidFormat("XE180001"));
    }

    @Test
    @DisplayName("UT-VAL-003 [A]: IdentityInput.studentCode rejects null, blank, wrong length, and non-letter prefixes")
    void studentCodeRejectsInvalidFormats() {
        assertThrows(IllegalArgumentException.class, () -> IdentityInput.studentCode(null));
        assertThrows(IllegalArgumentException.class, () -> IdentityInput.studentCode("   "));
        assertThrows(IllegalArgumentException.class, () -> IdentityInput.studentCode("SE17301"));
        assertThrows(IllegalArgumentException.class, () -> IdentityInput.studentCode("SE1730123"));
        assertThrows(IllegalArgumentException.class, () -> IdentityInput.studentCode("12173012"));
    }

    @Test
    @DisplayName("UT-VAL-004 [N]: IdentityInput.compactPhone normalizes spaced/dashed phones and allows null/blank")
    void compactPhoneNormalizesAndAllowsBlank() {
        assertEquals("0901234567", IdentityInput.compactPhone(" 0901 234-567 "));
        assertEquals("+84901234567", IdentityInput.compactPhone("+84 901-234-567"));
        assertNull(IdentityInput.compactPhone(null));
        assertNull(IdentityInput.compactPhone("   "));
    }

    @Test
    @DisplayName("UT-VAL-005 [A]: IdentityInput.phone rejects punctuation-only and too-short/too-long digit counts")
    void phoneRejectsInvalidInputs() {
        assertThrows(IllegalArgumentException.class, () -> IdentityInput.phone("--------"));
        assertThrows(IllegalArgumentException.class, () -> IdentityInput.phone("1234567"));
        assertThrows(IllegalArgumentException.class, () -> IdentityInput.phone("0123456789012345"));
    }

    @Test
    @DisplayName("UT-VAL-006 [B]: IdentityInput.validRegistrationPassword enforces 8-72 chars with letter and digit")
    void registrationPasswordLengthAndComplexityBoundaries() {
        assertFalse(IdentityInput.validRegistrationPassword(null));
        assertFalse(IdentityInput.validRegistrationPassword("Abc1234")); // 7 chars
        assertTrue(IdentityInput.validRegistrationPassword("Abc12345")); // 8 chars (min boundary)
        assertTrue(IdentityInput.validRegistrationPassword("A" + "1".repeat(71))); // 72 chars (BCrypt max boundary)
        assertFalse(IdentityInput.validRegistrationPassword("A" + "1".repeat(72))); // 73 chars (exceeds max)
        assertFalse(IdentityInput.validRegistrationPassword("abcdefgh")); // no digit
        assertFalse(IdentityInput.validRegistrationPassword("12345678")); // no letter
    }

    @Test
    @DisplayName("UT-VAL-007 [N]: StudentCodeValidator.validateMajorAndCohortMatch accepts matching cohort regardless of campus prefix")
    void validateCohortMatchAcceptsMatchingCohort() {
        assertDoesNotThrow(() -> StudentCodeValidator.validateMajorAndCohortMatch("SE180405", "SE", "K18"));
        assertDoesNotThrow(() -> StudentCodeValidator.validateMajorAndCohortMatch("HE180405", "AI", "k18"));
        assertDoesNotThrow(() -> StudentCodeValidator.validateMajorAndCohortMatch("SE090001", "SE", "K9"));
    }

    @Test
    @DisplayName("UT-VAL-008 [A]: StudentCodeValidator.validateMajorAndCohortMatch rejects mismatched cohort")
    void validateCohortMatchRejectsMismatchedCohort() {
        assertThrows(IllegalArgumentException.class,
                () -> StudentCodeValidator.validateMajorAndCohortMatch("SE190102", "SE", "K18"));
    }

    @Test
    @DisplayName("UT-VAL-009 [B]: IdentityInput.fullName collapses inner spaces and enforces 2-255 char bounds")
    void fullNameBoundaries() {
        assertEquals("Nguyen Van A", IdentityInput.fullName("  Nguyen   Van\tA  "));
        assertEquals("An", IdentityInput.fullName("An"));
        assertEquals("A".repeat(255), IdentityInput.fullName("A".repeat(255)));
        assertThrows(IllegalArgumentException.class, () -> IdentityInput.fullName("A"));
        assertThrows(IllegalArgumentException.class, () -> IdentityInput.fullName("A".repeat(256)));
    }
}
