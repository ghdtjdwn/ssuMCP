package com.ssuai.domain.lms.read;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.filter.FilterFactory;

/**
 * Writes small hostile PDFs byte by byte, so a bomb of hundreds of MiB decoded costs a few hundred
 * KiB on disk and almost no heap to build. Used by the regression tests and the constrained-heap
 * measurement in ADR 0103.
 */
final class HostilePdfs {

    private HostilePdfs() {
    }

    static final String HELVETICA = "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>";

    /** One page whose content stream shows {@code glyphs} glyphs. */
    static Path glyphBomb(Path target, int glyphs) throws IOException {
        int perOp = 1_000;
        byte[] op = ("(" + "A".repeat(perOp) + ") Tj\n").getBytes(StandardCharsets.US_ASCII);
        byte[] content = flate("BT /F1 1 Tf 10 10 Td\n", op, glyphs / perOp, "ET\n");
        return page(target, "/FlateDecode", content, "<< /Font << /F1 5 0 R >> >>", List.of(HELVETICA));
    }

    /** One page whose content stream holds one inline image of {@code mib} MiB of zeros. */
    static Path inlineImageBomb(Path target, int mib) throws IOException {
        byte[] content = flate("q BI /W 1 /H 1 /BPC 8 /CS /G ID ", new byte[1 << 20], mib, "\nEI Q\n");
        return page(target, "/FlateDecode", content, "<< >>", List.of());
    }

    /** A form XObject whose content inflates to {@code mib} MiB of spaces. */
    static Path formBomb(Path target, int mib) throws IOException {
        byte[] form = flate("", spaces(), mib, "");
        return page(target, null, ascii("/X0 Do"), "<< /XObject << /X0 5 0 R >> >>",
                List.of(stream("/Type /XObject /Subtype /Form /BBox [0 0 1 1] /Filter /FlateDecode", form)));
    }

    /** A TrueType font program that inflates to {@code mib} MiB. */
    static Path fontProgramBomb(Path target, int mib) throws IOException {
        byte[] program = flate("", new byte[1 << 20], mib, "");
        return page(target, null, ascii("BT /F1 12 Tf 10 10 Td (x) Tj ET"), "<< /Font << /F1 5 0 R >> >>",
                List.of("<< /Type /Font /Subtype /TrueType /BaseFont /Bomb /FirstChar 32 /LastChar 126 "
                                + "/FontDescriptor 6 0 R >>",
                        "<< /Type /FontDescriptor /FontName /Bomb /Flags 32 /FontBBox [0 0 1000 1000] "
                                + "/ItalicAngle 0 /Ascent 800 /Descent -200 /CapHeight 700 /StemV 80 "
                                + "/FontFile2 7 0 R >>",
                        stream("/Filter /FlateDecode", program)));
    }

    /** A 120-byte ToUnicode CMap whose bfrange expands to 16 million mappings in FontBox. */
    static Path cmapRangeBomb(Path target) throws IOException {
        byte[] cmap = ascii("/CIDInit /ProcSet findresource begin 12 dict begin begincmap "
                + "1 begincodespacerange <00000000> <FFFFFFFF> endcodespacerange "
                + "1 beginbfrange <00000000> <00FFFFFF> <0000> endbfrange endcmap end end");
        return page(target, null, ascii("BT /F1 12 Tf 10 10 Td (x) Tj ET"), "<< /Font << /F1 5 0 R >> >>",
                List.of("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /ToUnicode 6 0 R >>",
                        stream("", cmap)));
    }

    /** Content encoded as ASCII85 over Flate, inflating to {@code mib} MiB. */
    static Path filterChainBomb(Path target, int mib) throws IOException {
        byte[] deflated = flate("", spaces(), mib, "");
        ByteArrayOutputStream ascii85 = new ByteArrayOutputStream();
        FilterFactory.INSTANCE.getFilter(COSName.ASCII85_DECODE)
                .encode(new java.io.ByteArrayInputStream(deflated), ascii85, new COSDictionary(), 0);
        return page(target, "[/ASCII85Decode /FlateDecode]", ascii85.toByteArray(), "<< >>", List.of());
    }

    /**
     * LZW content of at least {@code mib} MiB of spaces: each code repeats the previous entry plus
     * one byte, so runs grow 1, 2, 3, ... until the table is full, then the table is cleared.
     */
    static Path lzwBomb(Path target, int mib) throws IOException {
        Bits bits = new Bits();
        long produced = 0;
        while (produced < (long) mib << 20) {
            bits.write(256, 9); // clear table
            bits.write(' ', 9);
            int size = 258;
            int run = 1;
            while (size < 4095) {
                bits.write(size, width(size));
                size++;
                produced += ++run;
            }
            bits.write(256, width(size));
        }
        bits.write(257, 9); // end of data
        return page(target, "/LZWDecode", bits.bytes(), "<< >>", List.of());
    }

    // PDFBox LZWFilter.calculateChunk with EarlyChange 1, after the entry for this code was added.
    private static int width(int tableSize) {
        return tableSize >= 2047 ? 12 : tableSize >= 1023 ? 11 : tableSize >= 511 ? 10 : 9;
    }

    private static final class Bits {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private long buffer;
        private int count;

        void write(int code, int width) {
            buffer = (buffer << width) | code;
            count += width;
            while (count >= 8) {
                out.write((int) (buffer >> (count - 8)) & 0xFF);
                count -= 8;
            }
        }

        byte[] bytes() {
            if (count > 0) {
                out.write((int) (buffer << (8 - count)) & 0xFF);
            }
            return out.toByteArray();
        }
    }

    /** A content stream that is one operand array of {@code mib} MiB (the stream limit is 2 MiB). */
    static Path operandArray(Path target, int mib) throws IOException {
        byte[] zeros = new byte[1 << 20];
        for (int i = 0; i < zeros.length; i += 2) {
            zeros[i] = '0';
            zeros[i + 1] = ' ';
        }
        byte[] content = flate("[", zeros, mib, "] pop BT /F1 12 Tf 10 10 Td (after) Tj ET");
        return page(target, "/FlateDecode", content, "<< /Font << /F1 5 0 R >> >>", List.of(HELVETICA));
    }

    /** A content stream whose predictor row would be allocated at 2 GB. */
    static Path predictorBomb(Path target) throws IOException {
        return page(target, "/FlateDecode /DecodeParms << /Predictor 12 /Columns 2000000000 >>",
                flate("BT ET", new byte[0], 0, ""), "<< >>", List.of());
    }

    /** A page whose content stream claims an image codec (would be decoded by ImageIO). */
    static Path imageCodecContent(Path target) throws IOException {
        return page(target, "/DCTDecode", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9},
                "<< >>", List.of());
    }

    /** A form XObject that draws itself. */
    static Path formCycle(Path target) throws IOException {
        return page(target, null, ascii("/X0 Do"), "<< /XObject << /X0 5 0 R >> >>",
                List.of(stream("/Type /XObject /Subtype /Form /BBox [0 0 1 1] "
                        + "/Resources << /XObject << /X0 5 0 R >> >>", ascii("/X0 Do"))));
    }

    /** A large Flate image XObject: never decoded by text extraction, so it must not be refused. */
    static Path largeImage(Path target, int mib) throws IOException {
        byte[] pixels = flate("", new byte[1 << 20], mib, "");
        return page(target, null, ascii("BT /F1 12 Tf 10 10 Td (caption) Tj ET /Im0 Do"),
                "<< /Font << /F1 5 0 R >> /XObject << /Im0 6 0 R >> >>",
                List.of(HELVETICA, stream("/Type /XObject /Subtype /Image /Width 8192 /Height " + (mib * 128)
                        + " /ColorSpace /DeviceGray /BitsPerComponent 8 /Filter /FlateDecode", pixels)));
    }

    /**
     * The catalog lives in an object stream that inflates to {@code mib} MiB; the file uses a
     * cross-reference stream. With {@code bombXref} the cross-reference stream itself is the bomb.
     */
    static Path objectStreamBomb(Path target, int mib, boolean bombXref) throws IOException {
        Writer pdf = new Writer();
        pdf.object(1, "<< /Type /Pages /Kids [2 0 R] /Count 1 >>");
        pdf.object(2, "<< /Type /Page /Parent 1 0 R /MediaBox [0 0 612 792] /Contents 3 0 R >>");
        pdf.stream(3, "", ascii("BT ET"));
        String catalog = "<< /Type /Catalog /Pages 1 0 R >>";
        String header = "5 0 ";
        byte[] objects = bombXref ? ascii(header + catalog)
                : flate(header + catalog, spaces(), mib, "");
        pdf.stream(4, "/Type /ObjStm /N 1 /First " + header.length()
                + (bombXref ? "" : " /Filter /FlateDecode"), objects);
        // cross-reference stream: W [1 4 2], objects 0..6
        ByteArrayOutputStream rows = new ByteArrayOutputStream();
        row(rows, 0, 0, 65535);
        for (int number = 1; number <= 4; number++) {
            row(rows, 1, pdf.offset(number), 0);
        }
        row(rows, 2, 4, 0);
        long xrefOffset = pdf.size();
        row(rows, 1, xrefOffset, 0);
        byte[] xref = bombXref ? flate("", rows.toByteArray(), 1, "", new byte[1 << 20], mib)
                : flate("", rows.toByteArray(), 1, "");
        pdf.stream(6, "/Type /XRef /Size 7 /W [1 4 2] /Root 5 0 R /Filter /FlateDecode", xref);
        pdf.trailer("startxref\n" + xrefOffset + "\n%%EOF\n");
        Files.write(target, pdf.bytes());
        return target;
    }

    /** One page whose {@code /Contents} array references one stream of {@code kib} KiB {@code times} times. */
    static Path repeatedContents(Path target, int times, int kib) throws IOException {
        byte[] content = flate("", new byte[1024], kib, "");
        Writer pdf = new Writer();
        pdf.object(1, "<< /Type /Catalog /Pages 2 0 R >>");
        pdf.object(2, "<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
        pdf.object(3, "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << >> /Contents ["
                + "4 0 R ".repeat(times) + "] >>");
        pdf.stream(4, "/Filter /FlateDecode", content);
        pdf.classicXref(5);
        Files.write(target, pdf.bytes());
        return target;
    }

    /** Forms nested {@code depth} deep, each drawing the next one {@code fanout} times (fanout^depth draws). */
    static Path formDag(Path target, int depth, int fanout) throws IOException {
        List<String> forms = new ArrayList<>();
        for (int level = 0; level < depth; level++) {
            int next = 7 + level;
            boolean last = level == depth - 1;
            StringBuilder names = new StringBuilder();
            StringBuilder draws = new StringBuilder();
            for (int i = 0; i < fanout && !last; i++) {
                names.append("/N").append(i).append(' ').append(next).append(" 0 R ");
                draws.append("/N").append(i).append(" Do ");
            }
            forms.add(stream("/Type /XObject /Subtype /Form /BBox [0 0 1 1] /Resources << /XObject << "
                    + names + ">> >>", ascii(last ? "0 0 m 1 1 l S" : draws.toString())));
        }
        List<String> extra = new ArrayList<>(List.of(HELVETICA));
        extra.addAll(forms);
        return page(target, null, ascii("/X Do"), "<< /Font << /F1 5 0 R >> /XObject << /X 6 0 R >> >>", extra);
    }

    /** A ToUnicode CMap of about 2 MiB repeating "beginbfrange" with no terminator. */
    static Path unterminatedCMap(Path target) throws IOException {
        String cmap = "beginbfrange ".repeat((2 * 1024 * 1024 - 1024) / 13);
        return page(target, null, ascii("BT /F1 12 Tf 10 10 Td (x) Tj ET"), "<< /Font << /F1 5 0 R >> >>",
                List.of("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /ToUnicode 6 0 R >>",
                        stream("", ascii(cmap))));
    }

    /** A legitimate dense vector plot: one page whose content stream is {@code mib} MiB of line segments. */
    static Path vectorPlot(Path target, int mib) throws IOException {
        StringBuilder plot = new StringBuilder("0.5 w 0 0 m\n");
        java.util.Random random = new java.util.Random(3);
        while (plot.length() < mib << 20) {
            plot.append(random.nextInt(600)).append('.').append(random.nextInt(100)).append(' ')
                    .append(random.nextInt(800)).append('.').append(random.nextInt(100)).append(" l\n");
        }
        plot.append("S\nBT /F1 12 Tf 10 10 Td (Figure 1) Tj ET\n");
        return page(target, "/FlateDecode", flate(plot.toString(), new byte[0], 0, ""),
                "<< /Font << /F1 5 0 R >> >>", List.of(HELVETICA));
    }

    /** {@code fonts} font dictionaries sharing one font program of {@code mib} MiB. */
    static Path sharedFontProgram(Path target, int fonts, int mib) throws IOException {
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < fonts; i++) {
            names.append("/F").append(i).append(" << /Type /Font /Subtype /TrueType /BaseFont /Shared")
                    .append(" /FontDescriptor 5 0 R >> ");
        }
        return page(target, null, ascii("BT /F0 12 Tf 10 10 Td (x) Tj ET"), "<< /Font << " + names + ">> >>",
                List.of("<< /Type /FontDescriptor /FontName /Shared /Flags 32 /FontBBox [0 0 1000 1000] "
                                + "/ItalicAngle 0 /Ascent 800 /Descent -200 /CapHeight 700 /StemV 80 /FontFile2 6 0 R >>",
                        stream("/Filter /FlateDecode", flate("", new byte[1 << 20], mib, ""))));
    }

    /** Moves the startxref pointer by {@code delta} bytes, the most common real-world defect. */
    static Path shiftStartxref(Path pdf, int delta) throws IOException {
        String text = new String(Files.readAllBytes(pdf), StandardCharsets.ISO_8859_1);
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("startxref\\n(\\d+)").matcher(text);
        if (!matcher.find()) {
            throw new IllegalStateException("no startxref");
        }
        long shifted = Long.parseLong(matcher.group(1)) + delta;
        Files.write(pdf, (text.substring(0, matcher.start(1)) + shifted + text.substring(matcher.end(1)))
                .getBytes(StandardCharsets.ISO_8859_1));
        return pdf;
    }

    private static void row(ByteArrayOutputStream rows, int type, long field2, int field3) {
        rows.write(type);
        for (int shift = 24; shift >= 0; shift -= 8) {
            rows.write((int) (field2 >> shift) & 0xFF);
        }
        rows.write(field3 >> 8);
        rows.write(field3 & 0xFF);
    }

    /** Catalog 1, pages 2, page 3, content 4, extra objects from 5. */
    static Path page(Path target, String contentFilter, byte[] content, String resources,
            List<String> extraObjects) throws IOException {
        Writer pdf = new Writer();
        pdf.object(1, "<< /Type /Catalog /Pages 2 0 R >>");
        pdf.object(2, "<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
        pdf.object(3, "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources " + resources
                + " /Contents 4 0 R >>");
        pdf.stream(4, contentFilter == null ? "" : "/Filter " + contentFilter, content);
        int number = 5;
        for (String extra : extraObjects) {
            if (extra.startsWith("stream:")) {
                int split = extra.indexOf('\n');
                pdf.stream(number++, extra.substring("stream:".length(), split),
                        extra.substring(split + 1).getBytes(StandardCharsets.ISO_8859_1));
            } else {
                pdf.object(number++, extra);
            }
        }
        pdf.classicXref(number);
        Files.write(target, pdf.bytes());
        return target;
    }

    private static String stream(String dictionary, byte[] data) {
        return "stream:" + dictionary + "\n" + new String(data, StandardCharsets.ISO_8859_1);
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static byte[] spaces() {
        byte[] chunk = new byte[1 << 20];
        java.util.Arrays.fill(chunk, (byte) ' ');
        return chunk;
    }

    private static byte[] flate(String prefix, byte[] chunk, int times, String suffix) throws IOException {
        return flate(prefix, chunk, times, suffix, new byte[0], 0);
    }

    private static byte[] flate(String prefix, byte[] chunk, int times, String suffix, byte[] tail, int tailTimes)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (DeflaterOutputStream deflater = new DeflaterOutputStream(out, new Deflater(9))) {
            deflater.write(ascii(prefix));
            for (int i = 0; i < times; i++) {
                deflater.write(chunk);
            }
            deflater.write(ascii(suffix));
            for (int i = 0; i < tailTimes; i++) {
                deflater.write(tail);
            }
        }
        return out.toByteArray();
    }

    private static final class Writer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private final List<Long> offsets = new ArrayList<>(List.of(0L));

        Writer() {
            write("%PDF-1.7\n%âãÏÓ\n");
        }

        void object(int number, String body) {
            mark(number);
            write(number + " 0 obj\n" + body + "\nendobj\n");
        }

        void stream(int number, String dictionary, byte[] data) {
            mark(number);
            write(number + " 0 obj\n<< " + dictionary + " /Length " + data.length + " >>\nstream\n");
            out.writeBytes(data);
            write("\nendstream\nendobj\n");
        }

        void classicXref(int size) {
            long xref = out.size();
            StringBuilder table = new StringBuilder("xref\n0 " + size + "\n0000000000 65535 f \n");
            for (int number = 1; number < size; number++) {
                table.append(String.format("%010d 00000 n \n", offsets.get(number)));
            }
            write(table + "trailer\n<< /Size " + size + " /Root 1 0 R >>\nstartxref\n" + xref + "\n%%EOF\n");
        }

        void trailer(String text) {
            write(text);
        }

        long offset(int number) {
            return offsets.get(number);
        }

        long size() {
            return out.size();
        }

        byte[] bytes() {
            return out.toByteArray();
        }

        private void mark(int number) {
            while (offsets.size() <= number) {
                offsets.add(0L);
            }
            offsets.set(number, (long) out.size());
        }

        private void write(String text) {
            out.writeBytes(text.getBytes(StandardCharsets.ISO_8859_1));
        }
    }
}
