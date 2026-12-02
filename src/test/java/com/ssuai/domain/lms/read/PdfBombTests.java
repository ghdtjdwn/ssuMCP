package com.ssuai.domain.lms.read;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.ssuai.domain.lms.read.LmsMaterialReadException.Outcome;

/**
 * Hostile PDFs that used to exhaust the heap (ADR 0103). Each must be refused before PDFBox
 * buffers the decoded data, quickly and without leaving work files behind. The same builders are
 * run under {@code -Xmx600m -XX:+ExitOnOutOfMemoryError} for the ADR measurements.
 */
class PdfBombTests {

    @TempDir
    Path dir;

    private final LmsMaterialReadProperties properties = new LmsMaterialReadProperties();

    @AfterEach
    void noWorkFilesLeft() throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            assertThat(files.filter(path -> path.getFileName().toString().startsWith("work-"))).isEmpty();
        }
    }

    private MaterialTextExtractor.Extraction extract(Path pdf) {
        return new MaterialTextExtractor(properties).extract(
                "pdf", pdf, Writer.nullWriter(), System.nanoTime() + 15_000_000_000L, resource -> { });
    }

    private void assertRefused(Path pdf, Outcome expected) {
        long start = System.nanoTime();
        assertThatThrownBy(() -> extract(pdf))
                .isInstanceOfSatisfying(LmsMaterialReadException.class,
                        refusal -> assertThat(refusal.outcome()).isEqualTo(expected));
        assertThat((System.nanoTime() - start) / 1_000_000).as("ms").isLessThan(5_000);
    }

    @Test
    void glyphBombIsCappedPerPage() throws IOException {
        assertRefused(HostilePdfs.glyphBomb(dir.resolve("glyph.pdf"), 2_000_000), Outcome.FILE_TOO_LARGE);
    }

    @Test
    void inlineImageBombIsMeasuredBeforeParsing() throws IOException {
        assertRefused(HostilePdfs.inlineImageBomb(dir.resolve("inline.pdf"), 256), Outcome.FILE_TOO_LARGE);
    }

    @Test
    void formXObjectBombIsMeasured() throws IOException {
        assertRefused(HostilePdfs.formBomb(dir.resolve("form.pdf"), 256), Outcome.FILE_TOO_LARGE);
    }

    @Test
    void fontProgramBombIsMeasured() throws IOException {
        assertRefused(HostilePdfs.fontProgramBomb(dir.resolve("font.pdf"), 256), Outcome.FILE_TOO_LARGE);
    }

    @Test
    void cmapRangeBombIsRefused() throws IOException {
        assertRefused(HostilePdfs.cmapRangeBomb(dir.resolve("cmap.pdf")), Outcome.FILE_TOO_LARGE);
    }

    @Test
    void filterChainsAreMeasuredStageByStage() throws IOException {
        assertRefused(HostilePdfs.filterChainBomb(dir.resolve("chain.pdf"), 256), Outcome.FILE_TOO_LARGE);
    }

    @Test
    void lzwBombIsMeasured() throws IOException {
        assertRefused(HostilePdfs.lzwBomb(dir.resolve("lzw.pdf"), 64), Outcome.FILE_TOO_LARGE);
    }

    @Test
    void objectStreamBombIsMeasuredBeforeItIsParsed() throws IOException {
        assertRefused(HostilePdfs.objectStreamBomb(dir.resolve("objstm.pdf"), 256, false), Outcome.FILE_TOO_LARGE);
    }

    @Test
    void crossReferenceStreamBombIsMeasuredWhileLoading() throws IOException {
        assertRefused(HostilePdfs.objectStreamBomb(dir.resolve("xref.pdf"), 256, true), Outcome.FILE_TOO_LARGE);
    }

    @Test
    void oversizedPredictorRowIsRefused() throws IOException {
        assertRefused(HostilePdfs.predictorBomb(dir.resolve("predictor.pdf")), Outcome.MATERIAL_UNREADABLE);
    }

    @Test
    void imageCodecOnAContentStreamIsRefused() throws IOException {
        assertRefused(HostilePdfs.imageCodecContent(dir.resolve("dct.pdf")), Outcome.MATERIAL_UNREADABLE);
    }

    @Test
    void selfDrawingFormIsRefused() throws IOException {
        assertRefused(HostilePdfs.formCycle(dir.resolve("cycle.pdf")), Outcome.MATERIAL_UNREADABLE);
    }

    @Test
    void wellFormedObjectStreamFileIsRead() throws IOException {
        assertThat(extract(HostilePdfs.objectStreamBomb(dir.resolve("ok.pdf"), 0, false)).pageStarts()).hasSize(1);
    }

    @Test
    void contentJustUnderTheStreamLimitIsRead() throws IOException {
        assertThat(extract(HostilePdfs.operandArray(dir.resolve("array.pdf"), 1)).hasText()).isTrue();
    }

    @Test
    void fileNeedingRepairIsRepairedWhenItHasNoObjectStreams() throws IOException {
        Path pdf = HostilePdfs.shiftStartxref(HostilePdfs.glyphBomb(dir.resolve("offset.pdf"), 1_000), 1);

        assertThat(extract(pdf).totalChars()).isGreaterThan(1_000);
    }

    @Test
    void fileNeedingRepairIsRefusedWhenItHasObjectStreams() throws IOException {
        Path pdf = HostilePdfs.shiftStartxref(HostilePdfs.objectStreamBomb(dir.resolve("objstm-offset.pdf"), 0, false), 1);

        assertRefused(pdf, Outcome.MATERIAL_UNREADABLE);
    }

    @Test
    void largeImagesAreNotDecodedOrRefused() throws IOException {
        MaterialTextExtractor.Extraction extraction = extract(HostilePdfs.largeImage(dir.resolve("image.pdf"), 64));

        assertThat(extraction.hasText()).isTrue();
    }

    @Test
    void repeatedContentsReferencesAreCountedOncePerElement() throws IOException {
        assertRefused(HostilePdfs.repeatedContents(dir.resolve("dup.pdf"), 1_000, 1_900), Outcome.FILE_TOO_LARGE);
    }

    @Test
    void fontDictionariesSharingOneProgramAreCountedPerDictionary() throws IOException {
        assertRefused(HostilePdfs.sharedFontProgram(dir.resolve("shared.pdf"), 100, 1), Outcome.FILE_TOO_LARGE);
    }

    @Test
    void unterminatedCMapIsScannedLinearly() throws IOException {
        long start = System.nanoTime();

        assertThat(extract(HostilePdfs.unterminatedCMap(dir.resolve("cmap.pdf"))).hasText()).isTrue();
        assertThat((System.nanoTime() - start) / 1_000_000).as("ms").isLessThan(5_000);
    }

    @Test
    void exponentialFormNestingStopsAtTheDeadline() throws IOException {
        Path pdf = HostilePdfs.formDag(dir.resolve("dag.pdf"), 30, 4);
        long start = System.nanoTime();

        assertThatThrownBy(() -> new MaterialTextExtractor(properties).extract(
                        "pdf", pdf, Writer.nullWriter(), System.nanoTime() + 1_500_000_000L, resource -> { }))
                .isInstanceOfSatisfying(LmsMaterialReadException.class,
                        refusal -> assertThat(refusal.outcome()).isEqualTo(Outcome.EXTRACTION_TIMEOUT));
        assertThat((System.nanoTime() - start) / 1_000_000).as("ms").isLessThan(4_000);
    }

    @Test
    void denseVectorFigureIsRead() throws IOException {
        assertThat(extract(HostilePdfs.vectorPlot(dir.resolve("plot.pdf"), 3)).hasText()).isTrue();
    }

    @Test
    void largeEmbeddedFontProgramIsNotRefusedBySize() throws IOException {
        assertThat(extract(HostilePdfs.fontProgramBomb(dir.resolve("bigfont.pdf"), 24)).pageStarts()).hasSize(1);
    }

    @Test
    void queueingForThePdfSlotDoesNotSpendTheDocumentsBudget() throws Exception {
        properties.setAcquireTimeout(java.time.Duration.ofSeconds(10));
        MaterialTextExtractor shared = new MaterialTextExtractor(properties);
        Path slow = HostilePdfs.formDag(dir.resolve("slow.pdf"), 30, 4);
        Path normal = LmsReadFixtures.pdf(dir.resolve("normal.pdf"), List.of("queued but fine"));
        java.util.concurrent.CompletableFuture<Outcome> first = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try {
                shared.extract("pdf", slow, Writer.nullWriter(), System.nanoTime() + 1_500_000_000L, r -> { });
                return null;
            } catch (LmsMaterialReadException refusal) {
                return refusal.outcome();
            }
        });
        Thread.sleep(200);

        // Submitted with the same 1.5 s budget while the slow PDF holds the slot for about that long.
        MaterialTextExtractor.Extraction queued = shared.extract(
                "pdf", normal, Writer.nullWriter(), System.nanoTime() + 1_500_000_000L, r -> { });

        assertThat(queued.hasText()).isTrue();
        assertThat(first.get(10, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(Outcome.EXTRACTION_TIMEOUT);
    }

    @Test
    void pdfSlotWaitPastTheAcquireTimeoutIsBusy() throws Exception {
        properties.setAcquireTimeout(java.time.Duration.ofMillis(200));
        MaterialTextExtractor shared = new MaterialTextExtractor(properties);
        Path slow = HostilePdfs.formDag(dir.resolve("slow.pdf"), 30, 4);
        Path normal = LmsReadFixtures.pdf(dir.resolve("normal.pdf"), List.of("queued"));
        java.util.concurrent.CompletableFuture<Void> first = java.util.concurrent.CompletableFuture.runAsync(() -> {
            try {
                shared.extract("pdf", slow, Writer.nullWriter(), System.nanoTime() + 1_500_000_000L, r -> { });
            } catch (LmsMaterialReadException expected) {
                // timed out, as intended
            }
        });
        Thread.sleep(300);

        assertThatThrownBy(() -> shared.extract("pdf", normal, Writer.nullWriter(),
                        System.nanoTime() + 15_000_000_000L, r -> { }))
                .isInstanceOfSatisfying(LmsMaterialReadException.class, refusal -> {
                    assertThat(refusal.outcome()).isEqualTo(Outcome.BUSY);
                    assertThat(refusal.outcome().retryable()).isTrue();
                });
        first.get(10, java.util.concurrent.TimeUnit.SECONDS);
    }

    @Test
    void operatorWordsAreNotCachedForeverAfterADocument() throws IOException {
        org.apache.pdfbox.contentstream.operator.Operator before =
                org.apache.pdfbox.contentstream.operator.Operator.getOperator("ssuaiProbeOperator");

        extract(LmsReadFixtures.pdf(dir.resolve("any.pdf"), List.of("text")));

        assertThat(org.apache.pdfbox.contentstream.operator.Operator.getOperator("ssuaiProbeOperator"))
                .isNotSameAs(before);
    }
}
