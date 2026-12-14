package com.paymentledger.ledger;

import java.util.UUID;

/** @param balance in minor units (paise/cents) */
public record AccountBalance(UUID accountId, long balance, String currency) {
}
