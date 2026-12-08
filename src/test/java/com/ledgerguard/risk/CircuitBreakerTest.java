package com.ledgerguard.risk;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerguard.risk.CircuitBreaker.State;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** The breaker's transitions with the production settings (5 failures, 10 s), on a clock the test moves. */
class CircuitBreakerTest {

    private final MutableClock clock = new MutableClock();
    private final CircuitBreaker breaker = new CircuitBreaker(5, Duration.ofSeconds(10), clock);

    private void fail(int times) {
        for (int i = 0; i < times; i++) {
            assertThat(breaker.tryAcquire()).isTrue();
            breaker.onFailure();
        }
    }

    @Test
    void opensAfterExactlyFiveConsecutiveFailures() {
        fail(4);
        assertThat(breaker.snapshot().state()).isEqualTo(State.CLOSED);
        assertThat(breaker.snapshot().consecutiveFailures()).isEqualTo(4);
        fail(1);
        assertThat(breaker.snapshot().state()).isEqualTo(State.OPEN);
        assertThat(breaker.snapshot().openUntil()).isEqualTo(clock.instant().plusSeconds(10));
    }

    @Test
    void aSuccessResetsTheCount() {
        fail(4);
        assertThat(breaker.tryAcquire()).isTrue();
        breaker.onSuccess();
        fail(4);
        assertThat(breaker.snapshot().state()).isEqualTo(State.CLOSED);
    }

    @Test
    void whileOpen_noCallGoesThrough_forTenSeconds() {
        fail(5);
        clock.advance(Duration.ofMillis(9_999));
        assertThat(breaker.tryAcquire()).isFalse();
        assertThat(breaker.snapshot().state()).isEqualTo(State.OPEN);
    }

    @Test
    void afterTenSeconds_exactlyOneTrialCall_successCloses() {
        fail(5);
        clock.advance(Duration.ofSeconds(10));
        assertThat(breaker.tryAcquire()).as("the trial").isTrue();
        assertThat(breaker.snapshot().state()).isEqualTo(State.HALF_OPEN);
        assertThat(breaker.tryAcquire()).as("a second call while the trial runs").isFalse();
        breaker.onSuccess();
        assertThat(breaker.snapshot()).isEqualTo(new CircuitBreaker.Snapshot(State.CLOSED, 0, null));
        assertThat(breaker.tryAcquire()).isTrue();
    }

    @Test
    void failedTrial_opensAgainForTenSeconds() {
        fail(5);
        clock.advance(Duration.ofSeconds(10));
        assertThat(breaker.tryAcquire()).isTrue();
        breaker.onFailure();
        assertThat(breaker.snapshot().state()).isEqualTo(State.OPEN);
        assertThat(breaker.snapshot().openUntil()).isEqualTo(clock.instant().plusSeconds(10));
        assertThat(breaker.tryAcquire()).isFalse();
    }

    @Test
    void lateResultsOfCallsStartedBeforeOpening_areIgnored() {
        assertThat(breaker.tryAcquire()).isTrue();  // a slow call, still in flight
        fail(5);
        breaker.onSuccess();                         // the slow call finally succeeds
        assertThat(breaker.snapshot().state()).as("only the trial may close it").isEqualTo(State.OPEN);
    }
}
