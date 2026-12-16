package vn.medora.api;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import tools.jackson.databind.json.JsonMapper;
import vn.medora.api.identity.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;

/** Test classpath only: creates a fresh synthetic clinic, never a demo datasource. */
public final class BrowserFixtureServer {
    private static final String PASSWORD = "SyntheticBrowser!2026";

    public static void main(String[] args) throws Exception {
        Path target = Path.of("target").toAbsolutePath().normalize();
        Path output = Path.of(args[0]).toAbsolutePath().normalize();
        if (!output.startsWith(target)) { throw new IllegalArgumentException("Fixture output must be under target"); }
        Path root = Files.createTempDirectory("medora-browser-postgres-");
        try (var postgres = EmbeddedPostgres.builder().setOverrideWorkingDirectory(root.resolve("bin").toFile())
            .setDataDirectory(root.resolve("data")).setServerConfig("listen_addresses", "127.0.0.1").start()) {
            String jdbcUrl;
            try (var connection = postgres.getPostgresDatabase().getConnection()) {
                jdbcUrl = connection.getMetaData().getURL();
            }
            try (var context = SpringApplication.run(MedoraApplication.class,
                "--server.address=127.0.0.1", "--server.port=0", "--spring.profiles.active=browser-test",
                "--debug=false", "--logging.level.org.springframework=INFO", "--server.servlet.session.cookie.secure=false",
                "--spring.datasource.url=" + jdbcUrl, "--spring.datasource.username=postgres", "--spring.datasource.password=",
                "--medora.storage.driver=filesystem", "--medora.storage.path=" + root.resolve("attachments"),
                "--medora.notifications.poll-ms=1000")) {
                var facilities = context.getBean(FacilityRepository.class);
                var accounts = context.getBean(UserAccountRepository.class);
                var roles = context.getBean(RoleRepository.class);
                var assignments = context.getBean(UserRoleAssignmentRepository.class);
                var encoder = context.getBean(PasswordEncoder.class);
                var clinic = facilities.saveAndFlush(new Facility("QA-UAT", "Synthetic QA Clinic"));
                Map<String, UUID> people = new LinkedHashMap<>();
                for (var entry : Map.ofEntries(
                    Map.entry("admin", "SYSTEM_ADMINISTRATOR"), Map.entry("reception", "RECEPTIONIST"),
                    Map.entry("doctor", "DOCTOR"), Map.entry("nurse", "NURSE"), Map.entry("manager", "CLINIC_MANAGER"),
                    Map.entry("pharm", "PHARMACIST"), Map.entry("otherpharm", "PHARMACIST"), Map.entry("otherdoctor", "DOCTOR"),
                    Map.entry("tech", "TECHNICIAN"), Map.entry("othertech", "TECHNICIAN"),
                    Map.entry("registrar", "AUTHORIZED_REGISTRAR"), Map.entry("auditor", "AUDITOR"),
                    Map.entry("cashier", "CASHIER"), Map.entry("finance", "FINANCE"), Map.entry("reviewer", "FINANCE")).entrySet()) {
                    var account = accounts.saveAndFlush(new UserAccount("qa." + entry.getKey(),
                        "Synthetic " + entry.getKey(), encoder.encode(PASSWORD)));
                    assignments.saveAndFlush(new UserRoleAssignment(account, roles.findById(entry.getValue()).orElseThrow(), clinic));
                    people.put(entry.getKey(), account.getId());
                }
                var jdbc = context.getBean(JdbcTemplate.class);
                jdbc.update("insert into medora.staff_schedule(id,facility_id,provider_id,kind,starts_at,ends_at) values(?,?,?,'WORK',?,?)",
                    UUID.randomUUID(),clinic.getId(),people.get("tech"),java.sql.Timestamp.from(Instant.now().minusSeconds(7200)),
                    java.sql.Timestamp.from(Instant.now().plusSeconds(43200)));
                jdbc.update("update medora.user_account set email='qa.nurse@example.test' where id=?", people.get("nurse"));
                UUID room = UUID.randomUUID(), service = UUID.randomUUID();
                jdbc.update("insert into medora.room(id,facility_id,code,name,room_type,equipment) values(?,?,'P101','QA consultation room','CONSULTATION','')", room, clinic.getId());
                jdbc.update("insert into medora.clinic_service(id,facility_id,code,name,duration_minutes,buffer_minutes) values(?,?,'KHAM','QA consultation',20,10)", service, clinic.getId());
                jdbc.update("insert into medora.provider_service(facility_id,provider_id,service_id) values(?,?,?)", clinic.getId(), people.get("doctor"), service);
                Instant start = Instant.now().plusSeconds(3600).truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
                jdbc.update("insert into medora.staff_schedule(id,facility_id,provider_id,kind,starts_at,ends_at) values(?,?,?,'WORK',?,?)",
                    UUID.randomUUID(), clinic.getId(), people.get("doctor"), java.sql.Timestamp.from(start.minusSeconds(1800)), java.sql.Timestamp.from(start.plusSeconds(28800)));
                String token = args[1];
                int port = ((WebServerApplicationContext) context).getWebServer().getPort();
                var fixture = Map.of("kind", "isolated-synthetic-browser-fixture", "apiOrigin", "http://127.0.0.1:" + port,
                    "facilityId", clinic.getId(), "password", PASSWORD, "startsAt", start.toString(), "stopToken", token,
                    "actors", people, "roomId", room, "serviceId", service, "storagePath", root.resolve("attachments").toString());
                Path staging = Path.of(output + ".tmp");
                Files.writeString(staging, JsonMapper.builder().findAndAddModules().build().writeValueAsString(fixture));
                Files.move(staging, output, StandardCopyOption.ATOMIC_MOVE);
                Path stop = Path.of(output + ".stop");
                Instant deadline = Instant.now().plusSeconds(1200);
                while (Instant.now().isBefore(deadline)) {
                    if (Files.exists(stop) && Files.readString(stop).equals(token)) { break; }
                    Thread.sleep(250);
                }
            }
        }
    }
}
