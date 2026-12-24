package dev.walletledger.payment;

import org.springframework.boot.test.context.TestComponent;

/** Lets tests outside this package run the worker. */
@TestComponent
public class PaymentWorkers {

    private final PaymentWorker worker;

    PaymentWorkers(PaymentWorker worker) {
        this.worker = worker;
    }

    public void runDue() {
        while (worker.processNext()) {
            // until nothing is due
        }
    }
}
