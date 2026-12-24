package dev.walletledger.event;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnBooleanProperty(name = "events.scheduler-enabled", matchIfMissing = true)
class OutboxScheduler {

    private static final Logger log = LoggerFactory.getLogger(OutboxScheduler.class);

    private final OutboxPublisher publisher;
    private boolean failing;

    OutboxScheduler(OutboxPublisher publisher) {
        this.publisher = publisher;
    }

    @Scheduled(fixedDelay = 500)
    void publishWaitingEvents() {
        try {
            while (publisher.publishNext()) {
                recovered();
            }
        } catch (RuntimeException e) {
            if (!failing) { // once per outage, not twice a second
                log.warn("Events are waiting because they could not be sent to Kafka: {}", e.toString());
                failing = true;
            }
        }
    }

    private void recovered() {
        if (failing) {
            log.info("Events are being sent to Kafka again");
            failing = false;
        }
    }
}
