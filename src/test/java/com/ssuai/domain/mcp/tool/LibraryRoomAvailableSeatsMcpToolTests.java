package com.ssuai.domain.mcp.tool;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;

import com.ssuai.domain.library.service.LibraryAvailableSeatsService;

class LibraryRoomAvailableSeatsMcpToolTests {

    @Test
    void rejectsMissingRoomIdWithKoreanMessage() {
        var tool = new LibraryRoomAvailableSeatsMcpTool(
                mock(LibraryAvailableSeatsService.class), mock(McpAuthHelper.class));

        assertThatThrownBy(() -> tool.getRoomAvailableSeats(null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("roomId: 필수 값입니다.");
    }
}
