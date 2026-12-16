package vn.medora.api.finance;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import vn.medora.api.common.*;
import vn.medora.api.identity.AccountDtos.PageView;
import vn.medora.api.identity.PermissionGuard;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.function.UnaryOperator;
import static vn.medora.api.common.ApiSupport.*;
import static vn.medora.api.common.SqlRows.*;
import static vn.medora.api.common.ClinicAccess.*;
import static vn.medora.api.scheduling.SchedulingService.expected;
import static vn.medora.api.finance.FinanceDtos.*;

@Service @Transactional
public class BillingService {
    private static final String INVOICE_DISPLAY = """
        select i.*,visit.code as encounter_code,patient.full_name as patient_name,patient.code as patient_code,
            creator.display_name as created_by_name,issuer.display_name as issued_by_name,
            i.subtotal-i.discount as total,received.amount-refunded.amount as net_paid,
            i.subtotal-i.discount-received.amount+refunded.amount as balance
        from medora.invoice_display i
        join medora.encounter encounter on encounter.id=i.encounter_id and encounter.facility_id=i.facility_id
        join medora.encounter_reference visit on visit.encounter_id=encounter.id and visit.facility_id=i.facility_id
        join medora.patient patient on patient.id=encounter.patient_id and patient.facility_id=i.facility_id
        join medora.user_account creator on creator.id=i.created_by
        left join medora.user_account issuer on issuer.id=i.issued_by
        left join lateral (select coalesce(sum(p.amount),0) as amount from medora.payment p
            where p.invoice_id=i.id and p.facility_id=i.facility_id) received on true
        left join lateral (select coalesce(sum(r.amount),0) as amount from medora.refund r
            join medora.payment p on p.id=r.payment_id and p.facility_id=r.facility_id
            where p.invoice_id=i.id and r.facility_id=i.facility_id and r.status='COMPLETED') refunded on true
        """;
    private static final String PAYMENT_DISPLAY = """
        select p.*,invoice.code as invoice_code,visit.code as encounter_code,
            patient.full_name as patient_name,patient.code as patient_code,recorder.display_name as recorded_by_name,
            reserved.amount as reserved_refund_amount,p.amount-reserved.amount as refundable_amount
        from medora.payment_display p
        join medora.invoice_display invoice on invoice.id=p.invoice_id and invoice.facility_id=p.facility_id
        join medora.encounter encounter on encounter.id=invoice.encounter_id and encounter.facility_id=p.facility_id
        join medora.encounter_reference visit on visit.encounter_id=encounter.id and visit.facility_id=p.facility_id
        join medora.patient patient on patient.id=encounter.patient_id and patient.facility_id=p.facility_id
        join medora.user_account recorder on recorder.id=p.recorded_by
        left join lateral (select coalesce(sum(r.amount),0) as amount from medora.refund r
            where r.payment_id=p.id and r.facility_id=p.facility_id
                and r.status in ('PENDING_APPROVAL','APPROVED','COMPLETED')) reserved on true
        """;
    private static final String REFUND_DISPLAY = """
        select r.*,payment.code as payment_code,payment.invoice_id,invoice.code as invoice_code,
            visit.code as encounter_code,patient.full_name as patient_name,patient.code as patient_code,
            requester.display_name as requested_by_name,decider.display_name as decided_by_name,
            completer.display_name as completed_by_name,payment.amount as payment_amount,
            reserved.amount as reserved_refund_amount,payment.amount-reserved.amount as refundable_amount,
            case when r.status='REJECTED' then 'REJECTED'
                when r.status='PENDING_APPROVAL' then 'NOT_APPROVED'
                when exists(select 1 from medora.refund_event event
                    where event.refund_id=r.id and event.action='POLICY_AUTO_APPROVED') then 'POLICY_AUTO'
                when r.approved_by is not null then 'HUMAN' else 'UNKNOWN_LEGACY' end as approval_method
        from medora.refund_display r
        join medora.payment_display payment on payment.id=r.payment_id and payment.facility_id=r.facility_id
        join medora.invoice_display invoice on invoice.id=payment.invoice_id and invoice.facility_id=r.facility_id
        join medora.encounter encounter on encounter.id=invoice.encounter_id and encounter.facility_id=r.facility_id
        join medora.encounter_reference visit on visit.encounter_id=encounter.id and visit.facility_id=r.facility_id
        join medora.patient patient on patient.id=encounter.patient_id and patient.facility_id=r.facility_id
        join medora.user_account requester on requester.id=r.requested_by
        left join medora.user_account decider on decider.id=r.approved_by
        left join medora.user_account completer on completer.id=r.completed_by
        left join lateral (select coalesce(sum(other.amount),0) as amount from medora.refund other
            where other.payment_id=r.payment_id and other.facility_id=r.facility_id
                and other.status in ('PENDING_APPROVAL','APPROVED','COMPLETED')) reserved on true
        """;
    private static final Set<String> INVOICE_STATES = Set.of("DRAFT", "ISSUED", "PARTIALLY_PAID", "PAID");
    private static final Set<String> REFUND_STATES = Set.of("PENDING_APPROVAL", "APPROVED", "REJECTED", "COMPLETED");
    private final Store db; private final ClinicAccess access; private final AuditService audit; private final RequestDeduplication dedup;
    private final PermissionGuard guard;
    public BillingService(Store db,ClinicAccess access,AuditService audit,RequestDeduplication dedup,PermissionGuard guard) {
        this.db=db; this.access=access; this.audit=audit; this.dedup=dedup; this.guard=guard;
    }
    private record FinanceRights(UUID actor, Set<String> permissions) {
        boolean has(String permission) { return permissions.contains(permission); }
    }
    private FinanceRights rights(UUID facility) { return new FinanceRights(access.actor(), guard.permissions(facility)); }
    private FinanceRights readRights(UUID facility) {
        access.require(facility, "invoice.read");
        return rights(facility);
    }
    // Only finance DTOs use this conversion. Original saved keyed responses are returned untouched.
    private Map<String,Object> moneyStrings(Map<String,Object> row) {
        var result = new LinkedHashMap<>(row);
        result.replaceAll((key, value) -> value instanceof BigDecimal amount ? amount.toPlainString() : value);
        return result;
    }
    private Map<String,Object> invoiceView(Map<String,Object> row, FinanceRights rights) {
        var result = new LinkedHashMap<>(row);
        boolean draft = "DRAFT".equals(row.get("status"));
        result.put("canDiscount", draft && rights.has("invoice.discount"));
        result.put("canIssue", draft && rights.has("invoice.write"));
        result.put("canRecordPayment", rights.has("payment.write")
            && Set.of("ISSUED", "PARTIALLY_PAID").contains(row.get("status")) && money(row, "balance").signum() > 0);
        return moneyStrings(result);
    }
    private Map<String,Object> paymentView(Map<String,Object> row, FinanceRights rights) {
        var result = new LinkedHashMap<>(row);
        result.put("canRequestRefund", rights.has("refund.request") && money(row, "refundableAmount").signum() > 0);
        return moneyStrings(result);
    }
    private Map<String,Object> refundView(Map<String,Object> row, FinanceRights rights) {
        var result = new LinkedHashMap<>(row);
        boolean separateApproval = row.get("approvedBy") != null && !row.get("approvedBy").equals(row.get("requestedBy"));
        result.put("canApprove", rights.has("refund.approve") && "PENDING_APPROVAL".equals(row.get("status"))
            && !rights.actor().equals(row.get("requestedBy")));
        result.put("canExecute", rights.has("refund.request") && "APPROVED".equals(row.get("status")) && separateApproval);
        return moneyStrings(result);
    }
    private String query(String value) {
        if (value != null && value.indexOf(0) >= 0) throw bad("INVALID_INPUT");
        return like(SearchTerms.prepare(value, 160));
    }
    private String filter(String value, Set<String> allowed) {
        String selected = optional(value);
        if (selected != null && !allowed.contains(selected)) throw bad("INVALID_INPUT");
        return selected;
    }
    private boolean reasonPadding(int point) {
        return Character.isWhitespace(point) || Character.isSpaceChar(point)
            || Character.isISOControl(point) || Character.getType(point) == Character.FORMAT;
    }
    private String financialReason(String value) {
        reason(value);
        if (value.indexOf(0) >= 0) throw bad("INVALID_FINANCIAL_REASON");
        int start = 0, end = value.length();
        while (start < end && reasonPadding(value.codePointAt(start))) {
            start += Character.charCount(value.codePointAt(start));
        }
        while (end > start && reasonPadding(value.codePointBefore(end))) {
            end -= Character.charCount(value.codePointBefore(end));
        }
        if (start == end) throw bad("INVALID_FINANCIAL_REASON");
        return value.substring(start, end);
    }
    private PageView<Map<String,Object>> pageRows(String select, String predicate, List<Object> arguments,
        int page, int size, String order, UnaryOperator<Map<String,Object>> view) {
        page(page, size, "id");
        long total = number(db.one("select count(*) as total from (" + select + predicate + ") scoped", arguments.toArray()), "total");
        var paged = new ArrayList<>(arguments);
        Collections.addAll(paged, size, (long)page * size);
        var items = db.list(select + predicate + order + " limit ? offset ?", paged.toArray()).stream().map(view).toList();
        return new PageView<>(items, page, size, total);
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public PageView<Map<String,Object>> searchInvoices(UUID facility, InvoiceSearch input) {
        var rights = readRights(facility);
        String term = query(input.q()), status = filter(input.status(), INVOICE_STATES);
        String predicate = """
            where i.facility_id=? and (?::text is null or i.status=?)
                and (lower(i.code) like ? escape '!' or lower(visit.code) like ? escape '!'
                    or patient.normalized_name like ? escape '!')
            """;
        var args = new ArrayList<Object>();
        Collections.addAll(args, facility, status, status, term, term, term);
        var result = pageRows(INVOICE_DISPLAY, predicate, args, input.page() == null ? 0 : input.page(),
            input.size() == null ? 20 : input.size(), " order by i.created_at desc,i.id", row -> invoiceView(row, rights));
        audit.record(rights.actor(), facility, "INVOICES_SEARCH", "FACILITY", facility);
        return result;
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public PageView<Map<String,Object>> searchPayments(UUID facility, PaymentSearch input) {
        var rights = readRights(facility);
        String term = query(input.q()), method = filter(input.method(), Set.of("CASH", "BANK_TRANSFER"));
        String predicate = """
            where p.facility_id=? and (?::text is null or p.method=?)
                and (lower(p.code) like ? escape '!' or lower(p.receipt_number) like ? escape '!'
                    or lower(invoice.code) like ? escape '!' or lower(visit.code) like ? escape '!'
                    or patient.normalized_name like ? escape '!')
            """;
        var args = new ArrayList<Object>();
        Collections.addAll(args, facility, method, method, term, term, term, term, term);
        var result = pageRows(PAYMENT_DISPLAY, predicate, args, input.page() == null ? 0 : input.page(),
            input.size() == null ? 20 : input.size(), " order by p.recorded_at desc,p.id", row -> paymentView(row, rights));
        audit.record(rights.actor(), facility, "PAYMENTS_SEARCH", "FACILITY", facility);
        return result;
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public PageView<Map<String,Object>> searchRefunds(UUID facility, RefundSearch input) {
        var rights = readRights(facility);
        String term = query(input.q()), status = filter(input.status(), REFUND_STATES);
        String predicate = """
            where r.facility_id=? and (?::text is null or r.status=?)
                and (lower(r.code) like ? escape '!' or lower(payment.code) like ? escape '!'
                    or lower(invoice.code) like ? escape '!' or patient.normalized_name like ? escape '!')
            """;
        var args = new ArrayList<Object>();
        Collections.addAll(args, facility, status, status, term, term, term, term);
        var result = pageRows(REFUND_DISPLAY, predicate, args, input.page() == null ? 0 : input.page(),
            input.size() == null ? 20 : input.size(), " order by r.requested_at desc,r.id", row -> refundView(row, rights));
        audit.record(rights.actor(), facility, "REFUNDS_SEARCH", "FACILITY", facility);
        return result;
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public PageView<Map<String,Object>> invoiceContexts(UUID facility, InvoiceContextSearch input) {
        var rights = readRights(facility);
        if (!rights.has("invoice.write")) throw new AccessDeniedException("FORBIDDEN");
        String term = query(input.q());
        String select = """
            select encounter.id,visit.code,patient.full_name as patient_name,patient.code as patient_code,encounter.status
            from medora.encounter encounter
            join medora.encounter_reference visit on visit.encounter_id=encounter.id and visit.facility_id=encounter.facility_id
            join medora.patient patient on patient.id=encounter.patient_id and patient.facility_id=encounter.facility_id
            """;
        String predicate = """
            where encounter.facility_id=? and encounter.status='COMPLETED'
                and not exists(select 1 from medora.invoice i where i.encounter_id=encounter.id)
                and (lower(visit.code) like ? escape '!' or patient.normalized_name like ? escape '!')
            """;
        var args = new ArrayList<Object>();
        Collections.addAll(args, facility, term, term);
        var result = pageRows(select, predicate, args, input.page() == null ? 0 : input.page(),
            input.size() == null ? 20 : input.size(), " order by encounter.created_at desc,encounter.id", row -> row);
        audit.record(rights.actor(), facility, "INVOICE_CONTEXTS_SEARCH", "FACILITY", facility);
        return result;
    }
    public Map<String,Object> invoiceContext(UUID facility, UUID encounter) {
        var rights=readRights(facility);
        if(!rights.has("invoice.write")) throw new AccessDeniedException("FORBIDDEN");
        var row=db.one("""
            select encounter.id,visit.code,patient.full_name as patient_name,patient.code as patient_code,encounter.status
            from medora.encounter encounter
            join medora.encounter_reference visit on visit.encounter_id=encounter.id and visit.facility_id=encounter.facility_id
            join medora.patient patient on patient.id=encounter.patient_id and patient.facility_id=encounter.facility_id
            where encounter.id=? and encounter.facility_id=? and encounter.status='COMPLETED'
            """,encounter,facility);
        audit.record(rights.actor(),facility,"INVOICE_CONTEXT_READ","ENCOUNTER",encounter);
        return row;
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public PageView<Map<String,Object>> invoiceItems(UUID facility, UUID id, int page, int size) {
        var rights = readRights(facility);
        invoiceRead(facility, id);
        var result = pageRows("select item.* from medora.invoice_item item", " where item.invoice_id=?",
            new ArrayList<>(List.of(id)), page, size, " order by item.description,item.id", this::moneyStrings);
        audit.record(rights.actor(), facility, "INVOICE_ITEMS_READ", "INVOICE", id);
        return result;
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public PageView<Map<String,Object>> invoicePayments(UUID facility, UUID id, int page, int size) {
        var rights = readRights(facility);
        invoiceRead(facility, id);
        var result = pageRows(PAYMENT_DISPLAY, " where p.facility_id=? and p.invoice_id=?",
            new ArrayList<>(List.of(facility, id)), page, size, " order by p.recorded_at desc,p.id", row -> paymentView(row, rights));
        audit.record(rights.actor(), facility, "INVOICE_PAYMENTS_READ", "INVOICE", id);
        return result;
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public PageView<Map<String,Object>> invoiceRefunds(UUID facility, UUID id, int page, int size) {
        var rights = readRights(facility);
        invoiceRead(facility, id);
        var result = pageRows(REFUND_DISPLAY, " where r.facility_id=? and payment.invoice_id=?",
            new ArrayList<>(List.of(facility, id)), page, size, " order by r.requested_at desc,r.id", row -> refundView(row, rights));
        audit.record(rights.actor(), facility, "INVOICE_REFUNDS_READ", "INVOICE", id);
        return result;
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public PageView<Map<String,Object>> refundEvents(UUID facility, UUID id, int page, int size) {
        var rights = readRights(facility);
        db.one("select id from medora.refund where id=? and facility_id=?", id, facility);
        String select = """
            select event.*,actor.display_name as actor_name from medora.refund_event event
            join medora.refund refund on refund.id=event.refund_id
            join medora.user_account actor on actor.id=event.actor_id
            """;
        String order = """
             order by event.occurred_at,case event.action when 'REQUESTED' then 0
                when 'POLICY_AUTO_APPROVED' then 1 when 'APPROVE' then 1 when 'REJECT' then 1
                when 'COMPLETED' then 2 else 3 end,event.id
            """;
        var result = pageRows(select, " where refund.facility_id=? and event.refund_id=?",
            new ArrayList<>(List.of(facility, id)), page, size, order, row -> row);
        audit.record(rights.actor(), facility, "REFUND_EVENTS_READ", "REFUND", id);
        return result;
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> getPayment(UUID facility, UUID id) {
        var rights = readRights(facility);
        var row = db.one(PAYMENT_DISPLAY + " where p.id=? and p.facility_id=?", id, facility);
        audit.record(rights.actor(), facility, "PAYMENT_READ", "PAYMENT", id);
        return paymentView(row, rights);
    }
    private BigDecimal money(Map<String,Object> row,String field) { return (BigDecimal)row.get(field); }
    private Map<String,Object> invoice(UUID facility,UUID id) {
        return db.one("select * from medora.invoice where id=? and facility_id=? for update",id,facility);
    }
    private Map<String,Object> invoiceRead(UUID facility,UUID id) {
        return db.one("select * from medora.invoice where id=? and facility_id=?",id,facility);
    }
    private BigDecimal paid(UUID id) {
        return money(db.one("""
            select coalesce((select sum(amount) from medora.payment where invoice_id=?),0)
            -coalesce((select sum(r.amount) from medora.refund r join medora.payment p on p.id=r.payment_id where p.invoice_id=? and r.status='COMPLETED'),0) as net
            """,id,id),"net");
    }
    private Map<String,Object> balance(Map<String,Object> row) {
        var result=new LinkedHashMap<>(row); BigDecimal total=money(row,"subtotal").subtract(money(row,"discount"));
        if (!row.containsKey("code")) {
            result.putAll(db.one("""
                select i.code,e.code as encounter_code from medora.invoice_reference i
                join medora.encounter_reference e on e.encounter_id=? and e.facility_id=i.facility_id
                where i.invoice_id=? and i.facility_id=?
                """, row.get("encounterId"), row.get("id"), row.get("facilityId")));
        }
        BigDecimal net=paid(uuid(row,"id")); result.put("total",total); result.put("netPaid",net); result.put("balance",total.subtract(net)); return moneyStrings(result);
    }
    private void refresh(UUID id) {
        var row=db.one("select * from medora.invoice where id=?",id); BigDecimal net=paid(id),total=money(row,"subtotal").subtract(money(row,"discount"));
        String status=net.signum()==0?"ISSUED":net.compareTo(total)==0?"PAID":"PARTIALLY_PAID";
        db.update("update medora.invoice set status=?,version=version+1 where id=?",status,id);
    }
    private static final String PRICE_DISPLAY = """
        select p.*,s.code as service_code,s.name as service_name
        from medora.service_price p
        join medora.clinic_service s on s.id=p.service_id and s.facility_id=p.facility_id
        """;

    public List<Map<String,Object>> prices(UUID facility,UUID service) {
        access.require(facility,"price.manage");
        return db.list(PRICE_DISPLAY + " where p.facility_id=? and (?::uuid is null or p.service_id=?) order by p.effective_from desc,p.id limit 100",facility,service,service)
            .stream().map(this::moneyStrings).toList();
    }

    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public PageView<Map<String,Object>> searchPrices(UUID facility, PriceSearch r) {
        access.require(facility, "price.manage");
        var args = new ArrayList<Object>();
        Collections.addAll(args, facility, r.serviceId(), r.serviceId());
        return pageRows(PRICE_DISPLAY, " where p.facility_id=? and (?::uuid is null or p.service_id=?)",
            args, r.page() == null ? 0 : r.page(), r.size() == null ? 20 : r.size(),
            " order by p.effective_from desc,p.id", this::moneyStrings);
    }

    @Transactional(readOnly=true)
    public Map<String,Object> getPrice(UUID facility, UUID id) {
        access.require(facility, "price.manage");
        return moneyStrings(db.one(PRICE_DISPLAY + " where p.id=? and p.facility_id=?", id, facility));
    }

    public Map<String,Object> price(UUID facility,PriceInput r) {
        access.require(facility,"price.manage"); access.lock(facility);
        UUID actor=access.requireFresh(facility,"price.manage");
        // PostgreSQL stores microseconds; validate exactly the values we will persist.
        Instant from=r.effectiveFrom().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        Instant to=r.effectiveTo()==null?null:r.effectiveTo().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        db.one("select id from medora.clinic_service where id=? and facility_id=?",r.serviceId(),facility);
        if(to!=null&&!to.isAfter(from)) { throw bad("INVALID_PRICE_PERIOD"); }
        if (db.exists("""
            select exists(select 1 from medora.service_price where facility_id=? and service_id=?
                and tstzrange(effective_from,effective_to,'[)') && tstzrange(?::timestamptz,?::timestamptz,'[)'))
            """, facility, r.serviceId(), from, to)) throw conflict("PRICE_PERIOD_OVERLAP");
        UUID id=UUID.randomUUID(); db.update("insert into medora.service_price(id,facility_id,service_id,amount,currency,effective_from,effective_to,created_by) values(?,?,?,?,?,?,?,?)",
            id,facility,r.serviceId(),r.amount(),r.currency(),from,to,actor);
        audit.record(actor,facility,"SERVICE_PRICE_ADDED","SERVICE_PRICE",id);
        return getPrice(facility, id);
    }
    public Map<String,Object> endPrice(UUID facility,UUID id,PriceEnd r) {
        access.require(facility,"price.manage"); access.lock(facility);
        var row=db.one("select * from medora.service_price where id=? and facility_id=? for update",id,facility);
        UUID actor=access.requireFresh(facility,"price.manage");
        if (row.get("effectiveTo") != null) throw conflict("PRICE_PERIOD_ALREADY_ENDED");
        Instant transactionTime = instant(db.one("select current_timestamp as transaction_time"), "transactionTime");
        Instant to=r.effectiveTo().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        if(!to.isAfter(transactionTime)
            ||!to.isAfter(instant(row,"effectiveFrom"))) { throw bad("PRICE_CAN_ONLY_END_IN_FUTURE"); }
        db.update("update medora.service_price set effective_to=? where id=?",to,id);
        audit.record(actor,facility,"SERVICE_PRICE_PERIOD_ENDED","SERVICE_PRICE",id);
        return getPrice(facility, id);
    }
    public Map<String,Object> create(UUID facility,UUID encounter,String key) {
        UUID actor=access.require(facility,"invoice.write");
        access.require(facility,"invoice.read"); access.lock(facility);
        var fingerprint=Map.of("encounterId",encounter); var old=dedup.previous(facility,actor,"INVOICE_CREATE",key,fingerprint);
        if(old.isPresent()) { return old.get(); }
        var visit=db.one("select * from medora.encounter where id=? and facility_id=? for update",encounter,facility); state(visit,"COMPLETED");
        if(db.exists("select exists(select 1 from medora.invoice where encounter_id=?)",encounter)) { throw conflict("INVOICE_ALREADY_EXISTS"); }
        List<Map<String,Object>> sources=new ArrayList<>(); UUID service=uuid(visit,"consultationServiceId");
        if(visit.get("appointmentId")!=null) {
            service=uuid(db.one("select service_id from medora.appointment where id=? and facility_id=?",
                visit.get("appointmentId"),facility),"serviceId");
        }
        if(service!=null) { sources.add(Map.of("sourceType","CONSULTATION","sourceId",encounter,"serviceId",service,"at",visit.get("createdAt"))); }
        for(var order:db.list("select * from medora.procedure_order where encounter_id=? and facility_id=? and status='COMPLETED'",encounter,facility)) {
            sources.add(Map.of("sourceType","PROCEDURE","sourceId",order.get("id"),"serviceId",order.get("serviceId"),"at",order.get("completedAt")));
        }
        if(sources.isEmpty()) { throw conflict("NO_ELIGIBLE_BILLABLE_ITEMS"); }
        List<Map<String,Object>> lines=new ArrayList<>(); BigDecimal subtotal=BigDecimal.ZERO;
        for(var source:sources) {
            var price=db.optional("""
                select p.*,s.name from medora.service_price p join medora.clinic_service s on s.id=p.service_id
                where p.facility_id=? and p.service_id=? and p.effective_from<=? and (p.effective_to is null or p.effective_to>?)
                """,facility,source.get("serviceId"),source.get("at"),source.get("at")).orElseThrow(()->conflict("EFFECTIVE_PRICE_NOT_CONFIGURED"));
            var line=new LinkedHashMap<>(source); line.put("priceId",price.get("id")); line.put("amount",price.get("amount")); line.put("description",price.get("name"));
            lines.add(line); subtotal=subtotal.add(money(price,"amount"));
        }
        if (subtotal.compareTo(new BigDecimal("999999999999999999")) > 0) throw bad("INVOICE_TOTAL_OUT_OF_RANGE");
        UUID id=UUID.randomUUID(); db.update("insert into medora.invoice(id,facility_id,encounter_id,subtotal,created_by) values(?,?,?,?,?)",id,facility,encounter,subtotal,actor);
        for(var line:lines) {
            db.update("insert into medora.invoice_item(id,invoice_id,service_id,price_id,source_type,source_id,description,unit_price) values(?,?,?,?,?,?,?,?)",
                UUID.randomUUID(),id,line.get("serviceId"),line.get("priceId"),line.get("sourceType"),line.get("sourceId"),line.get("description"),line.get("amount"));
        }
        audit.record(actor,facility,"INVOICE_CREATED","INVOICE",id);
        return dedup.save(facility,actor,"INVOICE_CREATE",key,fingerprint,details(facility,id));
    }
    private Map<String,Object> details(UUID facility,UUID id) {
        return invoiceView(db.one(INVOICE_DISPLAY + " where i.id=? and i.facility_id=?", id, facility), rights(facility));
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> get(UUID facility,UUID id) {
        UUID actor=access.require(facility,"invoice.read"); var result=details(facility,id);
        audit.record(actor,facility,"INVOICE_READ","INVOICE",id); return result;
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public List<Map<String,Object>> list(UUID facility,int page,int size) {
        var rights = readRights(facility);
        page(page,size,"id");
        audit.record(rights.actor(),facility,"INVOICE_LIST_READ","FACILITY",facility);
        return db.list(INVOICE_DISPLAY + " where i.facility_id=? order by i.created_at desc,i.id limit ? offset ?",
            facility,size,(long)page*size).stream().map(row -> invoiceView(row, rights)).toList();
    }
    public Map<String,Object> discount(UUID facility,UUID id,DiscountInput r) {
        UUID actor=access.require(facility,"invoice.discount"); access.require(facility,"invoice.read");
        access.lock(facility); var row=invoice(facility,id); state(row,"DRAFT"); expected(row,r.version());
        if(r.amount().compareTo(money(row,"subtotal"))>=0) { throw bad("DISCOUNT_EXCEEDS_TOTAL"); }
        String reason = financialReason(r.reason());
        db.update("update medora.invoice set discount=?,discount_reason=?,version=version+1 where id=?",r.amount(),reason,id);
        audit.record(actor,facility,"INVOICE_DISCOUNT_APPLIED","INVOICE",id,null,reason); return balance(invoice(facility,id));
    }
    public Map<String,Object> issue(UUID facility,UUID id,Long version) {
        UUID actor=access.require(facility,"invoice.write"); access.require(facility,"invoice.read");
        access.lock(facility); var row=invoice(facility,id); state(row,"DRAFT"); expected(row,version);
        db.update("update medora.invoice set status='ISSUED',issued_by=?,issued_at=current_timestamp,version=version+1 where id=?",actor,id);
        audit.record(actor,facility,"INVOICE_ISSUED","INVOICE",id); return balance(invoice(facility,id));
    }
    public Map<String,Object> payment(UUID facility,UUID id,String key,PaymentInput r) {
        UUID actor=access.require(facility,"payment.write"); access.require(facility,"invoice.read"); access.lock(facility);
        var fingerprint=Map.of("invoiceId",id,"input",r); var old=dedup.previous(facility,actor,"PAYMENT",key,fingerprint); if(old.isPresent()) { return old.get(); }
        var row=invoice(facility,id); state(row,"ISSUED","PARTIALLY_PAID");
        if(!Boolean.TRUE.equals(r.receivedVerified())) { throw bad("PAYMENT_RECEIPT_REQUIRES_VERIFICATION"); }
        BigDecimal balance=money(row,"subtotal").subtract(money(row,"discount")).subtract(paid(id));
        if(r.amount().compareTo(balance)>0) { throw conflict("PAYMENT_EXCEEDS_BALANCE"); }
        UUID payment=UUID.randomUUID(); db.update("insert into medora.payment(id,facility_id,invoice_id,amount,currency,method,receipt_number,recorded_by) values(?,?,?,?,?,?,?,?)",
            payment,facility,id,r.amount(),r.currency(),r.method(),"RCPT-"+payment,actor);
        refresh(id); audit.record(actor,facility,"PAYMENT_RECORDED","PAYMENT",payment,id,null);
        var result=new LinkedHashMap<>(paymentDisplay(facility,payment)); result.put("invoice",balance(invoice(facility,id)));
        return dedup.save(facility,actor,"PAYMENT",key,fingerprint,result);
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> receipt(UUID facility,UUID id) {
        UUID actor=access.require(facility,"invoice.read"); var payment=paymentDisplay(facility,id);
        audit.record(actor,facility,"RECEIPT_EXPORTED","PAYMENT",id); return payment;
    }

    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public Map<String, Object> paymentStatus(UUID facility, UUID invoiceId, String key) {
        UUID actor = access.require(facility, "payment.write");
        access.require(facility, "invoice.read");
        db.one("select id from medora.invoice where id=? and facility_id=?", invoiceId, facility);
        var saved = dedup.completed(facility, actor, "PAYMENT", key);
        audit.record(actor, facility, "PAYMENT_STATUS_READ", "INVOICE", invoiceId);
        if (saved.isEmpty()) { return Map.of("status", "UNKNOWN"); }
        if (!invoiceId.toString().equals(Objects.toString(saved.get().get("invoiceId"), ""))) { throw missing(); }
        return Map.of("status", "RECORDED", "result", saved.get());
    }

    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public Map<String, Object> invoiceCreationStatus(UUID facility, UUID encounterId, String key) {
        UUID actor = access.require(facility, "invoice.write");
        access.require(facility, "invoice.read");
        db.one("select id from medora.encounter where id=? and facility_id=?", encounterId, facility);
        var saved = dedup.completed(facility, actor, "INVOICE_CREATE", key);
        audit.record(actor, facility, "INVOICE_CREATION_STATUS_READ", "ENCOUNTER", encounterId);
        if (saved.isEmpty()) { return Map.of("status", "UNKNOWN"); }
        if (!encounterId.toString().equals(Objects.toString(saved.get().get("encounterId"), ""))) { throw missing(); }
        return Map.of("status", "RECORDED", "result", saved.get());
    }
    private Map<String,Object> recordedIntent(UUID facility, UUID actor, String kind, String key,
        String resultField, UUID resource, String targetType) {
        var saved = dedup.completed(facility, actor, kind, key);
        audit.record(actor, facility, kind + "_STATUS_READ", targetType, resource);
        if (saved.isEmpty()) return Map.of("status", "UNKNOWN");
        if (!resource.toString().equals(Objects.toString(saved.get().get(resultField), ""))) throw missing();
        return Map.of("status", "RECORDED", "result", saved.get());
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> refundRequestStatus(UUID facility, UUID payment, String key) {
        UUID actor = access.require(facility, "refund.request");
        access.require(facility, "invoice.read");
        paymentForRefund(facility, payment);
        return recordedIntent(facility, actor, "REFUND_REQUEST", key, "paymentId", payment, "PAYMENT");
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> refundDecisionStatus(UUID facility, UUID refund, String key, boolean execution) {
        UUID actor = access.require(facility, execution ? "refund.request" : "refund.approve");
        access.require(facility, "invoice.read");
        db.one("select id from medora.refund where id=? and facility_id=?", refund, facility);
        return recordedIntent(facility, actor, execution ? "REFUND_EXECUTE" : "REFUND_APPROVE", key, "id", refund, "REFUND");
    }
    private Map<String,Object> paymentForRefund(UUID facility,UUID payment) {
        return db.one("select * from medora.payment where id=? and facility_id=?",payment,facility);
    }
    private Map<String,Object> paymentDisplay(UUID facility,UUID payment) {
        return paymentView(db.one(PAYMENT_DISPLAY + " where p.id=? and p.facility_id=?", payment, facility), rights(facility));
    }
    private BigDecimal reservedRefunds(UUID payment) {
        return money(db.one("select coalesce(sum(amount),0) as amount from medora.refund where payment_id=? and status in ('PENDING_APPROVAL','APPROVED','COMPLETED')",payment),"amount");
    }
    public Map<String,Object> requestRefund(UUID facility,String key,RefundInput r) {
        UUID actor=access.require(facility,"refund.request"); access.require(facility,"invoice.read"); access.lock(facility);
        var old=dedup.previous(facility,actor,"REFUND_REQUEST",key,r); if(old.isPresent()) { return old.get(); }
        String reason = financialReason(r.reason());
        var payment=paymentForRefund(facility,r.paymentId()); var invoice=invoice(facility,uuid(payment,"invoiceId"));
        BigDecimal reserved = reservedRefunds(r.paymentId());
        if(r.amount().compareTo(money(payment,"amount").subtract(reserved))>0) { throw conflict("REFUND_EXCEEDS_AVAILABLE_PAYMENT"); }
        var policy=db.optional("select * from medora.clinic_policy where facility_id=?",facility);
        BigDecimal limit=policy.map(p->money(p,"autoRefundLimit")).orElse(BigDecimal.ZERO);
        BigDecimal cumulative = reserved.add(r.amount());
        boolean auto=cumulative.compareTo(limit)<=0; UUID id=UUID.randomUUID();
        db.update("insert into medora.refund(id,facility_id,payment_id,amount,reason,status,requested_by) values(?,?,?,?,?,?,?)",
            id,facility,r.paymentId(),r.amount(),reason,auto?"APPROVED":"PENDING_APPROVAL",actor);
        refundEvent(facility,id,actor,"REQUESTED",reason);
        if(auto) {
            String policyVersion = policy.map(row -> Objects.toString(row.get("version"))).orElse("0");
            refundEvent(facility,id,actor,"POLICY_AUTO_APPROVED","policyVersion=" + policyVersion
                + "; limit=" + limit.toPlainString() + "; cumulative=" + cumulative.toPlainString() + "; currency=VND");
            finish(facility,id,uuid(invoice,"id"),actor);
        }
        var result=refundResult(facility,id,auto); return dedup.save(facility,actor,"REFUND_REQUEST",key,r,result);
    }
    private void finish(UUID facility,UUID id,UUID invoice,UUID actor) {
        db.update("update medora.refund set status='COMPLETED',completed_at=current_timestamp,completed_by=?,version=version+1 where id=?",actor,id);
        refresh(invoice); refundEvent(facility,id,actor,"COMPLETED",null);
    }
    private Map<String,Object> refundResult(UUID facility,UUID id,boolean includeInvoice) {
        var row=db.one(REFUND_DISPLAY + " where r.id=? and r.facility_id=?",id,facility);
        var result=refundView(row, rights(facility));
        if(includeInvoice) { result.put("invoice",details(facility,uuid(row,"invoiceId"))); }
        return result;
    }
    public Map<String,Object> approve(UUID facility,UUID id,String key,ApprovalInput r) {
        UUID actor=access.require(facility,"refund.approve"); access.require(facility,"invoice.read"); access.lock(facility);
        var fingerprint=Map.of("refundId",id,"input",r); var old=dedup.previous(facility,actor,"REFUND_APPROVE",key,fingerprint); if(old.isPresent()) { return old.get(); }
        var row=db.one("select * from medora.refund where id=? and facility_id=? for update",id,facility); state(row,"PENDING_APPROVAL"); expected(row,r.version());
        if(actor.equals(row.get("requestedBy"))) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN,"SELF_APPROVAL_NOT_ALLOWED");
        }
        String reason = financialReason(r.reason());
        db.update("update medora.refund set status=?,approved_by=?,approved_at=current_timestamp,version=version+1 where id=?",
            r.action().equals("APPROVE")?"APPROVED":"REJECTED",actor,id);
        refundEvent(facility,id,actor,r.action(),reason); return dedup.save(facility,actor,"REFUND_APPROVE",key,fingerprint,refundResult(facility,id,false));
    }
    public Map<String,Object> execute(UUID facility,UUID id,String key,Long version) {
        UUID actor=access.require(facility,"refund.request"); access.require(facility,"invoice.read"); access.lock(facility);
        var fingerprint=Map.of("refundId",id,"version",version); var old=dedup.previous(facility,actor,"REFUND_EXECUTE",key,fingerprint); if(old.isPresent()) { return old.get(); }
        var row=db.one("select * from medora.refund where id=? and facility_id=? for update",id,facility); state(row,"APPROVED"); expected(row,version);
        if(row.get("approvedBy")==null || row.get("approvedBy").equals(row.get("requestedBy"))) { throw conflict("SEPARATE_APPROVAL_REQUIRED"); }
        var payment=paymentForRefund(facility,uuid(row,"paymentId")); var invoice=invoice(facility,uuid(payment,"invoiceId"));
        if(reservedRefunds(uuid(row,"paymentId")).compareTo(money(payment,"amount"))>0) { throw conflict("REFUND_EXCEEDS_AVAILABLE_PAYMENT"); }
        finish(facility,id,uuid(invoice,"id"),actor);
        return dedup.save(facility,actor,"REFUND_EXECUTE",key,fingerprint,refundResult(facility,id,true));
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> refund(UUID facility,UUID id) {
        UUID actor=access.require(facility,"invoice.read"); var row=refundResult(facility,id,true);
        audit.record(actor,facility,"REFUND_READ","REFUND",id);
        return row;
    }
    private void refundEvent(UUID facility,UUID id,UUID actor,String action,String reason) {
        db.update("insert into medora.refund_event(id,refund_id,actor_id,action,reason) values(?,?,?,?,?)",UUID.randomUUID(),id,actor,action,reason);
        audit.record(actor,facility,"REFUND_"+action,"REFUND",id);
    }
}
