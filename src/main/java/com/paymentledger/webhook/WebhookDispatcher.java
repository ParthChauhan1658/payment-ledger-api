package com.paymentledger.webhook;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.paymentledger.api.PublicId;

/**
 * Delivers outbox events at least once. An event is marked DELIVERED only after a 2xx answer, so a
 * crash or lost reply means it is sent again with the same id.
 *
 * <p>Every attempt is signed afresh; see {@link WebhookSigner}.
 *
 * <p>Safe to run on several instances: an event is claimed by pushing its {@code next_retry_at}
 * into the future (a lease), and no database transaction is held open during the HTTP call.
 */
@Component
public class WebhookDispatcher {

    static final int MAX_ATTEMPTS = 5;
    private static final long MAX_JITTER_MILLIS = 500;

    private static final Logger log = LoggerFactory.getLogger(WebhookDispatcher.class);

    private final JdbcClient jdbc;
    private final Duration requestTimeout;
    private final Duration lease;
    private final int batchSize;
    private final URI url; // null when delivery is off
    private final WebhookSigner signer; // null when delivery is off
    private final HttpClient http;

    public WebhookDispatcher(JdbcClient jdbc, WebhookProperties properties) {
        this.jdbc = jdbc;
        this.requestTimeout = properties.requestTimeout();
        // Comfortably longer than an attempt can take, so a live delivery is never claimed twice.
        this.lease = requestTimeout.plusSeconds(30);
        this.batchSize = properties.batchSize();
        this.url = parse(properties.url());
        this.signer = url == null ? null : signer(properties.secret());
        this.http = HttpClient.newBuilder().connectTimeout(requestTimeout).build();
        if (url == null) {
            log.info("ledger.webhook.url is not set: webhook events are recorded but not delivered");
        }
    }

    private static URI parse(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        URI uri = URI.create(url.strip());
        if (uri.getHost() == null
                || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) {
            throw new IllegalStateException("ledger.webhook.url must be an http or https URL: " + url);
        }
        return uri;
    }

    /** Nothing is ever sent unsigned, so a URL without a secret stops startup. */
    private static WebhookSigner signer(String secret) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("ledger.webhook.secret must be set when ledger.webhook.url is set");
        }
        return new WebhookSigner(secret);
    }

    private record ClaimedEvent(UUID id, String payload, int attempts) {
    }

    @Scheduled(fixedDelayString = "${ledger.webhook.poll-interval}",
            initialDelayString = "${ledger.webhook.poll-interval}")
    public void dispatchDue() {
        if (url == null) {
            return;
        }
        // One claim at a time, so no event's lease runs down while it waits behind others.
        for (int sent = 0; sent < batchSize; sent++) {
            Optional<ClaimedEvent> event = claimNext();
            if (event.isEmpty()) {
                return;
            }
            try {
                deliver(event.get());
            } catch (InterruptedException e) {
                // Shutting down: record nothing, and the event comes due again when the lease ends.
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private Optional<ClaimedEvent> claimNext() {
        return jdbc.sql("""
                UPDATE webhook_events
                SET next_retry_at = now() + make_interval(secs => :leaseSeconds)
                WHERE id = (SELECT id FROM webhook_events
                            WHERE status = 'PENDING' AND (next_retry_at IS NULL OR next_retry_at <= now())
                            ORDER BY created_at
                            LIMIT 1
                            FOR UPDATE SKIP LOCKED)
                RETURNING id, payload::text AS payload, attempts
                """)
                .param("leaseSeconds", lease.toMillis() / 1000.0)
                .query((rs, rowNum) -> new ClaimedEvent(
                        rs.getObject("id", UUID.class), rs.getString("payload"), rs.getInt("attempts")))
                .optional();
    }

    private void deliver(ClaimedEvent event) throws InterruptedException {
        byte[] body = event.payload().getBytes(StandardCharsets.UTF_8);
        HttpRequest request = HttpRequest.newBuilder(url)
                .header("Content-Type", "application/json; charset=utf-8")
                .header(WebhookSigner.HEADER, signer.header(Instant.now().getEpochSecond(), body))
                .header("Webhook-Event-Id", PublicId.EVENT.format(event.id()))
                .timeout(requestTimeout)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        CompletableFuture<HttpResponse<Void>> response = http.sendAsync(request, HttpResponse.BodyHandlers.discarding());
        try {
            // Bounds the whole exchange; the request's own timeout stops at the response headers.
            int status = response.get(requestTimeout.toMillis(), TimeUnit.MILLISECONDS).statusCode();
            if (status / 100 == 2) {
                markDelivered(event);
            } else {
                markFailed(event, "HTTP " + status);
            }
        } catch (ExecutionException e) {
            markFailed(event, String.valueOf(e.getCause()));
        } catch (TimeoutException e) {
            markFailed(event, "timed out after " + requestTimeout);
        } finally {
            response.cancel(true); // does nothing if it already completed
        }
    }

    private void markDelivered(ClaimedEvent event) {
        jdbc.sql("UPDATE webhook_events SET status = 'DELIVERED', next_retry_at = NULL WHERE id = :id")
                .param("id", event.id())
                .update();
    }

    private void markFailed(ClaimedEvent event, String reason) {
        int attempts = event.attempts() + 1;
        boolean dead = attempts >= MAX_ATTEMPTS;
        Double delaySeconds = dead ? null : backoff(attempts).toMillis() / 1000.0;
        // Matching on the claimed attempt count stops a late result overwriting a newer one.
        jdbc.sql("""
                UPDATE webhook_events
                SET attempts = :attempts,
                    status = :status,
                    next_retry_at = now() + make_interval(secs => CAST(:delaySeconds AS double precision))
                WHERE id = :id AND status = 'PENDING' AND attempts = :claimedAttempts
                """)
                .param("attempts", attempts)
                .param("status", dead ? "DEAD_LETTER" : "PENDING")
                .param("delaySeconds", delaySeconds)
                .param("id", event.id())
                .param("claimedAttempts", event.attempts())
                .update();
        log.warn("Webhook event {} attempt {} failed: {}{}", event.id(), attempts, reason,
                dead ? " (dead-lettered)" : "");
    }

    /** {@code 2^attempts} seconds plus 0-500ms of jitter, so failed events do not retry in step. */
    static Duration backoff(int attempts) {
        return Duration.ofMillis((1L << attempts) * 1000 + ThreadLocalRandom.current().nextLong(MAX_JITTER_MILLIS + 1));
    }
}
