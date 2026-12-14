package com.paymentledger.api;

import java.util.Map;

public record ChargeResponse(String id, String status, long amount, String currency, Map<String, String> metadata) {
}
