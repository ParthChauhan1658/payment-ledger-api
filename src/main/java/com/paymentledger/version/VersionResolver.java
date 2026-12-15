package com.paymentledger.version;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;


/**
 * Decides which API version a request speaks: the {@code Stripe-Version} header, else the default the
 * client registered, else the account default.
 */
@Component
public class VersionResolver {

    private static final Pattern FORMAT = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");

    private final Set<LocalDate> released = new HashSet<>();
    private final LocalDate accountDefault;
    private final Map<String, LocalDate> clientDefaults = new HashMap<>();

    /**
     * Fails startup on a malformed or duplicated released version, a default or client version that has
     * not been released, or a client registered twice.
     */
    public VersionResolver(ApiVersionProperties properties) {
        if (properties.versions().isEmpty()) {
            throw new IllegalStateException("ledger.api.versions must list at least one released version");
        }
        for (String version : properties.versions()) {
            if (!released.add(configured(version, "ledger.api.versions entry '" + version + "'"))) {
                throw new IllegalStateException("version released twice: " + version);
            }
        }
        this.accountDefault = released(properties.defaultVersion(), "ledger.api.default-version");
        for (ApiVersionProperties.Client client : properties.clients()) {
            if (client.id() == null || client.id().isBlank()) {
                throw new IllegalStateException("every entry of ledger.api.clients needs an id");
            }
            LocalDate version = released(client.version(), "the version of client " + client.id());
            if (clientDefaults.put(client.id(), version) != null) {
                throw new IllegalStateException("client registered twice: " + client.id());
            }
        }
    }

    /**
     * @param header   the {@code Stripe-Version} header, or null if absent
     * @param clientId the {@code Client-Id} header, or null if absent; an unregistered id is not an error
     * @throws InvalidVersionException if the header is present but is not a released version
     */
    public LocalDate resolve(String header, String clientId) {
        if (header != null) {
            return parse(header).filter(released::contains).orElseThrow(() -> new InvalidVersionException(header));
        }
        LocalDate registered = clientId == null ? null : clientDefaults.get(clientId);
        return registered != null ? registered : accountDefault;
    }

    private LocalDate released(String value, String what) {
        LocalDate version = configured(value, what);
        if (!released.contains(version)) {
            throw new IllegalStateException(what + " is not in ledger.api.versions: " + value);
        }
        return version;
    }

    private static LocalDate configured(String value, String what) {
        return Optional.ofNullable(value)
                .flatMap(VersionResolver::parse)
                .orElseThrow(() -> new IllegalStateException(what + " must be a date written YYYY-MM-DD"));
    }

    private static Optional<LocalDate> parse(String value) {
        if (!FORMAT.matcher(value).matches()) {
            return Optional.empty();
        }
        try {
            return Optional.of(LocalDate.parse(value)); // rejects dates such as 2026-02-30
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
    }
}
