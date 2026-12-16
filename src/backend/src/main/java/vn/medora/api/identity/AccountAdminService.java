package vn.medora.api.identity;

import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;
import java.util.stream.Collectors;
import static vn.medora.api.identity.AccountDtos.*;

@Service
@Transactional
public class AccountAdminService {
    private final UserAccountRepository accounts;
    private final UserRoleAssignmentRepository assignments;
    private final FacilityRepository facilities;
    private final RoleRepository roles;
    private final PermissionGuard guard;
    private final PasswordPolicy passwords;
    private final IdentityAuditRepository audit;

    public AccountAdminService(UserAccountRepository accounts,
        UserRoleAssignmentRepository assignments, FacilityRepository facilities,
        RoleRepository roles, PermissionGuard guard, PasswordPolicy passwords,
        IdentityAuditRepository audit) {
        this.accounts = accounts;
        this.assignments = assignments;
        this.facilities = facilities;
        this.roles = roles;
        this.guard = guard;
        this.passwords = passwords;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public PageView<AccountView> list(UUID facilityId, int page, int size) {
        guard.require(facilityId, "account.read");
        if (page < 0 || size < 1 || size > 100 || (long) page * size > 1_000_000) {
            throw badRequest("INVALID_PAGINATION");
        }
        var result = accounts.findInFacility(facilityId,
            PageRequest.of(page, size, Sort.by("username")));
        return new PageView<>(result.getContent().stream()
            .map(account -> view(account, facilityId)).toList(),
            page, size, result.getTotalElements());
    }

    @Transactional(readOnly = true)
    public AccountView get(UUID facilityId, UUID accountId) {
        guard.require(facilityId, "account.read");
        requireMembership(accountId, facilityId);
        return view(accounts.findById(accountId).orElseThrow(this::notFound), facilityId);
    }

    @Transactional(readOnly = true)
    public List<RoleView> listRoles(UUID facilityId) {
        guard.require(facilityId, "account.assign_role");
        return roles.findAll().stream().map(role -> new RoleView(role.getCode(),
            role.getName())).sorted(Comparator.comparing(RoleView::code)).toList();
    }

    public AccountView create(UUID facilityId, CreateAccountRequest request) {
        UserAccount actor = guard.require(facilityId, "account.create");
        guard.require(facilityId, "account.assign_role");
        Facility facility = facilities.lock(facilityId).orElseThrow(this::notFound);
        requireCurrentActor(actor, facilityId, "account.create");
        guard.require(facilityId, "account.assign_role");
        String username = request.username().strip().toLowerCase(Locale.ROOT);
        if (accounts.existsByUsername(username)) {
            throw conflict("ACCOUNT_ALREADY_EXISTS");
        }
        List<Role> selectedRoles = resolveRoles(request.roles());
        requireAvailableEmail(request.email(), new UUID(0, 0));
        var account = new UserAccount(username, displayName(request.displayName()),
            passwords.encode(request.password()));
        account.setEmail(request.email());
        account = accounts.saveAndFlush(account);
        for (Role role : selectedRoles) {
            assignments.save(new UserRoleAssignment(account, role, facility));
        }
        assignments.flush();
        record(actor.getId(), account.getId(), facilityId, "ACCOUNT_CREATED",
            "roles=" + sortedCodes(request.roles()));
        return view(account, facilityId);
    }

    public AccountView update(UUID facilityId, UUID accountId,
        UpdateAccountRequest request) {
        UserAccount actor = guard.require(facilityId, "account.update");
        UserAccount target = lockTarget(actor, accountId, facilityId, "account.update", true);
        checkVersion(target, request.version());
        // Profile/status belongs to the global account: require control of ALL scopes.
        Set<UUID> scopes = requireAllScopes(accountId, facilityId);
        AccountStatus previousStatus = target.getStatus();
        if (request.email() != null) {
            requireAvailableEmail(request.email(), accountId);
            target.setEmail(request.email());
        }
        target.updateProfile(displayName(request.displayName()), request.status());
        accounts.flush();
        for (UUID scope : scopes) {
            record(actor.getId(), accountId, scope, "ACCOUNT_UPDATED",
                "status=" + previousStatus + "->" + target.getStatus());
        }
        return view(target, facilityId);
    }

    public AccountView replaceRoles(UUID facilityId, UUID accountId,
        ReplaceRolesRequest request) {
        UserAccount actor = guard.require(facilityId, "account.assign_role");
        UserAccount target = lockTarget(actor, accountId, facilityId, "account.assign_role", false);
        checkVersion(target, request.version());
        List<Role> selectedRoles = resolveRoles(request.roles());
        List<UserRoleAssignment> existing = assignments
            .findByAccount_IdAndFacility_Id(accountId, facilityId);
        Set<String> previous = existing.stream().map(a -> a.getRole().getCode())
            .collect(Collectors.toSet());
        if (previous.equals(request.roles())) { return view(target, facilityId); }
        for (UserRoleAssignment assignment : existing) {
            if (!request.roles().contains(assignment.getRole().getCode())) {
                assignments.delete(assignment);
            }
        }
        assignments.flush();
        Facility facility = facilities.findById(facilityId).orElseThrow(this::notFound);
        for (Role role : selectedRoles) {
            if (!previous.contains(role.getCode())) {
                assignments.save(new UserRoleAssignment(target, role, facility));
            }
        }
        assignments.flush();
        target.invalidateSessions();
        accounts.flush();
        record(actor.getId(), accountId, facilityId, "ACCOUNT_ROLES_REPLACED",
            "before=" + sortedCodes(previous) + ";after=" + sortedCodes(request.roles()));
        return view(target, facilityId);
    }

    public AccountView resetPassword(UUID facilityId, UUID accountId,
        ResetPasswordRequest request) {
        UserAccount actor = guard.require(facilityId, "account.update");
        UserAccount target = lockTarget(actor, accountId, facilityId, "account.update", true);
        checkVersion(target, request.version());
        Set<UUID> scopes = requireAllScopes(accountId, facilityId);
        target.resetPassword(passwords.encode(request.password()));
        accounts.flush();
        for (UUID scope : scopes) {
            record(actor.getId(), accountId, scope, "ACCOUNT_PASSWORD_RESET",
                "sessions_invalidated");
        }
        return view(target, facilityId);
    }
    public AccountView revokeSessions(UUID facilityId, UUID accountId, Long version) {
        UserAccount actor = guard.require(facilityId, "account.update");
        UserAccount target = lockTarget(actor, accountId, facilityId, "account.update", true);
        checkVersion(target, version);
        Set<UUID> scopes = requireAllScopes(accountId, facilityId);
        target.invalidateSessions(); accounts.flush();
        for (UUID scope : scopes) { record(actor.getId(), accountId, scope, "ACCOUNT_SESSIONS_REVOKED", "sessions_invalidated"); }
        return view(target, facilityId);
    }

    private UserAccount lockTarget(UserAccount actor, UUID accountId, UUID facilityId,
        String permission, boolean global) {
        if (actor.getId().equals(accountId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                "SELF_ADMINISTRATION_NOT_ALLOWED");
        }
        requireMembership(accountId, facilityId);
        Set<UUID> scopes = global ? requireAllScopes(accountId, facilityId) : Set.of(facilityId);
        // Serialize role changes and global mutations in a consistent facility order.
        for (UUID scope : scopes.stream().sorted().toList()) {
            facilities.lock(scope).orElseThrow(this::notFound);
        }
        UserAccount target = accounts.findForUpdate(accountId).orElseThrow(this::notFound);
        requireCurrentActor(actor, facilityId, permission);
        requireMembership(accountId, facilityId);
        if (global && !scopes.equals(requireAllScopes(accountId, facilityId))) {
            throw conflict("RETRY_TRANSACTION");
        }
        return target;
    }

    private void requireCurrentActor(UserAccount actor, UUID facilityId, String permission) {
        // A row loaded before a lock wait can remain stale in Hibernate's first-level cache.
        if (!accounts.existsByIdAndStatusAndAuthVersion(actor.getId(), AccountStatus.ACTIVE,
            actor.getAuthVersion())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        }
        guard.require(facilityId, permission);
    }

    private void requireMembership(UUID accountId, UUID facilityId) {
        if (!assignments.existsByAccount_IdAndFacility_Id(accountId, facilityId)) {
            throw notFound();
        }
    }

    private Set<UUID> requireAllScopes(UUID accountId, UUID activeFacility) {
        Set<UUID> scopes = assignments.findFacilityIds(accountId);
        for (UUID scope : scopes) {
            if (scope.equals(activeFacility)) {
                guard.require(scope, "account.update");
            } else if (!assignments.hasAccountUpdateGrant(guard.currentActor().getId(), scope, AccountStatus.ACTIVE)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "ACCOUNT_SCOPE_NOT_AUTHORIZED");
            }
        }
        return scopes;
    }

    private String displayName(String value) {
        if (value == null || value.codePoints().anyMatch(point -> point == 0
            || point >= Character.MIN_SURROGATE && point <= Character.MAX_SURROGATE)) {
            throw badRequest("INVALID_ACCOUNT_DISPLAY_NAME");
        }
        String name = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFC);
        int start = 0, end = name.length();
        while (start < end && namePadding(name.codePointAt(start))) start += Character.charCount(name.codePointAt(start));
        while (end > start && namePadding(name.codePointBefore(end))) end -= Character.charCount(name.codePointBefore(end));
        name = name.substring(start, end);
        if (name.isEmpty() || name.length() > 160) throw badRequest("INVALID_ACCOUNT_DISPLAY_NAME");
        return name;
    }

    private boolean namePadding(int point) {
        return Character.isWhitespace(point) || Character.isSpaceChar(point)
            || Character.isISOControl(point) || Character.getType(point) == Character.FORMAT;
    }

    private List<Role> resolveRoles(Set<String> codes) {
        if (codes == null || codes.isEmpty() || codes.size() > 16) {
            throw badRequest("INVALID_ROLES");
        }
        List<Role> found = roles.findAllById(codes);
        if (found.size() != codes.size()) { throw badRequest("UNKNOWN_ROLE"); }
        return found;
    }

    private void checkVersion(UserAccount target, Long expected) {
        if (!Objects.equals(target.getVersion(), expected)) {
            throw conflict("STALE_VERSION");
        }
    }

    private AccountView view(UserAccount account, UUID facilityId) {
        Set<String> codes = assignments.findByAccount_IdAndFacility_Id(
            account.getId(), facilityId).stream().map(a -> a.getRole().getCode())
            .collect(Collectors.toCollection(TreeSet::new));
        return new AccountView(account.getId(), account.getUsername(),
            account.getDisplayName(), account.getEmail(), account.getStatus(), account.getVersion(),
            account.getCreatedAt(), codes);
    }

    private void requireAvailableEmail(String email, UUID accountId) {
        if (email != null && !email.isBlank() && accounts.emailInUse(email, accountId)) {
            throw conflict("EMAIL_ALREADY_EXISTS");
        }
        // The unique database index also rejects simultaneous requests after
        // this friendly pre-check. The exception handler returns the same error.
    }

    private void record(UUID actor, UUID target, UUID facility, String action,
        String detail) {
        audit.save(new IdentityAuditEvent(actor, target, facility, action, detail));
    }

    private String sortedCodes(Set<String> codes) {
        return String.join(",", new TreeSet<>(codes));
    }

    private ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND");
    }

    private ResponseStatusException badRequest(String code) {
        return new ResponseStatusException(HttpStatus.valueOf(422), code);
    }

    private ResponseStatusException conflict(String code) {
        return new ResponseStatusException(HttpStatus.CONFLICT, code);
    }
}
