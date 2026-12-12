package com.ledgerguard;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/** The desk clock of {@link IntegrationTestBase} tests: movable only in classes annotated {@link MovesDeskClock}. */
@TestConfiguration(proxyBeanMethods = false)
class DeskTestConfiguration {

    @Bean
    TestDeskClock testDeskClock(Environment environment) {
        return new TestDeskClock(environment.getProperty(TestDeskClock.MOVABLE, Boolean.class, false));
    }
}
