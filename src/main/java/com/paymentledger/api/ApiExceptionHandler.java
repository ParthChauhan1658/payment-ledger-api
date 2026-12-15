package com.paymentledger.api;

import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import com.paymentledger.idempotency.IdempotencyKeyReusedException;
import com.paymentledger.idempotency.RequestInProgressException;
import com.paymentledger.ledger.AccountNotFoundException;
import com.paymentledger.ledger.CurrencyMismatchException;
import com.paymentledger.version.InvalidVersionException;

/** Errors are returned as {@code {"error": "<code>"}}. */
@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(AccountNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> accountNotFound() {
        return Map.of("error", "account_not_found");
    }

    @ExceptionHandler(InvalidRequestException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidRequest() {
        return Map.of("error", "invalid_request");
    }

    @ExceptionHandler(RequestInProgressException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> requestInProgress() {
        return Map.of("error", "request_in_progress");
    }

    @ExceptionHandler(IdempotencyKeyReusedException.class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    public Map<String, String> idempotencyKeyReused() {
        return Map.of("error", "idempotency_key_reused_with_different_params");
    }

    @ExceptionHandler(InvalidVersionException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidVersion() {
        return Map.of("error", "invalid_version");
    }

    @ExceptionHandler(CurrencyMismatchException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> currencyMismatch() {
        return Map.of("error", "currency_mismatch");
    }
}
