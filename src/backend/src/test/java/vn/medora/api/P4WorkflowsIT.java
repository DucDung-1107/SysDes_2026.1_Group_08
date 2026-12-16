package vn.medora.api;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;
import tools.jackson.databind.JsonNode;
import vn.medora.api.identity.UserRoleAssignment;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** Real MVC/security and isolated PostgreSQL; no shared clinic data. */
class P4WorkflowsIT extends IntegrationSupport {
    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.transaction.PlatformTransactionManager transactionManager;
    @AfterEach void removeSyntheticGrant() {
        String role = "P4_" + suffix;
        jdbc.update("delete from medora.user_role_assignment where role_code=?", role);
        jdbc.update("delete from medora.role_permission where role_code=?", role);
        jdbc.update("delete from medora.app_role where code=?", role);
    }

    @Test void encounterLabelsAndConsultationSelectionUseAuthorizedNamesAndExpectedVersion() throws Exception {
        var r = resources(); UUID encounter = walkIn(patient("Workbench person " + suffix));
        var initial = current(encounter);
        assertThat(initial.get("patientName").asText()).startsWith("Workbench person");
        assertThat(initial.get("patientCode").asText()).startsWith("BN-");
        assertThat(initial.get("code").asText()).startsWith("LK-");
        assertThat(initial.get("doctorName").asText()).isEqualTo("Synthetic doc");
        assertThat(initial.get("nurseName").asText()).isEqualTo("Synthetic nurse");
        assertThat(initial.get("serviceName").isNull()).isTrue();
        String path = "/encounters/" + encounter + "/consultation-service";
        ok(request(doctorSession, put(url(path)), Map.of("serviceId", r.service())), 422);
        assertCode(request(doctorSession, put(url(path)), Map.of("serviceId", r.service(), "version", 1)), 409, "STALE_VERSION");
        ok(request(doctorSession, put(url(path)), Map.of("serviceId", r.service(), "version", 0)), 200);
        jdbc.update("update medora.clinic_service set enabled=false where id=?", r.service());
        var saved = current(encounter);
        assertThat(saved.get("serviceId").asText()).isEqualTo(r.service().toString());
        assertThat(saved.get("serviceName").asText()).isEqualTo("Demo Consultation");
        assertThat(saved.get("serviceCode").asText()).isEqualTo("S1");
        assertThat(saved.get("version").asInt()).isEqualTo(1);
        ok(request(otherDoctorSession, get(url("/encounters/" + encounter)), null), 403);
        ok(request(receptionistSession, get(url("/encounters/" + encounter)), null), 403);
        ok(request(adminSession, get(url("/encounters/" + encounter)), null), 403);
        ok(request(doctorSession, get(url("/encounters/" + UUID.randomUUID())), null), 404);
        jdbc.update("update medora.clinic_service set enabled=true where id=?", r.service());
        UUID person = patient("Booked workbench " + suffix);
        UUID appointment = id(ok(request(receptionistSession, post(url("/appointments")).header("Idempotency-Key", "p4-booked-header"), booking(person, r.room(), r.service(), r.at())), 201));
        Instant today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh")).atTime(12, 0).atZone(java.time.ZoneId.of("Asia/Ho_Chi_Minh")).toInstant();
        jdbc.update("update medora.appointment set starts_at=?,ends_at=?,reserved_until=? where id=?", java.sql.Timestamp.from(today), java.sql.Timestamp.from(today.plusSeconds(1200)), java.sql.Timestamp.from(today.plusSeconds(1800)), appointment);
        UUID booked = id(ok(request(receptionistSession, post(url("/check-ins")), Map.of("patientId", person, "appointmentId", appointment, "doctorId", doctor, "identityVerified", true)), 201));
        assertThat(current(booked).get("serviceCode").asText()).isEqualTo("S1");
        assertCode(request(doctorSession, put(url("/encounters/" + booked + "/consultation-service")), Map.of("serviceId", r.service(), "version", 1)), 409, "STALE_VERSION");
        assertCode(request(doctorSession, put(url("/encounters/" + booked + "/consultation-service")), Map.of("serviceId", r.service(), "version", 0)), 409, "CONSULTATION_SERVICE_FIXED_BY_APPOINTMENT");
    }

    @Test void checklistIsScopedAndOverGrantedNurseAdminAndReceptionCannotWriteClinicalRecords() throws Exception {
        UUID encounter = walkIn(patient("Checklist scope " + suffix));
        String role = "P4_" + suffix;
        jdbc.update("insert into medora.app_role(code,name) values(?,?)", role, "Synthetic clinical overgrant");
        for (String permission : List.of("clinical.read", "clinical.write")) {
            jdbc.update("insert into medora.role_permission(role_code,permission_code) values(?,?)", role, permission);
        }
        for (UUID actor : List.of(nurse, admin, reception)) {
            assignments.saveAndFlush(new UserRoleAssignment(accounts.findById(actor).orElseThrow(),
                roles.findById(role).orElseThrow(), facilities.findById(facility).orElseThrow()));
        }
        for (MockHttpSession session : List.of(nurseSession, adminSession, receptionistSession)) {
            assertCode(request(session, post(url("/encounters/" + encounter + "/start")), Map.of("version", 0)), 403, "FORBIDDEN");
        }
        var check = checklist(encounter);
        assertThat(check.get("items").size()).isEqualTo(7);
        assertThat(check.get("ready").asBoolean()).isFalse();
        assertThat(item(check, "DISCHARGE_APPROVED").get("applicable").asBoolean()).isFalse();
        assertThat(item(check, "DISCHARGE_APPROVED").get("satisfied").asBoolean()).isTrue();
        var nurseCheck = ok(request(nurseSession, get(url("/encounters/" + encounter + "/closure-checklist")), null), 200);
        assertThat(nurseCheck.get("canSubmit").asBoolean()).isFalse();
        assertThat(nurseCheck.get("canComplete").asBoolean()).isFalse();
        long reads = auditCount("CLOSURE_CHECKLIST_READ");
        for (MockHttpSession session : List.of(adminSession, receptionistSession, otherDoctorSession)) {
            var denied = request(session, get(url("/encounters/" + encounter + "/closure-checklist")), null);
            ok(denied, 403); assertThat(denied.body().toString()).doesNotContain("Checklist scope", "items", "canSubmit");
        }
        assertThat(auditCount("CLOSURE_CHECKLIST_READ")).isEqualTo(reads);
        ok(request(doctorSession, get("/api/facilities/" + otherFacility + "/encounters/" + encounter + "/closure-checklist"), null), 403);
        assertThat(current(encounter).get("version").asInt()).isZero();
        start(encounter); readyClinical(encounter, doctorSession);
        assertThat(checklist(encounter).get("canSubmit").asBoolean()).isTrue();
        var overGrantedNurse = ok(request(nurseSession, get(url("/encounters/" + encounter + "/closure-checklist")), null), 200);
        assertThat(overGrantedNurse.get("ready").asBoolean()).isTrue();
        assertThat(overGrantedNurse.get("canSubmit").asBoolean()).isFalse();
        ok(request(nurseSession, post(url("/encounters/" + encounter + "/notes")), soap()), 403);
        ok(request(nurseSession, post(url("/encounters/" + encounter + "/diagnoses")), Map.of("code", "DEMO-001", "symptoms", "Synthetic")), 403);
        ok(request(nurseSession, post(url("/encounters/" + encounter + "/submit-for-closure")), Map.of("version", 1)), 403);
        var resources = resources(); UUID medication = medicine("P4OVERGRANT");
        var rxInput = Map.of("items", List.of(Map.of("medicationId", medication, "dose", "Synthetic", "route", "Synthetic",
            "frequency", "Synthetic", "durationDays", 1, "quantity", 1, "instructions", "Synthetic")));
        ok(request(nurseSession, post(url("/encounters/" + encounter + "/prescriptions")), rxInput), 403);
        UUID prescription = id(ok(request(doctorSession, post(url("/encounters/" + encounter + "/prescriptions")), rxInput), 200));
        ok(request(nurseSession, post(url("/prescriptions/" + prescription + "/issue")).header("Idempotency-Key", "overgrant"),
            Map.of("version", 0, "pharmacistId", nurse, "acknowledgedWarnings", List.of(), "safetyRevision", "0".repeat(64))), 403);
        ok(request(nurseSession, put(url("/encounters/" + encounter + "/consultation-service")), Map.of("serviceId", resources.service(), "version", 1)), 403);
        ok(request(nurseSession, post(url("/encounters/" + encounter + "/orders")).header("Idempotency-Key","legacy-procedure-1"), Map.of("serviceId", resources.service(),
            "reason", "Synthetic", "priority", "ROUTINE", "preparation", "Synthetic", "required", true, "kind", "PROCEDURE")), 403);
        ok(request(nurseSession, post(url("/encounters/" + encounter + "/discharge-requests")), Map.of("reason", "Synthetic")), 403);
        ok(request(nurseSession, post(url("/encounters/" + encounter + "/complete")), Map.of("version", 1,
            "summary", "Synthetic", "instructions", "Synthetic", "followUp", "Synthetic")), 403);
    }

    @Test void closureRechecksSnapshotPredicatesInOriginalErrorOrderAndDoesNotRequirePayment() throws Exception {
        UUID encounter = walkIn(patient("Checklist lifecycle " + suffix)); start(encounter);
        assertCode(request(doctorSession, post(url("/encounters/" + encounter + "/start")), Map.of("version", 1)), 409, "INVALID_ENCOUNTER_STATE");
        assertCode(request(doctorSession, post(url("/encounters/" + encounter + "/start")), Map.of("version", 0)), 409, "STALE_VERSION");
        var r = resources();
        ok(request(doctorSession, put(url("/encounters/" + encounter + "/consultation-service")), Map.of("serviceId", r.service(), "version", 1)), 200);
        account("p4manager", "CLINIC_MANAGER"); account("p4cashier", "CASHIER");
        var managerSession = login("p4manager." + suffix); var cashierSession = login("p4cashier." + suffix);
        var policy = ok(request(managerSession, get(url("/clinic-policy")), null), 200);
        ok(request(managerSession, put(url("/clinic-policy")), Map.of("version", policy.get("version").asLong(), "autoRefundLimit", 0, "dischargeApprovalRequired", true)), 200);
        ok(request(managerSession, post(url("/service-prices")), Map.of("serviceId", r.service(), "amount", 100000, "currency", "VND", "effectiveFrom", Instant.now().minusSeconds(86400).toString())), 200);
        UUID medication = medicine("P4MED");
        UUID rx = id(ok(request(doctorSession, post(url("/encounters/" + encounter + "/prescriptions")), Map.of("items", List.of(Map.of(
            "medicationId", medication, "dose", "Synthetic", "route", "Synthetic", "frequency", "Synthetic", "durationDays", 1,
            "quantity", 1, "instructions", "Synthetic nonclinical example")))), 200));
        assertCode(submit(encounter), 409, "CLOSURE_CHECKLIST_INCOMPLETE");
        readyClinical(encounter, doctorSession);
        assertCode(submit(encounter), 409, "CLINICAL_WORK_REMAINS_UNRESOLVED");
        UUID pharmacist = account("p4pharmacist", "PHARMACIST");
        ok(request(managerSession, put(url("/medication-policy")), Map.of("source", "Synthetic reviewed teaching rules", "dataVersion", "p4-test", "enabled", true)), 200);
        ok(request(nurseSession, put(url("/encounters/" + encounter + "/medication-profile")), profile()), 200);
        ok(request(doctorSession, post(url("/prescriptions/" + rx + "/issue")).header("Idempotency-Key", "p4-resolve-draft"),
            Map.of("version", 0, "pharmacistId", pharmacist, "acknowledgedWarnings", List.of(), "safetyRevision", ok(request(doctorSession, get(url("/prescriptions/" + rx + "/safety")), null), 200).get("safetyRevision").asText())), 200);
        assertCode(submit(encounter), 409, "DISCHARGE_APPROVAL_REQUIRED");
        UUID approval = id(ok(request(doctorSession, post(url("/encounters/" + encounter + "/discharge-requests")), Map.of("reason", "Synthetic request")), 200));
        ok(request(managerSession, post(url("/discharge-requests/" + approval + "/decision")), Map.of("version", 0, "action", "APPROVE", "reason", "Independent synthetic approval")), 200);
        assertThat(checklist(encounter).get("canSubmit").asBoolean()).isTrue();
        // A previous ready GET is not authority: a later unverified measurement blocks submit.
        vitals(encounter, false);
        assertCode(submit(encounter), 409, "CLOSURE_CHECKLIST_INCOMPLETE");
        vitals(encounter, true);
        ok(submit(encounter), 200);
        assertThat(checklist(encounter).get("canComplete").asBoolean()).isTrue();
        ok(request(doctorSession, post(url("/encounters/" + encounter + "/return-for-correction")), Map.of("version", current(encounter).get("version").asLong())), 200);
        ok(submit(encounter), 200);
        assertThat(jdbc.queryForObject("select count(*) from medora.invoice where encounter_id=?", Integer.class, encounter)).isZero();
        var closed = close(encounter, doctorSession);
        assertThat(closed.get("status").asText()).isEqualTo("COMPLETED");
        assertThat(checklist(encounter).get("canComplete").asBoolean()).isFalse();
        var invoice = ok(request(cashierSession, post(url("/encounters/" + encounter + "/invoice")).header("Idempotency-Key", "p4-unpaid-invoice"), null), 200);
        assertThat(invoice.get("status").asText()).isEqualTo("DRAFT");
        assertThat(jdbc.queryForObject("select count(*) from medora.payment where invoice_id=?", Integer.class, id(invoice))).isZero();
    }

    @Test void soapRequiresEachSectionAndDiagnosisAndConcurrentAmendmentKeepsSignedHistory() throws Exception {
        UUID encounter = walkIn(patient("SOAP safeguards " + suffix)); start(encounter);
        String base = "/encounters/" + encounter;
        var full = soap(); UUID note = id(ok(request(doctorSession, post(url(base + "/notes")), full), 201));
        assertThat(current(encounter).get("hasNoteDraft").asBoolean()).isTrue();
        assertCode(request(doctorSession, post(url(base + "/notes/" + note + "/sign")), Map.of("version", 0)), 409, "DIAGNOSIS_REQUIRED");
        diagnosis(encounter);
        long version = 0;
        for (String section : List.of("subjective", "objective", "assessment", "plan")) {
            var partial = new HashMap<String,Object>(full); partial.put(section, ""); partial.put("version", version++);
            ok(request(doctorSession, put(url(base + "/notes/" + note)), partial), 200);
            assertCode(request(doctorSession, post(url(base + "/notes/" + note + "/sign")), Map.of("version", version)), 409, "REQUIRED_NOTE_SECTIONS_MISSING");
        }
        var restored = new HashMap<String,Object>(full); restored.put("version", version++);
        ok(request(doctorSession, put(url(base + "/notes/" + note)), restored), 200);
        var signed = ok(request(doctorSession, post(url(base + "/notes/" + note + "/sign")), Map.of("version", version)), 200);
        assertThat(current(encounter).get("latestSignedNoteId").asText()).isEqualTo(note.toString());
        restored.put("version", signed.get("version").asLong());
        assertCode(request(doctorSession, put(url(base + "/notes/" + note)), restored), 409, "SIGNED_NOTE_IMMUTABLE");
        long signedVersion = signed.get("version").asLong();
        assertThat(race(() -> request(doctorSession, post(url(base + "/notes/" + note + "/amendments")), Map.of("version", signedVersion, "reason", "Synthetic correction")).status(),
            () -> request(doctorSession, post(url(base + "/notes/" + note + "/amendments")), Map.of("version", signedVersion, "reason", "Synthetic correction")).status()))
            .containsExactlyInAnyOrder(201, 409);
        UUID amendment = jdbc.queryForObject("select id from medora.clinical_note where encounter_id=? and status='AMENDMENT_DRAFT'", UUID.class, encounter);
        assertThat(checklist(encounter).get("ready").asBoolean()).isFalse();
        ok(request(doctorSession, post(url(base + "/notes/" + amendment + "/abandon")), Map.of("version", 0)), 204);
        assertCode(request(doctorSession, post(url(base + "/notes/" + note + "/abandon")), Map.of("version", signedVersion)), 409, "AMENDMENT_DRAFT_REQUIRED");
        assertThatThrownBy(() -> jdbc.update("update medora.clinical_note set plan='tamper' where id=?", note)).hasMessageContaining("immutable");
        assertThat(jdbc.queryForObject("select plan from medora.clinical_note where id=?", String.class, note)).isEqualTo("Synthetic plan");
    }

    @Test void profileMissingIsSpecificAndConcurrentFirstCreationHasOneWinner() throws Exception {
        UUID encounter = walkIn(patient("Profile creation " + suffix)); String path = "/encounters/" + encounter + "/medication-profile";
        assertCode(request(nurseSession, get(url(path)), null), 404, "MEDICATION_PROFILE_NOT_FOUND");
        ok(request(otherDoctorSession, get(url(path)), null), 403);
        var stale = profile(); stale.put("version", 9);
        assertCode(request(nurseSession, put(url(path)), stale), 409, "STALE_VERSION");
        assertThat(race(() -> request(nurseSession, put(url(path)), profile()).status(),
            () -> request(nurseSession, put(url(path)), profile()).status())).containsExactlyInAnyOrder(200, 409);
        assertThat(ok(request(nurseSession, get(url(path)), null), 200).get("version").asLong()).isZero();
        assertThat(auditCount("MEDICATION_PROFILE_RECORDED")).isEqualTo(1);
    }

    @Test void profileRoundTripPreservesListsAndNeverLeaksOrSilentlyDropsLegacyReferences() throws Exception {
        UUID encounter = walkIn(patient("Profile round trip " + suffix)); UUID medication = medicine("P4DISABLED");
        jdbc.update("update medora.medication set enabled=false where id=?", medication);
        var input = profile(); input.put("allergyStatus", "RECORDED"); input.put("allergyCodes", List.of("ING1", "ING2"));
        input.put("conditionCodes", List.of("COND1")); input.put("currentMedicationIds", List.of(medication, medication));
        String path = "/encounters/" + encounter + "/medication-profile";
        var first = ok(request(nurseSession, put(url(path)), input), 200);
        assertThat(first.get("currentMedications").get(0).get("name").asText()).isEqualTo("Synthetic P4DISABLED");
        assertThat(first.get("currentMedicationIds").asText()).isEqualTo(medication.toString());
        input.put("version", 0); ok(request(nurseSession, put(url(path)), input), 200);
        assertThat(ok(request(nurseSession, get(url(path)), null), 200).get("allergyCodes").asText()).isEqualTo("ING1,ING2");
        UUID foreign = UUID.randomUUID();
        jdbc.update("insert into medora.medication(id,facility_id,code,name,ingredient_code,unit,enabled) values(?,?,?,?,?,?,true)", foreign, otherFacility, "FOREIGN", "Never expose foreign name", "ING-X", "tablet");
        String legacy = medication + "," + foreign + ",invalid-legacy-token";
        jdbc.update("update medora.medication_profile set current_medication_ids=? where patient_id=?", legacy, UUID.fromString(current(encounter).get("patientId").asText()));
        var read = ok(request(nurseSession, get(url(path)), null), 200);
        assertThat(read.get("currentMedicationIds").asText()).isEqualTo(legacy);
        assertThat(read.toString()).doesNotContain("Never expose foreign name");
        assertThat(read.get("currentMedications").size()).isEqualTo(1);
        input.put("version", 1); input.put("currentMedicationIds", List.of(medication, foreign));
        ok(request(nurseSession, put(url(path)), input), 404);
        input.put("currentMedicationIds", List.of("invalid-legacy-token"));
        ok(request(nurseSession, put(url(path)), input), 400);
        assertThat(ok(request(nurseSession, get(url(path)), null), 200).get("currentMedicationIds").asText()).isEqualTo(legacy);
    }

    @Test void profileValidationAndHistoryCorrectionsRejectInvalidWritesWithoutReplacingEvidence() throws Exception {
        UUID encounter = walkIn(patient("Clinical validation " + suffix)); String base = "/encounters/" + encounter;
        var invalid = profile(); invalid.remove("allergyStatus"); ok(request(nurseSession, put(url(base + "/medication-profile")), invalid), 422);
        invalid = profile(); invalid.put("allergyStatus", "RECORDED"); ok(request(nurseSession, put(url(base + "/medication-profile")), invalid), 422);
        invalid.put("allergyCodes", java.util.stream.IntStream.range(0, 41).mapToObj(i -> "ING" + i).toList());
        ok(request(nurseSession, put(url(base + "/medication-profile")), invalid), 422);
        ok(request(nurseSession, post(url(base + "/vitals")), Map.of("measuredAt", Instant.now().minusSeconds(1).toString(), "verified", true)), 422);
        ok(request(nurseSession, post(url(base + "/vitals")), Map.of("systolicMmhg", 80, "diastolicMmhg", 80, "measuredAt", Instant.now().minusSeconds(1).toString(), "verified", true)), 422);
        UUID history = id(ok(request(nurseSession, post(url(base + "/history")), Map.of("kind", "ALLERGY", "content", "Original history")), 201));
        var correction = new HashMap<String,Object>(Map.of("kind", "ALLERGY", "content", "Corrected history", "supersedesId", history));
        ok(request(nurseSession, post(url(base + "/history")), correction), 422);
        correction.put("correctionReason", "Synthetic correction"); ok(request(nurseSession, post(url(base + "/history")), correction), 201);
        ok(request(nurseSession, post(url(base + "/history")), correction), 409);
        assertThat(jdbc.queryForObject("select content from medora.patient_history where id=?", String.class, history)).isEqualTo("Original history");
    }

    @Test void priorVisitsUseTheCurrentCareRelationshipAndAuditBothVisitIds() throws Exception {
        UUID person = patient("Prior visits " + suffix);
        UUID old = id(ok(request(receptionistSession, post(url("/check-ins")), Map.of("patientId", person,
            "doctorId", otherDoctor, "nurseId", nurse, "identityVerified", true)), 201));
        ok(request(otherDoctorSession, post(url("/encounters/" + old + "/start")), Map.of("version", 0)), 200);
        readyClinical(old, otherDoctorSession);
        ok(request(otherDoctorSession, post(url("/encounters/" + old + "/submit-for-closure")), Map.of("version", 1)), 200);
        close(old, otherDoctorSession);
        jdbc.update("insert into medora.clinical_note(id,facility_id,encounter_id,sequence_number,status,subjective) values(?,?,?,?,?,?)",
            UUID.randomUUID(), facility, old, 2, "DRAFT", "Legacy unsigned private content");
        UUID context = walkIn(person), unrelated = walkIn(patient("Unrelated private visit " + suffix));
        String base = "/encounters/" + context + "/record/";
        var prior = ok(request(doctorSession, get(url(base + old)), null), 200);
        assertThat(prior.get("encounter").get("id").asText()).isEqualTo(old.toString());
        assertThat(prior.get("notes").size()).isEqualTo(1);
        ok(request(nurseSession, get(url(base + old)), null), 200);
        ok(request(otherDoctorSession, get(url(base + old)), null), 403);
        ok(request(doctorSession, get(url(base + unrelated)), null), 404);
        ok(request(doctorSession, get(url(base + UUID.randomUUID())), null), 404);
        assertThat(jdbc.queryForObject("select count(*) from medora.audit_event where target_id=? and related_id=? and action='LONGITUDINAL_VISIT_READ'", Integer.class, context, old)).isEqualTo(2);
        start(context); readyClinical(context, doctorSession); ok(submit(context), 200); close(context, doctorSession);
        ok(request(doctorSession, get(url(base + old)), null), 409);
        ok(request(doctorSession, get(url("/encounters/" + context + "/medication-profile")), null), 409);
    }

    @Test void closureWaitsForThePolicyTransactionBeforeCheckingSubmitOrComplete() throws Exception {
        account("p4manager", "CLINIC_MANAGER"); var managerSession = login("p4manager." + suffix);
        for (String action : List.of("submit-for-closure", "complete")) {
            var policy = ok(request(managerSession, get(url("/clinic-policy")), null), 200);
            ok(request(managerSession, put(url("/clinic-policy")), Map.of("version", policy.get("version").asLong(),
                "autoRefundLimit", 0, "dischargeApprovalRequired", false)), 200);
            UUID encounter = walkIn(patient("Policy race " + action + suffix)); start(encounter); readyClinical(encounter, doctorSession);
            if (action.equals("complete")) { ok(submit(encounter), 200); }
            var input = new HashMap<String,Object>(); input.put("version", current(encounter).get("version").asLong());
            if (action.equals("complete")) { input.putAll(Map.of("summary", "Synthetic", "instructions", "Synthetic", "followUp", "Synthetic")); }
            try (var connection = Objects.requireNonNull(jdbc.getDataSource()).getConnection(); var pool = Executors.newSingleThreadExecutor()) {
                connection.setAutoCommit(false);
                int blocker;
                try (var query = connection.prepareStatement("select pg_backend_pid()" ); var result = query.executeQuery()) { result.next(); blocker = result.getInt(1); }
                try (var lock = connection.prepareStatement("select id from medora.facility where id=? for update")) { lock.setObject(1, facility); lock.executeQuery().close(); }
                try (var update = connection.prepareStatement("update medora.clinic_policy set discharge_approval_required=true,version=version+1 where facility_id=?")) {
                    update.setObject(1, facility); update.executeUpdate();
                }
                var pending = pool.submit(() -> request(doctorSession, post(url("/encounters/" + encounter + "/" + action)), input));
                boolean waiting = false;
                try {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (!pending.isDone() && System.nanoTime() < deadline) {
                        waiting = Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from pg_stat_activity where ?=any(pg_blocking_pids(pid)))", Boolean.class, blocker));
                        if (waiting) { break; }
                        Thread.sleep(10);
                    }
                } finally { connection.commit(); }
                assertThat(waiting).as(action + " waits for facility/policy transaction").isTrue();
                assertCode(pending.get(10, TimeUnit.SECONDS), 409, "DISCHARGE_APPROVAL_REQUIRED");
                assertThat(current(encounter).get("status").asText()).isEqualTo(action.equals("complete") ? "AWAITING_CLOSURE" : "IN_CONSULTATION");
            }
        }
    }

    @Test void firstProfileCreationSerializesWithEncounterCompletion() throws Exception {
        UUID encounter = walkIn(patient("Profile completion race " + suffix)); start(encounter); readyClinical(encounter, doctorSession); ok(submit(encounter), 200);
        var statuses = race(() -> request(nurseSession, put(url("/encounters/" + encounter + "/medication-profile")), profile()).status(),
            () -> { close(encounter, doctorSession); return 200; });
        assertThat(statuses.get(0)).isIn(200, 409);
        assertThat(statuses.get(1)).isEqualTo(200);
        long before = auditCount("MEDICATION_PROFILE_RECORDED");
        assertCode(request(nurseSession, put(url("/encounters/" + encounter + "/medication-profile")), profile()), 409, "ENCOUNTER_COMPLETED");
        assertThat(auditCount("MEDICATION_PROFILE_RECORDED")).isEqualTo(before);
    }

    @Test void actualFacilityLockAllowsClinicalForeignKeyInsertsWhileSerializingProfileWrites() throws Exception {
        UUID encounter = walkIn(patient("Foreign key lock compatibility " + suffix));
        // Initialize the session CSRF token before concurrent requests test database locks.
        ok(request(nurseSession, get(url("/encounters/" + encounter)), null), 200);
        var locked = new CountDownLatch(1); var release = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(3)) {
            var holder = pool.submit(() -> new org.springframework.transaction.support.TransactionTemplate(transactionManager).execute(status -> {
                facilities.lock(facility).orElseThrow(); locked.countDown();
                try { if (!release.await(15, TimeUnit.SECONDS)) throw new AssertionError("Lock holder timed out"); }
                catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IllegalStateException(failure); }
                return true;
            }));
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            var profileWrite = pool.submit(() -> request(nurseSession, put(url("/encounters/" + encounter + "/medication-profile")), profile()));
            try {
                var screening = pool.submit(() -> {
                    vitals(encounter, true);
                    return request(nurseSession, post(url("/encounters/" + encounter + "/history")), Map.of("kind", "HISTORY", "content", "Synthetic history"));
                });
                // The actual JPA facility lock stays held while real MVC inserts reference it.
                ok(screening.get(10, TimeUnit.SECONDS), 201);
                assertThat(profileWrite.isDone())
                    .as(profileWrite.isDone() ? profileWrite.get().toString() : "Clinic writers still serialize on the facility").isFalse();
            } finally { release.countDown(); }
            assertThat(holder.get(5, TimeUnit.SECONDS)).isTrue();
            ok(profileWrite.get(10, TimeUnit.SECONDS), 200);
        } finally { release.countDown(); }
    }

    @Test void closureRejectsOutstandingAndCanceledButUnreviewedProcedureEvidence() throws Exception {
        UUID encounter = walkIn(patient("Procedure closure evidence " + suffix)); start(encounter); readyClinical(encounter, doctorSession);
        var resources = resources();
        UUID order = id(ok(request(doctorSession, post(url("/encounters/" + encounter + "/orders")).header("Idempotency-Key","legacy-procedure-2"), Map.of("serviceId", resources.service(),
            "reason", "Synthetic", "priority", "ROUTINE", "preparation", "Synthetic", "required", true, "kind", "LAB")), 200));
        assertThat(item(checklist(encounter), "PROCEDURES_REVIEWED").get("satisfied").asBoolean()).isFalse();
        assertThat(checklist(encounter).get("canSubmit").asBoolean()).isFalse();
        assertCode(submit(encounter), 409, "INVALID_ENCOUNTER_STATE");
        ok(request(doctorSession, post(url("/orders/" + order + "/actions")).header("Idempotency-Key","legacy-procedure-3"), Map.of("version", 0, "action", "CANCEL", "reason", "Synthetic cancellation")), 200);
        assertThat(item(checklist(encounter), "PROCEDURES_REVIEWED").get("satisfied").asBoolean()).isFalse();
        assertCode(submit(encounter), 409, "INVALID_ENCOUNTER_STATE");
        ok(request(doctorSession, post(url("/orders/" + order + "/review")).header("Idempotency-Key","legacy-procedure-4"), Map.of("version", 1, "reason", "Synthetic resolution reviewed")), 200);
        assertThat(item(checklist(encounter), "PROCEDURES_REVIEWED").get("satisfied").asBoolean()).isTrue();
        ok(submit(encounter), 200); close(encounter, doctorSession);
    }

    private JsonNode current(UUID encounter) throws Exception {
        return ok(request(doctorSession, get(url("/encounters/" + encounter)), null), 200);
    }
    private JsonNode checklist(UUID encounter) throws Exception {
        return ok(request(doctorSession, get(url("/encounters/" + encounter + "/closure-checklist")), null), 200);
    }
    private JsonNode item(JsonNode checklist, String code) {
        for (var item : checklist.get("items")) { if (item.get("code").asText().equals(code)) return item; }
        throw new AssertionError("Missing checklist item " + code);
    }
    private Result submit(UUID encounter) throws Exception {
        return request(doctorSession, post(url("/encounters/" + encounter + "/submit-for-closure")),
            Map.of("version", current(encounter).get("version").asLong()));
    }
    private JsonNode close(UUID encounter, MockHttpSession session) throws Exception {
        long version = ok(request(session, get(url("/encounters/" + encounter)), null), 200).get("version").asLong();
        return ok(request(session, post(url("/encounters/" + encounter + "/complete")), Map.of("version", version,
            "summary", "Synthetic summary", "instructions", "Synthetic instructions", "followUp", "Synthetic follow-up")), 200);
    }
    private void assertCode(Result result, int status, String code) {
        assertThat(ok(result, status).get("error").asText()).isEqualTo(code);
    }
    private Map<String,Object> soap() {
        return Map.of("subjective", "Synthetic symptoms", "objective", "Synthetic examination",
            "assessment", "Synthetic assessment", "plan", "Synthetic plan");
    }
    private void diagnosis(UUID encounter) throws Exception {
        ok(request(doctorSession, post(url("/encounters/" + encounter + "/diagnoses")),
            Map.of("code", "DEMO-001", "symptoms", "Synthetic symptoms")), 201);
    }
    private void vitals(UUID encounter, boolean verified) throws Exception {
        ok(request(nurseSession, post(url("/encounters/" + encounter + "/vitals")), Map.of("pulseBpm", 80, "verified", verified, "measuredAt", Instant.now().minusSeconds(1).toString())), 201);
    }
    private void readyClinical(UUID encounter, MockHttpSession clinician) throws Exception {
        ok(request(clinician, post(url("/encounters/" + encounter + "/diagnoses")), Map.of("code", "DEMO-001", "symptoms", "Synthetic symptoms")), 201);
        UUID note = id(ok(request(clinician, post(url("/encounters/" + encounter + "/notes")), soap()), 201));
        ok(request(clinician, post(url("/encounters/" + encounter + "/notes/" + note + "/sign")), Map.of("version", 0)), 200);
        vitals(encounter, true);
    }
    private UUID medicine(String code) throws Exception {
        return id(ok(request(adminSession, post(url("/medications")), Map.of("code", code, "name", "Synthetic " + code,
            "ingredientCode", "ING1", "unit", "tablet", "enabled", true)), 200));
    }
    private Map<String,Object> profile() {
        return new HashMap<>(Map.of("allergyStatus", "KNOWN_NONE", "allergyCodes", List.of(),
            "conditionCodes", List.of(), "currentMedicationIds", List.of()));
    }
    private long auditCount(String action) {
        return jdbc.queryForObject("select count(*) from medora.audit_event where facility_id=? and action=?", Long.class, facility, action);
    }
    private List<Integer> race(Callable<Integer> first, Callable<Integer> second) throws Exception {
        var barrier = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { barrier.await(); return first.call(); });
            var b = pool.submit(() -> { barrier.await(); return second.call(); });
            barrier.countDown(); return List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS));
        }
    }
}
