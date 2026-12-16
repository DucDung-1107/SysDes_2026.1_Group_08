package vn.medora.api.care;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import vn.medora.api.identity.AccountDtos.PageView;
import vn.medora.api.common.*;
import java.time.Instant;
import java.util.*;
import static vn.medora.api.common.ApiSupport.*;
import static vn.medora.api.common.SqlRows.*;
import static vn.medora.api.common.ClinicAccess.*;
import static vn.medora.api.scheduling.SchedulingService.expected;
import vn.medora.api.scheduling.RoomRequirements;
import static vn.medora.api.care.CareDtos.*;

@Service @Transactional
public class ProcedureService {
    private static final String DISPLAY = """
        select o.*,e.code as encounter_code,patient.id as patient_id,
            patient.full_name as patient_name,patient.code as patient_code,
            service.code as service_code,room.name as room_name,room.code as room_code,
            staff.display_name as staff_name,staff.username as staff_code,
            creator.display_name as ordered_by_name,creator.username as ordered_by_code,
            reviewer.display_name as reviewed_by_name,
            exists(select 1 from medora.resource_booking booking
                where booking.procedure_order_id=o.id and booking.active) as reservation_active,
            visit.doctor_id as scope_doctor_id,visit.nurse_id as scope_nurse_id,
            visit.status as scope_encounter_status,patient.merged_into_id as scope_merged_into_id
        from medora.procedure_order_display o
        join medora.encounter_reference e on e.encounter_id=o.encounter_id and e.facility_id=o.facility_id
        join medora.encounter visit on visit.id=o.encounter_id and visit.facility_id=o.facility_id
        join medora.patient patient on patient.id=visit.patient_id and patient.facility_id=o.facility_id
        join medora.clinic_service service on service.id=o.service_id and service.facility_id=o.facility_id
        left join medora.room room on room.id=o.room_id and room.facility_id=o.facility_id
        left join medora.user_account staff on staff.id=o.staff_id
        left join lateral (select actor_id from medora.procedure_event
            where order_id=o.id and action='ORDER_CREATED' order by occurred_at,id limit 1) created on true
        left join medora.user_account creator on creator.id=created.actor_id
        left join medora.user_account reviewer on reviewer.id=o.reviewed_by
        """;
    private static final Set<String> EDITABLE_VISITS = Set.of("IN_CONSULTATION","AWAITING_SERVICE");
    private static final Set<String> ALLOCATABLE = Set.of("CREATED","PENDING_ALLOCATION","SCHEDULED","DELAYED");
    private static final Set<String> TERMINAL = Set.of("COMPLETED","CANCELED","NOT_PERFORMED");
    private final Store db; private final ClinicAccess access; private final AuditService audit;
    private final RequestDeduplication dedup;
    public ProcedureService(Store db,ClinicAccess access,AuditService audit,RequestDeduplication dedup) {
        this.db=db; this.access=access; this.audit=audit; this.dedup=dedup;
    }
    private Map<String,Object> order(UUID facility,UUID id) { return db.one("select * from medora.procedure_order where id=? and facility_id=?",id,facility); }
    private Map<String,Object> display(UUID facility,UUID id) {
        return db.one(DISPLAY + " where o.id=? and o.facility_id=?", id, facility);
    }
    private Map<String,Object> assignedDoctor(UUID facility,UUID encounter) {
        var visit=db.one("select * from medora.encounter where id=? and facility_id=? for update",encounter,facility);
        if (!access.actor().equals(visit.get("doctorId"))) { throw notAssigned(); }
        return visit;
    }
    private ResponseStatusException notAssigned() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN,"PROCEDURE_NOT_ASSIGNED");
    }
    private void editable(UUID facility,Map<String,Object> visit) {
        access.open(visit);
        state(visit,"IN_CONSULTATION","AWAITING_SERVICE");
        access.activePatient(facility,uuid(visit,"patientId"));
    }
    private Map<String,Object> capabilities(Map<String,Object> raw,UUID actor,boolean write,boolean execute) {
        var result=new LinkedHashMap<>(raw);
        boolean editable=EDITABLE_VISITS.contains(raw.get("scopeEncounterStatus")) && raw.get("scopeMergedIntoId")==null;
        boolean doctor=write && actor.equals(raw.get("scopeDoctorId")) && editable;
        boolean technician=execute && actor.equals(raw.get("staffId")) && editable;
        Object status=raw.get("status");
        result.put("canAllocate",doctor && ALLOCATABLE.contains(status));
        result.put("canCancel",doctor && ALLOCATABLE.contains(status));
        result.put("canReview",doctor && TERMINAL.contains(status) && raw.get("reviewedAt")==null);
        result.put("canStart",technician && "SCHEDULED".equals(status));
        result.put("canDelay",technician && "SCHEDULED".equals(status));
        result.put("canComplete",technician && "IN_PROGRESS".equals(status));
        result.put("canNotPerform",technician && "IN_PROGRESS".equals(status));
        result.keySet().removeIf(key -> key.startsWith("scope"));
        return result;
    }
    private List<Map<String,Object>> views(UUID facility,List<Map<String,Object>> records) {
        UUID actor=access.actor();
        boolean write=access.permits(facility,"clinical.write"), execute=access.permits(facility,"procedure.execute");
        return records.stream().map(row -> capabilities(row,actor,write,execute)).toList();
    }
    private Map<String,Object> mutationResponse(UUID facility,Map<String,Object> snapshot) {
        var current=views(facility,List.of(display(facility,UUID.fromString(snapshot.get("id").toString())))).getFirst();
        var result=new LinkedHashMap<>(snapshot);
        result.put("currentStatus",current.get("status"));
        current.forEach((key,value) -> { if (key.startsWith("can")) result.put(key,value); });
        return result;
    }
    private Map<String,Object> saveResult(UUID facility,UUID actor,String kind,String key,Object input,UUID id) {
        var snapshot=new LinkedHashMap<>(display(facility,id));
        snapshot.keySet().removeIf(name -> name.startsWith("scope") || name.startsWith("can"));
        dedup.save(facility,actor,kind,key,input,snapshot);
        return mutationResponse(facility,snapshot);
    }
    private void requireRead(UUID facility) {
        if (!access.permits(facility,"procedure.execute")) { access.require(facility,"clinical.read"); }
    }
    private void authorizeRead(UUID facility,Map<String,Object> row) {
        UUID actor=access.actor();
        if (access.permits(facility,"procedure.execute") && actor.equals(row.get("staffId"))) return;
        if (access.permits(facility,"clinical.read") && db.exists("""
            select exists(select 1 from medora.encounter where id=? and facility_id=? and (doctor_id=? or nurse_id=?))
            """,row.get("encounterId"),facility,actor,actor)) return;
        throw notAssigned();
    }
    public Map<String,Object> requirements(UUID facility,UUID id,RequirementsInput r) {
        UUID actor=access.require(facility,"catalog.manage"); access.lock(facility);
        var service=db.one("select * from medora.clinic_service where id=? and facility_id=?",id,facility); expected(service,r.version());
        String roomType = optional(r.requiredRoomType());
        if (roomType != null) { roomType = roomType.strip().toUpperCase(Locale.ROOT); }
        String previousRoomType = optional(Objects.toString(service.get("requiredRoomType"), ""));
        if (previousRoomType != null) { previousRoomType = previousRoomType.strip().toUpperCase(Locale.ROOT); }
        Set<String> equipment = RoomRequirements.equipment(r.requiredEquipment());
        if (equipment.stream().anyMatch(code -> code.length() > 40)) { throw bad("INVALID_EQUIPMENT_CODE"); }
        boolean changed = !Objects.equals(roomType, previousRoomType)
            || !equipment.equals(RoomRequirements.equipment(service.get("requiredEquipment")));
        if (changed && (db.exists("""
            select exists(select 1 from medora.appointment a where a.facility_id=? and a.service_id=?
                and (a.status in ('BOOKED','CONFIRMED') or (a.status='CHECKED_IN' and exists(
                    select 1 from medora.encounter e where e.appointment_id=a.id and e.status<>'COMPLETED'))))
            """, facility, id) || db.exists("""
            select exists(select 1 from medora.procedure_order where facility_id=? and service_id=?
                and status not in ('COMPLETED','CANCELED','NOT_PERFORMED'))
            """, facility, id))) {
            throw conflict("SERVICE_REQUIREMENTS_IN_USE");
        }
        if (changed && (roomType != null || !equipment.isEmpty())) {
            var proposed = new HashMap<String,Object>();
            proposed.put("requiredRoomType", roomType);
            proposed.put("requiredEquipment", String.join(",", equipment));
            var rooms = db.list("select room_type,equipment from medora.room where facility_id=? and enabled", facility);
            if (rooms.stream().noneMatch(room -> RoomRequirements.matches(room, proposed))) {
                throw bad("ROOM_REQUIREMENTS_NOT_AVAILABLE");
            }
        }
        db.update("update medora.clinic_service set required_room_type=?,required_equipment=?,version=version+1 where id=?",
            roomType,String.join(",",new TreeSet<>(equipment)),id);
        audit.record(actor,facility,"SERVICE_REQUIREMENTS_SAVED","SERVICE",id);
        return db.one("select * from medora.clinic_service where id=?",id);
    }
    public Map<String,Object> consultation(UUID facility,UUID encounter,ServiceSelection r) {
        access.require(facility,"clinical.write"); access.lock(facility); var visit=access.doctor(facility,encounter,true); access.open(visit);
        access.activePatient(facility,uuid(visit,"patientId"));
        expected(visit,r.version());
        db.one("select id from medora.clinic_service where id=? and facility_id=? and enabled",r.serviceId(),facility);
        if(visit.get("appointmentId")!=null) { throw conflict("CONSULTATION_SERVICE_FIXED_BY_APPOINTMENT"); }
        db.update("update medora.encounter set consultation_service_id=?,version=version+1 where id=?",r.serviceId(),encounter);
        audit.record(access.actor(),facility,"CONSULTATION_SERVICE_SELECTED","ENCOUNTER",encounter);
        return db.one("select * from medora.encounter_display where id=? and facility_id=?",encounter,facility);
    }
    public Map<String,Object> create(UUID facility,UUID encounter,String key,OrderInput r) {
        UUID actor=access.require(facility,"clinical.write"); access.lock(facility);
        var visit=assignedDoctor(facility,encounter);
        var input=Map.of("target",encounter,"input",r);
        var previous=dedup.previous(facility,actor,"PROCEDURE_CREATE",key,input);
        if (previous.isPresent()) return mutationResponse(facility,previous.get());
        editable(facility,visit);
        var service=db.one("select * from medora.clinic_service where id=? and facility_id=? and enabled",r.serviceId(),facility);
        UUID id=UUID.randomUUID(); db.update("""
            insert into medora.procedure_order(id,facility_id,encounter_id,service_id,service_name,reason,priority,preparation,required,kind)
            values(?,?,?,?,?,?,?,?,?,?)
            """,id,facility,encounter,r.serviceId(),service.get("name"),r.reason(),r.priority(),r.preparation(),r.required(),r.kind());
        db.update("update medora.encounter set status='AWAITING_SERVICE',version=version+1 where id=?",encounter);
        event(facility,id,"ORDER_CREATED",r.reason()); return saveResult(facility,actor,"PROCEDURE_CREATE",key,input,id);
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public List<Map<String,Object>> list(UUID facility,UUID encounter) {
        UUID actor=access.require(facility,"clinical.read");
        var visit=db.one("select doctor_id,nurse_id from medora.encounter where id=? and facility_id=?",encounter,facility);
        if (!actor.equals(visit.get("doctorId")) && !actor.equals(visit.get("nurseId"))) throw notAssigned();
        audit.record(access.actor(),facility,"PROCEDURE_ORDERS_READ","ENCOUNTER",encounter);
        return views(facility,db.list(DISPLAY + " where o.facility_id=? and o.encounter_id=? order by o.created_at,o.id limit 100",facility,encounter));
    }
    public List<Map<String,Object>> queue(UUID facility,int page,int size) {
        UUID actor=access.require(facility,"procedure.execute"); page(page,size,"id");
        audit.record(actor,facility,"PROCEDURE_QUEUE_READ","FACILITY",facility);
        return views(facility,db.list(DISPLAY + " where o.facility_id=? and o.staff_id=? and o.status in ('SCHEDULED','IN_PROGRESS','DELAYED') order by o.starts_at,o.id limit ? offset ?",facility,actor,size,(long)page*size));
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public PageView<Map<String,Object>> search(UUID facility,OrderSearch input,boolean technical) {
        UUID actor=access.require(facility,technical ? "procedure.execute" : "clinical.read");
        int page=input.page()==null ? 0 : input.page(), size=input.size()==null ? 20 : input.size();
        page(page,size,"id");
        String query=like(SearchTerms.prepare(input.q(),160)), status=optional(input.status());
        String scope=technical ? "o.staff_id=?" : "(visit.doctor_id=? or visit.nurse_id=?)";
        String active=technical && !Boolean.TRUE.equals(input.includeHistory()) && status==null
            ? " and o.status in ('SCHEDULED','IN_PROGRESS','DELAYED')" : "";
        String predicate=" where o.facility_id=? and "+scope+active+" "+"""
            and (?::varchar is null or o.status=?)
            and (lower(o.code) like ? escape '!' or lower(e.code) like ? escape '!'
                or patient.normalized_name like ? escape '!' or
            """+SearchTerms.foldedColumn("o.service_name")+" like ? escape '!' or lower(service.code) like ? escape '!')";
        var args=new ArrayList<Object>(List.of(facility,actor));
        if (!technical) args.add(actor);
        Collections.addAll(args,status,status,query,query,query,query,query);
        long total=number(db.one("select count(*) as total from ("+DISPLAY+predicate+") scoped",args.toArray()),"total");
        Collections.addAll(args,size,(long)page*size);
        var records=db.list(DISPLAY+predicate+" order by o.created_at desc,o.id limit ? offset ?",args.toArray());
        audit.record(actor,facility,technical ? "PROCEDURE_QUEUE_SEARCH" : "PROCEDURE_SEARCH","FACILITY",facility);
        return new PageView<>(views(facility,records),page,size,total);
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public PageView<Map<String,Object>> contexts(UUID facility,OrderSearch input) {
        UUID actor=access.require(facility,"clinical.write");
        int page=input.page()==null ? 0 : input.page(), size=input.size()==null ? 20 : input.size();
        page(page,size,"id"); String query=like(SearchTerms.prepare(input.q(),160));
        String selection="""
            select e.id,e.code,p.full_name as patient_name,p.code as patient_code,e.status
            from medora.encounter_display e join medora.patient p on p.id=e.patient_id and p.facility_id=e.facility_id
            where e.facility_id=? and e.doctor_id=? and p.merged_into_id is null
            and e.status in ('IN_CONSULTATION','AWAITING_SERVICE')
            and (p.normalized_name like ? escape '!' or lower(e.code) like ? escape '!')
            """;
        long total=number(db.one("select count(*) as total from ("+selection+") scoped",facility,actor,query,query),"total");
        var records=db.list(selection+" order by e.created_at desc,e.id limit ? offset ?",facility,actor,query,query,size,(long)page*size);
        audit.record(actor,facility,"PROCEDURE_CONTEXT_SEARCH","FACILITY",facility);
        return new PageView<>(records,page,size,total);
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> get(UUID facility,UUID id) {
        requireRead(facility);
        var row=order(facility,id);
        authorizeRead(facility,row);
        audit.record(access.actor(),facility,"PROCEDURE_ORDER_READ","PROCEDURE_ORDER",id);
        var result=views(facility,List.of(display(facility,id))).getFirst();
        result.put("events",eventRows(id,0,100)); return result;
    }
    private List<Map<String,Object>> eventRows(UUID id,int page,int size) {
        return db.list("""
            select event.*,actor.display_name as actor_name,actor.username as actor_code
            from medora.procedure_event event join medora.user_account actor on actor.id=event.actor_id
            where event.order_id=? order by event.occurred_at,event.id limit ? offset ?
            """,id,size,(long)page*size);
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public PageView<Map<String,Object>> events(UUID facility,UUID id,int page,int size) {
        requireRead(facility); authorizeRead(facility,order(facility,id)); page(page,size,"id");
        long total=number(db.one("select count(*) as total from medora.procedure_event where order_id=?",id),"total");
        audit.record(access.actor(),facility,"PROCEDURE_HISTORY_READ","PROCEDURE_ORDER",id);
        return new PageView<>(eventRows(id,page,size),page,size,total);
    }
    public Map<String,Object> allocate(UUID facility,UUID id,String key,AllocationInput r) {
        UUID actor=access.require(facility,"clinical.write"); access.lock(facility); var row=order(facility,id);
        var visit=assignedDoctor(facility,uuid(row,"encounterId")); var input=Map.of("target",id,"input",r);
        var previous=dedup.previous(facility,actor,"PROCEDURE_ALLOCATE",key,input);
        if (previous.isPresent()) return mutationResponse(facility,previous.get());
        editable(facility,visit);
        expected(row,r.version()); state(row,"CREATED","PENDING_ALLOCATION","SCHEDULED","DELAYED");
        access.staff(facility,r.staffId(),"TECHNICIAN");
        db.one("select id from medora.user_account where id=? for update",r.staffId());
        var service=db.one("select * from medora.clinic_service where id=? and facility_id=? and enabled",row.get("serviceId"),facility);
        var room=db.one("select * from medora.room where id=? and facility_id=? and enabled",r.roomId(),facility);
        if(!RoomRequirements.matches(room, service)) {
            throw conflict("ROOM_REQUIREMENTS_NOT_MET");
        }
        Instant end=r.startsAt().plusSeconds(number(service,"durationMinutes")*60);
        Instant until=end.plusSeconds(number(service,"bufferMinutes")*60);
        if(r.startsAt().isBefore(Instant.now().minusSeconds(300))) { throw bad("ALLOCATION_TOO_FAR_IN_PAST"); }
        boolean available=db.exists("""
            select exists(select 1 from (
                select range_agg(tstzrange(starts_at,ends_at,'[)')) as coverage
                from medora.staff_schedule where facility_id=? and provider_id=? and kind='WORK'
            ) work where work.coverage @> tstzrange(?,?,'[)'))
            and exists(select 1 from medora.provider_service where facility_id=? and provider_id=? and service_id=?)
            and not exists(select 1 from medora.staff_schedule where provider_id=? and kind='ABSENCE' and starts_at<? and ends_at>?)
            and not exists(select 1 from medora.resource_booking where active and (resource_id=? or resource_id=?) and starts_at<? and ends_at>?
                and (procedure_order_id is null or procedure_order_id<>?))
            """,facility,r.staffId(),r.startsAt(),until,facility,r.staffId(),row.get("serviceId"),r.staffId(),until,r.startsAt(),
            r.staffId(),r.roomId(),until,r.startsAt(),id);
        if(!available) { throw conflict("SLOT_UNAVAILABLE"); }
        for(var resource:Map.of("PROVIDER",r.staffId(),"ROOM",r.roomId()).entrySet()) {
            db.update("""
                insert into medora.resource_booking(id,procedure_order_id,kind,resource_id,starts_at,ends_at) values(?,?,?,?,?,?)
                on conflict(procedure_order_id,kind) do update set resource_id=excluded.resource_id,starts_at=excluded.starts_at,ends_at=excluded.ends_at,active=true
                """,UUID.randomUUID(),id,resource.getKey(),resource.getValue(),r.startsAt(),until);
        }
        db.update("update medora.procedure_order set staff_id=?,room_id=?,starts_at=?,ends_at=?,reserved_until=?,status='SCHEDULED',resolution_reason=null,version=version+1 where id=?",
            r.staffId(),r.roomId(),r.startsAt(),end,until,id);
        event(facility,id,"ALLOCATED",r.reason()); return saveResult(facility,actor,"PROCEDURE_ALLOCATE",key,input,id);
    }
    public Map<String,Object> action(UUID facility,UUID id,String key,OrderAction r) {
        UUID actor=access.require(facility,r.action().equals("CANCEL")?"clinical.write":"procedure.execute");
        access.lock(facility); var row=order(facility,id);
        boolean clinician=r.action().equals("CANCEL");
        Map<String,Object> visit;
        if(clinician) { visit=assignedDoctor(facility,uuid(row,"encounterId")); }
        else {
            if(!actor.equals(row.get("staffId"))) { throw notAssigned(); }
            visit=db.one("select * from medora.encounter where id=? and facility_id=? for update",row.get("encounterId"),facility);
        }
        var input=Map.of("target",id,"input",r);
        var previous=dedup.previous(facility,actor,"PROCEDURE_ACTION",key,input);
        if (previous.isPresent()) return mutationResponse(facility,previous.get());
        editable(facility,visit); expected(row,r.version());
        switch(r.action()) {
            case "START" -> {
                state(row,"SCHEDULED");
                if(instant(row,"startsAt").isAfter(Instant.now()) || !instant(row,"endsAt").isAfter(Instant.now())) { throw conflict("OUTSIDE_ALLOCATED_SLOT"); }
                db.update("update medora.procedure_order set status='IN_PROGRESS',started_at=current_timestamp,version=version+1 where id=?",id);
            }
            case "COMPLETE" -> {
                state(row,"IN_PROGRESS"); if(optional(r.result())==null) { throw bad("SERVICE_RESULT_REQUIRED"); }
                db.update("update medora.procedure_order set status='COMPLETED',result=?,completed_at=current_timestamp,completed_by=?,version=version+1 where id=?",r.result(),access.actor(),id);
                release(id);
            }
            case "DELAY" -> {
                state(row,"SCHEDULED"); reason(r.reason());
                db.update("update medora.procedure_order set status='DELAYED',resolution_reason=?,version=version+1 where id=?",r.reason(),id); release(id);
            }
            case "CANCEL","NOT_PERFORMED" -> {
                if (clinician) state(row,"CREATED","PENDING_ALLOCATION","SCHEDULED","DELAYED");
                else state(row,"IN_PROGRESS");
                reason(r.reason());
                db.update("update medora.procedure_order set status=?,resolution_reason=?,version=version+1 where id=?",
                    r.action().equals("CANCEL")?"CANCELED":"NOT_PERFORMED",r.reason(),id); release(id);
            }
            default -> throw bad("INVALID_ACTION");
        }
        event(facility,id,r.action(),r.reason()); return saveResult(facility,actor,"PROCEDURE_ACTION",key,input,id);
    }
    public Map<String,Object> review(UUID facility,UUID id,String key,ReasonVersion r) {
        UUID actor=access.require(facility,"clinical.write"); access.lock(facility); var row=order(facility,id);
        var visit=assignedDoctor(facility,uuid(row,"encounterId")); var input=Map.of("target",id,"input",r);
        var previous=dedup.previous(facility,actor,"PROCEDURE_REVIEW",key,input);
        if (previous.isPresent()) return mutationResponse(facility,previous.get());
        editable(facility,visit);
        expected(row,r.version()); state(row,"COMPLETED","CANCELED","NOT_PERFORMED"); reason(r.reason());
        if(row.get("reviewedAt")!=null) { throw conflict("PROCEDURE_ALREADY_REVIEWED"); }
        db.update("update medora.procedure_order set reviewed_by=?,reviewed_at=current_timestamp,version=version+1 where id=?",access.actor(),id);
        UUID encounter=uuid(row,"encounterId");
        if(!db.exists("select exists(select 1 from medora.procedure_order where encounter_id=? and (status not in ('COMPLETED','CANCELED','NOT_PERFORMED') or reviewed_at is null))",encounter)) {
            db.update("update medora.encounter set status='IN_CONSULTATION',version=version+1 where id=? and status='AWAITING_SERVICE'",encounter);
        }
        event(facility,id,"RESULT_REVIEWED",r.reason()); return saveResult(facility,actor,"PROCEDURE_REVIEW",key,input,id);
    }
    private void release(UUID id) { db.update("update medora.resource_booking set active=false where procedure_order_id=?",id); }
    private void event(UUID facility,UUID id,String action,String reason) {
        db.update("insert into medora.procedure_event(id,order_id,actor_id,action,reason) values(?,?,?,?,?)",UUID.randomUUID(),id,access.actor(),action,reason);
        audit.record(access.actor(),facility,"PROCEDURE_"+action,"PROCEDURE_ORDER",id);
    }
}
