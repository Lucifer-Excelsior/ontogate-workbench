// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.document;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.springframework.stereotype.Service;

@Service
public class DocumentParserService {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(DocumentParserService.class);
    public static final String PARSER_VERSION = "document-parser/1.1";
    private final OcrAdapter ocr;

    public DocumentParserService(OcrAdapter ocr) {
        this.ocr = ocr;
    }

    public ParsedDocument parse(String extension, byte[] content, String language) {
        String ext = extension == null ? "" : extension.toLowerCase(Locale.ROOT);
        try {
            return switch (ext) {
                case "pdf" -> pdf(content);
                case "docx" -> docx(content);
                case "html", "htm" -> html(content);
                case "md", "markdown" -> markdown(content);
                case "txt" -> plain(content, false);
                default -> throw new DocumentValidationException("Unsupported document format: " + ext);
            };
        } catch (DocumentValidationException error) {
            throw error;
        } catch (Exception error) {
            LOG.warn("Document parsing failed for format {}", ext, error);
            throw new IllegalArgumentException("Document parsing failed: malformed or unreadable " + ext.toUpperCase(Locale.ROOT) + " content");
        }
    }

    private static final class DocumentValidationException extends IllegalArgumentException {
        DocumentValidationException(String message) { super(message); }
    }

    public DocumentModels.OcrCapability ocrCapability() {
        return new DocumentModels.OcrCapability(
            ocr.configured(),
            ocr.name(),
            ocr.supportedLanguages(),
            ocr.configured()
                ? "Scanned pages are routed to the configured OCR adapter; extracted text still requires human review."
                : "Local OCR is not configured; digital documents parse normally while scanned pages are marked OCR_REQUIRED without fabricating text."
        );
    }

    private static final int MAX_PDF_PAGES = 200;
    private static final int MAX_EXTRACTED_CHARS = 2_000_000;
    private static final int MAX_PARSED_BLOCKS = 10_000;

    static {
        org.apache.poi.openxml4j.util.ZipSecureFile.setMinInflateRatio(0.05d);
        org.apache.poi.openxml4j.util.ZipSecureFile.setMaxEntrySize(10_000_000L);
        org.apache.poi.openxml4j.util.ZipSecureFile.setMaxTextSize(2_000_000L);
    }

    private ParsedDocument pdf(byte[] content) throws Exception {
        List<ParsedBlock> blocks = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        int extractedChars = 0;
        try (PDDocument document = Loader.loadPDF(content)) {
            int totalPages = document.getNumberOfPages();
            int pagesToRead = Math.min(totalPages, MAX_PDF_PAGES);
            if (totalPages > MAX_PDF_PAGES) {
                warnings.add("PDF exceeded " + MAX_PDF_PAGES + " page safety cap; truncated remaining pages");
            }
            PDFTextStripper stripper = new PDFTextStripper();
            for (int page = 1; page <= pagesToRead && blocks.size() < MAX_PARSED_BLOCKS; page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                String text = normalize(stripper.getText(document));
                if (text.isBlank()) {
                    warnings.add("Page " + page + " has no extractable text; marked as OCR_REQUIRED");
                    blocks.add(new ParsedBlock("OCR_REQUIRED", page, null, null, null, null, "", Map.of("page", page, "ocrConfigured", ocr.configured())));
                    continue;
                }
                extractedChars += text.length();
                if (extractedChars > MAX_EXTRACTED_CHARS) {
                    warnings.add("PDF exceeded extracted text budget (" + MAX_EXTRACTED_CHARS + " chars); truncated");
                    break;
                }
                for (String paragraph : paragraphs(text)) {
                    if (blocks.size() >= MAX_PARSED_BLOCKS) break;
                    blocks.add(new ParsedBlock("PARAGRAPH", page, null, null, null, null, paragraph, Map.of("page", page)));
                }
            }
            return new ParsedDocument("Apache PDFBox", PARSER_VERSION, totalPages, blocks, warnings);
        }
    }

    private ParsedDocument docx(byte[] content) throws Exception {
        List<ParsedBlock> blocks = new ArrayList<>();
        int extractedChars = 0;
        try (XWPFDocument document = new XWPFDocument(new ByteArrayInputStream(content))) {
            for (XWPFParagraph paragraph : document.getParagraphs()) {
                if (blocks.size() >= MAX_PARSED_BLOCKS || extractedChars >= MAX_EXTRACTED_CHARS) break;
                String text = normalize(paragraph.getText());
                if (text.isBlank()) continue;
                extractedChars += text.length();
                String style = paragraph.getStyle();
                Integer level = style != null && style.toLowerCase(Locale.ROOT).startsWith("heading")
                    ? parseHeading(style)
                    : null;
                blocks.add(new ParsedBlock(level == null ? "PARAGRAPH" : "HEADING", null, level, null, null, null, text, Map.of("style", style == null ? "" : style)));
            }
            int tableIndex = 0;
            for (XWPFTable table : document.getTables()) {
                if (blocks.size() >= MAX_PARSED_BLOCKS || extractedChars >= MAX_EXTRACTED_CHARS) break;
                int rowIndex = 0;
                for (var row : table.getRows()) {
                    if (blocks.size() >= MAX_PARSED_BLOCKS || extractedChars >= MAX_EXTRACTED_CHARS) break;
                    int columnIndex = 0;
                    for (var cell : row.getTableCells()) {
                        if (blocks.size() >= MAX_PARSED_BLOCKS || extractedChars >= MAX_EXTRACTED_CHARS) break;
                        String text = normalize(cell.getText());
                        if (!text.isBlank()) {
                            extractedChars += text.length();
                            blocks.add(new ParsedBlock("TABLE_CELL", null, null, tableIndex, rowIndex, columnIndex, text,
                                Map.of("table", tableIndex, "row", rowIndex, "column", columnIndex)));
                        }
                        columnIndex++;
                    }
                    rowIndex++;
                }
                tableIndex++;
            }
        }
        return new ParsedDocument("Apache POI", PARSER_VERSION, 1, blocks, List.of());
    }

    private ParsedDocument html(byte[] content) {
        rejectNulBytes(content);
        var document = Jsoup.parse(new String(content, StandardCharsets.UTF_8));
        List<ParsedBlock> blocks = new ArrayList<>();
        AtomicInteger tableIndex = new AtomicInteger();
        int extractedChars = 0;
        for (Element element : document.select("h1,h2,h3,h4,h5,h6,p,li,table")) {
            if (blocks.size() >= MAX_PARSED_BLOCKS || extractedChars >= MAX_EXTRACTED_CHARS) break;
            if ("table".equals(element.tagName())) {
                int table = tableIndex.getAndIncrement();
                int row = 0;
                for (Element tr : element.select("tr")) {
                    if (blocks.size() >= MAX_PARSED_BLOCKS || extractedChars >= MAX_EXTRACTED_CHARS) break;
                    int column = 0;
                    for (Element cell : tr.children()) {
                        if (blocks.size() >= MAX_PARSED_BLOCKS || extractedChars >= MAX_EXTRACTED_CHARS) break;
                        if (!Set.of("th", "td").contains(cell.tagName())) continue;
                        String text = normalize(cell.text());
                        if (!text.isBlank()) {
                            extractedChars += text.length();
                            blocks.add(new ParsedBlock("TABLE_CELL", null, null, table, row, column, text,
                                Map.of("cssPath", simpleCssPath(cell), "table", table, "row", row, "column", column)));
                        }
                        column++;
                    }
                    row++;
                }
            } else {
                String text = normalize(element.text());
                if (text.isBlank()) continue;
                extractedChars += text.length();
                Integer level = element.tagName().matches("h[1-6]") ? Integer.parseInt(element.tagName().substring(1)) : null;
                blocks.add(new ParsedBlock(level == null ? "PARAGRAPH" : "HEADING", null, level, null, null, null, text,
                    Map.of("cssPath", simpleCssPath(element))));
            }
        }
        return new ParsedDocument("jsoup", PARSER_VERSION, 1, blocks, List.of());
    }

    /** O(depth) bounded selector path (avoids Jsoup's O(depth * siblings) cssSelector() quadratic blowup). */
    private static String simpleCssPath(Element element) {
        java.util.ArrayDeque<String> segments = new java.util.ArrayDeque<>();
        Element cursor = element;
        int depth = 0;
        while (cursor != null && !"#root".equals(cursor.tagName()) && depth < 12) {
            String tag = cursor.tagName();
            if (!cursor.id().isBlank()) {
                segments.addFirst(tag + "#" + cursor.id());
                break;
            }
            segments.addFirst(tag);
            cursor = cursor.parent();
            depth++;
        }
        return String.join(" > ", segments);
    }

    private ParsedDocument plain(byte[] content, boolean markdown) {
        rejectNulBytes(content);
        String text = new String(content, StandardCharsets.UTF_8).replace("\r\n", "\n");
        List<ParsedBlock> blocks = new ArrayList<>();
        int line = 1;
        int extractedChars = 0;
        for (String paragraph : paragraphs(text)) {
            if (blocks.size() >= MAX_PARSED_BLOCKS || extractedChars >= MAX_EXTRACTED_CHARS) break;
            String value = paragraph;
            Integer heading = null;
            if (markdown && value.matches("^#{1,6}\\s+.*")) {
                heading = value.indexOf(' ');
                value = value.substring(heading + 1).trim();
            }
            extractedChars += value.length();
            blocks.add(new ParsedBlock(heading == null ? "PARAGRAPH" : "HEADING", null, heading, null, null, null,
                value, Map.of("line", line)));
            line += paragraph.lines().count() + 1;
        }
        return new ParsedDocument(markdown ? "Markdown text parser" : "UTF-8 text parser", PARSER_VERSION, 1, blocks, List.of());
    }

    private ParsedDocument markdown(byte[] content) {
        rejectNulBytes(content);
        String[] lines = new String(content, StandardCharsets.UTF_8).replace("\r\n", "\n").split("\n", -1);
        List<ParsedBlock> blocks = new ArrayList<>();
        int tableIndex = 0;
        int index = 0;
        int extractedChars = 0;
        while (index < lines.length && blocks.size() < MAX_PARSED_BLOCKS && extractedChars < MAX_EXTRACTED_CHARS) {
            String current = normalize(lines[index]);
            if (current.isBlank()) {
                index++;
                continue;
            }
            if (current.matches("^#{1,6}\\s+.*")) {
                int level = current.indexOf(' ');
                String headingText = current.substring(level + 1).trim();
                extractedChars += headingText.length();
                blocks.add(new ParsedBlock("HEADING", null, level, null, null, null,
                    headingText, Map.of("line", index + 1)));
                index++;
                continue;
            }
            if (isMarkdownTableStart(lines, index)) {
                int row = 0;
                while (index < lines.length && normalize(lines[index]).startsWith("|")
                    && blocks.size() < MAX_PARSED_BLOCKS && extractedChars < MAX_EXTRACTED_CHARS) {
                    String tableLine = normalize(lines[index]);
                    if (!tableLine.matches("^\\|?\\s*:?-{3,}:?\\s*(\\|\\s*:?-{3,}:?\\s*)+\\|?$")) {
                        List<String> cells = markdownCells(tableLine);
                        for (int column = 0; column < cells.size(); column++) {
                            if (blocks.size() >= MAX_PARSED_BLOCKS || extractedChars >= MAX_EXTRACTED_CHARS) break;
                            String cell = normalize(cells.get(column));
                            if (!cell.isBlank()) {
                                extractedChars += cell.length();
                                blocks.add(new ParsedBlock(
                                    "TABLE_CELL", null, null, tableIndex, row, column, cell,
                                    Map.of("line", index + 1, "table", tableIndex, "row", row, "column", column)
                                ));
                            }
                        }
                        row++;
                    }
                    index++;
                }
                tableIndex++;
                continue;
            }
            int startLine = index + 1;
            StringBuilder paragraph = new StringBuilder(current);
            index++;
            while (index < lines.length && paragraph.length() < MAX_EXTRACTED_CHARS) {
                String next = normalize(lines[index]);
                if (next.isBlank() || next.matches("^#{1,6}\\s+.*") || isMarkdownTableStart(lines, index)) break;
                paragraph.append('\n').append(next);
                index++;
            }
            String normalizedParagraph = normalize(paragraph.toString());
            extractedChars += normalizedParagraph.length();
            blocks.add(new ParsedBlock("PARAGRAPH", null, null, null, null, null,
                normalizedParagraph, Map.of("line", startLine)));
        }
        return new ParsedDocument("Markdown structure parser", PARSER_VERSION, 1, blocks, List.of());
    }

    private static boolean isMarkdownTableStart(String[] lines, int index) {
        if (index + 1 >= lines.length || !normalize(lines[index]).startsWith("|")) return false;
        String separator = normalize(lines[index + 1]);
        return separator.matches("^\\|?\\s*:?-{3,}:?\\s*(\\|\\s*:?-{3,}:?\\s*)+\\|?$");
    }

    private static List<String> markdownCells(String line) {
        String value = line.trim();
        if (value.startsWith("|")) value = value.substring(1);
        if (value.endsWith("|")) value = value.substring(0, value.length() - 1);
        return List.of(value.split("\\|", -1));
    }

    private static List<String> paragraphs(String value) {
        List<String> result = new ArrayList<>();
        for (String part : value.split("\\n\\s*\\n|(?m)^(?=\\s*[-*]\\s+)")) {
            String normalized = normalize(part);
            if (!normalized.isBlank()) result.add(normalized);
        }
        return result;
    }

    private static int parseHeading(String style) {
        String digits = style.replaceAll("\\D+", "");
        return digits.isBlank() ? 1 : Math.min(6, Integer.parseInt(digits));
    }

    private static void rejectNulBytes(byte[] content) {
        if (content == null) return;
        for (byte b : content) {
            if (b == 0) {
                throw new DocumentValidationException("Document contains invalid NUL (0x00) bytes");
            }
        }
    }

    private static String normalize(String value) {
        return value == null ? "" : value.replace("\u0000", "").replace('\u00a0', ' ').replaceAll("[\\t ]+", " ").replaceAll("\\n{3,}", "\n\n").trim();
    }

    public record ParsedDocument(String parserName, String parserVersion, int pageCount, List<ParsedBlock> blocks, List<String> warnings) {}
    public record ParsedBlock(String kind, Integer page, Integer headingLevel, Integer tableIndex, Integer rowIndex, Integer columnIndex,
                              String text, Map<String, Object> locator) {
        public ParsedBlock {
            locator = locator == null ? Map.of() : Map.copyOf(new LinkedHashMap<>(locator));
        }
    }
}
