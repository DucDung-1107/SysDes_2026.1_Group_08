package vn.medora.api.governance;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import vn.medora.api.common.*;
import java.time.Instant;
import java.util.*;
import static vn.medora.api.common.ApiSupport.*;
import static vn.medora.api.common.SqlRows.*;
import static vn.medora.api.governance.GovernanceDtos.*;

/** Read-only audit capabilities; read events are appended through AuditService. */
@Service
@Transactional(isolation=Isolation.REPEATABLE_READ)
public class AuditQueryService {
    private static final String EVENTS = """
        (select 'APPLICATION' as event_source,id as event_id,facility_id,actor_id,action,
            target_type,target_id,related_id,detail,occurred_at from medora.audit_event
        union all
        select 'IDENTITY',id,facility_id,actor_account_id,action,'USER',target_account_id,
            null,detail,occurred_at from medora.identity_audit_event) a
        """;
    private static final String DISPLAY = """
        -- Free-form ledger detail stays in the authorized domain workflow, not the audit-only projection.
        select a.event_source||':'||a.event_id::text as id,a.event_source,a.event_id,
            a.facility_id,a.actor_id,a.action,a.target_type,a.target_id,a.related_id,null::text as detail,a.occurred_at,
            actor.display_name as actor_name,actor.username as actor_code,
            coalesce(patient.code,appointment.code,visit.code,rx.code,orders.code,invoice.code,
                payment.code,refund.code,staff.username,clinic.code,room.code,service.code,
                medication.code,rule_medication.code,price_service.code,template.code,
                attachment_visit.code,discharge_visit.code,merge_patient.code,notice_appointment.code) as target_code,
            coalesce(patient.full_name,staff.display_name,clinic.name,room.name,service.name,
                medication.name,rule_medication.name,price_service.name,template.code,
                merge_patient.full_name,a.target_type) as target_name
        from
        """ + EVENTS + """
        join medora.user_account actor on actor.id=a.actor_id
        left join medora.patient patient on a.target_type='PATIENT' and patient.id=a.target_id and patient.facility_id=a.facility_id
        left join medora.appointment appointment on a.target_type='APPOINTMENT' and appointment.id=a.target_id and appointment.facility_id=a.facility_id
        left join medora.encounter_reference visit on a.target_type='ENCOUNTER' and visit.encounter_id=a.target_id and visit.facility_id=a.facility_id
        left join medora.prescription_reference rx on a.target_type='PRESCRIPTION' and rx.prescription_id=a.target_id and rx.facility_id=a.facility_id
        left join medora.procedure_order_reference orders on a.target_type='PROCEDURE_ORDER' and orders.order_id=a.target_id and orders.facility_id=a.facility_id
        left join medora.invoice_reference invoice on a.target_type='INVOICE' and invoice.invoice_id=a.target_id and invoice.facility_id=a.facility_id
        left join medora.payment_reference payment on a.target_type='PAYMENT' and payment.payment_id=a.target_id and payment.facility_id=a.facility_id
        left join medora.refund_reference refund on a.target_type='REFUND' and refund.refund_id=a.target_id and refund.facility_id=a.facility_id
        left join medora.user_account staff on a.target_type='USER' and staff.id=a.target_id
        left join medora.facility clinic on a.target_type='FACILITY' and clinic.id=a.target_id and clinic.id=a.facility_id
        left join medora.room room on a.target_type='ROOM' and room.id=a.target_id and room.facility_id=a.facility_id
        left join medora.clinic_service service on a.target_type='SERVICE' and service.id=a.target_id and service.facility_id=a.facility_id
        left join medora.medication medication on a.target_type='MEDICATION' and medication.id=a.target_id and medication.facility_id=a.facility_id
        left join medora.medication_rule rule on a.target_type='MEDICATION_RULE' and rule.id=a.target_id and rule.facility_id=a.facility_id
        left join medora.medication rule_medication on rule_medication.id=rule.medication_id and rule_medication.facility_id=a.facility_id
        left join medora.service_price price on a.target_type='SERVICE_PRICE' and price.id=a.target_id and price.facility_id=a.facility_id
        left join medora.clinic_service price_service on price_service.id=price.service_id and price_service.facility_id=a.facility_id
        left join medora.notification_template template on a.target_type='NOTIFICATION_TEMPLATE' and template.id=a.target_id and template.facility_id=a.facility_id
        left join medora.attachment attachment on a.target_type='ATTACHMENT' and attachment.id=a.target_id and attachment.facility_id=a.facility_id
        left join medora.encounter_reference attachment_visit on attachment_visit.encounter_id=attachment.encounter_id and attachment_visit.facility_id=a.facility_id
        left join medora.discharge_request discharge on a.target_type='DISCHARGE_REQUEST' and discharge.id=a.target_id and discharge.facility_id=a.facility_id
        left join medora.encounter_reference discharge_visit on discharge_visit.encounter_id=discharge.encounter_id and discharge_visit.facility_id=a.facility_id
        left join medora.merge_request merge_row on a.target_type='MERGE_REQUEST' and merge_row.id=a.target_id and merge_row.facility_id=a.facility_id
        left join medora.patient merge_patient on merge_patient.id=merge_row.source_id and merge_patient.facility_id=a.facility_id
        left join medora.notification notice on a.target_type='NOTIFICATION' and notice.id=a.target_id and notice.facility_id=a.facility_id
        left join medora.appointment notice_appointment on notice_appointment.id=notice.appointment_id and notice_appointment.facility_id=a.facility_id
        """;
    private final Store db;
    private final ClinicAccess access;
    private final AuditService audit;

    public AuditQueryService(Store db, ClinicAccess access, AuditService audit) {
        this.db = db;
        this.access = access;
        this.audit = audit;
    }

    public AuditPage search(UUID facility, AuditSearch input) {
        UUID reader = access.require(facility, "audit.read");
        Instant asOf = upperBound(input.asOf());
        GovernanceService.range(input.from(), input.to());
        String action = optional(input.action());
        if (action != null && !action.matches("[A-Z0-9_]{1,64}")) throw bad("INVALID_AUDIT_ACTION");
        var args = new ArrayList<Object>();
        Collections.addAll(args, facility, input.from(), input.to(), input.actor(), input.actor(),
            input.target(), input.target(), action, action, asOf);
        String predicate = """
            where a.facility_id=? and a.occurred_at>=? and a.occurred_at<?
                and (?::uuid is null or a.actor_id=?) and (?::uuid is null or a.target_id=?)
                and (?::text is null or a.action=?)
                and a.occurred_at<?
            """;
        var result = pageRows("", predicate, args, input.page() == null ? 0 : input.page(), input.size() == null ? 20 : input.size(), asOf);
        audit.record(reader, facility, "AUDIT_LOG_READ", "FACILITY", facility);
        return result;
    }

    public List<Map<String,Object>> legacy(UUID facility, Instant from, Instant to, UUID actor,
        UUID target, String action, int page, int size) {
        return search(facility, new AuditSearch(from, to, actor, target, action, page, size)).items()
            .stream().map(this::legacyId).toList();
    }

    public Map<String,Object> entry(UUID facility, String key) {
        UUID reader = access.require(facility, "audit.read");
        if (!key.matches("(APPLICATION|IDENTITY):[0-9a-fA-F-]{36}")) throw missing();
        String[] parts = key.split(":", 2);
        UUID id;
        try { id = UUID.fromString(parts[1]); } catch (IllegalArgumentException exception) { throw missing(); }
        var row = db.one(DISPLAY + " where a.facility_id=? and a.event_source=? and a.event_id=?", facility, parts[0], id);
        audit.record(reader, facility, "AUDIT_ENTRY_READ", "FACILITY", facility);
        return row;
    }

    public List<Map<String,Object>> references(UUID facility, String kind, AuditReferenceSearch input) {
        UUID reader = access.require(facility, "audit.read");
        String term = like(SearchTerms.prepare(input.q(), 160));
        List<Map<String,Object>> result = switch (kind) {
            case "actors" -> db.list("""
                select distinct u.id,u.display_name as name,u.username as code
                from
                """ + EVENTS + """
                join medora.user_account u on u.id=a.actor_id
                where a.facility_id=? and (
                """ + SearchTerms.foldedColumn("u.display_name") + " like ? escape '!' or lower(u.username) like ? escape '!') order by name,code limit 20", facility, term, term);
            case "targets" -> db.list("""
                select target_id as id,min(target_name) as name,min(target_code) as code,
                    string_agg(distinct target_type,', ' order by target_type) as target_type
                from (
                """ + DISPLAY + " where a.facility_id=?) scoped where "
                + SearchTerms.foldedColumn("scoped.target_name") + " like ? escape '!' or lower(coalesce(target_code,'')) like ? escape '!' group by target_id order by name,code,id limit 20", facility, term, term);
            case "actions" -> db.list("select distinct action as id,action as name,action as code from " + EVENTS
                + " where a.facility_id=? and lower(action) like ? escape '!' order by name limit 20", facility, term);
            case "patients" -> db.list("select p.id,p.full_name as name,p.code from medora.patient p where p.facility_id=? and ("
                + SearchTerms.foldedColumn("p.full_name") + " like ? escape '!' or lower(p.code) like ? escape '!') order by name,code limit 20", facility, term, term);
            default -> throw missing();
        };
        audit.record(reader, facility, "AUDIT_REFERENCE_SEARCH", "FACILITY", facility);
        return result;
    }

    public AuditPage patient(UUID facility, PatientAuditSearch input) {
        UUID reader = access.require(facility, "audit.read");
        Instant asOf = upperBound(input.asOf());
        db.one("select id from medora.patient where id=? and facility_id=?", input.patientId(), facility);
        // UNION also terminates on a corrupt legacy merge cycle, without rewriting history.
        String prefix = """
            with recursive lineage as (
                select id,merged_into_id from medora.patient where id=? and facility_id=?
                union select p.id,p.merged_into_id from medora.patient p join lineage child on child.merged_into_id=p.id where p.facility_id=?),
            patients as (
                select id from lineage
                union select p.id from medora.patient p join patients parent on p.merged_into_id=parent.id where p.facility_id=?),
            appointments as (select id from medora.appointment where patient_id in(select id from patients) and facility_id=?),
            visits as (select id from medora.encounter where patient_id in(select id from patients) and facility_id=?),
            invoices as (select id from medora.invoice where encounter_id in(select id from visits) and facility_id=?),
            payments as (select id from medora.payment where invoice_id in(select id from invoices) and facility_id=?),
            targets as (
                select id from patients union select id from visits union select id from invoices union select id from payments
                union select id from appointments
                union select id from medora.notification where appointment_id in(select id from appointments) and facility_id=?
                union select id from medora.discharge_request where encounter_id in(select id from visits) and facility_id=?
                union select id from medora.merge_request where (source_id in(select id from patients) or target_id in(select id from patients)) and facility_id=?
                union select id from medora.refund where payment_id in(select id from payments) and facility_id=?
                union select id from medora.prescription where encounter_id in(select id from visits) and facility_id=?
                union select id from medora.procedure_order where encounter_id in(select id from visits) and facility_id=?
                union select id from medora.attachment where encounter_id in(select id from visits) and facility_id=?)
            """;
        String predicate = """
            where a.facility_id=? and a.event_source='APPLICATION'
                and exists(select 1 from targets where targets.id=a.target_id or targets.id=a.related_id)
                and a.occurred_at<?
            """;
        var args = new ArrayList<Object>();
        Collections.addAll(args, input.patientId(), facility, facility, facility, facility, facility,
            facility, facility, facility, facility, facility, facility, facility, facility, facility, facility, asOf);
        var result = pageRows(prefix, predicate, args, input.page() == null ? 0 : input.page(), input.size() == null ? 20 : input.size(), asOf);
        audit.record(reader, facility, "PATIENT_AUDIT_READ", "PATIENT", input.patientId());
        return result;
    }

    public List<Map<String,Object>> legacyPatient(UUID facility, UUID patient, int page, int size) {
        return patient(facility, new PatientAuditSearch(patient, page, size)).items().stream().map(this::legacyId).toList();
    }

    private Map<String,Object> legacyId(Map<String,Object> row) {
        var result = new LinkedHashMap<>(row);
        result.put("id", row.get("eventId"));
        return result;
    }

    // A fixed upper bound prevents our own read events shifting subsequent pages. It is not a persisted DB snapshot.
    private Instant upperBound(Instant requested) {
        Instant now = instant(db.one("select current_timestamp as now"), "now");
        return requested == null || requested.isAfter(now) ? now : requested;
    }

    private AuditPage pageRows(String prefix, String predicate, List<Object> arguments, int page, int size, Instant asOf) {
        page(page, size, "id");
        long total = number(db.one(prefix + "select count(*) as total from " + EVENTS + predicate, arguments.toArray()), "total");
        var paged = new ArrayList<>(arguments);
        Collections.addAll(paged, size, (long) page * size);
        var items = db.list(prefix + DISPLAY + predicate + " order by a.occurred_at desc,a.event_source,a.event_id limit ? offset ?", paged.toArray());
        return new AuditPage(items, page, size, total, asOf);
    }
}
