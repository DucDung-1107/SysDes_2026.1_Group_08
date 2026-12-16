package vn.medora.api.identity;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@RestControllerAdvice
public class ApiExceptionHandler {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ApiExceptionHandler.class);
    @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
    ResponseEntity<Map<String, Object>> uploadTooLarge(HttpServletRequest request) {
        return problem(413, "FILE_SIZE_OUT_OF_RANGE", Map.of(), request);
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, Object>> status(ResponseStatusException exception, HttpServletRequest request) {
        String code = exception.getReason() == null ? "REQUEST_REJECTED" : exception.getReason();
        Map<String,String> fields = switch (code) {
            case "EMAIL_ALREADY_EXISTS" -> Map.of("email", code);
            case "ACCOUNT_ALREADY_EXISTS" -> Map.of("username", code);
            case "PASSWORD_MUST_HAVE_12_CHARACTERS_AND_AT_MOST_72_UTF8_BYTES" -> Map.of("password", code);
            case "DIAGNOSIS_CODE_ALREADY_EXISTS", "DIAGNOSIS_CODE_UNAVAILABLE" -> Map.of("code", code);
            case "INVALID_DIAGNOSIS_NAME" -> Map.of("name", code);
            case "INVALID_ACCOUNT_DISPLAY_NAME" -> Map.of("displayName", code);
            case "DIAGNOSIS_IN_USE_ACKNOWLEDGEMENT_REQUIRED" -> Map.of("acknowledgeInUse", code);
            case "INVALID_PRICE_PERIOD", "PRICE_PERIOD_OVERLAP" -> Map.of("effectiveFrom", code, "effectiveTo", code);
            case "PRICE_CAN_ONLY_END_IN_FUTURE" -> Map.of("effectiveTo", code);
            case "INVALID_DATE_RANGE" -> Map.of("from", code, "to", code);
            case "INVALID_AUDIT_ACTION" -> Map.of("action", code);
            case "NOTIFICATION_TEMPLATE_CODE_ALREADY_EXISTS" -> Map.of("code", code);
            case "INVALID_NOTIFICATION_BODY", "UNSUPPORTED_TEMPLATE_PLACEHOLDER", "NOTIFICATION_TOO_LONG" -> Map.of("body", code);
            case "RECIPIENT_NOT_IN_FACILITY" -> Map.of("recipientId", code);
            case "DISCOUNT_EXCEEDS_TOTAL", "PAYMENT_EXCEEDS_BALANCE", "REFUND_EXCEEDS_AVAILABLE_PAYMENT" -> Map.of("amount", code);
            case "INVALID_FINANCIAL_REASON", "INVALID_GOVERNANCE_REASON" -> Map.of("reason", code);
            case "CANNOT_MERGE_SAME_PATIENT" -> Map.of("targetId", code);
            case "IDENTITY_VERIFICATION_REQUIRED" -> Map.of("identityVerified", code);
            default -> Map.of();
        };
        return problem(exception.getStatusCode().value(), code,
            fields, request);
    }

    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<Map<String, Object>> denied(HttpServletRequest request) {
        return problem(403, "FORBIDDEN", Map.of(), request);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<Map<String, Object>> validation(MethodArgumentNotValidException exception, HttpServletRequest request) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (var error : exception.getBindingResult().getFieldErrors()) {
            String code = error.getField().equals("email") ? "INVALID_EMAIL" : "INVALID_INPUT";
            fields.putIfAbsent(error.getField(), code);
        }
        return problem(422, "INVALID_INPUT", fields, request);
    }

    @ExceptionHandler({HandlerMethodValidationException.class, ConstraintViolationException.class})
    ResponseEntity<Map<String, Object>> parameterValidation(HttpServletRequest request) {
        return problem(422, "INVALID_INPUT", Map.of(), request);
    }

    @ExceptionHandler({org.springframework.http.converter.HttpMessageNotReadableException.class,
        org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class,
        org.springframework.web.bind.ServletRequestBindingException.class,
        org.springframework.web.multipart.support.MissingServletRequestPartException.class})
    ResponseEntity<Map<String, Object>> malformed(HttpServletRequest request) {
        return problem(400, "INVALID_INPUT", Map.of(), request);
    }

    @ExceptionHandler(org.springframework.web.HttpMediaTypeNotSupportedException.class)
    ResponseEntity<Map<String, Object>> unsupportedMedia(HttpServletRequest request) {
        return problem(415, "INVALID_INPUT", Map.of(), request);
    }

    @ExceptionHandler(org.springframework.web.HttpMediaTypeNotAcceptableException.class)
    ResponseEntity<Map<String, Object>> unacceptableMedia(HttpServletRequest request) {
        return problem(406, "INVALID_INPUT", Map.of(), request);
    }

    @ExceptionHandler(org.springframework.web.HttpRequestMethodNotSupportedException.class)
    ResponseEntity<Map<String, Object>> unsupportedMethod(HttpServletRequest request) {
        return problem(405, "METHOD_NOT_ALLOWED", Map.of(), request);
    }

    @ExceptionHandler({org.springframework.web.servlet.resource.NoResourceFoundException.class,
        org.springframework.web.servlet.NoHandlerFoundException.class})
    ResponseEntity<Map<String, Object>> notFound(HttpServletRequest request) {
        return problem(404, "RESOURCE_NOT_FOUND", Map.of(), request);
    }

    @ExceptionHandler(org.springframework.dao.PessimisticLockingFailureException.class)
    ResponseEntity<Map<String, Object>> retry(HttpServletRequest request) {
        return problem(409, "RETRY_TRANSACTION", Map.of(), request);
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<Map<String, Object>> integrity(DataIntegrityViolationException exception, HttpServletRequest request) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof org.hibernate.exception.ConstraintViolationException violation
                && "uq_user_account_email".equals(violation.getConstraintName())) {
                return problem(409, "EMAIL_ALREADY_EXISTS", Map.of("email", "EMAIL_ALREADY_EXISTS"), request);
            }
            if (cause instanceof org.hibernate.exception.ConstraintViolationException violation
                && "user_account_username_key".equals(violation.getConstraintName())) {
                return problem(409, "ACCOUNT_ALREADY_EXISTS", Map.of("username", "ACCOUNT_ALREADY_EXISTS"), request);
            }
        }
        return problem(409, "DATA_CONFLICT", Map.of(), request);
    }

    @ExceptionHandler(OptimisticLockingFailureException.class)
    ResponseEntity<Map<String, Object>> conflict(HttpServletRequest request) {
        return problem(409, "DATA_CONFLICT", Map.of(), request);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Map<String, Object>> unexpected(Exception exception, HttpServletRequest request) {
        // Never log exception messages/stack arguments: they may contain clinical input.
        LOG.error("Unhandled request failure type={} trace={}", exception.getClass().getName(), trace(request));
        return problem(500, "SERVER_ERROR", Map.of(), request);
    }

    private String trace(HttpServletRequest request) {
        Object attribute = request.getAttribute(RequestTraceFilter.ATTRIBUTE);
        String trace = attribute instanceof String value ? value : UUID.randomUUID().toString();
        request.setAttribute(RequestTraceFilter.ATTRIBUTE, trace);
        return trace;
    }

    private ResponseEntity<Map<String, Object>> problem(int status, String code,
        Map<String, String> fields, HttpServletRequest request) {
        String trace = trace(request);
        return ResponseEntity.status(HttpStatusCode.valueOf(status)).header(RequestTraceFilter.HEADER, trace)
            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
            .body(ApiErrors.body(status, code, trace, fields));
    }
}
