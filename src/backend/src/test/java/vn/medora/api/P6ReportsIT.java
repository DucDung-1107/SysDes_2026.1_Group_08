package vn.medora.api;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import vn.medora.api.governance.ReportService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** Actual report endpoints and PostgreSQL ledger; the generation fault is explicitly injected. */
class P6ReportsIT extends IntegrationSupport {
    @MockitoSpyBean ReportService reports;
    MockHttpSession managerSession, cashierSession, financeSession;
    final Instant from = Instant.now().minusSeconds(3600), to = Instant.now().plusSeconds(3600);

    @BeforeEach void reportStaff() throws Exception {
        account("manager", "CLINIC_MANAGER"); account("cashier", "CASHIER"); account("finance", "FINANCE");
        managerSession = login("manager." + suffix); cashierSession = login("cashier." + suffix);
        financeSession = login("finance." + suffix);
    }

    MockHttpServletResponse csv(MockHttpSession session, String kind, Instant start, Instant end, String extra) throws Exception {
        return mvc.perform(get(url("/reports/" + kind + ".csv")).session(session)
            .header("X-Medora-Actor", ((vn.medora.api.identity.AccountPrincipal)
                ((org.springframework.security.core.context.SecurityContext) session.getAttribute("SPRING_SECURITY_CONTEXT"))
                    .getAuthentication().getPrincipal()).getAccountId())
            .header("X-Medora-Facility", facility).param("from", start.toString()).param("to", end.toString())
            .param("page", extra).param("size", "100")).andReturn().getResponse();
    }

    void intact(MockHttpServletResponse response, int rows) throws Exception {
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentType()).startsWith("text/csv");
        assertThat(response.getHeader("Content-Disposition")).contains("attachment;");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(response.getHeader("X-Export-Rows")).isEqualTo(Integer.toString(rows));
        assertThat(response.getHeader("X-Export-SHA256")).isEqualTo(HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(response.getContentAsByteArray())));
        assertThat(response.getContentAsString(StandardCharsets.UTF_8)).endsWith("\r\n");
    }

    @Test void operationsAssignedScopeAndExactCashLedgerProduceNamedIntactExports() throws Exception {
        var resources = resources();
        ok(request(managerSession, post(url("/service-prices")), Map.of("serviceId", resources.service(),
            "amount", 100000, "currency", "VND", "effectiveFrom", from.minusSeconds(86400).toString())), 200);
        UUID encounter = walkIn(patient("Synthetic report patient"));
        var started = start(encounter);
        String visit = "/encounters/" + encounter;
        ok(request(doctorSession, put(url(visit + "/consultation-service")),
            Map.of("serviceId", resources.service(), "version", started.get("version").asLong())), 200);
        ok(request(doctorSession, post(url(visit + "/diagnoses")), Map.of("code", "DEMO-001", "symptoms", "Synthetic")), 201);
        var note = ok(request(doctorSession, post(url(visit + "/notes")),
            Map.of("subjective", "Synthetic", "objective", "Synthetic", "assessment", "Synthetic", "plan", "Synthetic")), 201);
        ok(request(doctorSession, post(url(visit + "/notes/" + id(note) + "/sign")), Map.of("version", 0)), 200);
        ok(request(nurseSession, post(url(visit + "/vitals")),
            Map.of("pulseBpm", 80, "measuredAt", Instant.now().minusSeconds(1).toString(), "verified", true)), 201);
        var current = ok(request(doctorSession, get(url(visit)), null), 200);
        var awaiting = ok(request(doctorSession, post(url(visit + "/submit-for-closure")), Map.of("version", current.get("version").asLong())), 200);
        ok(request(doctorSession, post(url(visit + "/complete")), Map.of("version", awaiting.get("version").asLong(),
            "summary", "Synthetic", "instructions", "Synthetic", "followUp", "Synthetic")), 200);
        var invoice = ok(request(cashierSession, post(url(visit + "/invoice")).header("Idempotency-Key", "report-invoice-key"), null), 200);
        var draftCsv=csv(managerSession,"invoices",from,to,"0"); intact(draftCsv,1);
        assertThat(draftCsv.getContentAsString()).contains(id(invoice).toString()).contains("\"DRAFT\"");
        ok(request(financeSession,post(url("/invoices/"+id(invoice)+"/discount")),
            Map.of("version",0,"amount",10000,"reason","Synthetic report discount")),200);
        ok(request(cashierSession, post(url("/invoices/" + id(invoice) + "/issue")), Map.of("version", 1)), 200);
        var payment = ok(request(cashierSession, post(url("/invoices/" + id(invoice) + "/payments"))
            .header("Idempotency-Key", "report-payment-key"),
            Map.of("amount", 1000, "currency", "VND", "method", "CASH", "receivedVerified", true)), 200);
        var policy = ok(request(managerSession, get(url("/clinic-policy")), null), 200);
        ok(request(managerSession, put(url("/clinic-policy")), Map.of("version", policy.get("version").asLong(),
            "autoRefundLimit", 1000, "dischargeApprovalRequired", false)), 200);
        ok(request(financeSession, post(url("/refunds")).header("Idempotency-Key", "report-refund-key"),
            Map.of("paymentId", id(payment), "amount", 300, "reason", "Synthetic report refund")), 200);
        var currentPolicy=ok(request(managerSession,get(url("/clinic-policy")),null),200);
        ok(request(managerSession,put(url("/clinic-policy")),Map.of("version",currentPolicy.get("version").asLong(),
            "autoRefundLimit",0,"dischargeApprovalRequired",false)),200);
        var pending=ok(request(financeSession,post(url("/refunds")).header("Idempotency-Key","report-pending-refund"),
            Map.of("paymentId",id(payment),"amount",200,"reason","Synthetic pending refund")),200);
        assertThat(pending.get("status").asText()).isEqualTo("PENDING_APPROVAL");
        walkIn(patient("Synthetic waiting report patient"));

        var report = ok(request(managerSession, get(url("/reports/revenue")).param("from", from.toString()).param("to", to.toString()), null), 200);
        assertThat(report.get("paymentsReceived").isString()).isTrue();
        assertThat(report.get("paymentsReceived").asText()).isEqualTo("1000");
        assertThat(report.get("refundsCompleted").asText()).isEqualTo("300");
        assertThat(report.get("netCash").asText()).isEqualTo("700");
        for (var session : List.of(managerSession, doctorSession, nurseSession, otherDoctorSession)) {
            var operations = ok(request(session, get(url("/reports/operations")).param("from", from.toString()).param("to", to.toString()), null), 200);
            assertThat(operations.get("encounters").asInt()).isEqualTo(session == otherDoctorSession ? 0 : 2);
            assertThat(operations.get("completed").asInt()).isEqualTo(session == otherDoctorSession ? 0 : 1);
            assertThat(operations.get("waiting").asInt()).isEqualTo(session == otherDoctorSession ? 0 : 1);
            assertThat(operations.get("awaitingService").asInt()).isZero();
            assertThat(operations.get("scope").asText()).isEqualTo(session == managerSession ? "FACILITY" : "ASSIGNED_ENCOUNTERS");
        }
        var revenueCsv = csv(managerSession, "revenue", from, to, "0"); intact(revenueCsv, 1);
        assertThat(revenueCsv.getContentAsString()).contains("\"1000\",\"300\",\"700\"");
        var invoicesCsv = csv(managerSession, "invoices", from, to, "0"); intact(invoicesCsv, 1);
        assertThat(invoicesCsv.getContentAsString()).startsWith("id,code,status,currency,total,netPaid\r\n")
            .contains(id(invoice).toString()).contains("HD-").contains("\"PARTIALLY_PAID\"").contains("\"90000\",\"700\"");
        assertThat(ok(request(cashierSession,get(url("/reports/revenue")).param("from",from.toString()).param("to",to.toString()),null),200)
            .get("netCash").asText()).isEqualTo("700");
        // Half-open interval: payment exactly at from is included, exactly at to excluded.
        Instant recorded = jdbc.queryForObject("select recorded_at from medora.payment where id=?", java.sql.Timestamp.class, id(payment)).toInstant();
        assertThat(ok(request(managerSession, get(url("/reports/revenue")).param("from", recorded.toString()).param("to", to.toString()), null), 200)
            .get("paymentsReceived").asText()).isEqualTo("1000");
        assertThat(ok(request(managerSession, get(url("/reports/revenue")).param("from", from.toString()).param("to", recorded.toString()), null), 200)
            .get("paymentsReceived").asText()).isEqualTo("0");
        Instant refunded=jdbc.queryForObject("select completed_at from medora.refund where payment_id=? and status='COMPLETED'",java.sql.Timestamp.class,id(payment)).toInstant();
        var negative=csv(managerSession,"revenue",refunded,to,"0"); intact(negative,1);
        assertThat(negative.getContentAsString()).contains("\"0\",\"300\",\"-300\"").doesNotContain("'-300");
    }

    @Test void invalidPeriodsPagesAndPermissionsCannotExportOrReadForeignReports() throws Exception {
        for (var session : List.of(receptionistSession, doctorSession)) {
            ok(request(session, get(url("/reports/revenue")).param("from", from.toString()).param("to", to.toString()), null), 403);
        }
        ok(request(receptionistSession, get(url("/reports/operations")).param("from", from.toString()).param("to", to.toString()), null), 403);
        for (String kind : List.of("revenue", "invoices")) assertThat(csv(cashierSession, kind, from, to, "0").getStatus()).isEqualTo(403);
        ok(request(managerSession, get("/api/facilities/" + otherFacility + "/reports/operations")
            .param("from", from.toString()).param("to", to.toString()), null), 403);
        for (Instant end : List.of(from, from.minusSeconds(1), from.plusSeconds(367L * 86400))) {
            ok(request(managerSession, get(url("/reports/operations")).param("from", from.toString()).param("to", end.toString()), null), 422);
            assertThat(csv(managerSession, "revenue", from, end, "0").getStatus()).isEqualTo(422);
        }
        ok(request(managerSession,get(url("/reports/operations")).param("from","+300000-01-01T00:00:00Z")
            .param("to","+300000-01-02T00:00:00Z"),null),422);
        for (String[] page : List.of(new String[]{"-1", "20"}, new String[]{"0", "0"}, new String[]{"0", "101"})) {
            ok(request(managerSession, get(url("/reports/invoices.csv")).param("from", from.toString()).param("to", to.toString())
                .param("page", page[0]).param("size", page[1]), null), 422);
        }
        assertThat(csv(managerSession,"invoices",from,to,"10001").getStatus()).isEqualTo(422);
        assertThat(csv(managerSession,"invoices",from,to,"10000").getStatus()).isEqualTo(200);
        assertThat(csv(managerSession,"revenue",from,from.plusSeconds(366L*86400),"0").getStatus()).isEqualTo(200);
        assertThat(csv(managerSession,"revenue",from,from.plusSeconds(366L*86400+1),"0").getStatus()).isEqualTo(422);
    }

    @Test void emptyPeriodIsAnHonestZeroReportAndHeaderOnlyInvoicePage() throws Exception {
        var report = ok(request(managerSession, get(url("/reports/revenue")).param("from", from.toString()).param("to", to.toString()), null), 200);
        assertThat(report.get("netCash").asText()).isEqualTo("0");
        var empty = csv(managerSession, "invoices", from, to, "0"); intact(empty, 0);
        assertThat(empty.getContentAsString()).isEqualTo("id,code,status,currency,total,netPaid\r\n");
    }

    @Test void injectedCsvGenerationFailureRollsBackExportAuditAndReturnsNoAttachment() throws Exception {
        doThrow(new IllegalStateException("Synthetic CSV generation failure")).when(reports).csv(anyList(), anyList());
        for(String kind:List.of("revenue","invoices")) {
            String action=kind.equals("revenue")?"REVENUE_REPORT_EXPORTED":"INVOICE_REPORT_EXPORTED";
            Long before=jdbc.queryForObject("select count(*) from medora.audit_event where facility_id=? and action=?",Long.class,facility,action);
            var failed=csv(managerSession,kind,from,to,"0");
            assertThat(failed.getStatus()).isEqualTo(500);
            assertThat(failed.getHeader("Content-Disposition")).isNull();
            assertThat(failed.getContentType()).contains("json");
            assertThat(jdbc.queryForObject("select count(*) from medora.audit_event where facility_id=? and action=?",Long.class,facility,action)).isEqualTo(before);
        }
    }
}
