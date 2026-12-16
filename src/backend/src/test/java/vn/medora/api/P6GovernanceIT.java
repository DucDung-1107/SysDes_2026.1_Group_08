package vn.medora.api;

import org.flywaydb.core.Flyway;
import org.springframework.boot.SpringApplication;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import vn.medora.api.identity.UserRoleAssignment;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;

class P6GovernanceIT extends IntegrationSupport {
    UUID manager;
    MockHttpSession managerSession, registrarSession;

    @BeforeEach void governanceActors() throws Exception {
        manager = account("govmanager", "CLINIC_MANAGER");
        account("govregistrar", "AUTHORIZED_REGISTRAR");
        managerSession = login("govmanager." + suffix);
        registrarSession = login("govregistrar." + suffix);
    }

    private String key() { return "governance-" + UUID.randomUUID(); }
    private Map<String,Object> mergeInput(UUID source, UUID target, String reason) {
        return Map.of("sourceId", source, "targetId", target, "reason", reason);
    }
    private Result merge(MockHttpSession actor, String key, Map<String,Object> input) throws Exception {
        return request(actor, post(url("/merge-requests")).header("Idempotency-Key", key), input);
    }
    private Result decideMerge(UUID id, long version, String action, boolean verified, String reason) throws Exception {
        return request(registrarSession, post(url("/merge-requests/" + id + "/decision")).header("Idempotency-Key", key()),
            Map.of("version", version, "action", action, "identityVerified", verified, "reason", reason));
    }
    private Result discharge(UUID encounter, String key, String reason) throws Exception {
        return request(doctorSession, post(url("/encounters/" + encounter + "/discharge-requests"))
            .header("Idempotency-Key", key), Map.of("reason", reason));
    }
    private Result decideDischarge(MockHttpSession actor, UUID id, long version, String action, String key) throws Exception {
        return request(actor, post(url("/discharge-requests/" + id + "/decision")).header("Idempotency-Key", key),
            Map.of("version", version, "action", action, "reason", "Synthetic independent decision"));
    }
    private void code(Result result, int status, String code) {
        assertThat(ok(result, status).get("error").asText()).isEqualTo(code);
    }
    private Result escapedRequest(MockHttpSession actor, String path, Map<String,Object> body) throws Exception {
        return escapedRequest(actor, path, body, key());
    }
    private Result escapedRequest(MockHttpSession actor, String path, Map<String,Object> body, String requestKey) throws Exception {
        // Preserve an invalid surrogate escape through UTF-8 transport instead of fixture replacement with '?'.
        String raw = json.writeValueAsString(body).replace("\ud800", "\\ud800").replace("\udc00", "\\udc00");
        return request(actor, post(url(path)).header("Idempotency-Key", requestKey)
            .contentType("application/json").content(raw), null);
    }
    private JsonNode visit(UUID encounter) throws Exception {
        return ok(request(doctorSession, get(url("/encounters/" + encounter)), null), 200);
    }
    private JsonNode checklist(UUID encounter) throws Exception {
        return ok(request(doctorSession, get(url("/encounters/" + encounter + "/closure-checklist")), null), 200);
    }
    private void policy(boolean required) throws Exception {
        var current = ok(request(managerSession, get(url("/clinic-policy")), null), 200);
        ok(request(managerSession, put(url("/clinic-policy")), Map.of("version", current.get("version").asLong(),
            "autoRefundLimit", 0, "dischargeApprovalRequired", required)), 200);
    }
    private UUID readyVisit(String name) throws Exception {
        UUID encounter = walkIn(patient(name + " " + suffix));
        start(encounter);
        String path = "/encounters/" + encounter;
        ok(request(doctorSession, post(url(path + "/diagnoses")), Map.of("code", "DEMO-001", "symptoms", "Synthetic")), 201);
        var note = ok(request(doctorSession, post(url(path + "/notes")), Map.of("subjective", "Synthetic",
            "objective", "Synthetic", "assessment", "Synthetic", "plan", "Synthetic")), 201);
        ok(request(doctorSession, post(url(path + "/notes/" + id(note) + "/sign")), Map.of("version", 0)), 200);
        ok(request(nurseSession, post(url(path + "/vitals")), Map.of("pulseBpm", 80,
            "measuredAt", Instant.now().minusSeconds(1).toString(), "verified", true)), 201);
        return encounter;
    }
    private void close(UUID encounter) throws Exception {
        var current = visit(encounter);
        if (!current.get("status").asText().equals("AWAITING_CLOSURE")) {
            current = ok(request(doctorSession, post(url("/encounters/" + encounter + "/submit-for-closure")),
                Map.of("version", current.get("version").asLong())), 200);
        }
        ok(request(doctorSession, post(url("/encounters/" + encounter + "/complete")),
            Map.of("version", current.get("version").asLong(), "summary", "Synthetic closure",
                "instructions", "Synthetic", "followUp", "Synthetic")), 200);
    }

    @Test void mergeValidatesIdentityAndReplaysWithoutRewritingEvidence() throws Exception {
        UUID source = patient("Governance source " + suffix), target = patient("Governance retained " + suffix);
        code(merge(receptionistSession, key(), mergeInput(source, source, "Synthetic")), 422, "CANNOT_MERGE_SAME_PATIENT");
        ok(merge(receptionistSession, key(), mergeInput(UUID.randomUUID(), target, "Synthetic")), 404);
        UUID foreign = UUID.randomUUID();
        jdbc.update("insert into medora.patient(id,facility_id,code,full_name,normalized_name,date_of_birth,sex) values(?,?,'SYNTHETIC-OTHER','Synthetic other facility','synthetic other facility','2000-01-02','UNKNOWN')", foreign, otherFacility);
        ok(merge(receptionistSession, key(), mergeInput(foreign, target, "Synthetic")), 404);
        ok(merge(receptionistSession, key(), mergeInput(source, foreign, "Synthetic")), 404);
        var input = mergeInput(source, target, "Synthetic verified identities");
        String requestKey = key();
        var pending = ok(merge(receptionistSession, requestKey, input), 200);
        assertThat(ok(merge(receptionistSession, requestKey, input), 200)).isEqualTo(pending);
        code(merge(receptionistSession, requestKey, mergeInput(source, target, "Changed")), 409, "IDEMPOTENCY_KEY_REUSED");
        code(decideMerge(id(pending), 0, "APPROVE", false, "Synthetic"), 422, "IDENTITY_VERIFICATION_REQUIRED");
        ok(decideMerge(id(pending), 0, "REJECT", false, ""), 422);
        ok(request(receptionistSession, post(url("/merge-requests/" + id(pending) + "/decision"))
            .header("Idempotency-Key", key()), Map.of("version", 0, "action", "APPROVE", "identityVerified", true, "reason", "Synthetic")), 403);
        // A recorded target allergy is invalidated, not discarded or silently merged.
        jdbc.update("""
            insert into medora.medication_profile(patient_id,facility_id,allergy_status,allergy_codes,condition_codes,current_medication_ids,recorded_by)
            values(?,?,'RECORDED','["SYNTHETIC"]','[]','[]',?)
            """, target, facility, nurse);
        var approved = ok(decideMerge(id(pending), 0, "APPROVE", true, "Synthetic registrar verification"), 200);
        assertThat(approved.get("status").asText()).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("select merged_into_id from medora.patient where id=?", UUID.class, source)).isEqualTo(target);
        assertThat(jdbc.queryForMap("select allergy_status,allergy_codes,version from medora.medication_profile where patient_id=?", target))
            .containsEntry("allergy_status", "UNKNOWN").containsEntry("allergy_codes", "[\"SYNTHETIC\"]").containsEntry("version", 1L);
        code(merge(receptionistSession, key(), input), 409, "PATIENT_MERGED_USE_CANONICAL_RECORD");
        code(merge(receptionistSession, key(), mergeInput(patient("Another " + suffix), source, "Synthetic")), 409, "PATIENT_MERGED_USE_CANONICAL_RECORD");
        var redirect = ok(request(receptionistSession, post(url("/patients/search")),
            Map.of("q", pending.get("sourceCode").asText(), "page", 0, "size", 20)), 200);
        assertThat(redirect.get("items").get(0).get("id").asText()).isEqualTo(target.toString());
        UUID another = patient("Rejected source " + suffix);
        var rejected = ok(merge(receptionistSession, key(), mergeInput(another, target, "Synthetic reject")), 200);
        assertThat(ok(decideMerge(id(rejected), 0, "REJECT", false, "Identity not confirmed"), 200).get("status").asText()).isEqualTo("REJECTED");
    }

    @Test void mergeRechecksOpenWorkOnBothPatientsAndAlreadyMergedDecisionInputs() throws Exception {
        Resources resources = resources();
        for (int scenario = 0; scenario < 4; scenario++) {
            UUID source = patient("Work source " + scenario + suffix), target = patient("Work target " + scenario + suffix);
            var pending = ok(merge(receptionistSession, key(), mergeInput(source, target, "Synthetic")), 200);
            UUID busyPatient = scenario % 2 == 0 ? source : target;
            if (scenario < 2) walkIn(busyPatient);
            else ok(request(receptionistSession, post(url("/appointments")).header("Idempotency-Key", key()),
                booking(busyPatient, resources.room(), resources.service(), resources.at().plusSeconds((scenario - 2) * 3600L))), 201);
            code(decideMerge(id(pending), 0, "APPROVE", true, "Synthetic"), 409, "RESOLVE_ACTIVE_WORK_BEFORE_MERGE");
            assertThat(jdbc.queryForObject("select merged_into_id is null from medora.patient where id=?", Boolean.class, source)).isTrue();
        }
        UUID source = patient("Race source " + suffix), target = patient("Race target " + suffix);
        var first = ok(merge(receptionistSession, key(), mergeInput(source, target, "Synthetic")), 200);
        var second = ok(merge(receptionistSession, key(), mergeInput(source, target, "Synthetic second")), 200);
        ok(decideMerge(id(first), 0, "APPROVE", true, "Synthetic"), 200);
        code(decideMerge(id(second), 0, "APPROVE", true, "Synthetic"), 409, "PATIENT_MERGED_USE_CANONICAL_RECORD");
    }

    @Test void mergeAndSourceBookingCannotBothCommitThroughTheSharedFacilityLock() throws Exception {
        UUID source = patient("Booking race source " + suffix), target = patient("Booking race target " + suffix);
        UUID pending = id(ok(merge(receptionistSession, key(), mergeInput(source, target, "Synthetic")), 200));
        Resources resources = resources();
        var executor = Executors.newFixedThreadPool(2);
        try {
            var start = new CountDownLatch(1);
            var booking = executor.submit(() -> {
                start.await();
                return request(receptionistSession, post(url("/appointments")).header("Idempotency-Key", key()),
                    booking(source, resources.room(), resources.service(), resources.at()));
            });
            var merge = executor.submit(() -> { start.await(); return decideMerge(pending, 0, "APPROVE", true, "Synthetic"); });
            start.countDown();
            int bookingStatus = booking.get(20, TimeUnit.SECONDS).status();
            int mergeStatus = merge.get(20, TimeUnit.SECONDS).status();
            assertThat(bookingStatus == 201 && mergeStatus == 409 || bookingStatus == 409 && mergeStatus == 200).isTrue();
        } finally { executor.shutdownNow(); }
    }

    @Test void mergingAnExistingNoAllergyProfileRequiresReassessmentBeforePrescriptionIssue() throws Exception {
        UUID source = patient("Safety source " + suffix), target = patient("Safety target " + suffix);
        jdbc.update("""
            insert into medora.medication_profile(patient_id,facility_id,allergy_status,allergy_codes,condition_codes,current_medication_ids,recorded_by)
            values(?,?,'KNOWN_NONE','[]','[]','[]',?)
            """, target, facility, nurse);
        UUID merge = id(ok(merge(receptionistSession, key(), mergeInput(source, target, "Synthetic")), 200));
        ok(decideMerge(merge, 0, "APPROVE", true, "Synthetic"), 200);
        assertThat(jdbc.queryForObject("select allergy_status from medora.medication_profile where patient_id=?", String.class, target)).isEqualTo("UNKNOWN");
        UUID encounter = walkIn(target); start(encounter);
        ok(request(managerSession, put(url("/medication-policy")), Map.of("source", "Synthetic reviewed teaching rules", "dataVersion", "governance-test", "enabled", true)), 200);
        UUID medicine = id(ok(request(managerSession, post(url("/medications")), Map.of("code", "GOVMED", "name", "Synthetic medicine",
            "ingredientCode", "SYNTHETIC", "unit", "tablet", "enabled", true)), 200));
        UUID prescription = id(ok(request(doctorSession, post(url("/encounters/" + encounter + "/prescriptions")), Map.of("items", List.of(Map.of(
            "medicationId", medicine, "dose", "Synthetic", "route", "Synthetic", "frequency", "Synthetic", "durationDays", 1,
            "quantity", 1, "instructions", "Synthetic nonclinical test")))), 200));
        UUID pharmacist = account("govpharm", "PHARMACIST");
        code(request(doctorSession, post(url("/prescriptions/" + prescription + "/issue")).header("Idempotency-Key", key()),
            Map.of("version", 0, "pharmacistId", pharmacist, "acknowledgedWarnings", List.of(), "safetyRevision", "0".repeat(64))), 409, "ALLERGY_STATUS_UNKNOWN");
        ok(request(nurseSession, put(url("/encounters/" + encounter + "/medication-profile")), Map.of("version", 1,
            "allergyStatus", "KNOWN_NONE", "allergyCodes", List.of(), "conditionCodes", List.of(), "currentMedicationIds", List.of())), 200);
        var safety = ok(request(doctorSession, get(url("/prescriptions/" + prescription + "/safety")), null), 200);
        ok(request(doctorSession, post(url("/prescriptions/" + prescription + "/issue")).header("Idempotency-Key", key()),
            Map.of("version", 0, "pharmacistId", pharmacist, "acknowledgedWarnings", List.of(), "safetyRevision", safety.get("safetyRevision").asText())), 200);
    }

    @Test void namedQueuesAuditAndStatusEndpointsUseCurrentReadPermissionAndExactResource() throws Exception {
        UUID source = patient("Synthetic Nguyễn Ánh " + suffix), target = patient("Private target " + suffix);
        String requestKey = key();
        var pending = ok(merge(receptionistSession, requestKey, mergeInput(source, target, "Synthetic")), 200);
        var search = ok(request(registrarSession, post(url("/merge-requests/search")), Map.of("status", "PENDING", "size", 1)), 200);
        assertThat(search.get("totalElements").asLong()).isEqualTo(1);
        assertThat(search.get("items").get(0).get("sourceName").asText()).contains("Nguyễn Ánh");
        for (String query : List.of("NGUYEN ANH", "Nguyễn Ánh", java.text.Normalizer.normalize("Nguyễn Ánh", java.text.Normalizer.Form.NFD))) {
            var filtered = ok(request(registrarSession, post(url("/merge-requests/search")), Map.of("q", query)), 200);
            assertThat(filtered.get("totalElements").asLong()).isEqualTo(1);
            assertThat(filtered.get("items").get(0).get("id").asText()).isEqualTo(id(pending).toString());
        }
        ok(request(receptionistSession, get(url("/merge-requests")), null), 200);
        ok(request(receptionistSession, get(url("/merge-requests/" + id(pending))), null), 200);
        assertThat(jdbc.queryForObject("select count(*) from medora.audit_event where facility_id=? and action='MERGE_REQUESTS_SEARCH'", Integer.class, facility)).isEqualTo(5);
        var status = ok(request(receptionistSession, get(url("/merge-requests/requests/" + requestKey)), null), 200);
        assertThat(status.get("result")).isEqualTo(pending);
        account("otherreception", "RECEPTIONIST");
        assertThat(ok(request(login("otherreception." + suffix), get(url("/merge-requests/requests/" + requestKey)), null), 200).get("status").asText()).isEqualTo("UNKNOWN");
        String decisionKey = key();
        var decisionBody = Map.of("version", 0, "action", "REJECT", "identityVerified", false, "reason", "Synthetic rejection");
        var decision = ok(request(registrarSession, post(url("/merge-requests/" + id(pending) + "/decision"))
            .header("Idempotency-Key", decisionKey), decisionBody), 200);
        assertThat(ok(request(registrarSession, get(url("/merge-requests/" + id(pending) + "/decision-requests/" + decisionKey)), null), 200).get("result")).isEqualTo(decision);
        var other = ok(merge(receptionistSession, key(), mergeInput(source, target, "Another request")), 200);
        ok(request(registrarSession, get(url("/merge-requests/" + id(other) + "/decision-requests/" + decisionKey)), null), 404);
        ok(request(registrarSession, get(url("/merge-requests/" + UUID.randomUUID())), null), 404);
        ok(request(registrarSession, post(url("/merge-requests/search")), Map.of("status", "INVALID")), 422);
        ok(request(registrarSession, post(url("/merge-requests/search")), Map.of("size", 101)), 422);
        String role = "GOV_" + suffix.toUpperCase(Locale.ROOT);
        jdbc.update("insert into medora.app_role(code,name) values(?,?)", role, "Synthetic limited merge role");
        try {
            for (String permission : List.of("merge.request", "merge.execute", "patient.admin.read")) {
                jdbc.update("insert into medora.role_permission(role_code,permission_code) values(?,?)", role, permission);
            }
            account("limitedmerge", role);
            var limited = login("limitedmerge." + suffix);
            var own = ok(merge(limited, key(), mergeInput(source, target, "Synthetic self-requested verification")), 200);
            ok(request(limited, post(url("/merge-requests/" + id(own) + "/decision")).header("Idempotency-Key", key()),
                Map.of("version", 0, "action", "APPROVE", "identityVerified", true, "reason", "Synthetic verified identity")), 200);
            ok(request(limited, get(url("/merge-requests/" + id(other))), null), 200);
            jdbc.update("delete from medora.role_permission where role_code=? and permission_code='patient.admin.read'", role);
            for (String path : List.of("/merge-requests", "/merge-requests/" + id(other),
                "/merge-requests/requests/" + requestKey, "/merge-requests/" + id(other) + "/decision-requests/" + decisionKey)) {
                ok(request(limited, get(url(path)), null), 403);
            }
            ok(request(limited, post(url("/merge-requests/search")), Map.of()), 403);
            ok(merge(limited, key(), mergeInput(source, target, "Synthetic")), 403);
            ok(request(limited, post(url("/merge-requests/" + id(other) + "/decision")).header("Idempotency-Key", key()),
                Map.of("version", 0, "action", "REJECT", "identityVerified", false, "reason", "Synthetic")), 403);
            jdbc.update("insert into medora.role_permission(role_code,permission_code) values(?,'patient.admin.read')", role);
            jdbc.update("delete from medora.role_permission where role_code=? and permission_code in ('merge.request','merge.execute')", role);
            for (String path : List.of("/merge-requests", "/merge-requests/" + id(other),
                "/merge-requests/requests/" + requestKey, "/merge-requests/" + id(other) + "/decision-requests/" + decisionKey)) {
                ok(request(limited, get(url(path)), null), 403);
            }
            ok(request(limited, post(url("/merge-requests/search")), Map.of()), 403);
            ok(merge(limited, key(), mergeInput(source, target, "Synthetic")), 403);
            jdbc.update("delete from medora.role_permission where role_code=? and permission_code='patient.admin.read'", role);
            jdbc.update("insert into medora.role_permission(role_code,permission_code) values(?,'merge.execute')", role);
            ok(request(limited, get(url("/merge-requests/requests/" + requestKey)), null), 403);
        } finally {
            jdbc.update("delete from medora.user_role_assignment where role_code=?", role);
            jdbc.update("delete from medora.role_permission where role_code=?", role);
            jdbc.update("delete from medora.app_role where code=?", role);
        }
    }

    @Test void malformedSearchAndAllFourReasonPathsRejectBeforeJdbcAndKeepRawReplayHash() throws Exception {
        UUID source = patient("Reason source " + suffix), target = patient("Reason target " + suffix);
        UUID merge = id(ok(merge(receptionistSession, key(), mergeInput(source, target, "Synthetic")), 200));
        UUID encounter = walkIn(patient("Discharge reason " + suffix));
        UUID discharge = id(ok(discharge(encounter, key(), "Synthetic"), 200));
        for (String reason : List.of("x\u0000y", "\u00a0\u2007\u202f", "\u200b\ufeff", "\ud800")) {
            ok(escapedRequest(receptionistSession, "/merge-requests", mergeInput(source, target, reason)), 422);
            ok(escapedRequest(registrarSession, "/merge-requests/" + merge + "/decision",
                Map.of("version", 0, "action", "REJECT", "identityVerified", false, "reason", reason)), 422);
            ok(escapedRequest(doctorSession, "/encounters/" + encounter + "/discharge-requests", Map.of("reason", reason)), 422);
            ok(escapedRequest(managerSession, "/discharge-requests/" + discharge + "/decision",
                Map.of("version", 0, "action", "REJECT", "reason", reason)), 422);
        }
        for (String query : List.of("a\u0000", "a\ud800")) {
            ok(escapedRequest(receptionistSession, "/patients/search", Map.of("q", query, "page", 0, "size", 20)), 422);
        }
        String reason = "\u00a0\u200bSynthetic readable reason\u202f";
        String requestKey = key();
        var first = ok(discharge(encounter, requestKey, reason), 200);
        assertThat(first.get("reason").asText()).isEqualTo("Synthetic readable reason");
        assertThat(ok(discharge(encounter, requestKey, reason), 200)).isEqualTo(first);
        code(discharge(encounter, requestKey, "Synthetic readable reason"), 409, "IDEMPOTENCY_KEY_REUSED");
    }

    @Test void reusedKeysWithMalformedUnicodeConflictWithoutEncodingFailureOrReplacementCollision() throws Exception {
        for (String validReason : List.of("?", "\ufffd")) {
            String variant = validReason.equals("?") ? "ASCII" : "Replacement";
            UUID source = patient("Replay " + variant + " source " + suffix);
            UUID target = patient("Replay " + variant + " target " + suffix);
            String mergeKey = key();
            UUID merge = id(ok(merge(receptionistSession, mergeKey, mergeInput(source, target, validReason)), 200));
            code(escapedRequest(receptionistSession, "/merge-requests", mergeInput(source, target, "\ud800"), mergeKey), 409, "IDEMPOTENCY_KEY_REUSED");
            String decisionKey = key();
            ok(request(registrarSession, post(url("/merge-requests/" + merge + "/decision")).header("Idempotency-Key", decisionKey),
                Map.of("version", 0, "action", "REJECT", "identityVerified", false, "reason", validReason)), 200);
            code(escapedRequest(registrarSession, "/merge-requests/" + merge + "/decision",
                Map.of("version", 0, "action", "REJECT", "identityVerified", false, "reason", "\udc00"), decisionKey), 409, "IDEMPOTENCY_KEY_REUSED");
            UUID encounter = walkIn(patient("Replay " + variant + " discharge " + suffix));
            String dischargeKey = key();
            UUID discharge = id(ok(discharge(encounter, dischargeKey, validReason), 200));
            code(escapedRequest(doctorSession, "/encounters/" + encounter + "/discharge-requests", Map.of("reason", "\ud800"), dischargeKey), 409, "IDEMPOTENCY_KEY_REUSED");
            String approvalKey = key();
            ok(request(managerSession, post(url("/discharge-requests/" + discharge + "/decision")).header("Idempotency-Key", approvalKey),
                Map.of("version", 0, "action", "REJECT", "reason", validReason)), 200);
            code(escapedRequest(managerSession, "/discharge-requests/" + discharge + "/decision",
                Map.of("version", 0, "action", "REJECT", "reason", "\udc00"), approvalKey), 409, "IDEMPOTENCY_KEY_REUSED");
        }
    }

    @Test void latestDischargeCycleInvalidatesOldApprovalAndClosedReplayReturnsOriginalResult() throws Exception {
        UUID encounter = readyVisit("Discharge cycles");
        policy(true);
        String originalKey = key();
        var first = ok(discharge(encounter, originalKey, "Synthetic first request"), 200);
        ok(decideDischarge(managerSession, id(first), 0, "APPROVE", key()), 200);
        var current = visit(encounter);
        ok(request(doctorSession, post(url("/encounters/" + encounter + "/submit-for-closure")), Map.of("version", current.get("version").asLong())), 200);
        assertThat(checklist(encounter).get("canComplete").asBoolean()).isTrue();
        var second = ok(discharge(encounter, key(), "Synthetic new cycle"), 200);
        assertThat(second.get("requestSequence").asLong()).isEqualTo(2);
        assertThat(checklist(encounter).get("canComplete").asBoolean()).isFalse();
        ok(decideDischarge(managerSession, id(second), 0, "REJECT", key()), 200);
        assertThat(checklist(encounter).get("canComplete").asBoolean()).isFalse();
        policy(false);
        assertThat(checklist(encounter).get("canComplete").asBoolean()).isTrue();
        policy(true);
        var third = ok(discharge(encounter, key(), "Synthetic correction"), 200);
        var fourth = ok(discharge(encounter, key(), "Synthetic current correction"), 200);
        assignments.saveAndFlush(new UserRoleAssignment(accounts.findById(doctor).orElseThrow(),
            roles.findById("CLINIC_MANAGER").orElseThrow(), facilities.findById(facility).orElseThrow()));
        assertThat(ok(request(doctorSession, get(url("/discharge-requests/" + id(fourth))), null), 200).get("canDecide").asBoolean()).isFalse();
        code(decideDischarge(doctorSession, id(third), 0, "APPROVE", key()), 409, "DISCHARGE_REQUEST_SUPERSEDED");
        code(decideDischarge(doctorSession, id(fourth), 0, "APPROVE", key()), 403, "SELF_APPROVAL_NOT_ALLOWED");
        ok(request(managerSession, post(url("/discharge-requests/" + UUID.randomUUID() + "/decision")),
            Map.of("version", 0, "action", "APPROVE", "reason", "Synthetic")), 404);
        String decisionKey = key();
        var approved = ok(decideDischarge(managerSession, id(fourth), 0, "APPROVE", decisionKey), 200);
        assertThat(ok(request(managerSession, get(url("/discharge-requests/" + id(fourth) + "/decision-requests/" + decisionKey)), null), 200).get("result")).isEqualTo(approved);
        ok(request(managerSession, get(url("/discharge-requests/" + id(first) + "/decision-requests/" + decisionKey)), null), 404);
        code(decideDischarge(managerSession, id(fourth), 0, "REJECT", key()), 409, "STALE_VERSION");
        code(decideDischarge(managerSession, id(fourth), 1, "REJECT", key()), 409, "INVALID_STATE");
        var oldDetail = ok(request(managerSession, get(url("/discharge-requests/" + id(first))), null), 200);
        assertThat(oldDetail.get("isCurrent").asBoolean()).isFalse();
        assertThat(oldDetail.get("canDecide").asBoolean()).isFalse();
        var queue = ok(request(managerSession, post(url("/discharge-requests/search")), Map.of("size", 20)), 200);
        assertThat(queue.get("items").get(0).get("id").asText()).isEqualTo(id(fourth).toString());
        assertThat(queue.get("items").get(0).get("patientName").asText()).contains("Discharge cycles");
        close(encounter);
        assertThat(ok(discharge(encounter, originalKey, "Synthetic first request"), 200)).isEqualTo(first);
        assertThat(ok(request(doctorSession, get(url("/encounters/" + encounter + "/discharge-requests/" + originalKey)), null), 200).get("result")).isEqualTo(first);
        code(discharge(encounter, key(), "After closure"), 409, "ENCOUNTER_COMPLETED");
        assertThat(jdbc.queryForObject("select related_id from medora.audit_event where target_id=? and action='DISCHARGE_REQUESTED'", UUID.class, id(second))).isEqualTo(id(first));
    }

    @Test void concurrentCreatesAndDecisionsHaveOneCurrentRequestAndExactlyOneResolution() throws Exception {
        UUID encounter = walkIn(patient("Concurrent discharge " + suffix));
        policy(true);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var start = new CountDownLatch(1);
            var a = executor.submit(() -> { start.await(); return discharge(encounter, key(), "Synthetic A"); });
            var b = executor.submit(() -> { start.await(); return discharge(encounter, key(), "Synthetic B"); });
            start.countDown();
            var first = ok(a.get(20, TimeUnit.SECONDS), 200);
            var second = ok(b.get(20, TimeUnit.SECONDS), 200);
            assertThat(List.of(first.get("requestSequence").asLong(), second.get("requestSequence").asLong())).containsExactlyInAnyOrder(1L, 2L);
            UUID current = jdbc.queryForObject("select id from medora.current_discharge_request where encounter_id=? and facility_id=?", UUID.class, encounter, facility);
            account("secondmanager", "CLINIC_MANAGER");
            var other = login("secondmanager." + suffix);
            var decide = new CountDownLatch(1);
            var left = executor.submit(() -> { decide.await(); return decideDischarge(managerSession, current, 0, "APPROVE", key()); });
            var right = executor.submit(() -> { decide.await(); return decideDischarge(other, current, 0, "APPROVE", key()); });
            decide.countDown();
            var leftResult = left.get(20, TimeUnit.SECONDS);
            var rightResult = right.get(20, TimeUnit.SECONDS);
            assertThat(List.of(leftResult.status(), rightResult.status())).containsExactlyInAnyOrder(200, 409);
            code(leftResult.status() == 409 ? leftResult : rightResult, 409, "STALE_VERSION");
            assertThat(jdbc.queryForObject("select version from medora.discharge_request where id=?", Long.class, current)).isEqualTo(1);
            var waiting = checklist(encounter);
            assertThat(waiting.get("status").asText()).isEqualTo("WAITING");
            assertThat(waiting.get("canSubmit").asBoolean()).isFalse();
            assertThat(waiting.get("canComplete").asBoolean()).isFalse();
            code(request(doctorSession, post(url("/encounters/" + encounter + "/submit-for-closure")),
                Map.of("version", 0)), 409, "INVALID_ENCOUNTER_STATE");
            code(request(doctorSession, post(url("/encounters/" + encounter + "/complete")),
                Map.of("version", 0, "summary", "Synthetic", "instructions", "Synthetic", "followUp", "Synthetic")), 409, "INVALID_ENCOUNTER_STATE");
            var third = ok(discharge(encounter, key(), "Synthetic next cycle"), 200);
            var race = new CountDownLatch(1);
            var oldDecision = executor.submit(() -> { race.await(); return decideDischarge(managerSession, id(third), 0, "APPROVE", key()); });
            var newRequest = executor.submit(() -> { race.await(); return discharge(encounter, key(), "Synthetic latest cycle"); });
            race.countDown();
            var previousDecision = oldDecision.get(20, TimeUnit.SECONDS);
            assertThat(previousDecision.status()).isIn(200, 409);
            if (previousDecision.status() == 409) code(previousDecision, 409, "DISCHARGE_REQUEST_SUPERSEDED");
            var latest = ok(newRequest.get(20, TimeUnit.SECONDS), 200);
            assertThat(jdbc.queryForObject("select id from medora.current_discharge_request where encounter_id=?", UUID.class, encounter)).isEqualTo(id(latest));
            assertThat(latest.get("status").asText()).isEqualTo("PENDING");
        } finally { executor.shutdownNow(); }
    }

    @Test void completionAndNewDischargeRequestCannotBothCommit() throws Exception {
        UUID encounter = readyVisit("Completion race");
        policy(true);
        var original = ok(discharge(encounter, key(), "Synthetic original cycle"), 200);
        ok(decideDischarge(managerSession, id(original), 0, "APPROVE", key()), 200);
        var awaiting = ok(request(doctorSession, post(url("/encounters/" + encounter + "/submit-for-closure")),
            Map.of("version", visit(encounter).get("version").asLong())), 200);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var start = new CountDownLatch(1);
            var completion = executor.submit(() -> {
                start.await();
                return request(doctorSession, post(url("/encounters/" + encounter + "/complete")),
                    Map.of("version", awaiting.get("version").asLong(), "summary", "Synthetic completion",
                        "instructions", "Synthetic", "followUp", "Synthetic"));
            });
            var nextCycle = executor.submit(() -> { start.await(); return discharge(encounter, key(), "Synthetic new cycle"); });
            start.countDown();
            var completed = completion.get(20, TimeUnit.SECONDS);
            var next = nextCycle.get(20, TimeUnit.SECONDS);
            if (completed.status() == 200) code(next, 409, "ENCOUNTER_COMPLETED");
            else {
                ok(next, 200);
                code(completed, 409, "DISCHARGE_APPROVAL_REQUIRED");
                assertThat(visit(encounter).get("status").asText()).isEqualTo("AWAITING_CLOSURE");
            }
        } finally { executor.shutdownNow(); }
    }

    @Test void enablingDischargeApprovalAndCompletionSerializeThroughTheSamePolicyLock() throws Exception {
        UUID encounter = readyVisit("Policy completion race");
        policy(false);
        var awaiting = ok(request(doctorSession, post(url("/encounters/" + encounter + "/submit-for-closure")),
            Map.of("version", visit(encounter).get("version").asLong())), 200);
        long policyVersion = ok(request(managerSession, get(url("/clinic-policy")), null), 200).get("version").asLong();
        var executor = Executors.newFixedThreadPool(2);
        try {
            var start = new CountDownLatch(1);
            var enable = executor.submit(() -> {
                start.await();
                return request(managerSession, put(url("/clinic-policy")), Map.of("version", policyVersion,
                    "autoRefundLimit", 0, "dischargeApprovalRequired", true));
            });
            var completion = executor.submit(() -> {
                start.await();
                return request(doctorSession, post(url("/encounters/" + encounter + "/complete")),
                    Map.of("version", awaiting.get("version").asLong(), "summary", "Synthetic completion",
                        "instructions", "Synthetic", "followUp", "Synthetic"));
            });
            start.countDown();
            ok(enable.get(20, TimeUnit.SECONDS), 200);
            var result = completion.get(20, TimeUnit.SECONDS);
            if (result.status() == 200) {
                assertThat(visit(encounter).get("status").asText()).isEqualTo("COMPLETED");
            } else {
                code(result, 409, "DISCHARGE_APPROVAL_REQUIRED");
                assertThat(visit(encounter).get("status").asText()).isEqualTo("AWAITING_CLOSURE");
            }
            assertThat(ok(request(managerSession, get(url("/clinic-policy")), null), 200)
                .get("dischargeApprovalRequired").asBoolean()).isTrue();
        } finally { executor.shutdownNow(); }
    }

    @Test void legacyNoKeyCallsBlankKeysAndDischargeReadPermissionsKeepTheirContract() throws Exception {
        UUID encounter = readyVisit("Legacy discharge API");
        policy(false);
        String path = "/encounters/" + encounter + "/discharge-requests";
        code(discharge(encounter, " ", "Synthetic blank key"), 422, "IDEMPOTENCY_KEY_REQUIRED");
        var pending = ok(request(doctorSession, post(url(path)), Map.of("reason", "Synthetic legacy no-key request")), 200);
        assertThat(pending.get("requestSequence").asLong()).isEqualTo(1);
        String decision = "/discharge-requests/" + id(pending) + "/decision";
        code(request(managerSession, post(url(decision)).header("Idempotency-Key", " "),
            Map.of("version", 0, "action", "APPROVE", "reason", "Synthetic")), 422, "IDEMPOTENCY_KEY_REQUIRED");
        for (String read : List.of("/discharge-requests/" + id(pending),
            "/discharge-requests/" + id(pending) + "/decision-requests/unknown-key")) {
            ok(request(doctorSession, get(url(read)), null), 403);
        }
        ok(request(doctorSession, post(url("/discharge-requests/search")), Map.of()), 403);
        ok(request(otherDoctorSession, get(url(path + "/unknown-key")), null), 403);
        // Policy-off closure leaves an independent governance decision possible, without reopening clinical state.
        close(encounter);
        ok(request(managerSession, post(url(decision)), Map.of("version", 0, "action", "APPROVE", "reason", "Synthetic legacy no-key decision")), 200);
        assertThat(visit(encounter).get("status").asText()).isEqualTo("COMPLETED");
    }

    @Test void databaseProtectsPendingBaseAndTerminalDecisionsIncludingSelfApproval() throws Exception {
        var merge = ok(merge(receptionistSession, key(), mergeInput(patient("Immutable source " + suffix), patient("Immutable target " + suffix), "Synthetic")), 200);
        UUID encounter = walkIn(patient("Immutable discharge " + suffix));
        var discharge = ok(discharge(encounter, key(), "Synthetic"), 200);
        for (var row : Map.of("merge_request", id(merge), "discharge_request", id(discharge)).entrySet()) {
            assertThatThrownBy(() -> jdbc.update("delete from medora." + row.getKey() + " where id=?", row.getValue())).hasMessageContaining("immutable");
            assertThatThrownBy(() -> jdbc.execute("truncate medora." + row.getKey())).hasMessageContaining("immutable");
            assertThatThrownBy(() -> jdbc.update("update medora." + row.getKey() + " set reason='tampered' where id=?", row.getValue())).hasMessageContaining("immutable");
            assertThatThrownBy(() -> jdbc.update("update medora." + row.getKey() + " set version=version+1 where id=?", row.getValue())).hasMessageContaining("immutable");
        }
        assertThatThrownBy(() -> jdbc.update("""
            update medora.discharge_request set status='APPROVED',resolved_by=?,resolved_at=current_timestamp,
                decision_reason='Synthetic',version=1 where id=?
            """, doctor, id(discharge))).hasMessageContaining("different authorized person");
        ok(decideMerge(id(merge), 0, "REJECT", false, "Synthetic"), 200);
        ok(decideDischarge(managerSession, id(discharge), 0, "APPROVE", key()), 200);
        assertThatThrownBy(() -> jdbc.update("update medora.merge_request set verification_reason='tampered' where id=?", id(merge))).hasMessageContaining("immutable");
        assertThatThrownBy(() -> jdbc.update("update medora.discharge_request set decision_reason='tampered' where id=?", id(discharge))).hasMessageContaining("immutable");
    }

    @Test void migrationPreservesLegacyEvidenceAndRequiresNewCycleForUnorderedRows() throws Exception {
        String database = "governance_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        String url = JDBC_URL.replaceFirst("/postgres(?=\\?|$)", "/" + database);
        assertThat(url).describedAs("Upgrade must use a distinct isolated database").isNotEqualTo(JDBC_URL);
        jdbc.execute("create database " + database);
        var legacy = new JdbcTemplate(new DriverManagerDataSource(url, "postgres", ""));
        try {
            Flyway.configure().dataSource(url, "postgres", "").target("13").load().migrate();
            UUID clinic = UUID.randomUUID(), actor = UUID.randomUUID(), resolver = UUID.randomUUID();
            legacy.update("insert into medora.facility(id,code,name) values(?,'GOVUP','Synthetic upgrade clinic')", clinic);
            String encoded = encoder.encode(PASSWORD);
            legacy.update("insert into medora.user_account(id,username,display_name,password_hash) values(?,'governance.doctor','Synthetic doctor',?),(?,'governance.manager','Synthetic manager',?)", actor, encoded, resolver, encoded);
            legacy.update("insert into medora.user_role_assignment(id,user_account_id,role_code,facility_id) values(?,?,'DOCTOR',?),(?,?,'CLINIC_MANAGER',?)", UUID.randomUUID(), actor, clinic, UUID.randomUUID(), resolver, clinic);
            legacy.update("insert into medora.clinic_policy(facility_id,discharge_approval_required) values(?,true)", clinic);
            var encounters = new ArrayList<UUID>();
            var legacyRequests = new ArrayList<UUID>();
            for (int i = 0; i < 3; i++) {
                UUID patient = UUID.randomUUID(), encounter = UUID.randomUUID();
                legacy.update("insert into medora.patient(id,facility_id,code,full_name,normalized_name,date_of_birth,sex) values(?,?,?,'Synthetic upgrade','synthetic upgrade','2000-01-02','UNKNOWN')", patient, clinic, "SYNTHETIC-" + i);
                legacy.update("insert into medora.encounter(id,facility_id,patient_id,doctor_id,status) values(?,?,?,?,'AWAITING_CLOSURE')", encounter, clinic, patient, actor);
                legacy.update("insert into medora.encounter_diagnosis(id,facility_id,encounter_id,code,symptoms,recorded_by) values(?,?,?,'DEMO-001','Synthetic legacy',?)", UUID.randomUUID(), clinic, encounter, actor);
                legacy.update("""
                    insert into medora.clinical_note(id,facility_id,encounter_id,sequence_number,status,
                        subjective,objective,assessment,plan,signed_by,signed_at)
                    values(?,?,?,1,'SIGNED','Synthetic','Synthetic','Synthetic','Synthetic',?,current_timestamp)
                    """, UUID.randomUUID(), clinic, encounter, actor);
                legacy.update("insert into medora.vital_sign(id,facility_id,encounter_id,pulse_bpm,measured_at,recorded_by,verified) values(?,?,?,80,current_timestamp,?,true)", UUID.randomUUID(), clinic, encounter, actor);
                encounters.add(encounter);
                UUID request = UUID.randomUUID();
                legacyRequests.add(request);
                if (i < 2) legacy.update("insert into medora.discharge_request(id,facility_id,encounter_id,reason,requested_by,status,resolved_by,resolved_at,decision_reason,version) values(?,?,?,'Synthetic legacy',?,'APPROVED',?,current_timestamp,'Synthetic approval',1)", request, clinic, encounter, actor, resolver);
                else legacy.update("insert into medora.discharge_request(id,facility_id,encounter_id,reason,requested_by) values(?,?,?,'Synthetic lone legacy pending',?)", request, clinic, encounter, actor);
            }
            UUID unorderedPending = UUID.randomUUID();
            legacy.update("insert into medora.discharge_request(id,facility_id,encounter_id,reason,requested_by) values(?,?,?,'Synthetic unordered second',?)", unorderedPending, clinic, encounters.get(1), actor);
            var before = legacy.queryForList("select to_jsonb(request)::text from medora.discharge_request request order by id", String.class);
            Flyway.configure().dataSource(url, "postgres", "").load().migrate();
            assertThat(legacy.queryForList("select (to_jsonb(request)-'request_sequence')::text from medora.discharge_request request order by id", String.class)).isEqualTo(before);
            assertThat(legacy.queryForObject("select count(*) from medora.discharge_request where request_sequence is not null", Integer.class)).isZero();
            assertThat(legacy.queryForObject("select count(*) from medora.current_discharge_request where encounter_id=?", Integer.class, encounters.get(0))).isEqualTo(1);
            assertThat(legacy.queryForObject("select count(*) from medora.current_discharge_request where encounter_id=?", Integer.class, encounters.get(1))).isZero();
            // Use the same real security/MVC harness against the upgraded database, without swapping shared fixtures.
            try (var upgraded = SpringApplication.run(MedoraApplication.class,
                "--server.address=127.0.0.1", "--server.port=0", "--spring.profiles.active=browser-test",
                "--spring.datasource.url=" + url, "--spring.datasource.username=postgres", "--spring.datasource.password=",
                "--server.servlet.session.cookie.secure=false", "--medora.notifications.poll-ms=600000",
                "--medora.storage.driver=filesystem", "--medora.storage.path=" + java.nio.file.Path.of("target", "test-attachments").toAbsolutePath(),
                "--logging.level.root=WARN", "--spring.main.banner-mode=off")) {
                var upgradedWeb = (WebApplicationContext) upgraded;
                var upgradedMvc = MockMvcBuilders.webAppContextSetup(upgradedWeb).apply(springSecurity()).build();
                var upgradedDoctor = login(upgradedMvc, "governance.doctor");
                var upgradedManager = login(upgradedMvc, "governance.manager");
                String base = "/api/facilities/" + clinic;
                var check = ok(request(upgradedMvc, upgradedWeb, upgradedDoctor,
                    get(base + "/encounters/" + encounters.get(1) + "/closure-checklist"), null), 200);
                assertThat(check.get("status").asText()).isEqualTo("AWAITING_CLOSURE");
                boolean approvalFound = false;
                for (var item : check.get("items")) {
                    if (item.get("code").asText().equals("DISCHARGE_APPROVED")) {
                        approvalFound = true;
                        assertThat(item.get("applicable").asBoolean()).isTrue();
                        assertThat(item.get("satisfied").asBoolean()).isFalse();
                    }
                }
                assertThat(approvalFound).isTrue();
                code(request(upgradedMvc, upgradedWeb, upgradedDoctor,
                    post(base + "/encounters/" + encounters.get(1) + "/complete"),
                    Map.of("version", 0, "summary", "Synthetic", "instructions", "Synthetic", "followUp", "Synthetic")),
                    409, "DISCHARGE_APPROVAL_REQUIRED");
                code(request(upgradedMvc, upgradedWeb, upgradedManager,
                    post(base + "/discharge-requests/" + unorderedPending + "/decision"),
                    Map.of("version", 0, "action", "APPROVE", "reason", "Synthetic unordered decision")),
                    409, "DISCHARGE_REQUEST_SUPERSEDED");
                ok(request(upgradedMvc, upgradedWeb, upgradedDoctor,
                    post(base + "/encounters/" + encounters.get(0) + "/complete"),
                    Map.of("version", 0, "summary", "Synthetic lone approved", "instructions", "Synthetic", "followUp", "Synthetic")), 200);
                var current = ok(request(upgradedMvc, upgradedWeb, upgradedDoctor,
                    post(base + "/encounters/" + encounters.get(1) + "/discharge-requests").header("Idempotency-Key", key()),
                    Map.of("reason", "Synthetic new ordered cycle")), 200);
                assertThat(current.get("requestSequence").asLong()).isEqualTo(1);
                assertThat(current.get("isCurrent").asBoolean()).isTrue();
                var lone = ok(request(upgradedMvc, upgradedWeb, upgradedManager,
                    get(base + "/discharge-requests/" + legacyRequests.get(2)), null), 200);
                assertThat(lone.get("requestSequence").isNull()).isTrue();
                assertThat(lone.get("canDecide").asBoolean()).isTrue();
                ok(request(upgradedMvc, upgradedWeb, upgradedManager,
                    post(base + "/discharge-requests/" + legacyRequests.get(2) + "/decision"),
                    Map.of("version", 0, "action", "APPROVE", "reason", "Synthetic legacy decision")), 200);
            }
        } finally { jdbc.execute("drop database " + database + " with (force)"); }
    }
}
