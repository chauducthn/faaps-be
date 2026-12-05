package vn.edu.fpt.faaps.notification.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import vn.edu.fpt.faaps.auth.model.AuthSession;
import vn.edu.fpt.faaps.notification.service.NotificationService;

/**
 * Report 5 Unit Tests — Module 8: Admin Notifications Access Control & Lifecycle (notification/controller).
 * Baseline: faaps-be commit e44cfbf (Unlikely to change; all 5 endpoints verified live in NotificationBell.tsx).
 */
class AdminNotificationControllerReport5Test {

    private AdminNotificationController controller;
    private AuthSession adminA;
    private AuthSession adminB;
    private UUID adminANotif1;

    @BeforeEach
    void setUp() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:notif-r5-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("""
                CREATE TABLE students (
                    user_id VARCHAR(36) PRIMARY KEY,
                    student_code VARCHAR(50),
                    curriculum_version_id VARCHAR(36)
                )
                """);
        jdbc.execute("""
                CREATE TABLE notifications (
                    id VARCHAR(36) PRIMARY KEY,
                    recipient_user_id VARCHAR(36) NOT NULL,
                    notification_type VARCHAR(30),
                    title VARCHAR(200),
                    message VARCHAR(500),
                    action_url VARCHAR(255),
                    related_student_id VARCHAR(36),
                    resolved_at TIMESTAMP NULL,
                    is_read BOOLEAN DEFAULT FALSE,
                    read_at TIMESTAMP NULL,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);

        adminA = new AuthSession(UUID.randomUUID(), "Admin A", "admina@fpt.edu.vn", "ADMIN", "ACTIVE");
        adminB = new AuthSession(UUID.randomUUID(), "Admin B", "adminb@fpt.edu.vn", "ADMIN", "ACTIVE");
        adminANotif1 = UUID.randomUUID();

        jdbc.update("""
                INSERT INTO notifications (id, recipient_user_id, notification_type, title, message, is_read)
                VALUES (?, ?, 'WARNING', 'Unread 1', 'Msg 1', FALSE),
                       (?, ?, 'INFO', 'Unread 2', 'Msg 2', FALSE),
                       (?, ?, 'INFO', 'Already Read', 'Msg 3', TRUE),
                       (?, ?, 'WARNING', 'Admin B Unread', 'Other user', FALSE)
                """,
                adminANotif1.toString(), adminA.id().toString(),
                UUID.randomUUID().toString(), adminA.id().toString(),
                UUID.randomUUID().toString(), adminA.id().toString(),
                UUID.randomUUID().toString(), adminB.id().toString());

        controller = new AdminNotificationController(jdbc, new NotificationService(jdbc));
    }

    @Test
    @DisplayName("UT-NTF-001 [N]: unreadCount returns only authenticated admin's unread notifications")
    void unreadCountIsScopedToAuthenticatedAdmin() {
        assertEquals(2L, controller.unreadCount(adminA).get("unreadCount"));
        assertEquals(1L, controller.unreadCount(adminB).get("unreadCount"));
    }

    @Test
    @DisplayName("UT-NTF-003 [A]: list rejects invalid page/size bounds and markRead cannot modify another admin's notification")
    void listValidatesBoundsAndMarkReadEnforcesOwnership() {
        assertThrows(IllegalArgumentException.class, () -> controller.list(adminA, false, -1, 20));
        assertThrows(IllegalArgumentException.class, () -> controller.list(adminA, false, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> controller.list(adminA, false, 0, 101));

        // Admin B tries to mark Admin A's notification as read -> must return updated=false
        Map<String, Boolean> crossUser = controller.markRead(adminB, adminANotif1);
        assertEquals(Boolean.FALSE, crossUser.get("updated"));
        assertEquals(2L, controller.unreadCount(adminA).get("unreadCount"));
    }

    @Test
    @DisplayName("UT-NTF-004 [N]: markAllRead marks only current admin's unread notifications as read")
    void markAllReadUpdatesOnlyCurrentAdmin() {
        Map<String, Integer> res = controller.markAllRead(adminA);
        assertEquals(2, res.get("updated"));
        assertEquals(0L, controller.unreadCount(adminA).get("unreadCount"));
        // Admin B remains untouched
        assertEquals(1L, controller.unreadCount(adminB).get("unreadCount"));
    }

    @Test
    @DisplayName("UT-NTF-005 [N]: clearAll deletes only current admin's notifications and preserves other admins")
    void clearAllDeletesOnlyCurrentAdminRows() {
        Map<String, Integer> deleted = controller.clearAll(adminA);
        assertEquals(3, deleted.get("deleted"));
        assertEquals(0L, controller.unreadCount(adminA).get("unreadCount"));
        // Admin B's unread notification is preserved
        assertEquals(1L, controller.unreadCount(adminB).get("unreadCount"));
    }
}
