package com.paymentledger.version;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.paymentledger.version.ApiVersionProperties.Client;

class VersionResolverTest {

    private static final List<String> RELEASED = List.of("2025-01-15", "2026-03-01", "2026-12-10");

    private final VersionResolver resolver = new VersionResolver(
            new ApiVersionProperties(RELEASED, "2026-12-10", List.of(new Client("acme_web", "2026-03-01"))));

    @Test
    void theHeaderWinsOverEverything() {
        assertThat(resolver.resolve("2025-01-15", "acme_web")).isEqualTo(LocalDate.of(2025, 1, 15));
    }

    @Test
    void withoutAHeaderTheClientsRegisteredDefaultApplies() {
        assertThat(resolver.resolve(null, "acme_web")).isEqualTo(LocalDate.of(2026, 3, 1));
    }

    @Test
    void otherwiseTheAccountDefaultApplies() {
        assertThat(resolver.resolve(null, null)).isEqualTo(LocalDate.of(2026, 12, 10));
        assertThat(resolver.resolve(null, "nobody")).isEqualTo(LocalDate.of(2026, 12, 10));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "latest", "2026-1-5", "10-12-2026", "2026-02-30", "2026-12-10 ", "+12026-12-10",
            "2026-06-01", "2027-01-01", "2024-01-01"})
    void anythingNotReleasedIsRejectedRatherThanIgnored(String header) {
        assertThatThrownBy(() -> resolver.resolve(header, "acme_web")).isInstanceOf(InvalidVersionException.class);
    }

    @Test
    void badConfigurationStopsStartup() {
        for (ApiVersionProperties properties : List.of(
                new ApiVersionProperties(null, "2026-12-10", null),
                new ApiVersionProperties(RELEASED, null, null),
                new ApiVersionProperties(RELEASED, "soon", null),
                new ApiVersionProperties(RELEASED, "2026-06-01", null), // well formed but not released
                new ApiVersionProperties(List.of("2026-02-30"), "2026-02-30", null),
                new ApiVersionProperties(List.of("2026-12-10", "2026-12-10"), "2026-12-10", null),
                new ApiVersionProperties(RELEASED, "2026-12-10", List.of(new Client("a", "2026-06-01"))),
                new ApiVersionProperties(RELEASED, "2026-12-10", List.of(new Client(" ", "2026-03-01"))),
                new ApiVersionProperties(RELEASED, "2026-12-10",
                        List.of(new Client("a", "2026-03-01"), new Client("a", "2025-01-15"))))) {
            assertThatThrownBy(() -> new VersionResolver(properties)).isInstanceOf(IllegalStateException.class);
        }
    }
}
