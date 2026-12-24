package dev.walletledger.api;

import dev.walletledger.payment.Payment;
import dev.walletledger.payment.PaymentService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.List;
import java.util.UUID;

@RestController
class PaymentController {

    record Deposit(@NotNull @Positive @Max(ApiRules.MAX_AMOUNT) Long amount,
                   @NotNull @Pattern(regexp = ApiRules.CURRENCY) String currency) {
    }

    private final PaymentService payments;

    PaymentController(PaymentService payments) {
        this.payments = payments;
    }

    /** 202: the money arrives later, once the bank confirms. Poll the Location for the outcome. */
    @PostMapping("/wallets/{id}/deposits")
    ResponseEntity<Payment> deposit(
            @RequestHeader("Idempotency-Key") @Pattern(regexp = ApiRules.KEY) String key,
            @PathVariable UUID id, @Valid @RequestBody Deposit request) {
        var result = payments.create(key, id, request.amount(), request.currency());
        return ResponseEntity.accepted()
                .location(URI.create("/payments/" + result.payment().id()))
                .header("Idempotent-Replayed", String.valueOf(result.replayed()))
                .body(result.payment());
    }

    @GetMapping("/payments")
    List<Payment> list(@RequestParam(required = false) UUID walletId,
                       @RequestParam(required = false) Payment.Status status,
                       @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
        return payments.list(walletId, status, limit);
    }

    @GetMapping("/payments/{id}")
    Payment get(@PathVariable UUID id) {
        return payments.get(id);
    }

    @PostMapping("/payments/{id}/retry")
    Payment retry(@PathVariable UUID id) {
        return payments.retryAfterReview(id);
    }
}
