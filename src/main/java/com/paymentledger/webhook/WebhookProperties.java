package com.paymentledger.webhook;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param url            where events are POSTed; blank turns delivery off, and events wait as PENDING
 * @param secret         shared with the receiver to sign deliveries; required when {@code url} is set
 * @param pollInterval   pause between looks for due events
 * @param requestTimeout limit on one delivery attempt
 * @param batchSize      most events sent per poll
 */
@ConfigurationProperties("ledger.webhook")
public record WebhookProperties(
        String url, String secret, Duration pollInterval, Duration requestTimeout, int batchSize) {

    /** Keeps the secret out of logs and error reports. */
    @Override
    public String toString() {
        return "WebhookProperties[url=" + url + ", pollInterval=" + pollInterval
                + ", requestTimeout=" + requestTimeout + ", batchSize=" + batchSize + "]";
    }
}
