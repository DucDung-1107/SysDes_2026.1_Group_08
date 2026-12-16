package vn.medora.api;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;
import tools.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

class P6AuditIT extends IntegrationSupport {
    UUID auditor;
    MockHttpSession auditorSession;

    @BeforeEach void auditActor() throws Exception {
        auditor = account("auditreader", "AUDITOR");
        auditorSession = login("auditreader." + suffix);
    }

    Map<String,Object> period() {
        return new HashMap<>(Map.of("from", Instant.now().minusSeconds(3600).toString(),
            "to", Instant.now().plusSeconds(3600).toString()));
    }

    JsonNode search(Map<String,Object> input) throws Exception {
        return ok(request(auditorSession, post(url("/audit-events/search")), input), 200);
    }

    @Test void namedSearchFiltersPagesAndSourceKeysPreserveBothImmutableLedgers() throws Exception {
        UUID patient = patient("Đặng Audit " + suffix);
        var input = period(); input.putAll(Map.of("actor", reception, "target", patient, "action", "PATIENT_CREATED", "size", 1));
        var page = search(input);
        assertThat(page.get("totalElements").asInt()).isEqualTo(1);
        var event = page.get("items").get(0);
        assertThat(event.get("actorName").asText()).isEqualTo("Synthetic rec");
        assertThat(event.get("targetName").asText()).contains("Đặng Audit");
        assertThat(event.get("targetCode").asText()).startsWith("BN-");
        assertThat(event.toString()).doesNotContain("password", "symptoms", "storageKey");
        var key = event.get("id").asText();
        assertThat(ok(request(auditorSession, get(url("/audit-events/" + key)), null), 200).get("eventId").asText()).isEqualTo(event.get("eventId").asText());
        input.put("page", 1); assertThat(search(input).get("items").size()).isZero();

        var account = ok(request(adminSession, post("/api/admin/facilities/" + facility + "/accounts"),
            Map.of("username", "audit-target." + suffix, "displayName", "Synthetic audit target", "password", PASSWORD, "roles", List.of("NURSE"))), 201);
        UUID target = id(account);
        UUID sharedId = jdbc.queryForObject("select id from medora.identity_audit_event where target_account_id=? and action='ACCOUNT_CREATED'", UUID.class, target);
        jdbc.update("insert into medora.audit_event(id,facility_id,actor_id,action,target_type,target_id) values(?,?,?,'ACCOUNT_CREATED','USER',?)", sharedId, facility, admin, target);
        input = period(); input.putAll(Map.of("actor", admin, "target", target, "action", "ACCOUNT_CREATED", "size", 1));
        var first = search(input); input.put("page", 1); var second = search(input);
        assertThat(first.get("totalElements").asInt()).isEqualTo(2);
        assertThat(first.get("items").get(0).get("id").asText()).isNotEqualTo(second.get("items").get(0).get("id").asText());
        for (var row : List.of(first.get("items").get(0), second.get("items").get(0))) {
            var detail = ok(request(auditorSession, get(url("/audit-events/" + row.get("id").asText())), null), 200);
            assertThat(detail.get("eventSource")).isEqualTo(row.get("eventSource"));
        }
        var legacy = ok(request(auditorSession, get(url("/audit-events")).param("from", period().get("from").toString())
            .param("to", period().get("to").toString()).param("target", target.toString()), null), 200);
        assertThat(legacy.isArray()).isTrue(); UUID.fromString(legacy.get(0).get("id").asText());
        String before = jdbc.queryForObject("select row_to_json(a)::text from medora.audit_event a where id=?", String.class, sharedId);
        for (var mutation : List.of(put(url("/audit-events/" + key)), delete(url("/audit-events/" + key)))) {
            ok(request(auditorSession, mutation, Map.of("detail", "Forbidden overwrite")), 405);
        }
        assertThatThrownBy(() -> jdbc.update("update medora.audit_event set detail='forbidden' where id=?", sharedId)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("delete from medora.identity_audit_event where id=?", sharedId)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(jdbc.queryForObject("select row_to_json(a)::text from medora.audit_event a where id=?", String.class, sharedId)).isEqualTo(before);
    }

    @Test void invalidFiltersPermissionsAndForeignDetailsFailWithoutLeakingData() throws Exception {
        for (var input : List.of(Map.of("from", Instant.now().toString(), "to", Instant.now().minusSeconds(1).toString()),
            Map.of("from", Instant.now().minusSeconds(367L*86400).toString(), "to", Instant.now().toString()))) {
            assertThat(ok(request(auditorSession, post(url("/audit-events/search")), input), 422).get("fieldErrors").has("from")).isTrue();
        }
        ok(request(auditorSession, post(url("/audit-events/search")), Map.of()), 422);
        for (var invalid : Map.<String,Object>of("action", "lower-case", "page", -1, "size", 101).entrySet()) {
            var input = period(); input.put(invalid.getKey(), invalid.getValue());
            ok(request(auditorSession, post(url("/audit-events/search")), input), 422);
        }
        var input = period(); input.put("size", 0); ok(request(auditorSession, post(url("/audit-events/search")), input), 422);
        input = period(); input.put("actor", "not-a-uuid"); ok(request(auditorSession, post(url("/audit-events/search")), input), 400);
        input = period(); input.put("to",input.get("from")); ok(request(auditorSession,post(url("/audit-events/search")),input),422);
        ok(request(nurseSession, post(url("/audit-events/search")), period()), 403);
        ok(request(auditorSession, post("/api/facilities/" + otherFacility + "/audit-events/search"), period()), 403);
        ok(request(auditorSession, get(url("/audit-events/APPLICATION:" + UUID.randomUUID())), null), 404);
        UUID patient = patient("Private audit " + suffix);
        ok(request(nurseSession,post(url("/patient-audit/search")),Map.of("patientId",patient)),403);
        for(String invalidKey:List.of("bad","APPLICATION:not-a-uuid","OTHER:"+patient))
            ok(request(auditorSession,get(url("/audit-events/"+invalidKey)),null),404);
        for(String path:List.of("/audit-events/APPLICATION:"+UUID.randomUUID(),"/patients/"+patient+"/audit-events"))
            ok(request(nurseSession,get(url(path)),null),403);
        ok(request(nurseSession,get(url("/audit-events")).param("from",period().get("from").toString())
            .param("to",period().get("to").toString()),null),403);
        var scoped = period(); scoped.put("target", patient);
        String key = search(scoped).get("items").get(0).get("id").asText();
        assignments.saveAndFlush(new vn.medora.api.identity.UserRoleAssignment(accounts.findById(auditor).orElseThrow(),
            roles.findById("AUDITOR").orElseThrow(), facilities.findById(otherFacility).orElseThrow()));
        ok(request(auditorSession, get("/api/facilities/" + otherFacility + "/audit-events/" + key), null), 404);
        ok(request(auditorSession, post("/api/facilities/" + otherFacility + "/patient-audit/search"), Map.of("patientId", patient)), 404);
        ok(request(auditorSession, post(url("/audit-references/actors/search")), Map.of("q", "bad\u0000")), 422);
    }

    @Test void auditOnlySelectorsSearchNamesAndEmptyPagesStayEmpty() throws Exception {
        UUID patient = patient("Đặng Kiểm Toán " + suffix);
        var patients = ok(request(auditorSession, post(url("/audit-references/patients/search")), Map.of("q", "dang kiem toan")), 200);
        assertThat(patients.toString()).contains(patient.toString());
        assertThat(patients.toString()).doesNotContain("dateOfBirth", "phone", "identityNumber");
        var targets = ok(request(auditorSession, post(url("/audit-references/targets/search")), Map.of("q", "dang kiem toan")), 200);
        assertThat(targets.toString()).contains(patient.toString());
        assertThat(ok(request(auditorSession, post(url("/audit-references/actors/search")), Map.of("q", "rec." + suffix)), 200).toString()).contains(reception.toString());
        assertThat(ok(request(auditorSession, post(url("/audit-references/actions/search")), Map.of("q", "PATIENT_CREATED")), 200).toString()).contains("PATIENT_CREATED");
        var input = period(); input.put("action", "NEVER_RECORDED_" + suffix.toUpperCase(Locale.ROOT));
        var empty = search(input); assertThat(empty.get("totalElements").asInt()).isZero(); assertThat(empty.get("items").size()).isZero();
        for (String kind : List.of("actors", "targets", "actions", "patients")) {
            ok(request(nurseSession, post(url("/audit-references/" + kind + "/search")), Map.of()), 403);
        }
    }

    @Test void canonicalPatientTrailIncludesMergedHistoryAndRelatedEncounterEventsWithoutClinicalRead() throws Exception {
        UUID source = patient("Audit source " + suffix), target = patient("Audit canonical " + suffix);
        var merge = ok(request(receptionistSession, post(url("/merge-requests")).header("Idempotency-Key", "audit-merge-" + suffix),
            Map.of("sourceId", source, "targetId", target, "reason", "Synthetic same identity")), 200);
        account("auditregistrar", "AUTHORIZED_REGISTRAR"); var registrar = login("auditregistrar." + suffix);
        ok(request(registrar, post(url("/merge-requests/" + id(merge) + "/decision")).header("Idempotency-Key", "audit-merge-decision-" + suffix),
            Map.of("version", 0, "action", "APPROVE", "identityVerified", true, "reason", "Synthetic independent verification")), 200);
        UUID encounter = walkIn(target), linked = UUID.randomUUID();
        jdbc.update("insert into medora.audit_event(id,facility_id,actor_id,action,target_type,target_id,related_id) values(?,?,?,'SYNTHETIC_LINKED_EVENT','FACILITY',?,?)", linked, facility, reception, facility, encounter);
        var history = ok(request(auditorSession, post(url("/patient-audit/search")), Map.of("patientId", target, "size", 100)), 200);
        assertThat(history.get("items").toString()).contains(source.toString(), encounter.toString(), linked.toString());
        assertThat(history.get("totalElements").asInt()).isEqualTo(history.get("items").size());
        assertThat(history.get("items").toString()).contains(merge.get("id").asText());
        var fromSource = ok(request(auditorSession, post(url("/patient-audit/search")), Map.of("patientId", source, "size", 100)), 200);
        assertThat(fromSource.get("items").toString()).contains(target.toString(),encounter.toString(),merge.get("id").asText());
        ok(request(auditorSession, get(url("/encounters/" + encounter + "/notes")), null), 403);
        assertThat(ok(request(auditorSession, get(url("/patients/" + target + "/audit-events")), null), 200).isArray()).isTrue();
    }

    @Test void fixedPageBoundaryExcludesNewReadEventsAndFreeFormDetails() throws Exception {
        UUID person = patient("Audit boundary " + suffix);
        for (int i=0; i<5; i++) {
            jdbc.update("insert into medora.audit_event(id,facility_id,actor_id,action,target_type,target_id,detail) values(?,?,?,'SYNTHETIC_PRIVATE_DETAIL','PATIENT',?,?)",
                UUID.randomUUID(),facility,reception,person,"Synthetic clinical reason, phone and filename must stay private");
        }
        var first = ok(request(auditorSession, post(url("/patient-audit/search")), Map.of("patientId",person,"size",2)),200);
        var second = ok(request(auditorSession, post(url("/patient-audit/search")),
            Map.of("patientId",person,"size",2,"page",1,"asOf",first.get("asOf").asText())),200);
        assertThat(second.get("totalElements")).isEqualTo(first.get("totalElements"));
        var firstIds = new HashSet<String>(); first.get("items").forEach(row -> firstIds.add(row.get("id").asText()));
        second.get("items").forEach(row -> assertThat(firstIds).doesNotContain(row.get("id").asText()));
        for (var row : first.get("items")) {
            var detail = ok(request(auditorSession,get(url("/audit-events/"+row.get("id").asText())),null),200);
            assertThat(detail.get("detail").isNull()).isTrue();
            assertThat(detail.toString()).doesNotContain("Synthetic clinical reason");
        }
        var input=period(); input.put("size",2);
        var auditFirst=search(input); input.putAll(Map.of("page",1,"asOf",auditFirst.get("asOf").asText()));
        var auditSecond=search(input);
        assertThat(auditSecond.get("totalElements")).isEqualTo(auditFirst.get("totalElements"));
        firstIds.clear(); auditFirst.get("items").forEach(row -> firstIds.add(row.get("id").asText()));
        auditSecond.get("items").forEach(row -> assertThat(firstIds).doesNotContain(row.get("id").asText()));
    }

    @Test void patientTrailIncludesSchedulingNotificationAndDischargeTargetsWithoutRelatedId() throws Exception {
        UUID person=patient("Audit scheduling " + suffix); var resources=resources();
        UUID appointment=id(ok(request(receptionistSession,post(url("/appointments")).header("Idempotency-Key","audit-book"),
            booking(person,resources.room(),resources.service(),resources.at())),201));
        UUID manager=account("auditmanager","CLINIC_MANAGER"); var managerSession=login("auditmanager."+suffix);
        UUID template=id(ok(request(managerSession,post(url("/notification-templates")),
            Map.of("code","AUDIT","body","Synthetic appointment {{appointmentId}}","enabled",true)),200));
        UUID notification=id(ok(request(receptionistSession,post(url("/notifications")).header("Idempotency-Key","audit-notice"),
            Map.of("templateId",template,"appointmentId",appointment,"recipientId",doctor)),200));
        UUID encounter=walkIn(person);
        UUID discharge=id(ok(request(doctorSession,post(url("/encounters/"+encounter+"/discharge-requests"))
            .header("Idempotency-Key","audit-discharge"),Map.of("reason","Synthetic review request")),200));
        var history=ok(request(auditorSession,post(url("/patient-audit/search")),Map.of("patientId",person,"size",100)),200);
        assertThat(history.get("items").toString()).contains(appointment.toString(),notification.toString(),discharge.toString());
    }
}
