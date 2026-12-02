package com.ssuai.domain.lms.read;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.ssuai.domain.lms.read.LmsMaterialReadException.Outcome;

class MaterialTextExtractorTests {

    @TempDir
    Path dir;

    private final LmsMaterialReadProperties properties = new LmsMaterialReadProperties();

    private record Result(MaterialTextExtractor.Extraction extraction, String text) {}

    private Result extract(String format, Path source) {
        return extract(format, source, System.nanoTime() + 10_000_000_000L);
    }

    private Result extract(String format, Path source, long deadline) {
        StringWriter out = new StringWriter();
        MaterialTextExtractor.Extraction extraction = new MaterialTextExtractor(properties)
                .extract(format, source, out, deadline, resource -> { });
        return new Result(extraction, out.toString());
    }

    private static Outcome outcomeOf(Throwable thrown) {
        return ((LmsMaterialReadException) thrown).outcome();
    }

    @Test
    void pdfTextCarriesPageMarkersAndPageOffsets() throws IOException {
        Path pdf = LmsReadFixtures.pdf(dir.resolve("a.pdf"), List.of("Normalization", "Transactions", "Indexes"));

        Result result = extract("pdf", pdf);

        assertThat(result.text()).startsWith("[페이지 1/3]\nNormalization")
                .contains("[페이지 2/3]\nTransactions").contains("[페이지 3/3]\nIndexes");
        assertThat(result.extraction().pageUnit()).isEqualTo("페이지");
        assertThat(result.extraction().pageStarts()).hasSize(3).first().isEqualTo(0L);
        assertThat(result.text().substring(result.extraction().pageStarts().get(2).intValue()))
                .startsWith("[페이지 3/3]");
        assertThat(result.extraction().totalChars()).isEqualTo(result.text().length());
        assertThat(result.extraction().hasText()).isTrue();
    }

    @Test
    void scannedPdfHasNoTextLayer() throws IOException {
        Path pdf = LmsReadFixtures.pdf(dir.resolve("scan.pdf"), java.util.Arrays.asList(null, null));

        assertThat(extract("pdf", pdf).extraction().hasText()).isFalse();
    }

    @Test
    void pdfOverThePageCapIsRefusedBeforeParsing() throws IOException {
        properties.setMaxPages(2);
        Path pdf = LmsReadFixtures.pdf(dir.resolve("long.pdf"), List.of("a", "b", "c"));

        assertThatThrownBy(() -> extract("pdf", pdf))
                .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.FILE_TOO_LARGE));
    }

    @Test
    void userPasswordPdfIsUnreadable() throws IOException {
        Path pdf = LmsReadFixtures.encryptedPdf(dir.resolve("locked.pdf"), "user-pw", true);

        assertThatThrownBy(() -> extract("pdf", pdf))
                .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.MATERIAL_UNREADABLE));
    }

    @Test
    void ownerPermissionForbiddingExtractionIsHonoured() throws IOException {
        Path pdf = LmsReadFixtures.encryptedPdf(dir.resolve("no-copy.pdf"), "", false);

        assertThatThrownBy(() -> extract("pdf", pdf))
                .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.MATERIAL_UNREADABLE));
    }

    @Test
    void ownerPasswordThatAllowsExtractionIsRead() throws IOException {
        Path pdf = LmsReadFixtures.encryptedPdf(dir.resolve("open.pdf"), "", true);

        assertThat(extract("pdf", pdf).text()).contains("secret page");
    }

    @Test
    void corruptOrDisguisedPdfIsUnreadable() throws IOException {
        Path corrupt = Files.writeString(dir.resolve("corrupt.pdf"), "%PDF-1.7\n1 0 obj << /Type /Catalog");
        Path alert = Files.writeString(dir.resolve("alert.pdf"),
                "<script>alert('콘텐츠를 다운로드할 수 없습니다.');</script>");

        assertThatThrownBy(() -> extract("pdf", corrupt))
                .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.MATERIAL_UNREADABLE));
        assertThatThrownBy(() -> extract("pdf", alert))
                .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.MATERIAL_UNREADABLE));
    }

    @Test
    void expiredDeadlineStopsExtraction() throws IOException {
        Path pdf = LmsReadFixtures.pdf(dir.resolve("slow.pdf"), List.of("a", "b"));

        assertThatThrownBy(() -> extract("pdf", pdf, System.nanoTime() - 1))
                .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.EXTRACTION_TIMEOUT));
    }

    @Test
    void extractedTextOverTheCapIsRefused() throws IOException {
        properties.setMaxTextChars(50);
        Path txt = Files.writeString(dir.resolve("big.txt"), "가".repeat(51));

        assertThatThrownBy(() -> extract("txt", txt))
                .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.FILE_TOO_LARGE));
    }

    @Test
    void docxReadsParagraphsAndSkipsTabStopDefinitions() throws IOException {
        Path docx = LmsReadFixtures.zip(dir.resolve("a.docx"), Map.of(
                "word/document.xml", LmsReadFixtures.docxBody("과제 1: 정규화", "제출 기한은 금요일")));

        Result result = extract("docx", docx);

        assertThat(result.text()).isEqualTo("과제 1: 정규화\n제출 기한은 금요일\n");
        assertThat(result.extraction().pageStarts()).isEmpty();
    }

    @Test
    void pptxReadsSlidesInNumericOrderWithSlideMarkers() throws IOException {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("ppt/slides/slide10.xml", LmsReadFixtures.pptxSlide("열 번째"));
        entries.put("ppt/slides/slide2.xml", LmsReadFixtures.pptxSlide("두 번째"));
        entries.put("ppt/slides/slide1.xml", LmsReadFixtures.pptxSlide("첫 번째"));
        entries.put("ppt/slides/_rels/slide1.xml.rels", "<Relationships/>");
        Path pptx = LmsReadFixtures.zip(dir.resolve("a.pptx"), entries);

        Result result = extract("pptx", pptx);

        assertThat(result.text()).isEqualTo("[슬라이드 1/3]\n첫 번째\n[슬라이드 2/3]\n두 번째\n[슬라이드 3/3]\n열 번째\n");
        assertThat(result.extraction().pageUnit()).isEqualTo("슬라이드");
        assertThat(result.extraction().pageStarts()).hasSize(3);
    }

    @Test
    void hwpxReadsSectionText() throws IOException {
        Path hwpx = LmsReadFixtures.zip(dir.resolve("a.hwpx"), Map.of(
                "Contents/section0.xml", LmsReadFixtures.hwpxSection("한글 문서 본문"),
                "Contents/section1.xml", LmsReadFixtures.hwpxSection("둘째 구역")));

        assertThat(extract("hwpx", hwpx).text()).isEqualTo("한글 문서 본문\n둘째 구역\n");
    }

    @Test
    void zipBombEntryIsRefused() throws IOException {
        properties.setMaxZipEntryBytes(1024 * 1024);
        Path bomb = LmsReadFixtures.zipBomb(dir.resolve("bomb.docx"), "word/document.xml", 8L * 1024 * 1024);

        assertThatThrownBy(() -> extract("docx", bomb))
                .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.FILE_TOO_LARGE));
    }

    @Test
    void totalInflatedBytesAcrossPartsAreCapped() throws IOException {
        properties.setMaxZipTotalBytes(100);
        Map<String, String> entries = new LinkedHashMap<>();
        for (int i = 1; i <= 3; i++) {
            entries.put("ppt/slides/slide" + i + ".xml", LmsReadFixtures.pptxSlide("x".repeat(40)));
        }
        Path pptx = LmsReadFixtures.zip(dir.resolve("many.pptx"), entries);

        assertThatThrownBy(() -> extract("pptx", pptx))
                .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.FILE_TOO_LARGE));
    }

    @Test
    void zipWithTooManyEntriesIsRefused() throws IOException {
        properties.setMaxZipEntries(3);
        Map<String, String> entries = new LinkedHashMap<>();
        for (int i = 1; i <= 4; i++) {
            entries.put("ppt/slides/slide" + i + ".xml", LmsReadFixtures.pptxSlide("s" + i));
        }
        Path pptx = LmsReadFixtures.zip(dir.resolve("entries.pptx"), entries);

        assertThatThrownBy(() -> extract("pptx", pptx))
                .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.FILE_TOO_LARGE));
    }

    @Test
    void externalEntityIsNeverResolved() throws IOException {
        Path secret = Files.writeString(dir.resolve("secret.txt"), "TOP-SECRET");
        String xxe = "<?xml version=\"1.0\"?><!DOCTYPE w [<!ENTITY x SYSTEM \"" + secret.toUri() + "\">]>"
                + "<w:document xmlns:w=\"w\"><w:body><w:p><w:r><w:t>&x;</w:t></w:r></w:p></w:body></w:document>";
        Path docx = LmsReadFixtures.zip(dir.resolve("xxe.docx"), Map.of("word/document.xml", xxe));

        List<String> outputs = new ArrayList<>();
        try {
            outputs.add(extract("docx", docx).text());
        } catch (LmsMaterialReadException refused) {
            assertThat(refused.outcome()).isEqualTo(Outcome.MATERIAL_UNREADABLE);
        }
        assertThat(outputs).noneMatch(text -> text.contains("TOP-SECRET"));
    }

    @Test
    void entityExpansionIsRefused() throws IOException {
        StringBuilder dtd = new StringBuilder("<!DOCTYPE w [<!ENTITY a \"aaaaaaaaaa\">");
        for (int level = 1; level <= 9; level++) {
            dtd.append("<!ENTITY ").append((char) ('a' + level)).append(" \"")
                    .append(("&" + (char) ('a' + level - 1) + ";").repeat(10)).append("\">");
        }
        dtd.append("]>");
        String laughs = "<?xml version=\"1.0\"?>" + dtd
                + "<w:document xmlns:w=\"w\"><w:body><w:p><w:r><w:t>&j;</w:t></w:r></w:p></w:body></w:document>";
        Path docx = LmsReadFixtures.zip(dir.resolve("laughs.docx"), Map.of("word/document.xml", laughs));

        assertThatThrownBy(() -> extract("docx", docx))
                .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.MATERIAL_UNREADABLE));
    }

    @Test
    void notAZipOrMissingPartIsUnreadable() throws IOException {
        Path plain = Files.writeString(dir.resolve("plain.docx"), "not a zip");
        Path empty = LmsReadFixtures.zip(dir.resolve("empty.pptx"), Map.of("docProps/app.xml", "<x/>"));

        assertThatThrownBy(() -> extract("docx", plain))
                .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.MATERIAL_UNREADABLE));
        assertThatThrownBy(() -> extract("pptx", empty))
                .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.MATERIAL_UNREADABLE));
    }

    @Test
    void plainTextIsUtf8WithBomAndCrLfNormalised() throws IOException {
        Path txt = dir.resolve("a.txt");
        Files.write(txt, ("﻿첫 줄\r\n둘째 줄\r셋째\u0007 줄").getBytes(StandardCharsets.UTF_8));

        assertThat(extract("txt", txt).text()).isEqualTo("첫 줄\n둘째 줄\n셋째 줄");
    }

    @Test
    void plainTextFallsBackToMs949() throws IOException {
        Path txt = dir.resolve("legacy.py");
        Files.write(txt, "# 한글 주석\nprint('안녕')".getBytes(Charset.forName("MS949")));

        assertThat(extract("py", txt).text()).isEqualTo("# 한글 주석\nprint('안녕')");
    }

    @Test
    void htmlDropsScriptsAndMarkup() throws IOException {
        Path html = Files.writeString(dir.resolve("a.html"),
                "<html><head><style>p{}</style><script>alert(1)</script></head><body><p>본문</p></body></html>");

        assertThat(extract("html", html).text()).isEqualTo("본문");
    }

    @Test
    void unsupportedFormatIsRefused() throws IOException {
        Path hwp = Files.writeString(dir.resolve("a.hwp"), "binary");

        assertThatThrownBy(() -> extract("hwp", hwp))
                .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.UNSUPPORTED_FORMAT));
    }
}
