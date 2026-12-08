package com.ledgerguard.risk;

import java.net.http.HttpClient;
import java.time.Clock;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Beans for calling the risk service. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RiskProperties.class)
public class RiskConfiguration {

    /**
     * HTTP/1.1 with keep-alive (uvicorn does not speak HTTP/2 over plain HTTP). The connect timeout is only a
     * safety net: RiskClient's deadline covers the whole call, connecting included.
     */
    @Bean
    HttpClient riskHttpClient(RiskProperties properties) {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(properties.timeout())
                .build();
    }

    @Bean
    CircuitBreaker riskCircuitBreaker(RiskProperties properties) {
        return new CircuitBreaker(properties.breakerFailureThreshold(), properties.breakerOpenDuration(),
                Clock.systemUTC());
    }
}
