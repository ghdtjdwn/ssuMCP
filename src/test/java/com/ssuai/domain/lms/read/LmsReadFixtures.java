package com.ssuai.domain.lms.read;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;

/** Generates tiny material files at test time, so no binary fixture is committed. */
final class LmsReadFixtures {

    private LmsReadFixtures() {
    }

    /** One page per entry; a null entry is a page with drawing but no text layer (scan). */
    static Path pdf(Path target, List<String> pages) throws IOException {
        try (PDDocument document = new PDDocument()) {
            addPages(document, pages);
            document.save(target.toFile());
        }
        return target;
    }

    static Path encryptedPdf(Path target, String userPassword, boolean canExtract) throws IOException {
        try (PDDocument document = new PDDocument()) {
            addPages(document, List.of("secret page"));
            AccessPermission permission = new AccessPermission();
            permission.setCanExtractContent(canExtract);
            StandardProtectionPolicy policy = new StandardProtectionPolicy("owner-pw", userPassword, permission);
            policy.setEncryptionKeyLength(128);
            document.protect(policy);
            document.save(target.toFile());
        }
        return target;
    }

    private static void addPages(PDDocument document, List<String> pages) throws IOException {
        PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
        for (String text : pages) {
            PDPage page = new PDPage();
            document.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(document, page)) {
                if (text == null) {
                    content.addRect(50, 50, 200, 200);
                    content.fill();
                    continue;
                }
                content.beginText();
                content.setFont(font, 12);
                content.newLineAtOffset(50, 700);
                content.showText(text);
                content.endText();
            }
        }
    }

    static Path zip(Path target, Map<String, String> entries) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(target))) {
            for (Map.Entry<String, String> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return target;
    }

    /** A zip whose single XML entry inflates to about {@code inflatedBytes} of whitespace. */
    static Path zipBomb(Path target, String entryName, long inflatedBytes) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(target))) {
            zip.putNextEntry(new ZipEntry(entryName));
            zip.write("<w:document xmlns:w=\"w\">".getBytes(StandardCharsets.UTF_8));
            byte[] spaces = new byte[64 * 1024];
            java.util.Arrays.fill(spaces, (byte) ' ');
            for (long written = 0; written < inflatedBytes; written += spaces.length) {
                zip.write(spaces);
            }
            zip.closeEntry();
        }
        return target;
    }

    static String docxBody(String... paragraphs) {
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>");
        for (String paragraph : paragraphs) {
            xml.append("<w:p><w:pPr><w:tabs><w:tab w:val=\"left\" w:pos=\"720\"/></w:tabs></w:pPr>")
                    .append("<w:r><w:t>").append(paragraph).append("</w:t></w:r></w:p>");
        }
        return xml.append("</w:body></w:document>").toString();
    }

    static String pptxSlide(String text) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<p:sld xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\" "
                + "xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\"><p:cSld><p:spTree>"
                + "<a:p><a:r><a:t>" + text + "</a:t></a:r></a:p></p:spTree></p:cSld></p:sld>";
    }

    static String hwpxSection(String text) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<hs:sec xmlns:hs=\"http://www.hancom.co.kr/hwpml/2011/section\" "
                + "xmlns:hp=\"http://www.hancom.co.kr/hwpml/2011/paragraph\">"
                + "<hp:p><hp:run><hp:t>" + text + "</hp:t></hp:run></hp:p></hs:sec>";
    }
}
