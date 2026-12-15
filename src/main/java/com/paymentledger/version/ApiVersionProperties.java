package com.paymentledger.version;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param versions       every released version; a request naming any other is refused
 * @param defaultVersion the account's pinned version, used when nothing more specific applies
 * @param clients        clients that have registered their own default
 */
@ConfigurationProperties("ledger.api")
public record ApiVersionProperties(List<String> versions, String defaultVersion, List<Client> clients) {

    public record Client(String id, String version) {
    }

    public ApiVersionProperties {
        versions = versions == null ? List.of() : List.copyOf(versions);
        clients = clients == null ? List.of() : List.copyOf(clients);
    }
}
