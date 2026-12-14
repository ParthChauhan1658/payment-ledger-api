package com.paymentledger.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.junit.jupiter.api.Test;

class WebhookSignerTest {

    private static final long SENT_AT = 1_700_000_000L;
    private static final byte[] BODY = "{\"id\":\"evt_1\",\"note\":\"café\"}".getBytes(StandardCharsets.UTF_8);

    /**
     * The expected value was computed outside this code base:
     * {@code openssl dgst -sha256 -hmac <secret>} over {@code 1700000000.<body>}.
     */
    @Test
    void matchesAnIndependentlyComputedSignature() {
        assertThat(new WebhookSigner(ReceiverVerification.SECRET).header(SENT_AT, BODY))
                .isEqualTo("t=1700000000,v1=5b48980f6b70ece048146fed8490333b4dc769e1fc9b5e7d5053aac0c38e39fd");
    }

    @Test
    void theTimestampIsCoveredAndOldDeliveriesAreRejected() {
        String header = new WebhookSigner(ReceiverVerification.SECRET).header(SENT_AT, BODY);

        assertThat(verify(header, SENT_AT + ReceiverVerification.TOLERANCE_SECONDS)).isTrue();
        assertThat(verify(header, SENT_AT + ReceiverVerification.TOLERANCE_SECONDS + 1)).isFalse();
        // A replay with a fresher timestamp no longer matches its signature.
        assertThat(verify(header.replace("t=1700000000", "t=1700000600"), SENT_AT + 600)).isFalse();
    }

    @Test
    void aUrlWithoutASecretStopsStartup() {
        for (String secret : new String[] {null, "", "  "}) {
            var properties = new WebhookProperties(
                    "http://localhost:1/hooks", secret, Duration.ofSeconds(1), Duration.ofSeconds(1), 1);

            assertThatThrownBy(() -> new WebhookDispatcher(null, properties))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("ledger.webhook.secret");
        }
    }

    @Test
    void theSecretIsNotPrintedWithTheSettings() {
        var properties = new WebhookProperties(
                "http://localhost:1/hooks", "whsec_do_not_log", Duration.ofSeconds(1), Duration.ofSeconds(1), 1);

        assertThat(properties.toString()).doesNotContain("whsec_do_not_log");
    }

    private static boolean verify(String header, long now) {
        return ReceiverVerification.verify(ReceiverVerification.SECRET, header, BODY, now);
    }
}
