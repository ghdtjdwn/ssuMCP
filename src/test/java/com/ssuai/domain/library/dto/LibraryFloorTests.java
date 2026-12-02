package com.ssuai.domain.library.dto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class LibraryFloorTests {

    @ParameterizedTest
    @CsvSource({
            "-1, B1, 지하 1층",
            "2, F2, 2층",
            "5, F5, 5층",
            "6, F6, 6층"
    })
    void fromCodeResolvesEveryFloorWithDisplayLabel(int code, LibraryFloor expected, String displayLabel) {
        LibraryFloor floor = LibraryFloor.fromCode(code);

        assertThat(floor).isEqualTo(expected);
        assertThat(floor.code()).isEqualTo(code);
        assertThat(floor.displayLabel()).isEqualTo(displayLabel);
    }

    @ParameterizedTest
    @ValueSource(ints = {-2, 0, 1, 3, 4, 7, 99})
    void fromCodeRejectsUnsupportedCodes(int code) {
        assertThatThrownBy(() -> LibraryFloor.fromCode(code))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("floor")
                .hasMessageContaining(Integer.toString(code));
    }

    @Test
    void basementMapsToPyxisFloorOneAndStudyZoneRoom() {
        assertThat(LibraryFloor.B1.upstreamFloor()).isEqualTo(1);
        assertThat(LibraryFloor.ofRoomId(62)).contains(LibraryFloor.B1);
        assertThat(LibraryFloor.ofRoomId(57)).contains(LibraryFloor.F6);
        assertThat(LibraryFloor.ofRoomId(15)).isEmpty();
    }
}
