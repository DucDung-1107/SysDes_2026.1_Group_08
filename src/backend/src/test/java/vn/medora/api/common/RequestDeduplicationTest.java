package vn.medora.api.common;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RequestDeduplicationTest {
    private final Store store = mock(Store.class);
    private final RequestDeduplication dedup = new RequestDeduplication(store);
    private final UUID facility = UUID.randomUUID(), actor = UUID.randomUUID();

    @Test void canonicalHashesSurviveFreshJvmsAndPreserveMeaningfulDifferences() throws Exception {
        var forward = new LinkedHashMap<String, Object>();
        forward.put("z", Map.of("b", 2, "a", 1)); forward.put("a", List.of(1, 2));
        var reverse = new LinkedHashMap<String, Object>();
        reverse.put("a", List.of(1, 2)); reverse.put("z", Map.of("a", 1, "b", 2));
        assertThat(dedup.hash(forward)).isEqualTo(dedup.hash(reverse));
        assertThat(dedup.hash(forward)).isNotEqualTo(dedup.hash(Map.of("a", List.of(2, 1), "z", Map.of("a", 1, "b", 2))));
        String expected = dedup.hash(Map.of("refundId", "synthetic-refund", "version", 7));
        for (int attempt = 0; attempt < 2; attempt++) {
            var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), HashProbe.class.getName()).start();
            try {
                assertThat(process.waitFor(15, TimeUnit.SECONDS)).isTrue();
                assertThat(process.exitValue()).isZero();
                assertThat(new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip()).isEqualTo(expected);
            } finally { if (process.isAlive()) { process.destroyForcibly(); } }
        }
    }

    @Test void eitherHistoricalTwoKeyOrderReplaysWithoutRewritingSavedEvidence() throws Exception {
        var json = JsonMapper.builder().findAndAddModules().build();
        for (boolean reverse : List.of(false, true)) {
            var legacy = new LinkedHashMap<String, Object>();
            if (reverse) { legacy.put("version", 7); legacy.put("refundId", "synthetic-refund"); }
            else { legacy.put("refundId", "synthetic-refund"); legacy.put("version", 7); }
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(legacy)));
            when(store.optional(anyString(), eq(facility), eq(actor), eq("REFUND_EXECUTE"), eq("legacy-test-key")))
                .thenReturn(Optional.of(Map.of("requestHash", hash, "response", "{\"id\":\"synthetic-record\"}")));
            assertThat(dedup.previous(facility, actor, "REFUND_EXECUTE", "legacy-test-key",
                Map.of("refundId", "synthetic-refund", "version", 7)).orElseThrow()).containsEntry("id", "synthetic-record");
        }
        verify(store, never()).update(anyString(), any(Object[].class));
    }

    @Test void aChangedIntentStillConflicts() {
        when(store.optional(anyString(), eq(facility), eq(actor), eq("PAYMENT"), eq("changed-test-key")))
            .thenReturn(Optional.of(Map.of("requestHash", dedup.hash(Map.of("invoiceId", "synthetic-invoice", "input", 10)), "response", "{}")));
        assertThatThrownBy(() -> dedup.previous(facility, actor, "PAYMENT", "changed-test-key",
            Map.of("invoiceId", "synthetic-invoice", "input", 11)))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class).hasMessageContaining("IDEMPOTENCY_KEY_REUSED");
    }

    public static final class HashProbe {
        public static void main(String[] args) {
            System.out.println(new RequestDeduplication(null).hash(Map.of("refundId", "synthetic-refund", "version", 7)));
        }
    }
}
