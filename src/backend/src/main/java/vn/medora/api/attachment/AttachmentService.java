package vn.medora.api.attachment;

import jakarta.validation.constraints.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import vn.medora.api.common.*;
import vn.medora.api.identity.AccountDtos.PageView;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.security.*;
import java.util.*;

import static vn.medora.api.common.ApiSupport.*;
import static vn.medora.api.common.SqlRows.*;
import static vn.medora.api.common.ClinicAccess.*;
import static vn.medora.api.scheduling.SchedulingService.expected;

@Service
@Transactional
public class AttachmentService {
    private static final Logger LOG = LoggerFactory.getLogger(AttachmentService.class);
    private static final String DISPLAY = """
        select a.*,reference.code as encounter_code,patient.full_name as patient_name,
            patient.code as patient_code,assigned.code as order_code,
            uploader.display_name as uploaded_by_name,uploader.username as uploaded_by_code,
            visit.doctor_id as scope_doctor_id,visit.nurse_id as scope_nurse_id,
            visit.status as scope_encounter_status,patient.merged_into_id as scope_merged_into_id,
            assigned.id as scope_order_id,assigned.staff_id as scope_staff_id,
            assigned.status as scope_order_status
        from medora.attachment a
        join medora.encounter visit on visit.id=a.encounter_id and visit.facility_id=a.facility_id
        join medora.encounter_reference reference on reference.encounter_id=visit.id and reference.facility_id=a.facility_id
        join medora.patient patient on patient.id=visit.patient_id and patient.facility_id=a.facility_id
        left join medora.procedure_order_display assigned on assigned.id=a.order_id
            and assigned.facility_id=a.facility_id and assigned.encounter_id=visit.id
        join medora.user_account uploader on uploader.id=a.uploaded_by
        """;
    private static final String CARE_FILTER = """
        ((? and (visit.doctor_id=? or visit.nurse_id=?)) or (? and assigned.staff_id=?))
        """;
    private static final Set<String> TECHNICIAN_WRITABLE = Set.of("SCHEDULED", "IN_PROGRESS");
    private static final Map<String,String> EXTENSIONS = Map.of(
        "application/pdf", ".pdf", "image/png", ".png", "image/jpeg", ".jpg", "text/plain", ".txt");

    private final Store db;
    private final ClinicAccess access;
    private final AuditService audit;
    private final BlobStorage storage;

    public AttachmentService(Store db, ClinicAccess access, AuditService audit, BlobStorage storage) {
        this.db = db;
        this.access = access;
        this.audit = audit;
        this.storage = storage;
    }

    public record SearchInput(@Size(max=640) String q, UUID encounterId,
        @PositiveOrZero Integer page, @Min(1) @Max(100) Integer size, Boolean openOnly) { }

    // Resolve current permissions once per request, rather than once for each file in a page.
    private record CareRights(UUID actor, boolean clinical, boolean technician, boolean write) { }

    private CareRights requireCare(UUID facility, boolean writing) {
        UUID actor = access.require(facility, writing ? "attachment.write" : "attachment.read");
        boolean clinical = access.permits(facility, "clinical.read");
        boolean technician = access.permits(facility, "procedure.execute");
        if (!clinical && !technician) throw new AccessDeniedException("CARE_ROLE_REQUIRED");
        return new CareRights(actor, clinical, technician, writing || access.permits(facility, "attachment.write"));
    }

    private ResponseStatusException denied(String code) {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, code);
    }

    private boolean clinical(CareRights rights, Object doctor, Object nurse) {
        return rights.clinical() && (rights.actor().equals(doctor) || rights.actor().equals(nurse));
    }

    private boolean clinical(Map<String,Object> row, CareRights rights) {
        return clinical(rights, row.get("scopeDoctorId"), row.get("scopeNurseId"));
    }

    private boolean technician(Map<String,Object> row, CareRights rights) {
        return rights.technician() && rights.actor().equals(row.get("scopeStaffId"));
    }

    private Map<String,Object> raw(UUID facility, UUID id) {
        return db.one(DISPLAY + " where a.id=? and a.facility_id=?", id, facility);
    }

    private void readable(Map<String,Object> row, CareRights rights) {
        if (row.get("orderId") != null && row.get("scopeOrderId") == null) throw missing();
        if (clinical(row, rights) || technician(row, rights)) return;
        throw denied("ATTACHMENT_NOT_ASSIGNED");
    }

    private void writableContext(UUID facility, UUID encounter, UUID order, CareRights rights) {
        var visit = db.one("select * from medora.encounter where id=? and facility_id=? for update", encounter, facility);
        boolean clinician = clinical(rights, visit.get("doctorId"), visit.get("nurseId"));
        if (!clinician && !rights.technician()) throw denied("ATTACHMENT_NOT_ASSIGNED");
        if (!clinician && order == null) throw denied("ORDER_ATTACHMENT_REQUIRED");
        Map<String,Object> assigned = null;
        if (order != null) {
            assigned = db.one("select * from medora.procedure_order where id=? and facility_id=? and encounter_id=? for update", order, facility, encounter);
            if (!clinician && !rights.actor().equals(assigned.get("staffId"))) throw denied("ATTACHMENT_NOT_ASSIGNED");
        }
        access.open(visit);
        access.activePatient(facility, uuid(visit, "patientId"));
        if (!clinician) state(assigned, "SCHEDULED", "IN_PROGRESS");
    }

    private Map<String,Object> view(Map<String,Object> row, CareRights rights) {
        var result = new LinkedHashMap<>(row);
        boolean writableVisit = !"COMPLETED".equals(row.get("scopeEncounterStatus")) && row.get("scopeMergedIntoId") == null;
        boolean canArchive = rights.write() && !Boolean.TRUE.equals(row.get("archived")) && writableVisit
            && (clinical(row, rights) || technician(row, rights) && TECHNICIAN_WRITABLE.contains(row.get("scopeOrderStatus")));
        result.keySet().removeIf(key -> key.startsWith("scope") || key.equals("storageKey"));
        result.put("canArchive", canArchive);
        return result;
    }

    private List<Map<String,Object>> views(List<Map<String,Object>> rows, CareRights rights) {
        return rows.stream().map(row -> view(row, rights)).toList();
    }

    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public PageView<Map<String,Object>> search(UUID facility, SearchInput input) {
        var rights = requireCare(facility, false);
        int page = input.page() == null ? 0 : input.page(), size = input.size() == null ? 20 : input.size();
        page(page, size, "id");
        String query = like(SearchTerms.prepare(input.q(), 160));
        String predicate = " where a.facility_id=? and not a.archived and (a.order_id is null or assigned.id is not null) and "
            + CARE_FILTER + """
            and (?::uuid is null or a.encounter_id=?)
            and (
            """ + SearchTerms.foldedColumn("a.filename") + """
             like ? escape '!' or patient.normalized_name like ? escape '!'
             or lower(reference.code) like ? escape '!' or lower(assigned.code) like ? escape '!')
            """;
        var args = new ArrayList<Object>();
        Collections.addAll(args, facility, rights.clinical(), rights.actor(), rights.actor(), rights.technician(), rights.actor(),
            input.encounterId(), input.encounterId(), query, query, query, query);
        long total = number(db.one("select count(*) as total from (" + DISPLAY + predicate + ") scoped", args.toArray()), "total");
        Collections.addAll(args, size, (long)page * size);
        var rows = db.list(DISPLAY + predicate + " order by a.uploaded_at desc,a.id limit ? offset ?", args.toArray());
        audit.record(rights.actor(), facility, "ATTACHMENTS_SEARCH", "FACILITY", facility);
        return new PageView<>(views(rows, rights), page, size, total);
    }

    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public PageView<Map<String,Object>> contexts(UUID facility, SearchInput input) {
        boolean writing = Boolean.TRUE.equals(input.openOnly());
        var rights = requireCare(facility, writing);
        if (writing && !rights.clinical()) access.require(facility, "clinical.read");
        int page = input.page() == null ? 0 : input.page(), size = input.size() == null ? 20 : input.size();
        page(page, size, "id");
        String query = like(SearchTerms.prepare(input.q(), 160));
        String selection = """
            select visit.id,reference.code,patient.full_name as patient_name,patient.code as patient_code,visit.status
            from medora.encounter visit
            join medora.encounter_reference reference on reference.encounter_id=visit.id and reference.facility_id=visit.facility_id
            join medora.patient patient on patient.id=visit.patient_id and patient.facility_id=visit.facility_id
            where visit.facility_id=? and ((? and (visit.doctor_id=? or visit.nurse_id=?))
                or (? and exists(select 1 from medora.procedure_order assigned
                    where assigned.facility_id=visit.facility_id and assigned.encounter_id=visit.id and assigned.staff_id=?)))
            and (not ? or (visit.status<>'COMPLETED' and patient.merged_into_id is null))
            and (patient.normalized_name like ? escape '!' or lower(reference.code) like ? escape '!')
            """;
        Object[] args = {facility, rights.clinical(), rights.actor(), rights.actor(), rights.technician() && !writing,
            rights.actor(), writing, query, query};
        long total = number(db.one("select count(*) as total from (" + selection + ") scoped", args), "total");
        var paged = new ArrayList<Object>(Arrays.asList(args));
        Collections.addAll(paged, size, (long)page * size);
        var rows = db.list(selection + " order by visit.created_at desc,visit.id limit ? offset ?", paged.toArray());
        audit.record(rights.actor(), facility, "ATTACHMENT_CONTEXT_SEARCH", "FACILITY", facility);
        return new PageView<>(rows, page, size, total);
    }

    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public List<Map<String,Object>> list(UUID facility, UUID encounter, int page, int size) {
        var rights = requireCare(facility, false);
        page(page, size, "id");
        var visit = db.one("select doctor_id,nurse_id from medora.encounter where id=? and facility_id=?", encounter, facility);
        if (!clinical(rights, visit.get("doctorId"), visit.get("nurseId")) && !(rights.technician() && db.exists("""
            select exists(select 1 from medora.procedure_order where facility_id=? and encounter_id=? and staff_id=?)
            """, facility, encounter, rights.actor()))) throw denied("ATTACHMENT_NOT_ASSIGNED");
        var rows = db.list(DISPLAY + " where a.facility_id=? and a.encounter_id=? and not a.archived and (a.order_id is null or assigned.id is not null) and " + CARE_FILTER
            + " order by a.uploaded_at desc,a.id limit ? offset ?", facility, encounter,
            rights.clinical(), rights.actor(), rights.actor(), rights.technician(), rights.actor(), size, (long)page * size);
        audit.record(rights.actor(), facility, "ATTACHMENTS_READ", "ENCOUNTER", encounter);
        return views(rows, rights);
    }

    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> get(UUID facility, UUID id) {
        var rights = requireCare(facility, false);
        var row = raw(facility, id);
        readable(row, rights);
        audit.record(rights.actor(), facility, "ATTACHMENT_METADATA_READ", "ATTACHMENT", id);
        return view(row, rights);
    }

    private String hash(byte[] data) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)); }
        catch (NoSuchAlgorithmException exception) { throw new IllegalStateException(exception); }
    }

    private String filename(String original) {
        String name = Objects.toString(original, "attachment").replace('\\', '_').replace('/', '_')
            .replaceAll("[\\p{Cntrl}\\p{Cf}]", "_").strip();
        if (name.isEmpty()) return "attachment";
        if (name.codePointCount(0, name.length()) > 200) name = name.substring(name.offsetByCodePoints(name.length(), -200));
        return name;
    }

    private boolean startsWithMarkup(String text) {
        for (int offset = 0; offset < text.length();) {
            int point = text.codePointAt(offset);
            if (!Character.isWhitespace(point) && !Character.isSpaceChar(point)
                && !Character.isISOControl(point) && Character.getType(point) != Character.FORMAT) return point == '<';
            offset += Character.charCount(point);
        }
        return false;
    }

    private String media(byte[] bytes, String declared) {
        String type;
        try {
            var parsed = MediaType.parseMediaType(Objects.toString(declared, ""));
            type = (parsed.getType() + "/" + parsed.getSubtype()).toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException exception) { throw bad("UNSUPPORTED_FILE_CONTENT"); }
        if (type.equals("application/pdf") && bytes.length >= 5
            && new String(bytes, 0, 5, StandardCharsets.US_ASCII).equals("%PDF-")) return type;
        if (type.equals("image/png") && bytes.length >= 8
            && Arrays.equals(Arrays.copyOf(bytes, 8), new byte[]{(byte)137,80,78,71,13,10,26,10})) return type;
        if (type.equals("image/jpeg") && bytes.length >= 3
            && (bytes[0] & 255) == 255 && (bytes[1] & 255) == 216 && (bytes[2] & 255) == 255) return type;
        if (type.equals("text/plain")) {
            try {
                String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
                if (text.indexOf(0) < 0 && !startsWithMarkup(text)) return type;
            } catch (CharacterCodingException ignored) { }
        }
        throw bad("UNSUPPORTED_FILE_CONTENT");
    }

    private void size(int bytes) {
        if (bytes == 0) throw bad("FILE_SIZE_OUT_OF_RANGE");
        if (bytes > BlobStorage.MAX_BYTES) throw new ResponseStatusException(HttpStatus.valueOf(413), "FILE_SIZE_OUT_OF_RANGE");
    }

    public Map<String,Object> upload(UUID facility, UUID encounter, UUID order, MultipartFile file) {
        var rights = requireCare(facility, true);
        access.lock(facility);
        writableContext(facility, encounter, order, rights);
        if (file.getSize() > BlobStorage.MAX_BYTES) throw new ResponseStatusException(HttpStatus.valueOf(413), "FILE_SIZE_OUT_OF_RANGE");
        UUID id = UUID.randomUUID();
        String key = id + ".blob";
        try {
            byte[] data;
            try (var input = file.getInputStream()) { data = input.readNBytes(BlobStorage.MAX_BYTES + 1); }
            size(data.length);
            String type = media(data, file.getContentType()), digest = hash(data);
            storage.put(key, data, type);
            // Only a successful new put owns this key. An unknown commit outcome must retain its bytes.
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCompletion(int status) {
                    if (status == STATUS_ROLLED_BACK) storage.removeUncommitted(key);
                }
            });
            db.update("""
                insert into medora.attachment(id,facility_id,encounter_id,order_id,filename,media_type,byte_size,sha256,storage_key,uploaded_by)
                values(?,?,?,?,?,?,?,?,?,?)
                """, id, facility, encounter, order, filename(file.getOriginalFilename()), type, data.length, digest, key, rights.actor());
        } catch (IOException | software.amazon.awssdk.core.exception.SdkException exception) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "PRIVATE_STORAGE_UNAVAILABLE");
        }
        audit.record(rights.actor(), facility, "ATTACHMENT_UPLOADED", "ATTACHMENT", id);
        return view(raw(facility, id), rights);
    }

    private String downloadFilename(String original, String mediaType) throws IOException {
        String extension = EXTENSIONS.get(mediaType);
        if (extension == null) throw new IOException("Unsupported stored media type");
        String name = filename(original).replaceAll("[<>:\"|?*;]", "_");
        int dot = name.lastIndexOf('.');
        if (dot > 0) name = name.substring(0, dot);
        name = name.replaceAll("[. ]+$", "");
        return (name.isBlank() ? "attachment" : name) + extension;
    }

    public record Download(byte[] bytes, String mediaType, String filename) { }

    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public Download download(UUID facility, UUID id) {
        var rights = requireCare(facility, false);
        var row = raw(facility, id);
        readable(row, rights);
        if (Boolean.TRUE.equals(row.get("archived"))) throw missing();
        try {
            byte[] bytes = storage.get((String)row.get("storageKey"));
            if (bytes.length != number(row, "byteSize") || !hash(bytes).equals(row.get("sha256"))) {
                // No filename, patient context, object key, hash or exception message enters the log.
                LOG.warn("Private attachment integrity verification failed");
                throw new IOException("Object integrity mismatch");
            }
            String type = (String)row.get("mediaType");
            String name = downloadFilename((String)row.get("filename"), type);
            audit.record(rights.actor(), facility, "ATTACHMENT_DOWNLOADED", "ATTACHMENT", id);
            return new Download(bytes, type, name);
        } catch (IOException | software.amazon.awssdk.core.exception.SdkException exception) {
            LOG.warn("Private attachment download unavailable type={}", exception.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "PRIVATE_STORAGE_UNAVAILABLE");
        }
    }

    private boolean reasonPadding(int point) {
        return Character.isWhitespace(point) || Character.isSpaceChar(point)
            || Character.isISOControl(point) || Character.getType(point) == Character.FORMAT;
    }

    private String archiveReason(String value) {
        reason(value);
        if (value.indexOf(0) >= 0) throw bad("INVALID_INPUT");
        int start = 0, end = value.length();
        while (start < end && reasonPadding(value.codePointAt(start))) {
            start += Character.charCount(value.codePointAt(start));
        }
        while (end > start && reasonPadding(value.codePointBefore(end))) {
            end -= Character.charCount(value.codePointBefore(end));
        }
        if (start == end) throw bad("REASON_REQUIRED");
        return value.substring(start, end);
    }

    public Map<String,Object> archive(UUID facility, UUID id, Long version, String reason) {
        var rights = requireCare(facility, true);
        access.lock(facility);
        var row = raw(facility, id);
        readable(row, rights);
        writableContext(facility, uuid(row, "encounterId"), uuid(row, "orderId"), rights);
        if (Boolean.TRUE.equals(row.get("archived"))) throw conflict("ATTACHMENT_ALREADY_ARCHIVED");
        expected(row, version);
        String normalizedReason = archiveReason(reason);
        int changed = db.update("""
            update medora.attachment set archived=true,archive_reason=?,version=version+1
            where id=? and facility_id=? and version=? and not archived
            """, normalizedReason, id, facility, version);
        if (changed != 1) throw conflict("STALE_VERSION");
        audit.record(rights.actor(), facility, "ATTACHMENT_ARCHIVED", "ATTACHMENT", id);
        return view(raw(facility, id), rights);
    }
}
