package com.ssuai.domain.saint.connector

import com.ssuai.global.exception.ConnectorUnavailableException
import kotlinx.coroutines.delay
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test

class RusaintUniFfiClientTimeoutTest {

    @Test
    fun `a call past the limit ends and is reported as unavailable`() {
        val started = System.nanoTime()
        val timeout = catchThrowable { RusaintUniFfiClient.blocking(50) { delay(30_000) } }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertThat(elapsedMs).isLessThan(5_000)
        // The client wraps every failure like this before the connector classifies it.
        val classified = RusaintFailureClassifier.classify(
            RusaintClientException("rusaint grades fetch failed", timeout), "grades")
        assertThat(classified).isInstanceOf(ConnectorUnavailableException::class.java)
    }

    @Test
    fun `a call inside the limit returns its value`() {
        assertThat(RusaintUniFfiClient.blocking(5_000) { delay(10); "value" }).isEqualTo("value")
    }
}
