package com.ledgerguard;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/** The desk clock that {@link IntegrationTestBase} tests move forward. */
@TestConfiguration(proxyBeanMethods = false)
class DeskTestConfiguration {

    @Bean
    TestDeskClock testDeskClock() {
        return new TestDeskClock();
    }
}
