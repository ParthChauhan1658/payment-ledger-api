package com.paymentledger.ledger;

import java.util.UUID;

public class CurrencyMismatchException extends RuntimeException {

    public CurrencyMismatchException(UUID accountId, String accountCurrency, String requestedCurrency) {
        super("account " + accountId + " holds " + accountCurrency + ", not " + requestedCurrency);
    }
}
