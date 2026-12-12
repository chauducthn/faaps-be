package vn.edu.fpt.faaps.notification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import vn.edu.fpt.faaps.notification.service.FcmPushSender;
import vn.edu.fpt.faaps.notification.service.MobileDeviceService;
import vn.edu.fpt.faaps.notification.service.PushDispatcher;

class MobilePushTest {
    @TempDir
    Path folder;
    private JdbcTemplate jdbc;
    private MobileDeviceService devices;
    private PushDispatcher dispatcher;
    private HttpServer firebase;
    private final List<String> messages = new ArrayList<>();
    private int sendStatus = 200;
    private final UUID student = UUID.randomUUID();
    private final UUID advisor = UUID.randomUUID();

    @BeforeEach
    void setUp() throws Exception {
        DriverManagerDataSource source = new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE roles (id VARCHAR(36) PRIMARY KEY, code VARCHAR(20))");
        jdbc.execute("CREATE TABLE users (id VARCHAR(36) PRIMARY KEY, role_id VARCHAR(36), status VARCHAR(20))");
        jdbc.execute("CREATE TABLE notifications (id VARCHAR(36) PRIMARY KEY, recipient_user_id VARCHAR(36), "
                + "notification_type VARCHAR(20), title VARCHAR(255), message VARCHAR(500), action_url VARCHAR(500), "
                + "is_read BOOLEAN DEFAULT FALSE, created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)");
        jdbc.execute("CREATE TABLE mobile_devices (id VARCHAR(36) PRIMARY KEY, user_id VARCHAR(36), token TEXT, "
                + "token_hash CHAR(64) UNIQUE, platform VARCHAR(10), created_at TIMESTAMP, updated_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE push_deliveries (notification_id VARCHAR(36) PRIMARY KEY, sent_at TIMESTAMP)");
        jdbc.update("INSERT INTO roles VALUES ('s', 'STUDENT'), ('a', 'ADVISOR')");
        jdbc.update("INSERT INTO users VALUES (?, 's', 'ACTIVE'), (?, 'a', 'ACTIVE')",
                student.toString(), advisor.toString());

        firebase = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        firebase.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean isToken = path.equals("/token");
            if (!isToken) {
                assertEquals("/v1/projects/demo/messages:send", path);
                assertEquals("Bearer abc", exchange.getRequestHeaders().getFirst("Authorization"));
                messages.add(body);
            }
            byte[] reply = (isToken ? "{\"access_token\":\"abc\",\"expires_in\":3600}" : "{}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(isToken ? 200 : sendStatus, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        firebase.start();
        devices = new MobileDeviceService(jdbc);
        dispatcher = new PushDispatcher(jdbc, new FcmPushSender(credentials().toString(), url("")));
    }

    @AfterEach
    void stop() {
        firebase.stop(0);
    }

    private String url(String path) {
        return "http://127.0.0.1:" + firebase.getAddress().getPort() + path;
    }

    private Path credentials() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        String pem = "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder().encodeToString(
                generator.generateKeyPair().getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n";
        Path file = folder.resolve("firebase.json");
        Files.writeString(file, new ObjectMapper().writeValueAsString(Map.of("project_id", "demo",
                "client_email", "push@demo.test", "private_key", pem, "token_uri", url("/token"))));
        return file;
    }

    private String notify(UUID recipient) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO notifications (id, recipient_user_id, notification_type, title, message) "
                + "VALUES (?, ?, 'WARNING', 'Attendance', 'Check your attendance')", id, recipient.toString());
        return id;
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    @Test
    void eachNewStudentNotificationIsPushedOnce() {
        notify(student); // written before the phone signed in: not pushed
        jdbc.update("UPDATE notifications SET created_at = TIMESTAMPADD(MINUTE, -5, CURRENT_TIMESTAMP)");
        devices.register(student, "phone-1", "android");
        devices.register(advisor, "phone-2", "IOS");
        notify(student);
        notify(advisor); // the app is for students only

        dispatcher.dispatch();
        dispatcher.dispatch();

        assertEquals(1, messages.size());
        assertTrue(messages.get(0).contains("phone-1"));
        assertTrue(messages.get(0).contains("Check your attendance"));
    }

    @Test
    void aFailedPushIsRetriedUntilItSucceeds() {
        devices.register(student, "phone-1", "ANDROID");
        notify(student);
        sendStatus = 500;
        dispatcher.dispatch();
        assertEquals(0, count("push_deliveries"));

        sendStatus = 200;
        dispatcher.dispatch();

        assertEquals(2, messages.size());
        assertEquals(1, count("push_deliveries"));
    }

    @Test
    void aTokenFirebaseNoLongerKnowsIsForgotten() {
        devices.register(student, "gone", "ANDROID");
        notify(student);
        sendStatus = 404;

        dispatcher.dispatch();

        assertEquals(0, count("mobile_devices"));
    }

    @Test
    void aPhoneBelongsToTheLastAccountThatRegisteredIt() {
        devices.register(student, "shared", "ANDROID");
        devices.register(advisor, "shared", "ANDROID");
        devices.unregister(student, "shared"); // not the student's any more
        assertEquals(1, count("mobile_devices"));
        devices.unregister(advisor, "shared");
        assertEquals(0, count("mobile_devices"));
        assertThrows(IllegalArgumentException.class, () -> devices.register(student, " ", "ANDROID"));
        assertThrows(IllegalArgumentException.class, () -> devices.register(student, "t", "WEB"));
    }

    @Test
    void pushStaysOffWithoutCredentials() throws IOException {
        assertFalse(new FcmPushSender("", url("")).isEnabled());
        assertFalse(new FcmPushSender(folder.resolve("missing.json").toString(), url("")).isEnabled());
    }
}
