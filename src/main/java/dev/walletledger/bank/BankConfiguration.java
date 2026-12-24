package dev.walletledger.bank;

import dev.walletledger.bank.fake.FakeBank;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import java.io.IOException;
import java.time.Duration;

@Configuration
class BankConfiguration {

    /** Opens when half of the last 10 calls (at least 5) failed. After 10 seconds, 2 trial calls decide. */
    @Bean
    CircuitBreaker bankCircuitBreaker() {
        var breaker = CircuitBreaker.of("bank", CircuitBreakerConfig.custom()
                .slidingWindowSize(10)
                .minimumNumberOfCalls(5)
                .failureRateThreshold(50)
                .waitDurationInOpenState(Duration.ofSeconds(10))
                .permittedNumberOfCallsInHalfOpenState(2)
                .build());
        var log = LoggerFactory.getLogger(BankConfiguration.class);
        breaker.getEventPublisher().onStateTransition(e -> log.warn("Bank circuit {}", e.getStateTransition()));
        return breaker;
    }

    @Bean
    @Profile("local")
    FakeBank fakeBank() throws IOException {
        return new FakeBank(8090);
    }
}
