package vn.medora.api;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import vn.medora.api.identity.UserRoleAssignment;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

class P6ConfigurationIT extends IntegrationSupport {
    String adminUrl(String path) { return "/api/admin/facilities/" + facility + path; }
    String code() { return "C-" + UUID.randomUUID().toString().toUpperCase(Locale.ROOT).substring(0, 24); }
    Map<String,Object> catalog(String code, String name, boolean enabled) {
        return Map.of("code", code, "name", name, "enabled", enabled);
    }
    Map<String,Object> edit(String name, boolean enabled, long version, boolean acknowledge) {
        return Map.of("name", name, "enabled", enabled, "version", version, "acknowledgeInUse", acknowledge);
    }
    String entry(String code) { return url("/diagnosis-catalog/entry") + "?code=" + code; }
    void roleAt(UUID account, UUID scope, String role) {
        assignments.saveAndFlush(new UserRoleAssignment(accounts.findById(account).orElseThrow(),
            roles.findById(role).orElseThrow(), facilities.findById(scope).orElseThrow()));
    }
    MockHttpServletRequestBuilder prepared(MockHttpSession session, MockHttpServletRequestBuilder request,
        Object body, UUID actor, UUID scope) throws Exception {
        var token = json.readTree(mvc.perform(get("/api/auth/csrf").session(session)).andReturn().getResponse().getContentAsString());
        return request.session(session).header(token.get("headerName").asText(), token.get("token").asText())
            .header("X-Medora-Actor", actor).header("X-Medora-Facility", scope)
            .contentType("application/json").content(json.writeValueAsString(body));
    }
    Result perform(MockHttpServletRequestBuilder request) throws Exception {
        var response = mvc.perform(request).andReturn().getResponse();
        return new Result(response.getStatus(), json.readTree(response.getContentAsString()));
    }
    List<Result> race(MockHttpServletRequestBuilder first, MockHttpServletRequestBuilder second) throws Exception {
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { start.await(); return perform(first); });
            var b = pool.submit(() -> { start.await(); return perform(second); });
            start.countDown();
            return List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS));
        }
    }

    @Test void disabledSecondaryClinicPreservesGlobalOwnershipWithoutGrantingClinicAccess() throws Exception {
        roleAt(nurse,otherFacility,"NURSE");
        roleAt(admin,otherFacility,"SYSTEM_ADMINISTRATOR");
        jdbc.update("update medora.facility set enabled=false where id=?",otherFacility);
        var revoked=ok(request(adminSession,post(adminUrl("/accounts/"+nurse+"/revoke-sessions")),Map.of("version",0)),200);
        var reset=ok(request(adminSession,put(adminUrl("/accounts/"+nurse+"/password")),
            Map.of("version",revoked.get("version").asLong(),"password",PASSWORD)),200);
        ok(request(adminSession,put(adminUrl("/accounts/"+nurse)),Map.of("version",reset.get("version").asLong(),
            "displayName","Synthetic suspended account","status","DISABLED")),200);
        assertThat(jdbc.queryForObject("select count(*) from medora.identity_audit_event where target_account_id=? and facility_id=?",
            Long.class,nurse,otherFacility)).isEqualTo(3);
        ok(request(adminSession,get("/api/admin/facilities/"+otherFacility+"/accounts/"+nurse),null),403);
        roleAt(otherDoctor,otherFacility,"DOCTOR");
        jdbc.update("delete from medora.user_role_assignment where user_account_id=? and facility_id=?",admin,otherFacility);
        assertThat(ok(request(adminSession,post(adminUrl("/accounts/"+otherDoctor+"/revoke-sessions")),Map.of("version",0)),403)
            .get("error").asText()).isEqualTo("ACCOUNT_SCOPE_NOT_AUTHORIZED");
    }

    Result revokeDuringWait(UUID actor,MockHttpSession session,MockHttpServletRequestBuilder mutation,
        Object body,String lockSql,Object lockedId,String queryName) throws Exception {
        roleAt(actor,otherFacility,"NURSE");
        var ready=prepared(session,mutation,body,actor,facility);
        try(var connection=jdbc.getDataSource().getConnection();var pool=Executors.newSingleThreadExecutor()) {
            connection.setAutoCommit(false);
            try(var lock=connection.prepareStatement(lockSql)) {lock.setObject(1,lockedId);lock.executeQuery().close();}
            var waiting=pool.submit(()->perform(ready));
            try {
                boolean blocked=false;
                for(int attempt=0;attempt<100&&!blocked;attempt++) {
                    blocked=Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from pg_stat_activity where datname=current_database() and wait_event_type='Lock' and query like ?)",Boolean.class,"%"+queryName+"%"));
                    if(!blocked)Thread.sleep(20);
                }
                assertThat(blocked).isTrue();
                // A real local role change in another clinic invalidates this same actor globally.
                ok(request(adminSession,put("/api/admin/facilities/"+otherFacility+"/accounts/"+actor+"/roles"),
                    Map.of("version",0,"roles",List.of("RECEPTIONIST"))),200);
            } finally {connection.commit();}
            return waiting.get(20,TimeUnit.SECONDS);
        }
    }

    @Test void pricePolicyAndDiagnosisWaitersRejectSessionsRevokedInAnotherClinic() throws Exception {
        roleAt(admin,otherFacility,"SYSTEM_ADMINISTRATOR");
        var resources=resources();
        for(String operation:List.of("price","end-price","policy","diagnosis")) {
            UUID manager=account("waiting-"+operation,"CLINIC_MANAGER");
            var session=login("waiting-"+operation+"."+suffix);
            MockHttpServletRequestBuilder mutation;
            Object body,locked=facility;
            String lock="select id from medora.facility where id=? for update",query="facility";
            if(operation.equals("price")) {
                mutation=post(url("/service-prices"));
                body=Map.of("serviceId",resources.service(),"amount",1000,"currency","VND","effectiveFrom",Instant.now().plusSeconds(3600).toString());
            } else if(operation.equals("end-price")) {
                var price=ok(request(session,post(url("/service-prices")),Map.of("serviceId",resources.service(),"amount",1000,
                    "currency","VND","effectiveFrom",Instant.now().minusSeconds(3600).toString())),200);
                mutation=post(url("/service-prices/"+id(price)+"/end"));body=Map.of("effectiveTo",Instant.now().plusSeconds(3600).toString());
            } else if(operation.equals("policy")) {
                var policy=ok(request(session,get(url("/clinic-policy")),null),200);
                mutation=put(url("/clinic-policy"));body=Map.of("version",policy.get("version").asLong(),"autoRefundLimit",99,"dischargeApprovalRequired",false);
            } else {
                String code=code();ok(request(session,post(url("/diagnosis-catalog")),catalog(code,"Synthetic",true)),200);
                mutation=put(entry(code));body=edit("Must not persist",false,0,false);
                lock="select code from medora.diagnosis_catalog where code=? for update";locked=code;query="diagnosis_catalog";
            }
            ok(revokeDuringWait(manager,session,mutation,body,lock,locked,query),401);
        }
        assertThat(jdbc.queryForObject("select count(*) from medora.service_price where facility_id=?",Long.class,facility)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from medora.service_price where facility_id=? and effective_to is not null",Long.class,facility)).isZero();
        assertThat(jdbc.queryForObject("select auto_refund_limit from medora.clinic_policy where facility_id=?",Long.class,facility)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from medora.diagnosis_catalog where facility_id=? and name='Must not persist'",Long.class,facility)).isZero();
    }

    @Test void priceValidationUsesTheSameMicrosecondsAsPostgresStorage() throws Exception {
        account("precision-manager","CLINIC_MANAGER");var session=login("precision-manager."+suffix);var resources=resources();
        Instant start=Instant.now().plusSeconds(3600).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        ok(request(session,post(url("/service-prices")),Map.of("serviceId",resources.service(),"amount",1000,"currency","VND",
            "effectiveFrom",start.plusNanos(100).toString(),"effectiveTo",start.plusNanos(900).toString())),422);
        var price=ok(request(session,post(url("/service-prices")),Map.of("serviceId",resources.service(),"amount",1000,"currency","VND",
            "effectiveFrom",start.plusNanos(100).toString())),200);
        assertThat(Instant.parse(price.get("effectiveFrom").asText())).isEqualTo(start);
        ok(request(session,post(url("/service-prices/"+id(price)+"/end")),Map.of("effectiveTo",start.plusNanos(900).toString())),422);
        var ended=ok(request(session,post(url("/service-prices/"+id(price)+"/end")),Map.of("effectiveTo",start.plusNanos(1900).toString())),200);
        assertThat(Instant.parse(ended.get("effectiveTo").asText())).isEqualTo(start.plusNanos(1000));
    }

    @Test void canonicalDiagnosisNamesAndVisibleAccountNamesHaveBoundedSafeValidation() throws Exception {
        String code=code(),nfd="e\u0301".repeat(150);
        var created=ok(request(adminSession,post(url("/diagnosis-catalog")),catalog(code,nfd,true)),200);
        assertThat(created.get("name").asText()).isEqualTo("é".repeat(150));
        ok(request(adminSession,put(entry(code)),edit("e\u0301".repeat(199),true,0,false)),200);
        ok(request(adminSession,put(entry(code)),edit("e\u0301".repeat(201),true,1,false)),422);
        for(String name:List.of("Synthetic\u0000name"," \u200b\u200b ")) {
            var input=Map.of("username","bad-name."+suffix,"displayName",name,"password",PASSWORD,"roles",List.of("NURSE"));
            assertThat(ok(request(adminSession,post(adminUrl("/accounts")),input),422).get("fieldErrors").has("displayName")).isTrue();
            ok(request(adminSession,put(adminUrl("/accounts/"+nurse)),Map.of("version",0,"displayName",name,"status","ACTIVE")),422);
        }
        ok(request(adminSession,post(adminUrl("/accounts")).contentType("application/json").content(
            "{\"username\":\"surr."+suffix+"\",\"displayName\":\"bad\\ud800\",\"password\":\""+PASSWORD+"\",\"roles\":[\"NURSE\"]}"),null),422);
    }

    @Test void accountValidationAndSelfProtectionHaveSafeFieldErrors() throws Exception {
        var input = new HashMap<String,Object>(Map.of("username", "new." + suffix,
            "displayName", "Synthetic account", "password", PASSWORD, "roles", List.of("NURSE")));
        var created = ok(request(adminSession, post(adminUrl("/accounts")), input), 201);
        assertThat(created.toString()).doesNotContain("password", "authVersion");
        assertThat(ok(request(adminSession, post(adminUrl("/accounts")), input), 409)
            .get("fieldErrors").get("username").asText()).isEqualTo("ACCOUNT_ALREADY_EXISTS");
        input.put("username", "invalid." + suffix);
        input.put("password", "short");
        ok(request(adminSession, post(adminUrl("/accounts")), input), 422);
        input.put("password", "ế".repeat(25));
        assertThat(ok(request(adminSession, post(adminUrl("/accounts")), input), 422)
            .get("fieldErrors").get("password").asText()).contains("72_UTF8_BYTES");
        input.put("password", PASSWORD); input.put("roles", List.of("UNKNOWN_ROLE"));
        ok(request(adminSession, post(adminUrl("/accounts")), input), 422);
        input.put("roles", List.of("NURSE"));
        ok(request(nurseSession, post(adminUrl("/accounts")), input), 403);
        ok(request(adminSession, post("/api/admin/facilities/" + UUID.randomUUID() + "/accounts"), input), 403);
        var self = ok(request(adminSession, put(adminUrl("/accounts/" + admin + "/roles")),
            Map.of("roles", List.of("NURSE"), "version", 0)), 403);
        assertThat(self.get("error").asText()).isEqualTo("SELF_ADMINISTRATION_NOT_ALLOWED");
        assertThat(ok(request(adminSession, get(adminUrl("/roles")), null), 200).toString()).contains("SYSTEM_ADMINISTRATOR");
    }

    @Test void lockedDisabledAndRevokedAccountsCannotContinueSessions() throws Exception {
        for (String status : List.of("LOCKED", "DISABLED")) {
            UUID target = account(status.toLowerCase(Locale.ROOT), "NURSE");
            var session = login(status.toLowerCase(Locale.ROOT) + "." + suffix);
            ok(request(adminSession, put(adminUrl("/accounts/" + target)),
                Map.of("displayName", "Synthetic blocked account", "status", status, "version", 0)), 200);
            assertThat(mvc.perform(get("/api/auth/me").session(session)).andReturn().getResponse().getStatus()).isEqualTo(401);
            var csrf = mvc.perform(get("/api/auth/csrf")).andReturn();
            var token = json.readTree(csrf.getResponse().getContentAsString());
            assertThat(mvc.perform(post("/api/auth/login").session((MockHttpSession) csrf.getRequest().getSession())
                .header(token.get("headerName").asText(), token.get("token").asText())
                .param("username", status.toLowerCase(Locale.ROOT) + "." + suffix).param("password", PASSWORD))
                .andReturn().getResponse().getStatus()).isEqualTo(401);
        }
        var session = login("nurse." + suffix);
        ok(request(adminSession, post(adminUrl("/accounts/" + nurse + "/revoke-sessions")), Map.of("version", 0)), 200);
        assertThat(mvc.perform(get("/api/auth/me").session(session)).andReturn().getResponse().getStatus()).isEqualTo(401);
    }

    @Test void globalMutationsDenyOtherScopesBeforeVersionChecksWithoutLosingLocalAccess() throws Exception {
        roleAt(nurse, otherFacility, "NURSE");
        for (var request : List.of(put(adminUrl("/accounts/" + nurse)), put(adminUrl("/accounts/" + nurse + "/password")),
            post(adminUrl("/accounts/" + nurse + "/revoke-sessions")))) {
            var result = ok(request(adminSession, request, Map.of("displayName", "Forbidden", "status", "LOCKED",
                "version", 999, "password", PASSWORD)), 403);
            assertThat(result.get("error").asText()).isEqualTo("ACCOUNT_SCOPE_NOT_AUTHORIZED");
        }
        ok(request(adminSession, get(adminUrl("/accounts/" + nurse)), null), 200);
        assertThat(accounts.findById(nurse).orElseThrow().getAuthVersion()).isZero();
    }

    @Test void mutualAdministratorRevocationSerializesAndLeavesAnActiveAdministrator() throws Exception {
        UUID second = account("secondadmin", "SYSTEM_ADMINISTRATOR");
        var session = login("secondadmin." + suffix);
        var result = race(prepared(adminSession, put(adminUrl("/accounts/" + second + "/roles")),
            Map.of("roles", List.of("NURSE"), "version", 0), admin, facility),
            prepared(session, put(adminUrl("/accounts/" + admin + "/roles")),
                Map.of("roles", List.of("NURSE"), "version", 0), second, facility));
        assertThat(result.stream().map(Result::status)).containsExactlyInAnyOrder(200, 401);
        assertThat(jdbc.queryForObject("select count(*) from medora.user_role_assignment where facility_id=? and role_code='SYSTEM_ADMINISTRATOR'", Integer.class, facility)).isEqualTo(1);
    }

    @Test void actorRevokedInAnotherFacilityDuringLockWaitCannotMutateUsingCachedIdentity() throws Exception {
        roleAt(admin, otherFacility, "NURSE");
        UUID second = account("otheradmin", "SYSTEM_ADMINISTRATOR");
        roleAt(second, otherFacility, "SYSTEM_ADMINISTRATOR");
        var session = login("otheradmin." + suffix);
        var mutation = prepared(adminSession, put(adminUrl("/accounts/" + nurse)),
            Map.of("displayName", "Must not persist", "status", "ACTIVE", "version", 0), admin, facility);
        try (var connection = jdbc.getDataSource().getConnection(); var pool = Executors.newSingleThreadExecutor()) {
            connection.setAutoCommit(false);
            try (var lock = connection.prepareStatement("select id from medora.facility where id=? for update")) {
                lock.setObject(1, facility); lock.executeQuery().close();
            }
            var waiting = pool.submit(() -> perform(mutation));
            boolean blocked = false;
            for (int attempt = 0; attempt < 100 && !blocked; attempt++) {
                blocked = Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from pg_stat_activity where datname=current_database() and wait_event_type='Lock' and query like '%facility%')", Boolean.class));
                if (!blocked) Thread.sleep(20);
            }
            assertThat(blocked).as("request actually waited on a PostgreSQL facility lock").isTrue();
            ok(request(session, put("/api/admin/facilities/" + otherFacility + "/accounts/" + admin + "/roles"),
                Map.of("roles", List.of("DOCTOR"), "version", 0)), 200);
            connection.commit();
            ok(waiting.get(20, TimeUnit.SECONDS), 401);
        }
        assertThat(accounts.findById(nurse).orElseThrow().getDisplayName()).isEqualTo("Synthetic nurse");
    }

    Map<String,Object> price(UUID service, Instant from, Instant to) {
        var input = new HashMap<String,Object>(Map.of("serviceId", service, "amount", 1000, "currency", "VND", "effectiveFrom", from.toString()));
        if (to != null) input.put("effectiveTo", to.toString());
        return input;
    }

    @Test void namedPriceIntervalsValidateOverlapBoundariesAndPreserveHistory() throws Exception {
        UUID manager = account("pricemanager", "CLINIC_MANAGER");
        var managerSession = login("pricemanager." + suffix);
        UUID service = resources().service();
        Instant from = Instant.now().plusSeconds(3600), to = from.plusSeconds(3600);
        var input = price(service, from, to);
        input.put("amount", -1); ok(request(managerSession, post(url("/service-prices")), input), 422);
        input.put("amount", 1000); input.put("effectiveTo", from.toString());
        ok(request(managerSession, post(url("/service-prices")), input), 422);
        var first = ok(request(managerSession, post(url("/service-prices")), price(service, from, to)), 200);
        assertThat(first.get("amount").asText()).isEqualTo("1000");
        assertThat(first.get("serviceName").asText()).isEqualTo("Demo Consultation");
        var overlap = ok(request(managerSession, post(url("/service-prices")), price(service, from.plusSeconds(1), null)), 409);
        assertThat(overlap.get("fieldErrors").get("effectiveFrom").asText()).isEqualTo("PRICE_PERIOD_OVERLAP");
        var second = ok(request(managerSession, post(url("/service-prices")), price(service, to, null)), 200);
        ok(request(managerSession, post(url("/service-prices/" + id(second) + "/end")), Map.of("effectiveTo", Instant.now().minusSeconds(10).toString())), 422);
        ok(request(managerSession, post(url("/service-prices/" + id(second) + "/end")), Map.of("effectiveTo", to.plusSeconds(3600).toString())), 200);
        assertThat(ok(request(managerSession, post(url("/service-prices/" + id(second) + "/end")),
            Map.of("effectiveTo", to.plusSeconds(7200).toString())), 409).get("error").asText()).isEqualTo("PRICE_PERIOD_ALREADY_ENDED");
        assertThat(ok(request(managerSession, get(url("/service-prices/" + id(first))), null), 200)).isEqualTo(first);
        var page = ok(request(managerSession, post(url("/service-prices/search")), Map.of("size", 1)), 200);
        assertThat(page.get("items").size()).isEqualTo(1); assertThat(page.get("totalElements").asInt()).isEqualTo(2);
        ok(request(nurseSession, get(url("/service-prices/" + id(first))), null), 403);
    }

    @Test void concurrentOverlappingPricesHaveExactlyOneWinner() throws Exception {
        UUID manager = account("pricemanager", "CLINIC_MANAGER");
        var managerSession = login("pricemanager." + suffix);
        var input = price(resources().service(), Instant.now().plusSeconds(3600), null);
        var result = race(prepared(managerSession, post(url("/service-prices")), input, manager, facility),
            prepared(managerSession, post(url("/service-prices")), input, manager, facility));
        assertThat(result.stream().map(Result::status)).containsExactlyInAnyOrder(200, 409);
        assertThat(jdbc.queryForObject("select count(*) from medora.service_price where facility_id=?", Integer.class, facility)).isEqualTo(1);
    }

    @Test void managerCanSelectServicesAndPolicyRejectsNegativeAndStaleUpdates() throws Exception {
        resources(); account("configmanager", "CLINIC_MANAGER"); var manager = login("configmanager." + suffix);
        assertThat(ok(request(manager, get(url("/services")), null), 200).toString()).contains("Demo Consultation");
        var policy = ok(request(manager, get(url("/clinic-policy")), null), 200);
        ok(request(manager, put(url("/clinic-policy")), Map.of("autoRefundLimit", -1, "dischargeApprovalRequired", false, "version", policy.get("version").asLong())), 422);
        var input = Map.of("autoRefundLimit", 0, "dischargeApprovalRequired", true, "version", policy.get("version").asLong());
        ok(request(manager, put(url("/clinic-policy")), input), 200);
        assertThat(ok(request(manager, put(url("/clinic-policy")), input), 409).get("error").asText()).isEqualTo("STALE_VERSION");
    }

    @Test void catalogValidationPrivacySearchAndDotCodesUseVersionedEntries() throws Exception {
        for (String invalid : List.of("", "lower case", "A/01")) {
            ok(request(adminSession, post(url("/diagnosis-catalog")), catalog(invalid, "Synthetic", true)), 422);
        }
        for (String invalid : List.of("", " ", "a".repeat(201), "\u00a0\u200b", "bad\u0000")) {
            ok(request(adminSession, post(url("/diagnosis-catalog")), catalog(code(), invalid, true)), 422);
        }
        var malformed = prepared(adminSession, post(url("/diagnosis-catalog")), Map.of(), admin, facility)
            .content("{\"code\":\"" + code() + "\",\"name\":\"bad\\ud800\",\"enabled\":true}");
        ok(perform(malformed), 422);
        String code = code();
        var created = ok(request(adminSession, post(url("/diagnosis-catalog")), catalog(code, "Đau đầu tổng hợp", true)), 200);
        assertThat(created.get("id").asText()).isEqualTo(code);
        assertThat(ok(request(adminSession, post(url("/diagnosis-catalog")), catalog(code, "Overwrite", false)), 409)
            .get("error").asText()).isEqualTo("DIAGNOSIS_CODE_ALREADY_EXISTS");
        var search = ok(request(adminSession, post(url("/diagnosis-catalog/search")), Map.of("q", "dau dau", "enabled", "true")), 200);
        assertThat(search.get("totalElements").asInt()).isEqualTo(1);
        ok(request(adminSession, put(entry(code)), edit("Updated", false, 0, false)), 200);
        ok(request(adminSession, put(entry(code)), edit("Stale", true, 0, false)), 409);
        ok(request(nurseSession, post(url("/diagnosis-catalog/search")), Map.of()), 403);
        ok(request(nurseSession, put(entry(code)), edit("Forbidden", true, 1, false)), 403);
        var global = ok(request(adminSession, get(entry("DEMO-001")), null), 200);
        assertThat(global.get("canEdit").asBoolean()).isFalse();
        ok(request(adminSession, put(entry("DEMO-001")), edit("Forbidden", false, 0, false)), 404);
        roleAt(admin, otherFacility, "SYSTEM_ADMINISTRATOR");
        ok(request(adminSession, get("/api/facilities/" + otherFacility + "/diagnosis-catalog/entry?code=" + code), null), 404);
        for (String dot : List.of(".", "..")) {
            // Global PK: reserve each dot only once across the isolated test database.
            ok(request(adminSession, post(url("/diagnosis-catalog")), catalog(dot, "D", true)), 200);
            ok(request(adminSession, get(entry(dot)), null), 200);
            ok(request(adminSession, put(entry(dot)), edit("Dot entry", false, 0, false)), 200);
        }
    }

    @Test void concurrentCrossFacilityCreatesNeverOverwriteWinningCatalogEntry() throws Exception {
        roleAt(admin, otherFacility, "SYSTEM_ADMINISTRATOR");
        String code = code();
        var result = race(prepared(adminSession, post(url("/diagnosis-catalog")), catalog(code, "First facility", true), admin, facility),
            prepared(adminSession, post("/api/facilities/" + otherFacility + "/diagnosis-catalog"), catalog(code, "Other facility", false), admin, otherFacility));
        assertThat(result.stream().map(Result::status)).containsExactlyInAnyOrder(200, 409);
        var winner = result.stream().filter(r -> r.status() == 200).findFirst().orElseThrow().body();
        assertThat(jdbc.queryForObject("select name from medora.diagnosis_catalog where code=?", String.class, code)).isEqualTo(winner.get("name").asText());
        assertThat(result.stream().filter(r -> r.status() == 409).findFirst().orElseThrow().body().get("error").asText()).isEqualTo("DIAGNOSIS_CODE_UNAVAILABLE");
    }

    @Test void catalogDisableAndClinicalUseSerializeWithWarningAndImmutableHistory() throws Exception {
        String code = code();
        ok(request(adminSession, post(url("/diagnosis-catalog")), catalog(code, "Synthetic race", true)), 200);
        UUID encounter = walkIn(patient("Catalog race " + suffix)); start(encounter);
        var result = race(prepared(adminSession, put(entry(code)), edit("Synthetic race", false, 0, false), admin, facility),
            prepared(doctorSession, post(url("/encounters/" + encounter + "/diagnoses")), Map.of("code", code, "symptoms", "Synthetic"), doctor, facility));
        if (result.get(0).status() == 200) {
            ok(result.get(1), 422);
        } else {
            assertThat(ok(result.get(0), 409).get("error").asText()).isEqualTo("DIAGNOSIS_IN_USE_ACKNOWLEDGEMENT_REQUIRED");
            ok(result.get(1), 201);
            String before = jdbc.queryForObject("select row_to_json(d)::text from medora.encounter_diagnosis d where encounter_id=?", String.class, encounter);
            ok(request(adminSession, put(entry(code)), edit("Synthetic race", false, 0, true)), 200);
            assertThat(jdbc.queryForObject("select row_to_json(d)::text from medora.encounter_diagnosis d where encounter_id=?", String.class, encounter)).isEqualTo(before);
        }
        ok(request(doctorSession, post(url("/encounters/" + encounter + "/diagnoses")), Map.of("code", code, "symptoms", "Must reject")), 422);
    }

    @Test void usedCatalogToggleRequiresAcknowledgementAndConcurrentEditsRejectStaleVersions() throws Exception {
        String code = code();
        ok(request(adminSession, post(url("/diagnosis-catalog")), catalog(code, "Used diagnosis", true)), 200);
        UUID encounter = walkIn(patient("Used catalog " + suffix)); start(encounter);
        ok(request(doctorSession, post(url("/encounters/" + encounter + "/diagnoses")), Map.of("code", code, "symptoms", "Historical symptoms")), 201);
        String before = jdbc.queryForObject("select row_to_json(d)::text from medora.encounter_diagnosis d where encounter_id=?", String.class, encounter);
        var warning = ok(request(adminSession, put(entry(code)), edit("Used diagnosis", false, 0, false)), 409);
        assertThat(warning.get("fieldErrors").get("acknowledgeInUse").asText()).isEqualTo("DIAGNOSIS_IN_USE_ACKNOWLEDGEMENT_REQUIRED");
        var disabled = ok(request(adminSession, put(entry(code)), edit("Used diagnosis", false, 0, true)), 200);
        assertThat(disabled.get("inUse").asBoolean()).isTrue();
        var results = race(prepared(adminSession, put(entry(code)), edit("First edit", false, 1, false), admin, facility),
            prepared(adminSession, put(entry(code)), edit("Second edit", false, 1, false), admin, facility));
        assertThat(results.stream().map(Result::status)).containsExactlyInAnyOrder(200, 409);
        assertThat(jdbc.queryForObject("select row_to_json(d)::text from medora.encounter_diagnosis d where encounter_id=?", String.class, encounter)).isEqualTo(before);
    }
}
