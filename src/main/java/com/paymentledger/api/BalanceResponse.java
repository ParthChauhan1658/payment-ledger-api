package com.paymentledger.api;

import com.fasterxml.jackson.annotation.JsonProperty;

/** @param balance in minor units (paise/cents) */
public record BalanceResponse(@JsonProperty("account_id") String accountId, long balance, String currency) {
}
