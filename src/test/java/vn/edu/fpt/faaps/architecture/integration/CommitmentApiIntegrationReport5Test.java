package vn.edu.fpt.faaps.architecture.integration;

import static org.junit.jupiter.api.Assertions.*;

import java.net.CookieManager;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import vn.edu.fpt.faaps.auth.model.AuthAccount;

/**
 * Report 5 Commitment HTTP API Integration Tests (Spring Security + CSRF + Validation).
 * Closes missing 2 API tests (invalid input + missing permission) for FE-02, FE-04, FE-05, FE-07/FE-08.
 */
class CommitmentApiIntegrationReport5Test extends AdminApiConventionTestBase {

    @Test
    @DisplayName("FE-02 API [Abnormal/RBAC]: Admin course creation rejects invalid payload (400) and Student is forbidden (403)")
    void fe02AcademicDataRejectsInvalidInputAndEnforcesAdminRole() throws Exception {
        HttpClient admin = loginAsAdmin();
        HttpResponse<String> badCourse = postJson(admin, "/api/admin/courses",
                "{\"code\":\"\",\"name\":\"\",\"credits\":-1}");
        assertEquals(400, badCourse.statusCode(), badCourse.body());

        HttpClient student = loginAsRole("stu.fe02@fpt.edu.vn", "STUDENT");
        HttpResponse<String> forbidden = postJson(student, "/api/admin/courses",
                "{\"code\":\"SWP391\",\"name\":\"Project\",\"credits\":3}");
        assertEquals(403, forbidden.statusCode(), forbidden.body());
    }

    @Test
    @DisplayName("FE-04 API [Abnormal/RBAC]: Study plan endpoints reject unauthenticated access (401) and wrong role (403)")
    void fe04StudyPlanningEnforcesAuthAndRoleBoundaries() throws Exception {
        HttpClient anon = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
        HttpResponse<String> unauth = get(anon, "/api/student/study-plans");
        assertEquals(401, unauth.statusCode(), unauth.body());

        HttpClient student = loginAsRole("stu.fe04@fpt.edu.vn", "STUDENT");
        HttpResponse<String> forbiddenAdvisor = get(student, "/api/advisor/study-plans");
        assertEquals(403, forbiddenAdvisor.statusCode(), forbiddenAdvisor.body());
    }

    @Test
    @DisplayName("FE-05 API [Abnormal/RBAC]: Appointment endpoints reject invalid booking/status (400) and cross-role access (403)")
    void fe05AppointmentsRejectInvalidInputAndEnforceRoles() throws Exception {
        HttpClient student = loginAsRole("stu.fe05@fpt.edu.vn", "STUDENT");
        HttpResponse<String> badBooking = postJson(student, "/api/student/appointments", "{}");
        assertTrue(badBooking.statusCode() == 400 || badBooking.statusCode() == 422,
                "Expected 400/422 for empty booking payload, got " + badBooking.statusCode() + ": " + badBooking.body());

        HttpResponse<String> forbiddenAdvisor = get(student, "/api/advisor/appointments");
        assertEquals(403, forbiddenAdvisor.statusCode(), forbiddenAdvisor.body());
    }

    @Test
    @DisplayName("FE-07/FE-08 API [Abnormal/RBAC]: At-risk & assignment endpoints reject invalid input (400) and Student access (403)")
    void fe07Fe08MonitoringAndAssignmentEnforceValidationAndRoles() throws Exception {
        HttpClient admin = loginAsAdmin();
        HttpResponse<String> badAssign = postJson(admin, "/api/admin/assignments/assign", "{}");
        assertTrue(badAssign.statusCode() == 400 || badAssign.statusCode() == 422,
                "Expected 400/422 for empty assignment payload, got " + badAssign.statusCode() + ": " + badAssign.body());

        HttpClient student = loginAsRole("stu.fe08@fpt.edu.vn", "STUDENT");
        assertEquals(403, get(student, "/api/advisor/at-risk").statusCode());
        assertEquals(403, get(student, "/api/admin/assignments/summary").statusCode());
    }

    private HttpClient loginAsRole(String email, String role) throws Exception {
        HttpClient client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
        AuthAccount acc = new AuthAccount(UUID.randomUUID(), email, role + " User",
                role, "ACTIVE", passwordEncoder.encode("secret"));
        accountStore.account.set(acc);
        HttpResponse<String> login = postJson(client, "/api/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"secret\"}");
        assertEquals(200, login.statusCode(), login.body());
        return client;
    }
}
