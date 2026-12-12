package vn.edu.fpt.faaps.notification.service;

import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Pushes new in-app notifications to the student's phones. It reads the notifications table, so every
 * feature that writes a notification is covered without knowing about push.
 *
 * <p>A notification is marked only after it was delivered. One that keeps failing is retried until it
 * is an hour old. Assumes a single backend instance.
 */
@Component
public class PushDispatcher {
    private static final Logger log = LoggerFactory.getLogger(PushDispatcher.class);
    private static final int BATCH = 100;

    private final JdbcTemplate jdbc;
    private final FcmPushSender sender;

    public PushDispatcher(JdbcTemplate jdbc, FcmPushSender sender) {
        this.jdbc = jdbc;
        this.sender = sender;
    }

    @Scheduled(fixedDelayString = "${faaps.push.interval:15s}")
    public void dispatch() {
        if (!sender.isEnabled()) {
            return;
        }
        try {
            pending().forEach(this::deliver);
        } catch (DataAccessException exception) {
            log.warn("Push dispatch skipped: run sql/2026-12-12_mobile_push.sql if the tables are missing ({})",
                    exception.getClass().getSimpleName());
        }
    }

    /** Unread, recent, not yet pushed, and created after one of the student's phones was registered. */
    private List<Pending> pending() {
        return jdbc.query("""
                SELECT n.id, n.recipient_user_id, n.notification_type, n.title, n.message, n.action_url
                FROM notifications n
                JOIN users u ON u.id = n.recipient_user_id AND u.status = 'ACTIVE'
                JOIN roles r ON r.id = u.role_id AND r.code = 'STUDENT'
                WHERE n.is_read = FALSE
                  AND n.created_at >= TIMESTAMPADD(HOUR, -1, CURRENT_TIMESTAMP)
                  AND NOT EXISTS (SELECT 1 FROM push_deliveries p WHERE p.notification_id = n.id)
                  AND EXISTS (SELECT 1 FROM mobile_devices d
                              WHERE d.user_id = n.recipient_user_id AND d.created_at <= n.created_at)
                ORDER BY n.created_at
                LIMIT ?
                """, (rs, row) -> new Pending(rs.getString("id"), rs.getString("recipient_user_id"),
                rs.getString("notification_type"), rs.getString("title"), rs.getString("message"),
                rs.getString("action_url")), BATCH);
    }

    private void deliver(Pending notification) {
        Map<String, String> data = Map.of(
                "notificationId", notification.id(),
                "type", notification.type() == null ? "INFO" : notification.type(),
                "actionUrl", notification.actionUrl() == null ? "" : notification.actionUrl());
        for (String token : jdbc.queryForList("SELECT token FROM mobile_devices WHERE user_id = ?", String.class,
                notification.userId())) {
            FcmPushSender.Result result = sender.send(token, notification.title(), notification.message(), data);
            if (result == FcmPushSender.Result.SENT) {
                markDelivered(notification.id());
            } else if (result == FcmPushSender.Result.INVALID_TOKEN) {
                jdbc.update("DELETE FROM mobile_devices WHERE user_id = ? AND token = ?", notification.userId(), token);
            }
        }
    }

    private void markDelivered(String notificationId) {
        jdbc.update("""
                INSERT INTO push_deliveries (notification_id, sent_at)
                SELECT ?, CURRENT_TIMESTAMP FROM notifications n
                WHERE n.id = ? AND NOT EXISTS (SELECT 1 FROM push_deliveries p WHERE p.notification_id = ?)
                """, notificationId, notificationId, notificationId);
    }

    private record Pending(String id, String userId, String type, String title, String message, String actionUrl) {
    }
}
