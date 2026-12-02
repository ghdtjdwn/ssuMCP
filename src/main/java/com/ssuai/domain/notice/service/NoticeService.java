package com.ssuai.domain.notice.service;

import java.net.URI;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

@Service
public class NoticeService {

    private static final Logger log = LoggerFactory.getLogger(NoticeService.class);

    static final int MAX_KEYWORD_LENGTH = 64;
    private static final int INDEX_PAGE_SIZE = 20;
    private static final List<String> ALLOWED_CATEGORIES = List.of(
            "학사", "장학", "국제교류", "외국인유학생", "채용", "비교과·행사",
            "교원채용", "교직", "봉사", "기타");

    private final NoticeConnector connector;
    private final DepartmentNoticeConnector departmentConnector;
    private final NoticeListCache cache;
    private final NoticeIndexRepository noticeIndexRepository;

    public NoticeService(
            NoticeConnector connector,
            DepartmentNoticeConnector departmentConnector,
            NoticeListCache cache,
            NoticeIndexRepository noticeIndexRepository) {
        this.connector = connector;
        this.departmentConnector = departmentConnector;
        this.cache = cache;
        this.noticeIndexRepository = noticeIndexRepository;
    }

    public NoticeListResponse getRecentNotices(String category, Integer page) {
        int effectivePage = requirePage(page);
        String cat = normalizeCategory(category);
        return cache.get(
                NoticeListCache.Key.forList(cat, effectivePage),
                () -> connector.fetchNotices(cat, effectivePage));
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
        int effectivePage = requirePage(page);
        String cat = normalizeCategory(category);

        // Use local index when populated for date-ranked results; fall back to
        // live scraping when the index has not been seeded yet (dev/test/cold start).
        if (noticeIndexRepository.count() > 0) {
            return searchFromIndex(trimmed, cat, effectivePage);
        }
        return cache.get(
                NoticeListCache.Key.forSearch(trimmed, cat, effectivePage),
                () -> connector.searchNotices(trimmed, cat, effectivePage));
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
        return connector.fetchDetail(trimmed);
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
        return NoticeListResponse.of(active, all.currentPage(), all.totalPages());
    }

    public NoticeListResponse getDepartmentNotices(String department, Integer page) {
        if (department == null || department.isBlank()) {
            throw new IllegalArgumentException("학과/부서 이름을 입력해 주세요.");
        }
        int effectivePage = requirePage(page);
        String name = department.trim();
        List<String> supported = departmentConnector.listDepartments();
        if (!supported.contains(name)) {
            throw new IllegalArgumentException(
                    "department: 지원하지 않는 학과/부서입니다. 가능한 값: " + String.join(", ", supported)
                            + ". 받은 값: '" + name + "'.");
        }
        return departmentConnector.fetchByDepartment(name, effectivePage);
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
