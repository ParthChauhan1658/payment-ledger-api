package com.paymentledger.webhook;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * What a receiver does to check a delivery, following the README. Deliberately shares no code with
 * {@link WebhookSigner}, so a mistake there cannot hide itself.
 */
final class ReceiverVerification {

    static final String SECRET = "whsec_test_only_secret";
    static final long TOLERANCE_SECONDS = 300;

    private static final Pattern HEADER = Pattern.compile("t=(\\d+),v1=([0-9a-f]{64})");

    private ReceiverVerification() {
    }

    static boolean verify(String secret, String header, byte[] rawBody, long nowSeconds) {
        Matcher parts = HEADER.matcher(header);
        if (!parts.matches()) {
            return false;
        }
        if (Math.abs(nowSeconds - Long.parseLong(parts.group(1))) > TOLERANCE_SECONDS) {
            return false;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((parts.group(1) + ".").getBytes(StandardCharsets.UTF_8));
            // Constant-time comparison: the time taken must not reveal how much of a forgery matched.
            return MessageDigest.isEqual(mac.doFinal(rawBody), HexFormat.of().parseHex(parts.group(2)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static long timestamp(String header) {
        Matcher parts = HEADER.matcher(header);
        if (!parts.matches()) {
            throw new IllegalArgumentException(header);
        }
        return Long.parseLong(parts.group(1));
    }
}
