package com.paymentledger.ledger;

import java.util.Map;
import java.util.UUID;

/**
 * A row of {@code transactions}.
 *
 * @param amount      in minor units (paise/cents)
 * @param requestHash SHA-256 of the request body that created it
 */
public record Transaction(UUID id, String status, long amount, String currency,
        String requestHash, Map<String, String> metadata) {
}
