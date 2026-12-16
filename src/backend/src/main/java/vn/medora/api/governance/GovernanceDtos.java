package vn.medora.api.governance;

import jakarta.validation.constraints.*;
import java.util.UUID;
import java.time.Instant;

public final class GovernanceDtos {
    private GovernanceDtos() { }
    public record GovernanceSearch(@Size(max=640) String q,@Size(max=24) String status,
        @PositiveOrZero Integer page,@Min(1) @Max(100) Integer size) { }
    public record MergeInput(@NotNull UUID sourceId,@NotNull UUID targetId,@NotBlank @Size(max=2000) String reason) { }
    public record Decision(@NotNull @PositiveOrZero Long version,@NotNull @Pattern(regexp="APPROVE|REJECT") String action,
        @NotNull Boolean identityVerified,@NotBlank @Size(max=2000) String reason) { }
    public record Reason(@NotBlank @Size(max=2000) String reason) { }
    public record DischargeDecision(@NotNull @PositiveOrZero Long version,@NotNull @Pattern(regexp="APPROVE|REJECT") String action,
        @NotBlank @Size(max=2000) String reason) { }
    public record TemplateInput(@NotBlank @Pattern(regexp="[A-Z0-9_-]{1,40}") String code,
        @NotBlank @Size(max=2000) String body,@NotNull Boolean enabled,@PositiveOrZero Long version) { }
    public record TemplateUpdate(@NotBlank @Pattern(regexp="[A-Z0-9_-]{1,40}") String code,
        @NotBlank @Size(max=2000) String body,@NotNull Boolean enabled,@NotNull @PositiveOrZero Long version) { }
    public record NotifyInput(@NotNull UUID templateId,@NotNull UUID appointmentId,@NotNull UUID recipientId) { }
    public record DiagnosisInput(@NotBlank @Pattern(regexp="[A-Z0-9._-]{1,32}") String code,
        @NotBlank @Size(max=800) String name,@NotNull Boolean enabled,
        @PositiveOrZero Long version,Boolean acknowledgeInUse) { }
    public record DiagnosisUpdate(@NotBlank @Size(max=800) String name,@NotNull Boolean enabled,
        @NotNull @PositiveOrZero Long version,Boolean acknowledgeInUse) { }
    public record DiagnosisSearch(@Size(max=640) String q,Boolean enabled,
        @PositiveOrZero Integer page,@Min(1) @Max(100) Integer size) { }
    public record AuditSearch(@NotNull Instant from,@NotNull Instant to,UUID actor,UUID target,
        @Pattern(regexp="[A-Z0-9_]{1,64}") String action,
        @PositiveOrZero Integer page,@Min(1) @Max(100) Integer size,Instant asOf) {
        public AuditSearch { action = vn.medora.api.common.ApiSupport.optional(action); }
        public AuditSearch(Instant from, Instant to, UUID actor, UUID target, String action, Integer page, Integer size) {
            this(from, to, actor, target, action, page, size, null);
        }
    }
    public record AuditReferenceSearch(@Size(max=640) String q) { }
    public record PatientAuditSearch(@NotNull UUID patientId,
        @PositiveOrZero Integer page,@Min(1) @Max(100) Integer size,Instant asOf) {
        public PatientAuditSearch(UUID patientId, Integer page, Integer size) { this(patientId, page, size, null); }
    }
    public record AuditPage(java.util.List<java.util.Map<String,Object>> items,int page,int size,
        long totalElements,Instant asOf) { }
}
