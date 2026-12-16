package vn.medora.api.attachment;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.auth.credentials.*;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.retries.StandardRetryStrategy;
import software.amazon.awssdk.services.s3.S3Client;
import java.io.*;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.time.Duration;

/** Private object storage. The filesystem driver is for local development only. */
@Component
public class BlobStorage implements AutoCloseable {
    public static final int MAX_BYTES = 10 * 1024 * 1024;
    private final Path root; private final S3Client s3; private final String bucket;
    public BlobStorage(@Value("${medora.storage.driver:filesystem}") String driver,
        @Value("${medora.storage.path:./data/attachments}") String directory,
        @Value("${medora.storage.s3.endpoint:}") String endpoint,
        @Value("${medora.storage.s3.region:us-east-1}") String region,
        @Value("${medora.storage.s3.bucket:medora-private}") String bucket,
        @Value("${medora.storage.s3.access-key:}") String access,
        @Value("${medora.storage.s3.secret-key:}") String secret) {
        this.root=Path.of(directory).toAbsolutePath().normalize(); this.bucket=bucket;
        if(driver.equals("s3")) {
            if(access.isBlank() != secret.isBlank()) {
                throw new IllegalArgumentException("Both S3 static credential fields must be configured together");
            }
            var builder=S3Client.builder().region(Region.of(region)).forcePathStyle(true)
                .overrideConfiguration(config -> config.apiCallTimeout(Duration.ofSeconds(20))
                    .apiCallAttemptTimeout(Duration.ofSeconds(8))
                    .retryStrategy(StandardRetryStrategy.builder().maxAttempts(2).build()))
                .httpClientBuilder(UrlConnectionHttpClient.builder().connectionTimeout(Duration.ofSeconds(3)).socketTimeout(Duration.ofSeconds(3)));
            if(!endpoint.isBlank()) { builder.endpointOverride(URI.create(endpoint)); }
            if(!access.isBlank() && !secret.isBlank()) { builder.credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(access,secret))); }
            else { builder.credentialsProvider(DefaultCredentialsProvider.builder().build()); }
            s3=builder.build();
        } else if(driver.equals("filesystem")) { s3=null; }
        else { throw new IllegalArgumentException("Unsupported storage driver"); }
    }
    private Path path(String key) throws IOException {
        if(key == null || !key.matches("[a-f0-9-]{36}\\.blob")) { throw new IOException("Invalid private storage key"); }
        Path result=root.resolve(key).normalize();
        if(!result.startsWith(root)) { throw new IOException("Invalid private storage key"); }
        return result;
    }
    public void put(String key,byte[] data,String type) throws IOException {
        Path object = path(key);
        if(s3!=null) {
            s3.putObject(r->r.bucket(bucket).key(key).contentType(type).ifNoneMatch("*"),RequestBody.fromBytes(data));
            return;
        }
        Files.createDirectories(root);
        boolean created = false;
        try (FileChannel output = FileChannel.open(object,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE)) {
            created = true;
            ByteBuffer bytes = ByteBuffer.wrap(data);
            while (bytes.hasRemaining()) output.write(bytes);
            output.force(true);
        } catch (IOException failure) {
            // CREATE_NEW failure does not own an existing object; never remove it.
            if (created) {
                try { Files.deleteIfExists(object); }
                catch (IOException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            }
            throw failure;
        }
    }
    public byte[] get(String key) throws IOException {
        Path object = path(key);
        if (s3 != null) {
            // Consume inside the SDK call so its call/attempt timeouts also cover the response body.
            return s3.getObject(request -> request.bucket(bucket).key(key), (response, input) -> bounded(input));
        }
        try (InputStream input = Files.newInputStream(object)) {
            return bounded(input);
        }
    }
    private byte[] bounded(InputStream input) throws IOException {
        byte[] bytes = input.readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) throw new IOException("Stored object exceeds the configured limit");
        return bytes;
    }
    public void removeUncommitted(String key) {
        try {
            Path object = path(key);
            if(s3==null) { Files.deleteIfExists(object); } else { s3.deleteObject(r->r.bucket(bucket).key(key)); }
        }
        catch(Exception ignored) { /* A failed cleanup is an orphaned object, never an authorized attachment. */ }
    }
    @Override public void close() { if(s3!=null) { s3.close(); } }
}
