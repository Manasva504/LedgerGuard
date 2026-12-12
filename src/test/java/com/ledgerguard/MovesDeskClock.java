package com.ledgerguard;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.test.context.TestPropertySource;

/**
 * Marks a test class that moves the desk clock ({@link TestDeskClock#advance}, {@link TestDeskClock#freeze}).
 *
 * <p>The clock is a bean of the Spring context, which every test class with the same configuration shares, together
 * with its database; and it never goes back. Moved in the shared context, it would stay ahead of real time for every
 * class that runs after, and the order of classes differs between machines. A case's deadline counts from the
 * payment's creation, stamped by the database on real time, while the desk judges it on its own clock: once the
 * clock is more than the SLA ahead, every new case is overdue as soon as it enters REVIEW.
 *
 * <p>The property set here makes the context's configuration different, so the classes marked with this annotation
 * share a context of their own, with its own database and a clock they may move. In the shared context the clock is
 * real time, and moving it throws.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@TestPropertySource(properties = TestDeskClock.MOVABLE + "=true")
public @interface MovesDeskClock {
}
