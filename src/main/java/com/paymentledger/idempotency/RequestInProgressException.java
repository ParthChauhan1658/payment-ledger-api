package com.paymentledger.idempotency;

public class RequestInProgressException extends RuntimeException {

    public RequestInProgressException() {
        super("another request with this idempotency key is being processed");
    }
}
