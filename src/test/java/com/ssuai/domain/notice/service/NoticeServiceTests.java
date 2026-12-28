package com.ssuai.domain.notice.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.IntStream;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageImpl;

import com.ssuai.domain.notice.connector.DepartmentNoticeConnector;
import com.ssuai.domain.notice.connector.MockDepartmentNoticeConnector;
import com.ssuai.domain.notice.connector.MockNoticeConnector;
import com.ssuai.domain.notice.connector.NoticeConnector;
import com.ssuai.domain.notice.dto.NoticeCategoriesResponse;
import com.ssuai.domain.notice.dto.NoticeDetailResponse;
import com.ssuai.domain.notice.dto.Notice;
import com.ssuai.domain.notice.dto.NoticeListResponse;
import com.ssuai.domain.notice.entity.NoticeIndexEntry;
import com.ssuai.domain.notice.repository.NoticeIndexRepository;
import com.ssuai.global.exception.ConnectorParseException;
import com.ssuai.global.exception.ConnectorTimeoutException;
import com.ssuai.global.exception.ConnectorUnavailableException;

@ExtendWith(MockitoExtension.class)
class NoticeServiceTests {

    @Mock
    private NoticeIndexRepository noticeIndexRepository;

    private NoticeService service;

    @BeforeEach
    void setUp() {
        lenient().when(noticeIndexRepository.count()).thenReturn(0L);
        service = new NoticeService(
                new MockNoticeConnector(),
                new MockDepartmentNoticeConnector(),
                new NoticeListCache(java.time.Duration.ofMinutes(5), java.time.Clock.systemUTC(), 500),
                noticeIndexRepository);
    }

    @Test
    void getRecentNoticesReturnsAll() {
        NoticeListResponse response = service.getRecentNotices(null, null);

        assertThat(response.items()).hasSize(3);
        assertThat(response.currentPage()).isEqualTo(1);
    }

    @Test
    void getNoticeDetailRejectsNonSoongsilHost() {
        // SSRF guard (#13): a caller-supplied URL outside ssu.ac.kr must be refused before fetch.
        assertThatThrownBy(() -> service.getNoticeDetail("https://evil.example.com/notice"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void getNoticeDetailRejectsInternalAddress() {
        assertThatThrownBy(() -> service.getNoticeDetail("http://169.254.169.254/latest/meta-data/"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void getNoticeDetailRejectsNonHttpScheme() {
        assertThatThrownBy(() -> service.getNoticeDetail("file:///etc/passwd"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void getNoticeDetailAllowsSoongsilHostThroughToConnector() {
        // A scatch.ssu.ac.kr URL passes the allowlist and reaches the connector, which then
        // rejects this unknown fixture URL — proving the host check let a Soongsil host through
        // (ConnectorParseException, not the IllegalArgumentException the allowlist would raise).
        assertThatThrownBy(() -> service.getNoticeDetail("https://scatch.ssu.ac.kr/공지사항/unknown-00000/"))
                .isInstanceOf(ConnectorParseException.class);
    }

    @Test
    void getRecentNoticesFiltersByCategory() {
        NoticeListResponse response = service.getRecentNotices("장학", 1);

        assertThat(response.items()).hasSize(1);
        assertThat(response.items().getFirst().category()).isEqualTo("장학");
    }

    @Test
    void getRecentNoticesDefaultsPageToOne() {
        NoticeListResponse response = service.getRecentNotices(null, null);

        assertThat(response.currentPage()).isEqualTo(1);
    }

    @Test
    void pagesPastTheLiveCapAreRejectedWithoutFetchingTheSchoolSite() {
        NoticeConnector connector = mock(NoticeConnector.class);
        NoticeService capped = new NoticeService(
                connector,
                new MockDepartmentNoticeConnector(),
                new NoticeListCache(Duration.ofMinutes(5), Clock.systemUTC(), 500),
                noticeIndexRepository);

        assertThatThrownBy(() -> capped.getRecentNotices(null, NoticeService.MAX_LIVE_PAGE + 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("page");
        assertThatThrownBy(() -> capped.searchNotices("장학", null, NoticeService.MAX_LIVE_PAGE + 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("page");
        org.mockito.Mockito.verifyNoInteractions(connector);
    }

    @Test
    void liveTotalPagesStopsAtTheLastPageTheServiceAccepts() {
        NoticeConnector connector = mock(NoticeConnector.class);
        when(connector.fetchNotices(null, 1)).thenReturn(NoticeListResponse.of(List.of(), 1, 882));
        when(connector.searchNotices("장학", null, 1)).thenReturn(NoticeListResponse.of(List.of(), 1, 163));
        NoticeService capped = new NoticeService(
                connector,
                new MockDepartmentNoticeConnector(),
                new NoticeListCache(Duration.ofMinutes(5), Clock.systemUTC(), 500),
                noticeIndexRepository);

        assertThat(capped.getRecentNotices(null, 1).totalPages()).isEqualTo(NoticeService.MAX_LIVE_PAGE);
        assertThat(capped.searchNotices("장학", null, 1).totalPages()).isEqualTo(NoticeService.MAX_LIVE_PAGE);
    }

    @Test
    void liveFetchesPastTheConcurrentBoundAreRefusedAsBusy() throws Exception {
        NoticeConnector connector = mock(NoticeConnector.class);
        java.util.concurrent.CountDownLatch entered =
                new java.util.concurrent.CountDownLatch(NoticeService.MAX_LIVE_FETCHES);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        when(connector.fetchNotices(any(), org.mockito.ArgumentMatchers.anyInt())).thenAnswer(invocation -> {
            entered.countDown();
            release.await(5, java.util.concurrent.TimeUnit.SECONDS);
            return NoticeListResponse.of(List.of(), invocation.getArgument(1), 1);
        });
        NoticeService bounded = new NoticeService(
                connector,
                new MockDepartmentNoticeConnector(),
                new NoticeListCache(Duration.ofMinutes(5), Clock.systemUTC(), 500),
                noticeIndexRepository);
        List<Thread> holders = IntStream.rangeClosed(1, NoticeService.MAX_LIVE_FETCHES)
                .mapToObj(page -> Thread.ofVirtual().start(() -> bounded.getRecentNotices(null, page)))
                .toList();
        assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

        assertThatThrownBy(() -> bounded.getNoticeDetail("https://scatch.ssu.ac.kr/notice/1"))
                .isInstanceOf(com.ssuai.global.exception.ConnectorRateLimitedException.class);
        verify(connector, org.mockito.Mockito.never()).fetchDetail(anyString());

        release.countDown();
        for (Thread holder : holders) {
            holder.join(5_000);
        }
        assertThat(bounded.getRecentNotices(null, NoticeService.MAX_LIVE_FETCHES + 1).items()).isEmpty();
    }

    @Test
    void getRecentNoticesRejectsInvalidPage() {
        assertThatThrownBy(() -> service.getRecentNotices(null, -1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("page");
    }

    @Test
    void getRecentNoticesRejectsUnknownCategory() {
        assertThatThrownBy(() -> service.getRecentNotices("알수없음", 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("카테고리");
    }

    @Test
    void searchNoticesReturnsMatchingResults() {
        NoticeListResponse response = service.searchNotices("장학금", null, 1);

        assertThat(response.items()).hasSize(1);
    }

    @Test
    void indexedSearchLogOmitsControlCharacterKeyword() {
        when(noticeIndexRepository.count()).thenReturn(1L);
        when(noticeIndexRepository.search(anyString(), anyString(), any()))
                .thenReturn(new PageImpl<>(List.of()));
        Logger logger = (Logger) LoggerFactory.getLogger(NoticeService.class);
        Level previousLevel = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.setLevel(Level.DEBUG);
        logger.addAppender(appender);
        try {
            String attackerInput = "장학\r\nforged=keyword\u0000";

            NoticeListResponse response = service.searchNotices(attackerInput, null, 1);

            assertThat(response.items()).isEmpty();
            assertThat(appender.list).hasSize(1);
            assertThat(appender.list.getFirst().getFormattedMessage())
                    .startsWith("event=notice_index_search queryLength=")
                    .doesNotContain("\r", "\n", "\u0000", "forged", "장학");
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }
    }

    @Test
    void searchNoticesWithEmptyKeywordThrows() {
        assertThatThrownBy(() -> service.searchNotices("", null, 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("검색어를 입력");
    }

    @Test
    void searchNoticesWithNullKeywordThrows() {
        assertThatThrownBy(() -> service.searchNotices(null, null, 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("검색어를 입력");
    }

    @Test
    void searchNoticesWithTooLongKeywordThrows() {
        String longKeyword = "가".repeat(65);
        assertThatThrownBy(() -> service.searchNotices(longKeyword, null, 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("64자");
    }

    @Test
    void getCategoriesReturnsNonEmpty() {
        NoticeCategoriesResponse response = service.getCategories();

        assertThat(response.categories()).isNotEmpty();
    }

    @Test
    void getNoticeDetailReturnsBodyText() {
        NoticeDetailResponse response = service.getNoticeDetail(
                "https://scatch.ssu.ac.kr/공지사항/장학금-신청-안내/");

        assertThat(response.bodyText()).isNotBlank();
    }

    @Test
    void getNoticeDetailDelegatesTrimmedUrlToConnector() {
        NoticeConnector connector = mock(NoticeConnector.class);
        NoticeService delegatingService = new NoticeService(
                connector,
                new MockDepartmentNoticeConnector(),
                new NoticeListCache(java.time.Duration.ofMinutes(5), java.time.Clock.systemUTC(), 500),
                noticeIndexRepository);
        String url = "https://scatch.ssu.ac.kr/notice/123";
        NoticeDetailResponse expected = new NoticeDetailResponse(
                "title", url, "", "", "", "", "body");
        when(connector.fetchDetail(url)).thenReturn(expected);

        NoticeDetailResponse response = delegatingService.getNoticeDetail("  " + url + "  ");

        assertThat(response).isSameAs(expected);
        verify(connector).fetchDetail(url);
    }

    @Test
    void getNoticeDetailWithNullUrlThrows() {
        assertThatThrownBy(() -> service.getNoticeDetail(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("URL");
    }

    @Test
    void getNoticeDetailWithBlankUrlThrows() {
        assertThatThrownBy(() -> service.getNoticeDetail("   "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("URL");
    }

    @Test
    void getActiveNoticesFiltersOnlyRunning() {
        NoticeListResponse response = service.getActiveNotices(null, 1);

        assertThat(response.items())
                .extracting("status")
                .containsOnly("진행");
        // Mock has 2 active notices
        assertThat(response.items()).hasSize(2);
    }

    @Test
    void getActiveNoticesWithCategoryFilter() {
        NoticeListResponse response = service.getActiveNotices("장학", 1);

        assertThat(response.items()).hasSize(1);
        assertThat(response.items().getFirst().status()).isEqualTo("진행");
        assertThat(response.items().getFirst().category()).isEqualTo("장학");
    }

    @Test
    void getDepartmentNoticesFiltersByDepartment() {
        NoticeListResponse response = service.getDepartmentNotices("장학팀", 1);

        assertThat(response.items())
                .extracting("department")
                .allSatisfy(dept -> assertThat((String) dept).contains("장학팀"));
    }

    @Test
    void getDepartmentNoticesRejectsUnsupportedDepartmentWithSupportedList() {
        assertThatThrownBy(() -> service.getDepartmentNotices("없는학과", 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("지원하지 않는 학과/부서")
                .hasMessageContaining("컴퓨터학부")
                .hasMessageContaining("'없는학과'");
    }

    @Test
    void getDepartmentNoticesWithNullThrows() {
        assertThatThrownBy(() -> service.getDepartmentNotices(null, 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("학과/부서");
    }

    @Test
    void getDepartmentNoticesWithBlankThrows() {
        assertThatThrownBy(() -> service.getDepartmentNotices("  ", 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("학과/부서");
    }

    @Test
    void departmentPagesAreServedFromOneFetch() {
        DepartmentNoticeConnector departmentConnector = mock(DepartmentNoticeConnector.class);
        when(departmentConnector.resolveDepartment(anyString())).thenCallRealMethod();
        List<Notice> all = IntStream.rangeClosed(1, 23)
                .mapToObj(i -> new Notice("공지 " + i, "http://link/" + i, "2026-05-23", "", "컴퓨터학부", "학사"))
                .toList();
        when(departmentConnector.listDepartments()).thenReturn(List.of("컴퓨터학부"));
        when(departmentConnector.fetchAllByDepartment("컴퓨터학부")).thenReturn(all);
        NoticeService departmentService = departmentService(departmentConnector, Clock.systemUTC());

        NoticeListResponse first = departmentService.getDepartmentNotices("컴퓨터학부", 1);
        NoticeListResponse third = departmentService.getDepartmentNotices("컴퓨터학부", 3);
        NoticeListResponse beyond = departmentService.getDepartmentNotices("컴퓨터학부", 4);

        assertThat(first.items()).isEqualTo(all.subList(0, 10));
        assertThat(first.totalPages()).isEqualTo(3);
        assertThat(third.items()).isEqualTo(all.subList(20, 23));
        assertThat(third.currentPage()).isEqualTo(3);
        assertThat(beyond.items()).isEmpty();
        assertThat(beyond.totalPages()).isEqualTo(3);
        verify(departmentConnector, times(1)).fetchAllByDepartment("컴퓨터학부");
    }

    @Test
    void departmentFailureIsRememberedThenRetriedAfterFailureWindow() {
        DepartmentNoticeConnector departmentConnector = mock(DepartmentNoticeConnector.class);
        when(departmentConnector.resolveDepartment(anyString())).thenCallRealMethod();
        when(departmentConnector.listDepartments()).thenReturn(List.of("컴퓨터학부"));
        when(departmentConnector.fetchAllByDepartment("컴퓨터학부"))
                .thenThrow(new ConnectorUnavailableException())
                .thenReturn(List.of());
        MutableClock clock = new MutableClock(Instant.parse("2026-12-17T00:00:00Z"));
        NoticeService departmentService = departmentService(departmentConnector, clock);

        assertThatThrownBy(() -> departmentService.getDepartmentNotices("컴퓨터학부", 1))
                .isInstanceOf(ConnectorUnavailableException.class);
        assertThatThrownBy(() -> departmentService.getDepartmentNotices("컴퓨터학부", 2))
                .isInstanceOf(ConnectorUnavailableException.class);
        verify(departmentConnector, times(1)).fetchAllByDepartment("컴퓨터학부");

        clock.now = clock.now.plus(NoticeService.DEPARTMENT_FAILURE_TTL.plusSeconds(1));

        assertThat(departmentService.getDepartmentNotices("컴퓨터학부", 1).items()).isEmpty();
        verify(departmentConnector, times(2)).fetchAllByDepartment("컴퓨터학부");
    }

    @Test
    void emptyDepartmentListIsFetchedAgainAfterTheFailureWindow() {
        DepartmentNoticeConnector departmentConnector = mock(DepartmentNoticeConnector.class);
        when(departmentConnector.resolveDepartment(anyString())).thenCallRealMethod();
        Notice notice = new Notice("공지", "http://link/1", "2026-05-23", "", "컴퓨터학부", "학사");
        when(departmentConnector.listDepartments()).thenReturn(List.of("컴퓨터학부"));
        when(departmentConnector.fetchAllByDepartment("컴퓨터학부"))
                .thenReturn(List.of())
                .thenReturn(List.of(notice));
        MutableClock clock = new MutableClock(Instant.parse("2026-12-17T00:00:00Z"));
        NoticeService departmentService = departmentService(departmentConnector, clock);

        assertThat(departmentService.getDepartmentNotices("컴퓨터학부", 1).items()).isEmpty();
        clock.now = clock.now.plus(NoticeService.DEPARTMENT_FAILURE_TTL.plusSeconds(1));

        assertThat(departmentService.getDepartmentNotices("컴퓨터학부", 1).items()).containsExactly(notice);
    }

    private NoticeService departmentService(DepartmentNoticeConnector departmentConnector, Clock clock) {
        return new NoticeService(
                new MockNoticeConnector(),
                departmentConnector,
                new NoticeListCache(Duration.ofMinutes(5), Clock.systemUTC(), 500),
                noticeIndexRepository,
                clock);
    }

    private static final class MutableClock extends Clock {

        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return Clock.fixed(now, zone);
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    void recentNoticesComeFromTheSavedIndexWhileTheSchoolSiteIsDown() {
        NoticeConnector down = mock(NoticeConnector.class);
        when(down.fetchNotices(any(), org.mockito.ArgumentMatchers.anyInt()))
                .thenThrow(new ConnectorTimeoutException(new java.net.SocketTimeoutException()));
        NoticeService outage = new NoticeService(down, new MockDepartmentNoticeConnector(),
                new NoticeListCache(Duration.ofMinutes(5), Clock.systemUTC(), 500), noticeIndexRepository);
        NoticeIndexEntry saved = new NoticeIndexEntry("학사", "저장된 공지", "https://scatch.ssu.ac.kr/a",
                java.time.LocalDate.of(2026, 12, 18), "학사팀", "완료", Instant.EPOCH);
        when(noticeIndexRepository.search(any(), any(), any())).thenReturn(new PageImpl<>(List.of(saved)));

        NoticeListResponse recent = outage.getRecentNotices(null, 1);
        assertThat(recent.items()).extracting(Notice::title).containsExactly("저장된 공지");
        assertThat(recent.note()).isEqualTo(NoticeService.SAVED_LIST_NOTE);
        // No matching saved notice must not read as "there are none".
        assertThat(outage.getActiveNotices(null, 1).note()).isEqualTo(NoticeService.SAVED_LIST_NOTE);

        when(noticeIndexRepository.search(any(), any(), any())).thenReturn(new PageImpl<>(List.of()));
        assertThatThrownBy(() -> outage.getRecentNotices(null, 1)).isInstanceOf(ConnectorTimeoutException.class);
    }
}
