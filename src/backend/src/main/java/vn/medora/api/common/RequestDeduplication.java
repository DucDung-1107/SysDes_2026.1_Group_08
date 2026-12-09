package vn.medora.api.common;

import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.SerializationFeature;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import static vn.medora.api.common.ApiSupport.*;

@Component
public class RequestDeduplication {
    private final Store store;
    private final JsonMapper json = JsonMapper.builder().findAndAddModules().build();
    private final JsonMapper canonicalJson = JsonMapper.builder().findAndAddModules()
        .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();
    public RequestDeduplication(Store store) { this.store = store; }
    public String hash(Object body) {
        return digest(canonicalJson.writeValueAsBytes(body));
    }
    private String digest(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (Exception exception) { throw new IllegalStateException(exception); }
    }

    private boolean matches(String saved, Object body) {
        if (hash(body).equals(saved)) { return true; }
        // Older releases hashed two-key Map.of fingerprints in JVM-random order.
        // Accept both historical orders without rewriting immutable saved results.
        if (!(body instanceof Map<?, ?> map) || map.size() != 2) { return false; }
        var entries = new ArrayList<>(map.entrySet());
        var forward = new LinkedHashMap<Object, Object>();
        var reverse = new LinkedHashMap<Object, Object>();
        for (var entry : entries) { forward.put(entry.getKey(), entry.getValue()); }
        Collections.reverse(entries);
        for (var entry : entries) { reverse.put(entry.getKey(), entry.getValue()); }
        return digest(json.writeValueAsBytes(forward)).equals(saved)
            || digest(json.writeValueAsBytes(reverse)).equals(saved);
    }
    public Optional<Map<String, Object>> previous(UUID facility, UUID actor, String kind, String key, Object body) {
        if (key == null || !key.matches("[A-Za-z0-9._-]{8,100}")) { throw bad("IDEMPOTENCY_KEY_REQUIRED"); }
        var previous = store.optional("select * from medora.request_result where facility_id=? and actor_id=? and kind=? and request_key=?",
            facility, actor, kind, key);
        if (previous.isEmpty()) { return Optional.empty(); }
        if (!matches((String) previous.get().get("requestHash"), body)) { throw conflict("IDEMPOTENCY_KEY_REUSED"); }
        @SuppressWarnings("unchecked") Map<String, Object> result = json.readValue((String) previous.get().get("response"), Map.class);
        return Optional.of(result);
    }
    public Map<String, Object> save(UUID facility, UUID actor, String kind, String key, Object body, Map<String, Object> response) {
        store.update("insert into medora.request_result(facility_id,actor_id,kind,request_key,request_hash,response) values(?,?,?,?,?,?)",
            facility, actor, kind, key, hash(body), json.writeValueAsString(response));
        return response;
    }

    /** Read an actor's completed response only; callers must authorize its current resource first. */
    public Optional<Map<String, Object>> completed(UUID facility, UUID actor, String kind, String key) {
        if (key == null || !key.matches("[A-Za-z0-9._-]{8,100}")) { throw bad("INVALID_INPUT"); }
        var saved = store.optional("select response from medora.request_result where facility_id=? and actor_id=? and kind=? and request_key=?",
            facility, actor, kind, key);
        if (saved.isEmpty()) { return Optional.empty(); }
        @SuppressWarnings("unchecked") Map<String, Object> result = json.readValue((String) saved.get().get("response"), Map.class);
        return Optional.of(result);
    }
}
