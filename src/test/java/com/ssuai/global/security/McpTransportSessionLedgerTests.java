package com.ssuai.global.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

class McpTransportSessionLedgerTests {

    private final AtomicLong nanos = new AtomicLong();
    private final McpTransportSessionLedger ledger =
            new McpTransportSessionLedger(2, Duration.ofHours(24), nanos::get);

    private void advance(Duration duration) {
        nanos.addAndGet(duration.toNanos());
    }

    @Test
    void anAddressAtItsShareIsRefusedWhileOthersStillOpen() {
        ledger.opened("a1", "1.1.1.1");
        assertThat(ledger.mayOpen("1.1.1.1")).isTrue();
        ledger.opened("a2", "1.1.1.1");

        assertThat(ledger.mayOpen("1.1.1.1")).isFalse();
        assertThat(ledger.mayOpen("2.2.2.2")).isTrue();
        assertThat(ledger.size()).isEqualTo(2);
    }

    @Test
    void closingASessionGivesTheSlotBack() {
        ledger.opened("a1", "1.1.1.1");
        ledger.opened("a2", "1.1.1.1");

        ledger.closed("a1");
        ledger.closed("a1"); // a repeated DELETE must not free a second slot

        assertThat(ledger.mayOpen("1.1.1.1")).isTrue();
        ledger.opened("a3", "1.1.1.1");
        assertThat(ledger.mayOpen("1.1.1.1")).isFalse();
    }

    @Test
    void sessionsIdleForTheTransportTimeoutStopCounting() {
        ledger.opened("a1", "1.1.1.1");
        ledger.opened("a2", "1.1.1.1");
        advance(Duration.ofHours(23));
        ledger.touched("a2");
        advance(Duration.ofHours(2));

        // a1 has been idle 25 h, a2 only 2 h: the cap check itself sweeps.
        assertThat(ledger.mayOpen("1.1.1.1")).isTrue();
        assertThat(ledger.size()).isEqualTo(1);
    }

    @Test
    void anAddressAtItsShareBuysAtMostOneSweepAMinute() {
        ledger.opened("a1", "1.1.1.1");
        ledger.opened("a2", "1.1.1.1");
        advance(Duration.ofHours(24).minusSeconds(10));
        assertThat(ledger.mayOpen("1.1.1.1")).isFalse(); // swept: nothing has idled out yet

        // 20 s later both sessions have idled out, but the last sweep was 20 s ago.
        advance(Duration.ofSeconds(20));
        assertThat(ledger.mayOpen("1.1.1.1")).isFalse();
        assertThat(ledger.size()).isEqualTo(2);

        advance(Duration.ofSeconds(60));
        assertThat(ledger.mayOpen("1.1.1.1")).isTrue();
        assertThat(ledger.size()).isZero();
    }

    @Test
    void theSameSessionIsCountedOnce() {
        ledger.opened("a1", "1.1.1.1");
        ledger.opened("a1", "1.1.1.1");

        assertThat(ledger.mayOpen("1.1.1.1")).isTrue();
        assertThat(ledger.size()).isEqualTo(1);
    }

    @Test
    void zeroTurnsTheCapOff() {
        McpTransportSessionLedger unlimited = new McpTransportSessionLedger(0, Duration.ofHours(24), nanos::get);
        for (int i = 0; i < 50; i++) {
            unlimited.opened("s" + i, "1.1.1.1");
        }
        assertThat(unlimited.mayOpen("1.1.1.1")).isTrue();
    }
}
