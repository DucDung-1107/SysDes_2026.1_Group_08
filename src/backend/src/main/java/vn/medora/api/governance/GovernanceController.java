package vn.medora.api.governance;

import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;
import vn.medora.api.finance.FinanceDtos.PolicyInput;
import vn.medora.api.identity.AccountDtos.PageView;
import java.time.Instant;
import java.util.*;
import static vn.medora.api.governance.GovernanceDtos.*;

@RestController @RequestMapping("/api/facilities/{facility}")
public class GovernanceController {
    private final GovernanceService service;
    private final AuditQueryService auditQueries;
    public GovernanceController(GovernanceService service, AuditQueryService auditQueries) { this.service=service; this.auditQueries=auditQueries; }
    @PutMapping("/diagnosis-catalog") public Map<String,Object> diagnosis(@PathVariable UUID facility,@Valid @RequestBody DiagnosisInput r) { return service.diagnosis(facility,r); }
    @PostMapping("/diagnosis-catalog") public Map<String,Object> createDiagnosis(@PathVariable UUID facility,@Valid @RequestBody DiagnosisInput r) { return service.createDiagnosis(facility,r); }
    @PostMapping("/diagnosis-catalog/search") public PageView<Map<String,Object>> searchDiagnoses(@PathVariable UUID facility,@Valid @RequestBody DiagnosisSearch r) { return service.searchDiagnoses(facility,r); }
    @GetMapping("/diagnosis-catalog/entry") public Map<String,Object> diagnosisEntry(@PathVariable UUID facility,@RequestParam @jakarta.validation.constraints.Pattern(regexp="[A-Z0-9._-]{1,32}") String code) { return service.diagnosisEntry(facility,code); }
    @PutMapping("/diagnosis-catalog/entry") public Map<String,Object> updateDiagnosis(@PathVariable UUID facility,@RequestParam @jakarta.validation.constraints.Pattern(regexp="[A-Z0-9._-]{1,32}") String code,@Valid @RequestBody DiagnosisUpdate r) { return service.updateDiagnosis(facility,code,r); }
    @GetMapping("/clinic-policy") public Map<String,Object> policy(@PathVariable UUID facility) { return service.policy(facility); }
    @PutMapping("/clinic-policy") public Map<String,Object> policy(@PathVariable UUID facility,@Valid @RequestBody PolicyInput r) { return service.policy(facility,r); }
    @PostMapping("/merge-requests") public Map<String,Object> merge(@PathVariable UUID facility,@RequestHeader(value="Idempotency-Key",required=false) String key,@Valid @RequestBody MergeInput r) { return service.mergeRequest(facility,key,r); }
    @GetMapping("/merge-requests") public List<Map<String,Object>> merges(@PathVariable UUID facility,@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size) { return service.merges(facility,page,size); }
    @PostMapping("/merge-requests/search") public PageView<Map<String,Object>> searchMerges(@PathVariable UUID facility,@Valid @RequestBody GovernanceSearch r) { return service.searchMerges(facility,r); }
    @GetMapping("/merge-requests/{id}") public Map<String,Object> merge(@PathVariable UUID facility,@PathVariable UUID id) { return service.merge(facility,id); }
    @GetMapping("/merge-requests/requests/{key}") public Map<String,Object> mergeRequestStatus(@PathVariable UUID facility,@PathVariable String key) { return service.mergeRequestStatus(facility,key); }
    @GetMapping("/merge-requests/{id}/decision-requests/{key}") public Map<String,Object> mergeDecisionStatus(@PathVariable UUID facility,@PathVariable UUID id,@PathVariable String key) { return service.mergeDecisionStatus(facility,id,key); }
    @PostMapping("/merge-requests/{id}/decision") public Map<String,Object> decide(@PathVariable UUID facility,@PathVariable UUID id,@RequestHeader(value="Idempotency-Key",required=false) String key,@Valid @RequestBody Decision r) { return service.decideMerge(facility,id,key,r); }
    @PostMapping("/encounters/{encounter}/discharge-requests") public Map<String,Object> discharge(@PathVariable UUID facility,@PathVariable UUID encounter,@RequestHeader(value="Idempotency-Key",required=false) String key,@Valid @RequestBody Reason r) { return service.discharge(facility,encounter,key,r); }
    @GetMapping("/encounters/{encounter}/discharge-requests/{key}") public Map<String,Object> dischargeRequestStatus(@PathVariable UUID facility,@PathVariable UUID encounter,@PathVariable String key) { return service.dischargeRequestStatus(facility,encounter,key); }
    @PostMapping("/discharge-requests/search") public PageView<Map<String,Object>> searchDischarges(@PathVariable UUID facility,@Valid @RequestBody GovernanceSearch r) { return service.searchDischarges(facility,r); }
    @GetMapping("/discharge-requests/{id}") public Map<String,Object> discharge(@PathVariable UUID facility,@PathVariable UUID id) { return service.getDischarge(facility,id); }
    @GetMapping("/discharge-requests/{id}/decision-requests/{key}") public Map<String,Object> dischargeDecisionStatus(@PathVariable UUID facility,@PathVariable UUID id,@PathVariable String key) { return service.dischargeDecisionStatus(facility,id,key); }
    @PostMapping("/discharge-requests/{id}/decision") public Map<String,Object> dischargeDecision(@PathVariable UUID facility,@PathVariable UUID id,@RequestHeader(value="Idempotency-Key",required=false) String key,@Valid @RequestBody DischargeDecision r) { return service.decideDischarge(facility,id,key,r); }
    @PostMapping("/audit-events/search") public AuditPage searchAudits(@PathVariable UUID facility,@Valid @RequestBody AuditSearch r) { return auditQueries.search(facility,r); }
    @GetMapping("/audit-events/{key}") public Map<String,Object> auditEntry(@PathVariable UUID facility,@PathVariable String key) { return auditQueries.entry(facility,key); }
    @PostMapping("/audit-references/{kind}/search") public List<Map<String,Object>> auditReferences(@PathVariable UUID facility,@PathVariable String kind,@Valid @RequestBody AuditReferenceSearch r) { return auditQueries.references(facility,kind,r); }
    @PostMapping("/patient-audit/search") public AuditPage searchPatientAudit(@PathVariable UUID facility,@Valid @RequestBody PatientAuditSearch r) { return auditQueries.patient(facility,r); }
    @GetMapping("/audit-events") public List<Map<String,Object>> audits(@PathVariable UUID facility,@RequestParam Instant from,@RequestParam Instant to,
        @RequestParam(required=false) UUID actor,@RequestParam(required=false) UUID target,@RequestParam(required=false) String action,
        @RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size) { return auditQueries.legacy(facility,from,to,actor,target,action,page,size); }
    @GetMapping("/patients/{patient}/audit-events") public List<Map<String,Object>> patientAudit(@PathVariable UUID facility,@PathVariable UUID patient,@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size) { return auditQueries.legacyPatient(facility,patient,page,size); }
}
