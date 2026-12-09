package vn.medora.api.identity;

import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.util.Set;
import java.util.UUID;
import java.util.List;
import java.util.Comparator;
import org.springframework.beans.factory.annotation.Value;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final PermissionGuard guard;
    private final UserRoleAssignmentRepository assignments;
    private final FacilityRepository facilities;
    private final String facilityZone;

    public AuthController(PermissionGuard guard,
        UserRoleAssignmentRepository assignments, FacilityRepository facilities,
        @Value("${medora.facility-zone:Asia/Ho_Chi_Minh}") String facilityZone) {
        this.guard = guard;
        this.assignments = assignments;
        this.facilities = facilities;
        this.facilityZone = java.time.ZoneId.of(facilityZone).getId();
    }

    public record CsrfView(String headerName, String token) { }
    public record MeView(UUID id, String username, String displayName,
                         Set<UUID> facilityIds, List<FacilityView> facilities, String facilityZone, int idleTimeoutSeconds) { }
    public record FacilityView(UUID id, String code, String name, boolean enabled) { }

    @GetMapping("/csrf")
    public CsrfView csrf(CsrfToken token) {
        return new CsrfView(token.getHeaderName(), token.getToken());
    }

    @GetMapping("/me")
    @Transactional(readOnly = true)
    public MeView me(jakarta.servlet.http.HttpSession session) {
        UserAccount account = guard.currentActor();
        Set<UUID> facilityIds = assignments.findFacilityIds(account.getId());
        var choices = facilities.findAllById(facilityIds).stream()
            .sorted(Comparator.comparing(Facility::getCode))
            .map(facility -> new FacilityView(facility.getId(), facility.getCode(),
                facility.getName(), facility.isEnabled())).toList();
        return new MeView(account.getId(), account.getUsername(),
            account.getDisplayName(), facilityIds, choices, facilityZone, session.getMaxInactiveInterval());
    }

    @GetMapping("/permissions")
    @Transactional(readOnly = true)
    public Set<String> permissions(@RequestParam UUID facilityId) {
        return guard.permissions(facilityId);
    }
}
