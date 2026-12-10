package com.ssuai.domain.lms.read;

import java.io.BufferedWriter;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.ssuai.domain.auth.lms.LmsCookies;
import com.ssuai.domain.auth.lms.LmsSessionStore;
import com.ssuai.domain.lms.connector.LmsMaterialsConnector;
import com.ssuai.domain.lms.dto.ContentDownloadInfo;
import com.ssuai.domain.lms.dto.LmsCourse;
import com.ssuai.domain.lms.dto.LmsMaterial;
import com.ssuai.domain.lms.dto.LmsMaterialTextResponse;
import com.ssuai.domain.lms.dto.LmsTermSelection;
import com.ssuai.domain.lms.read.LmsMaterialReadException.Outcome;
import com.ssuai.domain.lms.read.LmsTextDiskCache.CachedMaterial;
import com.ssuai.domain.lms.read.LmsTextDiskCache.CachedPage;
import com.ssuai.domain.lms.service.LmsAssignmentsService;
import com.ssuai.domain.lms.service.LmsListingService;
import com.ssuai.domain.lms.service.LmsTermResolver;
import com.ssuai.domain.lms.util.BoundedOutputStream;
import com.ssuai.domain.lms.util.MaterialFileFilter;
import com.ssuai.global.exception.ConnectorException;
import com.ssuai.global.exception.ConnectorParseException;
import com.ssuai.global.exception.LmsApiException;
import com.ssuai.global.exception.LmsSessionExpiredException;
import com.ssuai.global.exception.UnauthorizedException;

/**
 * Reads one LMS course material as paged text for the caller's own study (ADR 0103).
 *
 * <p>Only a content id found in the caller's own LMS module listing is downloaded, so the server
 * never proxies arbitrary Commons content. Lecture video/audio is refused exactly as export
 * refuses it ({@link MaterialFileFilter}). Download and extraction run in a fixed number of
 * slots, are bounded in bytes, pages, characters and wall time, and stream through temp files
 * that are deleted on every path. The extracted text is cached per owner on disk so later pages
 * neither re-download nor re-parse. Text is never logged or used as a metric label.
 */
@Service
public class LmsMaterialReadService {

    private static final Logger log = LoggerFactory.getLogger(LmsMaterialReadService.class);
    private static final String NOT_OPEN_CONTENT_ID = "not_open";
    /** Serialized (JSON-escaped) text budget, leaving room for metadata under a 24,000-char response. */
    static final int SERIALIZED_TEXT_BUDGET = TextPaging.SERIALIZED_TEXT_BUDGET;
    private static final Set<String> TRACKED_UNSUPPORTED = Set.of("hwp", "doc", "ppt", "xls", "xlsx", "zip");

    private final LmsMaterialsConnector connector;
    private final LmsSessionStore sessionStore;
    private final LmsAssignmentsService assignmentsService;
    private final LmsListingService listing;
    private final LmsMaterialReadProperties properties;
    private final LmsTextDiskCache cache;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;
    private final MaterialTextExtractor extractor;
    private final Semaphore slots;
    /**
     * One download or extraction at a time per owner. A second read from the same owner queues
     * for its turn (LLM clients issue several reads in parallel) instead of being refused.
     * Guarded by itself; an entry lives only while someone holds or waits for it.
     */
    private final Map<String, OwnerTurn> ownerTurns = new HashMap<>();
    private final ExecutorService executor;
    private final ExecutorService downloads;

    public LmsMaterialReadService(
            LmsMaterialsConnector connector,
            LmsSessionStore sessionStore,
            LmsAssignmentsService assignmentsService,
            LmsListingService listing,
            LmsMaterialReadProperties properties,
            LmsTextDiskCache cache,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry) {
        this.connector = connector;
        this.sessionStore = sessionStore;
        this.assignmentsService = assignmentsService;
        this.listing = listing;
        this.properties = properties;
        this.cache = cache;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
        this.extractor = new MaterialTextExtractor(properties);
        this.slots = new Semaphore(properties.getMaxConcurrentExtractions(), true);
        this.executor = Executors.newFixedThreadPool(properties.getMaxConcurrentExtractions(), runnable -> {
            Thread thread = new Thread(runnable, "lms-material-read");
            thread.setDaemon(true);
            return thread;
        });
        // Bounded by the slots: a download only runs while its request holds one.
        this.downloads = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "lms-material-download");
            thread.setDaemon(true);
            return thread;
        });
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
        downloads.shutdownNow();
    }

    public LmsMaterialTextResponse read(
            String ownerKey, String contentId, Long courseId, Long termId, String cursor, Integer maxChars) {
        if (ownerKey == null || ownerKey.isBlank()) {
            throw new UnauthorizedException();
        }
        if (!properties.isEnabled()) {
            throw new LmsMaterialReadException(Outcome.TEMPORARILY_DISABLED);
        }
        int limit = maxChars(maxChars);
        long offset = decodeCursor(cursor);

        Optional<CachedPage> page = cache.read(ownerKey, contentId, offset, limit);
        if (page.isEmpty()) {
            load(ownerKey, contentId, courseId, termId);
            page = cache.read(ownerKey, contentId, offset, limit);
        }
        return toResponse(page.orElseThrow(() -> new LmsMaterialReadException(Outcome.MATERIAL_UNREADABLE)),
                offset);
    }

    private void load(String owner, String contentId, Long courseId, Long termId) {
        String format = "other";
        try {
            LmsMaterial material = findOwnMaterial(owner, contentId, courseId, termId)
                    .orElseThrow(() -> new LmsMaterialReadException(Outcome.MATERIAL_NOT_AVAILABLE));
            String extension = MaterialFileFilter.extensionOf(material.fileName());
            if (MaterialTextExtractor.READABLE.contains(extension) || TRACKED_UNSUPPORTED.contains(extension)) {
                format = extension;
            }
            if (!MaterialFileFilter.isIncluded(material) || !MaterialTextExtractor.READABLE.contains(extension)) {
                throw new LmsMaterialReadException(Outcome.UNSUPPORTED_FORMAT);
            }
            if ("pdf".equals(extension) && !properties.isPdfEnabled()) {
                throw new LmsMaterialReadException(Outcome.TEMPORARILY_DISABLED);
            }
            downloadAndExtract(owner, material, extension);
            count(format, "ok");
        } catch (LmsMaterialReadException refusal) {
            count(format, refusal.outcome().name().toLowerCase());
            log.debug("read_lms_material refused outcome={} format={}", refusal.outcome(), format);
            throw refusal;
        } catch (LmsSessionExpiredException expired) {
            count(format, "auth_required");
            throw expired;
        } catch (LmsApiException | ConnectorException upstream) {
            count(format, "upstream_error");
            throw upstream;
        } catch (IllegalArgumentException invalid) {
            count(format, "invalid_argument");
            throw invalid;
        } catch (RuntimeException unexpected) {
            count(format, "error");
            throw unexpected;
        }
    }

    /** Ownership check: the id must be in the caller's own module listing (no size enrichment). */
    private Optional<LmsMaterial> findOwnMaterial(String owner, String contentId, Long courseId, Long termId) {
        if (NOT_OPEN_CONTENT_ID.equals(contentId)) {
            return Optional.empty();
        }
        LmsTermSelection selection = LmsTermResolver.select(assignmentsService.fetchTerms(owner), termId);
        return sessionStore.withSession(owner, session -> {
            for (LmsCourse course : listing.courses(owner, session, selection.selectedTermId()).value()) {
                if (courseId != null && course.id() != courseId) {
                    continue;
                }
                for (LmsMaterial material : listing.materialsForLookup(owner, session, course)) {
                    if (contentId.equals(material.contentId())) {
                        return Optional.of(material);
                    }
                }
            }
            return Optional.<LmsMaterial>empty();
        });
    }

    private void downloadAndExtract(String owner, LmsMaterial material, String format) {
        long queueDeadline = System.nanoTime() + properties.getQueueTimeout().toNanos();
        OwnerTurn turn = joinTurn(owner);
        if (turn == null) {
            throw new LmsMaterialReadException(Outcome.BUSY);
        }
        boolean ownTurn = false;
        try {
            ownTurn = tryAcquire(turn.semaphore, queueDeadline);
            if (!ownTurn) {
                throw new LmsMaterialReadException(Outcome.BUSY);
            }
            // A repeat of the same read queued behind the first one: that one has filled the cache.
            if (cache.read(owner, material.contentId(), 0, 1).isPresent()) {
                turn.semaphore.release();
                leaveTurn(owner, turn);
                return;
            }
            if (!tryAcquire(slots, queueDeadline)) {
                throw new LmsMaterialReadException(Outcome.BUSY);
            }
        } catch (LmsMaterialReadException busy) {
            if (ownTurn) {
                turn.semaphore.release();
            }
            leaveTurn(owner, turn);
            throw busy;
        }
        boolean handedOff = false;
        // The turn ends when both the extraction thread and this one (after cache.put) are done, so a
        // repeat of this read queued behind it finds the cache filled.
        AtomicInteger turnHolders = new AtomicInteger(2);
        Runnable endTurn = () -> {
            if (turnHolders.decrementAndGet() == 0) {
                releaseTurn(owner);
            }
        };
        Path source = null;
        Path text = null;
        try {
            source = cache.newWorkFile();
            download(owner, material.contentId(), source);
            if (isDownloadRefusalPage(source)) {
                throw new LmsMaterialReadException(Outcome.MATERIAL_NOT_AVAILABLE);
            }
            text = cache.newWorkFile();
            Cancellation cancellation = new Cancellation();
            Path taskSource = source;
            Path taskText = text;
            long deadline = System.nanoTime() + properties.getExtractionTimeout().toNanos();
            Future<MaterialTextExtractor.Extraction> future = executor.submit(
                    () -> extractOwningSlot(endTurn, format, taskSource, taskText, deadline, cancellation));
            handedOff = true;
            MaterialTextExtractor.Extraction extraction = await(future, cancellation, System.nanoTime());
            if (!extraction.hasText()) {
                Files.write(text, new byte[0]);
            }
            cache.put(owner, new CachedMaterial(
                    material.contentId(), material.courseId(), material.courseName(), material.weekTitle(),
                    material.title(), material.fileName(), format,
                    extraction.hasText() ? extraction.pageUnit() : null,
                    extraction.hasText() ? extraction.pageStarts() : List.of(),
                    extraction.hasText() ? extraction.totalChars() : 0,
                    extraction.hasText()), text);
        } catch (IOException localStorage) {
            // Work and cache files are local disk: a failure there is ours and may clear up.
            throw new LmsMaterialReadException(Outcome.TEMPORARY_FAILURE);
        } finally {
            if (!handedOff) {
                slots.release();
                releaseTurn(owner);
                deleteQuietly(source);
            } else {
                endTurn.run();
            }
            deleteQuietly(text);
        }
    }

    /** Commons' "cannot download" script page, in case it ever arrives without text/html. */
    private static boolean isDownloadRefusalPage(Path file) throws IOException {
        if (Files.size(file) > 1024) {
            return false;
        }
        String head = new String(Files.readAllBytes(file), StandardCharsets.UTF_8).strip().toLowerCase(Locale.ROOT);
        return head.startsWith("<script") && head.contains("alert(");
    }

    /** Fair wait until {@code deadline} (System.nanoTime); false when the time is up. */
    private static boolean tryAcquire(Semaphore semaphore, long deadline) {
        try {
            return semaphore.tryAcquire(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    // Above an LLM client's usual parallel burst (~10); each waiter holds a servlet thread.
    static final int MAX_QUEUED_PER_OWNER = 16;

    private static final class OwnerTurn {
        private final Semaphore semaphore = new Semaphore(1, true);
        /** Requests holding or waiting for this turn. */
        private int users;
    }

    /** Null when the owner already has {@link #MAX_QUEUED_PER_OWNER} reads holding or waiting. */
    private OwnerTurn joinTurn(String owner) {
        synchronized (ownerTurns) {
            OwnerTurn turn = ownerTurns.computeIfAbsent(owner, ignored -> new OwnerTurn());
            if (turn.users >= MAX_QUEUED_PER_OWNER) {
                return null;
            }
            turn.users++;
            return turn;
        }
    }

    private void leaveTurn(String owner, OwnerTurn turn) {
        synchronized (ownerTurns) {
            if (--turn.users == 0) {
                ownerTurns.remove(owner);
            }
        }
    }

    /** Ends the owner's turn held by a finished download or extraction. */
    private void releaseTurn(String owner) {
        OwnerTurn turn;
        synchronized (ownerTurns) {
            turn = ownerTurns.get(owner);
        }
        turn.semaphore.release();
        leaveTurn(owner, turn);
    }

    private void download(String owner, String contentId, Path target) throws IOException {
        LmsCookies cookies = sessionStore.cookies(owner).orElseThrow(LmsSessionExpiredException::new);
        try {
            ContentDownloadInfo download = connector.resolveDownload(cookies, contentId)
                    .orElseThrow(() -> new LmsMaterialReadException(Outcome.MATERIAL_NOT_AVAILABLE));
            try (OutputStream output = new BoundedOutputStream(
                    Files.newOutputStream(target), properties.getMaxFileBytes(),
                    () -> new LmsMaterialReadException(Outcome.FILE_TOO_LARGE))) {
                transferWithin(cookies, download.absoluteDownloadUrl(), output);
            }
            meterRegistry.summary("lms.material.read.bytes").record(Files.size(target));
        } catch (ConnectorParseException notAFile) {
            // Commons answers an unopened or withdrawn item with a small HTML alert page.
            throw new LmsMaterialReadException(Outcome.MATERIAL_NOT_AVAILABLE);
        } catch (LmsApiException protocol) {
            if (protocol.getStatusCode() == 404 || protocol.getStatusCode() == 410) {
                throw new LmsMaterialReadException(Outcome.MATERIAL_NOT_AVAILABLE);
            }
            throw protocol;
        }
    }

    /**
     * The HTTP timeout covers only the response headers; a body that stalls would hold the slot
     * forever. The transfer therefore runs on its own thread and is interrupted when no bytes
     * arrive for the idle timeout or the overall cap passes, which unblocks the JDK HTTP client's
     * body read and closes the connection. A slow but steady download is not cut early.
     */
    private void transferWithin(LmsCookies cookies, String url, OutputStream output) {
        long start = System.nanoTime();
        AtomicLong lastProgress = new AtomicLong(start);
        OutputStream progress = new FilterOutputStream(output) {
            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
                out.write(bytes, offset, length);
                lastProgress.set(System.nanoTime());
            }
        };
        Future<?> transfer = downloads.submit(() -> {
            connector.download(cookies, url, progress);
            return null;
        });
        long overall = properties.getDownloadTimeout().toNanos();
        long idle = properties.getDownloadIdleTimeout().toNanos();
        try {
            while (true) {
                long now = System.nanoTime();
                long remaining = Math.min(start + overall, lastProgress.get() + idle) - now;
                if (remaining <= 0) {
                    transfer.cancel(true);
                    throw new LmsMaterialReadException(Outcome.UPSTREAM_UNAVAILABLE);
                }
                try {
                    transfer.get(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(250)), TimeUnit.NANOSECONDS);
                    return;
                } catch (TimeoutException stillTransferring) {
                    // re-evaluate the idle and overall deadlines
                }
            }
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw new LmsMaterialReadException(Outcome.UPSTREAM_UNAVAILABLE);
        } catch (InterruptedException interrupted) {
            transfer.cancel(true);
            Thread.currentThread().interrupt();
            throw new LmsMaterialReadException(Outcome.UPSTREAM_UNAVAILABLE);
        }
    }

    /** Runs on an extraction thread; releases the slots and deletes the download whatever happens. */
    private MaterialTextExtractor.Extraction extractOwningSlot(Runnable endTurn,
            String format, Path source, Path text, long deadline, Cancellation cancellation) throws IOException {
        // REPLACE (the default here) turns a lone surrogate into one '?', so offsets stay exact.
        try (Writer writer = new BufferedWriter(new OutputStreamWriter(Files.newOutputStream(text),
                StandardCharsets.UTF_8))) {
            return extractor.extract(format, source, writer, deadline, cancellation);
        } catch (LmsMaterialReadException refusal) {
            throw refusal;
        } catch (UncheckedIOException localStorage) {
            throw new LmsMaterialReadException(Outcome.TEMPORARY_FAILURE);
        } catch (RuntimeException | StackOverflowError hostileOrCorrupt) {
            throw new LmsMaterialReadException(Outcome.MATERIAL_UNREADABLE);
        } finally {
            slots.release();
            endTurn.run();
            deleteQuietly(source);
        }
    }

    private MaterialTextExtractor.Extraction await(
            Future<MaterialTextExtractor.Extraction> future, Cancellation cancellation, long submitted) {
        // The sink enforces the deadline itself; this backstop also covers work between writes.
        // It counts from when work on the document started, not from queueing for the PDF slot.
        long budget = properties.getExtractionTimeout().toNanos() + TimeUnit.SECONDS.toNanos(2);
        try {
            while (true) {
                long started = cancellation.startedNanos();
                long remaining = (started == 0 ? submitted : started) + budget - System.nanoTime();
                if (remaining <= 0) {
                    cancellation.closeAll();
                    future.cancel(true);
                    throw new LmsMaterialReadException(Outcome.EXTRACTION_TIMEOUT);
                }
                try {
                    return future.get(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(250)), TimeUnit.NANOSECONDS);
                } catch (TimeoutException stillRunning) {
                    // re-evaluate the backstop
                }
            }
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof LmsMaterialReadException refusal) {
                throw refusal;
            }
            // Only closing the local cache file throws a checked exception out of the task.
            throw new LmsMaterialReadException(failed.getCause() instanceof IOException
                    ? Outcome.TEMPORARY_FAILURE : Outcome.MATERIAL_UNREADABLE);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            cancellation.closeAll();
            future.cancel(true);
            throw new LmsMaterialReadException(Outcome.BUSY);
        }
    }

    private LmsMaterialTextResponse toResponse(CachedPage page, long offset) {
        CachedMaterial material = page.material();
        if (offset > material.totalChars() || page.startsInsideSurrogatePair()) {
            throw new IllegalArgumentException("cursor가 이 자료의 범위를 벗어났어요. 이전 응답의 nextCursor를 그대로 전달해 주세요.");
        }
        String text = fitSerialized(page.text());
        long end = offset + text.length();
        long remaining = material.totalChars() - end;
        LmsMaterialTextResponse.PageRange pages = material.pageStarts().isEmpty() ? null
                : new LmsMaterialTextResponse.PageRange(
                        material.pageUnit(),
                        pageAt(material.pageStarts(), offset),
                        pageAt(material.pageStarts(), Math.max(offset, end - 1)),
                        material.pageStarts().size());
        return new LmsMaterialTextResponse(
                material.contentId(), material.courseId(), material.courseName(), material.weekTitle(),
                material.title(), material.fileName(), material.format(), pages, text, offset, text.length(),
                material.totalChars(), remaining, remaining > 0, remaining > 0 ? encodeCursor(end) : null,
                material.textAvailable(), noTextReason(material));
    }

    /** A scanned PDF has no text layer; any other format without text is simply empty. */
    private static String noTextReason(CachedMaterial material) {
        if (material.textAvailable()) {
            return null;
        }
        return "pdf".equals(material.format()) ? "NO_TEXT_LAYER" : "EMPTY";
    }

    static String fitSerialized(String text) {
        return TextPaging.fitSerialized(text);
    }

    private static int pageAt(List<Long> pageStarts, long offset) {
        int index = Collections.binarySearch(pageStarts, offset);
        int page = index >= 0 ? index : -index - 2;
        return Math.max(page, 0) + 1;
    }

    private int maxChars(Integer requested) {
        return TextPaging.maxChars(requested, properties);
    }

    private String encodeCursor(long offset) {
        return TextPaging.encodeCursor(offset);
    }

    private long decodeCursor(String cursor) {
        return TextPaging.decodeCursor(cursor, objectMapper);
    }

    private void count(String format, String result) {
        meterRegistry.counter("lms.material.read", "format", format, "result", result).increment();
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // The cache directory is wiped on the next start-up.
        }
    }

    /** Resources the extraction thread has open, closed from the request thread on a backstop timeout. */
    static final class Cancellation implements MaterialTextExtractor.Cancellation {
        private final List<AutoCloseable> resources = new ArrayList<>();
        private boolean closed;
        private volatile long startedNanos;

        @Override
        public void extractionStarted() {
            startedNanos = System.nanoTime();
        }

        long startedNanos() {
            return startedNanos;
        }

        @Override
        public synchronized void onClose(AutoCloseable resource) {
            if (closed) {
                closeQuietly(resource);
            } else {
                resources.add(resource);
            }
        }

        synchronized void closeAll() {
            closed = true;
            resources.forEach(Cancellation::closeQuietly);
            resources.clear();
        }

        private static void closeQuietly(AutoCloseable resource) {
            try {
                resource.close();
            } catch (Exception ignored) {
                // Closing is only a signal to stop the extraction thread.
            }
        }
    }
}
