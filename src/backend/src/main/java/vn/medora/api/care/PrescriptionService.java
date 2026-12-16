package vn.medora.api.care;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import vn.medora.api.common.*;
import java.math.BigDecimal;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;
import vn.medora.api.identity.AccountDtos.PageView;
import static vn.medora.api.common.ApiSupport.*;
import static vn.medora.api.common.SqlRows.*;
import static vn.medora.api.common.ClinicAccess.*;
import static vn.medora.api.scheduling.SchedulingService.expected;
import static vn.medora.api.care.CareDtos.*;

@Service @Transactional
public class PrescriptionService {
    private static final String DISPLAY = """
        select p.*,e.code as encounter_code,patient.code as patient_code,patient.full_name as patient_name,
            predecessor.code as predecessor_code,
            pharmacist.display_name as pharmacist_name,pharmacist.username as pharmacist_code
        from medora.prescription_display p
        join medora.encounter_reference e on e.encounter_id=p.encounter_id and e.facility_id=p.facility_id
        join medora.encounter visit on visit.id=p.encounter_id and visit.facility_id=p.facility_id
        join medora.patient patient on patient.id=visit.patient_id and patient.facility_id=visit.facility_id
        left join medora.user_account pharmacist on pharmacist.id=p.pharmacist_id
        left join medora.prescription_display predecessor on predecessor.id=p.predecessor_id
            and predecessor.facility_id=p.facility_id
        """;
    private final JsonMapper json = JsonMapper.builder().findAndAddModules().build();
    private final Store db; private final ClinicAccess access; private final AuditService audit; private final RequestDeduplication dedup;
    public PrescriptionService(Store db,ClinicAccess access,AuditService audit,RequestDeduplication dedup) {
        this.db=db; this.access=access; this.audit=audit; this.dedup=dedup;
    }
    private Map<String,Object> rx(UUID facility,UUID id) { return db.one("select * from medora.prescription where id=? and facility_id=?",id,facility); }
    private List<Map<String,Object>> items(UUID id) { return db.list("select * from medora.prescription_item where prescription_id=? order by id",id); }
    private List<Map<String,Object>> itemViews(Map<String,Object> prescription) {
        // An amendment replaces the authorized total. A separately created prescription has no predecessor.
        var items = db.list("""
            with recursive lineage as (
                select id,predecessor_id,facility_id,encounter_id from medora.prescription
                where id=? and facility_id=?
                union
                select parent.id,parent.predecessor_id,parent.facility_id,parent.encounter_id
                from medora.prescription parent join lineage child on parent.id=child.predecessor_id
                    and parent.facility_id=child.facility_id and parent.encounter_id=child.encounter_id
            )
            select i.*,
                coalesce(sum(e.quantity) filter (where e.kind='DISPENSED' and previous.unit=i.unit),0) as dispensed_quantity,
                coalesce(sum(e.quantity) filter (where e.kind='ADMINISTERED' and previous.unit=i.unit),0) as administered_quantity,
                coalesce(sum(e.quantity) filter (where e.kind='DISPENSED' and previous.unit=i.unit
                    and previous.prescription_id<>i.prescription_id),0) as prior_dispensed_quantity,
                coalesce(sum(e.quantity) filter (where e.kind='ADMINISTERED' and previous.unit=i.unit
                    and previous.prescription_id<>i.prescription_id),0) as prior_administered_quantity,
                coalesce(bool_or(e.id is not null and previous.unit<>i.unit),false) as quantity_unit_conflict
            from medora.prescription_item i
            left join medora.prescription_item previous on previous.medication_id=i.medication_id
                and previous.prescription_id in (select id from lineage)
            left join medora.medication_event e on e.item_id=previous.id and e.prescription_id=previous.prescription_id
                and e.facility_id=?
            where i.prescription_id=? group by i.id order by i.id
            """,prescription.get("id"),prescription.get("facilityId"),prescription.get("facilityId"),prescription.get("id"));
        boolean assigned = access.actor().equals(prescription.get("pharmacistId"))
            && access.permits(uuid(prescription,"facilityId"),"prescription.dispense");
        for (var item : items) {
            BigDecimal prescribed = (BigDecimal)item.get("quantity");
            BigDecimal remainingDispense = prescribed.subtract((BigDecimal)item.get("dispensedQuantity")).max(BigDecimal.ZERO);
            BigDecimal remainingAdministration = prescribed.subtract((BigDecimal)item.get("administeredQuantity")).max(BigDecimal.ZERO);
            item.put("remainingDispense",remainingDispense);
            item.put("remainingAdministration",remainingAdministration);
            item.put("status",prescription.get("status"));
            item.put("version",prescription.get("version"));
            item.put("canRecordMedicineEvent",assigned && prescription.get("status").equals("ISSUED")
                && !Boolean.TRUE.equals(item.get("quantityUnitConflict"))
                && (remainingDispense.signum()>0 || remainingAdministration.signum()>0));
        }
        return items;
    }
    private void validateAmendmentQuantities(Map<String,Object> prescription) {
        if (prescription.get("predecessorId") == null) { return; }
        for (var item : itemViews(prescription)) {
            if (Boolean.TRUE.equals(item.get("quantityUnitConflict"))) {
                throw conflict("AMENDMENT_MEDICATION_UNIT_CHANGED");
            }
            BigDecimal total = (BigDecimal)item.get("quantity");
            if (total.compareTo((BigDecimal)item.get("priorDispensedQuantity"))<0
                || total.compareTo((BigDecimal)item.get("priorAdministeredQuantity"))<0) {
                throw conflict("AMENDMENT_QUANTITY_BELOW_RECORDED");
            }
        }
    }
    private Map<String,Object> view(Map<String,Object> row) {
        var display = row.containsKey("code") ? row : db.one(DISPLAY + " where p.id=? and p.facility_id=?",
            row.get("id"), row.get("facilityId"));
        var result=new LinkedHashMap<>(display);
        var medicines = itemViews(row);
        result.put("items",medicines);
        if (row.get("status").equals("ISSUED")) {
            db.optional("select p.code from medora.prescription_display p where p.predecessor_id=? and p.facility_id=? and p.status='DRAFT'",
                row.get("id"),row.get("facilityId")).ifPresent(child -> result.put("draftAmendmentCode",child.get("code")));
        }
        var visit = db.one("""
            select e.doctor_id,e.status,p.merged_into_id from medora.encounter e
            join medora.patient p on p.id=e.patient_id and p.facility_id=e.facility_id
            where e.id=? and e.facility_id=?
            """,row.get("encounterId"),row.get("facilityId"));
        boolean assignedDoctor = access.actor().equals(visit.get("doctorId"))
            && access.permits(uuid(row,"facilityId"),"clinical.write") && visit.get("mergedIntoId")==null;
        boolean editable = assignedDoctor && Set.of("IN_CONSULTATION","AWAITING_SERVICE").contains(visit.get("status"));
        if (visit.get("mergedIntoId")!=null) {
            medicines.forEach(item -> item.put("canRecordMedicineEvent",false));
        }
        result.put("canEditDraft",editable && row.get("status").equals("DRAFT"));
        result.put("canAmend",editable && row.get("status").equals("ISSUED") && !result.containsKey("draftAmendmentCode"));
        result.put("canCancel",assignedDoctor && (row.get("status").equals("ISSUED")
            || editable && row.get("status").equals("DRAFT")));
        return result;
    }
    private Map<String,Object> doctor(UUID facility,Map<String,Object> row) {
        var visit=access.doctor(facility,uuid(row,"encounterId"),true); access.open(visit);
        access.activePatient(facility,uuid(visit,"patientId"));
        state(visit,"IN_CONSULTATION","AWAITING_SERVICE"); return visit;
    }
    @Transactional(isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public PageView<Map<String,Object>> search(UUID facility, PrescriptionSearch input) {
        UUID actor = access.require(facility,"clinical.read");
        int page = input.page() == null ? 0 : input.page();
        int size = input.size() == null ? 20 : input.size();
        page(page,size,"id");
        String query = like(SearchTerms.prepare(input.q(),160));
        String status = optional(input.status());
        String predicate = """
            where p.facility_id=? and (visit.doctor_id=? or visit.nurse_id=?)
            and (?::varchar is null or p.status=?)
            and (lower(p.code) like ? escape '!' or lower(e.code) like ? escape '!'
                or patient.normalized_name like ? escape '!')
            """;
        var records = db.list(DISPLAY + predicate + " order by p.created_at desc,p.id limit ? offset ?",
            facility,actor,actor,status,status,query,query,query,size,(long)page*size);
        long total = number(db.one("select count(*) as total from (" + DISPLAY + predicate + ") scoped",
            facility,actor,actor,status,status,query,query,query),"total");
        audit.record(actor,facility,"PRESCRIPTION_SEARCH","FACILITY",facility);
        return new PageView<>(records.stream().map(this::view).toList(),page,size,total);
    }
    public List<Map<String,Object>> contexts(UUID facility, PrescriptionSearch input) {
        UUID actor = access.require(facility,"clinical.write");
        int page = input.page() == null ? 0 : input.page();
        int size = input.size() == null ? 20 : input.size();
        page(page,size,"id");
        String query = like(SearchTerms.prepare(input.q(),160));
        var records = db.list("""
            select e.id,e.code,p.full_name as patient_name,p.code as patient_code,
                s.name as service_name,e.status
            from medora.encounter_display e
            join medora.patient p on p.id=e.patient_id and p.facility_id=e.facility_id
            left join medora.appointment a on a.id=e.appointment_id and a.facility_id=e.facility_id
            left join medora.clinic_service s on s.id=coalesce(a.service_id,e.consultation_service_id)
                and s.facility_id=e.facility_id
            where e.facility_id=? and e.doctor_id=? and p.merged_into_id is null
                and e.status in ('IN_CONSULTATION','AWAITING_SERVICE')
                and (p.normalized_name like ? escape '!' or lower(e.code) like ? escape '!')
            order by e.created_at desc,e.id limit ? offset ?
            """,facility,actor,query,query,size,(long)page*size);
        audit.record(actor,facility,"PRESCRIPTION_CONTEXT_SEARCH","FACILITY",facility);
        return records;
    }
    public List<Map<String,Object>> list(UUID facility,UUID encounter) {
        access.encounter(facility,encounter,"clinical.read",false);
        audit.record(access.actor(),facility,"PRESCRIPTIONS_READ","ENCOUNTER",encounter);
        return db.list(DISPLAY + " where p.facility_id=? and p.encounter_id=? order by p.created_at desc limit 100",facility,encounter).stream().map(this::view).toList();
    }
    public List<Map<String,Object>> pharmacy(UUID facility,int page,int size) {
        UUID actor=access.require(facility,"prescription.read"); page(page,size,"id");
        audit.record(actor,facility,"PHARMACY_QUEUE_READ","FACILITY",facility);
        return db.list(DISPLAY + " where p.facility_id=? and p.pharmacist_id=? and p.status<>'DRAFT' order by p.created_at desc,p.id desc limit ? offset ?",facility,actor,size,(long)page*size)
            .stream().map(this::view).toList();
    }
    @Transactional(isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public PageView<Map<String,Object>> pharmacySearch(UUID facility,PrescriptionSearch input) {
        UUID actor = access.require(facility,"prescription.read");
        int page = input.page() == null ? 0 : input.page();
        int size = input.size() == null ? 20 : input.size();
        page(page,size,"id");
        String query = like(SearchTerms.prepare(input.q(),160));
        String status = optional(input.status());
        String predicate = """
            where p.facility_id=? and p.pharmacist_id=? and p.status<>'DRAFT'
            and (?::varchar is null or p.status=?)
            and (lower(p.code) like ? escape '!' or lower(e.code) like ? escape '!'
                or patient.normalized_name like ? escape '!')
            """;
        // List rows carry business context only; item totals are loaded for the selected detail.
        var rows = db.list(DISPLAY + predicate + " order by p.created_at desc,p.id desc limit ? offset ?",
            facility,actor,status,status,query,query,query,size,(long)page*size);
        long total = number(db.one("select count(*) as total from (" + DISPLAY + predicate + ") scoped",
            facility,actor,status,status,query,query,query),"total");
        audit.record(actor,facility,"PHARMACY_QUEUE_SEARCH","FACILITY",facility);
        return new PageView<>(rows,page,size,total);
    }
    public Map<String,Object> get(UUID facility,UUID id,boolean export) {
        requireRead(facility);
        var row=rx(facility,id);
        authorizeRead(facility,row);
        audit.record(access.actor(),facility,export?"PRESCRIPTION_EXPORTED":"PRESCRIPTION_READ","PRESCRIPTION",id);
        return view(row);
    }
    private void requireRead(UUID facility) {
        if (!access.permits(facility,"prescription.read")) { access.require(facility,"clinical.read"); }
    }
    private void authorizeRead(UUID facility,Map<String,Object> row) {
        boolean pharmacy = access.permits(facility,"prescription.read");
        UUID actor = access.actor();
        if (pharmacy && actor.equals(row.get("pharmacistId")) && !row.get("status").equals("DRAFT")) { return; }
        if (access.permits(facility,"clinical.read") && db.exists("""
            select exists(select 1 from medora.encounter where id=? and facility_id=?
                and (doctor_id=? or nurse_id=?))
            """,row.get("encounterId"),facility,actor,actor)) { return; }
        if (pharmacy) { throw new ResponseStatusException(HttpStatus.FORBIDDEN,"PRESCRIPTION_NOT_ASSIGNED"); }
        throw new AccessDeniedException("ENCOUNTER_NOT_ASSIGNED");
    }
    public Map<String,Object> create(UUID facility,UUID encounter,RxInput r) {
        access.require(facility,"clinical.write"); access.lock(facility);
        var visit=access.doctor(facility,encounter,true); access.open(visit); state(visit,"IN_CONSULTATION","AWAITING_SERVICE");
        access.activePatient(facility,uuid(visit,"patientId"));
        UUID id=UUID.randomUUID(); db.update("insert into medora.prescription(id,facility_id,encounter_id) values(?,?,?)",id,facility,encounter);
        replaceItems(facility,id,r.items()); record(facility,id,"PRESCRIPTION_DRAFT_CREATED",null); return view(rx(facility,id));
    }
    public Map<String,Object> save(UUID facility,UUID id,RxInput r) {
        access.require(facility,"clinical.write"); access.lock(facility); var row=rx(facility,id); doctor(facility,row);
        state(row,"DRAFT"); expected(row,r.version()); replaceItems(facility,id,r.items());
        db.update("update medora.prescription set version=version+1 where id=?",id);
        record(facility,id,"PRESCRIPTION_DRAFT_SAVED",null); return view(rx(facility,id));
    }
    private void replaceItems(UUID facility,UUID id,List<RxItem> input) {
        if(input.stream().map(RxItem::medicationId).distinct().count()!=input.size()) { throw bad("DUPLICATE_MEDICATION_ITEM"); }
        db.update("delete from medora.prescription_item where prescription_id=?",id);
        for(var r:input) {
            var medication=db.one("select * from medora.medication where id=? and facility_id=? and enabled",r.medicationId(),facility);
            db.update("""
                insert into medora.prescription_item(id,prescription_id,medication_id,medication_name,ingredient_code,unit,dose,route,frequency,duration_days,quantity,instructions)
                values(?,?,?,?,?,?,?,?,?,?,?,?)
                """,UUID.randomUUID(),id,r.medicationId(),medication.get("name"),medication.get("ingredientCode"),medication.get("unit"),
                r.dose().strip(),r.route().strip(),r.frequency().strip(),r.durationDays(),r.quantity(),r.instructions().strip());
        }
    }
    public Map<String,Object> safety(UUID facility,UUID id) {
        requireRead(facility);
        var row=rx(facility,id);
        authorizeRead(facility,row);
        Map<String,Object> evidence;
        if (row.get("status").equals("DRAFT")) {
            evidence = warnings(facility,row);
        } else {
            var stored = db.one("select safety_evidence::text as evidence from medora.prescription where id=? and facility_id=?",id,facility);
            if (stored.get("evidence") == null) {
                var unavailable = new LinkedHashMap<String,Object>();
                unavailable.put("evidenceAvailable",false);
                unavailable.put("warnings",null);
                record(facility,id,"PRESCRIPTION_SAFETY_EVIDENCE_READ",null);
                return unavailable;
            }
            @SuppressWarnings("unchecked") Map<String,Object> parsed = json.readValue(stored.get("evidence").toString(),Map.class);
            evidence = parsed;
        }
        var result = new LinkedHashMap<>(evidence);
        result.put("safetyRevision",dedup.hash(evidence));
        result.put("evidenceAvailable",true);
        record(facility,id,row.get("status").equals("DRAFT") ? "MEDICATION_SAFETY_CHECKED" : "PRESCRIPTION_SAFETY_EVIDENCE_READ",null);
        return result;
    }
    private Set<String> codes(Object field) {
        String text=Objects.toString(field,""); return text.isEmpty()?new HashSet<>():new HashSet<>(Arrays.asList(text.split(",")));
    }
    private Map<String,Object> warnings(UUID facility,Map<String,Object> row) {
        var policy=db.optional("select * from medora.medication_policy where facility_id=? and enabled",facility)
            .orElseThrow(()->conflict("SAFETY_POLICY_NOT_CONFIGURED"));
        var visit=db.one("select patient_id from medora.encounter where id=? and facility_id=?",row.get("encounterId"),facility);
        var profile=db.optional("select * from medora.medication_profile where patient_id=? and facility_id=?",visit.get("patientId"),facility)
            .orElseThrow(()->conflict("MEDICATION_PROFILE_REQUIRED"));
        if(profile.get("allergyStatus").equals("UNKNOWN")) { throw conflict("ALLERGY_STATUS_UNKNOWN"); }
        var selected=items(uuid(row,"id")); if(selected.isEmpty()) { throw conflict("PRESCRIPTION_ITEMS_REQUIRED"); }
        Set<String> allergies=codes(profile.get("allergyCodes")),conditions=codes(profile.get("conditionCodes"));
        Set<String> medications=codes(profile.get("currentMedicationIds"));
        selected.forEach(i->medications.add(i.get("medicationId").toString()));
        db.list("""
            select i.medication_id from medora.prescription p join medora.prescription_item i on i.prescription_id=p.id
            join medora.encounter e on e.id=p.encounter_id where p.facility_id=? and e.patient_id=? and p.status='ISSUED'
            and p.issued_at + i.duration_days * interval '1 day' >= current_timestamp and p.id<>?
            and (?::uuid is null or p.id<>?)
            """,facility,visit.get("patientId"),row.get("id"),row.get("predecessorId"),row.get("predecessorId"))
            .forEach(i->medications.add(i.get("medicationId").toString()));
        List<Map<String,Object>> warnings=new ArrayList<>();
        Set<String> warnedIngredients = new HashSet<>();
        List<Map<String,Object>> medicineVersions = new ArrayList<>();
        for(var item:selected) {
            var current=db.one("select * from medora.medication where id=? and facility_id=?",item.get("medicationId"),facility);
            if (!Boolean.TRUE.equals(current.get("enabled"))) { throw conflict("MEDICATION_DISABLED_REFRESH_DRAFT"); }
            if (!current.get("ingredientCode").equals(item.get("ingredientCode"))
                || !current.get("unit").equals(item.get("unit"))) {
                throw conflict("MEDICATION_CHANGED_REFRESH_DRAFT");
            }
            medicineVersions.add(Map.of("id",current.get("id").toString(),"version",current.get("version")));
            if(allergies.contains(item.get("ingredientCode")) && warnedIngredients.add(item.get("ingredientCode").toString())) {
                warnings.add(Map.of("id","ALLERGY:"+item.get("ingredientCode"),"severity","BLOCK","overridable",false,
                    "message","Recorded ingredient allergy","source","Recorded structured patient allergy profile"));
            }
        }
        Set<String> selectedIds=new HashSet<>(); selected.forEach(i->selectedIds.add(i.get("medicationId").toString()));
        for(var rule:db.list("select * from medora.medication_rule where facility_id=? and enabled order by id",facility)) {
            boolean matches;
            if(rule.get("kind").equals("INTERACTION")) {
                String first=rule.get("medicationId").toString(),second=rule.get("otherMedicationId").toString();
                matches=medications.contains(first)&&medications.contains(second)&&(selectedIds.contains(first)||selectedIds.contains(second));
            } else { matches=selectedIds.contains(rule.get("medicationId").toString())&&conditions.contains(rule.get("conditionCode")); }
            if(matches) { warnings.add(Map.of("id",rule.get("id").toString(),"severity",rule.get("severity"),
                "overridable",rule.get("overridable"),"message",rule.get("message"),"source",rule.get("source"),"version",rule.get("version"))); }
        }
        warnings.sort(Comparator.comparing(warning -> warning.get("id").toString()));
        medicineVersions.sort(Comparator.comparing(medicine -> medicine.get("id").toString()));
        // Store the reviewed result and versions, not unrelated allergies/conditions/current medications.
        return Map.of("prescriptionId",row.get("id").toString(),"source",policy.get("source"),"dataVersion",policy.get("dataVersion"),
            "policyVersion",policy.get("version"),"profileVersion",profile.get("version"),
            "prescriptionVersion",row.get("version"),"medicines",medicineVersions,"warnings",warnings);
    }
    public Map<String,Object> issue(UUID facility,UUID id,String key,IssueInput r) {
        UUID actor=access.require(facility,"clinical.write"); access.lock(facility);
        var row=rx(facility,id); access.doctor(facility,uuid(row,"encounterId"),true);
        var fingerprint=Map.of("prescriptionId",id,"input",r);
        var previous=dedup.previous(facility,actor,"RX_ISSUE",key,fingerprint); if(previous.isPresent()) { return previous.get(); }
        doctor(facility,row); state(row,"DRAFT"); expected(row,r.version()); access.staff(facility,r.pharmacistId(),"PHARMACIST");
        validateAmendmentQuantities(row);
        var safety=warnings(facility,row);
        if (!dedup.hash(safety).equals(r.safetyRevision())) { throw conflict("SAFETY_REVIEW_CHANGED"); }
        @SuppressWarnings("unchecked") var warnings=(List<Map<String,Object>>)safety.get("warnings");
        Set<String> expectedWarnings=new HashSet<>();
        boolean overridden = false;
        for(var warning:warnings) {
            expectedWarnings.add(warning.get("id").toString());
            if(warning.get("severity").equals("BLOCK")) {
                if(!Boolean.TRUE.equals(warning.get("overridable"))) { throw conflict("NON_OVERRIDABLE_SAFETY_WARNING"); }
                access.require(facility,"prescription.override"); reason(r.overrideReason());
                overridden = true;
            }
        }
        if(!r.acknowledgedWarnings().equals(expectedWarnings)) { throw conflict("SAFETY_WARNINGS_REQUIRE_REVIEW"); }
        if(row.get("predecessorId")!=null) {
            var predecessor=rx(facility,uuid(row,"predecessorId")); state(predecessor,"ISSUED");
            db.update("update medora.prescription set status='SUPERSEDED',version=version+1 where id=?",row.get("predecessorId"));
        }
        db.update("""
            update medora.prescription set status='ISSUED',pharmacist_id=?,issued_by=?,issued_at=current_timestamp,
            safety_source=?,safety_version=?,safety_evidence=?::jsonb,version=version+1 where id=?
            """,r.pharmacistId(),actor,safety.get("source"),safety.get("dataVersion"),json.writeValueAsString(safety),id);
        // An unused optional reason is not evidence that an override occurred.
        record(facility,id,"PRESCRIPTION_ISSUED",overridden ? r.overrideReason().strip() : null);
        return dedup.save(facility,actor,"RX_ISSUE",key,fingerprint,view(rx(facility,id)));
    }
    public Map<String,Object> amend(UUID facility,UUID id,ReasonVersion r) {
        access.require(facility,"clinical.write"); access.lock(facility); var old=rx(facility,id); doctor(facility,old);
        expected(old,r.version()); state(old,"ISSUED"); reason(r.reason());
        if (db.exists("select exists(select 1 from medora.prescription where predecessor_id=? and status='DRAFT')",id)) {
            throw conflict("PRESCRIPTION_HAS_DRAFT_AMENDMENT");
        }
        UUID next=UUID.randomUUID(); db.update("insert into medora.prescription(id,facility_id,encounter_id,predecessor_id,reason) values(?,?,?,?,?)",
            next,facility,old.get("encounterId"),id,r.reason());
        for(var item:items(id)) {
            db.update("""
                insert into medora.prescription_item(id,prescription_id,medication_id,medication_name,ingredient_code,unit,dose,route,frequency,duration_days,quantity,instructions)
                values(?,?,?,?,?,?,?,?,?,?,?,?)
                """,UUID.randomUUID(),next,item.get("medicationId"),item.get("medicationName"),item.get("ingredientCode"),item.get("unit"),
                item.get("dose"),item.get("route"),item.get("frequency"),item.get("durationDays"),item.get("quantity"),item.get("instructions"));
        }
        record(facility,next,"PRESCRIPTION_AMENDMENT_CREATED",r.reason()); return view(rx(facility,next));
    }
    public Map<String,Object> cancel(UUID facility,UUID id,ReasonVersion r) {
        access.require(facility,"clinical.write"); access.lock(facility); var row=rx(facility,id);
        var visit = access.doctor(facility,uuid(row,"encounterId"),true);
        access.activePatient(facility,uuid(visit,"patientId"));
        // Stopping remaining supply does not rewrite the completed encounter or issued items.
        if (row.get("status").equals("DRAFT")) {
            access.open(visit); state(visit,"IN_CONSULTATION","AWAITING_SERVICE");
        }
        expected(row,r.version()); state(row,"DRAFT","ISSUED"); reason(r.reason());
        // A child that can no longer be issued must not strand the encounter or leave its parent dispensable.
        for (var child : db.list("select id from medora.prescription where predecessor_id=? and status='DRAFT'",id)) {
            cancelRow(facility,uuid(child,"id"),r.reason());
        }
        cancelRow(facility,id,r.reason());
        return view(rx(facility,id));
    }
    private void cancelRow(UUID facility,UUID id,String reason) {
        db.update("update medora.prescription set status='CANCELED',cancel_reason=?,canceled_by=?,canceled_at=current_timestamp,version=version+1 where id=? and facility_id=?",
            reason.strip(),access.actor(),id,facility);
        record(facility,id,"PRESCRIPTION_CANCELED",reason.strip());
    }
    public Map<String,Object> medicineEvent(UUID facility,UUID id,String key,MedicineEventInput r) {
        UUID actor=access.require(facility,"prescription.dispense"); access.lock(facility); var row=rx(facility,id);
        if(!actor.equals(row.get("pharmacistId"))) { throw new ResponseStatusException(HttpStatus.FORBIDDEN,"PRESCRIPTION_NOT_ASSIGNED"); }
        var fingerprint=Map.of("prescriptionId",id,"input",r);
        var previous=dedup.previous(facility,actor,"MEDICINE_EVENT",key,fingerprint); if(previous.isPresent()) { return previous.get(); }
        if (!row.get("status").equals("ISSUED")) { throw conflict("PRESCRIPTION_NOT_DISPENSABLE"); }
        var visit = db.one("select patient_id from medora.encounter where id=? and facility_id=?",row.get("encounterId"),facility);
        access.activePatient(facility,uuid(visit,"patientId"));
        var item = itemViews(row).stream().filter(candidate -> r.itemId().equals(candidate.get("id"))).findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,"RESOURCE_NOT_FOUND"));
        if (Boolean.TRUE.equals(item.get("quantityUnitConflict"))) { throw conflict("AMENDMENT_MEDICATION_UNIT_CHANGED"); }
        if(r.performedAt().isBefore(instant(row,"issuedAt"))) { throw bad("EVENT_PREDATES_PRESCRIPTION"); }
        String remainingField = r.kind().equals("DISPENSED") ? "remainingDispense" : "remainingAdministration";
        if (r.quantity().compareTo((BigDecimal)item.get(remainingField))>0) { throw conflict("MEDICINE_QUANTITY_EXCEEDED"); }
        UUID event=UUID.randomUUID(); db.update("""
            insert into medora.medication_event(id,facility_id,prescription_id,item_id,kind,quantity,performed_by,performed_at) values(?,?,?,?,?,?,?,?)
            """,event,facility,id,r.itemId(),r.kind(),r.quantity(),actor,r.performedAt());
        record(facility,id,"MEDICINE_EVENT_RECORDED",null);
        return dedup.save(facility,actor,"MEDICINE_EVENT",key,fingerprint,db.one("select * from medora.medication_event where id=?",event));
    }
    @Transactional(isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public PageView<Map<String,Object>> medicineEvents(UUID facility,UUID id,int page,int size) {
        requireRead(facility);
        var row = rx(facility,id);
        authorizeRead(facility,row);
        page(page,size,"id");
        var events = db.list("""
            select e.*,i.medication_name,i.unit,u.display_name as performed_by_name,u.username as performed_by_code
            from medora.medication_event e
            join medora.prescription_item i on i.id=e.item_id and i.prescription_id=e.prescription_id
            join medora.user_account u on u.id=e.performed_by
            where e.facility_id=? and e.prescription_id=?
            order by e.recorded_at desc,e.id desc limit ? offset ?
            """,facility,id,size,(long)page*size);
        long total = number(db.one("select count(*) as total from medora.medication_event where facility_id=? and prescription_id=?",facility,id),"total");
        record(facility,id,"MEDICINE_EVENTS_READ",null);
        return new PageView<>(events,page,size,total);
    }
    private void record(UUID facility,UUID id,String action,String detail) {
        audit.record(access.actor(),facility,action,"PRESCRIPTION",id,null,detail);
    }
}
