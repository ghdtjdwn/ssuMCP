package com.ssuai.domain.lms.read;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Limits for {@code read_lms_material}. The defaults are the production limits (ADR 0103);
 * each is env-tunable so a measured upstream or heap change does not need a code change.
 */
@Component
@ConfigurationProperties(prefix = "ssuai.lms.read")
public class LmsMaterialReadProperties {

    /** Download cap. Far below the 200 MiB export cap because the file is parsed, not copied. */
    private long maxFileBytes = 25L * 1024 * 1024;
    /** PDF page cap, checked before any page is parsed. */
    private int maxPages = 300;
    /** Decoded size of one binary PDF stream PDFBox reads into heap (font program, CIDToGIDMap). */
    private long maxPdfStreamBytes = 32L * 1024 * 1024;
    /** Decoded size of one PDF stream PDFBox tokenises (page content, form, object or xref stream). */
    private long maxPdfContentStreamBytes = 16L * 1024 * 1024;
    /** Estimated heap one PDF page needs at once: parsed contents and forms, fonts (PdfGuard.PageBudget). */
    private long maxPdfPageHeapBytes = 160L * 1024 * 1024;
    /** Estimated heap of the file's object syntax (xref, dictionaries, object streams), whole file. */
    private long maxPdfObjectParseBytes = 64L * 1024 * 1024;
    /** Glyph positions PDFBox holds in heap for one page before it is written. */
    private int maxPdfPageGlyphs = 30_000;
    /** Operator kill switches (ADR 0103): false answers TEMPORARILY_DISABLED without any upstream call. */
    private boolean enabled = true;
    private boolean pdfEnabled = true;
    /** Extracted-text cap per document; also bounds one cache entry on disk. */
    private long maxTextChars = 1_000_000;
    /** Overall cap for one download body (the HTTP timeout covers headers only). */
    private Duration downloadTimeout = Duration.ofSeconds(120);
    /** A download body that delivers no bytes for this long is cut. */
    private Duration downloadIdleTimeout = Duration.ofSeconds(20);
    /** Wall-clock budget for extracting one document. */
    private Duration extractionTimeout = Duration.ofSeconds(15);
    /** Concurrent download+extract slots for the whole JVM. */
    private int maxConcurrentExtractions = 2;
    /** How long an extraction waits for the JVM-wide PDF slot before answering BUSY. */
    private Duration acquireTimeout = Duration.ofSeconds(5);
    /**
     * How long a request queues for its turn (the same owner's earlier reads, one at a time) and
     * then a download+extract slot before answering BUSY. Under the 60 s request timeout common
     * MCP clients use, so a burst of ~10 parallel reads from one client is served in turn.
     */
    private Duration queueTimeout = Duration.ofSeconds(45);
    private int defaultMaxChars = 12_000;
    private int minMaxChars = 1_000;
    private int maxMaxChars = 20_000;
    /** DOCX/PPTX/HWPX zip-bomb guards: entry count, bytes inflated per entry and in total. */
    private int maxZipEntries = 2_000;
    private long maxZipEntryBytes = 20L * 1024 * 1024;
    private long maxZipTotalBytes = 60L * 1024 * 1024;
    private String cacheDir = System.getProperty("java.io.tmpdir") + "/ssuai-lms-text";
    private Duration cacheTtl = Duration.ofMinutes(30);
    private int cacheMaxEntries = 100;
    private long cacheMaxBytes = 200L * 1024 * 1024;

    public long getMaxFileBytes() {
        return maxFileBytes;
    }

    public void setMaxFileBytes(long maxFileBytes) {
        this.maxFileBytes = maxFileBytes;
    }

    public int getMaxPages() {
        return maxPages;
    }

    public void setMaxPages(int maxPages) {
        this.maxPages = maxPages;
    }

    public long getMaxPdfStreamBytes() {
        return maxPdfStreamBytes;
    }

    public void setMaxPdfStreamBytes(long maxPdfStreamBytes) {
        this.maxPdfStreamBytes = maxPdfStreamBytes;
    }

    public long getMaxPdfContentStreamBytes() {
        return maxPdfContentStreamBytes;
    }

    public void setMaxPdfContentStreamBytes(long maxPdfContentStreamBytes) {
        this.maxPdfContentStreamBytes = maxPdfContentStreamBytes;
    }

    public long getMaxPdfObjectParseBytes() {
        return maxPdfObjectParseBytes;
    }

    public void setMaxPdfObjectParseBytes(long maxPdfObjectParseBytes) {
        this.maxPdfObjectParseBytes = maxPdfObjectParseBytes;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isPdfEnabled() {
        return pdfEnabled;
    }

    public void setPdfEnabled(boolean pdfEnabled) {
        this.pdfEnabled = pdfEnabled;
    }

    public long getMaxPdfPageHeapBytes() {
        return maxPdfPageHeapBytes;
    }

    public void setMaxPdfPageHeapBytes(long maxPdfPageHeapBytes) {
        this.maxPdfPageHeapBytes = maxPdfPageHeapBytes;
    }

    public int getMaxPdfPageGlyphs() {
        return maxPdfPageGlyphs;
    }

    public void setMaxPdfPageGlyphs(int maxPdfPageGlyphs) {
        this.maxPdfPageGlyphs = maxPdfPageGlyphs;
    }

    public long getMaxTextChars() {
        return maxTextChars;
    }

    public void setMaxTextChars(long maxTextChars) {
        this.maxTextChars = maxTextChars;
    }

    public Duration getDownloadTimeout() {
        return downloadTimeout;
    }

    public void setDownloadTimeout(Duration downloadTimeout) {
        this.downloadTimeout = downloadTimeout;
    }

    public Duration getDownloadIdleTimeout() {
        return downloadIdleTimeout;
    }

    public void setDownloadIdleTimeout(Duration downloadIdleTimeout) {
        this.downloadIdleTimeout = downloadIdleTimeout;
    }

    public Duration getExtractionTimeout() {
        return extractionTimeout;
    }

    public void setExtractionTimeout(Duration extractionTimeout) {
        this.extractionTimeout = extractionTimeout;
    }

    public int getMaxConcurrentExtractions() {
        return maxConcurrentExtractions;
    }

    public void setMaxConcurrentExtractions(int maxConcurrentExtractions) {
        this.maxConcurrentExtractions = maxConcurrentExtractions;
    }

    public Duration getAcquireTimeout() {
        return acquireTimeout;
    }

    public void setAcquireTimeout(Duration acquireTimeout) {
        this.acquireTimeout = acquireTimeout;
    }

    public Duration getQueueTimeout() {
        return queueTimeout;
    }

    public void setQueueTimeout(Duration queueTimeout) {
        this.queueTimeout = queueTimeout;
    }

    public int getDefaultMaxChars() {
        return defaultMaxChars;
    }

    public void setDefaultMaxChars(int defaultMaxChars) {
        this.defaultMaxChars = defaultMaxChars;
    }

    public int getMinMaxChars() {
        return minMaxChars;
    }

    public void setMinMaxChars(int minMaxChars) {
        this.minMaxChars = minMaxChars;
    }

    public int getMaxMaxChars() {
        return maxMaxChars;
    }

    public void setMaxMaxChars(int maxMaxChars) {
        this.maxMaxChars = maxMaxChars;
    }

    public int getMaxZipEntries() {
        return maxZipEntries;
    }

    public void setMaxZipEntries(int maxZipEntries) {
        this.maxZipEntries = maxZipEntries;
    }

    public long getMaxZipEntryBytes() {
        return maxZipEntryBytes;
    }

    public void setMaxZipEntryBytes(long maxZipEntryBytes) {
        this.maxZipEntryBytes = maxZipEntryBytes;
    }

    public long getMaxZipTotalBytes() {
        return maxZipTotalBytes;
    }

    public void setMaxZipTotalBytes(long maxZipTotalBytes) {
        this.maxZipTotalBytes = maxZipTotalBytes;
    }

    public String getCacheDir() {
        return cacheDir;
    }

    public void setCacheDir(String cacheDir) {
        this.cacheDir = cacheDir;
    }

    public Duration getCacheTtl() {
        return cacheTtl;
    }

    public void setCacheTtl(Duration cacheTtl) {
        this.cacheTtl = cacheTtl;
    }

    public int getCacheMaxEntries() {
        return cacheMaxEntries;
    }

    public void setCacheMaxEntries(int cacheMaxEntries) {
        this.cacheMaxEntries = cacheMaxEntries;
    }

    public long getCacheMaxBytes() {
        return cacheMaxBytes;
    }

    public void setCacheMaxBytes(long cacheMaxBytes) {
        this.cacheMaxBytes = cacheMaxBytes;
    }
}
