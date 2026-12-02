package com.ssuai.domain.lms.read;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.Charset;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.form.PDTransparencyGroup;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

import com.ssuai.domain.lms.read.LmsMaterialReadException.Outcome;

/**
 * Bounded text extraction from a downloaded material file into a {@link Writer}. Nothing is
 * parsed into heap beyond one PDF page or one XML event at a time: PDFs use a temp-file-only
 * stream cache, OOXML/HWPX are streamed entry by entry through StAX, plain text is decoded in
 * chunks. Every limit violation is a {@link LmsMaterialReadException}, never an error.
 */
final class MaterialTextExtractor {

    static final Set<String> PLAIN_TEXT = Set.of(
            "txt", "md", "csv", "json", "xml", "java", "py", "c", "cpp");
    /** Readable formats; every other format MaterialFileFilter allows answers UNSUPPORTED_FORMAT. */
    static final Set<String> READABLE = Set.of(
            "pdf", "docx", "pptx", "hwpx", "html",
            "txt", "md", "csv", "json", "xml", "java", "py", "c", "cpp");

    // shortcut: HTML is parsed into a jsoup DOM (not streamed), so it gets a small cap of its own.
    private static final long MAX_HTML_BYTES = 2L * 1024 * 1024;
    private static final Pattern PPTX_SLIDE = Pattern.compile("ppt/slides/slide(\\d+)\\.xml");
    private static final Pattern HWPX_SECTION = Pattern.compile("Contents/section(\\d+)\\.xml");

    private final LmsMaterialReadProperties properties;
    private final Semaphore pdfSlot = new Semaphore(1, true);

    MaterialTextExtractor(LmsMaterialReadProperties properties) {
        this.properties = properties;
    }

    record Extraction(String pageUnit, List<Long> pageStarts, long totalChars, boolean hasText) {}

    /** Stops a running extraction from another thread by closing what it reads. */
    interface Cancellation {
        void onClose(AutoCloseable resource);

        /** Work on the document begins now; time spent queueing before this is not the document's. */
        default void extractionStarted() {
        }
    }

    Extraction extract(String format, Path source, Writer out, long deadlineNanos, Cancellation cancellation) {
        TextSink sink = new TextSink(out, properties.getMaxTextChars(), deadlineNanos);
        try {
            if (!"pdf".equals(format)) {
                cancellation.extractionStarted();
            }
            switch (format) {
                case "pdf" -> extractPdf(source, sink, cancellation);
                case "docx" -> extractZipXml(source, sink, List.of("word/document.xml"), null, cancellation);
                case "pptx" -> extractZipXml(source, sink, null, PPTX_SLIDE, cancellation);
                case "hwpx" -> extractZipXml(source, sink, null, HWPX_SECTION, cancellation);
                case "html" -> extractHtml(source, sink);
                default -> {
                    if (!PLAIN_TEXT.contains(format)) {
                        throw new LmsMaterialReadException(Outcome.UNSUPPORTED_FORMAT);
                    }
                    extractPlain(source, sink, cancellation);
                }
            }
            sink.flush();
        } catch (IOException exception) {
            throw sink.timedOut() ? new LmsMaterialReadException(Outcome.EXTRACTION_TIMEOUT)
                    : new LmsMaterialReadException(Outcome.MATERIAL_UNREADABLE);
        }
        return new Extraction(sink.pageUnit, List.copyOf(sink.pageStarts), sink.count, sink.hasText);
    }

    private void extractPdf(Path source, TextSink sink, Cancellation cancellation) throws IOException {
        if (!startsWithPdfHeader(source)) {
            throw new LmsMaterialReadException(Outcome.MATERIAL_UNREADABLE);
        }
        // One PDF at a time: PDFBox holds parsed objects and decoded streams in heap (ADR 0103).
        long budget = sink.deadlineNanos - System.nanoTime();
        acquirePdfSlot();
        try {
            // Queueing for the PDF slot is not the document's fault: its time budget starts now.
            sink.deadlineNanos = System.nanoTime() + budget;
            cancellation.extractionStarted();
            extractGuardedPdf(source, sink, cancellation);
        } finally {
            PdfGuard.releaseInternedTokens();
            pdfSlot.release();
        }
    }

    private void acquirePdfSlot() {
        try {
            if (!pdfSlot.tryAcquire(properties.getAcquireTimeout().toMillis(), TimeUnit.MILLISECONDS)) {
                throw new LmsMaterialReadException(Outcome.BUSY);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new LmsMaterialReadException(Outcome.BUSY);
        }
    }

    private void extractGuardedPdf(Path source, TextSink sink, Cancellation cancellation) throws IOException {
        PdfGuard guard = new PdfGuard(new PdfGuard.Limits(
                        properties.getMaxPdfStreamBytes(), properties.getMaxPdfContentStreamBytes(),
                        properties.getMaxPdfPageHeapBytes(), properties.getMaxPdfObjectParseBytes()),
                properties.getMaxPages(), source.getParent(), sink::checkDeadline);
        PDDocument document;
        try {
            document = guard.load(source, IOUtils.createTempFileOnlyStreamCache(), cancellation);
        } catch (InvalidPasswordException encrypted) {
            throw new LmsMaterialReadException(Outcome.MATERIAL_UNREADABLE);
        }
        cancellation.onClose(document);
        try (document) {
            // An owner password that forbids text extraction is honoured, not bypassed.
            if (!document.getCurrentAccessPermission().canExtractContent()) {
                throw new LmsMaterialReadException(Outcome.MATERIAL_UNREADABLE);
            }
            int total = document.getNumberOfPages();
            if (total > properties.getMaxPages()) {
                throw new LmsMaterialReadException(Outcome.FILE_TOO_LARGE);
            }
            guard.checkTextPath(document);
            int maxGlyphs = properties.getMaxPdfPageGlyphs();
            PDFTextStripper stripper = new PDFTextStripper() {
                private int pageGlyphs;

                @Override
                protected void startPage(PDPage page) throws IOException {
                    pageGlyphs = 0;
                    sink.beginPage("페이지", getCurrentPageNo(), total);
                }

                // The stripper keeps every glyph position of a page in heap until the page ends.
                @Override
                protected void processTextPosition(TextPosition text) {
                    if (++pageGlyphs > maxGlyphs) {
                        throw new LmsMaterialReadException(Outcome.FILE_TOO_LARGE);
                    }
                    if ((pageGlyphs & 0xFFF) == 0) {
                        sink.checkDeadline();
                    }
                    super.processTextPosition(text);
                }

                // Nested forms can be drawn exponentially often; stop at the deadline, not the backstop.
                @Override
                public void showForm(PDFormXObject form) throws IOException {
                    sink.checkDeadline();
                    super.showForm(form);
                }

                @Override
                public void showTransparencyGroup(PDTransparencyGroup group) throws IOException {
                    sink.checkDeadline();
                    super.showTransparencyGroup(group);
                }
            };
            stripper.writeText(document, sink);
        }
    }

    private static boolean startsWithPdfHeader(Path source) throws IOException {
        try (InputStream input = Files.newInputStream(source)) {
            byte[] head = input.readNBytes(1024);
            return new String(head, StandardCharsets.ISO_8859_1).contains("%PDF-");
        }
    }

    private void extractZipXml(
            Path source, TextSink sink, List<String> fixedParts, Pattern numberedPart,
            Cancellation cancellation) throws IOException {
        ZipFile zip;
        try {
            zip = new ZipFile(source.toFile());
        } catch (ZipException notAZip) {
            throw new LmsMaterialReadException(Outcome.MATERIAL_UNREADABLE);
        }
        cancellation.onClose(zip);
        try (zip) {
            if (zip.size() > properties.getMaxZipEntries()) {
                throw new LmsMaterialReadException(Outcome.FILE_TOO_LARGE);
            }
            List<ZipEntry> parts = fixedParts != null
                    ? fixedParts.stream().map(zip::getEntry).filter(e -> e != null).toList()
                    : numberedEntries(zip, numberedPart);
            if (parts.isEmpty()) {
                throw new LmsMaterialReadException(Outcome.MATERIAL_UNREADABLE);
            }
            long[] inflatedTotal = {0};
            for (int i = 0; i < parts.size(); i++) {
                if (numberedPart == PPTX_SLIDE) {
                    sink.beginPage("슬라이드", i + 1, parts.size());
                }
                try (InputStream input = new InflateLimit(
                        zip.getInputStream(parts.get(i)), inflatedTotal)) {
                    readXmlText(input, sink);
                }
            }
        }
    }

    // shortcut: slide/section order is the part number; PowerPoint and Hancom renumber parts on
    // save. Read presentation.xml / content.hpf spine if reordered decks ever show up.
    private static List<ZipEntry> numberedEntries(ZipFile zip, Pattern pattern) {
        List<ZipEntry> matches = new ArrayList<>();
        Collections.list(zip.entries()).forEach(entry -> {
            if (pattern.matcher(entry.getName()).matches()) {
                matches.add(entry);
            }
        });
        matches.sort(Comparator.comparingLong(entry -> partNumber(pattern, entry.getName())));
        return matches;
    }

    private static long partNumber(Pattern pattern, String name) {
        Matcher matcher = pattern.matcher(name);
        if (!matcher.matches()) {
            return Long.MAX_VALUE;
        }
        String digits = matcher.group(1);
        return digits.length() > 9 ? Long.MAX_VALUE : Long.parseLong(digits);
    }

    /** Text of w:t / a:t / hp:t runs, a newline per paragraph. DTDs and external entities are off. */
    private static void readXmlText(InputStream input, TextSink sink) throws IOException {
        XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        try {
            XMLStreamReader reader = factory.createXMLStreamReader(input);
            try {
                int textDepth = 0;
                int tabStopDepth = 0;
                long events = 0;
                while (reader.hasNext()) {
                    int event = reader.next();
                    if ((++events & 0xFFF) == 0) {
                        sink.checkDeadline(); // markup without text never reaches a sink write
                    }
                    if (event == XMLStreamConstants.START_ELEMENT) {
                        switch (reader.getLocalName()) {
                            case "t" -> textDepth++;
                            case "tabs", "tabLst" -> tabStopDepth++;
                            case "tab" -> {
                                if (tabStopDepth == 0) {
                                    sink.write('\t');
                                }
                            }
                            case "br", "lineBreak" -> sink.write('\n');
                            default -> { }
                        }
                    } else if (event == XMLStreamConstants.END_ELEMENT) {
                        switch (reader.getLocalName()) {
                            case "t" -> textDepth--;
                            case "tabs", "tabLst" -> tabStopDepth--;
                            case "p" -> sink.write('\n');
                            default -> { }
                        }
                    } else if ((event == XMLStreamConstants.CHARACTERS || event == XMLStreamConstants.CDATA)
                            && textDepth > 0) {
                        sink.write(reader.getTextCharacters(), reader.getTextStart(), reader.getTextLength());
                    }
                }
            } finally {
                reader.close();
            }
        } catch (XMLStreamException malformed) {
            throw new LmsMaterialReadException(Outcome.MATERIAL_UNREADABLE);
        }
    }

    private void extractHtml(Path source, TextSink sink) throws IOException {
        if (Files.size(source) > MAX_HTML_BYTES) {
            throw new LmsMaterialReadException(Outcome.FILE_TOO_LARGE);
        }
        Document document = Jsoup.parse(source.toFile(), detectCharset(source).name());
        document.select("script, style").remove();
        sink.write(document.body() == null ? "" : document.body().wholeText().strip());
    }

    private static void extractPlain(Path source, TextSink sink, Cancellation cancellation) throws IOException {
        Charset charset = detectCharset(source);
        Reader reader = new InputStreamReader(Files.newInputStream(source), charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE));
        cancellation.onClose(reader);
        try (reader) {
            reader.transferTo(sink);
        }
    }

    /** Strict UTF-8 when the whole file decodes as UTF-8, otherwise MS949 (Korean Windows). */
    private static Charset detectCharset(Path source) throws IOException {
        try (Reader strict = new InputStreamReader(
                Files.newInputStream(source), StandardCharsets.UTF_8.newDecoder())) {
            char[] buffer = new char[8192];
            while (strict.read(buffer) >= 0) {
                // validate only
            }
            return StandardCharsets.UTF_8;
        } catch (CharacterCodingException notUtf8) {
            return Charset.forName("MS949");
        }
    }

    /** Counts inflated bytes; never trusts the sizes a zip declares. */
    private final class InflateLimit extends FilterInputStream {
        private final long[] total;
        private long entry;

        InflateLimit(InputStream in, long[] total) {
            super(in);
            this.total = total;
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value >= 0) {
                count(1);
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int read = super.read(buffer, offset, length);
            if (read > 0) {
                count(read);
            }
            return read;
        }

        private void count(int bytes) {
            entry += bytes;
            total[0] += bytes;
            if (entry > properties.getMaxZipEntryBytes() || total[0] > properties.getMaxZipTotalBytes()) {
                throw new LmsMaterialReadException(Outcome.FILE_TOO_LARGE);
            }
        }
    }

    /**
     * Writes normalised text (LF newlines, no control characters) and enforces the character cap
     * and the deadline on every write, so even one huge page or XML part cannot run unbounded.
     */
    static final class TextSink extends Writer {
        private final Writer out;
        private final long maxChars;
        long deadlineNanos;
        private final List<Long> pageStarts = new ArrayList<>();
        private String pageUnit;
        private long count;
        private boolean hasText;
        private boolean afterCarriageReturn;
        private char last = '\n';
        private boolean timedOut;

        TextSink(Writer out, long maxChars, long deadlineNanos) {
            this.out = out;
            this.maxChars = maxChars;
            this.deadlineNanos = deadlineNanos;
        }

        void beginPage(String unit, int number, int total) throws IOException {
            checkDeadline();
            pageUnit = unit;
            if (last != '\n') {
                emit('\n');
            }
            pageStarts.add(count);
            for (char c : ("[" + unit + " " + number + "/" + total + "]\n").toCharArray()) {
                emit(c);
            }
        }

        @Override
        public void write(char[] buffer, int offset, int length) throws IOException {
            checkDeadline();
            for (int i = offset; i < offset + length; i++) {
                char c = buffer[i];
                if (c == '\r') {
                    afterCarriageReturn = true;
                    emit('\n');
                    continue;
                }
                if (c == '\n' && afterCarriageReturn) {
                    afterCarriageReturn = false;
                    continue;
                }
                afterCarriageReturn = false;
                if ((c < 0x20 && c != '\n' && c != '\t') || c == 0x7F || c == '﻿') {
                    continue;
                }
                if (!Character.isWhitespace(c)) {
                    hasText = true;
                }
                emit(c);
            }
        }

        private void emit(char c) {
            if (++count > maxChars) {
                throw new LmsMaterialReadException(Outcome.FILE_TOO_LARGE);
            }
            try {
                out.write(c);
            } catch (IOException localStorage) {
                // The output is the local cache file; keep it apart from unreadable input.
                throw new UncheckedIOException(localStorage);
            }
            last = c;
        }

        void checkDeadline() {
            if (System.nanoTime() - deadlineNanos > 0) {
                timedOut = true;
                throw new LmsMaterialReadException(Outcome.EXTRACTION_TIMEOUT);
            }
        }

        boolean timedOut() {
            return timedOut || System.nanoTime() - deadlineNanos > 0;
        }

        @Override
        public void flush() {
            try {
                out.flush();
            } catch (IOException localStorage) {
                throw new UncheckedIOException(localStorage);
            }
        }

        @Override
        public void close() throws IOException {
            out.close();
        }
    }
}
