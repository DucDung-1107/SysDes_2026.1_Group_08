package vn.medora.api;

import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

class AccountEmailIT extends IntegrationSupport {
    private String accountsUrl() { return "/api/admin/facilities/" + facility + "/accounts"; }

    private Map<String, Object> input(String username, String email) {
        var body = new LinkedHashMap<String, Object>();
        body.put("username", username + "." + suffix);
        body.put("displayName", "Synthetic email test");
        body.put("password", PASSWORD);
        body.put("roles", List.of("NURSE"));
        body.put("email", email);
        return body;
    }

    @Test void optionalEmailIsNormalizedAndNeverBecomesTheLoginIdentifier() throws Exception {
        String email = "Work." + suffix + "@EXAMPLE.COM";
        var account = ok(request(adminSession, post(accountsUrl()), input("email", "  " + email + "  ")), 201);
        assertThat(account.get("email").asText()).isEqualTo(email.toLowerCase(Locale.ROOT));
        assertThat(account.toString()).doesNotContain(PASSWORD, "passwordHash");
        assertThat(login("email." + suffix)).isNotNull();
        for (String blank : List.of("", "   ")) {
            var optional = ok(request(adminSession, post(accountsUrl()), input("blank" + blank.length(), blank)), 201);
            assertThat(optional.get("email").isNull()).isTrue();
        }
        var omitted = input("omitted", null);
        omitted.remove("email");
        assertThat(ok(request(adminSession, post(accountsUrl()), omitted), 201).get("email").isNull()).isTrue();
    }

    @Test void invalidAndDuplicateEmailsReturnSafeFieldErrorsWithoutWriting() throws Exception {
        var invalid = ok(request(adminSession, post(accountsUrl()), input("invalid", "not-an-email")), 422);
        assertThat(invalid.get("fieldErrors").get("email").asText()).isEqualTo("INVALID_EMAIL");
        assertThat(invalid.toString()).doesNotContain("not-an-email", PASSWORD);
        assertThat(accounts.findByUsername("invalid." + suffix)).isEmpty();
        String email = "duplicate." + suffix + "@example.com";
        ok(request(adminSession, post(accountsUrl()), input("first", email)), 201);
        var duplicate = ok(request(adminSession, post(accountsUrl()), input("second", email.toUpperCase(Locale.ROOT))), 409);
        assertThat(duplicate.get("fieldErrors").get("email").asText()).isEqualTo("EMAIL_ALREADY_EXISTS");
        assertThat(accounts.findByUsername("second." + suffix)).isEmpty();
    }

    @Test void updatesExcludeTheCurrentAccountAndCanClearEmail() throws Exception {
        String email = "update." + suffix + "@example.com";
        var first = ok(request(adminSession, post(accountsUrl()), input("first", email)), 201);
        var second = ok(request(adminSession, post(accountsUrl()), input("second", null)), 201);
        var unchanged = ok(request(adminSession, put(accountsUrl() + "/" + id(first)), Map.of(
            "displayName", "Updated name", "email", email.toUpperCase(Locale.ROOT), "status", "ACTIVE", "version", 0)), 200);
        var legacyUpdate = ok(request(adminSession, put(accountsUrl() + "/" + id(first)), Map.of(
            "displayName", "Legacy client update", "status", "ACTIVE", "version", unchanged.get("version").asLong())), 200);
        assertThat(legacyUpdate.get("email").asText()).isEqualTo(email);
        ok(request(adminSession, put(accountsUrl() + "/" + id(second)), Map.of(
            "displayName", "Must not persist", "email", email, "status", "ACTIVE", "version", 0)), 409);
        assertThat(accounts.findById(id(second)).orElseThrow().getDisplayName()).isEqualTo("Synthetic email test");
        var cleared = ok(request(adminSession, put(accountsUrl() + "/" + id(first)), Map.of(
            "displayName", "Updated name", "email", " ", "status", "ACTIVE", "version", legacyUpdate.get("version").asLong())), 200);
        assertThat(cleared.get("email").isNull()).isTrue();
        ok(request(adminSession, put(accountsUrl() + "/" + id(second)), Map.of(
            "displayName", "Can reuse released email", "email", email, "status", "ACTIVE", "version", 0)), 200);
    }

    @Test void databaseRejectsCaseVariantsAndApiRaceHasOneWinner() throws Exception {
        String email = "race." + suffix + "@example.com";
        var secondSession = login("admin." + suffix);
        var firstBody = input("raceone", email);
        var secondBody = input("racetwo", email.toUpperCase(Locale.ROOT));
        var gate = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> { gate.await(); return request(adminSession, post(accountsUrl()), firstBody); });
            var second = executor.submit(() -> { gate.await(); return request(secondSession, post(accountsUrl()), secondBody); });
            gate.countDown();
            var results = List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
            assertThat(results).extracting(Result::status).containsExactlyInAnyOrder(201, 409);
            var rejected = results.stream().filter(result -> result.status() == 409).findFirst().orElseThrow();
            assertThat(rejected.body().get("fieldErrors").get("email").asText()).isEqualTo("EMAIL_ALREADY_EXISTS");
        }
        assertThat(jdbc.queryForObject("select count(*) from medora.user_account where lower(email)=?", Long.class, email)).isEqualTo(1);
        assertThatThrownBy(() -> jdbc.update("update medora.user_account set email=? where id=?",
            email.toUpperCase(Locale.ROOT), nurse)).hasMessageContaining("uq_user_account_email");
    }

    @Test void emailChangesStillRequireEveryFacilityAndExpectedVersion() throws Exception {
        var target = accounts.findById(nurse).orElseThrow();
        assignments.saveAndFlush(new vn.medora.api.identity.UserRoleAssignment(target,
            roles.findById("NURSE").orElseThrow(), facilities.findById(otherFacility).orElseThrow()));
        ok(request(adminSession, put(accountsUrl() + "/" + nurse), Map.of(
            "displayName", target.getDisplayName(), "email", "forbidden@example.com", "status", "ACTIVE", "version", 0)), 403);
        assertThat(accounts.findById(nurse).orElseThrow().getEmail()).isNull();
        ok(request(nurseSession, post(accountsUrl()), input("forbidden", "forbidden@example.com")), 403);
    }
}
