package vn.medora.api;

import jakarta.validation.constraints.Min;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.bind.annotation.*;
import vn.medora.api.identity.AccountPrincipal;
import vn.medora.api.identity.PermissionGuard;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.text.Normalizer;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "server.address=127.0.0.1", "server.tomcat.accesslog.enabled=true", "debug=false",
    "logging.level.org.springframework=INFO", "logging.level.org.hibernate=INFO",
    "logging.level.org.springframework.jdbc=INFO",
    "server.tomcat.accesslog.directory=target/p1p2-access-logs", "server.tomcat.accesslog.buffered=false",
    "server.tomcat.accesslog.prefix=p1p2", "server.tomcat.accesslog.suffix=.log"
})
@Import(P1P2ContractsIT.ValidationProof.class)
class P1P2ContractsIT extends IntegrationSupport {
    @DynamicPropertySource
    static void absoluteAccessLogDirectory(DynamicPropertyRegistry properties) {
        properties.add("server.tomcat.accesslog.directory",
            () -> Path.of("target", "p1p2-access-logs").toAbsolutePath().toString());
    }
    @RestController
    @RequestMapping("/api/facilities/{facility}/validation-proof")
    static class ValidationProof {
        private final PermissionGuard guard;
        ValidationProof(PermissionGuard guard) { this.guard = guard; }
        @GetMapping String validate(@PathVariable UUID facility, @RequestParam @Min(1) int count) {
            guard.require(facility, "patient.admin.read");
            return "valid";
        }
        @GetMapping("/unexpected") String unexpected(@PathVariable UUID facility) {
            guard.require(facility, "patient.admin.read");
            throw new IllegalStateException("SYNTHETIC-SENSITIVE-LOG-CANARY");
        }
    }

    @Test void assertionsProtectReadsAndWritesAndDoNotGrantPermissions() throws Exception {
        var missing = mvc.perform(get(url("/patients")).session(receptionistSession)).andReturn().getResponse();
        assertThat(missing.getStatus()).isEqualTo(409);
        assertThat(json.readTree(missing.getContentAsString()).get("error").asText()).isEqualTo("CONTEXT_MISMATCH");
        for (var builder : List.of(
            get(url("/patients")).header("X-Medora-Actor", doctor),
            get(url("/patients")).header("X-Medora-Facility", otherFacility),
            get(url("/patients")).header("X-Medora-Actor", "not-an-actor"))) {
            var rejected = ok(request(receptionistSession, builder, null), 409);
            assertThat(rejected.get("recovery").asText()).isEqualTo("REAUTHENTICATE");
            assertThat(rejected.toString()).doesNotContain(reception.toString(), doctor.toString(), facility.toString());
        }
        long before = jdbc.queryForObject("select count(*) from medora.patient where facility_id=?", Long.class, facility);
        ok(request(receptionistSession, post(url("/patients")).header("X-Medora-Actor", doctor),
            patientInput("Must not be created")), 409);
        assertThat(jdbc.queryForObject("select count(*) from medora.patient where facility_id=?", Long.class, facility)).isEqualTo(before);
        ok(request(adminSession, get(url("/patients")), null), 403);
        ok(request(receptionistSession, get("/api/facilities/" + otherFacility + "/patients"), null), 403);
        for (String path : List.of("/api/facilities/" + facility + ";scope=other/patients",
            "/api/facilities/" + facility + "%2Fother/patients")) {
            int status = mvc.perform(get(path).session(receptionistSession)
                .header("X-Medora-Actor", reception).header("X-Medora-Facility", facility))
                .andReturn().getResponse().getStatus();
            assertThat(status).isBetween(400, 499);
        }
    }

    @Test void bodyAndParameterValidationAre422WhileMalformedTransportIs400() throws Exception {
        var input = patientInput("Synthetic validation");
        input.remove("fullName");
        var rejected = ok(request(receptionistSession, post(url("/patients")), input), 422);
        assertThat(rejected.get("fieldErrors").has("fullName")).isTrue();
        assertThat(rejected.get("traceId").asText()).matches("[0-9a-f-]{36}");
        assertThat(rejected.get("recovery").asText()).isEqualTo("EDIT");
        ok(request(receptionistSession, get(url("/validation-proof")).param("count", "0"), null), 422);
        ok(request(receptionistSession, get(url("/validation-proof")).param("count", "not-a-number"), null), 400);
        ok(request(receptionistSession, get(url("/validation-proof")), null), 400);
        ok(request(receptionistSession, post(url("/patients")).contentType("application/json").content("{"), null), 400);
        ok(request(receptionistSession, post(url("/patients/search")).contentType("text/plain").content("SYNTHETIC-PRIVATE-BODY"), null), 415);
        ok(request(receptionistSession, get(url("/patients")).accept("application/xml"), null), 406);
        assertThat(jdbc.queryForObject("select count(*) from medora.patient where facility_id=?", Long.class, facility)).isZero();
    }

    @Test void adminPermissionsAndDuplicateHeadersKeepTheSameContextContract() throws Exception {
        String accounts = "/api/admin/facilities/" + facility + "/accounts";
        ok(request(adminSession, get(accounts), null), 200);
        assertThat(mvc.perform(get(accounts).session(adminSession)).andReturn().getResponse().getStatus()).isEqualTo(409);
        ok(request(adminSession, get(accounts).header("X-Medora-Facility", otherFacility), null), 409);
        var permissions = get("/api/auth/permissions").param("facilityId", facility.toString());
        ok(request(receptionistSession, permissions, null), 200);
        ok(request(receptionistSession, get("/api/auth/permissions").param("facilityId", facility.toString())
            .header("X-Medora-Actor", doctor), null), 409);
        for (String header : List.of("X-Medora-Actor", "X-Medora-Facility")) {
            String value = header.endsWith("Actor") ? reception.toString() : facility.toString();
            ok(request(receptionistSession, get(url("/patients")).header(header, value, value), null), 409);
        }
    }

    @Test void unexpectedFailuresLogOnlyTheClassAndMatchingTraceReference() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(vn.medora.api.identity.ApiExceptionHandler.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start(); logger.addAppender(appender);
        try {
            var result = ok(request(receptionistSession, get(url("/validation-proof/unexpected")), null), 500);
            assertThat(result.toString()).doesNotContain("SYNTHETIC-SENSITIVE-LOG-CANARY");
            assertThat(appender.list).hasSize(1);
            assertThat(appender.list.getFirst().getFormattedMessage()).contains("java.lang.IllegalStateException", result.get("traceId").asText())
                .doesNotContain("SYNTHETIC-SENSITIVE-LOG-CANARY");
            assertThat(appender.list.getFirst().getThrowableProxy()).isNull();
        } finally { logger.detachAppender(appender); appender.stop(); }
    }

    @Test void normalizedBodySearchIsBoundedAndDoesNotEnterAuditOrIdempotencyStorage() throws Exception {
        String name = "Nguyễn Thị " + suffix;
        patient(name);
        String query = Normalizer.normalize("Nguyễn", Normalizer.Form.NFD);
        var result = ok(request(receptionistSession, post(url("/patients/search")),
            Map.of("q", query, "page", 0, "size", 20)), 200);
        assertThat(result.get("items").size()).isEqualTo(1);
        ok(request(receptionistSession, post(url("/patients/search")), Map.of("q", "a", "page", 0, "size", 20)), 422);
        ok(request(receptionistSession, post(url("/patients/search")), Map.of("q", "a".repeat(161), "page", 0, "size", 20)), 422);
        ok(request(receptionistSession, post(url("/patients/search")), Map.of("q", "", "page", 0, "size", 101)), 422);
        assertThat(jdbc.queryForObject("select count(*) from medora.request_result where facility_id=?", Long.class, facility)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from medora.audit_event e where facility_id=? and row_to_json(e)::text like ?",
            Long.class, facility, "%" + name + "%")).isZero();
        assertThat(jdbc.queryForObject("select count(*) from medora.audit_event e where facility_id=? and row_to_json(e)::text like ?",
            Long.class, facility, "%" + query + "%")).isZero();
    }

    @Test void realAccessLogsExcludeLegacyQueryTermsAndPostBodies() throws Exception {
        String nonce = "sensitive-search-" + UUID.randomUUID();
        var client = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
        String base = "http://127.0.0.1:" + port;
        var csrf = json.readTree(client.send(HttpRequest.newBuilder(URI.create(base + "/api/auth/csrf")).GET().build(),
            HttpResponse.BodyHandlers.ofString()).body());
        var login = client.send(HttpRequest.newBuilder(URI.create(base + "/api/auth/login"))
            .header(csrf.get("headerName").asText(), csrf.get("token").asText())
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString("username=rec." + suffix + "&password="
                + URLEncoder.encode(PASSWORD, StandardCharsets.UTF_8))).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(login.statusCode()).isEqualTo(204);
        var rejected = client.send(HttpRequest.newBuilder(URI.create(base + url("/patients") + "?q=" + nonce))
            .header("X-Medora-Actor", reception.toString()).header("X-Medora-Facility", facility.toString()).GET().build(),
            HttpResponse.BodyHandlers.ofString());
        assertThat(rejected.statusCode()).isEqualTo(400);
        csrf = json.readTree(client.send(HttpRequest.newBuilder(URI.create(base + "/api/auth/csrf")).GET().build(),
            HttpResponse.BodyHandlers.ofString()).body());
        var search = client.send(HttpRequest.newBuilder(URI.create(base + url("/patients/search")))
            .header("X-Medora-Actor", reception.toString()).header("X-Medora-Facility", facility.toString())
            .header(csrf.get("headerName").asText(), csrf.get("token").asText()).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("q", nonce, "page", 0, "size", 20)))).build(),
            HttpResponse.BodyHandlers.ofString());
        assertThat(search.statusCode()).isEqualTo(200);
        StringBuilder logs = new StringBuilder();
        try (var files = Files.list(Path.of("target", "p1p2-access-logs"))) {
            for (var file : files.filter(Files::isRegularFile).toList()) { logs.append(Files.readString(file)); }
        }
        assertThat(logs.toString()).contains(url("/patients"), url("/patients/search")).doesNotContain(nonce, PASSWORD, "?q=");
    }

    @Test void concurrentBookingRetriesCreateOneRowAndStatusReadsNeverCreateAnother() throws Exception {
        var resources = resources();
        UUID patient = patient("Concurrent booking recovery");
        var body = booking(patient, resources.room(), resources.service(), resources.at());
        var otherSession = login("rec." + suffix);
        String key = "concurrent-booking-recovery";
        var gate = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> { gate.await(); return request(receptionistSession,
                post(url("/appointments")).header("Idempotency-Key", key), body); });
            var second = executor.submit(() -> { gate.await(); return request(otherSession,
                post(url("/appointments")).header("Idempotency-Key", key), body); });
            gate.countDown();
            var firstResult = ok(first.get(30, TimeUnit.SECONDS), 201);
            var secondResult = ok(second.get(30, TimeUnit.SECONDS), 201);
            assertThat(id(firstResult)).isEqualTo(id(secondResult));
        }
        assertThat(jdbc.queryForObject("select count(*) from medora.appointment where facility_id=?", Long.class, facility)).isEqualTo(1);
        var recorded = ok(request(receptionistSession, get(url("/appointments/requests/" + key)), null), 200);
        assertThat(recorded.get("status").asText()).isEqualTo("RECORDED");
        assertThat(recorded.get("result").has("requestHash")).isFalse();
        assertThat(ok(request(receptionistSession, get(url("/appointments/requests/not-recorded-key")), null), 200)
            .get("status").asText()).isEqualTo("UNKNOWN");
        assertThat(jdbc.queryForObject("select count(*) from medora.appointment where facility_id=?", Long.class, facility)).isEqualTo(1);
    }
}
