package cn.ledgerlens.documents;

import static org.assertj.core.api.Assertions.*;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.font.*;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;

/**
 * 核对研究材料解析得到的文本块、位置和元数据。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
class DocumentParsingTest {
    final Documents parser=new Documents(null,null,null,null);

    @Test void redactionAndSupplementaryCharactersSurviveChunkBoundaries() throws Exception {
        String content="中".repeat(1596)+"13800138000 "+"文".repeat(1598)+"📈"+"价格";
        var doc=parser.parse("md","text/markdown",content.getBytes(StandardCharsets.UTF_8));
        String joined=String.join("", doc.chunks().stream().map(Documents.Chunk::text).toList());
        assertThat(joined).isEqualTo(content.replace("13800138000","[号码]"));
        for(var part:doc.chunks()){
            assertThat(new String(part.text().getBytes(StandardCharsets.UTF_8),StandardCharsets.UTF_8)).isEqualTo(part.text());
        }
    }

    @Test void docxRetainsTableColumnOrderInEvidence() throws Exception {
        var bytes=new ByteArrayOutputStream();
        try(var word=new XWPFDocument()){
            word.createParagraph().createRun().setText("复核说明");
            var table=word.createTable(1,2);table.getRow(0).getCell(0).setText("名称");table.getRow(0).getCell(1).setText("金额");
            word.write(bytes);
        }
        var parsed=parser.parse("docx","application/octet-stream",bytes.toByteArray());
        assertThat(parsed.chunks()).extracting(Documents.Chunk::text).containsExactly("复核说明","名称 | 金额");
    }

    @Test void pdfKeepsItsPageCitation() throws Exception {
        var bytes=new ByteArrayOutputStream();
        try(var pdf=new PDDocument()){
            for(String line:List.of("Risk first","Evidence second")){
                var page=new PDPage();pdf.addPage(page);
                try(var writer=new PDPageContentStream(pdf,page)){
                    writer.beginText();writer.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA),12);
                    writer.newLineAtOffset(40,120);writer.showText(line);writer.endText();
                }
            }
            pdf.save(bytes);
        }
        var parsed=parser.parse("pdf","application/pdf",bytes.toByteArray());
        assertThat(parsed.metadata().get("pages")).isEqualTo(2);
        assertThat(parsed.chunks()).containsExactly(new Documents.Chunk(1,"page 1","Risk first"),new Documents.Chunk(2,"page 2","Evidence second"));
    }
}
