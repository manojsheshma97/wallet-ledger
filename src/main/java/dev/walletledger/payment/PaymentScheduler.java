package dev.walletledger.payment;

import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnBooleanProperty(name = "payments.scheduler-enabled", matchIfMissing = true)
class PaymentScheduler {

    private final PaymentWorker worker;

    PaymentScheduler(PaymentWorker worker) {
        this.worker = worker;
    }

    @Scheduled(fixedDelay = 250)
    void processDuePayments() {
        while (worker.processNext()) {
            // keep going until nothing is due or the circuit opens
        }
    }
}
