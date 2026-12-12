package com.ledgerguard.analysts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledgerguard.IntegrationTestBase;
import com.ledgerguard.MovesDeskClock;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/**
 * The desk clock of the context most test classes share is real time and cannot be moved, so no class can leave it
 * ahead for the classes that run after it, whatever their order. The classes that move it are annotated
 * {@link MovesDeskClock} and run in a context of their own.
 */
class SharedDeskClockTest extends IntegrationTestBase {

    @Test
    void sharedContext_deskClockIsRealTime() {
        Instant before = Instant.now();
        Instant desk = deskClock.now();
        Instant after = Instant.now();

        assertThat(desk).isBetween(before, after);
    }

    @Test
    void sharedContext_deskClockCannotBeMoved() {
        assertThatThrownBy(() -> deskClock.advance(Duration.ofMinutes(15)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("@MovesDeskClock");
        assertThatThrownBy(() -> deskClock.freeze(Instant.now().plusSeconds(60)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("@MovesDeskClock");

        Instant before = Instant.now();
        assertThat(deskClock.now()).as("still real time").isBetween(before, Instant.now());
    }
}
