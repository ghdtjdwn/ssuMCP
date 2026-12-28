package com.ssuai.domain.notice.service;

import static org.mockito.Mockito.never;
import static org.mockito.ArgumentMatchers.eq;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.ssuai.domain.notice.connector.NoticeConnector;
import com.ssuai.domain.notice.dto.Notice;
import com.ssuai.domain.notice.dto.NoticeListResponse;
import com.ssuai.domain.notice.entity.NoticeIndexEntry;
import com.ssuai.domain.notice.repository.NoticeIndexRepository;

class NoticeIndexingServiceTests {

    @Test
    void aNoticeThatMovedToAnotherListingPageUpdatesItsRow() {
        String board = "https://scatch.ssu.ac.kr/notice/?f&category=%EC%9E%A5%ED%95%99";
        NoticeConnector connector = mock(NoticeConnector.class);
        NoticeIndexRepository repository = mock(NoticeIndexRepository.class);
        when(connector.fetchNotices(any(), anyInt())).thenReturn(NoticeListResponse.of(List.of(), 1, 1));
        when(connector.fetchNotices("장학", 1)).thenReturn(
                NoticeListResponse.of(List.of(notice(board + "&paged=1&slug=grant", "진행")), 1, 1),
                NoticeListResponse.of(List.of(notice(board + "&paged=2&slug=grant", "완료")), 1, 1));
        NoticeIndexingService service = new NoticeIndexingService(connector, repository);

        service.crawlAndIndex();

        ArgumentCaptor<NoticeIndexEntry> saved = ArgumentCaptor.forClass(NoticeIndexEntry.class);
        verify(repository).save(saved.capture());
        NoticeIndexEntry row = saved.getValue();
        assertThat(row.getLink()).isEqualTo(board + "&slug=grant");
        when(repository.findByLink(row.getLink())).thenReturn(Optional.of(row));

        service.crawlAndIndex();

        assertThat(row.getStatus()).isEqualTo("완료");
    }

    @Test
    void readsDeeperOnlyWhileAnOpenNoticeIsStaleAndThenClearsWhatItDidNotMeet() {
        NoticeConnector connector = mock(NoticeConnector.class);
        NoticeIndexRepository repository = mock(NoticeIndexRepository.class);
        when(connector.fetchNotices(any(), anyInt())).thenAnswer(call -> {
            int page = call.getArgument(1);
            Notice row = new Notice("공지", "https://scatch.ssu.ac.kr/" + page, "2026-0" + (9 - page) + "-01",
                    "완료", "장학팀", "장학");
            return NoticeListResponse.of(List.of(row), page, 8);
        });
        when(repository.findOldestUnrefreshedOpenDate(any(), any())).thenReturn(Optional.empty());
        when(repository.findOldestUnrefreshedOpenDate(eq("장학"), any()))
                .thenReturn(Optional.of(LocalDate.of(2026, 5, 1)));

        new NoticeIndexingService(connector, repository).crawlAndIndex();

        // Page 4 is 2026-05-01, the stale notice's own day; page 5 is the first page past it.
        verify(connector).fetchNotices("장학", 5);
        verify(connector, never()).fetchNotices("장학", 6);
        verify(connector, never()).fetchNotices("학사", 4);
        verify(repository).clearUnrefreshedOpenStatus(eq("장학"), any());
        verify(repository, never()).clearUnrefreshedOpenStatus(eq("학사"), any());
    }

    private static Notice notice(String link, String status) {
        return new Notice("장학금 안내", link, "2026-08-11", status, "장학팀", "장학");
    }
}
