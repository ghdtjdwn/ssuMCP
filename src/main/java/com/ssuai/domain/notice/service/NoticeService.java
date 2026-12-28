package com.ssuai.domain.notice.service;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import com.ssuai.domain.notice.connector.DepartmentNoticeConnector;
import com.ssuai.domain.notice.connector.NoticeConnector;
import com.ssuai.domain.notice.connector.NoticeHostAllowlist;
import com.ssuai.domain.notice.dto.NoticeCategoriesResponse;
import com.ssuai.domain.notice.dto.NoticeDetailResponse;
import com.ssuai.domain.notice.dto.NoticeListResponse;
import com.ssuai.domain.notice.dto.Notice;
import com.ssuai.domain.notice.entity.NoticeIndexEntry;
import com.ssuai.domain.notice.repository.NoticeIndexRepository;
import com.ssuai.global.cache.SingleFlightCache;
import com.ssuai.global.exception.ConnectorException;
import com.ssuai.global.exception.ConnectorRateLimitedException;
import com.ssuai.global.exception.ConnectorTimeoutException;
import com.ssuai.global.exception.ConnectorUnavailableException;

@Service
public class NoticeService {

    private static final Logger log = LoggerFactory.getLogger(NoticeService.class);

    static final int MAX_KEYWORD_LENGTH = 64;
    private static final int INDEX_PAGE_SIZE = 20;
    static final String SAVED_LIST_NOTE =
            "학교 공지 사이트가 응답하지 않아 저장해 둔 목록을 보여드려요. 가장 최근 공지는 빠져 있을 수 있어요.";
    private static final List<String> ALLOWED_CATEGORIES = List.of(
            "학사", "장학", "국제교류", "외국인유학생", "채용", "비교과·행사",
            "교원채용", "교직", "봉사", "기타");

    static final Duration DEPARTMENT_TTL = Duration.ofMinutes(20);
    static final Duration DEPARTMENT_FAILURE_TTL = Duration.ofMinutes(2);
    private static final int DEPARTMENT_PAGE_SIZE = 10;
    /**
     * Each new list/search page is a new cache key and a fetch of the school site. The board's real
     * depth is unknown; people do not page past a few pages, so 50 only stops walking the board.
     */
    static final int MAX_LIVE_PAGE = 50;
    /**
     * School-site fetches in flight, all users together. One takes 0.3 to 1.2 s of politeness delay
     * plus up to 8 s of waiting and holds a request thread. A notice body is not cached, so readers
     * of different notices each need a place: past this a fetch waits 2 s for one, then is refused
     * as busy (the web retries a busy answer by itself).
     */
    static final int MAX_LIVE_FETCHES = 8;
    private static final Duration LIVE_FETCH_WAIT = Duration.ofSeconds(2);
    private static final Duration LIVE_FETCH_RETRY_AFTER = Duration.ofSeconds(2);

    private final NoticeConnector connector;
    private final DepartmentNoticeConnector departmentConnector;
    private final NoticeListCache cache;
    private final NoticeIndexRepository noticeIndexRepository;
    private final SingleFlightCache<String, DepartmentOutcome> departmentCache;
    private final Semaphore liveFetches = new Semaphore(MAX_LIVE_FETCHES);

    @Autowired
    public NoticeService(
            NoticeConnector connector,
            DepartmentNoticeConnector departmentConnector,
            NoticeListCache cache,
            NoticeIndexRepository noticeIndexRepository) {
        this(connector, departmentConnector, cache, noticeIndexRepository, Clock.systemUTC());
    }

    NoticeService(
            NoticeConnector connector,
            DepartmentNoticeConnector departmentConnector,
            NoticeListCache cache,
            NoticeIndexRepository noticeIndexRepository,
            Clock clock) {
        this.connector = connector;
        this.departmentConnector = departmentConnector;
        this.cache = cache;
        this.noticeIndexRepository = noticeIndexRepository;
        this.departmentCache = SingleFlightCache.lruBounded("department notices", DEPARTMENT_TTL, clock, 64);
    }

    public NoticeListResponse getRecentNotices(String category, Integer page) {
        int effectivePage = requireLivePage(page);
        String cat = normalizeCategory(category);
        try {
            return cache.get(
                    NoticeListCache.Key.forList(cat, effectivePage),
                    () -> reachable(live(() -> connector.fetchNotices(cat, effectivePage))));
        } catch (ConnectorTimeoutException | ConnectorUnavailableException siteDown) {
            NoticeListResponse saved = searchFromIndex("", cat, effectivePage);
            if (saved.empty()) {
                throw siteDown;
            }
            log.info("event=notice_list_from_index page={}", effectivePage);
            return new NoticeListResponse(
                    saved.items(), saved.currentPage(), saved.totalPages(), false, SAVED_LIST_NOTE);
        }
    }

    public NoticeListResponse searchNotices(String keyword, String category, Integer page) {
        String trimmed = keyword == null ? "" : keyword.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("검색어를 입력해 주세요.");
        }
        if (trimmed.length() > MAX_KEYWORD_LENGTH) {
            throw new IllegalArgumentException(
                    "검색어는 " + MAX_KEYWORD_LENGTH + "자 이하로 입력해 주세요.");
        }
        int effectivePage = requireLivePage(page);
        String cat = normalizeCategory(category);

        // Use local index when populated for date-ranked results; fall back to
        // live scraping when the index has not been seeded yet (dev/test/cold start).
        if (noticeIndexRepository.count() > 0) {
            return searchFromIndex(trimmed, cat, effectivePage);
        }
        return cache.get(
                NoticeListCache.Key.forSearch(trimmed, cat, effectivePage),
                () -> reachable(live(() -> connector.searchNotices(trimmed, cat, effectivePage))));
    }

    /** The board is deeper than {@link #MAX_LIVE_PAGE}; report only the pages this service will fetch. */
    private static NoticeListResponse reachable(NoticeListResponse list) {
        return list.totalPages() <= MAX_LIVE_PAGE ? list : new NoticeListResponse(
                list.items(), list.currentPage(), MAX_LIVE_PAGE, list.empty(), list.note());
    }

    private NoticeListResponse searchFromIndex(String keyword, String category, int page) {
        Page<NoticeIndexEntry> results = noticeIndexRepository.search(
                keyword == null ? "" : keyword,
                category == null ? "" : category,
                PageRequest.of(page - 1, INDEX_PAGE_SIZE));
        List<Notice> notices = results.getContent().stream()
                .map(NoticeService::toNotice)
                .toList();
        int totalPages = Math.max(1, results.getTotalPages());
        // Keep the event useful without writing caller-controlled search text
        // (including CR/LF/control characters) into the log stream.
        log.debug("event=notice_index_search queryLength={} categoryPresent={} page={} hits={} totalPages={}",
                keyword == null ? 0 : keyword.length(), category != null,
                page, notices.size(), totalPages);
        return NoticeListResponse.of(notices, page, totalPages);
    }

    private static Notice toNotice(NoticeIndexEntry entry) {
        String date = entry.getPostedDate() != null ? entry.getPostedDate().toString() : "";
        return new Notice(entry.getTitle(), entry.getLink(), date,
                entry.getStatus(), entry.getDepartment(), entry.getCategory());
    }

    public NoticeCategoriesResponse getCategories() {
        return connector.fetchCategories();
    }

    public NoticeDetailResponse getNoticeDetail(String url) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("공지 URL을 입력해 주세요.");
        }
        String trimmed = url.trim();
        requireAllowedNoticeHost(trimmed);
        return live(() -> connector.fetchDetail(trimmed));
    }

    /** Runs one school-site fetch, or refuses as busy when no place frees up within the wait. */
    private <T> T live(Supplier<T> fetch) {
        try {
            if (!liveFetches.tryAcquire(LIVE_FETCH_WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new ConnectorRateLimitedException(LIVE_FETCH_RETRY_AFTER, null);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ConnectorRateLimitedException(LIVE_FETCH_RETRY_AFTER, interrupted);
        }
        try {
            return fetch.get();
        } finally {
            liveFetches.release();
        }
    }

    /**
     * SSRF guard: {@code get_notice_detail} takes a caller-supplied URL that is fetched
     * server-side, so without this the server would proxy arbitrary http(s) requests.
     * Restrict to the official Soongsil domain (notice pages live under scatch.ssu.ac.kr).
     * An IP literal or any other host can never end with ".ssu.ac.kr", so this also blocks
     * pointing the fetch at internal/link-local addresses (security follow-up #13).
     * {@code RealNoticeConnector} re-validates every redirect hop against the same
     * {@link NoticeHostAllowlist}, so an allowlisted host cannot 302 the fetch off-allowlist.
     */
    private static void requireAllowedNoticeHost(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException("올바른 공지 URL이 아닙니다.");
        }
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (scheme == null
                || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                || host == null) {
            throw new IllegalArgumentException("공지 URL은 http(s) 형식이어야 합니다.");
        }
        if (!NoticeHostAllowlist.OFFICIAL.allows(uri)) {
            throw new IllegalArgumentException(
                    "허용되지 않은 공지 출처입니다. 숭실대 공식 도메인(ssu.ac.kr)만 조회할 수 있습니다.");
        }
    }

    public NoticeListResponse getActiveNotices(String category, Integer page) {
        NoticeListResponse all = getRecentNotices(category, page);
        List<Notice> active = all.items().stream()
                .filter(notice -> "진행".equals(notice.status()))
                .toList();
        NoticeListResponse response = NoticeListResponse.of(active, all.currentPage(), all.totalPages());
        return all.note() == null ? response : new NoticeListResponse(
                active, all.currentPage(), all.totalPages(), active.isEmpty(), all.note());
    }

    public NoticeListResponse getDepartmentNotices(String department, Integer page) {
        if (department == null || department.isBlank()) {
            throw new IllegalArgumentException("학과/부서 이름을 입력해 주세요.");
        }
        int effectivePage = requirePage(page);
        String requested = department.trim();
        String name = departmentConnector.resolveDepartment(requested)
                .orElseThrow(() -> new IllegalArgumentException(
                        "department: 지원하지 않는 학과/부서입니다. 가능한 값: "
                                + String.join(", ", departmentConnector.listDepartments())
                                + ". 받은 값: '" + requested + "'."));
        // The upstream file is the whole department; every page is served from one cached copy.
        DepartmentOutcome outcome = departmentCache.getWithEntry(name, key -> {
            try {
                List<Notice> notices = departmentConnector.fetchAllByDepartment(key);
                // An empty file is more likely a publishing gap than a department with no notices.
                return notices.isEmpty()
                        ? departmentCache.newEntry(new DepartmentOutcome(notices, null), DEPARTMENT_FAILURE_TTL)
                        : departmentCache.newEntry(new DepartmentOutcome(notices, null));
            } catch (ConnectorException exception) {
                return departmentCache.newEntry(new DepartmentOutcome(null, exception), DEPARTMENT_FAILURE_TTL);
            }
        });
        if (outcome.failure() != null) {
            throw outcome.failure();
        }
        List<Notice> all = outcome.notices();
        int totalPages = Math.max(1, (all.size() + DEPARTMENT_PAGE_SIZE - 1) / DEPARTMENT_PAGE_SIZE);
        if (effectivePage > totalPages) {
            return NoticeListResponse.of(List.of(), effectivePage, totalPages);
        }
        int from = (effectivePage - 1) * DEPARTMENT_PAGE_SIZE;
        return NoticeListResponse.of(
                all.subList(from, Math.min(from + DEPARTMENT_PAGE_SIZE, all.size())), effectivePage, totalPages);
    }

    private record DepartmentOutcome(List<Notice> notices, ConnectorException failure) {
    }

    private static String normalizeCategory(String category) {
        if (category == null || category.isBlank()) {
            return null;
        }
        String normalized = category.trim();
        if (!ALLOWED_CATEGORIES.contains(normalized)) {
            throw new IllegalArgumentException("지원하지 않는 공지 카테고리입니다: " + normalized);
        }
        return normalized;
    }

    private static int requireLivePage(Integer page) {
        int effectivePage = requirePage(page);
        if (effectivePage > MAX_LIVE_PAGE) {
            throw new IllegalArgumentException("page는 " + MAX_LIVE_PAGE + " 이하여야 합니다.");
        }
        return effectivePage;
    }

    private static int requirePage(Integer page) {
        if (page == null) {
            return 1;
        }
        if (page < 1) {
            throw new IllegalArgumentException("page는 1 이상이어야 합니다.");
        }
        return page;
    }
}
