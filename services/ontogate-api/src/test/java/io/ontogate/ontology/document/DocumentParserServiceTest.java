// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.document;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;

class DocumentParserServiceTest {
    private final DocumentParserService parser = new DocumentParserService(new DisabledOcrAdapter());

    @Test
    void parsesPdfDocxHtmlMarkdownAndTextIntoAddressableEvidenceBlocks() throws Exception {
        var pdf = parser.parse("pdf", pdf("Standard evidence paragraph"), "en");
        assertThat(pdf.parserName()).isEqualTo("Apache PDFBox");
        assertThat(pdf.pageCount()).isEqualTo(1);
        assertThat(pdf.blocks()).anyMatch(block -> block.text().contains("Standard evidence"));

        var docx = parser.parse("docx", docx(), "zh-CN");
        assertThat(docx.parserName()).isEqualTo("Apache POI");
        assertThat(docx.blocks()).anyMatch(block -> block.kind().equals("HEADING") && block.text().equals("\u6807\u51c6\u4f53\u7cfb"));
        assertThat(docx.blocks()).anyMatch(block -> block.kind().equals("TABLE_CELL") && block.text().equals("\u6807\u51c6\u7f16\u53f7"));

        var html = parser.parse("html", """
            <html><body><h1>\u6570\u636e\u8d44\u4ea7</h1><p>\u6570\u636e\u8d44\u4ea7\u5177\u6709\u8d23\u4efb\u90e8\u95e8\u3002</p>
            <table><tr><th>\u5c5e\u6027</th><th>\u7c7b\u578b</th></tr><tr><td>\u8d23\u4efb\u90e8\u95e8</td><td>\u7ec4\u7ec7</td></tr></table>
            </body></html>
            """.getBytes(StandardCharsets.UTF_8), "zh-CN");
        assertThat(html.blocks()).anyMatch(block -> block.kind().equals("HEADING") && block.headingLevel() == 1);
        assertThat(html.blocks()).filteredOn(block -> block.kind().equals("TABLE_CELL")).hasSize(4);

        var markdown = parser.parse("md", """
            # \u4e1a\u52a1\u672f\u8bed

            \u672f\u8bed\u5177\u6709\u5b9a\u4e49\u3002

            | \u6807\u51c6\u7f16\u53f7 | \u6807\u9898 |
            | --- | --- |
            | STD-001 | \u793a\u4f8b |
            """.getBytes(StandardCharsets.UTF_8), "zh-CN");
        assertThat(markdown.blocks()).extracting(DocumentParserService.ParsedBlock::kind)
            .containsExactly("HEADING", "PARAGRAPH", "TABLE_CELL", "TABLE_CELL", "TABLE_CELL", "TABLE_CELL");
        assertThat(markdown.blocks()).filteredOn(block -> block.kind().equals("TABLE_CELL"))
            .anyMatch(block -> block.rowIndex() == 0 && block.columnIndex() == 0 && block.text().equals("\u6807\u51c6\u7f16\u53f7"));

        var text = parser.parse("txt", "\u7b2c\u4e00\u6bb5\u3002\n\n\u7b2c\u4e8c\u6bb5\u3002".getBytes(StandardCharsets.UTF_8), "zh-CN");
        assertThat(text.blocks()).hasSize(2);
    }

    @Test
    void disclosesThatBlankScannedPdfNeedsAnOcrAdapter() throws Exception {
        try (PDDocument document = new PDDocument()) {
            document.addPage(new PDPage());
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            document.save(bytes);
            var parsed = parser.parse("pdf", bytes.toByteArray(), "zh-CN");
            assertThat(parsed.blocks()).singleElement().satisfies(block -> assertThat(block.kind()).isEqualTo("OCR_REQUIRED"));
            assertThat(parsed.warnings()).singleElement().asString().contains("OCR_REQUIRED");
            assertThat(parser.ocrCapability().configured()).isFalse();
        }
    }

    private static byte[] pdf(String text) throws Exception {
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage();
            document.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(document, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(72, 700);
                content.showText(text);
                content.endText();
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            document.save(bytes);
            return bytes.toByteArray();
        }
    }

    private static byte[] docx() throws Exception {
        try (XWPFDocument document = new XWPFDocument()) {
            var heading = document.createParagraph();
            heading.setStyle("Heading1");
            heading.createRun().setText("\u6807\u51c6\u4f53\u7cfb");
            document.createParagraph().createRun().setText("\u6807\u51c6\u4f53\u7cfb\u5305\u542b\u6807\u51c6\u6587\u4ef6\u3002");
            var table = document.createTable(1, 2);
            table.getRow(0).getCell(0).setText("\u6807\u51c6\u7f16\u53f7");
            table.getRow(0).getCell(1).setText("\u6807\u9898");
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            document.write(bytes);
            return bytes.toByteArray();
        }
    }
}
