package vn.medora.api.identity;

import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.Locale;

public final class AccountDtos {
    private AccountDtos() { }

    // Request records override toString so passwords are not accidentally logged.
    public record CreateAccountRequest(
        @NotBlank @Pattern(regexp = "^[A-Za-z0-9][A-Za-z0-9._-]{2,63}$") String username,
        @NotBlank @Size(max = 160) String displayName,
        @Email @Size(max = 254) String email,
        @NotBlank @Size(min = 12, max = 72) String password,
        @NotEmpty @Size(max = 16) Set<@NotBlank @Size(max = 40) String> roles
    ) {
        public CreateAccountRequest { email = normalizeEmail(email); }
        @Override public String toString() { return "CreateAccountRequest[REDACTED]"; }
    }

    public record UpdateAccountRequest(
        @NotBlank @Size(max = 160) String displayName,
        @Email @Size(max = 254) String email,
        @NotNull AccountStatus status,
        @NotNull @PositiveOrZero Long version
    ) {
        public UpdateAccountRequest {
            // Older clients omit email. Preserve it in that case; an explicit
            // empty string clears it without requiring a new endpoint or flag.
            email = email == null ? null : email.strip().toLowerCase(Locale.ROOT);
        }
    }

    public record ReplaceRolesRequest(
        @NotEmpty @Size(max = 16) Set<@NotBlank @Size(max = 40) String> roles,
        @NotNull @PositiveOrZero Long version
    ) { }

    public record ResetPasswordRequest(
        @NotBlank @Size(min = 12, max = 72) String password,
        @NotNull @PositiveOrZero Long version
    ) {
        @Override public String toString() { return "ResetPasswordRequest[REDACTED]"; }
    }

    public record AccountView(UUID id, String username, String displayName, String email,
        AccountStatus status, Long version, Instant createdAt, Set<String> roles) { }

    public record PageView<T>(List<T> items, int page, int size, long totalElements) { }

    public record RoleView(String code, String name) { }

    static String normalizeEmail(String email) {
        if (email == null || email.isBlank()) { return null; }
        return email.strip().toLowerCase(Locale.ROOT);
    }
}
