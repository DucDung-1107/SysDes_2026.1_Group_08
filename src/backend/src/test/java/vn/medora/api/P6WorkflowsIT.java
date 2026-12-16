package vn.medora.api;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import vn.medora.api.common.RequestDeduplication;
import vn.medora.api.common.Store;
import vn.medora.api.finance.FinanceDtos.RefundInput;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** Finance contracts run against actual MVC/security, transactions and isolated PostgreSQL. */
class P6WorkflowsIT extends IntegrationSupport {
    UUID cashier, finance, reviewer, manager;
    MockHttpSession cashierSession, financeSession, reviewerSession, managerSession;
    @Autowired RequestDeduplication hashes;
    @MockitoSpyBean Store store;

    @BeforeEach void financeStaff() throws Exception {
        cashier = account("cashier", "CASHIER");
        finance = account("finance", "FINANCE");
        reviewer = account("reviewer", "FINANCE");
        manager = account("manager", "CLINIC_MANAGER");
        cashierSession = login("cashier." + suffix);
        financeSession = login("finance." + suffix);
        reviewerSession = login("reviewer." + suffix);
        managerSession = login("manager." + suffix);
    }

    record Invoice(UUID encounter, UUID id, String createKey, JsonNode draft) { }

    UUID completedEncounter(boolean withPrice) throws Exception {
        return completedEncounter(withPrice, false);
    }

    UUID completedEncounter(boolean withPrice, boolean booked) throws Exception {
        return completedEncounter(withPrice,booked,true);
    }
    UUID completedEncounter(boolean withPrice, boolean booked, boolean withConsultation) throws Exception {
        UUID person = patient("Synthetic finance " + UUID.randomUUID());
        UUID encounter;
        UUID service;
        if (booked) {
            var resource = resources();
            service = resource.service();
            UUID appointment = id(ok(request(receptionistSession, post(url("/appointments"))
                .header("Idempotency-Key", "p6-booked-fixture-" + UUID.randomUUID()),
                booking(person, resource.room(), service, resource.at())), 201));
            // Synthetic calendar fixture follows the existing P4 same-clinic-date check-in setup.
            Instant today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh")).atTime(12, 0)
                .atZone(java.time.ZoneId.of("Asia/Ho_Chi_Minh")).toInstant();
            jdbc.update("update medora.appointment set starts_at=?,ends_at=?,reserved_until=? where id=?",
                java.sql.Timestamp.from(today), java.sql.Timestamp.from(today.plusSeconds(1200)),
                java.sql.Timestamp.from(today.plusSeconds(1800)), appointment);
            encounter = id(ok(request(receptionistSession, post(url("/check-ins")), Map.of("patientId", person,
                "appointmentId", appointment, "doctorId", doctor, "nurseId", nurse, "identityVerified", true)), 201));
        } else {
            encounter = walkIn(person);
            service = id(ok(request(adminSession, post(url("/services")), Map.of("code", "FIN-" + UUID.randomUUID().toString().substring(0, 10).toUpperCase(Locale.ROOT),
                "name", "Synthetic finance service", "durationMinutes", 20, "bufferMinutes", 0, "enabled", true)), 201));
            ok(request(adminSession, post(url("/provider-services")), Map.of("providerId", doctor, "serviceId", service)), 204);
        }
        start(encounter);
        var current = ok(request(doctorSession, get(url("/encounters/" + encounter)), null), 200);
        if (!booked && withConsultation) {
            ok(request(doctorSession, put(url("/encounters/" + encounter + "/consultation-service")),
                Map.of("serviceId", service, "version", current.get("version").asLong())), 200);
        }
        if (withPrice) {
            ok(request(managerSession, post(url("/service-prices")), Map.of("serviceId", service,
                "amount", 100000, "currency", "VND", "effectiveFrom", Instant.now().minusSeconds(86400).toString())), 200);
        }
        String visit = "/encounters/" + encounter;
        ok(request(doctorSession, post(url(visit + "/diagnoses")), Map.of("code", "DEMO-001", "symptoms", "Synthetic")), 201);
        var note = ok(request(doctorSession, post(url(visit + "/notes")), Map.of("subjective", "Synthetic",
            "objective", "Synthetic", "assessment", "Synthetic", "plan", "Synthetic")), 201);
        ok(request(doctorSession, post(url(visit + "/notes/" + id(note) + "/sign")), Map.of("version", 0)), 200);
        ok(request(nurseSession, post(url(visit + "/vitals")), Map.of("pulseBpm", 80,
            "measuredAt", Instant.now().minusSeconds(1).toString(), "verified", true)), 201);
        current = ok(request(doctorSession, get(url(visit)), null), 200);
        var awaiting = ok(request(doctorSession, post(url(visit + "/submit-for-closure")), Map.of("version", current.get("version").asLong())), 200);
        ok(request(doctorSession, post(url(visit + "/complete")), Map.of("version", awaiting.get("version").asLong(),
            "summary", "Synthetic closure", "instructions", "Synthetic", "followUp", "Synthetic")), 200);
        return encounter;
    }

    Invoice invoice(boolean issue) throws Exception {
        UUID encounter = completedEncounter(true);
        String visit = "/encounters/" + encounter;
        String key = "invoice-" + UUID.randomUUID();
        var draft = ok(request(cashierSession, post(url(visit + "/invoice")).header("Idempotency-Key", key), null), 200);
        if (issue) ok(request(cashierSession, post(url("/invoices/" + id(draft) + "/issue")), Map.of("version", 0)), 200);
        return new Invoice(encounter, id(draft), key, draft);
    }

    @Test void ineligibleInvoiceKeepsMinimalCompletedVisitContextWithoutClinicalPermission() throws Exception {
        UUID encounter=completedEncounter(false,false,false);
        var failure=ok(request(cashierSession,post(url("/encounters/"+encounter+"/invoice")).header("Idempotency-Key","p6-no-billable"),null),409);
        assertThat(failure.get("error").asText()).isEqualTo("NO_ELIGIBLE_BILLABLE_ITEMS");
        var context=ok(request(cashierSession,get(url("/invoice-contexts/"+encounter)),null),200);
        assertThat(context.get("code").asText()).startsWith("LK-");
        assertThat(context.get("patientName").asText()).startsWith("Synthetic finance");
        assertThat(context.properties()).extracting(Map.Entry::getKey)
            .containsExactlyInAnyOrder("id","code","patientName","patientCode","status");
        ok(request(cashierSession,get(url("/encounters/"+encounter+"/notes")),null),403);
        ok(request(doctorSession,get(url("/invoice-contexts/"+encounter)),null),403);
        ok(request(cashierSession,get("/api/facilities/"+otherFacility+"/invoice-contexts/"+encounter),null),403);
        UUID open=walkIn(patient("Synthetic incomplete invoice"));
        ok(request(cashierSession,get(url("/invoice-contexts/"+open)),null),404);
        assertThat(jdbc.queryForObject("select count(*) from medora.invoice where encounter_id=?",Long.class,encounter)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from medora.request_result where facility_id=? and request_key='p6-no-billable'",Long.class,facility)).isZero();
    }

    Map<String,Object> payment(long amount) {
        return Map.of("amount", amount, "currency", "VND", "method", "CASH", "receivedVerified", true);
    }
    JsonNode pay(Invoice invoice, long amount, String key) throws Exception {
        return ok(request(cashierSession, post(url("/invoices/" + invoice.id() + "/payments")).header("Idempotency-Key", key), payment(amount)), 200);
    }
    Map<String,Object> refundInput(UUID payment, long amount) {
        return Map.of("paymentId", payment, "amount", amount, "reason", "Synthetic refund");
    }
    JsonNode refund(UUID payment, long amount, String key) throws Exception {
        return ok(request(financeSession, post(url("/refunds")).header("Idempotency-Key", key), refundInput(payment, amount)), 200);
    }
    void policy(long limit) throws Exception {
        var policy = ok(request(managerSession, get(url("/clinic-policy")), null), 200);
        ok(request(managerSession, put(url("/clinic-policy")), Map.of("version", policy.get("version").asLong(),
            "autoRefundLimit", limit, "dischargeApprovalRequired", false)), 200);
    }
    JsonNode decision(UUID refund, long version, String action, String key) throws Exception {
        return ok(request(reviewerSession, post(url("/refunds/" + refund + "/approval")).header("Idempotency-Key", key),
            Map.of("version", version, "action", action, "reason", "Synthetic independent decision")), 200);
    }

    @Test void invoiceSnapshotsAndDraftOnlyActionsPreserveOriginalKeyedResult() throws Exception {
        UUID open = walkIn(patient("Synthetic unclosed finance visit"));
        ok(request(cashierSession, post(url("/encounters/" + open + "/invoice")).header("Idempotency-Key", "p6-open-visit"), null), 409);
        var invoice = invoice(false);
        assertThat(invoice.draft().get("subtotal").asText()).isEqualTo("100000");
        assertThat(invoice.draft().has("payments")).isFalse();
        var items = ok(request(cashierSession, get(url("/invoices/" + invoice.id() + "/items")), null), 200);
        assertThat(items.get("totalElements").asInt()).isEqualTo(1);
        String description = items.get("items").get(0).get("description").asText();
        for (long invalid : List.of(-1L, 100000L, 100001L)) {
            var rejected = ok(request(financeSession, post(url("/invoices/" + invoice.id() + "/discount")),
                Map.of("version", 0, "amount", invalid, "reason", "Synthetic")), 422);
            assertThat(rejected.get("fieldErrors").has("amount")).isTrue();
        }
        ok(request(cashierSession, post(url("/invoices/" + invoice.id() + "/discount")), Map.of("version", 0, "amount", 1, "reason", "Synthetic")), 403);
        var discounted = ok(request(financeSession, post(url("/invoices/" + invoice.id() + "/discount")),
            Map.of("version", 0, "amount", 10000, "reason", "Synthetic authorized discount")), 200);
        assertThat(discounted.get("total").asText()).isEqualTo("90000");
        ok(request(financeSession, post(url("/invoices/" + invoice.id() + "/discount")), Map.of("version", 0, "amount", 1, "reason", "Synthetic")), 409);
        var issued = ok(request(cashierSession, post(url("/invoices/" + invoice.id() + "/issue")), Map.of("version", 1)), 200);
        assertThat(issued.get("status").asText()).isEqualTo("ISSUED");
        ok(request(cashierSession, post(url("/invoices/" + invoice.id() + "/issue")), Map.of("version", 2)), 409);
        ok(request(financeSession, post(url("/invoices/" + invoice.id() + "/discount")), Map.of("version", 2, "amount", 1, "reason", "Synthetic")), 409);
        var replay = ok(request(cashierSession, post(url("/encounters/" + invoice.encounter() + "/invoice")).header("Idempotency-Key", invoice.createKey()), null), 200);
        assertThat(replay).isEqualTo(invoice.draft());
        jdbc.update("update medora.clinic_service set name='Synthetic renamed service' where id=(select service_id from medora.invoice_item where invoice_id=?)", invoice.id());
        assertThat(ok(request(cashierSession, get(url("/invoices/" + invoice.id() + "/items")), null), 200).get("items").get(0).get("description").asText()).isEqualTo(description);
        assertThatThrownBy(() -> jdbc.update("update medora.invoice set subtotal=1 where id=?", invoice.id())).hasMessageContaining("immutable");
    }

    @Test void verifiedPaymentsExposeFieldErrorsPrivateReceiptsAndExactReplay() throws Exception {
        var invoice = invoice(true);
        for (long invalid : List.of(0L, -1L)) {
            var rejected = ok(request(cashierSession, post(url("/invoices/" + invoice.id() + "/payments")).header("Idempotency-Key", "p6-invalid-pay-" + Math.abs(invalid)), payment(invalid)), 422);
            assertThat(rejected.get("fieldErrors").has("amount")).isTrue();
        }
        var invalidMethod = new LinkedHashMap<>(payment(1)); invalidMethod.put("method", "CARD");
        ok(request(cashierSession, post(url("/invoices/" + invoice.id() + "/payments")).header("Idempotency-Key", "p6-invalid-method"), invalidMethod), 422);
        var unverified = new LinkedHashMap<>(payment(1)); unverified.put("receivedVerified", false);
        ok(request(cashierSession, post(url("/invoices/" + invoice.id() + "/payments")).header("Idempotency-Key", "p6-unverified-pay"), unverified), 422);
        var tooMuch = ok(request(cashierSession, post(url("/invoices/" + invoice.id() + "/payments")).header("Idempotency-Key", "p6-over-payment"), payment(100001)), 409);
        assertThat(tooMuch.get("fieldErrors").get("amount").asText()).isEqualTo("PAYMENT_EXCEEDS_BALANCE");
        var first = pay(invoice, 40000, "p6-first-payment");
        assertThat(first.get("amount").isString()).isTrue();
        assertThat(first.get("invoice").get("balance").asText()).isEqualTo("60000");
        assertThat(pay(invoice, 40000, "p6-first-payment")).isEqualTo(first);
        ok(request(cashierSession, post(url("/invoices/" + invoice.id() + "/payments")).header("Idempotency-Key", "p6-first-payment"), payment(40001)), 409);
        var transfer = new LinkedHashMap<>(payment(60000)); transfer.put("method", "BANK_TRANSFER");
        var last = ok(request(cashierSession, post(url("/invoices/" + invoice.id() + "/payments")).header("Idempotency-Key", "p6-last-payment"), transfer), 200);
        assertThat(last.get("invoice").get("status").asText()).isEqualTo("PAID");
        assertThat(ok(request(financeSession, get(url("/payments/" + id(first) + "/receipt")), null), 200).get("recordedByName").asText()).isEqualTo("Synthetic cashier");
        ok(request(doctorSession, get(url("/payments/" + id(first) + "/receipt")), null), 403);
        ok(request(cashierSession, get(url("/payments/" + UUID.randomUUID() + "/receipt")), null), 404);
        var rows = ok(request(cashierSession, get(url("/invoices/" + invoice.id() + "/payments")), null), 200);
        assertThat(rows.get("totalElements").asInt()).isEqualTo(2);
        assertThat(jdbc.queryForObject("select count(*) from medora.payment where invoice_id=?", Integer.class, invoice.id())).isEqualTo(2);
        assertThatThrownBy(() -> jdbc.update("delete from medora.payment where id=?", id(first))).hasMessageContaining("append-only");
    }

    @Test void refundsReserveApproveRejectAndExecuteWithCurrentFlagsAndBoundStatus() throws Exception {
        var invoice = invoice(true); UUID payment = id(pay(invoice, 100000, "p6-refund-payment"));
        assertThat(jdbc.queryForObject("select count(*) from medora.clinic_policy where facility_id=?", Integer.class, facility)).isZero();
        for (String invalid : List.of("", "\u200b", "Synthetic\u0000reason")) {
            var input = new LinkedHashMap<>(refundInput(payment, 1)); input.put("reason", invalid);
            var rejectedReason = ok(request(financeSession, post(url("/refunds")).header("Idempotency-Key", "p6-invalid-reason"), input), 422);
            assertThat(rejectedReason.get("fieldErrors").has("reason")).isTrue();
        }
        var over = ok(request(financeSession, post(url("/refunds")).header("Idempotency-Key", "p6-over-refund"), refundInput(payment, 100001)), 409);
        assertThat(over.get("fieldErrors").get("amount").asText()).isEqualTo("REFUND_EXCEEDS_AVAILABLE_PAYMENT");
        var pending = refund(payment, 30000, "p6-refund-intent"); UUID refund = id(pending);
        assertThat(pending.get("status").asText()).isEqualTo("PENDING_APPROVAL");
        assertThat(pending.has("invoice")).isFalse(); assertThat(pending.get("canApprove").asBoolean()).isFalse();
        assertThat(ok(request(financeSession, get(url("/refunds/" + refund)), null), 200)
            .get("invoice").get("balance").asText()).isEqualTo("0");
        assertThat(ok(request(reviewerSession, get(url("/refunds/" + refund)), null), 200).get("canApprove").asBoolean()).isTrue();
        ok(request(financeSession, post(url("/refunds/" + refund + "/execute")).header("Idempotency-Key", "p6-unapproved-execute"), Map.of("version", 0)), 409);
        var self = ok(request(financeSession, post(url("/refunds/" + refund + "/approval")).header("Idempotency-Key", "p6-self-approve"),
            Map.of("version", 0, "action", "APPROVE", "reason", "Synthetic")), 403);
        assertThat(self.get("error").asText()).isEqualTo("SELF_APPROVAL_NOT_ALLOWED");
        var approved = decision(refund, 0, "APPROVE", "p6-approve-intent");
        assertThat(approved.get("canExecute").asBoolean()).isTrue(); assertThat(approved.has("invoice")).isFalse();
        assertThat(ok(request(managerSession, get(url("/refunds/" + refund)), null), 200).get("canExecute").asBoolean()).isFalse();
        ok(request(managerSession, post(url("/refunds/" + refund + "/execute")).header("Idempotency-Key", "p6-manager-execute"), Map.of("version", 1)), 403);
        var status = ok(request(reviewerSession, get(url("/refunds/" + refund + "/approval-requests/p6-approve-intent")), null), 200);
        assertThat(status.get("status").asText()).isEqualTo("RECORDED");
        assertThat(id(status.get("result"))).isEqualTo(refund);
        assertThat(ok(request(financeSession, get(url("/refunds/" + refund + "/approval-requests/p6-approve-intent")), null), 200).get("status").asText()).isEqualTo("UNKNOWN");
        var completed = ok(request(financeSession, post(url("/refunds/" + refund + "/execute")).header("Idempotency-Key", "p6-execute-intent"), Map.of("version", 1)), 200);
        assertThat(completed.get("invoice").get("balance").asText()).isEqualTo("30000");
        assertThat(ok(request(financeSession, post(url("/refunds/" + refund + "/execute")).header("Idempotency-Key", "p6-execute-intent"), Map.of("version", 1)), 200)).isEqualTo(completed);
        ok(request(financeSession, post(url("/refunds/" + refund + "/execute")).header("Idempotency-Key", "p6-new-execute"), Map.of("version", 2)), 409);
        ok(request(reviewerSession, post(url("/refunds/" + refund + "/approval")).header("Idempotency-Key", "p6-completed-approve"), Map.of("version", 2, "action", "APPROVE", "reason", "Synthetic")), 409);
        var defaultPolicy = ok(request(managerSession, get(url("/clinic-policy")), null), 200);
        assertThat(defaultPolicy.get("autoRefundLimit").asInt()).isZero();
        var second = refund(payment, 20000, "p6-rejected-intent");
        assertThat(second.get("status").asText()).isEqualTo("PENDING_APPROVAL");
        var rejected = decision(id(second), 0, "REJECT", "p6-reject-intent");
        assertThat(rejected.get("approvalMethod").asText()).isEqualTo("REJECTED");
        assertThat(rejected.get("decidedByName").asText()).isEqualTo("Synthetic reviewer");
        assertThat(ok(request(financeSession, get(url("/refunds/" + id(second))), null), 200)
            .get("invoice").get("balance").asText()).isEqualTo("30000");
        assertThat(ok(request(financeSession, get(url("/payments/" + payment)), null), 200).get("refundableAmount").asText()).isEqualTo("70000");
        ok(request(reviewerSession, get(url("/refunds/" + id(second) + "/approval-requests/p6-approve-intent")), null), 404);
        assertThat(ok(request(financeSession, get(url("/payments/" + payment + "/refund-requests/p6-refund-intent")), null), 200).get("status").asText()).isEqualTo("RECORDED");
        assertThat(ok(request(reviewerSession, get(url("/payments/" + payment + "/refund-requests/p6-refund-intent")), null), 200).get("status").asText()).isEqualTo("UNKNOWN");
        assertThat(ok(request(financeSession, get(url("/refunds/" + refund + "/execution-requests/p6-execute-intent")), null), 200).get("status").asText()).isEqualTo("RECORDED");
        ok(request(financeSession, get(url("/refunds/" + id(second) + "/execution-requests/p6-execute-intent")), null), 404);
        UUID otherPayment = id(pay(invoice, 30000, "p6-repayment"));
        ok(request(financeSession, get(url("/payments/" + otherPayment + "/refund-requests/p6-refund-intent")), null), 404);
        assertThat(jdbc.queryForObject("select count(*) from medora.refund_event where refund_id=? and action='COMPLETED'", Integer.class, refund)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select status from medora.encounter where id=?", String.class, invoice.encounter())).isEqualTo("COMPLETED");
    }

    @Test void cumulativeAutoRefundsRetainPolicyEvidenceAndIndependentOriginalPayments() throws Exception {
        var invoice = invoice(true); policy(1000);
        UUID firstPayment = id(pay(invoice, 2000, "p6-policy-payment-one"));
        UUID secondPayment = id(pay(invoice, 2000, "p6-policy-payment-two"));
        var first = refund(firstPayment, 700, "p6-auto-first");
        assertThat(first.get("status").asText()).isEqualTo("COMPLETED");
        assertThat(first.get("approvalMethod").asText()).isEqualTo("POLICY_AUTO");
        assertThat(first.get("approvedBy").isNull()).isTrue();
        var split = refund(firstPayment, 700, "p6-auto-split");
        assertThat(split.get("status").asText()).isEqualTo("PENDING_APPROVAL");
        decision(id(split), 0, "REJECT", "p6-auto-release");
        assertThat(refund(firstPayment, 300, "p6-auto-equality").get("status").asText()).isEqualTo("COMPLETED");
        var human = refund(firstPayment, 1, "p6-auto-over-limit");
        assertThat(human.get("status").asText()).isEqualTo("PENDING_APPROVAL");
        assertThat(refund(secondPayment, 1000, "p6-auto-other-payment").get("status").asText()).isEqualTo("COMPLETED");
        decision(id(human), 0, "APPROVE", "p6-human-policy-approve");
        ok(request(financeSession, post(url("/refunds/" + id(human) + "/execute")).header("Idempotency-Key", "p6-human-policy-execute"), Map.of("version", 1)), 200);
        policy(1100);
        assertThat(refund(firstPayment, 100, "p6-human-counts-toward-limit").get("status").asText()).isEqualTo("PENDING_APPROVAL");
        var totals = ok(request(financeSession, post(url("/invoices/search")), Map.of("q", invoice.draft().get("code").asText())), 200).get("items").get(0);
        assertThat(totals.get("netPaid").asText()).isEqualTo("1999");
        assertThat(totals.get("balance").asText()).isEqualTo("98001");
        String[] events = {"REQUESTED", "POLICY_AUTO_APPROVED", "COMPLETED"};
        for (int page = 0; page < events.length; page++) {
            var event = ok(request(financeSession, get(url("/refunds/" + id(first) + "/events")).param("page", Integer.toString(page)).param("size", "1"), null), 200);
            assertThat(event.get("items").get(0).get("action").asText()).isEqualTo(events[page]);
        }
        assertThat(jdbc.queryForObject("select count(distinct occurred_at) from medora.refund_event where refund_id=?", Integer.class, id(first))).isEqualTo(1);
        assertThat(jdbc.queryForObject("select reason from medora.refund_event where refund_id=? and action='POLICY_AUTO_APPROVED'", String.class, id(first))).contains("limit=1000", "cumulative=700");
        assertThat(jdbc.queryForObject("select count(*) from medora.audit_event where target_id=? and action='REFUND_POLICY_AUTO_APPROVED'", Integer.class, id(first))).isEqualTo(1);
        policy(0);
        assertThat(refund(firstPayment, 700, "p6-auto-first")).isEqualTo(first);
        assertThat(jdbc.queryForObject("select count(*) from medora.refund_event where refund_id=?", Integer.class, id(first))).isEqualTo(3);
    }

    @Test void namedSearchesHaveTruePagesCurrentPermissionsAndPrivateScopedHistory() throws Exception {
        var invoice = invoice(true); UUID payment = id(pay(invoice, 100000, "p6-search-payment"));
        var pending = refund(payment, 1000, "p6-search-refund");
        var found = ok(request(financeSession, post(url("/invoices/search")), Map.of("q", invoice.draft().get("code").asText(), "size", 1)), 200);
        assertThat(found.get("totalElements").asInt()).isEqualTo(1);
        assertThat(id(found.get("items").get(0))).isEqualTo(invoice.id());
        assertThat(found.get("items").get(0).get("patientName").asText()).startsWith("Synthetic finance");
        assertThat(found.get("items").get(0).get("netPaid").asText()).isEqualTo("100000");
        assertThat(found.toString()).doesNotContain("subjective", "allergyCodes", "passwordHash");
        var visit = ok(request(doctorSession, get(url("/encounters/" + invoice.encounter())), null), 200);
        UUID person = UUID.fromString(visit.get("patientId").asText());
        var patient = ok(request(receptionistSession, get(url("/patients/" + person)), null), 200);
        var renamed = patientInput("Synthetic finance Nguyễn Đỗ");
        renamed.put("version", patient.get("version").asLong());
        ok(request(receptionistSession, put(url("/patients/" + person)), renamed), 200);
        for (String term : List.of("Nguyễn Đỗ", "Nguyen Do",
            java.text.Normalizer.normalize("Nguyễn Đỗ", java.text.Normalizer.Form.NFD))) {
            for (String endpoint : List.of("invoices", "payments", "refunds")) {
                assertThat(ok(request(financeSession, post(url("/" + endpoint + "/search")), Map.of("q", term)), 200)
                    .get("totalElements").asInt()).isEqualTo(1);
            }
        }
        assertThat(ok(request(financeSession, post(url("/invoices/search")), Map.of("page", 1, "size", 1)), 200).get("items").size()).isZero();
        for (var invalid : List.of(Map.of("q", "a\u0000"), Map.of("q", "x"), Map.of("q", "x".repeat(161)),
            Map.of("status", "CANCELED"), Map.of("page", -1), Map.of("size", 101))) {
            ok(request(financeSession, post(url("/invoices/search")), invalid), 422);
        }
        ok(request(financeSession, post(url("/payments/search")), Map.of("method", "CARD")), 422);
        ok(request(financeSession, post(url("/refunds/search")), Map.of("status", "DRAFT")), 422);
        var payments = ok(request(financeSession, post(url("/payments/search")), Map.of()), 200);
        assertThat(payments.get("items").get(0).get("refundableAmount").asText()).isEqualTo("99000");
        var refunds = ok(request(reviewerSession, post(url("/refunds/search")), Map.of("status", "PENDING_APPROVAL")), 200);
        assertThat(refunds.get("items").get(0).get("canApprove").asBoolean()).isTrue();
        assertThat(ok(request(financeSession, get(url("/invoices/" + invoice.id() + "/refunds")), null), 200).get("items").get(0).get("canApprove").asBoolean()).isFalse();
        for (var session : List.of(doctorSession, adminSession)) {
            var denied = ok(request(session, post(url("/invoices/search")), Map.of()), 403);
            assertThat(denied.toString()).doesNotContain(invoice.draft().get("patientName").asText());
        }
        assignments.saveAndFlush(new vn.medora.api.identity.UserRoleAssignment(accounts.findById(finance).orElseThrow(),
            roles.findById("FINANCE").orElseThrow(), facilities.findById(otherFacility).orElseThrow()));
        String other = "/api/facilities/" + otherFacility;
        ok(request(financeSession, get(other + "/invoices/" + invoice.id()), null), 404);
        ok(request(financeSession, get(other + "/refunds/" + id(pending) + "/events"), null), 404);
        assertThat(ok(request(financeSession, post(other + "/payments/search"), Map.of()), 200).get("totalElements").asInt()).isZero();
        UUID candidate = completedEncounter(true);
        var contexts = ok(request(cashierSession, post(url("/invoice-contexts/search")), Map.of()), 200);
        assertThat(id(contexts.get("items").get(0))).isEqualTo(candidate);
        assertThat(contexts.get("items").get(0).get("patientName").asText()).startsWith("Synthetic finance");
        ok(request(financeSession, post(url("/invoice-contexts/search")), Map.of()), 403);
        jdbc.update("delete from medora.user_role_assignment where user_account_id=? and facility_id=?", finance, facility);
        ok(request(financeSession, post(url("/refunds/search")), Map.of()), 403);
        for (String path : List.of("/payments/" + payment + "/refund-requests/p6-search-refund",
            "/refunds/" + id(pending) + "/approval-requests/unknown",
            "/refunds/" + id(pending) + "/execution-requests/unknown")) {
            ok(request(financeSession, get(url(path)), null), 403);
        }
    }

    @Test void concurrentCumulativeRefundsAndRepeatedIntentHaveOneFinancialEffect() throws Exception {
        var invoice = invoice(true); policy(1000);
        UUID payment = id(pay(invoice, 2000, "p6-concurrent-payment"));
        var secondSession = login("finance." + suffix);
        var start = new CountDownLatch(1); var pool = Executors.newFixedThreadPool(2);
        try {
            var one = pool.submit(() -> { start.await(); return request(financeSession, post(url("/refunds")).header("Idempotency-Key", "p6-parallel-one"), refundInput(payment, 700)); });
            var two = pool.submit(() -> { start.await(); return request(secondSession, post(url("/refunds")).header("Idempotency-Key", "p6-parallel-two"), refundInput(payment, 700)); });
            start.countDown(); var first = ok(one.get(30, TimeUnit.SECONDS), 200); var second = ok(two.get(30, TimeUnit.SECONDS), 200);
            assertThat(List.of(first.get("status").asText(), second.get("status").asText())).containsExactlyInAnyOrder("COMPLETED", "PENDING_APPROVAL");
            assertThat(jdbc.queryForObject("select sum(amount) from medora.refund where payment_id=?", BigDecimal.class, payment)).isEqualByComparingTo("1400");
            assertThat(jdbc.queryForObject("select sum(amount) from medora.refund where payment_id=? and status='COMPLETED'", BigDecimal.class, payment)).isEqualByComparingTo("700");
            assertThat(refund(payment, 700, "p6-parallel-one")).isEqualTo(first);
            assertThat(refund(payment, 700, "p6-parallel-two")).isEqualTo(second);
            var replayStart = new CountDownLatch(1);
            var three = pool.submit(() -> { replayStart.await(); return request(financeSession, post(url("/refunds")).header("Idempotency-Key", "p6-parallel-identical"), refundInput(payment, 1)); });
            var four = pool.submit(() -> { replayStart.await(); return request(secondSession, post(url("/refunds")).header("Idempotency-Key", "p6-parallel-identical"), refundInput(payment, 1)); });
            replayStart.countDown();
            assertThat(ok(three.get(30, TimeUnit.SECONDS), 200)).isEqualTo(ok(four.get(30, TimeUnit.SECONDS), 200));
            assertThat(jdbc.queryForObject("select count(*) from medora.refund where payment_id=?", Integer.class, payment)).isEqualTo(3);
            UUID approved = id(second.get("status").asText().equals("PENDING_APPROVAL") ? second : first);
            decision(approved, 0, "APPROVE", "p6-concurrent-execution-approval");
            var executeStart = new CountDownLatch(1);
            var executeOne = pool.submit(() -> {
                executeStart.await();
                return request(financeSession, post(url("/refunds/" + approved + "/execute"))
                    .header("Idempotency-Key", "p6-execute-one"), Map.of("version", 1));
            });
            var executeTwo = pool.submit(() -> {
                executeStart.await();
                return request(secondSession, post(url("/refunds/" + approved + "/execute"))
                    .header("Idempotency-Key", "p6-execute-two"), Map.of("version", 1));
            });
            executeStart.countDown();
            assertThat(List.of(executeOne.get(30, TimeUnit.SECONDS).status(), executeTwo.get(30, TimeUnit.SECONDS).status()))
                .containsExactlyInAnyOrder(200, 409);
            assertThat(jdbc.queryForObject("select count(*) from medora.refund_event where refund_id=? and action='COMPLETED'",
                Integer.class, approved)).isEqualTo(1);
        } finally { pool.shutdownNow(); }
    }

    @Test void fullRefundRestoresIssuedInvoiceAndAcceptsAnotherVerifiedPayment() throws Exception {
        var invoice = invoice(true);
        UUID payment = id(pay(invoice, 100000, "p6-full-refund-payment"));
        var pending = refund(payment, 100000, "p6-full-refund");
        decision(id(pending), 0, "APPROVE", "p6-full-refund-approval");
        var completed = ok(request(reviewerSession, post(url("/refunds/" + id(pending) + "/execute"))
            .header("Idempotency-Key", "p6-full-refund-execute"), Map.of("version", 1)), 200);
        assertThat(completed.get("invoice").get("status").asText()).isEqualTo("ISSUED");
        assertThat(completed.get("invoice").get("balance").asText()).isEqualTo("100000");
        assertThat(pay(invoice, 100000, "p6-full-refund-repayment").get("invoice").get("status").asText()).isEqualTo("PAID");
        assertThat(jdbc.queryForObject("select count(*) from medora.payment where invoice_id=?", Integer.class, invoice.id())).isEqualTo(2);
    }

    @Test void appointmentInvoiceUsesTheFixedBookedService() throws Exception {
        UUID encounter = completedEncounter(true, true);
        UUID service = jdbc.queryForObject("select a.service_id from medora.appointment a join medora.encounter e on e.appointment_id=a.id where e.id=?",
            UUID.class, encounter);
        var invoice = ok(request(cashierSession, post(url("/encounters/" + encounter + "/invoice"))
            .header("Idempotency-Key", "p6-booked-invoice"), null), 200);
        assertThat(jdbc.queryForObject("select service_id from medora.invoice_item where invoice_id=?",
            UUID.class, id(invoice))).isEqualTo(service);
        assertThat(invoice.get("subtotal").asText()).isEqualTo("100000");
    }

    @Test void writeOnlySyntheticRoleCannotReadFinanceThroughMutationResponses() throws Exception {
        var invoice = invoice(true);
        UUID payment = id(pay(invoice, 100000, "p6-read-boundary-payment"));
        var pending = refund(payment, 1000, "p6-read-boundary-refund");
        // Isolated permission-intersection fixture, not a new public role-management feature.
        String role = "P6_NO_READ_" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
        jdbc.update("insert into medora.app_role(code,name) values(?,?)", role, "Synthetic write-only finance role");
        try {
            for (String permission : List.of("invoice.write", "invoice.discount", "payment.write", "refund.request", "refund.approve")) {
                jdbc.update("insert into medora.role_permission(role_code,permission_code) values(?,?)", role, permission);
            }
            account("write-only", role);
            var restricted = login("write-only." + suffix);
            ok(request(restricted, post(url("/encounters/" + invoice.encounter() + "/invoice")).header("Idempotency-Key", "p6-no-read-create"), null), 403);
            ok(request(restricted, post(url("/invoices/" + invoice.id() + "/issue")), Map.of("version", 1)), 403);
            ok(request(restricted, post(url("/invoices/" + invoice.id() + "/discount")), Map.of("version", 1, "amount", 1, "reason", "Synthetic")), 403);
            ok(request(restricted, post(url("/invoices/" + invoice.id() + "/payments")).header("Idempotency-Key", "p6-no-read-payment"), payment(1)), 403);
            ok(request(restricted, post(url("/refunds")).header("Idempotency-Key", "p6-no-read-refund"), refundInput(payment, 1)), 403);
            ok(request(restricted, post(url("/refunds/" + id(pending) + "/approval")).header("Idempotency-Key", "p6-no-read-approve"),
                Map.of("version", 0, "action", "APPROVE", "reason", "Synthetic")), 403);
            ok(request(restricted, post(url("/refunds/" + id(pending) + "/execute")).header("Idempotency-Key", "p6-no-read-execute"), Map.of("version", 0)), 403);
            assertThat(jdbc.queryForObject("select count(*) from medora.payment where invoice_id=?", Integer.class, invoice.id())).isEqualTo(1);
            assertThat(jdbc.queryForObject("select status from medora.refund where id=?", String.class, id(pending))).isEqualTo("PENDING_APPROVAL");
        } finally {
            jdbc.update("delete from medora.user_role_assignment where role_code=?", role);
            jdbc.update("delete from medora.role_permission where role_code=?", role);
            jdbc.update("delete from medora.app_role where code=?", role);
        }
    }

    @Test void legacyNumericReplayAndUnknownApprovalProvenanceAreNotRewritten() throws Exception {
        var invoice = invoice(true); UUID payment = id(pay(invoice, 100000, "p6-legacy-payment"));
        UUID legacy = UUID.randomUUID();
        jdbc.update("""
            insert into medora.refund(id,facility_id,payment_id,amount,reason,status,requested_by,completed_by,completed_at,version)
            values(?,?,?,300,'Synthetic legacy refund','COMPLETED',?,?,current_timestamp,1)
            """, legacy, facility, payment, finance, finance);
        jdbc.update("update medora.invoice set status='PARTIALLY_PAID',version=version+1 where id=?", invoice.id());
        var input = new RefundInput(payment, new BigDecimal("300"), "Synthetic legacy refund");
        String original = json.writeValueAsString(Map.of("id", legacy, "paymentId", payment, "amount", 300,
            "status", "COMPLETED", "invoice", Map.of("balance", 300)));
        jdbc.update("insert into medora.request_result(facility_id,actor_id,kind,request_key,request_hash,response) values(?,?,'REFUND_REQUEST',?,?,?)",
            facility, finance, "p6-legacy-key", hashes.hash(input), original);
        var view = ok(request(financeSession, get(url("/refunds/" + legacy)), null), 200);
        assertThat(view.get("approvalMethod").asText()).isEqualTo("UNKNOWN_LEGACY");
        assertThat(view.get("amount").isString()).isTrue();
        var replay = ok(request(financeSession, post(url("/refunds")).header("Idempotency-Key", "p6-legacy-key"), input), 200);
        assertThat(replay).isEqualTo(json.readTree(original)); assertThat(replay.get("amount").isString()).isFalse();
        assertThat(jdbc.queryForObject("select response from medora.request_result where facility_id=? and request_key='p6-legacy-key'", String.class, facility)).isEqualTo(original);
        UUID rejected = UUID.randomUUID();
        jdbc.update("""
            insert into medora.refund(id,facility_id,payment_id,amount,reason,status,requested_by,approved_by,approved_at,version)
            values(?,?,?,1,'Synthetic legacy rejected','REJECTED',?,?,current_timestamp,1)
            """, rejected, facility, payment, finance, reviewer);
        assertThat(ok(request(financeSession, get(url("/refunds/" + rejected)), null), 200).get("approvalMethod").asText()).isEqualTo("REJECTED");
        var exponent = new RefundInput(payment, new BigDecimal("3E+2"), "Synthetic exponent input");
        var first = ok(request(financeSession, post(url("/refunds")).header("Idempotency-Key", "p6-exponent-key"), exponent), 200);
        assertThat(ok(request(financeSession, post(url("/refunds")).header("Idempotency-Key", "p6-exponent-key"), exponent), 200)).isEqualTo(first);
        ok(request(financeSession, post(url("/refunds")).header("Idempotency-Key", "p6-exponent-key"), new RefundInput(payment, new BigDecimal("300"), "Synthetic exponent input")), 409);
    }

    @Test void largeHistoricalPricesKeepExactMoneyAndOverflowCreatesNoInvoice() throws Exception {
        // Isolated stored-price fixtures exercise the schema's18digits, not a new15digit price-entry permission.
        UUID encounter = completedEncounter(false);
        ok(request(cashierSession, post(url("/encounters/" + encounter + "/invoice")).header("Idempotency-Key", "p6-no-price"), null), 409);
        UUID service = jdbc.queryForObject("select consultation_service_id from medora.encounter where id=?", UUID.class, encounter);
        jdbc.update("insert into medora.service_price(id,facility_id,service_id,amount,currency,effective_from,created_by) values(?,?,?,?,'VND',?,?)",
            UUID.randomUUID(), facility, service, new BigDecimal("9007199254740993"), java.sql.Timestamp.from(Instant.now().minusSeconds(86400)), manager);
        var large = ok(request(cashierSession, post(url("/encounters/" + encounter + "/invoice")).header("Idempotency-Key", "p6-large-price"), null), 200);
        assertThat(large.get("total").isString()).isTrue(); assertThat(large.get("total").asText()).isEqualTo("9007199254740993");
        assertThat(ok(request(cashierSession, post(url("/invoices/search")), Map.of("q", large.get("code").asText())), 200)
            .get("items").get(0).get("total").asText()).isEqualTo("9007199254740993");
        var historical = ok(request(managerSession, get(url("/service-prices")).param("serviceId", service.toString()), null), 200).get(0);
        assertThat(historical.get("amount").isString()).isTrue();
        assertThat(historical.get("amount").asText()).isEqualTo("9007199254740993");
        var ended = ok(request(managerSession, post(url("/service-prices/" + id(historical) + "/end")),
            Map.of("effectiveTo", Instant.now().plusSeconds(86400).toString())), 200);
        assertThat(ended.get("amount").asText()).isEqualTo("9007199254740993");
        // Historical policy data can exceed the current public15digit entry limit.
        jdbc.update("insert into medora.clinic_policy(facility_id,auto_refund_limit) values(?,?) on conflict(facility_id) do update set auto_refund_limit=excluded.auto_refund_limit",
            facility, new BigDecimal("9007199254740993"));
        var policy = ok(request(managerSession, get(url("/clinic-policy")), null), 200);
        assertThat(policy.get("autoRefundLimit").isString()).isTrue();
        assertThat(policy.get("autoRefundLimit").asText()).isEqualTo("9007199254740993");
        UUID overflow = completedEncounter(false);
        UUID overflowService = jdbc.queryForObject("select consultation_service_id from medora.encounter where id=?", UUID.class, overflow);
        jdbc.update("insert into medora.service_price(id,facility_id,service_id,amount,currency,effective_from,created_by) values(?,?,?,?,'VND',?,?)",
            UUID.randomUUID(), facility, overflowService, new BigDecimal("999999999999999999"), java.sql.Timestamp.from(Instant.now().minusSeconds(86400)), manager);
        // Historical completed/reviewed order fixture, not a claim of running a technician workflow here.
        jdbc.update("""
            insert into medora.procedure_order(id,facility_id,encounter_id,service_id,service_name,reason,priority,preparation,required,kind,
                status,result,completed_at,completed_by,reviewed_at,reviewed_by)
            values(?,?,?,?,'Synthetic historical service','Synthetic','ROUTINE','Synthetic',false,'PROCEDURE',
                'COMPLETED','Synthetic historical result',?,?,?,?)
            """, UUID.randomUUID(), facility, overflow, overflowService, java.sql.Timestamp.from(Instant.now().minusSeconds(60)), doctor,
                java.sql.Timestamp.from(Instant.now().minusSeconds(30)), doctor);
        var rejected = ok(request(cashierSession, post(url("/encounters/" + overflow + "/invoice")).header("Idempotency-Key", "p6-overflow-total"), null), 422);
        assertThat(rejected.get("error").asText()).isEqualTo("INVOICE_TOTAL_OUT_OF_RANGE");
        assertThat(jdbc.queryForObject("select count(*) from medora.invoice where encounter_id=?", Integer.class, overflow)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from medora.request_result where facility_id=? and request_key='p6-overflow-total'", Integer.class, facility)).isZero();
    }

    @Test void pageCountAndItemsShareTheSnapshotWhileAnotherInvoiceCommits() throws Exception {
        invoice(false);
        var counted = new CountDownLatch(1); var release = new CountDownLatch(1);
        var intercepted = new java.util.concurrent.atomic.AtomicBoolean();
        org.mockito.Mockito.doAnswer(call -> {
            Object result = call.callRealMethod();
            String sql = call.getArgument(0);
            if (sql.startsWith("select count(*)") && sql.contains("medora.invoice_display") && intercepted.compareAndSet(false, true)) {
                counted.countDown(); assertThat(release.await(20, TimeUnit.SECONDS)).isTrue();
            }
            return result;
        }).when(store).one(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(Object[].class));
        var pool = Executors.newSingleThreadExecutor();
        try {
            var search = pool.submit(() -> request(financeSession, post(url("/invoices/search")), Map.of()));
            assertThat(counted.await(10, TimeUnit.SECONDS)).isTrue();
            invoice(false); release.countDown();
            var snapshot = ok(search.get(30, TimeUnit.SECONDS), 200);
            assertThat(snapshot.get("totalElements").asInt()).isEqualTo(1); assertThat(snapshot.get("items").size()).isEqualTo(1);
        } finally { release.countDown(); pool.shutdownNow(); org.mockito.Mockito.reset(store); }
        assertThat(ok(request(financeSession, post(url("/invoices/search")), Map.of()), 200).get("totalElements").asInt()).isEqualTo(2);
    }
}
