package com.paymentledger.api;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.paymentledger.idempotency.IdempotencyService;
import com.paymentledger.ledger.LedgerService;
import com.paymentledger.ledger.Transaction;

@RestController
@RequestMapping("/v1/charges")
public class PaymentController {

    private static final int MAX_KEY_LENGTH = 255; // transactions.idempotency_key
    private static final Pattern CURRENCY = Pattern.compile("[A-Za-z]{3}");

    private final IdempotencyService idempotency;
    private final LedgerService ledger;
    private final ObjectMapper objectMapper;

    public PaymentController(IdempotencyService idempotency, LedgerService ledger, ObjectMapper objectMapper) {
        this.idempotency = idempotency;
        this.ledger = ledger;
        this.objectMapper = objectMapper;
    }

    /** The body is taken as bytes because the request hash is computed over exactly what was sent. */
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public ChargeResponse create(
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody(required = false) byte[] body) {
        if (key == null || key.isBlank() || key.length() > MAX_KEY_LENGTH) {
            throw new InvalidRequestException("Idempotency-Key header of 1-255 characters is required");
        }
        ChargeRequest request = parse(body);
        if (request.amount() == null || request.amount() <= 0) {
            throw new InvalidRequestException("amount must be a positive integer");
        }
        if (request.currency() == null || !CURRENCY.matcher(request.currency()).matches()) {
            throw new InvalidRequestException("currency must be a three-letter code");
        }
        long amount = request.amount();
        String currency = request.currency().toLowerCase(Locale.ROOT);
        UUID source = PublicId.ACCOUNT.parse(request.sourceAccount());
        UUID destination = PublicId.ACCOUNT.parse(request.destinationAccount());
        if (source.equals(destination)) {
            throw new InvalidRequestException("source and destination accounts must differ");
        }

        Map<String, String> metadata = metadataOf(request);

        String requestHash = idempotency.hash(body);
        Transaction transaction = idempotency.execute(key, requestHash,
                () -> ledger.charge(key, requestHash, source, destination, amount, currency, metadata));

        return new ChargeResponse(
                PublicId.TRANSACTION.format(transaction.id()),
                transaction.status().toLowerCase(Locale.ROOT),
                transaction.amount(),
                transaction.currency(),
                transaction.metadata());
    }

    private static Map<String, String> metadataOf(ChargeRequest request) {
        if (request.metadata() == null) {
            return Map.of();
        }
        Map<String, String> metadata = new LinkedHashMap<>();
        request.metadata().forEach((name, value) -> {
            // Postgres cannot store U+0000 in jsonb.
            if (!(value instanceof String text) || name.indexOf('\0') >= 0 || text.indexOf('\0') >= 0) {
                throw new InvalidRequestException("metadata values must be strings without null characters");
            }
            metadata.put(name, text);
        });
        return metadata;
    }

    private ChargeRequest parse(byte[] body) {
        if (body == null) {
            throw new InvalidRequestException("request body is required");
        }
        try {
            ChargeRequest request = objectMapper.readValue(body, ChargeRequest.class);
            if (request == null) {
                throw new InvalidRequestException("request body must be a JSON object");
            }
            return request;
        } catch (IOException e) {
            throw new InvalidRequestException("request body is not a valid charge");
        }
    }
}
