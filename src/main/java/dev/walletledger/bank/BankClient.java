package dev.walletledger.bank;

import java.util.UUID;

public interface BankClient {

    enum Status { APPROVED, DECLINED }

    record Charge(UUID reference, Status status, String bankReference, String reason) {
    }

    /**
     * Repeating a reference returns the first answer and never charges twice.
     *
     * @throws RuntimeException if there was no clear answer. The charge may still have gone through.
     */
    Charge charge(UUID reference, long amount, String currency);
}
