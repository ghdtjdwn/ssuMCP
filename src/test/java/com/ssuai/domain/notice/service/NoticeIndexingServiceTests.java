package com.ssuai.domain.notice.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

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

    private static Notice notice(String link, String status) {
        return new Notice("장학금 안내", link, "2026-08-11", status, "장학팀", "장학");
    }
}
