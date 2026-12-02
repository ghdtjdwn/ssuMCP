package com.ssuai.domain.lms.read;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSObject;
import org.apache.pdfbox.cos.COSObjectKey;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.filter.Filter;
import org.apache.pdfbox.filter.FilterFactory;
import org.apache.pdfbox.io.RandomAccessRead;
import org.apache.pdfbox.io.RandomAccessReadBufferedFile;
import org.apache.pdfbox.io.RandomAccessReadView;
import org.apache.pdfbox.io.RandomAccessStreamCache.StreamCacheCreateFunction;
import org.apache.pdfbox.pdfparser.PDFParser;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.ssuai.domain.lms.read.LmsMaterialReadException.Outcome;

/**
 * Keeps hostile PDFs from exhausting the heap or pinning a thread (ADR 0103). PDFBox uses heap in
 * three ways, each bounded here before it happens:
 *
 * <ol>
 *   <li><b>Decoding.</b> Every filtered stream PDFBox uses is decoded into an in-heap buffer
 *       ({@code Filter.decode}). So the decoded size of every stream it will decode is measured
 *       first, by streaming the same filters into a counter: cross-reference and object streams
 *       while the file is parsed ({@link GuardedParser}), and before the first page every stream
 *       text extraction decodes &mdash; page contents (each {@code /Contents} element, repeats
 *       included, since each gets its own buffer), form XObjects (cycles refused), and per font
 *       dictionary its font program, CMaps and CIDToGIDMap (each font dictionary decodes its own
 *       copy even when two share a stream). Image XObjects are skipped: the text stripper never
 *       decodes them. Only filters that decode as a stream are allowed on those streams (Flate,
 *       LZW, ASCII85, ASCIIHex, RunLength, in any chain); image codecs, Crypt and unknown filters
 *       there are refused rather than trusted, as is a predictor row too large to allocate.</li>
 *   <li><b>Parsing.</b> PDF syntax turns a few bytes into objects of tens of bytes. The parsed heap
 *       is estimated from the bytes themselves ({@link ParseCost}: every name, string, array or
 *       dictionary needs a delimiter byte, every number a digit) &mdash; for the object syntax of
 *       the whole file (read through {@link CountingSource}, plus decoded object and xref streams)
 *       and for the content streams one page parses.</li>
 *   <li><b>Interning.</b> PDFBox keeps every name and every operator word it ever parses in static
 *       maps; {@link #releaseInternedTokens()} empties them after each document.</li>
 * </ol>
 *
 * Every loop over the document's structure checks the deadline, and forms already walked on a page
 * are not walked again, so a small file cannot make the guard itself run unbounded. PDFBox's
 * lenient repair path decodes object streams on its own, unmeasured, so a file that needs repair
 * is only repaired when it has no object streams; otherwise it is refused as unreadable.
 */
final class PdfGuard {

    record Limits(
            long binaryStreamBytes,
            long contentStreamBytes,
            long pageHeapBytes,
            long objectParseBytes) {}

    private record Measured(long bytes, long parseCost) {}

    private static final Logger log = LoggerFactory.getLogger(PdfGuard.class);
    private static final Set<COSName> STREAMING_FILTERS = Set.of(
            COSName.FLATE_DECODE, COSName.FLATE_DECODE_ABBREVIATION,
            COSName.LZW_DECODE, COSName.LZW_DECODE_ABBREVIATION,
            COSName.ASCII85_DECODE, COSName.ASCII85_DECODE_ABBREVIATION,
            COSName.ASCII_HEX_DECODE, COSName.ASCII_HEX_DECODE_ABBREVIATION,
            COSName.RUN_LENGTH_DECODE, COSName.RUN_LENGTH_DECODE_ABBREVIATION);
    /** Predictor row buffers are allocated up front from DecodeParms. */
    private static final long MAX_PREDICTOR_ROW_BYTES = 1L << 20;
    /** FontBox expands each bfrange into one map entry per code. */
    private static final long MAX_CMAP_MAPPINGS = 1L << 18;
    private static final long MAX_CMAP_BYTES = 2L * 1024 * 1024;
    /** PDFBox stops processing nested forms at this depth. */
    private static final int MAX_FORM_DEPTH = 50;
    /** A Type0 font has one descendant; Type3 resources can nest fonts a little further. */
    private static final int MAX_FONT_DEPTH = 8;
    /** Each cross-reference stream row becomes one xref map entry (~90 bytes) from as few as 2 bytes. */
    private static final int XREF_ROW_COST = 48;
    /** FontBox heap per decoded font-program byte: a 23 MB TrueType measured 115 MiB peak alone. */
    private static final int FONT_PROGRAM_COST = 4;
    /** CMaps and CIDToGIDMap: the buffer plus the parsed map (mappings capped separately). */
    private static final int FONT_DATA_COST = 2;
    private static final Pattern CMAP_TOKEN = Pattern.compile("<([0-9A-Fa-f\\s]*)>|\\[|\\]");

    private final Limits limits;
    private final int maxPages;
    private final Path workDir;
    private final Runnable deadline;
    private final Map<COSStream, Measured> measured = new IdentityHashMap<>();
    private final Set<COSStream> checkedCMaps = Collections.newSetFromMap(new IdentityHashMap<>());
    private long objectParseCost;
    private long structureSteps;

    PdfGuard(Limits limits, int maxPages, Path workDir, Runnable deadline) {
        this.limits = limits;
        this.maxPages = maxPages;
        this.workDir = workDir;
        this.deadline = deadline;
    }

    /**
     * Parses strictly first. A file that only needs PDFBox's repair (for example a startxref off by
     * a few bytes, common in real files) is parsed again leniently, but only when it has no object
     * streams: the repair path decodes every "/ObjStm" it finds itself, which cannot be measured.
     */
    PDDocument load(Path file, StreamCacheCreateFunction streamCache, MaterialTextExtractor.Cancellation cancellation)
            throws IOException {
        try {
            return parse(file, streamCache, cancellation, false);
        } catch (InvalidPasswordException encrypted) {
            throw encrypted;
        } catch (IOException needsRepair) {
            if (containsObjectStreamMarker(file)) {
                throw new LmsMaterialReadException(Outcome.MATERIAL_UNREADABLE);
            }
            measured.clear();
            objectParseCost = 0;
            return parse(file, streamCache, cancellation, true);
        }
    }

    private PDDocument parse(Path file, StreamCacheCreateFunction streamCache,
            MaterialTextExtractor.Cancellation cancellation, boolean lenient) throws IOException {
        RandomAccessRead source = new RandomAccessReadBufferedFile(file.toFile());
        cancellation.onClose(source);
        try {
            GuardedParser parser = new GuardedParser(new CountingSource(source), streamCache);
            PDDocument document = parser.parse(lenient);
            parser.initialParse = false;
            return document;
        } catch (IOException | RuntimeException failed) {
            source.close();
            throw failed;
        }
    }

    /** The literal marker PDFBox's repair path searches for (BruteForceParser.OBJ_STREAM). */
    private boolean containsObjectStreamMarker(Path file) throws IOException {
        byte[] marker = "/ObjStm".getBytes(StandardCharsets.US_ASCII);
        try (InputStream input = new java.io.BufferedInputStream(Files.newInputStream(file))) {
            int matched = 0;
            long read = 0;
            for (int b; (b = input.read()) >= 0; ) {
                matched = b == marker[matched] ? matched + 1 : (b == marker[0] ? 1 : 0);
                if (matched == marker.length) {
                    return true;
                }
                if ((++read & 0xFFFF) == 0) {
                    deadline.run();
                }
            }
            return false;
        }
    }

    /**
     * PDFBox interns every name ({@code COSName}) and every operator word ({@code Operator}) in
     * static maps that are never trimmed, so a document full of distinct words would leak heap
     * permanently. Both hold value objects compared by content, so emptying them is safe; it runs
     * after each document while no other PDF is being parsed (PDF extraction is one at a time).
     */
    @SuppressWarnings("deprecation")
    static void releaseInternedTokens() {
        COSName.clearResources();
        try {
            Field operators = Operator.class.getDeclaredField("operators");
            operators.setAccessible(true);
            ((Map<?, ?>) operators.get(null)).clear();
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            log.warn("PDFBox operator cache could not be cleared: {}", unavailable.getClass().getSimpleName());
        }
    }

    /** Bounds what text extraction will decode and parse, page by page. */
    void checkTextPath(PDDocument document) throws IOException {
        int pages = 0;
        for (PDPage page : document.getPages()) {
            if (++pages > maxPages) {
                throw new LmsMaterialReadException(Outcome.FILE_TOO_LARGE);
            }
            deadline.run();
            PageBudget budget = new PageBudget();
            COSBase contents = page.getCOSObject().getDictionaryObject(COSName.CONTENTS);
            if (contents instanceof COSStream stream) {
                budget.content(stream);
            } else if (contents instanceof COSArray array) {
                // Every element is decoded into its own buffer, a repeated reference included.
                for (COSBase element : array) {
                    step();
                    if (resolve(element) instanceof COSStream stream) {
                        budget.content(stream);
                    }
                }
            }
            if (page.getResources() != null) {
                walkResources(page.getResources().getCOSObject(), budget, new ArrayDeque<>(), 0);
            }
        }
    }

    /**
     * Estimated heap one page needs at once: the parse cost of its content streams (which includes
     * their buffers), and per font dictionary its font program and font data at their measured
     * multiples of the decoded size.
     */
    private final class PageBudget {
        private final Set<COSStream> forms = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<COSDictionary> fonts = Collections.newSetFromMap(new IdentityHashMap<>());
        private long heap;

        void content(COSStream stream) throws IOException {
            add(measure(stream, limits.contentStreamBytes()).parseCost());
        }

        void fontProgram(COSStream stream) throws IOException {
            add(FONT_PROGRAM_COST * measure(stream, limits.binaryStreamBytes()).bytes());
        }

        void fontData(COSStream stream, long limit) throws IOException {
            add(FONT_DATA_COST * measure(stream, limit).bytes());
        }

        private void add(long cost) {
            heap += cost;
            if (heap > limits.pageHeapBytes()) {
                throw new LmsMaterialReadException(Outcome.FILE_TOO_LARGE);
            }
        }
    }

    private void walkResources(COSDictionary resources, PageBudget budget, Deque<COSStream> formPath, int fontDepth)
            throws IOException {
        COSDictionary xobjects = resources.getCOSDictionary(COSName.XOBJECT);
        if (xobjects != null) {
            for (COSName name : xobjects.keySet()) {
                step();
                if (!(xobjects.getDictionaryObject(name) instanceof COSStream xobject)
                        || COSName.IMAGE.equals(xobject.getCOSName(COSName.SUBTYPE))) {
                    continue; // images are skipped by the text stripper, never decoded
                }
                if (formPath.stream().anyMatch(open -> open == xobject)) {
                    throw new LmsMaterialReadException(Outcome.MATERIAL_UNREADABLE);
                }
                // Drawn again later on the page it is decoded again, but never twice at once
                // unless nested (bounded by the path); walk each form once per page.
                if (formPath.size() >= MAX_FORM_DEPTH || !budget.forms.add(xobject)) {
                    continue;
                }
                budget.content(xobject);
                COSDictionary formResources = xobject.getCOSDictionary(COSName.RESOURCES);
                if (formResources != null) {
                    formPath.push(xobject);
                    walkResources(formResources, budget, formPath, fontDepth);
                    formPath.pop();
                }
            }
        }
        COSDictionary fontDictionary = resources.getCOSDictionary(COSName.FONT);
        if (fontDictionary != null) {
            for (COSName name : fontDictionary.keySet()) {
                step();
                if (fontDictionary.getDictionaryObject(name) instanceof COSDictionary font) {
                    walkFont(font, budget, formPath, fontDepth);
                }
            }
        }
        COSDictionary graphicsStates = resources.getCOSDictionary(COSName.EXT_G_STATE);
        if (graphicsStates != null) {
            for (COSName name : graphicsStates.keySet()) {
                step();
                if (graphicsStates.getDictionaryObject(name) instanceof COSDictionary state
                        && state.getDictionaryObject(COSName.FONT) instanceof COSArray fontArray
                        && fontArray.size() > 0
                        && fontArray.getObject(0) instanceof COSDictionary font) {
                    walkFont(font, budget, formPath, fontDepth);
                }
            }
        }
    }

    /** Each font dictionary becomes its own PDFont, which decodes its own copy of every stream. */
    private void walkFont(COSDictionary font, PageBudget budget, Deque<COSStream> formPath, int depth)
            throws IOException {
        if (!budget.fonts.add(font)) {
            return;
        }
        if (depth > MAX_FONT_DEPTH) {
            throw new LmsMaterialReadException(Outcome.MATERIAL_UNREADABLE);
        }
        step();
        for (COSName cmapKey : List.of(COSName.TO_UNICODE, COSName.ENCODING)) {
            if (font.getDictionaryObject(cmapKey) instanceof COSStream cmap) {
                checkCMap(cmap);
                budget.fontData(cmap, MAX_CMAP_BYTES);
            }
        }
        if (font.getDictionaryObject(COSName.FONT_DESC) instanceof COSDictionary descriptor) {
            for (COSName fileKey : List.of(COSName.FONT_FILE, COSName.FONT_FILE2, COSName.FONT_FILE3)) {
                if (descriptor.getDictionaryObject(fileKey) instanceof COSStream program) {
                    budget.fontProgram(program);
                }
            }
        }
        if (font.getDictionaryObject(COSName.CID_TO_GID_MAP) instanceof COSStream map) {
            budget.fontData(map, limits.binaryStreamBytes());
        }
        if (font.getDictionaryObject(COSName.DESCENDANT_FONTS) instanceof COSArray descendants) {
            for (COSBase descendant : descendants) {
                step();
                if (resolve(descendant) instanceof COSDictionary descendantFont) {
                    walkFont(descendantFont, budget, formPath, depth + 1);
                }
            }
        }
        // Type3: char procs are not run by the text stripper; bounded anyway as content streams.
        if (font.getDictionaryObject(COSName.CHAR_PROCS) instanceof COSDictionary charProcs) {
            for (COSName glyph : charProcs.keySet()) {
                step();
                if (charProcs.getDictionaryObject(glyph) instanceof COSStream charProc) {
                    budget.content(charProc);
                }
            }
        }
        if (font.getDictionaryObject(COSName.RESOURCES) instanceof COSDictionary type3Resources) {
            walkResources(type3Resources, budget, formPath, depth + 1);
        }
    }

    private void step() {
        if ((++structureSteps & 0xFF) == 0) {
            deadline.run();
        }
    }

    private static COSBase resolve(COSBase base) {
        return base instanceof COSObject object ? object.getObject() : base;
    }

    /**
     * Refuses a CMap whose bfranges would expand into more mappings than FontBox can hold. A
     * linear scan (no backtracking regex), checked once per stream.
     */
    private void checkCMap(COSStream cmap) throws IOException {
        if (!checkedCMaps.add(cmap)) {
            return;
        }
        measure(cmap, MAX_CMAP_BYTES);
        String text;
        try (InputStream input = cmap.createInputStream()) {
            text = new String(input.readNBytes((int) MAX_CMAP_BYTES), StandardCharsets.ISO_8859_1);
        }
        long mappings = 0;
        int from = 0;
        while (true) {
            int begin = text.indexOf("beginbfrange", from);
            if (begin < 0) {
                return;
            }
            int bodyStart = begin + "beginbfrange".length();
            int stop = text.indexOf("endbfrange", bodyStart);
            int bodyEnd = stop < 0 ? text.length() : stop;
            from = bodyEnd;
            deadline.run();
            List<String> tokens = new ArrayList<>();
            Matcher token = CMAP_TOKEN.matcher(text).region(bodyStart, bodyEnd);
            while (token.find()) {
                tokens.add(token.group(1) == null ? token.group() : token.group(1).replaceAll("\\s", ""));
            }
            int i = 0;
            while (i + 2 < tokens.size()) {
                if (isBracket(tokens.get(i)) || isBracket(tokens.get(i + 1))) {
                    i++;
                    continue;
                }
                long start = hexValue(tokens.get(i));
                long end = hexValue(tokens.get(i + 1));
                if ("[".equals(tokens.get(i + 2))) {
                    int close = i + 3;
                    while (close < tokens.size() && !"]".equals(tokens.get(close))) {
                        close++;
                    }
                    i = close + 1;
                } else {
                    mappings += Math.max(0, end - start + 1);
                    i += 3;
                }
                if (mappings > MAX_CMAP_MAPPINGS) {
                    throw new LmsMaterialReadException(Outcome.FILE_TOO_LARGE);
                }
            }
        }
    }

    private static boolean isBracket(String token) {
        return "[".equals(token) || "]".equals(token);
    }

    private static long hexValue(String hex) {
        if (hex.length() > 8) {
            throw new LmsMaterialReadException(Outcome.MATERIAL_UNREADABLE);
        }
        return hex.isEmpty() ? 0 : Long.parseLong(hex, 16);
    }

    /** Decoded size and parse cost, refused above {@code limit}; measured once per stream. */
    private Measured measure(COSStream stream, long limit) throws IOException {
        Measured known = measured.get(stream);
        if (known == null) {
            known = decode(stream, limit);
            measured.put(stream, known);
        }
        if (known.bytes() > limit) {
            throw new LmsMaterialReadException(Outcome.FILE_TOO_LARGE);
        }
        return known;
    }

    private void countObjectParse(long cost) {
        long before = objectParseCost;
        objectParseCost += cost;
        if (objectParseCost > limits.objectParseBytes()) {
            throw new LmsMaterialReadException(Outcome.FILE_TOO_LARGE);
        }
        if (before >> 16 != objectParseCost >> 16) {
            deadline.run();
        }
    }

    /** Decoded through PDFBox's own filters, streamed into a counter (temp files between stages). */
    private Measured decode(COSStream stream, long limit) throws IOException {
        List<Filter> filters = filters(stream);
        for (int i = 0; i < filters.size(); i++) {
            checkPredictor(decodeParams(stream, i));
        }
        InputStream input = stream.createRawInputStream();
        Path stage = null;
        try {
            if (filters.isEmpty()) {
                Counter counter = new Counter(OutputStream.nullOutputStream(), limit);
                input.transferTo(counter);
                return counter.result();
            }
            for (int i = 0; ; i++) {
                boolean last = i == filters.size() - 1;
                Path next = last ? null : Files.createTempFile(workDir, "work-", ".tmp");
                Counter counter = new Counter(last ? OutputStream.nullOutputStream() : Files.newOutputStream(next),
                        limit);
                try (counter) {
                    filters.get(i).decode(input, counter, stream, i);
                } catch (LmsMaterialReadException refusal) {
                    deleteQuietly(next);
                    throw refusal;
                } catch (IOException corrupt) {
                    // PDFBox stops at the same point; what decoded so far is what it would buffer.
                }
                input.close();
                deleteQuietly(stage);
                if (last) {
                    return counter.result();
                }
                stage = next;
                input = Files.newInputStream(next);
            }
        } finally {
            input.close();
            deleteQuietly(stage);
        }
    }

    /** The filter chain as PDFBox builds it (duplicates removed), allowing only streaming filters. */
    private static List<Filter> filters(COSStream stream) throws IOException {
        COSBase value = stream.getFilters();
        List<COSBase> names = new ArrayList<>();
        if (value instanceof COSArray array) {
            for (int i = 0; i < array.size(); i++) {
                names.add(array.get(i)); // not dereferenced, as in PDFBox
            }
        } else if (value != null) {
            names.add(value);
        }
        Set<Filter> chain = new LinkedHashSet<>();
        for (COSBase name : names) {
            if (!(name instanceof COSName filterName) || !STREAMING_FILTERS.contains(filterName)) {
                throw new LmsMaterialReadException(Outcome.MATERIAL_UNREADABLE);
            }
            chain.add(FilterFactory.INSTANCE.getFilter(filterName));
        }
        return new ArrayList<>(chain);
    }

    private static COSDictionary decodeParams(COSStream stream, int index) {
        COSBase params = stream.getDictionaryObject(COSName.DECODE_PARMS, COSName.DP);
        if (params instanceof COSDictionary dictionary) {
            return dictionary;
        }
        if (params instanceof COSArray array && index < array.size()
                && array.getObject(index) instanceof COSDictionary dictionary) {
            return dictionary;
        }
        return null;
    }

    private static void checkPredictor(COSDictionary params) {
        if (params == null || params.getInt(COSName.PREDICTOR, 1) <= 1) {
            return;
        }
        long colors = Math.min(params.getInt(COSName.COLORS, 1), 32);
        long bits = params.getInt(COSName.BITS_PER_COMPONENT, 8);
        long columns = params.getInt(COSName.COLUMNS, 1);
        long row = (columns * colors * bits + 7) / 8;
        if (colors < 0 || bits < 0 || columns < 0 || row > MAX_PREDICTOR_ROW_BYTES) {
            throw new LmsMaterialReadException(Outcome.MATERIAL_UNREADABLE);
        }
    }

    private static void deleteQuietly(Path path) {
        if (path != null) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException ignored) {
                // The cache directory is wiped on the next start-up.
            }
        }
    }

    /**
     * Upper bound of the heap PDFBox builds when it tokenises these bytes: the bytes themselves
     * (twice: stream buffer and string/inline-image copies), every token that becomes an object
     * of its own (a name, string, array or dictionary starts with one of {@code / ( [ <}) at the
     * measured cost of an interned name, and every number at the cost of a boxed number. Delimiters
     * inside strings are counted too, which only overestimates.
     */
    static final class ParseCost {
        static final int OBJECT_COST = 192;
        static final int NUMBER_COST = 48;
        private long cost;
        private boolean separated = true;

        void add(byte[] bytes, int offset, int length) {
            long objects = 0;
            long numbers = 0;
            boolean previous = separated;
            for (int i = offset; i < offset + length; i++) {
                int b = bytes[i] & 0xFF;
                switch (b) {
                    case '/', '(', '[', '<' -> objects++;
                    default -> {
                        if (previous && (b >= '0' && b <= '9' || b == '.' || b == '-' || b == '+')) {
                            numbers++;
                        }
                    }
                }
                previous = b <= ' ' || b == '/' || b == '(' || b == ')' || b == '[' || b == ']'
                        || b == '<' || b == '>' || b == '{' || b == '}' || b == '%';
            }
            separated = previous;
            cost += 2L * length + OBJECT_COST * objects + NUMBER_COST * numbers;
        }

        long cost() {
            return cost;
        }
    }

    private final class Counter extends OutputStream {
        private final OutputStream out;
        private final long limit;
        private final ParseCost parse = new ParseCost();
        private long count;

        Counter(OutputStream out, long limit) {
            this.out = out;
            this.limit = limit;
        }

        Measured result() {
            return new Measured(count, parse.cost());
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            long before = count;
            count += length;
            if (count > limit) {
                throw new LmsMaterialReadException(Outcome.FILE_TOO_LARGE);
            }
            parse.add(bytes, offset, length);
            if (before >> 16 != count >> 16) {
                deadline.run();
            }
            out.write(bytes, offset, length);
        }

        @Override
        public void close() throws IOException {
            out.close();
        }
    }

    /**
     * The file as the parser sees it: every byte the parser itself reads is object syntax it
     * tokenises (cross-reference tables, trailers, dictionaries, arrays, strings). Stream data is
     * reached through views of the underlying file and is not counted here.
     */
    private final class CountingSource implements RandomAccessRead {
        private final RandomAccessRead file;
        private final ParseCost parse = new ParseCost();
        private final byte[] single = new byte[1];

        CountingSource(RandomAccessRead file) {
            this.file = file;
        }

        @Override
        public int read() throws IOException {
            int value = file.read();
            if (value >= 0) {
                single[0] = (byte) value;
                count(single, 0, 1);
            }
            return value;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            int count = file.read(bytes, offset, length);
            if (count > 0) {
                count(bytes, offset, count);
            }
            return count;
        }

        private void count(byte[] bytes, int offset, int length) {
            long before = parse.cost();
            parse.add(bytes, offset, length);
            countObjectParse(parse.cost() - before);
        }

        @Override
        public int peek() throws IOException {
            return file.peek();
        }

        @Override
        public void rewind(int bytes) throws IOException {
            file.rewind(bytes);
        }

        @Override
        public void skip(int length) throws IOException {
            file.skip(length);
        }

        @Override
        public int available() throws IOException {
            return file.available();
        }

        @Override
        public long getPosition() throws IOException {
            return file.getPosition();
        }

        @Override
        public void seek(long position) throws IOException {
            file.seek(position);
        }

        @Override
        public long length() throws IOException {
            return file.length();
        }

        @Override
        public boolean isClosed() {
            return file.isClosed();
        }

        @Override
        public boolean isEOF() throws IOException {
            return file.isEOF();
        }

        @Override
        public RandomAccessReadView createView(long startPosition, long streamLength) throws IOException {
            return file.createView(startPosition, streamLength);
        }

        @Override
        public void close() throws IOException {
            file.close();
        }
    }

    /** Bounds what PDFBox tokenises and decodes while it parses the file structure. */
    private final class GuardedParser extends PDFParser {
        private boolean initialParse = true;
        private final Set<Long> measuredObjectStreams = new java.util.HashSet<>();

        GuardedParser(RandomAccessRead source, StreamCacheCreateFunction streamCache) throws IOException {
            super(source, "", null, null, streamCache);
        }

        @Override
        protected COSStream parseCOSStream(COSDictionary dictionary) throws IOException {
            COSStream stream = super.parseCOSStream(dictionary);
            // Cross-reference streams are decoded right after this, and they are never encrypted.
            // Other streams of an encrypted file are measured after decryption instead.
            if (initialParse && securityHandler == null) {
                countObjectParse(XREF_ROW_COST * measure(stream, limits.contentStreamBytes()).bytes());
            }
            return stream;
        }

        @Override
        protected COSBase parseObjectStreamObject(long objectStreamNumber, COSObjectKey key) throws IOException {
            if (measuredObjectStreams.add(objectStreamNumber)
                    && document.getObjectFromPool(getObjectKey(objectStreamNumber, 0)).getObject()
                            instanceof COSStream objectStream) {
                // Decrypted already; PDFObjectStreamParser decodes and tokenises it next.
                countObjectParse(measure(objectStream, limits.contentStreamBytes()).parseCost());
            }
            return super.parseObjectStreamObject(objectStreamNumber, key);
        }
    }
}
