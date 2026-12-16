package vn.medora.api.scheduling;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import vn.medora.api.common.AuditService;
import vn.medora.api.identity.PermissionGuard;
import vn.medora.api.common.SearchTerms;
import java.util.*;
import static vn.medora.api.common.ApiSupport.bad;
import static vn.medora.api.common.SqlRows.MAPPER;

/** Minimal operational choices; never exposes the account-administration directory. */
@RestController
@RequestMapping("/api/facilities/{facility}/scheduling-references")
@Transactional(readOnly = true)
public class SchedulingReferenceController {
    private final JdbcTemplate jdbc;
    private final PermissionGuard guard;
    private final AuditService audit;

    public SchedulingReferenceController(JdbcTemplate jdbc, PermissionGuard guard, AuditService audit) {
        this.jdbc = jdbc;
        this.guard = guard;
        this.audit = audit;
    }

    @GetMapping("/staff")
    @Transactional
    public List<Map<String, Object>> staff(@PathVariable UUID facility, @RequestParam String role,
        @RequestParam(defaultValue = "") String q, @RequestParam(required = false) UUID serviceId) {
        if (!q.isBlank()) {
            throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.BAD_REQUEST, "SEARCH_BODY_REQUIRED");
        }
        return findStaff(facility, role, q, serviceId);
    }

    public record StaffSearch(String role, String q, UUID serviceId) { }

    @PostMapping("/staff/search")
    @Transactional
    public List<Map<String, Object>> staffSearch(@PathVariable UUID facility, @RequestBody StaffSearch request) {
        return findStaff(facility, request.role(), request.q(), request.serviceId());
    }

    private List<Map<String, Object>> findStaff(UUID facility, String role, String q, UUID serviceId) {
        var actor = guard.require(facility, "schedule.read");
        if (role == null || !Set.of("DOCTOR", "NURSE", "TECHNICIAN", "SERVICE_STAFF", "PHARMACIST").contains(role)) {
            throw bad("INVALID_INPUT");
        }
        if (role.equals("PHARMACIST")) { guard.require(facility, "clinical.write"); }
        q = SearchTerms.prepare(q, 80);
        String query = vn.medora.api.common.ApiSupport.like(q);
        var result = jdbc.query("""
            select u.id, u.display_name as name, u.username as code
            from medora.user_account u
            where u.status='ACTIVE' and exists (
                select 1 from medora.user_role_assignment a
                join medora.facility f on f.id=a.facility_id and f.enabled
                where a.user_account_id=u.id and a.facility_id=?
                and (a.role_code=? or (?='SERVICE_STAFF' and a.role_code in ('DOCTOR','TECHNICIAN'))))
            and (
            """ + SearchTerms.foldedColumn("u.display_name") + " like ? escape '!' or lower(u.username) like ? escape '!') " + """
            and (?::uuid is null or exists (
                select 1 from medora.provider_service ps
                join medora.clinic_service s on s.id=ps.service_id and s.enabled
                where ps.facility_id=? and ps.provider_id=u.id and ps.service_id=?))
            order by u.display_name, u.username limit 20
            """, MAPPER, facility, role, role, query, query, serviceId, facility, serviceId);
        // Search content is not recorded: it may contain personal information.
        audit.record(actor.getId(), facility, "SCHEDULING_STAFF_LOOKUP", "FACILITY", facility);
        return result;
    }

    @GetMapping("/services")
    public List<Map<String, Object>> services(@PathVariable UUID facility,
        @RequestParam(required = false) UUID providerId,@RequestParam(defaultValue="") String q) {
        guard.require(facility, "schedule.read");
        String query=vn.medora.api.common.ApiSupport.like(SearchTerms.prepare(q,80));
        return jdbc.query("""
            select s.id, s.code, s.name, s.duration_minutes, s.buffer_minutes
            from medora.clinic_service s where s.facility_id=? and s.enabled
            and (?::uuid is null or exists (
                select 1 from medora.provider_service ps
                join medora.user_account u on u.id=ps.provider_id and u.status='ACTIVE'
                where ps.facility_id=s.facility_id and ps.service_id=s.id and ps.provider_id=?
                and exists (select 1 from medora.user_role_assignment a
                    where a.user_account_id=u.id and a.facility_id=s.facility_id
                    and a.role_code in ('DOCTOR','TECHNICIAN'))))
            and (lower(s.code) like ? escape '!' or
            """+SearchTerms.foldedColumn("s.name")+" like ? escape '!') order by s.code limit 100",
            MAPPER, facility, providerId, providerId,query,query);
    }

    @GetMapping("/rooms")
    public List<Map<String, Object>> rooms(@PathVariable UUID facility,
        @RequestParam(required = false) UUID serviceId,@RequestParam(defaultValue="") String q) {
        guard.require(facility, "schedule.read");
        String query=vn.medora.api.common.ApiSupport.like(SearchTerms.prepare(q,80));
        return jdbc.query("""
            select r.id, r.code, r.name, r.room_type
            from medora.room r where r.facility_id=? and r.enabled
            and (?::uuid is null or exists (
                select 1 from medora.clinic_service s
                where s.id=? and s.facility_id=r.facility_id and s.enabled
                and (nullif(btrim(s.required_room_type),'') is null
                    or upper(btrim(s.required_room_type))=upper(btrim(r.room_type)))
                and array(select upper(btrim(item)) from unnest(regexp_split_to_array(r.equipment, E'[,\\r\\n]+')) item
                    where btrim(item)<>'') @>
                    array(select upper(btrim(item)) from unnest(regexp_split_to_array(s.required_equipment, E'[,\\r\\n]+')) item
                    where btrim(item)<>'')))
            and (lower(r.code) like ? escape '!' or
            """+SearchTerms.foldedColumn("r.name")+" like ? escape '!') order by r.code limit 100",
            MAPPER, facility, serviceId, serviceId,query,query);
    }
}
