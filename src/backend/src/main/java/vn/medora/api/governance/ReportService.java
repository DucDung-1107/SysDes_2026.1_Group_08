package vn.medora.api.governance;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import vn.medora.api.common.*;
import java.time.Instant;
import java.util.*;

@Service @Transactional
public class ReportService {
    public record CsvReport(String body, int rows) { }
    private final Store db; private final ClinicAccess access; private final AuditService audit;
    public ReportService(Store db,ClinicAccess access,AuditService audit) { this.db=db; this.access=access; this.audit=audit; }
    public Map<String,Object> operations(UUID facility,Instant from,Instant to) {
        UUID actor=access.require(facility,"report.read"); GovernanceService.range(from,to);
        boolean unrestricted=access.permits(facility,"invoice.read");
        var result=db.one("""
            select count(*) as encounters,count(*) filter(where status='COMPLETED') as completed,
                count(*) filter(where status='WAITING') as waiting,count(*) filter(where status='AWAITING_SERVICE') as awaiting_service
            from medora.encounter where facility_id=? and created_at>=? and created_at<? and (? or doctor_id=? or nurse_id=?)
            """,facility,from,to,unrestricted,actor,actor);
        audit.record(actor,facility,"OPERATIONS_REPORT_READ","FACILITY",facility);
        var view=new LinkedHashMap<>(result); view.put("from",from); view.put("to",to); view.put("scope",unrestricted?"FACILITY":"ASSIGNED_ENCOUNTERS"); return view;
    }
    public Map<String,Object> revenue(UUID facility,Instant from,Instant to,boolean export) {
        UUID actor=access.require(facility,export?"report.export":"report.read"); access.require(facility,"invoice.read"); GovernanceService.range(from,to);
        var result=db.one("""
            select coalesce((select sum(amount) from medora.payment where facility_id=? and recorded_at>=? and recorded_at<?),0) as payments_received,
                coalesce((select sum(amount) from medora.refund where facility_id=? and status='COMPLETED' and completed_at>=? and completed_at<?),0) as refunds_completed
            """,facility,from,to,facility,from,to);
        var view=new LinkedHashMap<>(result);
        view.put("netCash",((java.math.BigDecimal)result.get("paymentsReceived")).subtract((java.math.BigDecimal)result.get("refundsCompleted")));
        view.put("currency","VND"); view.put("from",from); view.put("to",to);
        audit.record(actor,facility,export?"REVENUE_REPORT_EXPORTED":"REVENUE_REPORT_READ","FACILITY",facility);
        return exactMoney(view,"paymentsReceived","refundsCompleted","netCash");
    }
    public List<Map<String,Object>> invoices(UUID facility,Instant from,Instant to,int page,int size) {
        UUID actor=access.require(facility,"report.export"); access.require(facility,"invoice.read"); GovernanceService.range(from,to); ApiSupport.page(page,size,"id");
        var result=db.list("""
            select i.id,reference.code,i.status,i.currency,i.subtotal-i.discount as total,
                coalesce((select sum(p.amount) from medora.payment p where p.invoice_id=i.id),0)
                -coalesce((select sum(r.amount) from medora.refund r join medora.payment p on p.id=r.payment_id where p.invoice_id=i.id and r.status='COMPLETED'),0) as net_paid
            from medora.invoice i join medora.invoice_reference reference on reference.invoice_id=i.id and reference.facility_id=i.facility_id
            where i.facility_id=? and i.created_at>=? and i.created_at<? order by i.created_at,i.id limit ? offset ?
            """,facility,from,to,size,(long)page*size);
        audit.record(actor,facility,"INVOICE_REPORT_EXPORTED","FACILITY",facility);
        return result.stream().map(row -> exactMoney(row,"total","netPaid")).toList();
    }

    public CsvReport exportRevenue(UUID facility, Instant from, Instant to) {
        var row = revenue(facility, from, to, true);
        return new CsvReport(csv(List.of(row), List.of("from","to","currency","paymentsReceived","refundsCompleted","netCash")), 1);
    }

    public CsvReport exportInvoices(UUID facility, Instant from, Instant to, int page, int size) {
        var rows = invoices(facility, from, to, page, size);
        return new CsvReport(csv(rows, List.of("id","code","status","currency","total","netPaid")), rows.size());
    }

    private Map<String,Object> exactMoney(Map<String,Object> row, String... keys) {
        var view = new LinkedHashMap<>(row);
        for (String key : keys) {
            view.put(key, ((java.math.BigDecimal) row.get(key)).stripTrailingZeros().toPlainString());
        }
        return view;
    }
    private String cell(Object value, boolean moneyColumn) {
        String text=Objects.toString(value,"");
        // Only canonical integer VND in these export columns is numeric; arbitrary text still needs formula protection.
        boolean numeric = moneyColumn && text.matches("-?(0|[1-9][0-9]*)");
        int first = 0;
        boolean leadingControl = false;
        while (first < text.length()) {
            int point = text.codePointAt(first);
            if (!Character.isWhitespace(point) && !Character.isSpaceChar(point) && !Character.isISOControl(point)
                && Character.getType(point) != Character.FORMAT) break;
            leadingControl |= Character.isISOControl(point);
            first += Character.charCount(point);
        }
        if (!numeric && !text.isEmpty() && (leadingControl
            || first < text.length() && "=+-@".indexOf(text.charAt(first)) >= 0)) text = "'" + text;
        return "\""+text.replace("\"","\"\"")+"\"";
    }
    public String csv(List<Map<String,Object>> rows,List<String> columns) {
        var result=new StringBuilder(String.join(",",columns)).append("\r\n");
        var moneyColumns = Set.of("paymentsReceived","refundsCompleted","netCash","total","netPaid");
        for(var row:rows) {
            result.append(columns.stream().map(key -> cell(row.get(key),moneyColumns.contains(key)))
                .collect(java.util.stream.Collectors.joining(","))).append("\r\n");
        }
        return result.toString();
    }
}
