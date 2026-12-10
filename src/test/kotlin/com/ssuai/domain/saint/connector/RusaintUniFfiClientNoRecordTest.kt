package com.ssuai.domain.saint.connector

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** A semester without a chapel record or timetable is an answer, not a connector failure. */
class RusaintUniFfiClientNoRecordTest {

    @Test
    fun `chapel NoSuchContent for General Chapel Information is no record`() {
        assertThat(
            RusaintUniFfiClient.isNoChapelRecord(
                "WebDynpro engine error: Element General Chapel Information has no content: No data provided",
            ),
        ).isTrue()
    }

    @Test
    fun `other chapel failures stay failures`() {
        assertThat(RusaintUniFfiClient.isNoChapelRecord("WebDynpro engine error: request timed out")).isFalse()
        assertThat(RusaintUniFfiClient.isNoChapelRecord("No data provided")).isFalse()
        assertThat(RusaintUniFfiClient.isNoChapelRecord(null)).isFalse()
    }

    @Test
    fun `NoScheduleInformation is an empty timetable, other schedule failures are not`() {
        assertThat(
            RusaintUniFfiClient.isNoScheduleInformation("Error from application: No schedule information provided"),
        ).isTrue()
        assertThat(RusaintUniFfiClient.isNoScheduleInformation("Error from application: No lecture found")).isFalse()
        assertThat(RusaintUniFfiClient.isNoScheduleInformation(null)).isFalse()
    }
}
