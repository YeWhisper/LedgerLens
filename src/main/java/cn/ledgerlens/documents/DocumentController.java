package cn.ledgerlens.documents;

import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import cn.ledgerlens.observability.TraceTasks;
import cn.ledgerlens.security.Identity;
import cn.ledgerlens.shared.Problem;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 接收单份或整批上传的研究材料，并向上传者提供文档分块查询。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@RestController
@RequestMapping("/v2")
class DocumentController {
    private final Documents docs;
    private final ExecutorService extraction =
        new ThreadPoolExecutor(2, 4, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16),
            new CustomizableThreadFactory("ledger-extraction-"), new ThreadPoolExecutor.AbortPolicy());

    DocumentController(Documents docs) {
        this.docs = docs;
    }

    @PreDestroy
    void close() {
        extraction.shutdown();
    }

    @PostMapping(value = "/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    Documents.Receipt upload(JwtAuthenticationToken auth, @RequestParam("file") MultipartFile file) throws Exception {
        var who = Identity.from(auth);
        return docs.upload(who.tenant(), who.user(), file);
    }

    @PostMapping(value = "/documents/batch", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    List<Documents.Receipt> uploadBatch(JwtAuthenticationToken auth, @RequestParam("file") List<MultipartFile> files)
        throws Exception {
        if (files.isEmpty() || files.size() > 4) {
            throw Problem.bad("DOCUMENT_BATCH_SIZE");
        }
        var who = Identity.from(auth);
        var tasks = new ArrayList<Callable<Documents.Prepared>>();
        for (var f : files) {
            tasks.add(TraceTasks.capture(() -> docs.prepare(f)));
        }
        try {
            var result = new ArrayList<Documents.Prepared>();
            for (var task : extraction.invokeAll(tasks)) {
                result.add(task.get());
            }
            return docs.saveBatch(who.tenant(), who.user(), result);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw e;
        } catch (RejectedExecutionException e) {
            throw new Problem(HttpStatus.TOO_MANY_REQUESTS, "EXTRACTION_BUSY", e);
        }
    }

    @GetMapping("/documents/{id}")
    JsonNode chunks(JwtAuthenticationToken auth, @PathVariable UUID id) {
        var who = Identity.from(auth);
        return docs.read(who.tenant(), who.user(), id);
    }
}
