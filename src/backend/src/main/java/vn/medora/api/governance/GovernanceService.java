package vn.medora.api.governance;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import vn.medora.api.common.*;
import vn.medora.api.finance.FinanceDtos.PolicyInput;
import vn.medora.api.identity.AccountDtos.PageView;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.function.UnaryOperator;
import static vn.medora.api.common.ApiSupport.*;
import static vn.medora.api.common.SqlRows.*;
import static vn.medora.api.common.ClinicAccess.*;
import static vn.medora.api.scheduling.SchedulingService.expected;
import static vn.medora.api.governance.GovernanceDtos.*;

@Service @Transactional
public class GovernanceService {
    private static final String MERGE_DISPLAY = """
        select m.id,m.facility_id,m.source_id,m.target_id,m.reason,m.requested_by,m.status,
            m.verification_reason,m.resolved_by,m.resolved_at,m.version,m.created_at,
            source.full_name as source_name,source.code as source_code,
            target.full_name as target_name,target.code as target_code,
            requester.display_name as requested_by_name,requester.username as requested_by_code,
            resolver.display_name as resolved_by_name,resolver.username as resolved_by_code
        from medora.merge_request m
        join medora.patient source on source.id=m.source_id and source.facility_id=m.facility_id
        join medora.patient target on target.id=m.target_id and target.facility_id=m.facility_id
        join medora.user_account requester on requester.id=m.requested_by
        left join medora.user_account resolver on resolver.id=m.resolved_by
        """;
    private static final String DISCHARGE_DISPLAY = """
        select d.id,d.facility_id,d.encounter_id,d.reason,d.requested_by,d.status,
            d.resolved_by,d.resolved_at,d.decision_reason,d.version,d.created_at,d.request_sequence,
            exists(select 1 from medora.current_discharge_request current_request
                where current_request.id=d.id and current_request.facility_id=d.facility_id) as is_current,
            visit.code as encounter_code,patient.id as patient_id,
            patient.full_name as patient_name,patient.code as patient_code,
            requester.display_name as requested_by_name,requester.username as requested_by_code,
            resolver.display_name as resolved_by_name,resolver.username as resolved_by_code
        from medora.discharge_request d
        join medora.encounter encounter on encounter.id=d.encounter_id and encounter.facility_id=d.facility_id
        join medora.encounter_reference visit on visit.encounter_id=encounter.id and visit.facility_id=d.facility_id
        join medora.patient patient on patient.id=encounter.patient_id and patient.facility_id=d.facility_id
        join medora.user_account requester on requester.id=d.requested_by
        left join medora.user_account resolver on resolver.id=d.resolved_by
        """;
    private static final Set<String> MERGE_STATES = Set.of("PENDING", "COMPLETED", "REJECTED");
    private static final Set<String> DISCHARGE_STATES = Set.of("PENDING", "APPROVED", "REJECTED");
    private final Store db; private final ClinicAccess access; private final AuditService audit; private final RequestDeduplication dedup;
    public GovernanceService(Store db,ClinicAccess access,AuditService audit,RequestDeduplication dedup) { this.db=db; this.access=access; this.audit=audit; this.dedup=dedup; }
    private String query(String value) {
        if (value != null && value.indexOf(0) >= 0) throw bad("INVALID_INPUT");
        return like(SearchTerms.prepare(value, 160));
    }
    private String filter(String value, Set<String> allowed) {
        String selected = optional(value);
        if (selected != null && !allowed.contains(selected)) throw bad("INVALID_INPUT");
        return selected;
    }
    private PageView<Map<String,Object>> pageRows(String select, String predicate, List<Object> arguments,
        int page, int size, String order, UnaryOperator<Map<String,Object>> view) {
        page(page, size, "id");
        long total = number(db.one("select count(*) as total from (" + select + predicate + ") scoped", arguments.toArray()), "total");
        var paged = new ArrayList<>(arguments);
        Collections.addAll(paged, size, (long) page * size);
        var items = db.list(select + predicate + order + " limit ? offset ?", paged.toArray()).stream().map(view).toList();
        return new PageView<>(items, page, size, total);
    }
    private UUID requireMergeRead(UUID facility) {
        access.require(facility, "patient.admin.read");
        return access.permits(facility, "merge.execute") ? access.require(facility, "merge.execute") : access.require(facility, "merge.request");
    }
    private UUID requireMerge(UUID facility, String permission) {
        access.require(facility, "patient.admin.read");
        return access.require(facility, permission);
    }
    private boolean reasonPadding(int point) {
        return Character.isWhitespace(point) || Character.isSpaceChar(point)
            || Character.isISOControl(point) || Character.getType(point) == Character.FORMAT;
    }
    private String governanceReason(String value) {
        if (value == null || value.codePoints().anyMatch(point -> point == 0
            || point >= Character.MIN_SURROGATE && point <= Character.MAX_SURROGATE)) {
            throw bad("INVALID_GOVERNANCE_REASON");
        }
        int start = 0, end = value.length();
        while (start < end && reasonPadding(value.codePointAt(start))) {
            start += Character.charCount(value.codePointAt(start));
        }
        while (end > start && reasonPadding(value.codePointBefore(end))) {
            end -= Character.charCount(value.codePointBefore(end));
        }
        if (start == end) throw bad("INVALID_GOVERNANCE_REASON");
        return value.substring(start, end);
    }
    private Map<String,Object> mergeView(Map<String,Object> row, boolean canExecute) {
        var result = new LinkedHashMap<>(row);
        result.put("name", row.get("sourceName") + " [" + row.get("sourceCode") + "] → "
            + row.get("targetName") + " [" + row.get("targetCode") + "]");
        result.put("canDecide", canExecute && "PENDING".equals(row.get("status")));
        return result;
    }
    private Map<String,Object> mergeRow(UUID facility, UUID id) {
        return mergeView(db.one(MERGE_DISPLAY + " where m.id=? and m.facility_id=?", id, facility), access.permits(facility, "merge.execute"));
    }
    private Map<String,Object> dischargeView(Map<String,Object> row, UUID actor, boolean canApprove) {
        var result = new LinkedHashMap<>(row);
        result.put("canDecide", canApprove && Boolean.TRUE.equals(row.get("isCurrent"))
            && "PENDING".equals(row.get("status")) && !actor.equals(row.get("requestedBy")));
        return result;
    }
    private Map<String,Object> dischargeRow(UUID facility, UUID id, UUID actor) {
        return dischargeView(db.one(DISCHARGE_DISPLAY + " where d.id=? and d.facility_id=?", id, facility), actor, access.permits(facility, "discharge.approve"));
    }
    public Map<String,Object> policy(UUID facility) {
        access.require(facility,"policy.manage");
        db.update("insert into medora.clinic_policy(facility_id) values(?) on conflict do nothing",facility);
        var result = new LinkedHashMap<>(db.one("select * from medora.clinic_policy where facility_id=?",facility));
        result.put("autoRefundLimit", ((BigDecimal)result.get("autoRefundLimit")).toPlainString());
        return result;
    }
    private static final String DIAGNOSIS_DISPLAY = """
        select d.code as id,d.code,d.name,d.enabled,d.facility_id,d.version,
            (d.facility_id is not null) as can_edit,
            exists(select 1 from medora.encounter_diagnosis used
                where used.code=d.code and used.facility_id=?) as in_use
        from medora.diagnosis_catalog d
        """;

    // The legacy PUT can still create, but updating now requires an expected version.
    public Map<String,Object> diagnosis(UUID facility, DiagnosisInput r) {
        if (r.version() == null) return createDiagnosis(facility, r);
        return updateDiagnosis(facility, r.code(),
            new DiagnosisUpdate(r.name(), r.enabled(), r.version(), r.acknowledgeInUse()));
    }

    public Map<String,Object> createDiagnosis(UUID facility, DiagnosisInput r) {
        UUID actor = access.require(facility, "catalog.manage");
        String name = diagnosisName(r.name());
        // code is a global PK. Never let a simultaneous create update another facility's row.
        int inserted = db.update("""
            insert into medora.diagnosis_catalog(code,name,enabled,facility_id)
            values(?,?,?,?) on conflict(code) do nothing
            """, r.code(), name, r.enabled(), facility);
        if (inserted == 0) {
            boolean own = db.exists("select exists(select 1 from medora.diagnosis_catalog where code=? and facility_id=?)", r.code(), facility);
            throw conflict(own ? "DIAGNOSIS_CODE_ALREADY_EXISTS" : "DIAGNOSIS_CODE_UNAVAILABLE");
        }
        audit.record(actor, facility, "DIAGNOSIS_CATALOG_CREATED", "FACILITY", facility);
        return diagnosisEntry(facility, r.code());
    }

    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public PageView<Map<String,Object>> searchDiagnoses(UUID facility, DiagnosisSearch r) {
        access.require(facility, "catalog.manage");
        String term = query(r.q());
        String predicate = " where (d.facility_id=? or d.facility_id is null)"
            + " and (?::boolean is null or d.enabled=?)"
            + " and (lower(d.code) like ? escape '!' or " + SearchTerms.foldedColumn("d.name") + " like ? escape '!')";
        var args = new ArrayList<Object>();
        Collections.addAll(args, facility, facility, r.enabled(), r.enabled(), term, term);
        return pageRows(DIAGNOSIS_DISPLAY, predicate, args, r.page() == null ? 0 : r.page(),
            r.size() == null ? 20 : r.size(), " order by d.code", UnaryOperator.identity());
    }

    @Transactional(readOnly=true)
    public Map<String,Object> diagnosisEntry(UUID facility, String code) {
        access.require(facility, "catalog.manage");
        return db.one(DIAGNOSIS_DISPLAY + " where d.code=? and (d.facility_id=? or d.facility_id is null)", facility, code, facility);
    }

    public Map<String,Object> updateDiagnosis(UUID facility, String code, DiagnosisUpdate r) {
        UUID actor = access.require(facility, "catalog.manage");
        String name = diagnosisName(r.name());
        // Conflicts with clinical FOR SHARE, so the in-use warning cannot race a new diagnosis.
        var row = db.one("select * from medora.diagnosis_catalog where code=? and facility_id=? for no key update", code, facility);
        access.requireFresh(facility, "catalog.manage");
        expected(row, r.version());
        boolean used = db.exists("select exists(select 1 from medora.encounter_diagnosis where facility_id=? and code=?)", facility, code);
        if (used && !r.enabled().equals(row.get("enabled")) && !Boolean.TRUE.equals(r.acknowledgeInUse())) {
            throw conflict("DIAGNOSIS_IN_USE_ACKNOWLEDGEMENT_REQUIRED");
        }
        db.update("update medora.diagnosis_catalog set name=?,enabled=?,version=version+1 where code=? and facility_id=?", name, r.enabled(), code, facility);
        audit.record(actor, facility, "DIAGNOSIS_CATALOG_UPDATED", "FACILITY", facility);
        return diagnosisEntry(facility, code);
    }

    private String diagnosisName(String value) {
        if (value == null || value.codePoints().anyMatch(point -> point == 0
            || point >= Character.MIN_SURROGATE && point <= Character.MAX_SURROGATE)) throw bad("INVALID_DIAGNOSIS_NAME");
        String name = java.text.Normalizer.normalize(value.strip(), java.text.Normalizer.Form.NFC);
        if (name.isEmpty() || name.length() > 200 || name.codePoints().allMatch(this::reasonPadding)) throw bad("INVALID_DIAGNOSIS_NAME");
        return name;
    }
    public Map<String,Object> policy(UUID facility,PolicyInput r) {
        access.require(facility,"policy.manage"); access.lock(facility);
        UUID actor=access.requireFresh(facility,"policy.manage");
        expected(policy(facility),r.version());
        db.update("update medora.clinic_policy set auto_refund_limit=?,discharge_approval_required=?,version=version+1 where facility_id=?",
            r.autoRefundLimit(),r.dischargeApprovalRequired(),facility);
        audit.record(actor,facility,"CLINIC_POLICY_UPDATED","FACILITY",facility); return policy(facility);
    }
    public Map<String,Object> mergeRequest(UUID facility,String key,MergeInput r) {
        UUID actor=requireMerge(facility,"merge.request"); access.lock(facility);
        var old=dedup.previous(facility,actor,"MERGE_REQUEST",key,r); if(old.isPresent()) { return old.get(); }
        String reason = governanceReason(r.reason());
        if(r.sourceId().equals(r.targetId())) { throw bad("CANNOT_MERGE_SAME_PATIENT"); }
        access.activePatient(facility,r.sourceId()); access.activePatient(facility,r.targetId());
        UUID id=UUID.randomUUID(); db.update("insert into medora.merge_request(id,facility_id,source_id,target_id,reason,requested_by) values(?,?,?,?,?,?)",
            id,facility,r.sourceId(),r.targetId(),reason,actor);
        audit.record(actor,facility,"PATIENT_MERGE_REQUESTED","MERGE_REQUEST",id);
        return dedup.save(facility,actor,"MERGE_REQUEST",key,r,mergeRow(facility,id));
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public List<Map<String,Object>> merges(UUID facility,int page,int size) {
        UUID actor = requireMergeRead(facility);
        boolean canExecute = access.permits(facility, "merge.execute");
        page(page,size,"id");
        var result = db.list(MERGE_DISPLAY + " where m.facility_id=? order by m.created_at desc,m.id limit ? offset ?",facility,size,(long)page*size)
            .stream().map(row -> mergeView(row, canExecute)).toList();
        audit.record(actor, facility, "MERGE_REQUESTS_SEARCH", "FACILITY", facility);
        return result;
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public PageView<Map<String,Object>> searchMerges(UUID facility, GovernanceSearch input) {
        UUID actor = requireMergeRead(facility);
        boolean canExecute = access.permits(facility, "merge.execute");
        String term = query(input.q()), status = filter(input.status(), MERGE_STATES);
        String predicate = """
            where m.facility_id=? and (?::text is null or m.status=?)
                and (lower(source.code) like ? escape '!' or lower(target.code) like ? escape '!'
                    or source.normalized_name like ? escape '!' or target.normalized_name like ? escape '!')
            """;
        var args = new ArrayList<Object>();
        Collections.addAll(args, facility, status, status, term, term, term, term);
        var result = pageRows(MERGE_DISPLAY, predicate, args, input.page() == null ? 0 : input.page(),
            input.size() == null ? 20 : input.size(), " order by m.created_at desc,m.id", row -> mergeView(row, canExecute));
        audit.record(actor, facility, "MERGE_REQUESTS_SEARCH", "FACILITY", facility);
        return result;
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> merge(UUID facility, UUID id) {
        UUID actor = requireMergeRead(facility);
        var row = mergeRow(facility, id);
        audit.record(actor, facility, "MERGE_REQUEST_READ", "MERGE_REQUEST", id);
        return row;
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> mergeRequestStatus(UUID facility, String key) {
        UUID actor = requireMerge(facility, "merge.request");
        var saved = dedup.completed(facility, actor, "MERGE_REQUEST", key);
        audit.record(actor, facility, "MERGE_REQUEST_STATUS_READ", "FACILITY", facility);
        return saved.isEmpty() ? Map.of("status", "UNKNOWN") : Map.of("status", "RECORDED", "result", saved.get());
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> mergeDecisionStatus(UUID facility, UUID id, String key) {
        UUID actor = requireMerge(facility, "merge.execute");
        db.one("select id from medora.merge_request where id=? and facility_id=?", id, facility);
        var saved = dedup.completed(facility, actor, "MERGE_DECISION", key);
        audit.record(actor, facility, "MERGE_DECISION_STATUS_READ", "MERGE_REQUEST", id);
        if (saved.isEmpty()) return Map.of("status", "UNKNOWN");
        if (!id.toString().equals(Objects.toString(saved.get().get("id"), ""))) throw missing();
        return Map.of("status", "RECORDED", "result", saved.get());
    }
    public Map<String,Object> decideMerge(UUID facility,UUID id,String key,Decision r) {
        UUID actor=requireMerge(facility,"merge.execute"); access.lock(facility);
        var fingerprint=Map.of("mergeRequestId",id,"input",r); var old=dedup.previous(facility,actor,"MERGE_DECISION",key,fingerprint); if(old.isPresent()) { return old.get(); }
        String reason = governanceReason(r.reason());
        var row=db.one("select * from medora.merge_request where id=? and facility_id=? for update",id,facility); expected(row,r.version()); state(row,"PENDING");
        if(r.action().equals("APPROVE")) {
            if(!Boolean.TRUE.equals(r.identityVerified())) { throw bad("IDENTITY_VERIFICATION_REQUIRED"); }
            UUID source=uuid(row,"sourceId"),target=uuid(row,"targetId");
            access.activePatient(facility,source); access.activePatient(facility,target);
            db.list("select id from medora.patient where facility_id=? and id in (?,?) order by id for update",facility,source,target);
            if(db.exists("select exists(select 1 from medora.encounter where facility_id=? and patient_id in (?,?) and status<>'COMPLETED')",facility,source,target)
                || db.exists("select exists(select 1 from medora.appointment where facility_id=? and patient_id in (?,?) and status in ('BOOKED','CONFIRMED'))",facility,source,target)) {
                throw conflict("RESOLVE_ACTIVE_WORK_BEFORE_MERGE");
            }
            db.update("update medora.patient set merged_into_id=?,version=version+1 where id=?",target,source);
            // Never move or rewrite signed clinical or financial evidence. Reconcile safety inputs anew.
            db.update("update medora.medication_profile set allergy_status='UNKNOWN',version=version+1 where patient_id=?",target);
            db.update("update medora.merge_request set status='COMPLETED',verification_reason=?,resolved_by=?,resolved_at=current_timestamp,version=version+1 where id=?",reason,actor,id);
        } else {
            db.update("update medora.merge_request set status='REJECTED',verification_reason=?,resolved_by=?,resolved_at=current_timestamp,version=version+1 where id=?",reason,actor,id);
        }
        audit.record(actor,facility,"PATIENT_MERGE_"+r.action(),"MERGE_REQUEST",id);
        return dedup.save(facility,actor,"MERGE_DECISION",key,fingerprint,mergeRow(facility,id));
    }
    public Map<String,Object> discharge(UUID facility,UUID encounter,String key,Reason r) {
        UUID actor=access.require(facility,"clinical.write"); access.lock(facility);
        var visit=access.doctor(facility,encounter,true);
        var fingerprint=Map.of("encounterId",encounter,"input",r);
        if(key!=null) { var old=dedup.previous(facility,actor,"DISCHARGE_REQUEST",key,fingerprint); if(old.isPresent()) { return old.get(); } }
        access.open(visit);
        String reason = governanceReason(r.reason());
        var previous = db.optional("select id from medora.current_discharge_request where facility_id=? and encounter_id=?", facility, encounter);
        long sequence = number(db.one("select coalesce(max(request_sequence),0)+1 as next from medora.discharge_request where facility_id=? and encounter_id=?", facility, encounter), "next");
        UUID id=UUID.randomUUID();
        db.update("insert into medora.discharge_request(id,facility_id,encounter_id,reason,requested_by,request_sequence) values(?,?,?,?,?,?)",id,facility,encounter,reason,actor,sequence);
        audit.record(actor,facility,"DISCHARGE_REQUESTED","DISCHARGE_REQUEST",id,
            previous.map(row -> uuid(row, "id")).orElse(null), null);
        var result=dischargeRow(facility,id,actor);
        return key!=null ? dedup.save(facility,actor,"DISCHARGE_REQUEST",key,fingerprint,result) : result;
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> dischargeRequestStatus(UUID facility, UUID encounter, String key) {
        access.doctor(facility, encounter, false);
        UUID actor = access.actor();
        var saved = dedup.completed(facility, actor, "DISCHARGE_REQUEST", key);
        audit.record(actor, facility, "DISCHARGE_REQUEST_STATUS_READ", "ENCOUNTER", encounter);
        if (saved.isEmpty()) return Map.of("status", "UNKNOWN");
        if (!encounter.toString().equals(Objects.toString(saved.get().get("encounterId"), ""))) throw missing();
        return Map.of("status", "RECORDED", "result", saved.get());
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public PageView<Map<String,Object>> searchDischarges(UUID facility, GovernanceSearch input) {
        UUID actor = access.require(facility, "discharge.approve");
        String term = query(input.q()), status = filter(input.status(), DISCHARGE_STATES);
        String predicate = """
            where d.facility_id=? and (?::text is null or d.status=?)
                and (lower(visit.code) like ? escape '!' or lower(patient.code) like ? escape '!'
                    or patient.normalized_name like ? escape '!')
            """;
        var args = new ArrayList<Object>();
        Collections.addAll(args, facility, status, status, term, term, term);
        var result = pageRows(DISCHARGE_DISPLAY, predicate, args, input.page() == null ? 0 : input.page(),
            input.size() == null ? 20 : input.size(), " order by is_current desc,d.created_at desc,d.id", row -> dischargeView(row, actor, true));
        audit.record(actor, facility, "DISCHARGE_REQUESTS_SEARCH", "FACILITY", facility);
        return result;
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> getDischarge(UUID facility, UUID id) {
        UUID actor = access.require(facility, "discharge.approve");
        var row = dischargeRow(facility, id, actor);
        audit.record(actor, facility, "DISCHARGE_REQUEST_READ", "DISCHARGE_REQUEST", id);
        return row;
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> dischargeDecisionStatus(UUID facility, UUID id, String key) {
        UUID actor = access.require(facility, "discharge.approve");
        db.one("select id from medora.discharge_request where id=? and facility_id=?", id, facility);
        var saved = dedup.completed(facility, actor, "DISCHARGE_DECISION", key);
        audit.record(actor, facility, "DISCHARGE_DECISION_STATUS_READ", "DISCHARGE_REQUEST", id);
        if (saved.isEmpty()) return Map.of("status", "UNKNOWN");
        if (!id.toString().equals(Objects.toString(saved.get().get("id"), ""))) throw missing();
        return Map.of("status", "RECORDED", "result", saved.get());
    }
    public Map<String,Object> decideDischarge(UUID facility,UUID id,String key,DischargeDecision r) {
        UUID actor=access.require(facility,"discharge.approve"); access.lock(facility);
        var fingerprint=Map.of("dischargeRequestId",id,"input",r);
        if(key!=null) { var old=dedup.previous(facility,actor,"DISCHARGE_DECISION",key,fingerprint); if(old.isPresent()) { return old.get(); } }
        var row=db.one("select * from medora.discharge_request where id=? and facility_id=? for update",id,facility);
        expected(row,r.version());
        state(row,"PENDING");
        if (!db.exists("select exists(select 1 from medora.current_discharge_request where id=? and facility_id=?)", id, facility)) {
            throw conflict("DISCHARGE_REQUEST_SUPERSEDED");
        }
        if(actor.equals(row.get("requestedBy"))) { throw new ResponseStatusException(HttpStatus.FORBIDDEN,"SELF_APPROVAL_NOT_ALLOWED"); }
        String reason = governanceReason(r.reason());
        db.update("update medora.discharge_request set status=?,resolved_by=?,resolved_at=current_timestamp,decision_reason=?,version=version+1 where id=?",
            r.action().equals("APPROVE")?"APPROVED":"REJECTED",actor,reason,id);
        audit.record(actor,facility,"DISCHARGE_"+r.action(),"DISCHARGE_REQUEST",id);
        var result=dischargeRow(facility,id,actor);
        return key!=null ? dedup.save(facility,actor,"DISCHARGE_DECISION",key,fingerprint,result) : result;
    }
    public static void range(Instant from,Instant to) {
        if(from==null||to==null||!to.isAfter(from)||Duration.between(from,to).compareTo(Duration.ofDays(366))>0
            || from.isBefore(Instant.parse("0001-01-01T00:00:00Z"))
            || to.isAfter(Instant.parse("9999-12-31T23:59:59.999999Z"))) { throw bad("INVALID_DATE_RANGE"); }
    }
}
