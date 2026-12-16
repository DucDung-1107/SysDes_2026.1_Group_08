package vn.medora.api;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import vn.medora.api.common.Store;
import vn.medora.api.governance.NotificationDispatcher;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** Internal-only delivery with real PostgreSQL locking, privacy and one explicitly injected outage. */
class P6NotificationsIT extends IntegrationSupport {
    @Autowired NotificationDispatcher dispatcher;
    @MockitoSpyBean Store store;
    MockHttpSession managerSession;
    UUID template, appointment;
    Map<String,Object> intent;

    @BeforeEach void notificationFixture() throws Exception {
        account("manager", "CLINIC_MANAGER"); managerSession=login("manager."+suffix);
        var resources=resources();
        appointment=id(ok(request(receptionistSession,post(url("/appointments")).header("Idempotency-Key","notify-fixture-book"),
            booking(patient("Synthetic notification patient"),resources.room(),resources.service(),resources.at())),201));
        template=id(ok(request(managerSession,post(url("/notification-templates")),
            Map.of("code","APPT","body","Synthetic {{appointmentId}} at {{startsAt}}","enabled",true)),200));
        intent=Map.of("templateId",template,"appointmentId",appointment,"recipientId",doctor);
    }
    Result queue(String key,Map<String,Object> body) throws Exception {
        return request(receptionistSession,post(url("/notifications")).header("Idempotency-Key",key),body);
    }

    @Test void versionedTemplatesRejectInvalidCodesBodiesExpressionsAndForeignEdits() throws Exception {
        for(var input:List.of(Map.of("code","bad code","body","Synthetic","enabled",true),
            Map.of("code","APPT","body","Synthetic","enabled",true),
            Map.of("code","EMPTY","body"," ","enabled",true),
            Map.of("code","LONG","body","x".repeat(2001),"enabled",true),
            Map.of("code","UNKNOWN","body","{{patientName}}","enabled",true),
            Map.of("code","SPLIT","body","{{starts{{appointmentId}}At}}","enabled",true),
            Map.of("code","SPLIT_REVERSE","body","{{appointment{{startsAt}}Id}}","enabled",true),
            Map.of("code","SINGLE","body","{patientName}","enabled",true),
            Map.of("code","TRIPLE","body","{{{appointmentId}}}","enabled",true),
            Map.of("code","STAR","body","*{x}","enabled",true),
            Map.of("code","EXPRESSION","body","${T(java.lang.Runtime).getRuntime()}","enabled",true),
            Map.of("code","NUL","body","Synthetic\u0000text","enabled",true))) {
            var result=request(managerSession,post(url("/notification-templates")),input);
            assertThat(result.status()).isEqualTo(input.get("code").equals("APPT")?409:422);
            assertThat(result.body().get("fieldErrors").isEmpty()).isFalse();
        }
        // Send the escape literally: the HTTP encoder replaces an unpaired Java character with '?'.
        ok(request(managerSession,post(url("/notification-templates")).contentType("application/json")
            .content("{\"code\":\"SURROGATE\",\"body\":\"Synthetic\\ud800\",\"enabled\":true}"),null),422);
        ok(request(receptionistSession,post(url("/notification-templates")),Map.of("code","NO","body","Synthetic","enabled",true)),403);
        ok(request(managerSession,put(url("/notification-templates/"+template)),Map.of("code","APPT","body","Synthetic","enabled",true)),422);
        var single=ok(request(managerSession,post(url("/notification-templates")),Map.of("code","A","body","Synthetic","enabled",false)),200);
        assertThat(ok(request(receptionistSession,post(url("/notification-templates/search")),Map.of("q","A")),200)
            .get("items").toString()).contains(single.get("id").asText());
        assertThat(ok(request(receptionistSession,post(url("/notification-templates/search")),Map.of("q","A","status","ENABLED")),200)
            .get("items").toString()).doesNotContain(single.get("id").asText());
        var update=Map.of("version",0,"code","APPT","body","Updated {{appointmentId}}","enabled",true);
        var changed=ok(request(managerSession,put(url("/notification-templates/"+template)),update),200);
        assertThat(changed.get("version").asLong()).isEqualTo(1);
        ok(request(managerSession,put(url("/notification-templates/"+template)),update),409);
        ok(request(managerSession,get("/api/facilities/"+otherFacility+"/notification-templates/"+template),null),403);
        ok(request(managerSession,get(url("/notification-templates/"+UUID.randomUUID())),null),404);
        ok(request(managerSession,put(url("/notification-templates/"+UUID.randomUUID())),update),404);
        var collision=Map.of("version",0,"code","APPT","body","Synthetic","enabled",true);
        ok(request(managerSession,put(url("/notification-templates/"+id(single))),collision),409);
        var singleEnabled=Map.of("version",0,"code","Z","body","Synthetic","enabled",true);
        ok(request(managerSession,put(url("/notification-templates/"+id(single))),singleEnabled),200);
        var singleIntent=new LinkedHashMap<>(intent);singleIntent.put("templateId",id(single));
        var queued=ok(queue("notify-single-code",singleIntent),200);
        assertThat(ok(request(receptionistSession,post(url("/notifications/search")),Map.of("q","Z")),200)
            .get("items").get(0).get("id")).isEqualTo(queued.get("id"));
        ok(request(receptionistSession,post(url("/notifications")),intent),422);
        ok(queue("short",intent),422);
        ok(request(receptionistSession,get(url("/notifications/requests/short")),null),422);
    }

    @Test void namedChoicesAndTruePagesStayMinimalAndScoped() throws Exception {
        var choices=ok(request(receptionistSession,post(url("/notification-references/recipients/search")),Map.of("q","Synthetic doc")),200);
        assertThat(choices.size()).isEqualTo(1);
        assertThat(choices.get(0).properties()).extracting(Map.Entry::getKey).containsExactlyInAnyOrder("id","name","code");
        var bookings=ok(request(receptionistSession,post(url("/notification-references/appointments/search")),Map.of("q","")),200);
        assertThat(bookings.get(0).properties()).extracting(Map.Entry::getKey).containsExactlyInAnyOrder("id","name","code");
        assertThat(bookings.toString()).doesNotContain("dateOfBirth","patientId","phone");
        ok(request(doctorSession,post(url("/notification-references/recipients/search")),Map.of("q","")),403);
        ok(request(receptionistSession,post(url("/notification-references/recipients/search")),Map.of("q","x\u0000y")),422);
        var templates=ok(request(receptionistSession,post(url("/notification-templates/search")),Map.of("q","APPT","page",0,"size",1)),200);
        assertThat(templates.get("totalElements").asLong()).isEqualTo(1);
        assertThat(templates.get("items").size()).isEqualTo(1);
        assertThat(ok(request(receptionistSession,post(url("/notification-templates/search")),Map.of("page",1,"size",1)),200).get("items").isEmpty()).isTrue();
        ok(request(receptionistSession,post(url("/notifications/search")),Map.of("page",-1)),422);
        ok(request(receptionistSession,post(url("/inbox/search")),Map.of("size",101)),422);
    }

    @Test void invalidOrInactiveTargetsCannotQueueAndOutageRollsBackAllEffects() throws Exception {
        for(String field:List.of("appointmentId","templateId","recipientId")) {
            var invalid=new LinkedHashMap<>(intent); invalid.put(field,UUID.randomUUID());
            ok(queue("notify-invalid-"+field,invalid),field.equals("recipientId")?422:404);
        }
        var foreign=accounts.saveAndFlush(new vn.medora.api.identity.UserAccount("foreign."+suffix,"Synthetic foreign",encoder.encode(PASSWORD)));
        assignments.saveAndFlush(new vn.medora.api.identity.UserRoleAssignment(foreign,roles.findById("DOCTOR").orElseThrow(),facilities.findById(otherFacility).orElseThrow()));
        var invalid=new LinkedHashMap<>(intent); invalid.put("recipientId",foreign.getId());
        ok(queue("notify-foreign-recipient",invalid),422);
        jdbc.update("update medora.user_account set status='DISABLED' where id=?",doctor);
        ok(queue("notify-inactive-recipient",intent),422);
        jdbc.update("update medora.user_account set status='ACTIVE' where id=?",doctor);
        ok(request(managerSession,put(url("/notification-templates/"+template)),Map.of("version",0,"code","APPT",
            "body","x".repeat(1970)+"{{appointmentId}}","enabled",true)),200);
        ok(queue("notify-rendered-too-long",intent),422);
        ok(request(managerSession,put(url("/notification-templates/"+template)),Map.of("version",1,"code","APPT",
            "body","Synthetic {{appointmentId}}","enabled",false)),200);
        ok(queue("notify-disabled-template",intent),404);
        ok(request(managerSession,put(url("/notification-templates/"+template)),Map.of("version",2,"code","APPT",
            "body","Synthetic {{appointmentId}}","enabled",true)),200);
        doAnswer(call->{
            if(call.getArgument(0,String.class).startsWith("insert into medora.notification(")) throw new IllegalStateException("Synthetic queue outage");
            return call.callRealMethod();
        }).when(store).update(anyString(),any(Object[].class));
        ok(queue("notify-injected-outage",intent),500);
        assertThat(jdbc.queryForObject("select count(*) from medora.notification where facility_id=?",Long.class,facility)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from medora.request_result where facility_id=? and kind='NOTIFICATION'",Long.class,facility)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from medora.audit_event where facility_id=? and action='NOTIFICATION_QUEUED'",Long.class,facility)).isZero();
        assertThat(ok(request(receptionistSession,get(url("/notifications/requests/notify-injected-outage")),null),200).get("status").asText()).isEqualTo("UNKNOWN");
    }

    @Test void concurrentSameIntentQueuesOnceAndRecoveryRequiresCurrentSenderPermission() throws Exception {
        var executor=Executors.newFixedThreadPool(2); var start=new CountDownLatch(1);
        tools.jackson.databind.JsonNode original;
        try {
            var left=executor.submit(()->{start.await();return queue("notify-concurrent-key",intent);});
            var right=executor.submit(()->{start.await();return queue("notify-concurrent-key",intent);});
            start.countDown(); original=ok(left.get(20,TimeUnit.SECONDS),200);
            assertThat(ok(right.get(20,TimeUnit.SECONDS),200)).isEqualTo(original);
        } finally {executor.shutdownNow();}
        assertThat(jdbc.queryForObject("select count(*) from medora.notification where facility_id=?",Long.class,facility)).isEqualTo(1);
        var altered=new LinkedHashMap<>(intent);altered.put("recipientId",nurse);
        ok(queue("notify-concurrent-key",altered),409);
        assertThat(ok(request(receptionistSession,get(url("/notifications/requests/notify-concurrent-key")),null),200).get("result")).isEqualTo(original);
        account("otherrec","RECEPTIONIST");var other=login("otherrec."+suffix);
        assertThat(ok(request(other,get(url("/notifications/requests/notify-concurrent-key")),null),200).get("status").asText()).isEqualTo("UNKNOWN");
        ok(request(doctorSession,get(url("/notifications/requests/notify-concurrent-key")),null),403);
        jdbc.update("delete from medora.user_role_assignment where user_account_id=? and facility_id=?",reception,facility);
        ok(request(receptionistSession,get(url("/notifications/requests/notify-concurrent-key")),null),403);
        ok(queue("notify-concurrent-key",intent),403);
    }

    @Test void internalRetryPreservesRenderedSnapshotAndOwnReadTimestamp() throws Exception {
        var queued=ok(queue("notify-delivery-key",intent),200);UUID notification=id(queued);
        assertThat(queued.get("status").asText()).isEqualTo("PENDING");
        assertThat(queued.get("recipientName").asText()).isEqualTo("Synthetic doc");
        assertThat(ok(request(doctorSession,post(url("/inbox/search")),Map.of()),200).get("totalElements").asLong()).isZero();
        ok(request(doctorSession,get(url("/inbox/"+notification)),null),404);
        ok(request(doctorSession,post(url("/inbox/"+notification+"/read")),null),404);
        ok(request(managerSession,put(url("/notification-templates/"+template)),Map.of("version",0,"code","APPT","body","Changed later","enabled",false)),200);
        assertThat(ok(queue("notify-delivery-key",intent),200)).isEqualTo(queued);
        dispatcher.dispatch();
        var failed=ok(request(receptionistSession,get(url("/notifications/"+notification)),null),200);
        assertThat(failed.get("status").asText()).isEqualTo("FAILED");assertThat(failed.get("attempts").asInt()).isEqualTo(1);
        ok(request(doctorSession,post(url("/inbox/"+notification+"/read")),null),404);
        assertThat(failed.get("body")).isEqualTo(queued.get("body"));
        ok(request(managerSession,put(url("/notification-templates/"+template)),Map.of("version",1,"code","APPT","body","Changed later","enabled",true)),200);
        jdbc.update("update medora.notification set next_attempt_at=current_timestamp where id=?",notification);
        var executor=Executors.newFixedThreadPool(2);
        try {var one=executor.submit(()->dispatcher.dispatch());var two=executor.submit(()->dispatcher.dispatch());one.get(20,TimeUnit.SECONDS);two.get(20,TimeUnit.SECONDS);}
        finally {executor.shutdownNow();}
        var inbox=ok(request(doctorSession,post(url("/inbox/search")),Map.of("page",0,"size",1)),200);
        assertThat(inbox.get("totalElements").asLong()).isEqualTo(1);
        assertThat(inbox.get("items").get(0).get("body")).isEqualTo(queued.get("body"));
        assertThat(inbox.get("items").get(0).get("attempts").asInt()).isEqualTo(2);
        var read=ok(request(doctorSession,post(url("/inbox/"+notification+"/read")),null),200);
        assertThat(read.get("readAt").isNull()).isFalse();
        assertThat(ok(request(doctorSession,post(url("/inbox/"+notification+"/read")),null),200).get("readAt")).isEqualTo(read.get("readAt"));
        assertThat(jdbc.queryForObject("select count(*) from medora.audit_event where target_id=? and action='NOTIFICATION_READ'",Long.class,notification)).isEqualTo(1);
        ok(request(otherDoctorSession,post(url("/inbox/"+notification+"/read")),null),404);
        ok(request(otherDoctorSession,get(url("/inbox/"+notification)),null),404);
        assertThat(ok(request(otherDoctorSession,post(url("/inbox/search")),Map.of()),200).get("totalElements").asLong()).isZero();
        var exhausted=ok(queue("notify-exhaustion-key",intent),200);
        ok(request(managerSession,put(url("/notification-templates/"+template)),Map.of("version",2,"code","APPT","body","Changed later","enabled",false)),200);
        for(int attempt=0;attempt<6;attempt++) {
            jdbc.update("update medora.notification set next_attempt_at=current_timestamp where id=?",id(exhausted));
            dispatcher.dispatch();
        }
        var stopped=ok(request(receptionistSession,get(url("/notifications/"+id(exhausted))),null),200);
        assertThat(stopped.get("attempts").asInt()).isEqualTo(5);
        assertThat(stopped.get("status").asText()).isEqualTo("FAILED");
        assertThat(stopped.get("body")).isEqualTo(exhausted.get("body"));
    }

    @Test void templateAndQueueWaitersRejectGloballyRevokedSessions() throws Exception {
        assignments.saveAndFlush(new vn.medora.api.identity.UserRoleAssignment(accounts.findById(admin).orElseThrow(),
            roles.findById("SYSTEM_ADMINISTRATOR").orElseThrow(),facilities.findById(otherFacility).orElseThrow()));
        for(String operation:List.of("template","queue")) {
            UUID actor=account("notify-wait-"+operation,operation.equals("template")?"CLINIC_MANAGER":"RECEPTIONIST");
            assignments.saveAndFlush(new vn.medora.api.identity.UserRoleAssignment(accounts.findById(actor).orElseThrow(),
                roles.findById("NURSE").orElseThrow(),facilities.findById(otherFacility).orElseThrow()));
            var session=login("notify-wait-"+operation+"."+suffix);
            try(var connection=jdbc.getDataSource().getConnection();var pool=Executors.newSingleThreadExecutor()) {
                connection.setAutoCommit(false);
                try(var lock=connection.prepareStatement("select id from medora.facility where id=? for update")) {
                    lock.setObject(1,facility);lock.executeQuery().close();
                }
                var waiting=pool.submit(()->operation.equals("template")
                    ?request(session,post(url("/notification-templates")),Map.of("code","RACE","body","Synthetic","enabled",true))
                    :request(session,post(url("/notifications")).header("Idempotency-Key","notify-wait-key"),intent));
                try {
                    boolean blocked=false;
                    for(int attempt=0;attempt<100&&!blocked;attempt++) {
                        blocked=Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from pg_stat_activity where datname=current_database() and wait_event_type='Lock' and query like '%facility%')",Boolean.class));
                        if(!blocked)Thread.sleep(20);
                    }
                    assertThat(blocked).isTrue();
                    ok(request(adminSession,put("/api/admin/facilities/"+otherFacility+"/accounts/"+actor+"/roles"),
                        Map.of("version",0,"roles",List.of("RECEPTIONIST"))),200);
                } finally {connection.commit();}
                ok(waiting.get(20,TimeUnit.SECONDS),401);
            }
        }
        assertThat(jdbc.queryForObject("select count(*) from medora.notification where facility_id=?",Long.class,facility)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from medora.notification_template where facility_id=? and code='RACE'",Long.class,facility)).isZero();
    }

    @Test void readWaitersRecheckSessionAndMembershipBeforeRecordingRead() throws Exception {
        assignments.saveAndFlush(new vn.medora.api.identity.UserRoleAssignment(accounts.findById(admin).orElseThrow(),
            roles.findById("SYSTEM_ADMINISTRATOR").orElseThrow(),facilities.findById(otherFacility).orElseThrow()));
        for (String change:List.of("session","membership")) {
            UUID reader=account("read-wait-"+change,"NURSE");
            assignments.saveAndFlush(new vn.medora.api.identity.UserRoleAssignment(accounts.findById(reader).orElseThrow(),
                roles.findById("NURSE").orElseThrow(),facilities.findById(otherFacility).orElseThrow()));
            var session=login("read-wait-"+change+"."+suffix);
            var input=new LinkedHashMap<>(intent);input.put("recipientId",reader);
            UUID notification=id(ok(queue("notify-read-wait-"+change,input),200));
            dispatcher.dispatch();
            try (var connection=jdbc.getDataSource().getConnection();var pool=Executors.newSingleThreadExecutor()) {
                connection.setAutoCommit(false);
                try (var lock=connection.prepareStatement("select id from medora.notification where id=? for update")) {
                    lock.setObject(1,notification);lock.executeQuery().close();
                }
                var waiting=pool.submit(()->request(session,post(url("/inbox/"+notification+"/read")),null));
                try {
                    boolean blocked=false;
                    for (int attempt=0;attempt<100&&!blocked;attempt++) {
                        blocked=Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from pg_stat_activity where datname=current_database() and wait_event_type='Lock' and query like '%medora.notification%')",Boolean.class));
                        if(!blocked) Thread.sleep(20);
                    }
                    assertThat(blocked).isTrue();
                    if(change.equals("session")) {
                        ok(request(adminSession,put("/api/admin/facilities/"+otherFacility+"/accounts/"+reader+"/roles"),
                            Map.of("version",0,"roles",List.of("RECEPTIONIST"))),200);
                    } else {
                        // Inject membership withdrawal without authVersion change to exercise the independent membership guard.
                        jdbc.update("delete from medora.user_role_assignment where user_account_id=? and facility_id=?",reader,facility);
                    }
                } finally {connection.commit();}
                ok(waiting.get(20,TimeUnit.SECONDS),change.equals("session")?401:403);
            }
            assertThat(jdbc.queryForObject("select read_at from medora.notification where id=?",java.sql.Timestamp.class,notification)).isNull();
            assertThat(jdbc.queryForObject("select count(*) from medora.audit_event where target_id=? and action='NOTIFICATION_READ'",Long.class,notification)).isZero();
        }
    }
}
