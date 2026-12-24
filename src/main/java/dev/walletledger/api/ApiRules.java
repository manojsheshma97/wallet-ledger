package dev.walletledger.api;

final class ApiRules {

    static final long MAX_AMOUNT = 1_000_000_000_000L;
    static final String CURRENCY = "[A-Z]{3}";
    /** No colons: the service uses keys like "payment:id" for its own ledger transactions. */
    static final String KEY = "[A-Za-z0-9_-]{1,100}";

    private ApiRules() {
    }
}
