package vn.medora.api;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import vn.medora.api.attachment.AttachmentService;
import vn.medora.api.attachment.BlobStorage;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.io.*;
import java.net.*;
import java.net.http.*;
import tools.jackson.databind.JsonNode;
import vn.medora.api.common.RequestDeduplication;
import java.util.*;
import java.util.concurrent.*;
import java.time.Instant;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** P5 contracts use the real application, authorization filters, transactions and isolated PostgreSQL. */
class P5WorkflowsIT extends IntegrationSupport {
    UUID pharmacist;
    MockHttpSession pharmacySession, managerSession;
    @Autowired RequestDeduplication hashes;
    @MockitoSpyBean BlobStorage blobs;
    @Autowired PlatformTransactionManager transactions;

    MockMultipartFile clinicalFile(String filename, String type, byte[] bytes) {
        return new MockMultipartFile("file", filename, type, bytes);
    }
    JsonNode uploadFile(MockHttpSession session, UUID encounter, UUID order, MockMultipartFile file, int status) throws Exception {
        var upload = multipart(url("/encounters/" + encounter + "/attachments")).file(file);
        if (order != null) upload.param("orderId", order.toString());
        return ok(request(session, upload, null), status);
    }
    JsonNode uploadText(UUID encounter) throws Exception {
        return uploadFile(doctorSession, encounter, null,
            clinicalFile("Synthetic clinical note.txt", "text/plain", "Synthetic private text".getBytes(StandardCharsets.UTF_8)), 200);
    }
    Path attachmentPath(UUID attachment) {
        String key = jdbc.queryForObject("select storage_key from medora.attachment where id=? and facility_id=?", String.class, attachment, facility);
        Path root = Path.of("target", "test-attachments").toAbsolutePath().normalize();
        Path path = root.resolve(key).normalize();
        assertThat(path.getParent()).isEqualTo(root);
        assertThat(key).isEqualTo(attachment + ".blob");
        return path;
    }

    @Test void privateAttachmentSearchDownloadAndArchiveKeepNamedImmutableEvidence() throws Exception {
        UUID encounter = visit("Synthetic attachment search");
        var saved = uploadFile(doctorSession, encounter, null,
            clinicalFile("Kết quả; \"khám\".html", "text/plain; charset=UTF-8", "Synthetic private text".getBytes(StandardCharsets.UTF_8)), 200);
        UUID attachment = id(saved);
        assertThat(saved.get("mediaType").asText()).isEqualTo("text/plain");
        assertThat(saved.get("canArchive").asBoolean()).isTrue();
        assertThat(saved.get("uploadedByName").asText()).isEqualTo("Synthetic doc");
        assertThat(saved.get("encounterCode").asText()).startsWith("LK-");
        assertThat(saved.toString()).doesNotContain("storageKey", "scopeDoctorId", "scopeStaffId");
        var found = ok(request(doctorSession, post(url("/attachments/search")), Map.of("q", "ket qua", "size", 1)), 200);
        assertThat(found.get("totalElements").asLong()).isEqualTo(1);
        assertThat(id(found.get("items").get(0))).isEqualTo(attachment);
        assertThat(ok(request(doctorSession, post(url("/attachments/search")), Map.of("page", 1, "size", 1)), 200).get("items").size()).isZero();
        assertThat(ok(request(otherDoctorSession, post(url("/attachments/search")), Map.of("encounterId", encounter)), 200).get("totalElements").asLong()).isZero();
        var contexts = ok(request(doctorSession, post(url("/attachment-contexts/search")), Map.of("q", "", "openOnly", "true")), 200);
        assertThat(id(contexts.get("items").get(0))).isEqualTo(encounter);
        var downloaded = mvc.perform(get(url("/attachments/" + attachment + "/download")).session(doctorSession)
            .header("X-Medora-Actor", doctor).header("X-Medora-Facility", facility)).andReturn().getResponse();
        assertThat(downloaded.getStatus()).isEqualTo(200);
        assertThat(downloaded.getContentAsByteArray()).isEqualTo("Synthetic private text".getBytes(StandardCharsets.UTF_8));
        assertThat(downloaded.getHeader("Content-Disposition")).contains("filename=\"attachment.txt\"", "filename*=UTF-8''", ".txt").doesNotContain(".html", "+", "; \"khám\"");
        assertThat(downloaded.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(downloaded.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        ok(request(doctorSession, post(url("/attachments/" + attachment + "/archive")), Map.of("version", 0, "reason", " ")), 422);
        for (String blank : List.of("\u00a0", "\u2007", "\u202f", "\u200b", "\ufeff", "\u0007", "\u2066", "\udb40\udc01")) {
            ok(request(doctorSession, post(url("/attachments/" + attachment + "/archive")), Map.of("version", 0, "reason", blank)), 422);
            assertThatThrownBy(() -> jdbc.update("update medora.attachment set archived=true,archive_reason=?,version=version+1 where id=?", blank, attachment))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        }
        String invisible = java.util.stream.IntStream.rangeClosed(1, Character.MAX_CODE_POINT)
            .filter(point -> Character.isWhitespace(point) || Character.isSpaceChar(point)
                || Character.isISOControl(point) || Character.getType(point) == Character.FORMAT)
            .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
        ok(request(doctorSession, post(url("/attachments/" + attachment + "/archive")), Map.of("version", 0, "reason", invisible)), 422);
        assertThatThrownBy(() -> jdbc.update("update medora.attachment set archived=true,archive_reason=?,version=version+1 where id=?", invisible, attachment))
            .hasMessageContaining("Attachment archive requires one versioned transition and a reason");
        ok(request(doctorSession, post(url("/attachments/" + attachment + "/archive")), Map.of("version", 0, "reason", "Synthetic\u0000reason")), 422);
        ok(request(doctorSession, post(url("/attachments/" + attachment + "/archive")), Map.of("version", 4, "reason", "Synthetic archive")), 409);
        ok(request(doctorSession, post(url("/attachments/" + attachment + "/archive")), Map.of("version", 0, "reason", "\u00a0\u200bSynthetic archive\u202f")), 200);
        assertThat(ok(request(doctorSession, get(url("/attachments/" + attachment)), null), 200).get("archiveReason").asText()).isEqualTo("Synthetic archive");
        assertThat(ok(request(doctorSession, post(url("/attachments/" + attachment + "/archive")), Map.of("version", 1, "reason", "Synthetic repeat")), 409)
            .get("error").asText()).isEqualTo("ATTACHMENT_ALREADY_ARCHIVED");
        assertThat(ok(request(doctorSession, get(url("/attachments/" + attachment)), null), 200).get("canArchive").asBoolean()).isFalse();
        ok(request(doctorSession, get(url("/attachments/" + attachment + "/download")), null), 404);
        assertThat(ok(request(doctorSession, post(url("/attachments/search")), Map.of()), 200).get("totalElements").asLong()).isZero();
        assertThat(Files.readString(attachmentPath(attachment))).isEqualTo("Synthetic private text");
        for (String mutation : List.of("filename='tampered'", "order_id='" + UUID.randomUUID() + "'", "archived=false", "archive_reason='rewrite'")) {
            assertThatThrownBy(() -> jdbc.update("update medora.attachment set " + mutation + " where id=?", attachment))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        }
        assertThatThrownBy(() -> jdbc.update("delete from medora.attachment where id=?", attachment)).hasMessageContaining("immutable");
    }

    @Test void archivedDownloadChecksAssignmentBeforeHidingBytes() throws Exception {
        UUID encounter = visit("Synthetic archived download scope");
        UUID attachment = id(uploadText(encounter));
        ok(request(doctorSession, post(url("/attachments/" + attachment + "/archive")), Map.of("version", 0, "reason", "Synthetic archived evidence")), 200);
        assertThat(ok(request(otherDoctorSession, get(url("/attachments/" + attachment + "/download")), null), 403)
            .get("error").asText()).isEqualTo("ATTACHMENT_NOT_ASSIGNED");
        ok(request(doctorSession, get(url("/attachments/" + attachment + "/download")), null), 404);
    }

    @Test void attachmentRolesUseClinicalOrTechnicalAssignmentWithCurrentPermissions() throws Exception {
        var f = technicalFixture();
        UUID order = id(serviceOrder(f, "p5d-assigned-order"));
        allocateOrder(order, 0, f, Instant.now().minusSeconds(1), "p5d-assigned-slot", 200);
        var text = clinicalFile("private.txt", "text/plain", "Synthetic attachment".getBytes(StandardCharsets.UTF_8));
        var saved = uploadFile(nurseSession, f.encounter(), order, text, 200);
        UUID attachment = id(saved);
        assertThat(uploadFile(f.session(), f.encounter(), null, text, 403).get("error").asText()).isEqualTo("ORDER_ATTACHMENT_REQUIRED");
        uploadFile(f.session(), f.encounter(), order, text, 200);
        assertThat(ok(request(otherDoctorSession, get(url("/attachments/" + attachment)), null), 403).get("error").asText()).isEqualTo("ATTACHMENT_NOT_ASSIGNED");
        ok(request(adminSession, get(url("/attachments/" + UUID.randomUUID())), null), 403);
        assertThat(ok(request(f.session(), post(url("/attachments/search")), Map.of()), 200).get("totalElements").asLong()).isEqualTo(2);
        UUID visitLevel = id(uploadText(f.encounter()));
        UUID otherOrder = id(serviceOrder(f, "p5d-other-assignee-order"));
        jdbc.update("update medora.procedure_order set staff_id=? where id=?", otherDoctor, otherOrder);
        UUID otherFile = id(uploadFile(doctorSession, f.encounter(), otherOrder, text, 200));
        var scopedList = ok(request(f.session(), get(url("/encounters/" + f.encounter() + "/attachments")), null), 200);
        assertThat(scopedList.size()).isEqualTo(2);
        for (JsonNode file : scopedList) assertThat(file.get("orderId").asText()).isEqualTo(order.toString());
        assertThat(scopedList.toString()).doesNotContain(visitLevel.toString(), otherFile.toString());
        assertThat(ok(request(doctorSession, get(url("/encounters/" + f.encounter() + "/attachments")), null), 200).size()).isEqualTo(4);
        assertThat(ok(request(otherDoctorSession, get(url("/encounters/" + f.encounter() + "/attachments")), null), 403)
            .get("error").asText()).isEqualTo("ATTACHMENT_NOT_ASSIGNED");
        for (String path : List.of("", "/download")) {
            assertThat(ok(request(f.session(), get(url("/attachments/" + visitLevel + path)), null), 403).get("error").asText()).isEqualTo("ATTACHMENT_NOT_ASSIGNED");
        }
        assertThat(ok(request(f.session(), post(url("/attachments/" + visitLevel + "/archive")), Map.of("version", 0, "reason", "Synthetic unassigned archive")), 403)
            .get("error").asText()).isEqualTo("ATTACHMENT_NOT_ASSIGNED");
        ok(request(f.session(), post(url("/attachment-contexts/search")), Map.of("openOnly", true)), 403);
        // Both roles: neither, clinical only, both, technical only. Assignment is an OR, never an AND.
        assignments.saveAndFlush(new vn.medora.api.identity.UserRoleAssignment(accounts.findById(otherDoctor).orElseThrow(),
            roles.findById("TECHNICIAN").orElseThrow(), facilities.findById(facility).orElseThrow()));
        uploadFile(otherDoctorSession, f.encounter(), order, text, 403);
        jdbc.update("update medora.encounter set nurse_id=? where id=?", otherDoctor, f.encounter());
        uploadFile(otherDoctorSession, f.encounter(), order, text, 200);
        jdbc.update("update medora.procedure_order set staff_id=? where id=?", otherDoctor, order);
        uploadFile(otherDoctorSession, f.encounter(), order, text, 200);
        jdbc.update("update medora.encounter set nurse_id=? where id=?", nurse, f.encounter());
        uploadFile(otherDoctorSession, f.encounter(), order, text, 200);
        // A technician can archive an assigned order's clinician-uploaded file, without an uploader-only restriction.
        ok(request(otherDoctorSession, post(url("/attachments/" + attachment + "/archive")), Map.of("version", 0, "reason", "Synthetic technical archive")), 200);
        UUID otherEncounter = visit("Synthetic different visit");
        uploadFile(doctorSession, otherEncounter, order, text, 404);
        var foreign = multipart("/api/facilities/" + otherFacility + "/encounters/" + f.encounter() + "/attachments").file(text);
        ok(request(doctorSession, foreign, null), 403);
        assignments.saveAndFlush(new vn.medora.api.identity.UserRoleAssignment(accounts.findById(doctor).orElseThrow(),
            roles.findById("DOCTOR").orElseThrow(), facilities.findById(otherFacility).orElseThrow()));
        var wrongFacility = ok(request(doctorSession, get("/api/facilities/" + otherFacility + "/attachments/" + attachment), null), 404);
        assertThat(wrongFacility.toString()).doesNotContain("private.txt", "Synthetic attachment");
        jdbc.update("delete from medora.user_role_assignment where user_account_id=? and facility_id=?", otherDoctor, facility);
        assertThat(uploadFile(otherDoctorSession, f.encounter(), order, text, 403).get("error").asText()).isEqualTo("FORBIDDEN");
    }

    @Test void attachmentContentAndBoundedActualStreamRejectUnsafeInput() throws Exception {
        UUID encounter = visit("Synthetic attachment validation");
        var examples = Map.of("application/pdf", "%PDF-1.7\nSynthetic".getBytes(StandardCharsets.US_ASCII),
            "image/png", new byte[]{(byte)137,80,78,71,13,10,26,10,1}, "image/jpeg", new byte[]{(byte)255,(byte)216,(byte)255,1});
        for (var example : examples.entrySet()) uploadFile(doctorSession, encounter, null, clinicalFile("evidence", example.getKey(), example.getValue()), 200);
        for (var file : List.of(
            clinicalFile("empty.txt", "text/plain", new byte[0]),
            clinicalFile("mismatch.pdf", "application/pdf", "Synthetic text".getBytes(StandardCharsets.UTF_8)),
            clinicalFile("evil.svg", "image/svg+xml", "<svg/>".getBytes(StandardCharsets.UTF_8)),
            clinicalFile("evil.txt", "text/plain", "\uFEFF\u200B \u0001<svg/>".getBytes(StandardCharsets.UTF_8)),
            clinicalFile("nul.txt", "text/plain", new byte[]{65,0,66}),
            clinicalFile("invalid.txt", "text/plain", new byte[]{(byte)0xc3,0x28}),
            clinicalFile("unknown", "application/octet-stream", new byte[]{65}))) {
            uploadFile(doctorSession, encounter, null, file, 422);
        }
        uploadFile(doctorSession, encounter, null, clinicalFile("large.txt", "text/plain", new byte[BlobStorage.MAX_BYTES + 1]), 413);
        var liesAboutSize = new MockMultipartFile("file", "large.txt", "text/plain", new byte[BlobStorage.MAX_BYTES + 1]) {
            @Override public long getSize() { return 1; }
        };
        uploadFile(doctorSession, encounter, null, liesAboutSize, 413);
        byte[] limit = new byte[BlobStorage.MAX_BYTES]; Arrays.fill(limit, (byte)'a');
        var saved = uploadFile(doctorSession, encounter, null, clinicalFile("  ", "text/plain", limit), 200);
        assertThat(saved.get("filename").asText()).isEqualTo("attachment");
        assertThat(saved.get("byteSize").asInt()).isEqualTo(BlobStorage.MAX_BYTES);
        var longName = uploadFile(doctorSession, encounter, null, clinicalFile("𠀀".repeat(210) + ".txt", "text/plain", new byte[]{65}), 200).get("filename").asText();
        assertThat(longName.codePointCount(0, longName.length())).isEqualTo(200);
        assertThat(longName).doesNotContain("\uFFFD").endsWith(".txt");
        ok(request(doctorSession, multipart(url("/encounters/" + encounter + "/attachments")), null), 400);
        ok(request(doctorSession, post(url("/encounters/" + encounter + "/attachments")), Map.of()), 415);
    }

    @Test
    @org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
    void storageFaultsAndActualCorruptionNeverProduceSuccessMetadataOrAudit(org.springframework.boot.test.system.CapturedOutput output) throws Exception {
        UUID encounter = visit("Synthetic private storage faults");
        var text = clinicalFile("private.txt", "text/plain", "Synthetic original".getBytes(StandardCharsets.UTF_8));
        // Injected I/O failure: no successful put or database evidence.
        org.mockito.Mockito.doThrow(new IOException("Synthetic put fault")).when(blobs).put(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
        uploadFile(doctorSession, encounter, null, text, 503);
        assertThat(jdbc.queryForObject("select count(*) from medora.attachment where facility_id=?", Integer.class, facility)).isZero();
        org.mockito.Mockito.reset(blobs);
        // Real filesystem corruption and missing object, not a mocked download result.
        UUID attachment = id(uploadFile(doctorSession, encounter, null, text, 200));
        Path object = attachmentPath(attachment); byte[] original = Files.readAllBytes(object);
        byte[] corrupted = original.clone(); corrupted[0] ^= 1;
        assertThat(corrupted).hasSameSizeAs(original).isNotEqualTo(original);
        Files.write(object, corrupted);
        try { ok(request(doctorSession, get(url("/attachments/" + attachment + "/download")), null), 503); }
        finally { Files.write(object, original); }
        Path hidden = object.resolveSibling(object.getFileName() + ".p5d-hidden");
        Files.move(object, hidden);
        try { ok(request(doctorSession, get(url("/attachments/" + attachment + "/download")), null), 503); }
        finally { Files.move(hidden, object); }
        assertThat(jdbc.queryForObject("select count(*) from medora.audit_event where facility_id=? and action='ATTACHMENT_DOWNLOADED'", Integer.class, facility)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from medora.audit_event where facility_id=? and action='ATTACHMENT_UPLOADED'", Integer.class, facility)).isEqualTo(1);
        assertThat(output.getOut()).contains("Private attachment integrity verification failed");
    }

    @Test void failedInsertCleansOnlyItsNewBlobAndCreateCollisionNeverDeletesExistingBytes() throws Exception {
        assertThat(context.getEnvironment().getProperty("medora.storage.driver")).isEqualTo("filesystem");
        UUID encounter = visit("Synthetic rollback cleanup");
        var text = clinicalFile("private.txt", "text/plain", "Synthetic new object".getBytes(StandardCharsets.UTF_8));
        var createdKey = new java.util.concurrent.atomic.AtomicReference<String>();
        org.mockito.Mockito.doAnswer(invocation -> { createdKey.set(invocation.getArgument(0)); return invocation.callRealMethod(); })
            .when(blobs).put(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
        jdbc.execute("create function medora.p5d_insert_fault() returns trigger language plpgsql as $$ begin raise exception 'Synthetic attachment insert failure'; end; $$");
        jdbc.execute("create trigger p5d_insert_fault before insert on medora.attachment for each row when (new.encounter_id='" + encounter + "'::uuid) execute function medora.p5d_insert_fault()");
        try {
            uploadFile(doctorSession, encounter, null, text, 500);
            assertThat(createdKey.get()).isNotNull();
            assertThat(Files.exists(Path.of("target", "test-attachments", createdKey.get()))).isFalse();
        } finally { jdbc.execute("drop trigger p5d_insert_fault on medora.attachment"); jdbc.execute("drop function medora.p5d_insert_fault()"); }
        // Simulate an existing key at the generated name, then use the real CREATE_NEW collision path.
        var collisionObject = new java.util.concurrent.atomic.AtomicReference<Path>();
        org.mockito.Mockito.doAnswer(invocation -> {
            String key = invocation.getArgument(0); createdKey.set(key);
            Path object = Path.of("target", "test-attachments", key);
            Files.writeString(object, "Synthetic existing object", StandardOpenOption.CREATE_NEW);
            collisionObject.set(object);
            return invocation.callRealMethod();
        }).when(blobs).put(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
        try {
            uploadFile(doctorSession, encounter, null, text, 503);
            assertThat(Files.readString(Path.of("target", "test-attachments", createdKey.get()))).isEqualTo("Synthetic existing object");
        } finally {
            // Only this test's explicitly captured collision object, whose exact content was verified above.
            if (collisionObject.get() != null) {
                assertThat(Files.readString(collisionObject.get())).isEqualTo("Synthetic existing object");
                Files.delete(collisionObject.get());
            }
        }
        assertThat(jdbc.queryForObject("select count(*) from medora.attachment where encounter_id=?", Integer.class, encounter)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from medora.audit_event where facility_id=? and action='ATTACHMENT_UPLOADED'", Integer.class, facility)).isZero();
    }

    @Test void attachmentConcurrentArchiveHasOneWinnerAndClosedVisitRetainsReadOnlyHistory() throws Exception {
        UUID encounter = visit("Synthetic archive race"); UUID attachment = id(uploadText(encounter));
        var gate = new CountDownLatch(1); var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> { gate.await(); return request(doctorSession, post(url("/attachments/" + attachment + "/archive")), Map.of("version", 0, "reason", "Synthetic first")); });
            var second = pool.submit(() -> { gate.await(); return request(nurseSession, post(url("/attachments/" + attachment + "/archive")), Map.of("version", 0, "reason", "Synthetic second")); });
            gate.countDown();
            assertThat(List.of(first.get(30, TimeUnit.SECONDS).status(), second.get(30, TimeUnit.SECONDS).status())).containsExactlyInAnyOrder(200, 409);
        } finally { pool.shutdownNow(); }
        assertThat(jdbc.queryForObject("select version from medora.attachment where id=?", Long.class, attachment)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from medora.audit_event where facility_id=? and action='ATTACHMENT_ARCHIVED'", Integer.class, facility)).isEqualTo(1);
        UUID history = id(uploadText(encounter));
        // Lifecycle boundary fixture only; full checklist closure is exercised by browser/API clinical suites.
        jdbc.update("update medora.encounter set status='COMPLETED',completed_at=now(),completed_by=? where id=?", doctor, encounter);
        var current = ok(request(doctorSession, get(url("/attachments/" + history)), null), 200);
        assertThat(current.get("canArchive").asBoolean()).isFalse();
        assertThat(ok(request(doctorSession, get(url("/encounters/" + encounter)), null), 200).get("canUploadAttachment").asBoolean()).isFalse();
        assertThat(ok(request(doctorSession, get(url("/encounters/" + encounter + "/attachments")), null), 200).size()).isEqualTo(1);
        var downloaded = mvc.perform(get(url("/attachments/" + history + "/download")).session(doctorSession)
            .header("X-Medora-Actor", doctor).header("X-Medora-Facility", facility)).andReturn().getResponse();
        assertThat(downloaded.getStatus()).isEqualTo(200);
        ok(request(doctorSession, post(url("/attachments/" + history + "/archive")), Map.of("version", 0, "reason", "Synthetic closed attempt")), 409);
        uploadFile(doctorSession, encounter, null, clinicalFile("closed.txt", "text/plain", new byte[]{65}), 409);
        assertThat(ok(request(doctorSession, post(url("/attachment-contexts/search")), Map.of("openOnly", true)), 200).get("totalElements").asLong()).isZero();
        assertThat(ok(request(doctorSession, post(url("/attachment-contexts/search")), Map.of()), 200).get("totalElements").asLong()).isEqualTo(1);
    }

    @Test void attachmentRealHttpMultipartLimitAndMissingPartUseActualServletParser() throws Exception {
        UUID encounter = visit("Synthetic multipart transport");
        Path multipartTemp = ((File)context.getServletContext().getAttribute(jakarta.servlet.ServletContext.TEMPDIR)).toPath();
        org.mockito.Mockito.doAnswer(invocation -> {
            // Inspect while the real servlet Part is still alive, before request cleanup could hide a spill.
            try (var files = Files.list(multipartTemp)) {
                assertThat(files.filter(file -> file.getFileName().toString().startsWith("upload_")).toList()).isEmpty();
            }
            return invocation.callRealMethod();
        }).when(blobs).put(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
        var client = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
        String origin = "http://127.0.0.1:" + port;
        var token = json.readTree(client.send(HttpRequest.newBuilder(URI.create(origin + "/api/auth/csrf")).GET().build(), HttpResponse.BodyHandlers.ofString()).body());
        var loggedIn = client.send(HttpRequest.newBuilder(URI.create(origin + "/api/auth/login"))
            .header(token.get("headerName").asText(), token.get("token").asText()).header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString("username=doc." + suffix + "&password=" + URLEncoder.encode(PASSWORD, StandardCharsets.UTF_8))).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(loggedIn.statusCode()).isEqualTo(204);
        token = json.readTree(client.send(HttpRequest.newBuilder(URI.create(origin + "/api/auth/csrf")).GET().build(), HttpResponse.BodyHandlers.ofString()).body());
        String boundary = "P5D-" + UUID.randomUUID();
        byte[] header = ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"limit.txt\"\r\nContent-Type: text/plain\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        byte[] footer = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII);
        for (int length : List.of(1, BlobStorage.MAX_BYTES, BlobStorage.MAX_BYTES + 1, BlobStorage.MAX_BYTES * 2)) {
            byte[] content = new byte[length]; Arrays.fill(content, (byte)'a');
            var response = client.send(HttpRequest.newBuilder(URI.create(origin + url("/encounters/" + encounter + "/attachments")))
                .header("X-Medora-Actor", doctor.toString()).header("X-Medora-Facility", facility.toString())
                .header(token.get("headerName").asText(), token.get("token").asText())
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .timeout(java.time.Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.concat(HttpRequest.BodyPublishers.ofByteArray(header), HttpRequest.BodyPublishers.ofByteArray(content), HttpRequest.BodyPublishers.ofByteArray(footer)))
                .build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(length > BlobStorage.MAX_BYTES ? 413 : 200);
        }
        var missing = client.send(HttpRequest.newBuilder(URI.create(origin + url("/encounters/" + encounter + "/attachments")))
            .header("X-Medora-Actor", doctor.toString()).header("X-Medora-Facility", facility.toString())
            .header(token.get("headerName").asText(), token.get("token").asText()).header("Content-Type", "multipart/form-data; boundary=" + boundary)
            .POST(HttpRequest.BodyPublishers.ofString("--" + boundary + "--\r\n")).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(missing.statusCode()).describedAs(missing.body()).isEqualTo(400);
        assertThat(jdbc.queryForObject("select count(*) from medora.attachment where encounter_id=?", Integer.class, encounter)).isEqualTo(2);
    }

    @Test void attachmentUploadSerializesWithOrderCancellationAndRejectsTerminalTechnicianWrite() throws Exception {
        var f = technicalFixture(); UUID order = id(serviceOrder(f, "p5d-race-order"));
        allocateOrder(order, 0, f, Instant.now().minusSeconds(1), "p5d-race-slot", 200);
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(invocation -> {
            entered.countDown(); assertThat(release.await(20, TimeUnit.SECONDS)).isTrue(); return invocation.callRealMethod();
        }).when(blobs).put(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
        var pool = Executors.newFixedThreadPool(2);
        try {
            var upload = pool.submit(() -> uploadFile(f.session(), f.encounter(), order, clinicalFile("race.txt", "text/plain", new byte[]{65}), 200));
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            var canceled = pool.submit(() -> orderAction(doctorSession, order, 1, "CANCEL", "Synthetic concurrent cancellation", null, "p5d-race-cancel", 200));
            release.countDown(); upload.get(30, TimeUnit.SECONDS); canceled.get(30, TimeUnit.SECONDS);
        } finally { release.countDown(); pool.shutdownNow(); org.mockito.Mockito.reset(blobs); }
        uploadFile(f.session(), f.encounter(), order, clinicalFile("terminal.txt", "text/plain", new byte[]{65}), 409);
        assertThat(ok(request(f.session(), post(url("/attachments/search")), Map.of()), 200).get("totalElements").asLong()).isEqualTo(1);
        // Assigned clinician may attach to a terminal order while the encounter remains open.
        var saved = uploadFile(doctorSession, f.encounter(), order, clinicalFile("clinical.txt", "text/plain", new byte[]{65}), 200);
        assertThat(ok(request(f.session(), get(url("/attachments/" + id(saved))), null), 200).get("canArchive").asBoolean()).isFalse();
        var downloaded = mvc.perform(get(url("/attachments/" + id(saved) + "/download")).session(f.session())
            .header("X-Medora-Actor", f.technician()).header("X-Medora-Facility", facility)).andReturn().getResponse();
        assertThat(downloaded.getStatus()).isEqualTo(200);
        assertThat(downloaded.getContentAsByteArray()).isEqualTo(new byte[]{65});
        ok(request(f.session(), post(url("/attachments/" + id(saved) + "/archive")), Map.of("version", 0, "reason", "Synthetic terminal attempt")), 409);
        UUID canonical = patient("Synthetic canonical attachment patient");
        jdbc.update("update medora.patient set merged_into_id=? where id=(select patient_id from medora.encounter where id=?)", canonical, f.encounter());
        assertThat(uploadFile(doctorSession, f.encounter(), order, clinicalFile("merged.txt", "text/plain", new byte[]{65}), 409)
            .get("error").asText()).isEqualTo("PATIENT_MERGED_USE_CANONICAL_RECORD");
        assertThat(ok(request(doctorSession, get(url("/attachments/" + id(saved))), null), 200).get("canArchive").asBoolean()).isFalse();
        assertThat(ok(request(doctorSession, get(url("/encounters/" + f.encounter())), null), 200).get("canUploadAttachment").asBoolean()).isFalse();
        assertThat(ok(request(doctorSession, post(url("/attachments/" + id(saved) + "/archive")), Map.of("version", 0, "reason", "Synthetic merged attempt")), 409)
            .get("error").asText()).isEqualTo("PATIENT_MERGED_USE_CANONICAL_RECORD");
    }

    @Test void attachmentMigrationFromV12PreservesExistingMetadataAndRejectsNullableContextRewrite() throws Exception {
        String database = "attachment_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        jdbc.execute("create database " + database);
        String upgradeUrl = JDBC_URL.replaceFirst("/postgres(?=\\?|$)", "/" + database);
        var legacy = new org.springframework.jdbc.core.JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(upgradeUrl, "postgres", ""));
        try {
            org.flywaydb.core.Flyway.configure().dataSource(upgradeUrl, "postgres", "").target("12").load().migrate();
            UUID clinic = UUID.randomUUID(), actor = UUID.randomUUID(), patient = UUID.randomUUID(), visit = UUID.randomUUID(), file = UUID.randomUUID();
            legacy.update("insert into medora.facility(id,code,name) values(?,'ATTUP','Synthetic attachment upgrade')", clinic);
            legacy.update("insert into medora.user_account(id,username,display_name,password_hash) values(?,'attachment.upgrade','Synthetic actor','not-a-login-hash')", actor);
            legacy.update("insert into medora.patient(id,facility_id,code,full_name,normalized_name,date_of_birth,sex) values(?,?,'ATTUP-P','Synthetic upgrade','synthetic upgrade','2000-01-02','UNKNOWN')", patient, clinic);
            legacy.update("insert into medora.encounter(id,facility_id,patient_id,doctor_id) values(?,?,?,?)", visit, clinic, patient, actor);
            String key = file + ".blob";
            byte[] bytes = new byte[]{65};
            String digest = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
            blobs.put(key, bytes, "text/plain");
            legacy.update("insert into medora.attachment(id,facility_id,encounter_id,filename,media_type,byte_size,sha256,storage_key,uploaded_by) values(?,?,?,'legacy.txt','text/plain',1,?,?,?)", file, clinic, visit, digest, key, actor);
            String before = legacy.queryForObject("select row_to_json(a)::text from medora.attachment a where id=?", String.class, file);
            org.flywaydb.core.Flyway.configure().dataSource(upgradeUrl, "postgres", "").load().migrate();
            assertThat(legacy.queryForObject("select row_to_json(a)::text from medora.attachment a where id=?", String.class, file)).isEqualTo(before);
            assertThat(blobs.get(key)).isEqualTo(bytes);
            assertThatThrownBy(() -> legacy.update("update medora.attachment set order_id=? where id=?", UUID.randomUUID(), file)).hasMessageContaining("immutable");
            assertThatThrownBy(() -> legacy.update("update medora.attachment set archived=true,archive_reason=' ',version=version+1 where id=?", file)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            legacy.update("update medora.attachment set archived=true,archive_reason='Synthetic archive',version=version+1 where id=?", file);
            assertThatThrownBy(() -> legacy.update("update medora.attachment set archived=false,version=version+1 where id=?", file)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        } finally { jdbc.execute("drop database " + database); }
        // Old-format imported metadata uses the same UUID.blob key as the published pre-V13 service.
        UUID legacyVisit = visit("Synthetic imported legacy attachment"), legacyFile = UUID.randomUUID();
        String legacyKey = legacyFile + ".blob";
        byte[] legacyBytes = "Synthetic legacy evidence".getBytes(StandardCharsets.UTF_8);
        blobs.put(legacyKey, legacyBytes, "text/plain");
        String legacyHash = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(legacyBytes));
        jdbc.update("insert into medora.attachment(id,facility_id,encounter_id,filename,media_type,byte_size,sha256,storage_key,uploaded_by) values(?,?,?,'legacy.txt','text/plain',?,?,?,?)",
            legacyFile, facility, legacyVisit, legacyBytes.length, legacyHash, legacyKey, doctor);
        var downloaded = mvc.perform(get(url("/attachments/" + legacyFile + "/download")).session(doctorSession)
            .header("X-Medora-Actor", doctor).header("X-Medora-Facility", facility)).andReturn().getResponse();
        assertThat(downloaded.getStatus()).isEqualTo(200);
        assertThat(downloaded.getContentAsByteArray()).isEqualTo(legacyBytes);
    }

    @Test void attachmentS3ProtocolContractUsesConditionalCreateAndKeepsUnknownOutcomeUntilRollback() throws Exception {
        // Local protocol stub, not evidence of a live S3 provider or its bucket policy.
        var server = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var objects = ConcurrentHashMap.<String>newKeySet();
        var collision = new java.util.concurrent.atomic.AtomicBoolean(true);
        var deletes = new java.util.concurrent.atomic.AtomicInteger();
        var unavailable = new java.util.concurrent.atomic.AtomicBoolean();
        var slow = new java.util.concurrent.atomic.AtomicBoolean();
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var handlers = Executors.newCachedThreadPool();
        server.setExecutor(handlers);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                String key = exchange.getRequestURI().getPath();
                if (unavailable.get()) {
                    attempts.incrementAndGet();
                    if (slow.get()) {
                        if (exchange.getRequestMethod().equals("GET")) {
                            // Progress stays below the idle timeout; the whole-call deadline must stop this trickle.
                            exchange.sendResponseHeaders(200, 100);
                            for (int part = 0; part < 32; part++) {
                                exchange.getResponseBody().write(65); exchange.getResponseBody().flush();
                                try { Thread.sleep(1000); }
                                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return; }
                            }
                            return;
                        }
                        try { Thread.sleep(16000); }
                        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return; }
                    }
                    byte[] error = "<Error><Code>ServiceUnavailable</Code></Error>".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(503, error.length); exchange.getResponseBody().write(error);
                    return;
                }
                if (exchange.getRequestMethod().equals("PUT")) {
                    assertThat(exchange.getRequestHeaders().getFirst("If-None-Match")).isEqualTo("*");
                    if (collision.get()) {
                        byte[] error = "<Error><Code>PreconditionFailed</Code><Message>Synthetic existing object</Message></Error>".getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(412, error.length); exchange.getResponseBody().write(error);
                    } else { objects.add(key); exchange.sendResponseHeaders(200, -1); }
                } else if (exchange.getRequestMethod().equals("DELETE")) {
                    objects.remove(key); deletes.incrementAndGet(); exchange.sendResponseHeaders(204, -1);
                } else {
                    exchange.sendResponseHeaders(200, 1); exchange.getResponseBody().write(65);
                }
            }
        });
        server.start();
        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        for (String[] partial : List.of(new String[]{"synthetic-access", ""}, new String[]{"", "synthetic-secret"})) {
            assertThatThrownBy(() -> new BlobStorage("s3", "target/test-attachments", endpoint,
                "us-east-1", "synthetic-private", partial[0], partial[1])).isInstanceOf(IllegalArgumentException.class);
        }
        try (var s3 = new BlobStorage("s3", "target/test-attachments", "http://127.0.0.1:" + server.getAddress().getPort(),
            "us-east-1", "synthetic-private", "synthetic-access", "synthetic-secret")) {
            org.mockito.Mockito.doAnswer(call -> { s3.put(call.getArgument(0), call.getArgument(1), call.getArgument(2)); return null; })
                .when(blobs).put(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
            org.mockito.Mockito.doAnswer(call -> { s3.removeUncommitted(call.getArgument(0)); return null; })
                .when(blobs).removeUncommitted(org.mockito.ArgumentMatchers.anyString());
            org.mockito.Mockito.doAnswer(call -> s3.get(call.getArgument(0))).when(blobs).get(org.mockito.ArgumentMatchers.anyString());
            UUID encounter = visit("Synthetic S3 protocol");
            var file = clinicalFile("protocol.txt", "text/plain", new byte[]{65});
            uploadFile(doctorSession, encounter, null, file, 503);
            assertThat(deletes.get()).isZero(); assertThat(objects).isEmpty();
            collision.set(false);
            // Explicitly inject the UNKNOWN callback; the surrounding real transaction then rolls back.
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                try {
                    var uploaded = uploadFile(doctorSession, encounter, null, file, 200);
                    assertThat(objects).containsExactly("/synthetic-private/" + id(uploaded) + ".blob");
                    var callbacks = TransactionSynchronizationManager.getSynchronizations().stream()
                        .filter(sync -> sync.getClass().getEnclosingClass() == AttachmentService.class).toList();
                    assertThat(callbacks).hasSize(1);
                    callbacks.get(0).afterCompletion(TransactionSynchronization.STATUS_UNKNOWN);
                    assertThat(objects).hasSize(1); assertThat(deletes.get()).isZero();
                    status.setRollbackOnly();
                } catch (Exception exception) { throw new IllegalStateException(exception); }
            });
            assertThat(objects).isEmpty(); assertThat(deletes.get()).isEqualTo(1);
            assertThat(jdbc.queryForObject("select count(*) from medora.attachment where encounter_id=?", Integer.class, encounter)).isZero();
            var committed = uploadFile(doctorSession, encounter, null, file, 200);
            assertThat(objects).hasSize(1); assertThat(deletes.get()).isEqualTo(1);
            var downloaded = mvc.perform(get(url("/attachments/" + id(committed) + "/download")).session(doctorSession)
                .header("X-Medora-Actor", doctor).header("X-Medora-Facility", facility)).andReturn().getResponse();
            assertThat(downloaded.getStatus()).isEqualTo(200);
            assertThat(downloaded.getContentAsByteArray()).isEqualTo(new byte[]{65});
            unavailable.set(true);
            uploadFile(doctorSession, encounter, null, file, 503);
            assertThat(attempts.get()).isEqualTo(2);
            assertThat(jdbc.queryForObject("select count(*) from medora.attachment where encounter_id=?", Integer.class, encounter)).isEqualTo(1);
            assertThat(deletes.get()).isEqualTo(1);
            slow.set(true); attempts.set(0);
            long started = System.nanoTime();
            uploadFile(doctorSession, encounter, null, file, 503);
            assertThat(java.time.Duration.ofNanos(System.nanoTime() - started)).isLessThan(java.time.Duration.ofSeconds(30));
            assertThat(attempts.get()).isBetween(1, 2);
            assertThat(objects).hasSize(1);
            attempts.set(0); started = System.nanoTime();
            ok(request(doctorSession, get(url("/attachments/" + id(committed) + "/download")), null), 503);
            assertThat(java.time.Duration.ofNanos(System.nanoTime() - started)).isLessThan(java.time.Duration.ofSeconds(30));
            assertThat(attempts.get()).isBetween(1, 2);
        } finally { org.mockito.Mockito.reset(blobs); server.stop(0); handlers.shutdownNow(); }
    }

    @BeforeEach void careStaff() throws Exception {
        pharmacist = account("pharm", "PHARMACIST");
        account("manager", "CLINIC_MANAGER");
        pharmacySession = login("pharm." + suffix);
        managerSession = login("manager." + suffix);
    }
    Map<String,Object> medicationInput(String code, String ingredient) {
        return new LinkedHashMap<>(Map.of("code",code,"name","Thuốc thử " + code,
            "ingredientCode",ingredient,"unit","tablet","enabled",true));
    }
    UUID medicine(String code) throws Exception {
        return id(ok(request(managerSession,post(url("/medications")),medicationInput(code,"ING")),200));
    }
    UUID visit(String name) throws Exception {
        UUID encounter = walkIn(patient(name));
        start(encounter);
        return encounter;
    }
    Map<String,Object> item(UUID medicine) {
        return new LinkedHashMap<>(Map.of("medicationId",medicine,"dose","Synthetic dose","route","Synthetic route",
            "frequency","Synthetic frequency","durationDays",2,"quantity",4,"instructions","Synthetic instructions"));
    }
    UUID draft(UUID encounter, UUID medicine) throws Exception {
        return id(ok(request(doctorSession,post(url("/encounters/" + encounter + "/prescriptions")),
            Map.of("items",List.of(item(medicine)))),200));
    }
    void safetyData(UUID encounter) throws Exception {
        ok(request(managerSession,put(url("/medication-policy")),
            Map.of("source","Synthetic reviewed source","dataVersion","p5-test","enabled",true)),200);
        ok(request(nurseSession,put(url("/encounters/" + encounter + "/medication-profile")),
            Map.of("allergyStatus","KNOWN_NONE","allergyCodes",List.of(),"conditionCodes",List.of(),"currentMedicationIds",List.of())),200);
    }
    Map<String,Object> reviewedIssue(UUID prescription) throws Exception {
        var current = ok(request(doctorSession,get(url("/prescriptions/" + prescription)),null),200);
        var safety = ok(request(doctorSession,get(url("/prescriptions/" + prescription + "/safety")),null),200);
        List<String> warnings = new ArrayList<>();
        safety.get("warnings").forEach(warning -> warnings.add(warning.get("id").asText()));
        return new LinkedHashMap<>(Map.of("version",current.get("version").asLong(),"pharmacistId",pharmacist,
            "safetyRevision",safety.get("safetyRevision").asText(),"acknowledgedWarnings",warnings));
    }
    JsonNode issue(UUID prescription, String key, Map<String,Object> input, int status) throws Exception {
        return ok(request(doctorSession,post(url("/prescriptions/" + prescription + "/issue"))
            .header("Idempotency-Key",key),input),status);
    }
    Map<String,Object> rule(UUID medicine, UUID other, String severity) {
        return new LinkedHashMap<>(Map.of("medicationId",medicine,"otherMedicationId",other,"kind","INTERACTION",
            "severity",severity,"overridable",false,"message","Synthetic interaction","source","Synthetic rule source","enabled",true));
    }

    record TechnicalFixture(UUID encounter,Resources resources,UUID technician,MockHttpSession session) { }
    TechnicalFixture technicalFixture() throws Exception {
        UUID encounter=visit("Nguyễn kỹ thuật "+suffix), technician=account("tech","TECHNICIAN");
        var resources=resources();
        ok(request(adminSession,post(url("/provider-services")),Map.of("providerId",technician,"serviceId",resources.service())),204);
        ok(request(adminSession,post(url("/staff-schedules")),Map.of("providerId",technician,"kind","WORK",
            "startsAt",Instant.now().minusSeconds(7200).toString(),"endsAt",Instant.now().plusSeconds(43200).toString())),201);
        return new TechnicalFixture(encounter,resources,technician,login("tech."+suffix));
    }
    Map<String,Object> orderInput(UUID service) {
        return Map.of("serviceId",service,"reason","Synthetic order","priority","ROUTINE","preparation","","required",true,"kind","LAB");
    }
    JsonNode serviceOrder(TechnicalFixture fixture,String key) throws Exception {
        return ok(request(doctorSession,post(url("/encounters/"+fixture.encounter()+"/orders")).header("Idempotency-Key",key),
            orderInput(fixture.resources().service())),200);
    }
    JsonNode allocateOrder(UUID order,long version,TechnicalFixture fixture,Instant startsAt,String key,int status) throws Exception {
        return ok(request(doctorSession,put(url("/orders/"+order+"/allocation")).header("Idempotency-Key",key),
            Map.of("version",version,"staffId",fixture.technician(),"roomId",fixture.resources().room(),
                "startsAt",startsAt.toString(),"reason","Synthetic allocation")),status);
    }
    JsonNode orderAction(MockHttpSession session,UUID order,long version,String action,String reason,String result,String key,int status) throws Exception {
        var input=new LinkedHashMap<String,Object>(Map.of("version",version,"action",action));
        if(reason!=null)input.put("reason",reason);
        if(result!=null)input.put("result",result);
        var call=post(url("/orders/"+order+"/actions"));
        if(key!=null)call.header("Idempotency-Key",key);
        return ok(request(session,call,input),status);
    }
    @Test void procedureLifecycleSeparatesAllocationExecutionResolutionAndReview() throws Exception {
        var f=technicalFixture(); var created=serviceOrder(f,"p5c-create-lifecycle"); UUID order=id(created);
        assertThat(created.get("status").asText()).isEqualTo("PENDING_ALLOCATION");
        assertThat(created.get("canAllocate").asBoolean()).isTrue();
        assertThat(created.has("scopeDoctorId")).isFalse();
        assertThat(jdbc.queryForObject("select count(*) from medora.resource_booking where procedure_order_id=?",Integer.class,order)).isZero();
        allocateOrder(order,0,f,Instant.now().plusSeconds(3600),"p5c-future-slot",200);
        assertThat(orderAction(f.session(),order,1,"START",null,null,"p5c-outside-slot",409).get("error").asText()).isEqualTo("OUTSIDE_ALLOCATED_SLOT");
        orderAction(f.session(),order,1,"NOT_PERFORMED","No premature resolution",null,"p5c-unstarted-not",409);
        orderAction(f.session(),order,1,"DELAY"," ",null,"p5c-missing-delay",422);
        orderAction(f.session(),order,1,"DELAY","Synthetic delay",null,"p5c-delay",200);
        assertThat(ok(request(f.session(),get(url("/orders/"+order)),null),200).get("reservationActive").asBoolean()).isFalse();
        assertThat(jdbc.queryForObject("select count(*) from medora.resource_booking where procedure_order_id=? and active",Integer.class,order)).isZero();
        allocateOrder(order,1,f,Instant.now().minusSeconds(1),"p5c-stale-allocation",409);
        allocateOrder(order,2,f,Instant.now().minusSeconds(1),"p5c-reallocate",200);
        orderAction(f.session(),order,3,"START",null,null,"p5c-start",200);
        orderAction(doctorSession,order,4,"CANCEL","Cannot cancel in progress",null,"p5c-illegal-cancel",409);
        orderAction(f.session(),order,4,"COMPLETE",null,null,"p5c-missing-result",422);
        var completed=orderAction(f.session(),order,4,"COMPLETE",null,"Synthetic result","p5c-complete",200);
        assertThat(completed.get("canComplete").asBoolean()).isFalse();
        orderAction(f.session(),order,4,"COMPLETE",null,"Synthetic result","p5c-complete",200);
        orderAction(f.session(),order,5,"START",null,null,"p5c-terminal-start",409);
        var reviewed=ok(request(doctorSession,post(url("/orders/"+order+"/review")).header("Idempotency-Key","p5c-review"),
            Map.of("version",5,"reason","Synthetic acknowledgement")),200);
        assertThat(reviewed.get("canReview").asBoolean()).isFalse();
        assertThat(jdbc.queryForObject("select status from medora.encounter where id=?",String.class,f.encounter())).isEqualTo("IN_CONSULTATION");
        assertThat(jdbc.queryForObject("select count(*) from medora.procedure_event where order_id=?",Integer.class,order)).isEqualTo(7);
        var history=ok(request(f.session(),get(url("/orders/"+order+"/events")).param("page","1").param("size","2"),null),200);
        assertThat(history.get("totalElements").asLong()).isEqualTo(7);
        assertThat(history.get("items").size()).isEqualTo(2);
        assertThat(history.get("items").get(0).get("actorName").asText()).startsWith("Synthetic");
        assertThatThrownBy(()->jdbc.update("update medora.procedure_event set reason='tampered' where order_id=?",order)).hasMessageContaining("append-only");
        assertThatThrownBy(()->jdbc.update("update medora.procedure_order set result='tampered' where id=?",order)).hasMessageContaining("immutable");
    }
    @Test void procedureNotPerformedRequiresStartedAssignedWorkAndReason() throws Exception {
        var f=technicalFixture(); UUID order=id(serviceOrder(f,"p5c-not-create"));
        orderAction(doctorSession,order,0,"CANCEL"," ",null,"p5c-cancel-no-reason",422);
        allocateOrder(order,0,f,Instant.now().minusSeconds(1),"p5c-not-allocate",200);
        orderAction(f.session(),order,1,"START",null,null,"p5c-not-start",200);
        orderAction(f.session(),order,2,"NOT_PERFORMED",null,null,"p5c-not-no-reason",422);
        var stopped=orderAction(f.session(),order,2,"NOT_PERFORMED","Synthetic unable to perform",null,"p5c-not-resolve",200);
        assertThat(stopped.get("status").asText()).isEqualTo("NOT_PERFORMED");
        assertThat(jdbc.queryForObject("select count(*) from medora.resource_booking where procedure_order_id=? and active",Integer.class,order)).isZero();
        orderAction(f.session(),order,3,"COMPLETE",null,"Cannot overwrite","p5c-not-terminal",409);
        UUID pending=id(serviceOrder(f,"p5c-cancel-create"));
        var canceled=orderAction(doctorSession,pending,0,"CANCEL","Synthetic no longer needed",null,"p5c-cancel",200);
        assertThat(canceled.get("status").asText()).isEqualTo("CANCELED");
        allocateOrder(pending,1,f,Instant.now(),"p5c-cancel-reallocate",409);
    }
    @Test void procedureReplayIsSerializedAndRechecksCurrentAssignmentBeforeSnapshot() throws Exception {
        var f=technicalFixture(); var gate=new CountDownLatch(1); var executor=Executors.newFixedThreadPool(2);
        UUID order;
        try {
            var first=executor.submit(()->{gate.await();return serviceOrder(f,"p5c-concurrent-create");});
            var second=executor.submit(()->{gate.await();return serviceOrder(f,"p5c-concurrent-create");}); gate.countDown();
            order=id(first.get(30,TimeUnit.SECONDS)); assertThat(id(second.get(30,TimeUnit.SECONDS))).isEqualTo(order);
        } finally {executor.shutdownNow();}
        assertThat(jdbc.queryForObject("select count(*) from medora.procedure_order where encounter_id=?",Integer.class,f.encounter())).isEqualTo(1);
        allocateOrder(order,0,f,Instant.now().minusSeconds(1),"p5c-concurrent-slot",200);
        // Read the selected task first, materializing this freshly logged-in actor's CSRF token before concurrent writes.
        assertThat(ok(request(f.session(),get(url("/orders/"+order)),null),200).get("canStart").asBoolean()).isTrue();
        var startGate=new CountDownLatch(1); var starters=Executors.newFixedThreadPool(2);
        try {
            var first=starters.submit(()->{startGate.await();return orderAction(f.session(),order,1,"START",null,null,"p5c-concurrent-start",200);});
            var second=starters.submit(()->{startGate.await();return orderAction(f.session(),order,1,"START",null,null,"p5c-concurrent-start",200);}); startGate.countDown();
            assertThat(first.get(30,TimeUnit.SECONDS).get("version").asLong()).isEqualTo(2);
            assertThat(second.get(30,TimeUnit.SECONDS).get("version").asLong()).isEqualTo(2);
        } finally {starters.shutdownNow();}
        assertThat(jdbc.queryForObject("select count(*) from medora.procedure_event where order_id=? and action='START'",Integer.class,order)).isEqualTo(1);
        assertThat(orderAction(f.session(),order,2,"COMPLETE",null,"Different action","p5c-concurrent-start",409).get("error").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        jdbc.update("delete from medora.user_role_assignment where facility_id=? and user_account_id=? and role_code='TECHNICIAN'",facility,f.technician());
        assertThat(orderAction(f.session(),order,1,"START",null,null,"p5c-concurrent-start",403).get("error").asText()).isEqualTo("FORBIDDEN");
        assertThat(jdbc.queryForObject("select response from medora.request_result where facility_id=? and kind='PROCEDURE_ACTION'",String.class,facility)).doesNotContain("canStart","canCancel");
    }
    @Test void procedureSearchAndLookupsAreNamedPrivateScopedAndAccentAware() throws Exception {
        var f=technicalFixture();
        // Synthetic catalog setup; the observed search and selection go through the real HTTP application.
        jdbc.update("update medora.clinic_service set name='Xét nghiệm máu' where id=?",f.resources().service());
        jdbc.update("update medora.room set name='Phòng kỹ thuật' where id=?",f.resources().room());
        jdbc.update("update medora.user_account set display_name='ĐẶNG    kỹ thuật' where id=?",f.technician());
        for(String q:List.of("Đặng kỹ thuật","Dang ky thuat","ĐẶNG KỸ THUẬT",java.text.Normalizer.normalize("Đặng kỹ thuật",java.text.Normalizer.Form.NFD),"  Đặng    kỹ thuật  ")) {
            var staff=ok(request(doctorSession,post(url("/scheduling-references/staff/search")),Map.of("role","TECHNICIAN","q",q,"serviceId",f.resources().service())),200);
            assertThat(staff.size()).isEqualTo(1);
            assertThat(id(staff.get(0))).isEqualTo(f.technician());
        }
        assertThat(ok(request(doctorSession,post(url("/scheduling-references/staff/search")),Map.of("role","TECHNICIAN")),200).size()).isEqualTo(1);
        UUID order=id(serviceOrder(f,"p5c-search-create"));
        for(String q:List.of("Xét nghiệm","Xet nghiem")) {
            var found=ok(request(doctorSession,post(url("/orders/search")),Map.of("q",q,"size",1)),200);
            assertThat(found.get("totalElements").asLong()).isEqualTo(1);
            assertThat(id(found.get("items").get(0))).isEqualTo(order);
            assertThat(found.get("items").get(0).get("orderedByName").asText()).isEqualTo("Synthetic doc");
            assertThat(ok(request(doctorSession,get(url("/scheduling-references/services")).param("q",q),null),200).size()).isEqualTo(1);
        }
        for(String q:List.of("Phòng kỹ thuật","Phong ky thuat"))
            assertThat(ok(request(doctorSession,get(url("/scheduling-references/rooms")).param("q",q),null),200).size()).isEqualTo(1);
        for(String q:List.of("Nguyễn","Nguyen"))
            assertThat(ok(request(doctorSession,post(url("/order-contexts/search")),Map.of("q",q)),200).get("totalElements").asLong()).isEqualTo(1);
        assertThat(ok(request(otherDoctorSession,post(url("/orders/search")),Map.of()),200).get("totalElements").asLong()).isZero();
        assertThat(ok(request(f.session(),post(url("/procedure-queue/search")),Map.of()),200).get("totalElements").asLong()).isZero();
        assertThat(ok(request(otherDoctorSession,post(url("/encounters/"+f.encounter()+"/orders")).header("Idempotency-Key","p5c-wrong-doctor"),orderInput(f.resources().service())),403).get("error").asText()).isEqualTo("PROCEDURE_NOT_ASSIGNED");
        ok(request(doctorSession,post(url("/encounters/"+f.encounter()+"/orders")).header("Idempotency-Key","p5c-unknown-service"),orderInput(UUID.randomUUID())),404);
        allocateOrder(order,0,f,Instant.now().minusSeconds(1),"p5c-search-allocate",200);
        var queue=ok(request(f.session(),post(url("/procedure-queue/search")),Map.of("q","Xet nghiem")),200);
        assertThat(queue.get("totalElements").asLong()).isEqualTo(1);
        assertThat(queue.get("items").get(0).get("roomName").asText()).isEqualTo("Phòng kỹ thuật");
        UUID other=account("othertech","TECHNICIAN"); var otherSession=login("othertech."+suffix);
        assertThat(orderAction(otherSession,order,1,"START",null,null,"p5c-wrong-performer",403).get("error").asText()).isEqualTo("PROCEDURE_NOT_ASSIGNED");
        for(String suffix:List.of("","/events"))
            assertThat(ok(request(otherSession,get(url("/orders/"+order+suffix)),null),403).get("error").asText()).isEqualTo("PROCEDURE_NOT_ASSIGNED");
        assertThat(ok(request(adminSession,get(url("/orders/"+UUID.randomUUID())),null),403).get("error").asText()).isEqualTo("FORBIDDEN");
        ok(request(doctorSession,get(url("/orders/"+UUID.randomUUID())),null),404);
        UUID foreignPatient=UUID.randomUUID(),foreignVisit=UUID.randomUUID(),foreignService=UUID.randomUUID(),foreignOrder=UUID.randomUUID();
        jdbc.update("insert into medora.patient(id,facility_id,code,full_name,normalized_name,date_of_birth,sex) values(?,?,?,'Synthetic foreign patient','synthetic foreign patient','2000-01-01','UNKNOWN')",
            foreignPatient,otherFacility,"FOREIGN-"+suffix);
        jdbc.update("insert into medora.encounter(id,facility_id,patient_id,doctor_id,status) values(?,?,?,?,'IN_CONSULTATION')",foreignVisit,otherFacility,foreignPatient,doctor);
        jdbc.update("insert into medora.clinic_service(id,facility_id,code,name,duration_minutes,buffer_minutes) values(?,?,'FOREIGN','Synthetic foreign service',20,0)",foreignService,otherFacility);
        jdbc.update("insert into medora.procedure_order(id,facility_id,encounter_id,service_id,service_name,reason,priority,preparation,required,kind) values(?,?,?,?,'Synthetic foreign service','Synthetic','ROUTINE','',true,'LAB')",
            foreignOrder,otherFacility,foreignVisit,foreignService);
        for(String suffix:List.of("","/events")) {
            var denied=ok(request(doctorSession,get(url("/orders/"+foreignOrder+suffix)),null),404);
            assertThat(denied.toString()).doesNotContain("Synthetic foreign patient","Synthetic foreign service");
        }
        orderAction(doctorSession,order,1,"CANCEL","Synthetic cancel",null,"p5c-search-cancel",200);
        assertThat(ok(request(f.session(),post(url("/procedure-queue/search")),Map.of()),200).get("totalElements").asLong()).isZero();
        assertThat(ok(request(f.session(),post(url("/procedure-queue/search")),Map.of("includeHistory",true)),200).get("totalElements").asLong()).isEqualTo(1);
        assertThat(ok(request(f.session(),post(url("/procedure-queue/search")),Map.of("status","CANCELED")),200).get("totalElements").asLong()).isEqualTo(1);
        assertThat(ok(request(f.session(),get(url("/procedure-queue")),null),200).size()).isZero();
        ok(request(doctorSession,post(url("/orders/search")),Map.of("q","x")),422);
        assertThat(ok(request(doctorSession,post(url("/orders/search")),Map.of("q","%_")),200).get("totalElements").asLong()).isZero();
    }
    @Test void competingAllocationsAndEventFailureCannotPartiallyReserveResources() throws Exception {
        var f=technicalFixture(); UUID first=id(serviceOrder(f,"p5c-race-order-one")), second=id(serviceOrder(f,"p5c-race-order-two"));
        Instant slot=Instant.now().plusSeconds(3600); var gate=new CountDownLatch(1); var pool=Executors.newFixedThreadPool(2);
        try {
            var results=new ArrayList<Future<Result>>();
            for(UUID order:List.of(first,second))results.add(pool.submit(()->{gate.await();return request(doctorSession,
                put(url("/orders/"+order+"/allocation")).header("Idempotency-Key","p5c-race-"+order),Map.of("version",0,
                    "staffId",f.technician(),"roomId",f.resources().room(),"startsAt",slot.toString(),"reason","Synthetic race"));}));
            gate.countDown(); assertThat(List.of(results.get(0).get(30,TimeUnit.SECONDS).status(),results.get(1).get(30,TimeUnit.SECONDS).status())).containsExactlyInAnyOrder(200,409);
        } finally {pool.shutdownNow();}
        assertThat(jdbc.queryForObject("select count(*) from medora.resource_booking where procedure_order_id in (?,?) and active",Integer.class,first,second)).isEqualTo(2);
        UUID loser=jdbc.queryForObject("select id from medora.procedure_order where encounter_id=? and status='PENDING_ALLOCATION'",UUID.class,f.encounter());
        assertThat(jdbc.queryForObject("select count(*) from medora.resource_booking where procedure_order_id=?",Integer.class,loser)).isZero();
        jdbc.execute("create function medora.p5c_event_fault() returns trigger language plpgsql as $$ begin raise exception 'Synthetic event append fault'; end; $$");
        jdbc.execute("create trigger p5c_event_fault before insert on medora.procedure_event for each row when (new.order_id='"+loser+"'::uuid) execute function medora.p5c_event_fault()");
        try {
            allocateOrder(loser,0,f,slot.plusSeconds(7200),"p5c-event-fault",500);
            assertThat(jdbc.queryForObject("select status from medora.procedure_order where id=?",String.class,loser)).isEqualTo("PENDING_ALLOCATION");
            assertThat(jdbc.queryForObject("select count(*) from medora.resource_booking where procedure_order_id=?",Integer.class,loser)).isZero();
            assertThat(jdbc.queryForObject("select count(*) from medora.request_result where facility_id=? and request_key='p5c-event-fault'",Integer.class,facility)).isZero();
        } finally {jdbc.execute("drop trigger p5c_event_fault on medora.procedure_event");jdbc.execute("drop function medora.p5c_event_fault()");}
    }
    @Test void procedureReplayAfterClosurePreservesHistoryButNeverRestoresCapabilities() throws Exception {
        var f=technicalFixture(); UUID order=id(serviceOrder(f,"p5c-closed-create"));
        orderAction(doctorSession,order,0,"CANCEL","Synthetic closure resolution",null,"p5c-closed-cancel",200);
        var review=Map.of("version",1,"reason","Synthetic closure review");
        ok(request(doctorSession,post(url("/orders/"+order+"/review")).header("Idempotency-Key","p5c-closed-review"),review),200);
        // Isolate historical replay ordering; Stage56/P4 exercise the actual closure checklist through HTTP.
        jdbc.update("update medora.encounter set status='COMPLETED',completed_at=current_timestamp,completed_by=? where id=?",doctor,f.encounter());
        var replay=serviceOrder(f,"p5c-closed-create");
        assertThat(ok(request(doctorSession,post(url("/order-contexts/search")),Map.of()),200).get("totalElements").asLong()).isZero();
        assertThat(id(replay)).isEqualTo(order);
        assertThat(replay.get("status").asText()).isEqualTo("PENDING_ALLOCATION");
        assertThat(replay.get("currentStatus").asText()).isEqualTo("CANCELED");
        assertThat(replay.get("canAllocate").asBoolean()).isFalse();
        assertThat(replay.get("canCancel").asBoolean()).isFalse();
        orderAction(doctorSession,order,0,"CANCEL","Synthetic closure resolution",null,"p5c-closed-cancel",200);
        ok(request(doctorSession,post(url("/orders/"+order+"/review")).header("Idempotency-Key","p5c-closed-review"),review),200);
        ok(request(doctorSession,post(url("/encounters/"+f.encounter()+"/orders")).header("Idempotency-Key","p5c-new-after-closed"),orderInput(f.resources().service())),409);
        assertThat(jdbc.queryForObject("select count(*) from medora.procedure_event where order_id=?",Integer.class,order)).isEqualTo(3);
    }
    @Test void reassignmentAndMergedPatientsBlockNewWorkBeforeAnyStoredResponseLeaks() throws Exception {
        var f=technicalFixture(); UUID order=id(serviceOrder(f,"p5c-reassign-create"));
        allocateOrder(order,0,f,Instant.now().plusSeconds(3600),"p5c-reassign-slot",200);
        orderAction(f.session(),order,1,"DELAY","Synthetic reassignment",null,"p5c-old-delay",200);
        UUID replacement=account("replacementtech","TECHNICIAN");
        ok(request(adminSession,post(url("/provider-services")),Map.of("providerId",replacement,"serviceId",f.resources().service())),204);
        ok(request(adminSession,post(url("/staff-schedules")),Map.of("providerId",replacement,"kind","WORK",
            "startsAt",Instant.now().minusSeconds(7200).toString(),"endsAt",Instant.now().plusSeconds(43200).toString())),201);
        var changed=new TechnicalFixture(f.encounter(),f.resources(),replacement,login("replacementtech."+suffix));
        allocateOrder(order,2,changed,Instant.now().minusSeconds(1),"p5c-reassigned",200);
        assertThat(orderAction(f.session(),order,1,"DELAY","Synthetic reassignment",null,"p5c-old-delay",403).get("error").asText()).isEqualTo("PROCEDURE_NOT_ASSIGNED");
        UUID canonical=patient("Canonical technical "+suffix);
        jdbc.update("update medora.patient set merged_into_id=? where id=(select patient_id from medora.encounter where id=?)",canonical,f.encounter());
        assertThat(ok(request(doctorSession,get(url("/encounters/"+f.encounter())),null),200).get("canCreateOrder").asBoolean()).isFalse();
        assertThat(ok(request(changed.session(),get(url("/orders/"+order)),null),200).get("canStart").asBoolean()).isFalse();
        assertThat(orderAction(changed.session(),order,3,"START",null,null,"p5c-merged-start",409).get("error").asText()).isEqualTo("PATIENT_MERGED_USE_CANONICAL_RECORD");
        ok(request(doctorSession,post(url("/encounters/"+f.encounter()+"/orders")).header("Idempotency-Key","p5c-merged-create"),orderInput(f.resources().service())),409);
        assertThat(ok(request(doctorSession,put(url("/encounters/"+f.encounter()+"/consultation-service")),Map.of("serviceId",f.resources().service(),
            "version",jdbc.queryForObject("select version from medora.encounter where id=?",Long.class,f.encounter()))),409).get("error").asText()).isEqualTo("PATIENT_MERGED_USE_CANONICAL_RECORD");
        assertThat(ok(request(doctorSession,post(url("/order-contexts/search")),Map.of()),200).get("totalElements").asLong()).isZero();
    }

    @Test void scheduledRescheduleExcludesItsOwnReservationAndCancellationReleasesIt() throws Exception {
        var f=technicalFixture(); UUID order=id(serviceOrder(f,"p5c-direct-reschedule-create"));
        Instant slot=Instant.now().plusSeconds(3600).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        allocateOrder(order,0,f,slot,"p5c-direct-reschedule-first",200);
        Instant moved=slot.plusSeconds(60);
        var rescheduled=allocateOrder(order,1,f,moved,"p5c-direct-reschedule-overlap",200);
        assertThat(rescheduled.get("status").asText()).isEqualTo("SCHEDULED");
        assertThat(jdbc.queryForList("select starts_at from medora.resource_booking where procedure_order_id=? and active",java.time.OffsetDateTime.class,order))
            .hasSize(2).allSatisfy(start -> assertThat(start.toInstant()).isEqualTo(moved));
        orderAction(doctorSession,order,2,"CANCEL","Synthetic scheduled cancellation",null,"p5c-cancel-scheduled",200);
        assertThat(jdbc.queryForObject("select count(*) from medora.resource_booking where procedure_order_id=? and active",Integer.class,order)).isZero();
        UUID delayed=id(serviceOrder(f,"p5c-delay-cancel-create"));
        allocateOrder(delayed,0,f,slot,"p5c-delay-cancel-slot",200);
        orderAction(f.session(),delayed,1,"DELAY","Synthetic delay",null,"p5c-delay-before-cancel",200);
        orderAction(doctorSession,delayed,2,"CANCEL","Synthetic delayed cancellation",null,"p5c-cancel-delayed",200);
        assertThat(jdbc.queryForObject("select count(*) from medora.resource_booking where procedure_order_id=? and active",Integer.class,delayed)).isZero();
    }
    @Test void procedureRoleReviewAndLegacyCreatedBoundariesRemainExplicit() throws Exception {
        var f=technicalFixture(); UUID order=id(serviceOrder(f,"p5c-review-boundary-create"));
        var input=Map.of("version",0,"reason","Synthetic review");
        ok(request(doctorSession,post(url("/orders/"+order+"/review")).header("Idempotency-Key","p5c-premature-review"),input),409);
        orderAction(f.session(),order,0,"CANCEL","Wrong role",null,"p5c-tech-cancel",403);
        orderAction(doctorSession,order,0,"START",null,null,"p5c-doctor-start",403);
        orderAction(doctorSession,order,0,"NOT_PERFORMED","Wrong role",null,"p5c-doctor-not",403);
        // Synthetic legacy fixture represents an existing V5 CREATED row; normal create remains PENDING_ALLOCATION.
        jdbc.update("update medora.procedure_order set status='CREATED' where id=?",order);
        allocateOrder(order,0,f,Instant.now().plusSeconds(3600),"p5c-legacy-allocation",200);
        orderAction(doctorSession,order,1,"CANCEL","Synthetic resolution",null,"p5c-review-boundary-cancel",200);
        var review=Map.of("version",2,"reason","Synthetic final acknowledgement");
        assertThat(ok(request(otherDoctorSession,post(url("/orders/"+order+"/review")).header("Idempotency-Key","p5c-wrong-reviewer"),review),403).get("error").asText()).isEqualTo("PROCEDURE_NOT_ASSIGNED");
        var saved=ok(request(doctorSession,post(url("/orders/"+order+"/review")).header("Idempotency-Key","p5c-review-once"),review),200);
        assertThat(saved.get("reviewedByName").asText()).isEqualTo("Synthetic doc");
        assertThat(ok(request(doctorSession,post(url("/orders/"+order+"/review")).header("Idempotency-Key","p5c-review-twice"),Map.of("version",3,"reason","Cannot replace review")),409).get("error").asText()).isEqualTo("PROCEDURE_ALREADY_REVIEWED");
        UUID legacy=id(serviceOrder(f,"p5c-legacy-cancel-create"));
        jdbc.update("update medora.procedure_order set status='CREATED' where id=?",legacy);
        orderAction(doctorSession,legacy,0,"CANCEL","Synthetic legacy cancellation",null,"p5c-legacy-cancel",200);
    }
    @Test void procedureFingerprintAndCurrentDoctorScopeProtectReplaysAcrossActorsAndTargets() throws Exception {
        var f=technicalFixture(); UUID order=id(serviceOrder(f,"p5c-shared-actor-key"));
        UUID otherVisit=visit("Synthetic other target "+suffix);
        ok(request(doctorSession,post(url("/encounters/"+otherVisit+"/orders")).header("Idempotency-Key","p5c-shared-actor-key"),orderInput(f.resources().service())),409);
        // Explicit assignment fixture: the former doctor must lose access even to their stored response.
        jdbc.update("update medora.encounter set doctor_id=? where id=?",otherDoctor,f.encounter());
        assertThat(ok(request(doctorSession,post(url("/encounters/"+f.encounter()+"/orders")).header("Idempotency-Key","p5c-shared-actor-key"),orderInput(f.resources().service())),403).get("error").asText()).isEqualTo("PROCEDURE_NOT_ASSIGNED");
        var second=ok(request(otherDoctorSession,post(url("/encounters/"+f.encounter()+"/orders")).header("Idempotency-Key","p5c-shared-actor-key"),orderInput(f.resources().service())),200);
        assertThat(id(second)).isNotEqualTo(order);
        assertThat(jdbc.queryForObject("select count(*) from medora.request_result where facility_id=? and request_key='p5c-shared-actor-key'",Integer.class,facility)).isEqualTo(2);
        orderAction(otherDoctorSession,order,0,"CANCEL","Synthetic replay resolution",null,"p5c-new-doctor-cancel",200);
        var review=Map.of("version",1,"reason","Synthetic new doctor review");
        ok(request(otherDoctorSession,post(url("/orders/"+order+"/review")).header("Idempotency-Key","p5c-new-doctor-review"),review),200);
        jdbc.update("update medora.encounter set doctor_id=? where id=?",doctor,f.encounter());
        assertThat(ok(request(otherDoctorSession,post(url("/orders/"+order+"/review")).header("Idempotency-Key","p5c-new-doctor-review"),review),403).get("error").asText()).isEqualTo("PROCEDURE_NOT_ASSIGNED");
    }

    @Test void procedureReadRolesRequiredKeysAndWaitingStateAreEnforcedWithoutSideEffects() throws Exception {
        var f=technicalFixture(); UUID order=id(serviceOrder(f,"p5c-nurse-read-create"));
        assertThat(ok(request(nurseSession,get(url("/encounters/"+f.encounter()+"/orders")),null),200).size()).isEqualTo(1);
        assertThat(ok(request(nurseSession,get(url("/orders/"+order)),null),200).get("canAllocate").asBoolean()).isFalse();
        ok(request(nurseSession,get(url("/orders/"+order+"/events")),null),200);
        assertThat(ok(request(otherDoctorSession,get(url("/encounters/"+f.encounter()+"/orders")),null),403).get("error").asText()).isEqualTo("PROCEDURE_NOT_ASSIGNED");
        for(var session:List.of(nurseSession,f.session()))
            assertThat(ok(request(session,post(url("/encounters/"+f.encounter()+"/orders")).header("Idempotency-Key","p5c-wrong-write-role"),orderInput(f.resources().service())),403).get("error").asText()).isEqualTo("FORBIDDEN");
        ok(request(nurseSession,post(url("/orders/"+order+"/review")).header("Idempotency-Key","p5c-nurse-review"),Map.of("version",0,"reason","Wrong role")),403);
        for(String key:List.of("","bad key")) {
            var create=post(url("/encounters/"+f.encounter()+"/orders"));
            if(!key.isEmpty())create.header("Idempotency-Key",key);
            assertThat(ok(request(doctorSession,create,orderInput(f.resources().service())),422).get("error").asText()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        }
        assertThat(ok(request(doctorSession,put(url("/orders/"+order+"/allocation")),Map.of("version",0,"staffId",f.technician(),"roomId",f.resources().room(),"startsAt",Instant.now().toString(),"reason","Missing key")),422).get("error").asText()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(orderAction(doctorSession,order,0,"CANCEL","Missing key",null,null,422).get("error").asText()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        ok(request(doctorSession,post(url("/orders/"+order+"/review")),Map.of("version",0,"reason","Missing key")),422);
        UUID waiting=walkIn(patient("Synthetic waiting order "+suffix));
        ok(request(doctorSession,post(url("/encounters/"+waiting+"/orders")).header("Idempotency-Key","p5c-waiting-create"),orderInput(f.resources().service())),409);
        assertThat(jdbc.queryForObject("select count(*) from medora.procedure_event where order_id=?",Integer.class,order)).isEqualTo(1);
    }
    @Test void allocationMinimumDurationAndElapsedStartRemainEnforced() throws Exception {
        var f=technicalFixture(); UUID order=id(serviceOrder(f,"p5c-duration-create"));
        ok(request(adminSession,post(url("/services")),Map.of("code","TOOSHORT","name","Synthetic invalid short service",
            "durationMinutes",1,"bufferMinutes",0,"enabled",true)),422);
        assertThatThrownBy(()->jdbc.update("update medora.clinic_service set duration_minutes=1 where id=?",f.resources().service()))
            .hasMessageContaining("clinic_service_duration_minutes_check");
        assertThat(allocateOrder(order,0,f,Instant.now().minusSeconds(600),"p5c-too-far-past",422).get("error").asText()).isEqualTo("ALLOCATION_TOO_FAR_IN_PAST");
        assertThat(jdbc.queryForObject("select count(*) from medora.resource_booking where procedure_order_id=?",Integer.class,order)).isZero();
        allocateOrder(order,0,f,Instant.now().minusSeconds(1),"p5c-valid-duration",200);
        assertThat(ok(request(f.session(),get(url("/procedure-queue")),null),200).size()).isEqualTo(1);
        // Elapsed-time fixture preserves this service's20-minute duration/10-minute buffer without a real-time wait.
        jdbc.update("update medora.procedure_order set starts_at=current_timestamp-interval '21 minutes',ends_at=current_timestamp-interval '1 minute',reserved_until=current_timestamp+interval '9 minutes' where id=?",order);
        jdbc.update("update medora.resource_booking set starts_at=current_timestamp-interval '21 minutes',ends_at=current_timestamp+interval '9 minutes' where procedure_order_id=?",order);
        assertThat(orderAction(f.session(),order,1,"START",null,null,"p5c-expired-start",409).get("error").asText()).isEqualTo("OUTSIDE_ALLOCATED_SLOT");
        assertThat(jdbc.queryForObject("select count(*) from medora.procedure_event where order_id=? and action='START'",Integer.class,order)).isZero();
    }
    @Test void multipleOrdersKeepEncounterWaitingUntilEveryResolutionIsReviewed() throws Exception {
        var f=technicalFixture(); UUID first=id(serviceOrder(f,"p5c-multi-first"));
        long firstVersion=jdbc.queryForObject("select version from medora.encounter where id=?",Long.class,f.encounter());
        UUID second=id(serviceOrder(f,"p5c-multi-second"));
        assertThat(jdbc.queryForObject("select version from medora.encounter where id=?",Long.class,f.encounter())).isGreaterThan(firstVersion);
        allocateOrder(first,0,f,Instant.now().minusSeconds(1),"p5c-multi-allocate",200);
        orderAction(f.session(),first,1,"START",null,null,"p5c-multi-start",200);
        orderAction(f.session(),first,2,"NOT_PERFORMED","Synthetic multi resolution",null,"p5c-multi-not",200);
        orderAction(doctorSession,second,0,"CANCEL","Synthetic other resolution",null,"p5c-multi-cancel",200);
        ok(request(doctorSession,post(url("/orders/"+first+"/review")).header("Idempotency-Key","p5c-multi-review-first"),Map.of("version",3,"reason","Reviewed non-performance")),200);
        assertThat(jdbc.queryForObject("select status from medora.encounter where id=?",String.class,f.encounter())).isEqualTo("AWAITING_SERVICE");
        ok(request(doctorSession,post(url("/orders/"+second+"/review")).header("Idempotency-Key","p5c-multi-review-second"),Map.of("version",1,"reason","Reviewed cancellation")),200);
        assertThat(jdbc.queryForObject("select status from medora.encounter where id=?",String.class,f.encounter())).isEqualTo("IN_CONSULTATION");
    }

    @Test void medicationIdentityValidationAndVietnameseSearchPreserveSharedIngredients() throws Exception {
        UUID first = medicine("MED1");
        medicine("MED2"); // Shared ingredient is explicitly owner-approved, not a missing uniqueness constraint.
        ok(request(managerSession,post(url("/medications")),medicationInput("MED1","OTHER")),409);
        for (String field : List.of("code","ingredientCode","unit")) {
            var invalid = medicationInput("INVALID","ING"); invalid.put(field,"");
            ok(request(managerSession,post(url("/medications")),invalid),422);
        }
        var found = ok(request(doctorSession,get(url("/medications")).param("q","Thuốc thử"),null),200);
        assertThat(found.size()).isEqualTo(2);
        assertThat(found.toString()).contains(first.toString());
        var decomposed = java.text.Normalizer.normalize("THUỐC THỬ",java.text.Normalizer.Form.NFD);
        assertThat(ok(request(doctorSession,get(url("/medications")).param("q",decomposed),null),200).size()).isEqualTo(2);
        ok(request(doctorSession,post(url("/medications")),medicationInput("DENIED","ING")),403);
    }

    @Test void ruleIdentityIsUnorderedAndLegacyDuplicatesCanBeDisabled() throws Exception {
        UUID first = medicine("MED1"), second = medicine("MED2");
        var original = ok(request(managerSession,post(url("/medication-rules")),rule(first,second,"WARN")),200);
        assertThat(ok(request(managerSession,post(url("/medication-rules")),rule(second,first,"WARN")),409)
            .get("error").asText()).isEqualTo("DUPLICATE_MEDICATION_RULE");
        assertThat(ok(request(managerSession,post(url("/medication-rules")),rule(first,second,"BLOCK")),409)
            .get("error").asText()).isEqualTo("CONFLICTING_MEDICATION_RULE");
        UUID legacy = UUID.randomUUID();
        jdbc.update("""
            insert into medora.medication_rule(id,facility_id,medication_id,other_medication_id,kind,severity,
                overridable,message,source,enabled) values(?,?,?,?,'INTERACTION','WARN',false,'Legacy synthetic','Synthetic',true)
            """,legacy,facility,second,first);
        var disable = rule(second,first,"WARN"); disable.put("enabled",false); disable.put("version",0);
        ok(request(managerSession,put(url("/medication-rules/" + legacy)),disable),200);
        disable.put("enabled",true); disable.put("version",1);
        ok(request(managerSession,put(url("/medication-rules/" + legacy)),disable),409);
        disable.put("version",0);
        assertThat(ok(request(managerSession,put(url("/medication-rules/" + legacy)),disable),409).get("error").asText())
            .isEqualTo("STALE_VERSION");
        assertThat(ok(request(managerSession,get(url("/medication-rules")),null),200).toString()).contains("medicationName");
        var invalid = rule(first,second,"WARN"); invalid.put("conditionCode","IRRELEVANT");
        ok(request(managerSession,post(url("/medication-rules")),invalid),422);
        invalid = rule(first,second,"INVALID");
        ok(request(managerSession,post(url("/medication-rules")),invalid),422);
        invalid = rule(first,second,"WARN"); invalid.put("source","");
        ok(request(managerSession,post(url("/medication-rules")),invalid),422);
        ok(request(nurseSession,get(url("/medication-rules")),null),403);
        ok(request(nurseSession,post(url("/medication-rules")),rule(first,second,"WARN")),403);
        ok(request(nurseSession,put(url("/medication-rules/" + legacy)),disable),403);
        var condition = rule(first,second,"WARN"); condition.remove("otherMedicationId");
        condition.put("kind","CONTRAINDICATION"); condition.put("conditionCode","SYNTHETIC");
        ok(request(managerSession,post(url("/medication-rules")),condition),200);
        ok(request(managerSession,post(url("/medication-rules")),condition),409);
        condition.put("severity","BLOCK");
        ok(request(managerSession,post(url("/medication-rules")),condition),409);
        var page0 = ok(request(managerSession,get(url("/medication-rules")).param("size","1"),null),200);
        var page1 = ok(request(managerSession,get(url("/medication-rules")).param("size","1").param("page","1"),null),200);
        assertThat(page0.size()).isEqualTo(1);
        assertThat(page1.size()).isEqualTo(1);
        assertThat(page0.get(0).get("id")).isNotEqualTo(page1.get(0).get("id"));
        assertThat(original.get("version").asInt()).isZero();
    }

    @Test void concurrentReversedRulesHaveOneWinner() throws Exception {
        UUID first = medicine("MED1"), second = medicine("MED2");
        var executor = Executors.newFixedThreadPool(2);
        try {
            var a = executor.submit(() -> request(managerSession,post(url("/medication-rules")),rule(first,second,"WARN")).status());
            var b = executor.submit(() -> request(managerSession,post(url("/medication-rules")),rule(second,first,"WARN")).status());
            assertThat(List.of(a.get(15,TimeUnit.SECONDS),b.get(15,TimeUnit.SECONDS))).containsExactlyInAnyOrder(200,409);
            assertThat(jdbc.queryForObject("select count(*) from medora.medication_rule where facility_id=?",Integer.class,facility)).isEqualTo(1);
        } finally { executor.shutdownNow(); }
    }

    @Test void policyCreateVersionAndRequiredSourceAreEnforced() throws Exception {
        var input = new LinkedHashMap<String,Object>(Map.of("source","Synthetic source","dataVersion","p5","enabled",true,"version",0));
        ok(request(managerSession,put(url("/medication-policy")),input),409);
        input.remove("version"); input.put("source","");
        ok(request(managerSession,put(url("/medication-policy")),input),422);
        input.put("source","Synthetic source"); input.put("dataVersion","");
        ok(request(managerSession,put(url("/medication-policy")),input),422);
        input.put("dataVersion","p5");
        ok(request(nurseSession,put(url("/medication-policy")),input),403);
    }

    @Test void disabledSourceStopsNewSafetyAndIssueThenAValidReplacementRecovers() throws Exception {
        UUID encounter = visit("Disabled source"), medicine = medicine("MED1"), prescription = draft(encounter,medicine);
        safetyData(encounter); var oldReview = reviewedIssue(prescription);
        ok(request(managerSession,put(url("/medication-policy")),Map.of("version",0,
            "source","Synthetic stopped source","dataVersion","old","enabled",false)),200);
        assertThat(ok(request(doctorSession,get(url("/prescriptions/" + prescription + "/safety")),null),409)
            .get("error").asText()).isEqualTo("SAFETY_POLICY_NOT_CONFIGURED");
        assertThat(issue(prescription,"p5-disabled-source",oldReview,409).get("error").asText())
            .isEqualTo("SAFETY_POLICY_NOT_CONFIGURED");
        ok(request(managerSession,put(url("/medication-policy")),Map.of("version",1,
            "source","Synthetic replacement source","dataVersion","replacement","enabled",true)),200);
        assertThat(issue(prescription,"p5-stale-source",oldReview,409).get("error").asText()).isEqualTo("SAFETY_REVIEW_CHANGED");
        var fresh = reviewedIssue(prescription); fresh.put("overrideReason","Unused optional text must not become an override audit");
        issue(prescription,"p5-enabled-source",fresh,200);
        assertThat(jdbc.queryForObject("select detail from medora.audit_event where target_id=? and action='PRESCRIPTION_ISSUED'",String.class,prescription))
            .isNull();
        var saved = ok(request(pharmacySession,get(url("/prescriptions/" + prescription + "/safety")),null),200);
        ok(request(managerSession,put(url("/medication-policy")),Map.of("version",2,
            "source","Synthetic replacement source","dataVersion","replacement","enabled",false)),200);
        assertThat(ok(request(pharmacySession,get(url("/prescriptions/" + prescription + "/safety")),null),200)).isEqualTo(saved);
        issue(prescription,"p5-enabled-source",fresh,200); // Replaying an issued result is not a new issuance.
    }

    @Test void contextSearchSeparatesCreationFromHistoricalReadingAndDoesNotSearchUuid() throws Exception {
        UUID encounter = visit("Nguyễn Minh Anh");
        UUID medicine = medicine("MED1"), prescription = draft(encounter,medicine);
        var input = Map.of("q","Nguyễn Minh Anh","page",0,"size",20);
        var choices = ok(request(doctorSession,post(url("/prescription-contexts/search")),input),200);
        assertThat(choices.toString()).contains(encounter.toString(),"patientName").doesNotContain("Synthetic otherdoc");
        assertThat(ok(request(otherDoctorSession,post(url("/prescription-contexts/search")),input),200).size()).isZero();
        ok(request(nurseSession,post(url("/prescription-contexts/search")),input),403);
        assertThat(ok(request(doctorSession,post(url("/prescription-contexts/search")),Map.of("q",encounter.toString())),200).size()).isZero();
        jdbc.update("update medora.encounter set status='COMPLETED',completed_at=current_timestamp,completed_by=? where id=?",doctor,encounter);
        assertThat(ok(request(doctorSession,post(url("/prescription-contexts/search")),input),200).size()).isZero();
        assertThat(ok(request(nurseSession,post(url("/prescriptions/search")),input),200).get("items").toString()).contains(prescription.toString());
        ok(request(doctorSession,get(url("/prescriptions/" + prescription + "/export")),null),200);
        ok(request(doctorSession,post(url("/encounters/" + encounter + "/prescriptions")),Map.of("items",List.of(item(medicine)))),409);
        ok(request(receptionistSession,post(url("/prescriptions/search")),input),403);
    }

    @Test void issueRequiresTheReviewedRevisionAndKeepsIssuedEvidenceAfterCatalogAndPolicyChanges() throws Exception {
        UUID encounter = visit("Safety snapshot"), medicine = medicine("MED1"), prescription = draft(encounter,medicine);
        safetyData(encounter);
        var stale = reviewedIssue(prescription);
        var changed = medicationInput("MED1","ING"); changed.put("name","Changed display name"); changed.put("version",0);
        ok(request(managerSession,put(url("/medications/" + medicine)),changed),200);
        assertThat(issue(prescription,"p5-stale-safety",stale,409).get("error").asText()).isEqualTo("SAFETY_REVIEW_CHANGED");
        var input = reviewedIssue(prescription);
        issue(prescription,"p5-snapshot-issue",input,200);
        var before = ok(request(pharmacySession,get(url("/prescriptions/" + prescription + "/safety")),null),200);
        changed.put("ingredientCode","CHANGED"); changed.put("enabled",false); changed.put("version",1);
        ok(request(managerSession,put(url("/medications/" + medicine)),changed),200);
        ok(request(managerSession,put(url("/medication-policy")),Map.of("version",0,"source","Different source","dataVersion","p5-2","enabled",false)),200);
        assertThat(ok(request(pharmacySession,get(url("/prescriptions/" + prescription + "/safety")),null),200)).isEqualTo(before);
        var exported = ok(request(doctorSession,get(url("/prescriptions/" + prescription + "/export")),null),200);
        assertThat(exported.get("items").get(0).get("ingredientCode").asText()).isEqualTo("ING");
        assertThat(exported.get("pharmacistName").asText()).isEqualTo("Synthetic pharm");
        assertThat(exported.has("safetyEvidence")).isFalse();
        ok(request(doctorSession,put(url("/prescriptions/" + prescription)),Map.of("version",1,"items",List.of(item(medicine)))),409);
        assertThatThrownBy(() -> jdbc.update("update medora.prescription set safety_evidence='{}'::jsonb where id=?",prescription))
            .hasMessageContaining("immutable");
        assertThatThrownBy(() -> jdbc.update("update medora.prescription set status='CANCELED' where id=?",prescription))
            .hasMessageContaining("prescription_issue_or_cancel_evidence");
        assertThatThrownBy(() -> jdbc.update("update medora.prescription set status='SUPERSEDED',cancel_reason='misleading' where id=?",prescription))
            .hasMessageContaining("prescription_issue_or_cancel_evidence");
    }

    @Test void evidenceHashSurvivesJsonbRoundTripWithoutDisclosingUntriggeredProfileValues() throws Exception {
        UUID encounter = visit("Evidence privacy"), medicine = medicine("MED1"), prescription = draft(encounter,medicine);
        safetyData(encounter);
        ok(request(nurseSession,put(url("/encounters/" + encounter + "/medication-profile")),
            Map.of("version",0,"allergyStatus","RECORDED","allergyCodes",List.of("PRIVATE_ALLERGY"),
                "conditionCodes",List.of("PRIVATE_CONDITION"),"currentMedicationIds",List.of())),200);
        var input = reviewedIssue(prescription);
        issue(prescription,"p5-jsonb-issue",input,200);
        var evidence = ok(request(pharmacySession,get(url("/prescriptions/" + prescription + "/safety")),null),200);
        assertThat(evidence.toString()).doesNotContain("PRIVATE_ALLERGY","PRIVATE_CONDITION");
        @SuppressWarnings("unchecked") var canonical = (Map<String,Object>) json.convertValue(evidence,Map.class);
        canonical.remove("evidenceAvailable"); canonical.remove("safetyRevision");
        assertThat(hashes.hash(canonical)).isEqualTo(input.get("safetyRevision"));
        ok(request(otherDoctorSession,get(url("/prescriptions/" + prescription + "/safety")),null),403);
        ok(request(nurseSession,get(url("/prescriptions/" + prescription + "/safety")),null),200);
        var invalid = new LinkedHashMap<>(input); invalid.put("safetyRevision","");
        issue(prescription,"p5-invalid-review",invalid,422);
    }

    @Test void hardBlockedFirstDraftCanBeCanceledAndCanceledDraftEvidenceIsFrozen() throws Exception {
        UUID encounter = visit("Blocked draft"), medicine = medicine("MED1"), prescription = draft(encounter,medicine);
        safetyData(encounter);
        ok(request(nurseSession,put(url("/encounters/" + encounter + "/medication-profile")),
            Map.of("version",0,"allergyStatus","RECORDED","allergyCodes",List.of("ING"),"conditionCodes",List.of(),"currentMedicationIds",List.of())),200);
        var input = reviewedIssue(prescription); input.put("overrideReason","Cannot override a hard allergy block");
        assertThat(issue(prescription,"p5-hard-blocked",input,409).get("error").asText()).isEqualTo("NON_OVERRIDABLE_SAFETY_WARNING");
        ok(request(doctorSession,post(url("/prescriptions/" + prescription + "/cancel")),Map.of("version",0,"reason","")),422);
        ok(request(doctorSession,post(url("/prescriptions/" + prescription + "/cancel")),Map.of("version",0,"reason","Stop unsafe draft")),200);
        assertThatThrownBy(() -> jdbc.update("update medora.prescription_item set dose='tamper' where prescription_id=?",prescription))
            .hasMessageContaining("immutable");
        assertThat(jdbc.queryForObject("select count(*) from pg_constraint where conrelid='medora.prescription'::regclass and conname='prescription_issue_or_cancel_evidence'",Integer.class)).isEqualTo(1);
        assertThatThrownBy(() -> jdbc.update("insert into medora.prescription(id,facility_id,encounter_id,status) values(?,?,?,'CANCELED')",UUID.randomUUID(),facility,encounter))
            .hasMessageContaining("prescription_issue_or_cancel_evidence");
    }

    @Test void canceledAmendmentAllowsReplacementAndCancelingParentAlsoCancelsItsDraft() throws Exception {
        UUID encounter = visit("Cancel chain"), medicine = medicine("MED1"), prescription = draft(encounter,medicine);
        safetyData(encounter); issue(prescription,"p5-parent-issue",reviewedIssue(prescription),200);
        UUID child = id(ok(request(doctorSession,post(url("/prescriptions/" + prescription + "/amendments")),Map.of("version",1,"reason","Correction")),200));
        ok(request(doctorSession,post(url("/prescriptions/" + child + "/cancel")),Map.of("version",0,"reason","Replace this draft")),200);
        UUID replacement = id(ok(request(doctorSession,post(url("/prescriptions/" + prescription + "/amendments")),Map.of("version",1,"reason","New correction")),200));
        assertThat(ok(request(doctorSession,get(url("/prescriptions/" + prescription)),null),200).get("draftAmendmentCode").asText()).startsWith("DT-");
        assertThat(ok(request(doctorSession,get(url("/prescriptions/" + prescription)),null),200).get("canAmend").asBoolean()).isFalse();
        assertThat(ok(request(doctorSession,post(url("/prescriptions/" + prescription + "/amendments")),Map.of("version",1,"reason","Duplicate")),409)
            .get("error").asText()).isEqualTo("PRESCRIPTION_HAS_DRAFT_AMENDMENT");
        ok(request(managerSession,put(url("/medication-policy")),Map.of("version",0,"source","Synthetic source","dataVersion","p5-2","enabled",false)),200);
        ok(request(doctorSession,post(url("/prescriptions/" + prescription + "/cancel")),Map.of("version",1,"reason","Stop parent and amendment")),200);
        assertThat(jdbc.queryForList("select status from medora.prescription where id in (?,?)",String.class,prescription,replacement))
            .containsOnly("CANCELED");
        ok(request(doctorSession,put(url("/prescriptions/" + replacement)),Map.of("version",0,"items",List.of(item(medicine)))),409);
        assertThat(jdbc.queryForObject("select count(*) from medora.prescription where encounter_id=? and status='DRAFT'",Integer.class,encounter)).isZero();
    }

    @Test void concurrentIssuesHaveOneEffectAndSameKeyReplaysAfterEncounterCompletion() throws Exception {
        UUID encounter = visit("Concurrent issue"), medicine = medicine("MED1"), prescription = draft(encounter,medicine);
        safetyData(encounter); var input = reviewedIssue(prescription);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var a = executor.submit(() -> request(doctorSession,post(url("/prescriptions/" + prescription + "/issue")).header("Idempotency-Key","p5-concurrent-a"),input).status());
            var b = executor.submit(() -> request(doctorSession,post(url("/prescriptions/" + prescription + "/issue")).header("Idempotency-Key","p5-concurrent-b"),input).status());
            int first = a.get(15,TimeUnit.SECONDS), second = b.get(15,TimeUnit.SECONDS);
            assertThat(List.of(first,second)).containsExactlyInAnyOrder(200,409);
            // Historical-completion fixture isolates replay ordering from the separately tested P4 closure workflow.
            jdbc.update("update medora.encounter set status='COMPLETED',completed_at=current_timestamp,completed_by=? where id=?",doctor,encounter);
            issue(prescription,first == 200 ? "p5-concurrent-a" : "p5-concurrent-b",input,200);
            assertThat(jdbc.queryForObject("select count(*) from medora.audit_event where facility_id=? and action='PRESCRIPTION_ISSUED'",Integer.class,facility)).isEqualTo(1);
        } finally { executor.shutdownNow(); }
    }

    @Test void legacyIssuedPrescriptionNeverClaimsThereWereZeroWarnings() throws Exception {
        UUID encounter = visit("Legacy evidence"), medicine = medicine("MED1"), prescription = draft(encounter,medicine);
        jdbc.update("update medora.prescription set status='ISSUED',issued_at=current_timestamp,issued_by=?,pharmacist_id=?,safety_source='Legacy synthetic',safety_version='old',version=1 where id=?",
            doctor,pharmacist,prescription);
        var evidence = ok(request(pharmacySession,get(url("/prescriptions/" + prescription + "/safety")),null),200);
        assertThat(evidence.get("evidenceAvailable").asBoolean()).isFalse();
        assertThat(evidence.get("warnings").isNull()).isTrue();
    }

    @Test void invalidPrescriptionItemsAndChangedIngredientsRequireAnExplicitDraftSave() throws Exception {
        UUID encounter = visit("Draft validation"), medicine = medicine("MED1");
        ok(request(doctorSession,post(url("/encounters/" + encounter + "/prescriptions")),Map.of("items",List.of())),422);
        for (var invalid : List.of(Map.of("dose",""),Map.of("frequency",""),Map.of("durationDays",0),Map.of("quantity",0))) {
            var candidate = item(medicine); candidate.putAll(invalid);
            ok(request(doctorSession,post(url("/encounters/" + encounter + "/prescriptions")),Map.of("items",List.of(candidate))),422);
        }
        ok(request(doctorSession,post(url("/encounters/" + encounter + "/prescriptions")),Map.of("items",List.of(item(UUID.randomUUID())))),404);
        UUID prescription = draft(encounter,medicine); safetyData(encounter);
        var changed = medicationInput("MED1","NEWING"); changed.put("version",0);
        ok(request(managerSession,put(url("/medications/" + medicine)),changed),200);
        assertThat(ok(request(doctorSession,get(url("/prescriptions/" + prescription + "/safety")),null),409)
            .get("error").asText()).isEqualTo("MEDICATION_CHANGED_REFRESH_DRAFT");
        ok(request(doctorSession,put(url("/prescriptions/" + prescription)),Map.of("version",0,"items",List.of(item(medicine)))),200);
        ok(request(doctorSession,get(url("/prescriptions/" + prescription + "/safety")),null),200);
        changed.put("version",1); changed.put("unit","ml");
        ok(request(managerSession,put(url("/medications/" + medicine)),changed),200);
        assertThat(ok(request(doctorSession,get(url("/prescriptions/" + prescription + "/safety")),null),409)
            .get("error").asText()).isEqualTo("MEDICATION_CHANGED_REFRESH_DRAFT");
        ok(request(doctorSession,put(url("/prescriptions/" + prescription)),Map.of("version",1,"items",List.of(item(medicine)))),200);
        var refreshed = ok(request(doctorSession,get(url("/prescriptions/" + prescription)),null),200);
        assertThat(refreshed.get("items").get(0).get("unit").asText()).isEqualTo("ml");
        changed.put("version",2); changed.put("enabled",false);
        ok(request(managerSession,put(url("/medications/" + medicine)),changed),200);
        assertThat(ok(request(doctorSession,get(url("/prescriptions/" + prescription + "/safety")),null),409)
            .get("error").asText()).isEqualTo("MEDICATION_DISABLED_REFRESH_DRAFT");
    }

    @Test void changedRuleMessageAndProfileInvalidatePreviouslyAcknowledgedSafety() throws Exception {
        UUID encounter = visit("Changed warning"), medicine = medicine("MED1"), other = medicine("MED2"), prescription = draft(encounter,medicine);
        safetyData(encounter);
        ok(request(nurseSession,put(url("/encounters/" + encounter + "/medication-profile")),Map.of("version",0,
            "allergyStatus","KNOWN_NONE","allergyCodes",List.of(),"conditionCodes",List.of(),"currentMedicationIds",List.of(other))),200);
        var body = rule(medicine,other,"WARN");
        UUID ruleId = id(ok(request(managerSession,post(url("/medication-rules")),body),200));
        var old = reviewedIssue(prescription);
        body.put("version",0); body.put("message","Changed synthetic warning");
        ok(request(managerSession,put(url("/medication-rules/" + ruleId)),body),200);
        assertThat(issue(prescription,"p5-message-stale",old,409).get("error").asText()).isEqualTo("SAFETY_REVIEW_CHANGED");
        old = reviewedIssue(prescription);
        ok(request(nurseSession,put(url("/encounters/" + encounter + "/medication-profile")),Map.of("version",1,
            "allergyStatus","KNOWN_NONE","allergyCodes",List.of(),"conditionCodes",List.of("CHANGED"),"currentMedicationIds",List.of(other))),200);
        issue(prescription,"p5-profile-stale",old,409);
        issue(prescription,"p5-fresh-warning",reviewedIssue(prescription),200);
    }

    @Test void staleMergedPatientSelectionCannotMutateMedicationRecords() throws Exception {
        UUID encounter = visit("Merged source"), medicine = medicine("MED1"), prescription = draft(encounter,medicine);
        UUID target = patient("Merge target");
        UUID source = jdbc.queryForObject("select patient_id from medora.encounter where id=?",UUID.class,encounter);
        // Synthetic imported/stale relationship; the separate P6 gate covers the merge operation itself.
        jdbc.update("update medora.patient set merged_into_id=? where id=?",target,source);
        assertThat(ok(request(doctorSession,put(url("/prescriptions/" + prescription)),Map.of("version",0,"items",List.of(item(medicine)))),409)
            .get("error").asText()).isEqualTo("PATIENT_MERGED_USE_CANONICAL_RECORD");
        ok(request(nurseSession,put(url("/encounters/" + encounter + "/medication-profile")),Map.of(
            "allergyStatus","KNOWN_NONE","allergyCodes",List.of(),"conditionCodes",List.of(),"currentMedicationIds",List.of())),409);
        ok(request(doctorSession,post(url("/encounters/" + encounter + "/prescriptions")),Map.of("items",List.of(item(medicine)))),409);
    }

    @Test void amendmentExcludesOnlyItsReplacedPrescriptionFromInferredMedication() throws Exception {
        UUID encounter = visit("Amend interaction"), first = medicine("MED1"), second = medicine("MED2");
        UUID parent = draft(encounter,first); safetyData(encounter);
        issue(parent,"p5-parent",reviewedIssue(parent),200);
        ok(request(managerSession,post(url("/medication-rules")),rule(first,second,"BLOCK")),200);
        UUID child = id(ok(request(doctorSession,post(url("/prescriptions/" + parent + "/amendments")),
            Map.of("version",1,"reason","Replace medicine")),200));
        ok(request(doctorSession,put(url("/prescriptions/" + child)),Map.of("version",0,"items",List.of(item(second)))),200);
        assertThat(reviewedIssue(child).get("acknowledgedWarnings")).isEqualTo(List.of());
        // Explicitly recorded current medicines remain relevant even when a predecessor is excluded.
        ok(request(nurseSession,put(url("/encounters/" + encounter + "/medication-profile")),Map.of("version",0,
            "allergyStatus","KNOWN_NONE","allergyCodes",List.of(),"conditionCodes",List.of(),"currentMedicationIds",List.of(first))),200);
        assertThat((List<?>)reviewedIssue(child).get("acknowledgedWarnings")).hasSize(1);
        issue(child,"p5-explicit-block",reviewedIssue(child),409);
    }

    @Test void cancellationAfterDispensingPreservesEventsAndPreventsNewEvents() throws Exception {
        UUID encounter = visit("Dispensed cancellation"), medicine = medicine("MED1"), prescription = draft(encounter,medicine);
        safetyData(encounter); var issued = issue(prescription,"p5-dispensed-issue",reviewedIssue(prescription),200);
        var event = medicineEventInput(issued,"DISPENSED",1);
        var recorded = ok(request(pharmacySession,post(url("/prescriptions/" + prescription + "/medicine-events"))
            .header("Idempotency-Key","p5-dispensed-event"),event),200);
        // Historical fixture isolates prescription cancellation; browser tests complete the real P4 workflow.
        jdbc.update("update medora.encounter set status='COMPLETED',completed_at=current_timestamp,completed_by=? where id=?",doctor,encounter);
        ok(request(otherDoctorSession,post(url("/prescriptions/" + prescription + "/cancel")),Map.of("version",1,"reason","Unassigned")),403);
        ok(request(doctorSession,post(url("/prescriptions/" + prescription + "/cancel")),Map.of("version",1,"reason","Stop remaining supply")),200);
        ok(request(pharmacySession,post(url("/prescriptions/" + prescription + "/medicine-events"))
            .header("Idempotency-Key","p5-new-after-cancel"),event),409);
        assertThat(jdbc.queryForObject("select count(*) from medora.medication_event where prescription_id=?",Integer.class,prescription)).isEqualTo(1);
        assertThatThrownBy(() -> jdbc.update("delete from medora.medication_event where id=?",UUID.fromString(recorded.get("id").asText())))
            .hasMessageContaining("append-only");
    }

    @Test void duplicateAllergyIngredientsHaveOneWarningAndOverrideAuditIsImmutable() throws Exception {
        UUID encounter = visit("Override evidence"), first = medicine("MED1"), second = medicine("MED2");
        UUID prescription = id(ok(request(doctorSession,post(url("/encounters/" + encounter + "/prescriptions")),
            Map.of("items",List.of(item(first),item(second)))),200));
        safetyData(encounter);
        ok(request(nurseSession,put(url("/encounters/" + encounter + "/medication-profile")),Map.of("version",0,
            "allergyStatus","RECORDED","allergyCodes",List.of("ING"),"conditionCodes",List.of(),"currentMedicationIds",List.of())),200);
        assertThat(reviewedIssue(prescription).get("acknowledgedWarnings")).isEqualTo(List.of("ALLERGY:ING"));
        ok(request(nurseSession,put(url("/encounters/" + encounter + "/medication-profile")),Map.of("version",1,
            "allergyStatus","KNOWN_NONE","allergyCodes",List.of(),"conditionCodes",List.of(),"currentMedicationIds",List.of())),200);
        var block = rule(first,second,"BLOCK"); block.put("overridable",true);
        ok(request(managerSession,post(url("/medication-rules")),block),200);
        var input = reviewedIssue(prescription); input.put("overrideReason","Synthetic documented override");
        jdbc.update("delete from medora.role_permission where role_code='DOCTOR' and permission_code='prescription.override'");
        try { issue(prescription,"p5-denied-override",input,403); }
        finally { jdbc.update("insert into medora.role_permission(role_code,permission_code) values('DOCTOR','prescription.override')"); }
        issue(prescription,"p5-accepted-override",input,200);
        var audit = jdbc.queryForMap("select id,actor_id,detail from medora.audit_event where target_id=? and action='PRESCRIPTION_ISSUED'",prescription);
        assertThat(audit.get("actor_id")).isEqualTo(doctor);
        assertThat(audit.get("detail")).isEqualTo(input.get("overrideReason"));
        assertThatThrownBy(() -> jdbc.update("update medora.audit_event set detail='changed' where id=?",audit.get("id")))
            .hasMessageContaining("append-only");
    }

    @Test void amendmentIssueAndParentCancellationHaveOneAtomicWinner() throws Exception {
        UUID encounter = visit("Amend cancel race"), medicine = medicine("MED1"), parent = draft(encounter,medicine);
        safetyData(encounter); issue(parent,"p5-race-parent",reviewedIssue(parent),200);
        UUID child = id(ok(request(doctorSession,post(url("/prescriptions/" + parent + "/amendments")),
            Map.of("version",1,"reason","Correction")),200));
        var input = reviewedIssue(child);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var issuing = executor.submit(() -> request(doctorSession,post(url("/prescriptions/" + child + "/issue"))
                .header("Idempotency-Key","p5-race-child"),input).status());
            var canceling = executor.submit(() -> request(doctorSession,post(url("/prescriptions/" + parent + "/cancel")),
                Map.of("version",1,"reason","Stop chain")).status());
            assertThat(List.of(issuing.get(15,TimeUnit.SECONDS),canceling.get(15,TimeUnit.SECONDS))).containsExactlyInAnyOrder(200,409);
            String status = jdbc.queryForObject("select status from medora.prescription where id=?",String.class,parent);
            assertThat(jdbc.queryForObject("select status from medora.prescription where id=?",String.class,child))
                .isEqualTo(status.equals("CANCELED") ? "CANCELED" : "ISSUED");
        } finally {executor.shutdownNow();}
    }

    @Test void pharmacySearchScopesNamedTasksAndAllowsDualRoleClinicalReads() throws Exception {
        UUID encounter = visit("Nguyễn Dược 100%_"), medicine = medicine("MED1");
        UUID first = draft(encounter,medicine), second = draft(encounter,medicine), unissued = draft(encounter,medicine);
        safetyData(encounter);
        issue(first,"p5b-queue-one",reviewedIssue(first),200);
        issue(second,"p5b-queue-two",reviewedIssue(second),200);
        // A legacy assigned draft must still never enter the pharmacy queue.
        jdbc.update("update medora.prescription set pharmacist_id=? where id=?",pharmacist,unissued);
        var legacy = ok(request(pharmacySession,get(url("/pharmacy-queue")),null),200);
        assertThat(legacy.size()).isEqualTo(2);
        assertThat(legacy.toString()).doesNotContain(unissued.toString());
        assertThat(jdbc.queryForObject("select count(*) from medora.audit_event where facility_id=? and action='PHARMACY_QUEUE_READ'",Integer.class,facility)).isEqualTo(1);
        for (String path : List.of("","/export","/safety","/medicine-events")) {
            assertThat(ok(request(pharmacySession,get(url("/prescriptions/"+unissued+path)),null),403).get("error").asText())
                .isEqualTo("PRESCRIPTION_NOT_ASSIGNED");
        }
        assertThat(jdbc.queryForObject("select count(*) from medora.audit_event where target_id=? and action='MEDICATION_SAFETY_CHECKED'",Integer.class,unissued)).isZero();
        var filter = new LinkedHashMap<String,Object>(Map.of("q","NGUYỄN DƯỢC 100%_","page",0,"size",1,"status",""));
        var page = ok(request(pharmacySession,post(url("/pharmacy-queue/search")),filter),200);
        assertThat(page.get("totalElements").asLong()).isEqualTo(2);
        assertThat(page.get("items").size()).isEqualTo(1);
        assertThat(page.get("items").get(0).has("items")).isFalse();
        assertThat(page.toString()).contains("DT-","LK-","Nguyễn Dược","Synthetic pharm");
        filter.put("page",1);
        var next = ok(request(pharmacySession,post(url("/pharmacy-queue/search")),filter),200);
        assertThat(next.get("items").get(0).get("id")).isNotEqualTo(page.get("items").get(0).get("id"));
        filter.put("q",java.text.Normalizer.normalize("Nguyễn Dược",java.text.Normalizer.Form.NFD));
        assertThat(ok(request(pharmacySession,post(url("/pharmacy-queue/search")),filter),200).get("totalElements").asLong()).isEqualTo(2);
        UUID otherPharmacist = account("otherpharm","PHARMACIST");
        var otherSession = login("otherpharm."+suffix);
        assertThat(ok(request(otherSession,post(url("/pharmacy-queue/search")),Map.of()),200).get("totalElements").asLong()).isZero();
        for (String suffix : List.of("","/safety","/medicine-events")) {
            assertThat(ok(request(otherSession,get(url("/prescriptions/"+first+suffix)),null),403).get("error").asText()).isEqualTo("PRESCRIPTION_NOT_ASSIGNED");
            ok(request(receptionistSession,get(url("/prescriptions/"+UUID.randomUUID()+suffix)),null),403);
        }
        assignments.saveAndFlush(new vn.medora.api.identity.UserRoleAssignment(accounts.findById(doctor).orElseThrow(),
            roles.findById("PHARMACIST").orElseThrow(),facilities.findById(facility).orElseThrow()));
        assertThat(ok(request(doctorSession,get(url("/prescriptions/"+unissued)),null),200).get("status").asText()).isEqualTo("DRAFT");
        assertThat(ok(request(doctorSession,get(url("/prescriptions/"+first)),null),200).get("items").get(0).get("canRecordMedicineEvent").asBoolean()).isFalse();
        assertThat(jdbc.queryForObject("select count(*) from medora.audit_event where facility_id=? and action='PHARMACY_QUEUE_SEARCH' and detail is not null",Integer.class,facility)).isZero();
        ok(request(pharmacySession,post("/api/facilities/"+otherFacility+"/pharmacy-queue/search"),Map.of()),403);
        ok(request(pharmacySession,get("/api/facilities/"+otherFacility+"/prescriptions/"+first),null),403);
        ok(request(doctorSession,post(url("/prescriptions/"+first+"/cancel")),Map.of("version",1,"reason","Stop supply")),200);
        filter.put("page",0); filter.put("q",""); filter.put("status","CANCELED");
        assertThat(ok(request(pharmacySession,post(url("/pharmacy-queue/search")),filter),200).get("totalElements").asLong()).isEqualTo(1);
    }

    Map<String,Object> medicineEventInput(JsonNode issued,String kind,Object quantity) {
        // Use the already recorded issue instant as a deterministic valid boundary.
        // Future/pre-issue rejection tests override this value explicitly.
        var performedAt = issued.hasNonNull("issuedAt")
            ? java.time.Instant.parse(issued.get("issuedAt").asText()) : java.time.Instant.now();
        // Allow both database and validation clocks to pass this boundary before dispatch.
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
        while (performedAt.isAfter(java.time.Instant.now().minusMillis(50))) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("Synthetic issue timestamp did not become safely past: " + performedAt);
            }
            java.util.concurrent.locks.LockSupport.parkNanos(java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(2));
        }
        return new LinkedHashMap<>(Map.of("itemId",issued.get("items").get(0).get("id").asText(),"kind",kind,
            "quantity",quantity,"performedAt",performedAt.toString()));
    }
    JsonNode recordMedicine(UUID prescription,String key,Map<String,Object> input,int status) throws Exception {
        return ok(request(pharmacySession,post(url("/prescriptions/"+prescription+"/medicine-events"))
            .header("Idempotency-Key",key),input),status);
    }

    UUID draftQuantity(UUID encounter,UUID medicine,Object quantity) throws Exception {
        var line = item(medicine); line.put("quantity",quantity);
        return id(ok(request(doctorSession,post(url("/encounters/"+encounter+"/prescriptions")),
            Map.of("items",List.of(line))),200));
    }
    UUID amendment(UUID prescription) throws Exception {
        var current = ok(request(doctorSession,get(url("/prescriptions/"+prescription)),null),200);
        return id(ok(request(doctorSession,post(url("/prescriptions/"+prescription+"/amendments")),
            Map.of("version",current.get("version").asLong(),"reason","Synthetic correction")),200));
    }
    JsonNode quantityView(UUID prescription) throws Exception {
        return ok(request(doctorSession,get(url("/prescriptions/"+prescription)),null),200).get("items").get(0);
    }
    void saveQuantity(UUID prescription,UUID medicine,Object quantity) throws Exception {
        var current = ok(request(doctorSession,get(url("/prescriptions/"+prescription)),null),200);
        var line = item(medicine); line.put("quantity",quantity);
        ok(request(doctorSession,put(url("/prescriptions/"+prescription)),
            Map.of("version",current.get("version").asLong(),"items",List.of(line))),200);
    }

    @Test void amendedTotalDeductsEarlierSupplyWhileNewPrescriptionAddsIndependentQuantity() throws Exception {
        UUID encounter = visit("Replacement versus new quantity"), medicine = medicine("MED1");
        safetyData(encounter);
        UUID original = draftQuantity(encounter,medicine,10);
        var issued = issue(original,"quantity-original",reviewedIssue(original),200);
        var supplied = medicineEventInput(issued,"DISPENSED",2);
        var event = recordMedicine(original,"quantity-original-event",supplied,200);
        recordMedicine(original,"quantity-original-administration",medicineEventInput(issued,"ADMINISTERED",1),200);
        UUID corrected = amendment(original);
        var correction = issue(corrected,"quantity-amendment",reviewedIssue(corrected),200);
        var line = correction.get("items").get(0);
        assertThat(line.get("remainingDispense").decimalValue()).isEqualByComparingTo("8");
        assertThat(line.get("remainingAdministration").decimalValue()).isEqualByComparingTo("9");
        assertThat(line.get("priorDispensedQuantity").decimalValue()).isEqualByComparingTo("2");
        UUID additional = draftQuantity(encounter,medicine,10);
        var newPrescription = issue(additional,"quantity-additional",reviewedIssue(additional),200);
        assertThat(newPrescription.get("items").get(0).get("remainingDispense").decimalValue()
            .add(line.get("remainingDispense").decimalValue())).isEqualByComparingTo("18");
        recordMedicine(corrected,"quantity-remaining-eight",medicineEventInput(correction,"DISPENSED",8),200);
        recordMedicine(corrected,"quantity-excess",medicineEventInput(correction,"DISPENSED",0.001),409);
        recordMedicine(additional,"quantity-new-ten",medicineEventInput(newPrescription,"DISPENSED",10),200);
        assertThat(id(recordMedicine(original,"quantity-original-event",supplied,200))).isEqualTo(id(event));
        assertThat(quantityView(original).get("dispensedQuantity").decimalValue()).isEqualByComparingTo("2");
        assertThat(jdbc.queryForObject("select count(*) from medora.medication_event where prescription_id=?",Integer.class,original)).isEqualTo(2);
    }

    @Test void removedThenReintroducedMedicineKeepsItsOwnSupplyAcrossAmendmentChain() throws Exception {
        UUID encounter = visit("Amendment chain"), first = medicine("MED1"), other = medicine("MED2");
        safetyData(encounter);
        UUID original = draftQuantity(encounter,first,6);
        var issued = issue(original,"chain-original",reviewedIssue(original),200);
        recordMedicine(original,"chain-first",medicineEventInput(issued,"DISPENSED",2),200);
        UUID removed = amendment(original); saveQuantity(removed,other,6);
        var changed = issue(removed,"chain-removed",reviewedIssue(removed),200);
        assertThat(changed.get("items").get(0).get("remainingDispense").decimalValue()).isEqualByComparingTo("6");
        recordMedicine(removed,"chain-other",medicineEventInput(changed,"DISPENSED",1),200);
        UUID restored = amendment(removed); saveQuantity(restored,first,6);
        var reintroduced = issue(restored,"chain-restored",reviewedIssue(restored),200);
        assertThat(reintroduced.get("items").get(0).get("remainingDispense").decimalValue()).isEqualByComparingTo("4");
        recordMedicine(restored,"chain-next",medicineEventInput(reintroduced,"DISPENSED",1),200);
        UUID last = amendment(restored);
        var finalIssue = issue(last,"chain-final",reviewedIssue(last),200);
        assertThat(finalIssue.get("items").get(0).get("priorDispensedQuantity").decimalValue()).isEqualByComparingTo("3");
        assertThat(finalIssue.get("items").get(0).get("remainingDispense").decimalValue()).isEqualByComparingTo("3");
    }

    @Test void amendmentCannotEraseRecordedQuantitiesOrConvertPreviouslySuppliedUnits() throws Exception {
        UUID encounter = visit("Amendment validation"), medicine = medicine("MED1"); safetyData(encounter);
        UUID original = draftQuantity(encounter,medicine,4);
        var issued = issue(original,"limit-original",reviewedIssue(original),200);
        recordMedicine(original,"limit-dispensed",medicineEventInput(issued,"DISPENSED",2),200);
        recordMedicine(original,"limit-administered",medicineEventInput(issued,"ADMINISTERED",3),200);
        UUID corrected = amendment(original); saveQuantity(corrected,medicine,2);
        assertThat(issue(corrected,"limit-too-small",reviewedIssue(corrected),409).get("error").asText())
            .isEqualTo("AMENDMENT_QUANTITY_BELOW_RECORDED");
        assertThat(jdbc.queryForObject("select status from medora.prescription where id=?",String.class,original)).isEqualTo("ISSUED");
        assertThat(jdbc.queryForObject("select status from medora.prescription where id=?",String.class,corrected)).isEqualTo("DRAFT");
        var medication = medicationInput("MED1","ING"); medication.put("unit","mL"); medication.put("version",0);
        ok(request(managerSession,put(url("/medications/"+medicine)),medication),200);
        saveQuantity(corrected,medicine,4);
        assertThat(quantityView(corrected).get("quantityUnitConflict").asBoolean()).isTrue();
        assertThat(quantityView(corrected).get("canRecordMedicineEvent").asBoolean()).isFalse();
        assertThat(issue(corrected,"limit-changed-unit",reviewedIssue(corrected),409).get("error").asText())
            .isEqualTo("AMENDMENT_MEDICATION_UNIT_CHANGED");
        assertThat(jdbc.queryForObject("select count(*) from medora.audit_event where target_id=? and action='PRESCRIPTION_ISSUED'",Integer.class,corrected)).isZero();
    }

    @Test void parentSupplyRacingAmendmentIssueIsCountedOrRejectedAfterSupersession() throws Exception {
        UUID encounter = visit("Supply issue race"), medicine = medicine("MED1"); safetyData(encounter);
        UUID original = draftQuantity(encounter,medicine,10);
        var issued = issue(original,"supply-race-original",reviewedIssue(original),200);
        recordMedicine(original,"supply-race-first",medicineEventInput(issued,"DISPENSED",2),200);
        UUID corrected = amendment(original); var input = reviewedIssue(corrected);
        var executor = Executors.newFixedThreadPool(2); var start = new CountDownLatch(1);
        try {
            var issuing = executor.submit(() -> {start.await(); return request(doctorSession,post(url("/prescriptions/"+corrected+"/issue"))
                .header("Idempotency-Key","supply-race-amendment"),input).status();});
            var supplying = executor.submit(() -> {start.await(); return request(pharmacySession,post(url("/prescriptions/"+original+"/medicine-events"))
                .header("Idempotency-Key","supply-race-later"),medicineEventInput(issued,"DISPENSED",5));});
            start.countDown(); assertThat(issuing.get(15,TimeUnit.SECONDS)).isEqualTo(200);
            var supply = supplying.get(15,TimeUnit.SECONDS);
            int supplyStatus = supply.status(); assertThat(supplyStatus).isIn(200,409);
            if (supplyStatus==409) assertThat(supply.body().get("error").asText()).isEqualTo("PRESCRIPTION_NOT_DISPENSABLE");
            assertThat(quantityView(corrected).get("remainingDispense").decimalValue())
                .isEqualByComparingTo(supplyStatus==200 ? "3" : "8");
            assertThat(jdbc.queryForObject("select sum(quantity) from medora.medication_event where prescription_id=? and kind='DISPENSED'",
                java.math.BigDecimal.class,original)).isLessThanOrEqualTo(java.math.BigDecimal.TEN);
        } finally {executor.shutdownNow();}
    }

    @Test void supplyBeforeAmendmentIssueIsDeductedAndNewSupplyAfterIssueIsRejected() throws Exception {
        UUID encounter = visit("Deterministic supply ordering"), medicine = medicine("MED1"); safetyData(encounter);
        UUID original = draftQuantity(encounter,medicine,10);
        var issued = issue(original,"ordered-original",reviewedIssue(original),200);
        UUID corrected = amendment(original);
        recordMedicine(original,"ordered-before",medicineEventInput(issued,"DISPENSED",2),200);
        var amended = issue(corrected,"ordered-amended",reviewedIssue(corrected),200);
        assertThat(amended.get("items").get(0).get("remainingDispense").decimalValue()).isEqualByComparingTo("8");
        assertThat(recordMedicine(original,"ordered-after",medicineEventInput(issued,"DISPENSED",1),409).get("error").asText())
            .isEqualTo("PRESCRIPTION_NOT_DISPENSABLE");
        recordMedicine(corrected,"ordered-rest",medicineEventInput(amended,"DISPENSED",8),200);
        assertThat(jdbc.queryForObject("select sum(quantity) from medora.medication_event where prescription_id in (?,?) and kind='DISPENSED'",
            java.math.BigDecimal.class,original,corrected)).isEqualByComparingTo("10");
        assertThat(recordMedicine(corrected,"ordered-excess",medicineEventInput(amended,"DISPENSED",0.001),409).get("error").asText())
            .isEqualTo("MEDICINE_QUANTITY_EXCEEDED");
    }

    @Test void advisoryPrescriptionActionsRequireAssignedDoctorAndExactEventTimeIsEnforced() throws Exception {
        UUID encounter = visit("Doctor action visibility"), medicine = medicine("MED1"); safetyData(encounter);
        UUID prescription = draft(encounter,medicine);
        var nurseView = ok(request(nurseSession,get(url("/prescriptions/"+prescription)),null),200);
        assertThat(nurseView.get("canEditDraft").asBoolean()).isFalse();
        var issued = issue(prescription,"visibility-issue",reviewedIssue(prescription),200);
        jdbc.update("insert into medora.user_role_assignment(id,user_account_id,role_code,facility_id) values(?,?,?,?)",
            UUID.randomUUID(),pharmacist,"DOCTOR",facility);
        var pharmacyView = ok(request(pharmacySession,get(url("/prescriptions/"+prescription)),null),200);
        assertThat(pharmacyView.get("canAmend").asBoolean()).isFalse();
        assertThat(pharmacyView.get("canCancel").asBoolean()).isFalse();
        assertThat(ok(request(doctorSession,get(url("/prescriptions/"+prescription)),null),200).get("canAmend").asBoolean()).isTrue();
        // Real HTTP/DB sub-second evidence: never round the issue time to accept an earlier event.
        UUID precise = draft(encounter,medicine);
        var preciseIssued = issue(precise,"precision-issue",reviewedIssue(precise),200);
        var exact = java.time.Instant.parse(preciseIssued.get("issuedAt").asText());
        var before = medicineEventInput(preciseIssued,"DISPENSED",1); before.put("performedAt",exact.minusNanos(1000).toString());
        assertThat(recordMedicine(precise,"precision-before",before,422).get("error").asText()).isEqualTo("EVENT_PREDATES_PRESCRIPTION");
        var after = medicineEventInput(preciseIssued,"DISPENSED",1); after.put("performedAt",exact.toString());
        recordMedicine(precise,"precision-exact",after,200);
    }

    @Test void pharmacyEventsExposeIndependentTotalsAndImmutableNamedHistory() throws Exception {
        UUID encounter = visit("Partial medicine"), medicine = medicine("MED1"), prescription = draft(encounter,medicine);
        safetyData(encounter); var issued = issue(prescription,"p5b-total-issue",reviewedIssue(prescription),200);
        var dispensing = medicineEventInput(issued,"DISPENSED",1.25);
        UUID event = id(recordMedicine(prescription,"p5b-dispense",dispensing,200));
        recordMedicine(prescription,"p5b-administer",medicineEventInput(issued,"ADMINISTERED",4),200);
        var item = ok(request(pharmacySession,get(url("/prescriptions/"+prescription)),null),200).get("items").get(0);
        assertThat(item.get("remainingDispense").decimalValue()).isEqualByComparingTo("2.75");
        assertThat(item.get("remainingAdministration").decimalValue()).isEqualByComparingTo("0");
        assertThat(item.get("canRecordMedicineEvent").asBoolean()).isTrue();
        var history = ok(request(pharmacySession,get(url("/prescriptions/"+prescription+"/medicine-events")).param("size","1"),null),200);
        assertThat(history.get("totalElements").asLong()).isEqualTo(2);
        assertThat(history.get("items").size()).isEqualTo(1);
        assertThat(history.toString()).contains("performedByName","Synthetic pharm","medicationName","tablet");
        assertThat(history.toString()).doesNotContain("allergyCodes","conditionCodes");
        assertThat(ok(request(doctorSession,get(url("/prescriptions/"+prescription+"/medicine-events")).param("page","1").param("size","1"),null),200).get("items").get(0).get("id").asText()).isEqualTo(event.toString());
        recordMedicine(prescription,"p5b-admin-over",medicineEventInput(issued,"ADMINISTERED",0.001),409);
        assertThat(recordMedicine(prescription,"p5b-dispense",dispensing,200).get("id").asText()).isEqualTo(event.toString());
        dispensing.put("quantity",2);
        assertThat(recordMedicine(prescription,"p5b-dispense",dispensing,409).get("error").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThatThrownBy(() -> jdbc.update("update medora.medication_event set quantity=2 where id=?",event)).hasMessageContaining("append-only");
    }

    @Test void pharmacyRejectsInvalidAmountTimeForeignItemUnissuedAndRevokedRole() throws Exception {
        UUID encounter = visit("Medicine guards"), medicine = medicine("MED1"), prescription = draft(encounter,medicine);
        var unissued = ok(request(doctorSession,get(url("/prescriptions/"+prescription)),null),200);
        assertThat(recordMedicine(prescription,"p5b-unissued",medicineEventInput(unissued,"DISPENSED",1),403).get("error").asText()).isEqualTo("PRESCRIPTION_NOT_ASSIGNED");
        jdbc.update("update medora.prescription set pharmacist_id=? where id=?",pharmacist,prescription);
        assertThat(recordMedicine(prescription,"p5b-legacy-draft",medicineEventInput(unissued,"DISPENSED",1),409).get("error").asText()).isEqualTo("PRESCRIPTION_NOT_DISPENSABLE");
        safetyData(encounter); var issued = issue(prescription,"p5b-guard-issue",reviewedIssue(prescription),200);
        for (Object quantity : List.of(0,-1,0.0001,1000000000)) {
            recordMedicine(prescription,"p5b-invalid-amount",medicineEventInput(issued,"DISPENSED",quantity),422);
        }
        var invalid = medicineEventInput(issued,"DISPENSED",1);
        invalid.put("performedAt",java.time.Instant.now().plusSeconds(300).toString());
        recordMedicine(prescription,"p5b-future",invalid,422);
        invalid.put("performedAt",java.time.Instant.parse(issued.get("issuedAt").asText()).minusSeconds(1).toString());
        assertThat(recordMedicine(prescription,"p5b-predate",invalid,422).get("error").asText()).isEqualTo("EVENT_PREDATES_PRESCRIPTION");
        UUID otherRx = draft(encounter,medicine);
        var foreignItem = ok(request(doctorSession,get(url("/prescriptions/"+otherRx)),null),200).get("items").get(0).get("id").asText();
        invalid = medicineEventInput(issued,"DISPENSED",1); invalid.put("itemId",foreignItem);
        recordMedicine(prescription,"p5b-foreign-item",invalid,404);
        jdbc.update("delete from medora.user_role_assignment where user_account_id=? and facility_id=?",pharmacist,facility);
        assertThat(recordMedicine(prescription,"p5b-role-revoked",medicineEventInput(issued,"DISPENSED",1),403).get("error").asText()).isEqualTo("FORBIDDEN");
        assertThat(jdbc.queryForObject("select count(*) from medora.medication_event where prescription_id=?",Integer.class,prescription)).isZero();
    }

    @Test void pharmacyRepeatsAndConcurrentPartialEventsNeverDuplicateOrOversupply() throws Exception {
        UUID encounter = visit("Medicine concurrency"), medicine = medicine("MED1"), prescription = draft(encounter,medicine);
        safetyData(encounter); var issued = issue(prescription,"p5b-race-issue",reviewedIssue(prescription),200);
        var same = medicineEventInput(issued,"DISPENSED",1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var start = new CountDownLatch(1);
            var one = executor.submit(() -> {start.await(); return recordMedicine(prescription,"p5b-same-event",same,200);});
            var two = executor.submit(() -> {start.await(); return recordMedicine(prescription,"p5b-same-event",same,200);});
            start.countDown();
            assertThat(id(one.get(15,TimeUnit.SECONDS))).isEqualTo(id(two.get(15,TimeUnit.SECONDS)));
            assertThat(jdbc.queryForObject("select count(*) from medora.medication_event where prescription_id=?",Integer.class,prescription)).isEqualTo(1);
            var partial = medicineEventInput(issued,"DISPENSED",2);
            var next = new CountDownLatch(1);
            var first = executor.submit(() -> {next.await(); return request(pharmacySession,post(url("/prescriptions/"+prescription+"/medicine-events")).header("Idempotency-Key","p5b-partial-one"),partial).status();});
            var second = executor.submit(() -> {next.await(); return request(pharmacySession,post(url("/prescriptions/"+prescription+"/medicine-events")).header("Idempotency-Key","p5b-partial-two"),partial).status();});
            next.countDown();
            assertThat(List.of(first.get(15,TimeUnit.SECONDS),second.get(15,TimeUnit.SECONDS))).containsExactlyInAnyOrder(200,409);
            assertThat(jdbc.queryForObject("select sum(quantity) from medora.medication_event where prescription_id=?",java.math.BigDecimal.class,prescription)).isEqualByComparingTo("3");
        } finally {executor.shutdownNow();}
    }

    @Test void canceledOrMergedPatientStopsNewMedicineEventsButKeepsRecordedReplay() throws Exception {
        UUID encounter = visit("Stop medicine"), medicine = medicine("MED1"), prescription = draft(encounter,medicine);
        safetyData(encounter); var issued = issue(prescription,"p5b-stop-issue",reviewedIssue(prescription),200);
        var input = medicineEventInput(issued,"DISPENSED",1);
        var recorded = recordMedicine(prescription,"p5b-stop-event",input,200);
        UUID canonical = patient("Canonical patient");
        // Synthetic historical merge isolates the active-patient guard; this does not implement P6 merging.
        jdbc.update("update medora.patient set merged_into_id=? where id=(select patient_id from medora.encounter where id=?)",canonical,encounter);
        assertThat(ok(request(pharmacySession,get(url("/prescriptions/"+prescription)),null),200).get("items").get(0).get("canRecordMedicineEvent").asBoolean()).isFalse();
        assertThat(recordMedicine(prescription,"p5b-new-merged",input,409).get("error").asText()).isEqualTo("PATIENT_MERGED_USE_CANONICAL_RECORD");
        assertThat(id(recordMedicine(prescription,"p5b-stop-event",input,200))).isEqualTo(id(recorded));
        jdbc.update("update medora.patient set merged_into_id=null where id=(select patient_id from medora.encounter where id=?)",encounter);
        ok(request(doctorSession,post(url("/prescriptions/"+prescription+"/cancel")),Map.of("version",1,"reason","Stop supply")),200);
        assertThat(recordMedicine(prescription,"p5b-new-canceled",input,409).get("error").asText()).isEqualTo("PRESCRIPTION_NOT_DISPENSABLE");
        assertThat(id(recordMedicine(prescription,"p5b-stop-event",input,200))).isEqualTo(id(recorded));
        assertThat(ok(request(pharmacySession,get(url("/prescriptions/"+prescription+"/medicine-events")),null),200).get("totalElements").asLong()).isEqualTo(1);
    }

    @Test void injectedParentCancelFailureRollsBackTheChildAndItsAudit() throws Exception {
        UUID encounter = visit("Cancel rollback"), medicine = medicine("MED1"), prescription = draft(encounter,medicine);
        safetyData(encounter); issue(prescription,"p5-rollback-issue",reviewedIssue(prescription),200);
        UUID child = id(ok(request(doctorSession,post(url("/prescriptions/" + prescription + "/amendments")),Map.of("version",1,"reason","Correction")),200));
        jdbc.execute("create function medora.p5_cancel_fault() returns trigger language plpgsql as $$ begin raise exception 'Synthetic cancel fault'; end; $$");
        jdbc.execute("create trigger p5_cancel_fault before update on medora.prescription for each row when (old.id='" + prescription + "'::uuid) execute function medora.p5_cancel_fault()");
        try {
            ok(request(doctorSession,post(url("/prescriptions/" + prescription + "/cancel")),Map.of("version",1,"reason","Injected rollback")),500);
            assertThat(jdbc.queryForObject("select status from medora.prescription where id=?",String.class,prescription)).isEqualTo("ISSUED");
            assertThat(jdbc.queryForObject("select status from medora.prescription where id=?",String.class,child)).isEqualTo("DRAFT");
            assertThat(jdbc.queryForObject("select count(*) from medora.audit_event where facility_id=? and action='PRESCRIPTION_CANCELED'",Integer.class,facility)).isZero();
        } finally {
            jdbc.execute("drop trigger p5_cancel_fault on medora.prescription");
            jdbc.execute("drop function medora.p5_cancel_fault()");
        }
    }
}
