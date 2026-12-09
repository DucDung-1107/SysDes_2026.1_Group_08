package vn.medora.api.identity;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;

final class ApiErrors {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private ApiErrors() { }

    // Only call with constant error codes; no request content goes into this JSON.
    static void write(HttpServletResponse response, int status, String code)
        throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        String trace = response.getHeader(RequestTraceFilter.HEADER);
        if (trace == null) { trace = UUID.randomUUID().toString(); }
        response.setHeader(RequestTraceFilter.HEADER, trace);
        response.getWriter().write(JSON.writeValueAsString(body(status, code, trace, Map.of())));
    }

    static Map<String, Object> body(int status, String code, String trace, Map<String, String> fields) {
        String safeCode = code != null && code.matches("[A-Z][A-Z0-9_]{0,79}") ? code : "REQUEST_REJECTED";
        String recovery;
        if (status == 401 || safeCode.equals("CONTEXT_MISMATCH")) { recovery = "REAUTHENTICATE"; }
        else if (status == 403) { recovery = "CONTACT_ADMIN"; }
        else if (status == 404) { recovery = "RESELECT"; }
        else if (safeCode.equals("STALE_VERSION") || safeCode.equals("DATA_CONFLICT")) { recovery = "REVIEW_LATEST"; }
        else if (safeCode.equals("SLOT_UNAVAILABLE")) { recovery = "RESELECT"; }
        else if (status == 409) { recovery = "CHECK_STATUS"; }
        else if (status == 413) { recovery = "CHOOSE_FILE"; }
        else if (status >= 500) { recovery = "RETRY_READ"; }
        else { recovery = "EDIT"; }
        var result = new LinkedHashMap<String, Object>();
        result.put("error", safeCode);
        result.put("traceId", trace);
        result.put("recovery", recovery);
        if (!fields.isEmpty()) { result.put("fieldErrors", fields); }
        return result;
    }
}
