package dev.walletledger;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.ErrorResponseException;

/** A failure the caller can act on. Rendered as an RFC 9457 problem with a stable {@code code}. */
public class ApiException extends ErrorResponseException {

    private ApiException(HttpStatus status, String code, String detail) {
        super(status, problem(status, code, detail), null);
    }

    private static ProblemDetail problem(HttpStatus status, String code, String detail) {
        var problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setProperty("code", code);
        return problem;
    }

    public static ApiException notFound(String detail) {
        return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", detail);
    }

    public static ApiException rejected(String code, String detail) {
        return new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, code, detail);
    }

    /** @param limit in minor units, so callers can show it in their own format */
    public static ApiException overLimit(String code, String detail, long limit) {
        var exception = rejected(code, detail);
        exception.getBody().setProperty("limit", limit);
        return exception;
    }

    public static ApiException walletClosed(Object walletId) {
        return rejected("WALLET_CLOSED", "Wallet " + walletId + " is closed");
    }

    public static ApiException idempotencyConflict() {
        return new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED",
                "This Idempotency-Key was already used for a different request");
    }
}
