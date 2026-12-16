package vn.medora.api.governance;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import vn.medora.api.common.*;
import vn.medora.api.identity.AccountDtos.PageView;
import java.util.*;
import static vn.medora.api.common.ApiSupport.*;
import static vn.medora.api.scheduling.SchedulingService.expected;
import static vn.medora.api.governance.GovernanceDtos.*;

@Service @Transactional
public class NotificationService {
    private static final String DISPLAY = """
        select n.*,t.code as template_code,a.code as appointment_code,
            u.display_name as recipient_name,u.username as recipient_code
        from medora.notification n
        join medora.notification_template t on t.id=n.template_id and t.facility_id=n.facility_id
        join medora.appointment a on a.id=n.appointment_id and a.facility_id=n.facility_id
        join medora.user_account u on u.id=n.recipient_id
        """;
    private final Store db; private final ClinicAccess access; private final AuditService audit; private final RequestDeduplication dedup;
    public NotificationService(Store db,ClinicAccess access,AuditService audit,RequestDeduplication dedup) { this.db=db; this.access=access; this.audit=audit; this.dedup=dedup; }
    public List<Map<String,Object>> templates(UUID facility) {
        if(!access.permits(facility,"notification.manage")) { access.require(facility,"notification.send"); }
        return db.list("select * from medora.notification_template where facility_id=? order by code limit 100",facility);
    }
    public Map<String,Object> template(UUID facility,UUID id,TemplateInput r) {
        UUID actor=access.require(facility,"notification.manage"); access.lock(facility);
        access.requireFresh(facility,"notification.manage");
        if(id!=null) expected(db.one("select * from medora.notification_template where id=? and facility_id=?",id,facility),r.version());
        if(r.body().codePoints().anyMatch(point -> point == 0
            || point >= Character.MIN_SURROGATE && point <= Character.MAX_SURROGATE)) throw bad("INVALID_NOTIFICATION_BODY");
        String remaining=r.body().replace("{{appointmentId}}","\u0001").replace("{{startsAt}}","\u0001");
        if(remaining.contains("{")||remaining.contains("}") || r.body().contains("${") || r.body().contains("#{")) { throw bad("UNSUPPORTED_TEMPLATE_PLACEHOLDER"); }
        if(db.exists("select exists(select 1 from medora.notification_template where facility_id=? and code=? and (?::uuid is null or id<>?))",
            facility,r.code(),id,id)) throw conflict("NOTIFICATION_TEMPLATE_CODE_ALREADY_EXISTS");
        if(id==null) { id=UUID.randomUUID(); db.update("insert into medora.notification_template(id,facility_id,code,body,enabled) values(?,?,?,?,?)",id,facility,r.code(),r.body(),r.enabled()); }
        else {
            db.update("update medora.notification_template set code=?,body=?,enabled=?,version=version+1 where id=?",r.code(),r.body(),r.enabled(),id);
        }
        audit.record(actor,facility,"NOTIFICATION_TEMPLATE_SAVED","NOTIFICATION_TEMPLATE",id);
        return db.one("select * from medora.notification_template where id=?",id);
    }
    public Map<String,Object> queue(UUID facility,String key,NotifyInput r) {
        UUID actor=access.require(facility,"notification.send"); access.lock(facility);
        access.requireFresh(facility,"notification.send");
        var previous=dedup.previous(facility,actor,"NOTIFICATION",key,r); if(previous.isPresent()) { return previous.get(); }
        var template=db.one("select * from medora.notification_template where id=? and facility_id=? and enabled",r.templateId(),facility);
        var appointment=db.one("select * from medora.appointment where id=? and facility_id=?",r.appointmentId(),facility);
        if(!db.exists("""
            select exists(select 1 from medora.user_role_assignment a join medora.user_account u on u.id=a.user_account_id
            where a.facility_id=? and a.user_account_id=? and u.status='ACTIVE')
            """,facility,r.recipientId())) { throw bad("RECIPIENT_NOT_IN_FACILITY"); }
        String body=template.get("body").toString().replace("{{appointmentId}}",r.appointmentId().toString()).replace("{{startsAt}}",appointment.get("startsAt").toString());
        if(body.length()>2000) { throw bad("NOTIFICATION_TOO_LONG"); }
        UUID id=UUID.randomUUID(); db.update("insert into medora.notification(id,facility_id,template_id,appointment_id,recipient_id,body) values(?,?,?,?,?,?)",
            id,facility,r.templateId(),r.appointmentId(),r.recipientId(),body);
        audit.record(actor,facility,"NOTIFICATION_QUEUED","NOTIFICATION",id);
        return dedup.save(facility,actor,"NOTIFICATION",key,r,db.one(DISPLAY+" where n.id=? and n.facility_id=?",id,facility));
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> queueStatus(UUID facility,String key) {
        UUID actor=access.require(facility,"notification.send");
        var saved=dedup.completed(facility,actor,"NOTIFICATION",key);
        return saved.isEmpty()?Map.of("status","UNKNOWN"):Map.of("status","RECORDED","result",saved.get());
    }
    private void requireTemplates(UUID facility) {
        if(!access.permits(facility,"notification.manage")) access.require(facility,"notification.send");
    }
    public Map<String,Object> templateEntry(UUID facility,UUID id) {
        requireTemplates(facility);
        return db.one("select * from medora.notification_template where facility_id=? and id=?",facility,id);
    }
    private String query(String value) { return like(SearchTerms.prepare(value,160)); }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public PageView<Map<String,Object>> searchTemplates(UUID facility,GovernanceSearch r) {
        requireTemplates(facility);
        String state=optional(r.status());
        if(state!=null && !Set.of("ENABLED","DISABLED").contains(state)) throw bad("INVALID_INPUT");
        Boolean enabled=state==null?null:state.equals("ENABLED");
        var args=new ArrayList<Object>();
        Collections.addAll(args,facility,like(SearchTerms.prepare(r.q(),1,160)),enabled,enabled);
        return rows("select * from medora.notification_template", " where facility_id=? and lower(code) like ? escape '!' and (?::boolean is null or enabled=?)",
            args,r," order by code,id");
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public PageView<Map<String,Object>> search(UUID facility,GovernanceSearch r,boolean inbox) {
        if(inbox) member(facility); else access.require(facility,"notification.send");
        String state=optional(r.status());
        if(state!=null && !Set.of("PENDING","FAILED","DELIVERED").contains(state)) throw bad("INVALID_INPUT");
        String term=SearchTerms.prepare(r.q(),1,160),q=like(term);
        boolean searchPeople=term.isEmpty() || term.codePointCount(0,term.length())>=2;
        var args=new ArrayList<Object>(List.of(facility,q,q,searchPeople,q,q));
        String where=" where n.facility_id=? and (lower(t.code) like ? escape '!' or lower(a.code) like ? escape '!' or "
            +"(? and ("+SearchTerms.foldedColumn("u.display_name")+" like ? escape '!' or lower(u.username) like ? escape '!')))";
        if(inbox) { where+=" and n.recipient_id=? and n.status='DELIVERED'"; args.add(access.actor()); }
        if(state!=null) { where+=" and n.status=?"; args.add(state); }
        return rows(DISPLAY,where,args,r," order by n.created_at desc,n.id");
    }
    private PageView<Map<String,Object>> rows(String select,String where,List<Object> args,GovernanceSearch r,String order) {
        int page=r.page()==null?0:r.page(),size=r.size()==null?20:r.size(); page(page,size,"id");
        long total=((Number)db.one("select count(*) as total from ("+select+where+") scoped",args.toArray()).get("total")).longValue();
        var paged=new ArrayList<>(args); Collections.addAll(paged,size,(long)page*size);
        return new PageView<>(db.list(select+where+order+" limit ? offset ?",paged.toArray()),page,size,total);
    }
    public Map<String,Object> entry(UUID facility,UUID id,boolean inbox) {
        if(inbox) {
            member(facility);
            return db.one(DISPLAY+" where n.facility_id=? and n.id=? and n.recipient_id=? and n.status='DELIVERED'",facility,id,access.actor());
        }
        access.require(facility,"notification.send");
        return db.one(DISPLAY+" where n.facility_id=? and n.id=?",facility,id);
    }
    public List<Map<String,Object>> references(UUID facility,String kind,AuditReferenceSearch r) {
        UUID actor=access.require(facility,"notification.send"); String q=query(r.q());
        List<Map<String,Object>> result;
        if(kind.equals("recipients")) {
            result=db.list("""
                select u.id,u.display_name as name,u.username as code from medora.user_account u
                where u.status='ACTIVE' and exists(select 1 from medora.user_role_assignment a where a.facility_id=? and a.user_account_id=u.id)
                and (
                """+SearchTerms.foldedColumn("u.display_name")+" like ? escape '!' or lower(u.username) like ? escape '!') order by u.display_name,u.id limit 20",facility,q,q);
        } else if(kind.equals("appointments")) {
            // Scheduling metadata only: no patient identifiers, clinical content or account directory.
            result=db.list("select a.id,a.code,a.starts_at as name from medora.appointment a where a.facility_id=? and lower(a.code) like ? escape '!' order by a.starts_at desc,a.id limit 20",facility,q);
        } else throw bad("INVALID_INPUT");
        audit.record(actor,facility,"NOTIFICATION_REFERENCE_SEARCH","FACILITY",facility);
        return result;
    }
    private void member(UUID facility) {
        if(!db.exists("select exists(select 1 from medora.user_role_assignment a join medora.facility f on f.id=a.facility_id and f.enabled where a.facility_id=? and a.user_account_id=?)",facility,access.actor())) {
            throw new org.springframework.security.access.AccessDeniedException("FORBIDDEN");
        }
    }
    public List<Map<String,Object>> inbox(UUID facility,int page,int size) {
        member(facility); page(page,size,"id");
        return db.list("select * from medora.notification where facility_id=? and recipient_id=? and status='DELIVERED' order by created_at desc,id limit ? offset ?",facility,access.actor(),size,(long)page*size);
    }
    public Map<String,Object> read(UUID facility,UUID id) {
        member(facility);
        UUID actor=access.actor();
        db.one("select id from medora.notification where id=? and facility_id=? and recipient_id=? and status='DELIVERED' for update",id,facility,actor);
        access.freshActor(); member(facility);
        int changed=db.update("update medora.notification set read_at=current_timestamp where id=? and facility_id=? and recipient_id=? and status='DELIVERED' and read_at is null",id,facility,actor);
        if(changed==1) audit.record(actor,facility,"NOTIFICATION_READ","NOTIFICATION",id);
        return db.one(DISPLAY+" where n.id=? and n.facility_id=? and n.recipient_id=?",id,facility,actor);
    }
    public List<Map<String,Object>> status(UUID facility,int page,int size) {
        access.require(facility,"notification.send"); page(page,size,"id");
        return db.list("select * from medora.notification where facility_id=? order by created_at desc,id limit ? offset ?",facility,size,(long)page*size);
    }
}
