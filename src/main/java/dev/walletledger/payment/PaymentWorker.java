package dev.walletledger.payment;

import dev.walletledger.bank.BankClient;
import dev.walletledger.bank.BankClient.Charge;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
class PaymentWorker {

    private static final Logger log = LoggerFactory.getLogger(PaymentWorker.class);

    private final PaymentService payments;
    private final BankClient bank;
    private final CircuitBreaker breaker;

    PaymentWorker(PaymentService payments, BankClient bank, CircuitBreaker bankCircuitBreaker) {
        this.payments = payments;
        this.bank = bank;
        this.breaker = bankCircuitBreaker;
    }

    /**
     * Processes one due payment. No database transaction is open during the bank call.
     *
     * @return false if nothing is due, or the circuit is open. The circuit is checked before claiming,
     * so an outage does not use up the attempts of payments that were never sent.
     */
    boolean processNext() {
        if (!breaker.tryAcquirePermission()) {
            return false;
        }
        Optional<Payment> claimed;
        try {
            claimed = payments.claimNext();
        } catch (RuntimeException e) {
            breaker.releasePermission();
            throw e;
        }
        if (claimed.isEmpty()) {
            breaker.releasePermission();
            return false;
        }

        var payment = claimed.get();
        long start = breaker.getCurrentTimestamp();
        Charge charge;
        try {
            charge = bank.charge(payment.id(), payment.amount(), payment.currency());
        } catch (RuntimeException e) {
            breaker.onError(breaker.getCurrentTimestamp() - start, breaker.getTimestampUnit(), e);
            log.warn("Payment {} attempt {} got no answer from the bank: {}",
                    payment.id(), payment.attempts(), e.toString());
            payments.retryLater(payment);
            return true;
        }
        // A decline is a healthy answer, so it counts as a success for the circuit.
        breaker.onSuccess(breaker.getCurrentTimestamp() - start, breaker.getTimestampUnit());

        // If this fails, the lease runs out and the retry gets the same answer from the bank.
        switch (charge.status()) {
            case APPROVED -> payments.complete(payment, charge.bankReference());
            case DECLINED -> payments.fail(payment, charge.reason());
        }
        return true;
    }
}
