package dev.walletledger.api;

import dev.walletledger.ledger.LedgerEntry;
import dev.walletledger.ledger.LedgerService;
import dev.walletledger.ledger.LedgerTransaction;
import dev.walletledger.wallet.Wallet;
import dev.walletledger.wallet.WalletService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
class WalletController {

    private static final long MAX_AMOUNT = 1_000_000_000_000L;
    private static final String CURRENCY = "[A-Z]{3}";

    record CreateWallet(@NotBlank @Size(max = 100) String owner,
                        @NotNull @Pattern(regexp = CURRENCY) String currency) {
    }

    record Deposit(@NotNull @Positive @Max(MAX_AMOUNT) Long amount,
                   @NotNull @Pattern(regexp = CURRENCY) String currency) {
    }

    record Transfer(@NotNull UUID fromWalletId, @NotNull UUID toWalletId,
                    @NotNull @Positive @Max(MAX_AMOUNT) Long amount,
                    @NotNull @Pattern(regexp = CURRENCY) String currency) {
    }

    private final WalletService wallets;
    private final LedgerService ledger;

    WalletController(WalletService wallets, LedgerService ledger) {
        this.wallets = wallets;
        this.ledger = ledger;
    }

    @PostMapping("/wallets")
    @ResponseStatus(HttpStatus.CREATED)
    Wallet create(@Valid @RequestBody CreateWallet request) {
        return wallets.create(request.owner(), request.currency());
    }

    @GetMapping("/wallets/{id}")
    Wallet get(@PathVariable UUID id) {
        return wallets.get(id);
    }

    @GetMapping("/wallets/{id}/entries")
    List<LedgerEntry> entries(@PathVariable UUID id,
                              @RequestParam(defaultValue = "" + Long.MAX_VALUE) long before,
                              @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
        return ledger.entries(id, before, limit);
    }

    @PostMapping("/wallets/{id}/deposits")
    ResponseEntity<LedgerTransaction> deposit(
            @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 100) String key,
            @PathVariable UUID id, @Valid @RequestBody Deposit request) {
        return respond(ledger.deposit(key, id, request.amount(), request.currency()));
    }

    @PostMapping("/transfers")
    ResponseEntity<LedgerTransaction> transfer(
            @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 100) String key,
            @Valid @RequestBody Transfer request) {
        return respond(ledger.transfer(key, request.fromWalletId(), request.toWalletId(),
                request.amount(), request.currency()));
    }

    private static ResponseEntity<LedgerTransaction> respond(LedgerService.Result result) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .header("Idempotent-Replayed", String.valueOf(result.replayed()))
                .body(result.transaction());
    }
}
