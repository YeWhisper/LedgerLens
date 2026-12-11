package cn.ledgerlens.documents;

import cn.ledgerlens.observability.FailureLog;
import cn.ledgerlens.security.Identity;
import cn.ledgerlens.security.TrustedEndpoint;
import cn.ledgerlens.shared.Problem;
import com.aliyun.oss.*;
import com.aliyun.oss.common.auth.EnvironmentVariableCredentialsProvider;
import com.aliyun.oss.common.comm.SignVersion;
import com.aliyun.oss.model.ObjectMetadata;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * 将待归档原件从数据库传到对象存储，下载时复验原件摘要。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@RestController
class DocumentArchive {
    private final JdbcTemplate db;
    private final OSS oss;
    private final String bucket;

    DocumentArchive(JdbcTemplate db, @Value("${ledger.oss.endpoint:}") String endpoint,
        @Value("${ledger.oss.region:}") String region, @Value("${ledger.oss.bucket:}") String bucket,
        @Value("${ledger.oss.cname:false}") boolean cname) {
        this.db = db;
        this.bucket = bucket;
        if (endpoint.isBlank()) {
            oss = null;
            return;
        }
        TrustedEndpoint.requireHttps(URI.create(endpoint));
        if (bucket.isBlank() || region.isBlank()) {
            throw new IllegalArgumentException("OSS region and bucket required");
        }
        var config = new ClientBuilderConfiguration();
        config.setSignatureVersion(SignVersion.V4);
        config.setSupportCname(cname);
        config.setConnectionTimeout(4000);
        config.setSocketTimeout(10000);
        config.setMaxErrorRetry(1);
        oss = OSSClientBuilder.create().endpoint(endpoint).region(region).clientConfiguration(config)
            .credentialsProvider(new EnvironmentVariableCredentialsProvider()).build();
    }

    void enqueue(UUID id, byte[] bytes) {
        if (oss != null) {
            db.update("insert into document_archive(document_id,bytes,state) values(?,?,'PENDING')", id, bytes);
        }
    }

    private String key(UUID id) {
        return "ledgerlens/documents/" + id;
    }

    @Scheduled(fixedDelay = 2000)
    void publish() {
        if (oss == null) {
            return;
        }
        var rows = db.query("""
            with next as (select document_id from document_archive where state<>'STORED' and available_at<=now()
              order by available_at limit 1 for update skip locked)
            update document_archive a set state='UPLOADING',attempt=attempt+1,available_at=now()+interval '45 seconds'
            from next where a.document_id=next.document_id returning a.document_id,a.bytes,a.attempt
            """, (rs, n) -> new Copy(rs.getObject(1, UUID.class), rs.getBytes(2), rs.getInt(3)));
        if (rows.isEmpty()) {
            return;
        }
        var row = rows.get(0);
        try {
            var metadata = new ObjectMetadata();
            metadata.setContentLength(row.bytes().length);
            metadata.setServerSideEncryption("AES256");
            oss.putObject(bucket, key(row.id()), new ByteArrayInputStream(row.bytes()), metadata);
            db.update(
                "update document_archive set state='STORED',bytes=null where document_id=? and attempt=? and state='UPLOADING'",
                row.id(), row.attempt());
        } catch (RuntimeException e) {
            FailureLog.warn(DocumentArchive.class, e, "Document archive will retry {}", row.id());
            db.update(
                "update document_archive set state='PENDING',available_at=now()+(? * interval '1 second') where document_id=? and attempt=?",
                Math.min(300, 5L * row.attempt()), row.id(), row.attempt());
        }
    }

    @GetMapping(value = "/v2/documents/{id}/original", produces = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    ResponseEntity<byte[]> read(JwtAuthenticationToken auth, @PathVariable UUID id) throws Exception {
        var who = Identity.from(auth);
        var rows = db.query(
            "select a.state,d.digest from document_archive a join gw_document d on d.id=a.document_id where d.id=? and d.tenant=? and d.owner_id=?",
            (rs, n) -> List.of(rs.getString(1), rs.getString(2)), id, who.tenant(), who.user());
        if (rows.isEmpty() || oss == null) {
            throw Problem.missing();
        }
        if (!"STORED".equals(rows.get(0).get(0))) {
            throw Problem.conflict("ARCHIVE_PENDING");
        }
        try (var object = oss.getObject(bucket, key(id)); var stream = object.getObjectContent()) {
            byte[] bytes = stream.readNBytes(12 * 1024 * 1024 + 1);
            if (bytes.length > 12 * 1024 * 1024 || !HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).equals(rows.get(0).get(1))) {
                throw new IOException("Invalid archive");
            }
            return ResponseEntity.ok().header("Content-Disposition", "attachment").cacheControl(CacheControl.noStore())
                .body(bytes);
        } catch (OSSException | ClientException | IOException e) {
            throw new Problem(HttpStatus.BAD_GATEWAY, "ARCHIVE_UNAVAILABLE", e);
        }
    }

    @PreDestroy
    void close() {
        if (oss != null) {
            oss.shutdown();
        }
    }

    /**
     * 后台本次领取的原件副本，携带上传重试次数。
     */
    private record Copy(UUID id, byte[] bytes, int attempt) {
    }
}
