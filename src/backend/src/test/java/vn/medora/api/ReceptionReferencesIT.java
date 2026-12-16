package vn.medora.api;

import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

class ReceptionReferencesIT extends IntegrationSupport {
    @Test void staffLookupIsRoleScopedAndExposesOnlyOperationalFields() throws Exception {
        var resources = resources();
        var me = ok(request(receptionistSession, get("/api/auth/me"), null), 200);
        assertThat(me.get("facilities").size()).isEqualTo(1);
        assertThat(me.get("facilities").get(0).get("id").asText()).isEqualTo(facility.toString());
        assertThat(me.get("facilities").get(0).get("code").asText()).isEqualTo("TEST-" + suffix);
        account("technician", "TECHNICIAN");
        jdbc.update("update medora.user_account set status='LOCKED' where id=?", otherDoctor);
        var doctors = ok(request(receptionistSession, get(url("/scheduling-references/staff"))
            .param("role", "DOCTOR").param("serviceId", resources.service().toString()), null), 200);
        assertThat(doctors.size()).isEqualTo(1);
        assertThat(id(doctors.get(0))).isEqualTo(doctor);
        assertThat(doctors.get(0).propertyNames()).containsExactlyInAnyOrder("id", "name", "code");
        var nurses = ok(request(receptionistSession, post(url("/scheduling-references/staff/search")),
            Map.of("role", "NURSE", "q", "nurse." + suffix)), 200);
        assertThat(nurses.size()).isEqualTo(1);
        assertThat(id(nurses.get(0))).isEqualTo(nurse);
        var staff = ok(request(adminSession, get(url("/scheduling-references/staff"))
            .param("role", "SERVICE_STAFF"), null), 200);
        assertThat(staff.toString()).contains("technician." + suffix).doesNotContain("nurse." + suffix);
        ok(request(receptionistSession, get(url("/scheduling-references/staff")).param("role", "SYSTEM_ADMINISTRATOR"), null), 422);
        ok(request(receptionistSession, get("/api/facilities/" + otherFacility + "/scheduling-references/staff")
            .param("role", "DOCTOR"), null), 403);
        ok(request(null, get(url("/scheduling-references/staff")).param("role", "DOCTOR"), null), 401);
    }

    @Test void choicesRespectEnabledResourcesCapabilitiesAndRoomRequirements() throws Exception {
        var resources = resources();
        jdbc.update("update medora.room set equipment=? where id=?", "ECG\n Monitor", resources.room());
        jdbc.update("update medora.clinic_service set required_room_type=' consultation ',required_equipment='monitor, ecg' where id=?", resources.service());
        var rooms = ok(request(receptionistSession, get(url("/scheduling-references/rooms"))
            .param("serviceId", resources.service().toString()), null), 200);
        assertThat(rooms.size()).isEqualTo(1);
        var services = ok(request(receptionistSession, get(url("/scheduling-references/services"))
            .param("providerId", doctor.toString()), null), 200);
        assertThat(services.size()).isEqualTo(1);
        assertThat(ok(request(receptionistSession, get(url("/scheduling-references/services"))
            .param("providerId", otherDoctor.toString()), null), 200).isEmpty()).isTrue();
        assertThat(ok(request(receptionistSession, get(url("/availability"))
            .param("providerId", doctor.toString()).param("roomId", resources.room().toString())
            .param("serviceId", resources.service().toString()).param("from", resources.at().toString())
            .param("to", resources.at().plusSeconds(1800).toString()), null), 200).size()).isEqualTo(1);
        UUID compatiblePatient = patient("Normalized room policy");
        ok(request(receptionistSession, post(url("/appointments")).header("Idempotency-Key", "normalized-room-policy"),
            booking(compatiblePatient, resources.room(), resources.service(), resources.at())), 201);
        jdbc.update("update medora.room set equipment='' where id=?", resources.room());
        assertThat(ok(request(receptionistSession, get(url("/scheduling-references/rooms"))
            .param("serviceId", resources.service().toString()), null), 200).isEmpty()).isTrue();
        UUID patient = patient("Room compatibility");
        var rejected = ok(request(receptionistSession, post(url("/appointments"))
            .header("Idempotency-Key", "incompatible-room"), booking(patient, resources.room(), resources.service(), resources.at())), 409);
        assertThat(rejected.get("error").asText()).isEqualTo("ROOM_REQUIREMENTS_NOT_MET");
        assertThat(jdbc.queryForObject("select count(*) from medora.appointment where patient_id=?", Integer.class, patient)).isZero();
    }

    @Test void patientAndAppointmentReferencesAreReadableAndBookingRetriesDoNotAllocateAgain() throws Exception {
        UUID patient = patient("Reference pilot");
        var patientView = ok(request(receptionistSession, get(url("/patients/" + patient)), null), 200);
        assertThat(patientView.get("code").asText()).matches("BN-TEST-" + suffix + "-\\d{4}-\\d{6}");
        var resources = resources();
        var body = booking(patient, resources.room(), resources.service(), resources.at());
        var first = ok(request(receptionistSession, post(url("/appointments")).header("Idempotency-Key", "reference-pilot"), body), 201);
        var retry = ok(request(receptionistSession, post(url("/appointments")).header("Idempotency-Key", "reference-pilot"), body), 201);
        assertThat(first.get("code").asText()).matches("LH-TEST-" + suffix + "-\\d{4}-\\d{6}");
        assertThat(retry.get("code")).isEqualTo(first.get("code"));
        assertThat(first.get("providerName").asText()).isEqualTo("Synthetic doc");
        assertThat(first.get("serviceName").asText()).isEqualTo("Demo Consultation");
        assertThat(first.has("requestHash")).isFalse();
        assertThat(jdbc.queryForObject("select last_value from medora.business_code_counter where facility_id=? and kind='APPOINTMENT'", Long.class, facility)).isEqualTo(1);
    }

    @Test void oldPatientCodesResolveToTheAuthorizedCanonicalRecordAfterMergeChains() throws Exception {
        UUID source = patient("Old reference");
        UUID middle = patient("Middle reference");
        UUID target = patient("Canonical reference");
        String alias = "PT-" + UUID.randomUUID();
        jdbc.update("update medora.patient set legacy_code=?,merged_into_id=? where id=?", alias, middle, source);
        jdbc.update("update medora.patient set merged_into_id=? where id=?", target, middle);
        var found = ok(request(receptionistSession, post(url("/patients/search")),
            Map.of("q", alias.toLowerCase(Locale.ROOT), "page", 0, "size", 20)), 200);
        assertThat(found.get("items").size()).isEqualTo(1);
        assertThat(id(found.get("items").get(0))).isEqualTo(target);
        ok(request(adminSession, post(url("/patients/search")), Map.of("q", alias, "page", 0, "size", 20)), 403);
        assertThat(ok(request(receptionistSession, post(url("/patients/search")), Map.of("q", "does-not-exist", "page", 0, "size", 20)), 200)
            .get("items").isEmpty()).isTrue();
    }

    @Test void aProcedureRoomReservationRemovesAvailabilityAndRejectsAppointmentBooking() throws Exception {
        var resources = resources();
        jdbc.update("update medora.room set room_type=' consultation ',equipment=? where id=?", "ECG\n Monitor", resources.room());
        jdbc.update("update medora.clinic_service set required_room_type='CONSULTATION',required_equipment='monitor, ECG' where id=?", resources.service());
        UUID technician = account("technician", "TECHNICIAN");
        ok(request(adminSession, post(url("/provider-services")), Map.of(
            "providerId", technician, "serviceId", resources.service())), 204);
        ok(request(adminSession, post(url("/staff-schedules")), Map.of(
            "providerId", technician, "kind", "WORK", "startsAt", resources.at().minusSeconds(1800).toString(),
            "endsAt", resources.at().plusSeconds(3600).toString())), 201);
        UUID encounter = walkIn(patient("Synthetic procedure patient"));
        start(encounter);
        var order = ok(request(doctorSession, post(url("/encounters/" + encounter + "/orders")).header("Idempotency-Key","receptionreferencesit-procedure-1"), Map.of(
            "serviceId", resources.service(), "reason", "Synthetic reservation test", "priority", "ROUTINE",
            "preparation", "", "required", true, "kind", "PROCEDURE")), 200);
        ok(request(doctorSession, put(url("/orders/" + id(order) + "/allocation")).header("Idempotency-Key","receptionreferencesit-procedure-2"), Map.of(
            "staffId", technician, "roomId", resources.room(), "startsAt", resources.at().toString(),
            "version", 0, "reason", "Synthetic allocation")), 200);
        var technicianSession = login("technician." + suffix);
        ok(request(technicianSession, post(url("/orders/" + id(order) + "/actions")).header("Idempotency-Key","receptionreferencesit-procedure-3"), Map.of(
            "action", "DELAY", "version", 1, "reason", "Synthetic temporary delay")), 200);
        var reallocated = ok(request(doctorSession, put(url("/orders/" + id(order) + "/allocation")).header("Idempotency-Key","receptionreferencesit-procedure-4"), Map.of(
            "staffId", technician, "roomId", resources.room(), "startsAt", resources.at().toString(),
            "version", 2, "reason", "Synthetic rescheduling after delay")), 200);
        assertThat(reallocated.get("resolutionReason").isNull()).isTrue();
        assertThat(jdbc.queryForObject("select count(*) from medora.procedure_event where order_id=? and action='DELAY' and reason='Synthetic temporary delay'",
            Integer.class, id(order))).isEqualTo(1);
        var slots = ok(request(receptionistSession, get(url("/availability"))
            .param("providerId", doctor.toString()).param("roomId", resources.room().toString())
            .param("serviceId", resources.service().toString()).param("from", resources.at().toString())
            .param("to", resources.at().plusSeconds(1800).toString()), null), 200);
        assertThat(slots.isEmpty()).isTrue();
        UUID patient = patient("Synthetic conflicting appointment");
        var rejected = ok(request(receptionistSession, post(url("/appointments"))
            .header("Idempotency-Key", "procedure-room-collision"),
            booking(patient, resources.room(), resources.service(), resources.at())), 409);
        assertThat(rejected.get("error").asText()).isEqualTo("SLOT_UNAVAILABLE");
        assertThat(jdbc.queryForObject("select count(*) from medora.appointment where patient_id=?", Integer.class, patient)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from medora.resource_booking where procedure_order_id=? and active", Integer.class, id(order))).isEqualTo(2);
    }

    @Test void canonicalUpdatesIgnoreMergedSourcesButStillDetectOtherActivePatients() throws Exception {
        UUID source = patient("Synthetic merged source");
        UUID target = patient("Synthetic canonical patient");
        String phone = "0901234567";
        jdbc.update("update medora.patient set phone=? where id in (?,?)", phone, source, target);
        account("registrar", "AUTHORIZED_REGISTRAR");
        var registrarSession = login("registrar." + suffix);
        var merge = ok(request(receptionistSession, post(url("/merge-requests"))
            .header("Idempotency-Key", "canonical-update-merge"), Map.of(
                "sourceId", source, "targetId", target, "reason", "Verified synthetic duplicate")), 200);
        ok(request(registrarSession, post(url("/merge-requests/" + id(merge) + "/decision"))
            .header("Idempotency-Key", "canonical-update-approval"), Map.of(
                "version", 0, "action", "APPROVE", "identityVerified", true,
                "reason", "Registrar verified synthetic identity")), 200);
        var current = ok(request(receptionistSession, get(url("/patients/" + target)), null), 200);
        var update = patientInput(current.get("fullName").asText());
        update.put("phone", phone);
        update.put("address", "Updated synthetic address");
        update.put("version", current.get("version").asLong());
        var saved = ok(request(receptionistSession, put(url("/patients/" + target)), update), 200);
        assertThat(saved.get("address").asText()).isEqualTo("Updated synthetic address");
        var candidates = ok(request(receptionistSession, post(url("/patients/duplicate-check")), update), 200);
        assertThat(candidates.size()).isEqualTo(1);
        assertThat(id(candidates.get(0))).isEqualTo(target);

        UUID differentPatient = patient("Synthetic different active patient");
        jdbc.update("update medora.patient set phone=? where id=?", phone, differentPatient);
        update.put("version", saved.get("version").asLong());
        ok(request(receptionistSession, put(url("/patients/" + target)), update), 409);
        jdbc.update("update medora.patient set legacy_code='' where id=?", source);
        assertThat(ok(request(receptionistSession, get(url("/patients")).param("q", "   "), null), 200)
            .get("totalElements").asInt()).isEqualTo(2);
    }

    @Test void unknownAndForeignStaffHaveTheSamePrivacySafeFailure() throws Exception {
        var resources = resources();
        jdbc.update("update medora.user_role_assignment set facility_id=? where user_account_id=?", otherFacility, otherDoctor);
        for (UUID unavailable : List.of(otherDoctor, UUID.randomUUID())) {
            var rejected = ok(request(receptionistSession, get(url("/availability"))
                .param("providerId", unavailable.toString()).param("roomId", resources.room().toString())
                .param("serviceId", resources.service().toString()).param("from", resources.at().toString())
                .param("to", resources.at().plusSeconds(1800).toString()), null), 404);
            assertThat(rejected.get("error").asText()).isEqualTo("RESOURCE_NOT_FOUND");
        }
    }
}
