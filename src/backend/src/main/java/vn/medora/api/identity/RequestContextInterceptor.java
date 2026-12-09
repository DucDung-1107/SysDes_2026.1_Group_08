package vn.medora.api.identity;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import java.util.Map;
import java.util.UUID;

/** Assertions bind a browser view to its session; domain guards still authorize every operation. */
@Component
public class RequestContextInterceptor implements HandlerInterceptor {
    public static final String ACTOR_HEADER = "X-Medora-Actor";
    public static final String FACILITY_HEADER = "X-Medora-Facility";

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof AccountPrincipal principal)) {
            return true; // Spring Security handles unauthenticated requests.
        }
        var variables = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        String facility = variables instanceof Map<?, ?> paths ? (String) paths.get("facility") : null;
        if (facility == null && variables instanceof Map<?, ?> paths) {
            facility = (String) paths.get("facilityId");
        }
        if (facility == null && request.getRequestURI().equals("/api/auth/permissions")) {
            facility = request.getParameter("facilityId");
        }
        if (java.util.Collections.list(request.getHeaders(ACTOR_HEADER)).size() != 1
            || java.util.Collections.list(request.getHeaders(FACILITY_HEADER)).size() != 1
            || !sameUuid(principal.getAccountId().toString(), request.getHeader(ACTOR_HEADER))
            || !sameUuid(facility, request.getHeader(FACILITY_HEADER))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "CONTEXT_MISMATCH");
        }
        return true;
    }

    private boolean sameUuid(String expected, String supplied) {
        try {
            return expected != null && supplied != null
                && UUID.fromString(supplied).toString().equalsIgnoreCase(supplied)
                && UUID.fromString(expected).equals(UUID.fromString(supplied));
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }
}
