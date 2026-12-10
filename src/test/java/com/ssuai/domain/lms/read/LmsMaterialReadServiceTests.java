package com.ssuai.domain.lms.read;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.ssuai.domain.auth.lms.LmsCookies;
import com.ssuai.domain.auth.lms.LmsSessionStore;
import com.ssuai.domain.auth.lms.LmsSessionStore.LmsProviderSession;
import com.ssuai.domain.lms.connector.LmsMaterialsConnector;
import com.ssuai.domain.lms.dto.ContentDownloadInfo;
import com.ssuai.domain.lms.dto.LmsCourse;
import com.ssuai.domain.lms.dto.LmsMaterial;
import com.ssuai.domain.lms.dto.LmsMaterialTextResponse;
import com.ssuai.domain.lms.dto.LmsTermItem;
import com.ssuai.domain.lms.read.LmsMaterialReadException.Outcome;
import com.ssuai.domain.lms.service.LmsAssignmentsService;
import com.ssuai.global.exception.ConnectorParseException;
import com.ssuai.global.exception.LmsApiException;
import com.ssuai.global.exception.LmsSessionExpiredException;

class LmsMaterialReadServiceTests {

    private static final String OWNER = "credential-a";
    private static final String OTHER_OWNER = "credential-b";
    private static final LmsCourse DB = new LmsCourse(101L, "데이터베이스", "CSE301", 50L);
    private static final LmsCourse OS = new LmsCourse(102L, "운영체제", "CSE302", 50L);

    @TempDir
    Path dir;

    private final LmsMaterialsConnector connector = mock(LmsMaterialsConnector.class);
    private final LmsSessionStore sessionStore = mock(LmsSessionStore.class);
    private final LmsAssignmentsService assignmentsService = mock(LmsAssignmentsService.class);
    private final LmsMaterialReadProperties properties = new LmsMaterialReadProperties();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final List<LmsMaterial> ownerMaterials = new ArrayList<>();
    private final List<LmsMaterial> otherOwnerMaterials = new ArrayList<>();
    private LmsMaterialReadService service;
    private byte[] fileBytes;

    @BeforeEach
    void setUp() {
        properties.setCacheDir(dir.resolve("cache").toString());
        stubOwner(OWNER, ownerMaterials);
        stubOwner(OTHER_OWNER, otherOwnerMaterials);
        when(connector.fetchCourses(anyString(), any(), eq(50L))).thenReturn(List.of(DB, OS));
        when(connector.resolveDownload(any(), anyString())).thenAnswer(invocation -> Optional.of(
                new ContentDownloadInfo(invocation.getArgument(1), null,
                        "https://commons.example/download/" + invocation.getArgument(1))));
        doAnswer(invocation -> {
            invocation.<OutputStream>getArgument(2).write(fileBytes);
            return null;
        }).when(connector).download(any(), anyString(), any());
    }

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.shutdown();
        }
    }

    @SuppressWarnings("unchecked")
    private void stubOwner(String owner, List<LmsMaterial> materials) {
        LmsCookies cookies = new LmsCookies("c=" + owner, owner, 1L);
        when(assignmentsService.fetchTerms(owner)).thenReturn(List.of(
                new LmsTermItem(50L, "2026-2", "2026-09-01T00:00:00Z", "2026-12-20T00:00:00Z", true)));
        when(sessionStore.cookies(owner)).thenReturn(Optional.of(cookies));
        when(sessionStore.withSession(eq(owner), any())).thenAnswer(invocation -> invocation
                .<Function<LmsProviderSession, Object>>getArgument(1)
                .apply(new LmsProviderSession("student-" + owner, cookies, 1L)));
        when(connector.fetchMaterials(eq("student-" + owner), eq(cookies), any(), any()))
                .thenAnswer(invocation -> materials.stream()
                        .filter(m -> m.courseId() == invocation.<LmsCourse>getArgument(2).id())
                        .toList());
    }

    private LmsMaterialReadService service() {
        service = new LmsMaterialReadService(connector, sessionStore, assignmentsService,
                com.ssuai.domain.lms.LmsTestListings.uncached(connector), properties,
                new LmsTextDiskCache(properties, new ObjectMapper()), new ObjectMapper(), meters);
        return service;
    }

    private static LmsMaterial material(String contentId, LmsCourse course, String fileName, String contentType) {
        return new LmsMaterial(contentId, course.id(), course.name(), fileName, null, null, "3주차",
                fileName, contentType);
    }

    private static Outcome outcomeOf(Throwable thrown) {
        return ((LmsMaterialReadException) thrown).outcome();
    }

    private List<Path> workFiles() throws IOException {
        try (Stream<Path> files = Files.list(dir.resolve("cache"))) {
            return files.filter(path -> path.getFileName().toString().startsWith("work-")).toList();
        }
    }

    @Test
    void pagingThroughCursorsReproducesTheWholeTextExactlyOnce() throws IOException {
        StringBuilder expected = new StringBuilder();
        for (int i = 0; expected.length() < 25_000; i++) {
            expected.append("정규화 ").append(i).append(i % 7 == 0 ? " 😀" : "").append(i % 13 == 0 ? "\n" : " ");
        }
        fileBytes = expected.toString().getBytes(StandardCharsets.UTF_8);
        ownerMaterials.add(material("c-txt", DB, "notes.txt", "file"));
        LmsMaterialReadService reader = service();

        StringBuilder concatenated = new StringBuilder();
        String cursor = null;
        int calls = 0;
        do {
            LmsMaterialTextResponse page = reader.read(OWNER, "c-txt", null, null, cursor, 1_000);
            assertThat(page.offset()).isEqualTo(concatenated.length());
            assertThat(page.chars()).isEqualTo(page.text().length()).isLessThanOrEqualTo(1_000);
            assertThat(page.text()).isNotEmpty();
            assertThat(Character.isHighSurrogate(page.text().charAt(page.text().length() - 1))).isFalse();
            assertThat(page.totalChars()).isEqualTo(expected.length());
            assertThat(page.remainingChars()).isEqualTo(expected.length() - page.offset() - page.chars());
            assertThat(page.truncated()).isEqualTo(page.nextCursor() != null);
            assertThat(page.courseName()).isEqualTo("데이터베이스");
            assertThat(page.weekTitle()).isEqualTo("3주차");
            assertThat(page.fileName()).isEqualTo("notes.txt");
            assertThat(page.format()).isEqualTo("txt");
            assertThat(page.pages()).isNull();
            concatenated.append(page.text());
            cursor = page.nextCursor();
            calls++;
        } while (cursor != null);

        assertThat(concatenated.toString()).isEqualTo(expected.toString());
        assertThat(calls).isGreaterThanOrEqualTo(25);
        verify(connector, times(1)).download(any(), anyString(), any());
        verify(connector, times(1)).fetchCourses(anyString(), any(), eq(50L));
        assertThat(workFiles()).isEmpty();
        assertThat(meters.counter("lms.material.read", "format", "txt", "result", "ok").count()).isEqualTo(1.0);
    }

    @Test
    void pdfSlicesReportTheirPageRange() throws IOException {
        Path pdf = LmsReadFixtures.pdf(dir.resolve("w3.pdf"), List.of("one", "two", "three"));
        fileBytes = Files.readAllBytes(pdf);
        ownerMaterials.add(material("c-pdf", OS, "w3.pdf", "pdf"));

        LmsMaterialTextResponse page = service().read(OWNER, "c-pdf", OS.id(), null, null, null);

        assertThat(page.pages()).isEqualTo(new LmsMaterialTextResponse.PageRange("페이지", 1, 3, 3));
        assertThat(page.text()).contains("[페이지 2/3]\ntwo");
        assertThat(page.nextCursor()).isNull();
        assertThat(page.textAvailable()).isTrue();
        assertThat(page.reason()).isNull();
        verify(connector, never()).fetchMaterials(anyString(), any(), eq(DB), any());
    }

    @Test
    void scannedPdfIsOkWithoutText() throws IOException {
        Path pdf = LmsReadFixtures.pdf(dir.resolve("scan.pdf"), java.util.Arrays.asList(null, null));
        fileBytes = Files.readAllBytes(pdf);
        ownerMaterials.add(material("c-scan", DB, "scan.pdf", "pdf"));

        LmsMaterialTextResponse page = service().read(OWNER, "c-scan", null, null, null, null);

        assertThat(page.textAvailable()).isFalse();
        assertThat(page.reason()).isEqualTo("NO_TEXT_LAYER");
        assertThat(page.text()).isEmpty();
        assertThat(page.totalChars()).isZero();
        assertThat(page.nextCursor()).isNull();
    }

    @Test
    void contentIdOutsideTheCallersListingIsNeverDownloaded() {
        ownerMaterials.add(material("mine", DB, "a.txt", "file"));

        assertThatThrownBy(() -> service().read(OWNER, "someone-elses", null, null, null, null))
                .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.MATERIAL_NOT_AVAILABLE));
        verify(connector, never()).resolveDownload(any(), anyString());
        verify(connector, never()).download(any(), anyString(), any());
    }

    @Test
    void notOpenPlaceholderIsRefusedWithoutUpstreamCalls() {
        assertThatThrownBy(() -> service().read(OWNER, "not_open", null, null, null, null))
                .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.MATERIAL_NOT_AVAILABLE));
        verify(assignmentsService, never()).fetchTerms(anyString());
        verify(connector, never()).fetchCourses(anyString(), any(), any(Long.class));
    }

    @Test
    void lectureVideoAudioAndUnsupportedFormatsAreRefusedBeforeDownload() {
        ownerMaterials.add(material("video", DB, "week3.mp4", "everlec"));
        ownerMaterials.add(material("audio", DB, "lecture.mp3", "audio"));
        ownerMaterials.add(material("hwp", DB, "report.hwp", "file"));
        ownerMaterials.add(material("zip", DB, "code.zip", "file"));
        LmsMaterialReadService reader = service();

        for (String id : List.of("video", "audio", "hwp", "zip")) {
            assertThatThrownBy(() -> reader.read(OWNER, id, null, null, null, null))
                    .as(id)
                    .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.UNSUPPORTED_FORMAT));
        }
        verify(connector, never()).resolveDownload(any(), anyString());
        assertThat(meters.counter("lms.material.read", "format", "hwp", "result", "unsupported_format").count())
                .isEqualTo(1.0);
        assertThat(meters.counter("lms.material.read", "format", "other", "result", "unsupported_format").count())
                .isEqualTo(2.0);
    }

    @Test
    void htmlAlertOrMissingDownloadIsNotAvailable() throws IOException {
        ownerMaterials.add(material("alert", DB, "a.txt", "file"));
        ownerMaterials.add(material("gone", DB, "b.txt", "file"));
        ownerMaterials.add(material("unresolved", DB, "c.txt", "file"));
        doThrow(new ConnectorParseException()).when(connector)
                .download(any(), eq("https://commons.example/download/alert"), any());
        doThrow(new LmsApiException("gone", 404)).when(connector)
                .download(any(), eq("https://commons.example/download/gone"), any());
        when(connector.resolveDownload(any(), eq("unresolved"))).thenReturn(Optional.empty());
        LmsMaterialReadService reader = service();

        for (String id : List.of("alert", "gone", "unresolved")) {
            assertThatThrownBy(() -> reader.read(OWNER, id, null, null, null, null))
                    .as(id)
                    .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.MATERIAL_NOT_AVAILABLE));
        }
        assertThat(workFiles()).isEmpty();
    }

    @Test
    void upstreamServerErrorIsNotMaskedAsAMaterialProblem() {
        ownerMaterials.add(material("c1", DB, "a.txt", "file"));
        doThrow(new LmsApiException("bad gateway", 502)).when(connector).download(any(), anyString(), any());

        assertThatThrownBy(() -> service().read(OWNER, "c1", null, null, null, null))
                .isInstanceOf(LmsApiException.class);
        assertThat(meters.counter("lms.material.read", "format", "txt", "result", "upstream_error").count())
                .isEqualTo(1.0);
    }

    @Test
    void expiredCredentialPropagatesForTheAuthEnvelope() {
        ownerMaterials.add(material("c1", DB, "a.txt", "file"));
        when(sessionStore.cookies(OWNER)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service().read(OWNER, "c1", null, null, null, null))
                .isInstanceOf(LmsSessionExpiredException.class);
        assertThat(meters.counter("lms.material.read", "format", "txt", "result", "auth_required").count())
                .isEqualTo(1.0);
    }

    @Test
    void downloadOverTheByteCapIsAbortedAndCleanedUp() throws IOException {
        properties.setMaxFileBytes(100);
        fileBytes = new byte[200];
        ownerMaterials.add(material("big", DB, "big.txt", "file"));

        assertThatThrownBy(() -> service().read(OWNER, "big", null, null, null, null))
                .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.FILE_TOO_LARGE));
        assertThat(workFiles()).isEmpty();
    }

    @Test
    void corruptFileIsUnreadableAndCleanedUp() throws IOException {
        fileBytes = "<html>not a pdf</html>".getBytes(StandardCharsets.UTF_8);
        ownerMaterials.add(material("bad", DB, "bad.pdf", "pdf"));

        assertThatThrownBy(() -> service().read(OWNER, "bad", null, null, null, null))
                .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.MATERIAL_UNREADABLE));
        assertThat(workFiles()).isEmpty();
    }

    @Test
    void extractionPastTheDeadlineTimesOutAndCleansUp() throws IOException {
        properties.setExtractionTimeout(java.time.Duration.ZERO);
        fileBytes = "본문".getBytes(StandardCharsets.UTF_8);
        ownerMaterials.add(material("slow", DB, "slow.txt", "file"));

        assertThatThrownBy(() -> service().read(OWNER, "slow", null, null, null, null))
                .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.EXTRACTION_TIMEOUT));
        assertThat(workFiles()).isEmpty();
    }

    @Test
    void allSlotsTakenAnswersBusy() throws Exception {
        properties.setMaxConcurrentExtractions(1);
        properties.setQueueTimeout(java.time.Duration.ofMillis(50));
        fileBytes = "본문".getBytes(StandardCharsets.UTF_8);
        ownerMaterials.add(material("first", DB, "a.txt", "file"));
        ownerMaterials.add(material("second", DB, "b.txt", "file"));
        CountDownLatch downloading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            downloading.countDown();
            release.await(5, TimeUnit.SECONDS);
            invocation.<OutputStream>getArgument(2).write(fileBytes);
            return null;
        }).when(connector).download(any(), eq("https://commons.example/download/first"), any());
        LmsMaterialReadService reader = service();

        CompletableFuture<LmsMaterialTextResponse> first = CompletableFuture.supplyAsync(
                () -> reader.read(OWNER, "first", null, null, null, null));
        assertThat(downloading.await(5, TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(() -> reader.read(OWNER, "second", null, null, null, null))
                .satisfies(thrown -> {
                    assertThat(outcomeOf(thrown)).isEqualTo(Outcome.BUSY);
                    assertThat(outcomeOf(thrown).retryable()).isTrue();
                });
        release.countDown();

        assertThat(first.get(5, TimeUnit.SECONDS).text()).isEqualTo("본문");
        assertThat(reader.read(OWNER, "second", null, null, null, null).text()).isEqualTo("본문");
    }

    @Test
    void cachedTextIsNeverServedToAnotherOwner() {
        fileBytes = "A의 자료".getBytes(StandardCharsets.UTF_8);
        ownerMaterials.add(material("shared-id", DB, "a.txt", "file"));
        LmsMaterialReadService reader = service();
        assertThat(reader.read(OWNER, "shared-id", null, null, null, null).text()).isEqualTo("A의 자료");

        assertThatThrownBy(() -> reader.read(OTHER_OWNER, "shared-id", null, null, null, null))
                .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.MATERIAL_NOT_AVAILABLE));

        otherOwnerMaterials.add(material("shared-id", DB, "a.txt", "file"));
        fileBytes = "B가 받은 자료".getBytes(StandardCharsets.UTF_8);
        assertThat(reader.read(OTHER_OWNER, "shared-id", null, null, null, null).text()).isEqualTo("B가 받은 자료");
        assertThat(reader.read(OWNER, "shared-id", null, null, null, null).text()).isEqualTo("A의 자료");
        verify(connector, times(2)).download(any(), anyString(), any());
    }

    @Test
    void invalidPagingArgumentsAreValidationErrors() {
        fileBytes = "짧은 본문".getBytes(StandardCharsets.UTF_8);
        ownerMaterials.add(material("c1", DB, "a.txt", "file"));
        LmsMaterialReadService reader = service();

        assertThatThrownBy(() -> reader.read(OWNER, "c1", null, null, null, 999))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("max_chars");
        assertThatThrownBy(() -> reader.read(OWNER, "c1", null, null, null, 20_001))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("max_chars");
        assertThatThrownBy(() -> reader.read(OWNER, "c1", null, null, "not-a-cursor!", null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("cursor");
        String beyond = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"v\":1,\"o\":999}".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> reader.read(OWNER, "c1", null, null, beyond, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("cursor");
    }

    @Test
    void metricsCarryOnlyFormatAndResult() {
        fileBytes = "민감한 강의 본문".getBytes(StandardCharsets.UTF_8);
        ownerMaterials.add(material("c1", DB, "a.txt", "file"));

        service().read(OWNER, "c1", null, null, null, null);

        for (Meter meter : meters.getMeters()) {
            meter.getId().getTags().forEach(tag -> assertThat(tag.getKey()).isIn("format", "result"));
            meter.getId().getTags().forEach(tag -> assertThat(tag.getValue()).doesNotContain("본문", "c1"));
        }
    }

    @Test
    void serializedBudgetNeverSplitsASurrogatePair() {
        String escaped = "\"".repeat(LmsMaterialReadService.SERIALIZED_TEXT_BUDGET / 2 - 1) + "a😀";

        String fitted = LmsMaterialReadService.fitSerialized(escaped);

        assertThat(fitted).endsWith("a");
        assertThat(LmsMaterialReadService.fitSerialized("가".repeat(30_000)))
                .hasSize(LmsMaterialReadService.SERIALIZED_TEXT_BUDGET);
    }

    @Test
    void bodyThatStallsMidwayIsCutAtTheDownloadDeadlineAndFreesTheSlot() throws Exception {
        properties.setDownloadIdleTimeout(java.time.Duration.ofMillis(500));
        properties.setMaxConcurrentExtractions(1);
        try (okhttp3.mockwebserver.MockWebServer server = new okhttp3.mockwebserver.MockWebServer()) {
            server.enqueue(new okhttp3.mockwebserver.MockResponse()
                    .setBody(new okio.Buffer().write(new byte[64 * 1024]))
                    .throttleBody(1024, 30, TimeUnit.SECONDS));
            server.start();
            com.ssuai.domain.auth.lms.LmsSsoProperties sso = new com.ssuai.domain.auth.lms.LmsSsoProperties();
            sso.setTimeout(java.time.Duration.ofSeconds(2));
            com.ssuai.domain.lms.connector.RealLmsMaterialsConnector real =
                    new com.ssuai.domain.lms.connector.RealLmsMaterialsConnector(sso, new ObjectMapper(),
                            mock(com.ssuai.domain.lms.connector.LmsMaterialSizeResolver.class));
            String url = server.url("/download").toString();
            when(connector.resolveDownload(any(), eq("stall"))).thenReturn(
                    Optional.of(new ContentDownloadInfo("stall", null, url)));
            doAnswer(invocation -> {
                real.download(new LmsCookies("c=1"), url, invocation.getArgument(2));
                return null;
            }).when(connector).download(any(), eq(url), any());
            ownerMaterials.add(material("stall", DB, "slow.txt", "file"));
            ownerMaterials.add(material("next", DB, "next.txt", "file"));
            fileBytes = "다음 자료".getBytes(StandardCharsets.UTF_8);
            LmsMaterialReadService reader = service();

            long start = System.nanoTime();
            assertThatThrownBy(() -> reader.read(OWNER, "stall", null, null, null, null))
                    .satisfies(thrown -> {
                        assertThat(outcomeOf(thrown)).isEqualTo(Outcome.UPSTREAM_UNAVAILABLE);
                        assertThat(outcomeOf(thrown).retryable()).isTrue();
                    });
            assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(5_000);
            assertThat(downloadThreadStillReadingBody()).as("download thread released").isFalse();
            assertThat(reader.read(OWNER, "next", null, null, null, null).text()).isEqualTo("다음 자료");
            assertThat(workFiles()).isEmpty();
        }
    }

    @Test
    void oneOwnersParallelReadsQueueOneAtATimeAndAllSucceed() throws Exception {
        fileBytes = "본문".getBytes(StandardCharsets.UTF_8);
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            ids.add("doc-" + i);
            ownerMaterials.add(material("doc-" + i, DB, "doc-" + i + ".txt", "file"));
        }
        java.util.concurrent.atomic.AtomicInteger inFlight = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger maxInFlight = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(invocation -> {
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            Thread.sleep(20);
            invocation.<OutputStream>getArgument(2).write(fileBytes);
            inFlight.decrementAndGet();
            return null;
        }).when(connector).download(any(), anyString(), any());
        LmsMaterialReadService reader = service();

        java.util.concurrent.ExecutorService burst = java.util.concurrent.Executors.newFixedThreadPool(10);
        try {
            List<CompletableFuture<LmsMaterialTextResponse>> reads = ids.stream()
                    .map(id -> CompletableFuture.supplyAsync(
                            () -> reader.read(OWNER, id, null, null, null, null), burst))
                    .toList();
            for (CompletableFuture<LmsMaterialTextResponse> read : reads) {
                assertThat(read.get(10, TimeUnit.SECONDS).text()).isEqualTo("본문");
            }
        } finally {
            burst.shutdownNow();
        }
        // Still one upstream download at a time for one owner.
        assertThat(maxInFlight.get()).isEqualTo(1);
    }

    @Test
    void repeatsOfOneReadQueuedBehindItDownloadOnce() throws Exception {
        fileBytes = "본문".getBytes(StandardCharsets.UTF_8);
        ownerMaterials.add(material("doc", DB, "doc.txt", "file"));
        CountDownLatch downloading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            downloading.countDown();
            release.await(5, TimeUnit.SECONDS);
            invocation.<OutputStream>getArgument(2).write(fileBytes);
            return null;
        }).when(connector).download(any(), anyString(), any());
        LmsMaterialReadService reader = service();

        CompletableFuture<LmsMaterialTextResponse> first = CompletableFuture.supplyAsync(
                () -> reader.read(OWNER, "doc", null, null, null, null));
        assertThat(downloading.await(5, TimeUnit.SECONDS)).isTrue();
        java.util.concurrent.ExecutorService repeats = java.util.concurrent.Executors.newFixedThreadPool(3);
        try {
            List<CompletableFuture<LmsMaterialTextResponse>> queued = Stream.generate(() ->
                            CompletableFuture.supplyAsync(() -> reader.read(OWNER, "doc", null, null, null, null), repeats))
                    .limit(3).toList();
            Thread.sleep(200);
            release.countDown();

            assertThat(first.get(5, TimeUnit.SECONDS).text()).isEqualTo("본문");
            for (CompletableFuture<LmsMaterialTextResponse> read : queued) {
                assertThat(read.get(5, TimeUnit.SECONDS).text()).isEqualTo("본문");
            }
        } finally {
            repeats.shutdownNow();
        }
        verify(connector, times(1)).download(any(), anyString(), any());
    }

    @Test
    void oneOwnersQueueIsBoundedAndTheExtraReadIsBusy() throws Exception {
        fileBytes = "본문".getBytes(StandardCharsets.UTF_8);
        int queued = LmsMaterialReadService.MAX_QUEUED_PER_OWNER;
        for (int i = 0; i <= queued; i++) {
            ownerMaterials.add(material("doc-" + i, DB, "doc-" + i + ".txt", "file"));
        }
        CountDownLatch downloading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            downloading.countDown();
            release.await(5, TimeUnit.SECONDS);
            invocation.<OutputStream>getArgument(2).write(fileBytes);
            return null;
        }).when(connector).download(any(), anyString(), any());
        LmsMaterialReadService reader = service();

        java.util.concurrent.ExecutorService burst = java.util.concurrent.Executors.newFixedThreadPool(queued);
        try {
            List<CompletableFuture<LmsMaterialTextResponse>> reads = new ArrayList<>();
            for (int i = 0; i < queued; i++) {
                String id = "doc-" + i;
                reads.add(CompletableFuture.supplyAsync(() -> reader.read(OWNER, id, null, null, null, null), burst));
            }
            assertThat(downloading.await(5, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(300);

            assertThatThrownBy(() -> reader.read(OWNER, "doc-" + queued, null, null, null, null))
                    .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.BUSY));

            release.countDown();
            for (CompletableFuture<LmsMaterialTextResponse> read : reads) {
                assertThat(read.get(10, TimeUnit.SECONDS).text()).isEqualTo("본문");
            }
        } finally {
            burst.shutdownNow();
        }
    }

    @Test
    void oneOwnerCannotHoldMoreThanOneExtraction() throws Exception {
        fileBytes = "본문".getBytes(StandardCharsets.UTF_8);
        ownerMaterials.add(material("first", DB, "a.txt", "file"));
        ownerMaterials.add(material("second", DB, "b.txt", "file"));
        otherOwnerMaterials.add(material("theirs", DB, "c.txt", "file"));
        CountDownLatch downloading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            downloading.countDown();
            release.await(5, TimeUnit.SECONDS);
            invocation.<OutputStream>getArgument(2).write(fileBytes);
            return null;
        }).when(connector).download(any(), eq("https://commons.example/download/first"), any());
        LmsMaterialReadService reader = service();

        CompletableFuture<LmsMaterialTextResponse> first = CompletableFuture.supplyAsync(
                () -> reader.read(OWNER, "first", null, null, null, null));
        assertThat(downloading.await(5, TimeUnit.SECONDS)).isTrue();
        CompletableFuture<LmsMaterialTextResponse> second = CompletableFuture.supplyAsync(
                () -> reader.read(OWNER, "second", null, null, null, null));
        // Another owner is not held up by this owner's queue.
        assertThat(reader.read(OTHER_OWNER, "theirs", null, null, null, null).text()).isEqualTo("본문");
        // The second read waits for its turn instead of downloading in parallel or failing.
        assertThat(second).isNotDone();
        verify(connector, never()).download(any(), eq("https://commons.example/download/second"), any());
        release.countDown();

        assertThat(first.get(5, TimeUnit.SECONDS).text()).isEqualTo("본문");
        assertThat(second.get(5, TimeUnit.SECONDS).text()).isEqualTo("본문");
    }

    @Test
    void scriptAlertPageWithoutHtmlContentTypeIsNotCachedAsText() throws IOException {
        fileBytes = "<script>alert('콘텐츠를 다운로드할 수 없습니다.');</script>".getBytes(StandardCharsets.UTF_8);
        ownerMaterials.add(material("alert", DB, "notes.txt", "file"));

        assertThatThrownBy(() -> service().read(OWNER, "alert", null, null, null, null))
                .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.MATERIAL_NOT_AVAILABLE));
        assertThat(workFiles()).isEmpty();
    }

    @Test
    void loneSurrogateIsReplacedInsteadOfFailingTheDocument() {
        fileBytes = "<html><body><p>a&#xD800;b</p></body></html>".getBytes(StandardCharsets.UTF_8);
        ownerMaterials.add(material("odd", DB, "odd.html", "file"));

        LmsMaterialTextResponse page = service().read(OWNER, "odd", null, null, null, null);

        assertThat(page.text()).isEqualTo("a?b");
        assertThat(page.totalChars()).isEqualTo(3);
    }

    @Test
    void emptyNonPdfIsEmptyNotMissingATextLayer() {
        fileBytes = new byte[0];
        ownerMaterials.add(material("blank", DB, "blank.txt", "file"));

        LmsMaterialTextResponse page = service().read(OWNER, "blank", null, null, null, null);

        assertThat(page.textAvailable()).isFalse();
        assertThat(page.reason()).isEqualTo("EMPTY");
    }

    @Test
    void cursorInsideASurrogatePairIsRejected() {
        fileBytes = "a😀b".getBytes(StandardCharsets.UTF_8);
        ownerMaterials.add(material("emoji", DB, "e.txt", "file"));
        LmsMaterialReadService reader = service();
        String inside = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"v\":1,\"o\":2}".getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> reader.read(OWNER, "emoji", null, null, inside, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("cursor");
    }

    @Test
    void localStorageFailureIsRetryable() throws IOException {
        fileBytes = "본문".getBytes(StandardCharsets.UTF_8);
        ownerMaterials.add(material("c1", DB, "a.txt", "file"));
        LmsMaterialReadService reader = service();
        try (Stream<Path> files = Files.list(dir.resolve("cache"))) {
            files.forEach(path -> path.toFile().delete());
        }
        Files.delete(dir.resolve("cache"));

        assertThatThrownBy(() -> reader.read(OWNER, "c1", null, null, null, null))
                .satisfies(thrown -> {
                    assertThat(outcomeOf(thrown)).isEqualTo(Outcome.TEMPORARY_FAILURE);
                    assertThat(outcomeOf(thrown).retryable()).isTrue();
                });
    }

    @Test
    void slowButSteadyDownloadIsNotCut() throws Exception {
        properties.setDownloadIdleTimeout(java.time.Duration.ofMillis(800));
        properties.setDownloadTimeout(java.time.Duration.ofSeconds(20));
        try (okhttp3.mockwebserver.MockWebServer server = new okhttp3.mockwebserver.MockWebServer()) {
            byte[] body = "느리지만 꾸준한 다운로드 ".repeat(400).getBytes(StandardCharsets.UTF_8);
            server.enqueue(new okhttp3.mockwebserver.MockResponse()
                    .setBody(new okio.Buffer().write(body))
                    .throttleBody(1024, 300, TimeUnit.MILLISECONDS));
            server.start();
            com.ssuai.domain.auth.lms.LmsSsoProperties sso = new com.ssuai.domain.auth.lms.LmsSsoProperties();
            sso.setTimeout(java.time.Duration.ofSeconds(2));
            com.ssuai.domain.lms.connector.RealLmsMaterialsConnector real =
                    new com.ssuai.domain.lms.connector.RealLmsMaterialsConnector(sso, new ObjectMapper(),
                            mock(com.ssuai.domain.lms.connector.LmsMaterialSizeResolver.class));
            String url = server.url("/download").toString();
            when(connector.resolveDownload(any(), eq("steady"))).thenReturn(
                    Optional.of(new ContentDownloadInfo("steady", null, url)));
            doAnswer(invocation -> {
                real.download(new LmsCookies("c=1"), url, invocation.getArgument(2));
                return null;
            }).when(connector).download(any(), eq(url), any());
            ownerMaterials.add(material("steady", DB, "steady.txt", "file"));

            LmsMaterialTextResponse page = service().read(OWNER, "steady", null, null, null, 20_000);

            assertThat(page.totalChars()).isEqualTo(new String(body, StandardCharsets.UTF_8).length());
        }
    }

    @Test
    void pdfThatRunsPastTheDeadlineReleasesTheThreadAndAllThreeLocks() throws Exception {
        properties.setExtractionTimeout(java.time.Duration.ofSeconds(1));
        properties.setMaxConcurrentExtractions(1);
        Path dag = HostilePdfs.formDag(dir.resolve("dag.pdf"), 30, 4);
        Path normal = LmsReadFixtures.pdf(dir.resolve("normal.pdf"), List.of("after the slow one"));
        ownerMaterials.add(material("dag", DB, "dag.pdf", "pdf"));
        ownerMaterials.add(material("normal", DB, "normal.pdf", "pdf"));
        doAnswer(invocation -> {
            String url = invocation.getArgument(1);
            invocation.<OutputStream>getArgument(2).write(Files.readAllBytes(url.endsWith("dag") ? dag : normal));
            return null;
        }).when(connector).download(any(), anyString(), any());
        LmsMaterialReadService reader = service();

        assertThatThrownBy(() -> reader.read(OWNER, "dag", null, null, null, null))
                .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.EXTRACTION_TIMEOUT));

        assertThat(extractionThreadStillInPdfBox()).as("extraction thread released").isFalse();
        // Same owner (owner lock), only one global slot, and the JVM-wide PDF slot: all free again.
        assertThat(reader.read(OWNER, "normal", null, null, null, null).text()).contains("after the slow one");
        assertThat(workFiles()).isEmpty();
    }

    @Test
    void killSwitchForTheWholeToolAnswersBeforeAnyUpstreamCall() {
        properties.setEnabled(false);
        ownerMaterials.add(material("c1", DB, "a.txt", "file"));

        assertThatThrownBy(() -> service().read(OWNER, "c1", null, null, null, null))
                .satisfies(thrown -> {
                    assertThat(outcomeOf(thrown)).isEqualTo(Outcome.TEMPORARILY_DISABLED);
                    assertThat(outcomeOf(thrown).retryable()).isFalse();
                });
        verify(assignmentsService, never()).fetchTerms(anyString());
    }

    @Test
    void pdfKillSwitchRefusesPdfsBeforeDownloadAndLeavesOtherFormats() {
        properties.setPdfEnabled(false);
        fileBytes = "텍스트는 계속".getBytes(StandardCharsets.UTF_8);
        ownerMaterials.add(material("p1", DB, "slides.pdf", "pdf"));
        ownerMaterials.add(material("t1", DB, "notes.txt", "file"));
        LmsMaterialReadService reader = service();

        assertThatThrownBy(() -> reader.read(OWNER, "p1", null, null, null, null))
                .satisfies(thrown -> assertThat(outcomeOf(thrown)).isEqualTo(Outcome.TEMPORARILY_DISABLED));
        verify(connector, never()).resolveDownload(any(), eq("p1"));
        assertThat(reader.read(OWNER, "t1", null, null, null, null).text()).isEqualTo("텍스트는 계속");
    }

    private static boolean extractionThreadStillInPdfBox() throws InterruptedException {
        for (int attempt = 0; attempt < 60; attempt++) {
            boolean running = Thread.getAllStackTraces().entrySet().stream()
                    .filter(entry -> entry.getKey().getName().startsWith("lms-material-read"))
                    .anyMatch(entry -> java.util.Arrays.stream(entry.getValue())
                            .anyMatch(frame -> frame.getClassName().startsWith("org.apache.pdfbox")
                                    || frame.getClassName().contains("PdfGuard")));
            if (!running) {
                return false;
            }
            Thread.sleep(50);
        }
        return true;
    }

    private static boolean downloadThreadStillReadingBody() throws InterruptedException {
        for (int attempt = 0; attempt < 40; attempt++) {
            boolean reading = Thread.getAllStackTraces().entrySet().stream()
                    .filter(entry -> entry.getKey().getName().startsWith("lms-material-download"))
                    .anyMatch(entry -> java.util.Arrays.stream(entry.getValue())
                            .anyMatch(frame -> frame.getClassName().startsWith("jdk.internal.net.http")));
            if (!reading) {
                return false;
            }
            Thread.sleep(50);
        }
        return true;
    }
}
