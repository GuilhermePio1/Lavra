package dev.lavra.identity.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The rounding rule that decides what a creator is charged. */
class ProcessedMinutesTest {

    @ParameterizedTest(name = "{0}s costs {1} minute(s)")
    @CsvSource({
            "60, 1",
            "1, 1",       // a one-second episode is still a minute
            "1830, 31",   // 30.5 minutes rounds up, spec 0005
            "1800, 30",   // exactly 30 minutes is 30, not 31
            "0.5, 1",
            "5400, 90"
    })
    void roundsUp(double seconds, int minutes) {
        assertThat(ProcessedMinutes.of(seconds)).isEqualTo(minutes);
    }

    @Test
    @DisplayName("a duration that cannot be billed is refused rather than rounded to zero")
    void refusesUnbillableDurations() {
        // The ledger's check constraint says minutes > 0. Catching it here means
        // the message is dead-lettered with a reason instead of failing at the
        // flush with a constraint name (spec 0005).
        assertThatThrownBy(() -> ProcessedMinutes.of(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ProcessedMinutes.of(-60)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ProcessedMinutes.of(Double.NaN)).isInstanceOf(IllegalArgumentException.class);
    }
}
