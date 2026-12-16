package vn.medora.api;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;
import tools.jackson.databind.json.JsonMapper;
import vn.medora.api.identity.UserRoleAssignment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** Behavioral API/DB evidence. Browser evidence is recorded separately, never inferred here. */
class P3WorkflowsIT extends IntegrationSupport {
    private static final Map<String, String> EVIDENCE = new TreeMap<>();

    private void evidence(String cases, String actual) {
        for (String id : cases.split(" ")) { EVIDENCE.put(id, actual); }
    }

    @AfterEach void removeSyntheticRole() {
        String role = "P3_" + suffix;
        jdbc.update("delete from medora.user_role_assignment where role_code=?", role);
        jdbc.update("delete from medora.role_permission where role_code=?", role);
        jdbc.update("delete from medora.app_role where code=?", role);
    }

    @AfterAll static void saveEvidence() throws Exception {
        Files.writeString(Path.of("target", "qa-p3-api-cases.json"),
            JsonMapper.builder().build().writeValueAsString(Map.of(
                "provenance", "Actual Spring MVC/security and isolated PostgreSQL; not browser or socket evidence",
                "cases", EVIDENCE)));
    }

    @Test void activePagesUseTheSameScopeForRowsAndCountsAndNeverIncludeClinicalBodies() throws Exception {
        List<UUID> encounters = new ArrayList<>();
        for (int index = 0; index < 7; index++) {
            encounters.add(id(ok(request(receptionistSession, post(url("/check-ins")),
                Map.of("patientId", patient("Active person " + index + " " + suffix),
                    "doctorId", doctor, "identityVerified", true)), 201)));
        }
        UUID first = encounters.getFirst();
        ok(request(receptionistSession, put(url("/encounters/" + first + "/nurse")),
            Map.of("nurseId", nurse, "version", 0)), 200);
        var summary = ok(request(receptionistSession, get(url("/active-encounters")).param("size", "5"), null), 200);
        assertThat(summary.get("items").size()).isEqualTo(5);
        assertThat(summary.get("totalElements").asInt()).isEqualTo(7);
        assertThat(summary.toString()).doesNotContain("summary", "instructions", "followUp", "subjective", "assessment");
        var second = ok(request(receptionistSession, get(url("/active-encounters")).param("page", "1").param("size", "5"), null), 200);
        assertThat(second.get("items").size()).isEqualTo(2);
        assertThat(second.get("items").toString()).doesNotContain(first.toString());
        assertThat(ok(request(otherDoctorSession, get(url("/active-encounters")), null), 200)
            .get("totalElements").asInt()).isZero();
        assertThat(ok(request(nurseSession, get(url("/active-encounters")), null), 200)
            .get("totalElements").asInt()).isEqualTo(1);
        assertThat(ok(request(receptionistSession, get(url("/queue")), null), 200).size()).isEqualTo(7);
        assertThat(ok(request(nurseSession, get(url("/queue")), null), 200).size()).isEqualTo(1);
        ok(request(doctorSession, post(url("/encounters/" + first + "/start")), Map.of("version", 1)), 200);
        var filtered = ok(request(receptionistSession,
            get(url("/active-encounters")).param("status", "IN_CONSULTATION"), null), 200);
        assertThat(filtered.get("totalElements").asInt()).isEqualTo(1);
        assertThat(filtered.get("items").get(0).get("id").asText()).isEqualTo(first.toString());
        evidence("TC-QA06-S01 TC-QA06-S02 TC-QA06-S03 TC-QA34-S02 TC-QA34-F01 TC-QA34-F03",
            "200: 7 scoped active encounters, pages 5+2, nurse sees 1, unassigned doctor sees 0; filtered count=1; clinical keys absent");
    }

    @Test void appointmentPermissionAloneDoesNotGrantFullQueueAndAuthorizationPrecedesSemanticValidation() throws Exception {
        UUID privateEncounter = walkIn(patient("Private queue " + suffix));
        // A custom extra grant deliberately models an over-granted clinician without a receptionist role.
        jdbc.update("insert into medora.app_role(code,name) values(?,?)", "P3_" + suffix, "Synthetic appointment grant");
        jdbc.update("insert into medora.role_permission(role_code,permission_code) values(?,'appointment.write')", "P3_" + suffix);
        assignments.saveAndFlush(new UserRoleAssignment(accounts.findById(otherDoctor).orElseThrow(),
            roles.findById("P3_" + suffix).orElseThrow(), facilities.findById(facility).orElseThrow()));
        var page = ok(request(otherDoctorSession, get(url("/active-encounters")), null), 200);
        assertThat(page.get("totalElements").asInt()).isZero();
        var resources = resources();
        UUID appointment = id(ok(request(receptionistSession, post(url("/appointments")).header("Idempotency-Key", "over-grant-scope"),
            booking(patient("Scoped appointment " + suffix), resources.room(), resources.service(), resources.at())), 201));
        ok(request(otherDoctorSession, put(url("/encounters/" + privateEncounter + "/nurse")),
            Map.of("nurseId", nurse, "version", 0)), 403);
        ok(request(otherDoctorSession, post(url("/appointments/" + appointment + "/transitions")),
            Map.of("action", "CONFIRM", "version", 0)), 403);
        ok(request(otherDoctorSession, get(url("/appointments/" + appointment + "/events")), null), 403);
        ok(request(otherDoctorSession, get(url("/appointments/requests/over-grant-scope")), null), 403);
        var stolen = booking(patient("Forbidden booking " + suffix), resources.room(), resources.service(), resources.at().plusSeconds(7200));
        ok(request(otherDoctorSession, post(url("/appointments")).header("Idempotency-Key", "p3-denied-create"), stolen), 403);
        var changed = new HashMap<String,Object>(stolen); changed.remove("patientId");
        changed.put("version", 0); changed.put("reason", "Forbidden change");
        ok(request(otherDoctorSession, put(url("/appointments/" + appointment + "/schedule")), changed), 403);
        ok(request(otherDoctorSession, post(url("/check-ins")), Map.of("patientId", patient("Forbidden check-in " + suffix),
            "doctorId", doctor, "identityVerified", true)), 403);
        // The explicit grant still permits this doctor's own appointment workflow.
        ok(request(adminSession, post(url("/provider-services")), Map.of("providerId", otherDoctor, "serviceId", resources.service())), 204);
        var ownWork = shift("WORK", resources.at(), resources.at().plusSeconds(10800)); ownWork.put("providerId", otherDoctor);
        ok(request(adminSession, post(url("/staff-schedules")), ownWork), 201);
        var own = new HashMap<String,Object>(stolen); own.put("providerId", otherDoctor);
        UUID ownId = id(ok(request(otherDoctorSession, post(url("/appointments")).header("Idempotency-Key", "p3-own-create"), own), 201));
        ok(request(otherDoctorSession, get(url("/appointments/requests/p3-own-create")), null), 200);
        ok(request(otherDoctorSession, post(url("/appointments/" + ownId + "/transitions")), Map.of("version", 0, "action", "CONFIRM")), 200);
        assertThat(jdbc.queryForObject("select version from medora.appointment where id=?", Long.class, appointment)).isZero();
        var from = resources.at().minusSeconds(3600); var to = resources.at().plusSeconds(3600);
        assertThat(ok(request(otherDoctorSession, get(url("/appointments")).param("from", from.toString()).param("to", to.toString()), null), 200).size()).isZero();
        assertThat(ok(request(receptionistSession, get(url("/appointments")).param("from", from.toString()).param("to", to.toString()), null), 200).size()).isEqualTo(1);
        assertThat(ok(request(otherDoctorSession, get(url("/queue")), null), 200).size()).isZero();
        ok(request(receptionistSession, get("/api/facilities/" + otherFacility + "/active-encounters")
            .param("status", "COMPLETED").param("page", "-1"), null), 403);
        ok(request(adminSession, get(url("/active-encounters")).param("status", "INVALID"), null), 403);
        for (String status : List.of("COMPLETED", "INVALID")) {
            ok(request(receptionistSession, get(url("/active-encounters")).param("status", status), null), 422);
        }
        ok(request(receptionistSession, get(url("/active-encounters")).param("size", "101"), null), 422);
        ok(request(receptionistSession, get(url("/active-encounters")).param("page", "-1"), null), 422);
        evidence("TC-QA36-F02", "403 before semantic validation for unauthorized facility/role; over-granted unassigned doctor still receives 0 rows on both APIs");
    }

    @Test void patientValidationAndIdentityConflictsRetainExistingRows() throws Exception {
        String[] fields = {"fullName", "dateOfBirth", "sex", "dateOfBirth", "phone"};
        Object[] values = {"", null, null, "2999-01-01", "not-a-phone"};
        String[] cases = {"TC-QA04-F01", "TC-QA04-F02", "TC-QA04-F03", "TC-QA04-F05", "TC-QA04-F06"};
        for (int index = 0; index < fields.length; index++) {
            var input = patientInput("Invalid patient " + suffix);
            input.put(fields[index], values[index]);
            ok(request(receptionistSession, post(url("/patients")), input), 422);
            evidence(cases[index], "422; invalid creation has no patient row");
        }
        var calendar = patientInput("Impossible date " + suffix);
        calendar.put("dateOfBirth", "2026-02-30");
        ok(request(receptionistSession, post(url("/patients")), calendar), 400);
        assertThat(jdbc.queryForObject("select count(*) from medora.patient where facility_id=?", Integer.class, facility)).isZero();
        UUID patient = patient("Identity review " + suffix);
        var duplicate = patientInput("Identity review " + suffix);
        ok(request(receptionistSession, post(url("/patients")), duplicate), 409);
        assertThat(ok(request(receptionistSession, post(url("/patients/duplicate-check")), duplicate), 200).size()).isEqualTo(1);
        var changed = patientInput("Updated identity " + suffix); changed.put("version", 0);
        ok(request(receptionistSession, put(url("/patients/" + patient)), changed), 200);
        ok(request(receptionistSession, put(url("/patients/" + patient)), changed), 409);
        assertThat(ok(request(receptionistSession, post(url("/patients/search")),
            Map.of("q", "Updated identity", "page", 0, "size", 20)), 200).get("totalElements").asInt()).isEqualTo(1);
        evidence("TC-QA04-S01 TC-QA04-S02 TC-QA04-S03 TC-QA04-S04 TC-QA04-F04 TC-QA04-F07 TC-QA04-F08",
            "Create201, search/detail/update200, duplicate and stale409, impossible calendar400; rejected writes preserve saved version");
    }

    @Test void activeBookingsProtectRoomConfigurationAndFailureRollsBackVersionAndAudit() throws Exception {
        var resources = resources();
        ok(request(receptionistSession, post(url("/appointments")).header("Idempotency-Key", "p3-room-booking"),
            booking(patient("Protected room " + suffix), resources.room(), resources.service(), resources.at())), 201);
        var input = roomInput("R1", false, 0);
        long audits = auditCount("ROOM_SAVED");
        ok(request(adminSession, put(url("/rooms/" + resources.room())), input), 409);
        input.put("enabled", true); input.put("equipment", "ECG");
        ok(request(adminSession, put(url("/rooms/" + resources.room())), input), 409);
        input.put("equipment", ""); input.put("roomType", "SURGERY");
        ok(request(adminSession, put(url("/rooms/" + resources.room())), input), 409);
        input.put("roomType", "CONSULTATION");
        var saved = ok(request(adminSession, get(url("/rooms")), null), 200).get(0);
        assertThat(saved.get("version").asLong()).isZero();
        assertThat(saved.get("enabled").asBoolean()).isTrue();
        assertThat(auditCount("ROOM_SAVED")).isEqualTo(audits);
        input.put("equipment", ""); input.put("name", "Safe metadata update");
        assertThat(ok(request(adminSession, put(url("/rooms/" + resources.room())), input), 200)
            .get("version").asLong()).isEqualTo(1);
        evidence("TC-QA08-S01 TC-QA08-S02 TC-QA08-F06", "Create201/name update200; disabling or changing booked resources409; rejected configuration/version/audit unchanged");
    }

    @Test void roomAndServiceInputsRejectEveryInvalidCatalogShape() throws Exception {
        resources();
        String[] fields = {"code", "code", "name", "roomType"};
        String[] values = {"", "bad code", "x".repeat(161), "invalid type!"};
        String[] cases = {"TC-QA08-F01", "TC-QA08-F03", "TC-QA08-F04", "TC-QA08-F05"};
        for (int index = 0; index < fields.length; index++) {
            var input = roomInput("NEW", true, 0); input.put(fields[index], values[index]);
            ok(request(adminSession, post(url("/rooms")), input), 422);
            evidence(cases[index], "422; invalid room input rejected before persistence");
        }
        ok(request(adminSession, post(url("/rooms")), roomInput("R1", true, 0)), 409);
        var service = serviceInput("NEW"); service.put("code", "");
        ok(request(adminSession, post(url("/services")), service), 422);
        service.put("code", "S1");
        ok(request(adminSession, post(url("/services")), service), 409);
        service.put("code", "NEW"); service.put("durationMinutes", 0);
        ok(request(adminSession, post(url("/services")), service), 422);
        evidence("TC-QA08-F02 TC-QA09-F01 TC-QA09-F02 TC-QA09-F03", "Duplicate code409; empty service code and nonpositive duration422");
    }

    @Test void requirementsNeedOneEnabledMatchingRoomAndCannotChangeUnderOpenAppointments() throws Exception {
        account("manager", "CLINIC_MANAGER"); var managerSession = login("manager." + suffix);
        var resources = resources();
        var room = roomInput("R1", true, 0); room.put("equipment", "ECG");
        ok(request(adminSession, put(url("/rooms/" + resources.room())), room), 200);
        var second = roomInput("R2", true, 0); second.put("equipment", "MONITOR");
        ok(request(adminSession, post(url("/rooms")), second), 201);
        for (var requirements : List.of(
            Map.of("requiredRoomType", "MISSING", "requiredEquipment", "", "version", 0),
            Map.of("requiredRoomType", "CONSULTATION", "requiredEquipment", "MISSING", "version", 0),
            Map.of("requiredRoomType", "CONSULTATION", "requiredEquipment", "ECG,MONITOR", "version", 0))) {
            ok(request(managerSession, put(url("/services/" + resources.service() + "/requirements")), requirements), 422);
        }
        var configured = ok(request(managerSession, put(url("/services/" + resources.service() + "/requirements")),
            Map.of("requiredRoomType", " consultation ", "requiredEquipment", "ecg\r\nECG", "version", 0)), 200);
        assertThat(configured.get("requiredEquipment").asText()).isEqualTo("ECG");
        ok(request(receptionistSession, post(url("/appointments")).header("Idempotency-Key", "p3-requirements-booking"),
            booking(patient("Configured service " + suffix), resources.room(), resources.service(), resources.at())), 201);
        long audits = auditCount("SERVICE_REQUIREMENTS_SAVED");
        ok(request(managerSession, put(url("/services/" + resources.service() + "/requirements")),
            Map.of("requiredRoomType", "", "requiredEquipment", "", "version", 1)), 409);
        assertThat(auditCount("SERVICE_REQUIREMENTS_SAVED")).isEqualTo(audits);
        assertThat(jdbc.queryForObject("select version from medora.clinic_service where id=?", Long.class, resources.service())).isEqualTo(1);
        evidence("TC-QA09-S01 TC-QA09-S03 TC-QA09-F04 TC-QA09-F05 TC-QA09-F06",
            "Only single enabled matching room accepted200; missing/split inventory422; open-booking change409 with unchanged version/audit");
    }

    @Test void duplicateCapabilitiesAreExplicitAndProviderScopeRemainsPrivate() throws Exception {
        var resources = resources(); long audits = auditCount("PROVIDER_CAPABILITY_ADDED");
        var body = Map.of("providerId", doctor, "serviceId", resources.service());
        assertThat(ok(request(adminSession, post(url("/provider-services")), body), 409)
            .get("error").asText()).isEqualTo("PROVIDER_SERVICE_EXISTS");
        ok(request(nurseSession, post(url("/provider-services")), body), 403);
        ok(request(adminSession, post(url("/provider-services")), Map.of("providerId", UUID.randomUUID(), "serviceId", resources.service())), 404);
        ok(request(adminSession, post(url("/provider-services")), Map.of("providerId", doctor, "serviceId", UUID.randomUUID())), 404);
        assertThat(auditCount("PROVIDER_CAPABILITY_ADDED")).isEqualTo(audits);
        assertThat(jdbc.queryForObject("select count(*) from medora.provider_service where facility_id=?", Integer.class, facility)).isEqualTo(1);
        evidence("TC-QA11-S01 TC-QA11-F01 TC-QA11-F02 TC-QA11-F03 TC-QA11-F04",
            "Initial capability204, duplicate409, unknown doctor/service404, unauthorized403; exactly one relation and successful audit");
    }

    @Test void dateRangesAreHalfOpenAndAvailabilityRequiresCompleteResources() throws Exception {
        var resources = resources(); Instant from = resources.at().minusSeconds(3600);
        var appointments = get(url("/appointments")).param("from", from.toString()).param("to", from.plusSeconds(31 * 86400L).toString());
        ok(request(receptionistSession, appointments, null), 200);
        ok(request(receptionistSession, get(url("/appointments")).param("from", from.toString())
            .param("to", from.plusSeconds(31 * 86400L + 1).toString()), null), 422);
        for (String missing : List.of("providerId", "roomId", "serviceId")) {
            var query = get(url("/availability")).param("from", from.toString()).param("to", from.plusSeconds(3600).toString());
            if (!missing.equals("providerId")) { query.param("providerId", doctor.toString()); }
            if (!missing.equals("roomId")) { query.param("roomId", resources.room().toString()); }
            if (!missing.equals("serviceId")) { query.param("serviceId", resources.service().toString()); }
            ok(request(receptionistSession, query, null), 400);
        }
        for (long seconds : List.of(0L, -1L, 86401L)) {
            ok(request(receptionistSession, get(url("/availability")).param("providerId", doctor.toString())
                .param("roomId", resources.room().toString()).param("serviceId", resources.service().toString())
                .param("from", from.toString()).param("to", from.plusSeconds(seconds).toString()), null), 422);
        }
        var empty = ok(request(receptionistSession, get(url("/availability")).param("providerId", doctor.toString())
            .param("roomId", resources.room().toString()).param("serviceId", resources.service().toString())
            .param("from", from.plusSeconds(3 * 86400).toString()).param("to", from.plusSeconds(3 * 86400 + 3600).toString()), null), 200);
        assertThat(empty.size()).isZero();
        evidence("TC-QA07-F01 TC-QA07-F02 TC-QA07-F03 TC-QA07-F04 TC-QA07-F05 TC-QA07-F06 TC-QA35-F01",
            "Missing resource400, invalid or >1day availability422, no-slot empty200; exact31day appointment range200,31days+1second422");
    }

    @Test void shiftsAreHalfOpenGlobalAndConcurrentOverlapHasOneWinner() throws Exception {
        Instant start = Instant.now().plusSeconds(3 * 86400);
        ok(request(adminSession, post(url("/staff-schedules")), shift("WORK", start, start.plusSeconds(3600))), 201);
        ok(request(adminSession, post(url("/staff-schedules")), shift("WORK", start.plusSeconds(3600), start.plusSeconds(7200))), 201);
        ok(request(adminSession, post(url("/staff-schedules")), shift("WORK", start.plusSeconds(30), start.plusSeconds(60))), 409);
        ok(request(adminSession, post(url("/staff-schedules")), shift("ABSENCE", start, start.plusSeconds(600))), 201);
        ok(request(adminSession, post(url("/staff-schedules")), shift("ABSENCE", start.plusSeconds(30), start.plusSeconds(60))), 409);
        ok(request(adminSession, post(url("/staff-schedules")), shift("WORK", start, start)), 422);
        var invalidStaff = shift("WORK", start.plusSeconds(86400), start.plusSeconds(90000)); invalidStaff.put("providerId", nurse);
        ok(request(adminSession, post(url("/staff-schedules")), invalidStaff), 422);
        assignments.saveAndFlush(new UserRoleAssignment(accounts.findById(doctor).orElseThrow(),
            roles.findById("DOCTOR").orElseThrow(), facilities.findById(otherFacility).orElseThrow()));
        assignments.saveAndFlush(new UserRoleAssignment(accounts.findById(admin).orElseThrow(),
            roles.findById("SYSTEM_ADMINISTRATOR").orElseThrow(), facilities.findById(otherFacility).orElseThrow()));
        var secondSession = login("admin." + suffix);
        Instant concurrent = start.plusSeconds(2 * 86400);
        var statuses = race(
            () -> request(adminSession, post(url("/staff-schedules")), shift("WORK", concurrent, concurrent.plusSeconds(3600))).status(),
            () -> request(secondSession, post("/api/facilities/" + otherFacility + "/staff-schedules"),
                shift("WORK", concurrent, concurrent.plusSeconds(3600))).status());
        assertThat(statuses).containsExactlyInAnyOrder(201, 409);
        evidence("TC-QA10-S01 TC-QA10-S02 TC-QA10-F01 TC-QA10-F02 TC-QA10-F05",
            "Adjacent WORK201; same-kind overlaps409; ABSENCE inside WORK201; bad range/role422; cross-facility race yields201+409");
    }

    @Test void absenceAndBookingRaceNeverCommitBoth() throws Exception {
        var resources = resources(); UUID person = patient("Absence race " + suffix);
        var secondSession = login("admin." + suffix);
        var statuses = race(
            () -> request(receptionistSession, post(url("/appointments")).header("Idempotency-Key", "p3-absence-race"),
                booking(person, resources.room(), resources.service(), resources.at())).status(),
            () -> request(secondSession, post(url("/staff-schedules")),
                shift("ABSENCE", resources.at(), resources.at().plusSeconds(3600))).status());
        assertThat(statuses).containsExactlyInAnyOrder(201, 409);
        int bookings = jdbc.queryForObject("select count(*) from medora.appointment where facility_id=?", Integer.class, facility);
        int absences = jdbc.queryForObject("select count(*) from medora.staff_schedule where facility_id=? and kind='ABSENCE'", Integer.class, facility);
        assertThat(bookings + absences).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from medora.resource_booking where resource_id=? and active", Integer.class, doctor)).isEqualTo(bookings);
        evidence("TC-QA10-F04 TC-QA07-F07", "Concurrent absence vs booking returns201+409; exactly one domain effect and no orphan resource booking");
    }

    @Test void catalogUpdatesAndImpossibleScheduleDatesHaveExplicitOutcomes() throws Exception {
        var resources = resources();
        var room = roomInput("R1", false, 0);
        assertThat(ok(request(adminSession, put(url("/rooms/" + resources.room())), room), 200).get("enabled").asBoolean()).isFalse();
        room.put("enabled", true); room.put("version", 1);
        assertThat(ok(request(adminSession, put(url("/rooms/" + resources.room())), room), 200).get("enabled").asBoolean()).isTrue();
        var service = serviceInput("S1"); service.put("version", 0); service.put("durationMinutes", 30);
        assertThat(ok(request(adminSession, put(url("/services/" + resources.service())), service), 200).get("durationMinutes").asInt()).isEqualTo(30);
        var schedule = shift("WORK", resources.at().plusSeconds(86400), resources.at().plusSeconds(90000));
        schedule.put("startsAt", "2026-02-30T10:00:00Z");
        ok(request(adminSession, post(url("/staff-schedules")), schedule), 400);
        evidence("TC-QA08-S03 TC-QA09-S02 TC-QA10-F03", "Unused room disable/enable200; service duration update200; impossible timestamp400");
    }

    @Test void checkInIdentityRolesAndStaleNurseAssignmentAreEnforced() throws Exception {
        UUID person = patient("Check-in validation " + suffix);
        var input = new HashMap<String,Object>(Map.of("patientId", person, "doctorId", doctor, "identityVerified", false));
        ok(request(receptionistSession, post(url("/check-ins")), input), 422);
        input.put("identityVerified", true); input.put("doctorId", UUID.randomUUID());
        ok(request(receptionistSession, post(url("/check-ins")), input), 404);
        input.put("doctorId", nurse);
        ok(request(receptionistSession, post(url("/check-ins")), input), 422);
        input.put("doctorId", doctor); input.put("nurseId", doctor);
        ok(request(receptionistSession, post(url("/check-ins")), input), 422);
        input.remove("nurseId");
        UUID encounter = id(ok(request(receptionistSession, post(url("/check-ins")), input), 201));
        ok(request(receptionistSession, post(url("/check-ins")), input), 409);
        var assignment = Map.of("nurseId", nurse, "version", 0);
        ok(request(receptionistSession, put(url("/encounters/" + encounter + "/nurse")), assignment), 200);
        ok(request(receptionistSession, put(url("/encounters/" + encounter + "/nurse")), assignment), 409);
        evidence("TC-QA06-F01 TC-QA06-F02 TC-QA06-F03 TC-QA06-F04 TC-QA06-F05 TC-QA36-F04",
            "Unverified422, unknown doctor404, wrong doctor/nurse role422, active duplicate409, stale nurse version409");
    }

    @Test void appointmentRejectionsPreserveReservationAndEventHistory() throws Exception {
        var resources = resources(); UUID person = patient("Booking failures " + suffix);
        ok(request(receptionistSession, post(url("/appointments")).header("Idempotency-Key", "p3-past"),
            booking(person, resources.room(), resources.service(), Instant.now().minusSeconds(60))), 422);
        UUID appointment = id(ok(request(receptionistSession, post(url("/appointments")).header("Idempotency-Key", "p3-transitions"),
            booking(person, resources.room(), resources.service(), resources.at())), 201));
        UUID secondRoom = id(ok(request(adminSession, post(url("/rooms")), roomInput("P3_SECOND", true, 0)), 201));
        ok(request(adminSession, post(url("/provider-services")), Map.of("providerId", otherDoctor, "serviceId", resources.service())), 204);
        var otherShift = shift("WORK", resources.at().minusSeconds(1800), resources.at().plusSeconds(3600));
        otherShift.put("providerId", otherDoctor);
        ok(request(adminSession, post(url("/staff-schedules")), otherShift), 201);
        var sameDoctor = booking(patient("Doctor collision " + suffix), secondRoom, resources.service(), resources.at());
        ok(request(receptionistSession, post(url("/appointments")).header("Idempotency-Key", "p3-doctor-conflict"), sameDoctor), 409);
        var sameRoom = new HashMap<>(booking(patient("Room collision " + suffix), resources.room(), resources.service(), resources.at()));
        sameRoom.put("providerId", otherDoctor);
        ok(request(receptionistSession, post(url("/appointments")).header("Idempotency-Key", "p3-room-conflict"), sameRoom), 409);
        String transitions = "/appointments/" + appointment + "/transitions";
        ok(request(receptionistSession, post(url(transitions)), Map.of("action", "CANCEL", "version", 0)), 422);
        ok(request(receptionistSession, post(url(transitions)), Map.of("action", "NO_SHOW", "version", 0)), 409);
        assertThat(ok(request(receptionistSession, get(url("/appointments/" + appointment + "/events")), null), 200).size()).isEqualTo(1);
        ok(request(receptionistSession, post(url(transitions)), Map.of("action", "CANCEL", "version", 0, "reason", "Synthetic cancellation")), 200);
        var changed = new HashMap<>(booking(person, resources.room(), resources.service(), resources.at().plusSeconds(3600)));
        changed.put("version", 1); changed.put("reason", "Cannot reschedule canceled appointment");
        ok(request(receptionistSession, put(url("/appointments/" + appointment + "/schedule")), changed), 409);
        assertThat(jdbc.queryForObject("select count(*) from medora.resource_booking where appointment_id=? and active", Integer.class, appointment)).isZero();
        assertThat(ok(request(receptionistSession, get(url("/appointments/" + appointment + "/events")), null), 200).size()).isEqualTo(2);
        Instant tomorrow = resources.at().plusSeconds(86400);
        ok(request(adminSession, post(url("/staff-schedules")), shift("WORK", tomorrow, tomorrow.plusSeconds(3600))), 201);
        UUID future = id(ok(request(receptionistSession, post(url("/appointments")).header("Idempotency-Key", "p3-future-day"),
            booking(person, resources.room(), resources.service(), tomorrow)), 201));
        ok(request(receptionistSession, post(url("/check-ins")), Map.of("patientId", person, "doctorId", doctor,
            "appointmentId", future, "identityVerified", true)), 409);
        evidence("TC-QA05-F02 TC-QA05-F03 TC-QA05-F08", "Separate doctor-only and room-only collisions409; next clinic-day check-in409");
        evidence("TC-QA05-F01 TC-QA05-F05 TC-QA05-F06 TC-QA05-F07 TC-QA05-S04 TC-QA05-S07",
            "Past422; missing cancellation reason422; early no-show409; canceled reschedule409; cancellation200 releases both resources and exactly one event");
    }

    @Test void patientProfileLinksFailSafelyForMissingOrUnauthorizedRecords() throws Exception {
        UUID person = patient("Protected profile " + suffix);
        assertThat(ok(request(receptionistSession, get(url("/patients/" + UUID.randomUUID())), null), 404).toString())
            .doesNotContain("fullName", "dateOfBirth");
        assertThat(ok(request(adminSession, get(url("/patients/" + person)), null), 403).toString())
            .doesNotContain("Protected profile", "fullName");
        evidence("TC-QA33-F01 TC-QA33-F02", "Patient profile404 missing,403 denied with no administrative or clinical payload");
    }

    @Test void mergedSourceCannotBeUpdatedEvenWithItsCurrentVersion() throws Exception {
        UUID source = patient("Merged immutable source " + suffix), target = patient("Canonical target " + suffix);
        account("p3registrar", "AUTHORIZED_REGISTRAR"); var registrar = login("p3registrar." + suffix);
        UUID merge = id(ok(request(receptionistSession, post(url("/merge-requests")).header("Idempotency-Key", "p3-merge-source"),
            Map.of("sourceId", source, "targetId", target, "reason", "Synthetic confirmed duplicate")), 200));
        ok(request(registrar, post(url("/merge-requests/" + merge + "/decision")).header("Idempotency-Key", "p3-merge-decision"),
            Map.of("version", 0, "action", "APPROVE", "identityVerified", true, "reason", "Synthetic registrar review")), 200);
        var saved = ok(request(receptionistSession, get(url("/patients/" + source)), null), 200);
        var changed = patientInput("Should never replace immutable source"); changed.put("version", saved.get("version").asLong());
        long audits = auditCount("PATIENT_UPDATED");
        ok(request(receptionistSession, put(url("/patients/" + source)), changed), 409);
        assertThat(ok(request(receptionistSession, get(url("/patients/" + source)), null), 200)).isEqualTo(saved);
        assertThat(auditCount("PATIENT_UPDATED")).isEqualTo(audits);
        evidence("TC-QA04-F09", "After real merge approval, edit merged source with current version409; source row/version and update audit unchanged");
    }

    @Test void equipmentNormalizationAndLimitsAreSharedByRoomsAndRequirements() throws Exception {
        var input = roomInput("NORMALIZED", true, 0); input.put("equipment", " ecg\r\nECG, monitor ");
        var room = ok(request(adminSession, post(url("/rooms")), input), 201);
        assertThat(room.get("equipment").asText()).isEqualTo("ECG,MONITOR");
        input.put("code", "TOO_LONG"); input.put("equipment", "X".repeat(41));
        ok(request(adminSession, post(url("/rooms")), input), 422);
        var service = id(ok(request(adminSession, post(url("/services")), serviceInput("LIMITS")), 201));
        ok(request(adminSession, put(url("/services/" + service + "/requirements")),
            Map.of("requiredRoomType", "CONSULTATION", "requiredEquipment", "X".repeat(41), "version", 0)), 422);
        assertThat(jdbc.queryForObject("select version from medora.clinic_service where id=?", Long.class, service)).isZero();
    }

    @Test void ongoingProcedureProtectsRoomEvenAfterItsReservationExpires() throws Exception {
        var scenario = procedureScenario();
        var allocation = allocation(scenario, scenario.at());
        ok(request(doctorSession, put(url("/orders/" + scenario.order() + "/allocation")).header("Idempotency-Key","p3workflowsit-procedure-1"), allocation), 200);
        var input = roomInput("R1", true, 0); input.put("roomType", "SURGERY");
        ok(request(adminSession, put(url("/rooms/" + scenario.resources().room())), input), 409);
        ok(request(adminSession, put(url("/services/" + scenario.resources().service() + "/requirements")),
            Map.of("requiredRoomType", "CONSULTATION", "requiredEquipment", "", "version", 0)), 409);
        ok(request(scenario.staff(), post(url("/orders/" + scenario.order() + "/actions")).header("Idempotency-Key","p3workflowsit-procedure-2"), Map.of("action", "START", "version", 1)), 200);
        // Arrange a real overrun: active clinical work continues beyond both reserved end times.
        jdbc.update("update medora.resource_booking set starts_at=current_timestamp-interval '1 hour',ends_at=current_timestamp-interval '1 minute' where procedure_order_id=?", scenario.order());
        jdbc.update("update medora.procedure_order set starts_at=current_timestamp-interval '1 hour',ends_at=current_timestamp-interval '2 minutes',reserved_until=current_timestamp-interval '1 minute' where id=?", scenario.order());
        input.put("roomType", "CONSULTATION"); input.put("enabled", false);
        ok(request(adminSession, put(url("/rooms/" + scenario.resources().room())), input), 409);
        input.put("enabled", true); input.put("code", "CHANGED_WHILE_BUSY");
        ok(request(adminSession, put(url("/rooms/" + scenario.resources().room())), input), 409);
        input.put("code", "R1"); input.put("name", "Renamed while busy");
        ok(request(adminSession, put(url("/rooms/" + scenario.resources().room())), input), 200);
        input.put("version", 1); input.put("enabled", false);
        // The modeled performer resolves started work; doctor cancellation is only pre-execution.
        ok(request(scenario.staff(), post(url("/orders/" + scenario.order() + "/actions")).header("Idempotency-Key","p3workflowsit-procedure-3"), Map.of("action", "NOT_PERFORMED", "version", 2, "reason", "Synthetic safe resolution")), 200);
        assertThat(ok(request(adminSession, put(url("/rooms/" + scenario.resources().room())), input), 200).get("enabled").asBoolean()).isFalse();
    }

    @Test void checkedInOpenAppointmentStillProtectsServiceRequirements() throws Exception {
        var resources = resources(); UUID person = patient("Open checked-in requirements " + suffix);
        ok(request(adminSession, put(url("/services/" + resources.service() + "/requirements")),
            Map.of("requiredRoomType", "CONSULTATION", "requiredEquipment", "", "version", 0)), 200);
        UUID appointment = id(ok(request(receptionistSession, post(url("/appointments")).header("Idempotency-Key", "p3-open-visit"),
            booking(person, resources.room(), resources.service(), resources.at())), 201));
        Instant today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh")).atTime(12, 0)
            .atZone(java.time.ZoneId.of("Asia/Ho_Chi_Minh")).toInstant();
        jdbc.update("update medora.appointment set starts_at=?,ends_at=?,reserved_until=? where id=?",
            java.sql.Timestamp.from(today), java.sql.Timestamp.from(today.plusSeconds(1200)), java.sql.Timestamp.from(today.plusSeconds(1800)), appointment);
        UUID encounter = id(ok(request(receptionistSession, post(url("/check-ins")), Map.of("patientId", person, "doctorId", doctor,
            "appointmentId", appointment, "identityVerified", true)), 201));
        var queue = ok(request(receptionistSession, get(url("/active-encounters")), null), 200);
        var row = queue.get("items").get(0);
        assertThat(row.get("id").asText()).isEqualTo(encounter.toString());
        assertThat(row.path("appointmentCode").asText()).startsWith("LH-");
        ok(request(adminSession, put(url("/services/" + resources.service() + "/requirements")),
            Map.of("requiredRoomType", "", "requiredEquipment", "", "version", 1)), 409);
    }

    @Test void absenceInAnotherFacilityRacesWithProcedureAllocationOnTheSameStaffLock() throws Exception {
        var scenario = procedureScenario();
        assignOtherFacility(scenario.technician(), "TECHNICIAN");
        assignOtherFacility(admin, "SYSTEM_ADMINISTRATOR");
        var secondSession = login("admin." + suffix);
        Instant at = scenario.resources().at();
        var absence = shift("ABSENCE", at, at.plusSeconds(3600)); absence.put("providerId", scenario.technician());
        var statuses = race(
            () -> request(doctorSession, put(url("/orders/" + scenario.order() + "/allocation")).header("Idempotency-Key","p3workflowsit-procedure-4"), allocation(scenario, at)).status(),
            () -> request(secondSession, post("/api/facilities/" + otherFacility + "/staff-schedules"), absence).status());
        assertThat(statuses).contains(409);
        assertThat(statuses).anyMatch(status -> status == 200 || status == 201);
        int bookings = jdbc.queryForObject("select count(*) from medora.resource_booking where procedure_order_id=? and active", Integer.class, scenario.order());
        int absences = jdbc.queryForObject("select count(*) from medora.staff_schedule where provider_id=? and kind='ABSENCE'", Integer.class, scenario.technician());
        assertThat(bookings == 2 && absences == 0 || bookings == 0 && absences == 1).isTrue();
    }

    @Test void absenceInAnotherFacilityRacesWithAppointmentOnTheSameProviderLock() throws Exception {
        var resources = resources(); UUID person = patient("Global absence race " + suffix);
        assignOtherFacility(doctor, "DOCTOR"); assignOtherFacility(admin, "SYSTEM_ADMINISTRATOR");
        var secondSession = login("admin." + suffix);
        var statuses = race(
            () -> request(receptionistSession, post(url("/appointments")).header("Idempotency-Key", "p3-global-race"),
                booking(person, resources.room(), resources.service(), resources.at())).status(),
            () -> request(secondSession, post("/api/facilities/" + otherFacility + "/staff-schedules"),
                shift("ABSENCE", resources.at(), resources.at().plusSeconds(3600))).status());
        assertThat(statuses).containsExactlyInAnyOrder(201, 409);
    }

    @Test void nurseAssignmentReturnsOnlyOperationalFieldsAfterNotesHaveBeenWritten() throws Exception {
        UUID encounter = walkIn(patient("Private clinical body " + suffix)); start(encounter);
        ok(request(doctorSession, post(url("/encounters/" + encounter + "/notes")), Map.of(
            "subjective", "Private subjective", "objective", "Private objective",
            "assessment", "Private assessment", "plan", "Private plan")), 201);
        var response = ok(request(receptionistSession, put(url("/encounters/" + encounter + "/nurse")),
            Map.of("nurseId", nurse, "version", 1)), 200);
        assertThat(response.toString()).doesNotContain("Private subjective", "subjective", "objective", "assessment", "plan",
            "summary", "instructions", "followUp", "consultationServiceId", "completedBy");
        assertThat(response.get("nurseId").asText()).isEqualTo(nurse.toString());
    }

    @Test void adjacentWorkIntervalsCoverBookingAndAllocationButAGapOrAbsenceDoesNot() throws Exception {
        var scenario = procedureScenario(); var r = scenario.resources(); Instant at = r.at();
        jdbc.update("delete from medora.staff_schedule where facility_id=? and provider_id in (?,?)", facility, doctor, scenario.technician());
        for (UUID staff : List.of(doctor, scenario.technician())) {
            for (var bounds : List.of(List.of(at.minusSeconds(3600), at.plusSeconds(600)),
                List.of(at.plusSeconds(600), at.plusSeconds(3600)))) {
                var work = shift("WORK", bounds.get(0), bounds.get(1)); work.put("providerId", staff);
                ok(request(adminSession, post(url("/staff-schedules")), work), 201);
            }
        }
        UUID booking = id(ok(request(receptionistSession, post(url("/appointments")).header("Idempotency-Key", "p3-contiguous"),
            booking(patient("Adjacent shift patient " + suffix), r.room(), r.service(), at)), 201));
        ok(request(receptionistSession, post(url("/appointments/" + booking + "/transitions")),
            Map.of("action", "CANCEL", "version", 0, "reason", "Release synthetic slot")), 200);
        ok(request(doctorSession, put(url("/orders/" + scenario.order() + "/allocation")).header("Idempotency-Key","p3workflowsit-procedure-5"), allocation(scenario, at)), 200);
        ok(request(doctorSession, post(url("/orders/" + scenario.order() + "/actions")).header("Idempotency-Key","p3workflowsit-procedure-6"),
            Map.of("action", "CANCEL", "version", 1, "reason", "Release synthetic slot")), 200);
        jdbc.update("update medora.staff_schedule set starts_at=starts_at+interval '1 minute' where facility_id=? and provider_id=? and starts_at=?",
            facility, doctor, java.sql.Timestamp.from(at.plusSeconds(600)));
        ok(request(receptionistSession, post(url("/appointments")).header("Idempotency-Key", "p3-gap-rejected"),
            booking(patient("Gap shift patient " + suffix), r.room(), r.service(), at)), 409);
        jdbc.update("update medora.staff_schedule set starts_at=starts_at-interval '1 minute' where facility_id=? and provider_id=? and starts_at=?",
            facility, doctor, java.sql.Timestamp.from(at.plusSeconds(660)));
        ok(request(adminSession, post(url("/staff-schedules")), shift("ABSENCE", at.plusSeconds(600), at.plusSeconds(660))), 201);
        ok(request(receptionistSession, post(url("/appointments")).header("Idempotency-Key", "p3-absence-rejected"),
            booking(patient("Absent shift patient " + suffix), r.room(), r.service(), at)), 409);
    }

    @Test void reschedulingRacesWithAnAbsenceInAnotherFacilityWithoutCommittingBoth() throws Exception {
        var r = resources(); UUID appointment = id(ok(request(receptionistSession, post(url("/appointments")).header("Idempotency-Key", "p3-move-race"),
            booking(patient("Reschedule race " + suffix), r.room(), r.service(), r.at())), 201));
        assignOtherFacility(doctor, "DOCTOR"); assignOtherFacility(admin, "SYSTEM_ADMINISTRATOR");
        var secondSession = login("admin." + suffix); Instant next = r.at().plusSeconds(7200);
        var move = new HashMap<String,Object>(booking(UUID.randomUUID(), r.room(), r.service(), next));
        move.remove("patientId"); move.put("version", 0); move.put("reason", "Synthetic move");
        assertThat(race(
            () -> request(receptionistSession, put(url("/appointments/" + appointment + "/schedule")), move).status(),
            () -> request(secondSession, post("/api/facilities/" + otherFacility + "/staff-schedules"), shift("ABSENCE", next, next.plusSeconds(3600))).status()))
            .contains(409).anyMatch(status -> status == 200 || status == 201);
        int collisions = jdbc.queryForObject("""
            select count(*) from medora.resource_booking b join medora.staff_schedule s on s.provider_id=b.resource_id
            where b.appointment_id=? and b.active and s.kind='ABSENCE' and s.starts_at<b.ends_at and s.ends_at>b.starts_at
            """, Integer.class, appointment);
        assertThat(collisions).isZero();
    }

    @Test void appointmentAndProcedureCannotReserveTheSameRoomConcurrently() throws Exception {
        var scenario = procedureScenario(); var r = scenario.resources(); UUID person = patient("Room race " + suffix);
        var statuses = race(
            () -> request(receptionistSession, post(url("/appointments")).header("Idempotency-Key", "p3-room-race"), booking(person, r.room(), r.service(), r.at())).status(),
            () -> request(doctorSession, put(url("/orders/" + scenario.order() + "/allocation")).header("Idempotency-Key","p3workflowsit-procedure-7"), allocation(scenario, r.at())).status());
        assertThat(statuses).contains(409).anyMatch(status -> status == 200 || status == 201);
        assertThat(jdbc.queryForObject("select count(*) from medora.resource_booking where resource_id=? and active", Integer.class, r.room())).isEqualTo(1);
    }

    private void assignOtherFacility(UUID account, String role) {
        assignments.saveAndFlush(new UserRoleAssignment(accounts.findById(account).orElseThrow(),
            roles.findById(role).orElseThrow(), facilities.findById(otherFacility).orElseThrow()));
    }

    private record ProcedureScenario(UUID order, UUID technician, MockHttpSession staff, Resources resources, Instant at) { }

    private ProcedureScenario procedureScenario() throws Exception {
        UUID technician = account("p3tech", "TECHNICIAN");
        var staff = login("p3tech." + suffix); var resources = resources();
        UUID encounter = walkIn(patient("Procedure resource " + suffix)); start(encounter);
        ok(request(adminSession, post(url("/provider-services")), Map.of("providerId", technician, "serviceId", resources.service())), 204);
        var work = shift("WORK", Instant.now().minusSeconds(3600), resources.at().plusSeconds(28800)); work.put("providerId", technician);
        ok(request(adminSession, post(url("/staff-schedules")), work), 201);
        UUID order = id(ok(request(doctorSession, post(url("/encounters/" + encounter + "/orders")).header("Idempotency-Key","p3workflowsit-procedure-8"), Map.of(
            "serviceId", resources.service(), "reason", "Synthetic procedure", "priority", "ROUTINE", "preparation", "", "required", true, "kind", "PROCEDURE")), 200));
        return new ProcedureScenario(order, technician, staff, resources, Instant.now().minusSeconds(1));
    }

    private Map<String,Object> allocation(ProcedureScenario scenario, Instant at) {
        return Map.of("version", 0, "staffId", scenario.technician(), "roomId", scenario.resources().room(),
            "startsAt", at.toString(), "reason", "Synthetic allocation");
    }

    private long auditCount(String action) {
        return jdbc.queryForObject("select count(*) from medora.audit_event where facility_id=? and action=?", Long.class, facility, action);
    }

    private Map<String,Object> roomInput(String code, boolean enabled, long version) {
        return new HashMap<>(Map.of("code", code, "name", "Synthetic room", "roomType", "CONSULTATION",
            "equipment", "", "enabled", enabled, "version", version));
    }

    private Map<String,Object> serviceInput(String code) {
        return new HashMap<>(Map.of("code", code, "name", "Synthetic service", "durationMinutes", 20,
            "bufferMinutes", 0, "enabled", true));
    }

    private Map<String,Object> shift(String kind, Instant start, Instant end) {
        return new HashMap<>(Map.of("providerId", doctor, "kind", kind, "startsAt", start.toString(), "endsAt", end.toString()));
    }

    private List<Integer> race(Callable<Integer> first, Callable<Integer> second) throws Exception {
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(() -> { gate.await(); return first.call(); });
            var two = pool.submit(() -> { gate.await(); return second.call(); });
            gate.countDown();
            return List.of(one.get(20, TimeUnit.SECONDS), two.get(20, TimeUnit.SECONDS));
        }
    }
}
