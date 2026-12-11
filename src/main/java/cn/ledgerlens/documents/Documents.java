package cn.ledgerlens.documents;

import cn.ledgerlens.shared.InputPrivacy;
import cn.ledgerlens.shared.JsonCodec;
import cn.ledgerlens.shared.Problem;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.hwpf.extractor.WordExtractor;
import org.apache.poi.xwpf.usermodel.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * 解析研究材料并保存带位置的文本块，助手回答问题时可按文档归属检索原文。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Service
public class Documents {
    private final JdbcTemplate db;
    private final JsonCodec json;
    private final MediaReader media;
    private final DocumentArchive archive;

    Documents(JdbcTemplate db, JsonCodec json, MediaReader media, DocumentArchive archive) {
        this.db = db;
        this.json = json;
        this.media = media;
        this.archive = archive;
    }

    @Transactional(rollbackFor = Exception.class)
    public Receipt upload(String tenant, String owner, MultipartFile file) throws Exception {
        return save(tenant, owner, prepare(file));
    }

    Prepared prepare(MultipartFile file) throws Exception {
        if (file.isEmpty() || file.getSize() > 12 * 1024 * 1024) {
            throw Problem.bad("DOCUMENT_SIZE");
        }
        String name = Optional.ofNullable(file.getOriginalFilename()).orElse("upload");
        name = name.replaceAll("[\\p{Cntrl}/\\\\]", "_");
        if (name.isBlank() || name.length() > 200) {
            throw Problem.bad("DOCUMENT_NAME");
        }
        byte[] raw = file.getBytes();
        String ext = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        String mime = Optional.ofNullable(file.getContentType()).orElse("application/octet-stream");
        if (mime.length() > 128) {
            throw Problem.bad("INVALID_MIME");
        }
        Parsed parsed;
        try {
            parsed = parse(ext, mime, raw);
        } catch (Problem e) {
            throw e;
        } catch (IOException | IllegalArgumentException | org.apache.poi.ooxml.POIXMLException |
            org.apache.poi.openxml4j.exceptions.OpenXML4JRuntimeException e) {
            throw Problem.bad("DOCUMENT_UNREADABLE", e);
        }
        return new Prepared(name, mime, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw)),
            parsed, raw);
    }

    /** 文档解析可并行，等全部解析成功后再用同一事务持久化整批，避免客户端只能重试半批文件。 */
    @Transactional(rollbackFor = Exception.class)
    public List<Receipt> saveBatch(String tenant, String owner, List<Prepared> files) {
        return files.stream().map(file -> save(tenant, owner, file)).toList();
    }

    private Receipt save(String tenant, String owner, Prepared file) {
        UUID id = UUID.randomUUID();
        db.update("""
                INSERT INTO gw_document(id,tenant,owner_id,label,mime,digest,chunks,metadata)
                VALUES(?,?,?,?,?,?,?::jsonb,?::jsonb)
                """, id, tenant, owner, file.name, file.mime, file.digest, json.write(file.parsed.chunks),
            json.write(file.parsed.metadata));
        archive.enqueue(id, file.raw());
        return new Receipt(id, file.name, file.parsed.chunks.size(), file.parsed.metadata);
    }

    Parsed parse(String ext, String mime, byte[] raw) throws IOException {
        var parts = new ArrayList<Chunk>();
        var meta = new LinkedHashMap<String, Object>();
        meta.put("format", ext);
        meta.put("bytes", raw.length);
        switch (ext) {
            case "pdf" -> {
                try (var pdf = Loader.loadPDF(raw)) {
                    if (pdf.isEncrypted() || pdf.getNumberOfPages() > 400) {
                        throw Problem.bad("PDF_LIMIT");
                    }
                    meta.put("pages", pdf.getNumberOfPages());
                    var strip = new PDFTextStripper();
                    strip.setSortByPosition(true);
                    for (int page = 1; page <= pdf.getNumberOfPages(); page++) {
                        strip.setStartPage(page);
                        strip.setEndPage(page);
                        append(parts, "page " + page, strip.getText(pdf));
                    }
                }
            }
            case "docx" -> {
                try (var doc = new XWPFDocument(new ByteArrayInputStream(raw))) {
                    for (IBodyElement b : doc.getBodyElements()) {
                        if (b instanceof XWPFParagraph p) {
                            append(parts, "paragraph", p.getText());
                        }
                        if (b instanceof XWPFTable table) {
                            for (var row : table.getRows()) {
                                append(parts, "table row", String.join(" | ",
                                    row.getTableCells().stream().map(XWPFTableCell::getText).toList()));
                            }
                        }
                    }
                }
            }
            case "doc" -> {
                try (var doc = new HWPFDocument(new ByteArrayInputStream(raw));
                    var extractor = new WordExtractor(doc)) {
                    for (String paragraph : extractor.getParagraphText()) {
                        append(parts, "paragraph", paragraph);
                    }
                }
            }
            case "md", "txt" -> {
                String s = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(raw)).toString();
                if (s.indexOf('\0') >= 0) {
                    throw Problem.bad("TEXT_ENCODING");
                }
                append(parts, ext, s);
            }
            default -> append(parts, "media transcript", media.extract(mime, raw));
        }
        if (parts.isEmpty()) {
            throw Problem.bad("NO_EXTRACTABLE_TEXT");
        }
        return new Parsed(List.copyOf(parts), meta);
    }

    private void append(List<Chunk> parts, String where, String value) {
        String text = value.strip();
        if (text.isEmpty()) {
            return;
        }
        // 先脱敏再分块，以免号码被边界截断后漏检；切割点也必须保留完整 Unicode 码点。
        text = InputPrivacy.redact(text, 512 * 1600);
        for (int pos = 0; pos < text.length(); ) {
            if (parts.size() >= 512) {
                throw Problem.bad("DOCUMENT_CHUNK_LIMIT");
            }
            int end = Math.min(pos + 1600, text.length());
            if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) {
                end--;
            }
            parts.add(new Chunk(parts.size() + 1, where, text.substring(pos, end)));
            pos = end;
        }
    }

    JsonNode read(String tenant, String user, UUID id) {
        return db.query("SELECT chunks FROM gw_document WHERE id=? AND tenant=? AND owner_id=?",
                (rs, n) -> json.read(rs.getString(1), JsonNode.class), id, tenant, user).stream().findFirst()
            .orElseThrow(Problem::missing);
    }

    // 只将与问题最相关的文本块放入有限的模型窗口，保留文档与块号供核对。
    public String excerpts(String tenant, String user, List<UUID> ids, String question) {
        /**
         * 将候选文本块与所属文档和相关度分数放在一起，供本次摘录排序。
         */
        record Hit(UUID id, JsonNode chunk, long score) {
        }
        var hits = new ArrayList<Hit>();
        Set<String> terms = new HashSet<>();
        String q = question.toLowerCase(Locale.ROOT);
        for (int i = 0; i + 1 < q.length(); i++) {
            terms.add(q.substring(i, i + 2));
        }
        for (UUID id : ids) {
            for (var chunk : read(tenant, user, id)) {
                String t = chunk.path("text").asText().toLowerCase(Locale.ROOT);
                hits.add(new Hit(id, chunk, terms.stream().filter(t::contains).count()));
            }
        }
        var out = new StringBuilder();
        hits.stream().sorted(Comparator.comparingLong(Hit::score).reversed()).limit(5).forEach(
            h -> out.append("\n[").append(h.id).append('#').append(h.chunk.get("part")).append("] ")
                .append(h.chunk.path("text").asText()));
        return out.toString();
    }

    /**
     * 一段可引用的原文，保留段序和在材料中的位置。
     */
    record Chunk(int part, String location, String text) {
    }

    /**
     * 文件解析后的文本块及元数据，供入库步骤使用。
     */
    record Parsed(List<Chunk> chunks, Map<String, Object> metadata) {
    }

    /**
     * 返回给上传者的文档编号、分块数量及解析信息。
     */
    record Receipt(UUID id, String name, int chunks, Map<String, Object> metadata) {
    }

    /**
     * 已完成解析但尚未入库的文件，保留原始字节和摘要以便归档。
     */
    record Prepared(String name, String mime, String digest, Parsed parsed, byte[] raw) {
    }
}
