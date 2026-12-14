package com.paymentledger.idempotency;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Supplier;

import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import com.paymentledger.ledger.LedgerService;
import com.paymentledger.ledger.Transaction;

/**
 * Makes a charge happen at most once per idempotency key. The guarantee comes from the UNIQUE
 * constraint on {@code transactions.idempotency_key}; the stored row doubles as the cached response.
 * The Redis lock in front of it only spares the database duplicates that arrive at the same time.
 */
@Service
public class IdempotencyService {

    private final LedgerService ledger;

    private final ObjectMapper objectMapper;

    private final IdempotencyLock lock;

    public IdempotencyService(LedgerService ledger, ObjectMapper objectMapper, IdempotencyLock lock) {
        this.lock = lock;
        this.ledger = ledger;
        this.objectMapper = objectMapper;
    }

    /**
     * SHA-256 of the body in canonical form: object keys sorted at every depth and no insignificant
     * whitespace, so that re-serializing a request does not make it a different one.
     * Array order and values are significant.
     *
     * @param requestBody a body already known to be valid JSON
     */
    public String hash(byte[] requestBody) {
        try {
            JsonNode tree = objectMapper.reader()
                    .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .readTree(requestBody);
            byte[] canonical = objectMapper.writeValueAsBytes(sortKeys(tree));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
        } catch (IOException e) {
            throw new IllegalArgumentException("request body is not JSON", e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required of every Java runtime", e);
        }
    }

    private JsonNode sortKeys(JsonNode node) {
        if (node.isObject()) {
            TreeMap<String, JsonNode> sorted = new TreeMap<>();
            node.properties().forEach(field -> sorted.put(field.getKey(), sortKeys(field.getValue())));
            ObjectNode object = objectMapper.createObjectNode();
            sorted.forEach(object::set);
            return object;
        }
        if (node.isArray()) {
            ArrayNode array = objectMapper.createArrayNode();
            node.forEach(element -> array.add(sortKeys(element)));
            return array;
        }
        return node;
    }

    /**
     * Returns the transaction that owns {@code key}, running {@code work} to create it if there is none.
     *
     * @throws RequestInProgressException if another request for {@code key} holds the lock
     * @param work creates the transaction and commits it, or returns empty without writing anything
     *             if another request has taken the key in the meantime
     */
    public Transaction execute(String key, String requestHash, Supplier<Optional<Transaction>> work) {
        return lock.whileLocked(key, () -> existing(key, requestHash)
                .or(work)
                // Lost the race despite the lock: the winner has committed by now, so its row is visible.
                .or(() -> existing(key, requestHash))
                .orElseThrow(() -> new IllegalStateException("idempotency key is taken but has no row")));
    }

    private Optional<Transaction> existing(String key, String requestHash) {
        Optional<Transaction> found = ledger.findByIdempotencyKey(key);
        if (found.isPresent() && !found.get().requestHash().equals(requestHash)) {
            throw new IdempotencyKeyReusedException();
        }
        return found;
    }
}
