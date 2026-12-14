package com.paymentledger.api;

import java.util.Map;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Body of {@code POST /v1/charges}.
 *
 * @param amount   in minor units (paise/cents)
 * @param metadata optional string-to-string pairs, stored with the transaction. Typed as Object so that
 *                 numbers and booleans can be rejected; Jackson would otherwise turn them into strings
 */
public record ChargeRequest(
        Long amount,
        String currency,
        @JsonProperty("source_account") String sourceAccount,
        @JsonProperty("destination_account") String destinationAccount,
        Map<String, Object> metadata) {
}
